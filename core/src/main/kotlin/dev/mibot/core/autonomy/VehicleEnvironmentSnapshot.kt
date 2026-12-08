package dev.mibot.core.autonomy

import dev.mibot.core.link.RobotPower
import dev.mibot.core.navigation.facade.NavigationSnapshot
import dev.mibot.core.navigation.mapping.LidarSweep
import dev.mibot.core.navigation.mapping.Pose2D
import dev.mibot.core.state.WorldState
import java.util.Locale

/** BRAIN-CTX/1 快照版本号，与 `docs/contracts/system-contract.md` §6.1 / §14 一致。 */
const val VEHICLE_SNAPSHOT_SCHEMA = "BRAIN-CTX/1"

/** 喂给 LLM 的默认体积上限（UTF-8 字节）。 */
const val VEHICLE_SNAPSHOT_MAX_BYTES = 4096

/**
 * 机器人环境快照：把底盘、雷达、地图/位姿、云台、电量、链路汇成一个不可变对象。
 *
 * 语义约定（§6.1 / §14）：
 * - **拿不到就是 `null`，绝不补零、绝不编造。** `null` 在下游按「未知」处理；
 * - `unknownFields()` 把每个未知字段的路径显式列出来，供 LLM 和日志区分
 *   「已知为零」与「没有数据」；
 * - [toMinimalJson] 只输出推理需要的字段，键名短、顺序固定，并保证 UTF-8 体积
 *   不超过调用方给的上限（默认 4 KB）；超限时按固定顺序裁剪可选块并在 JSON 里
 *   标 `truncated:true`，安全相关字段（底盘 armed/stopLatched、位姿、电量、链路）永不裁掉。
 *
 * 这是**只读证据**，不是运动许可，也不替代 STOP / watchdog / ARM / 租约。
 */
data class VehicleEnvironmentSnapshot(
    val capturedAtMs: Long,
    val chassis: ChassisSnapshot = ChassisSnapshot(),
    val lidar: LidarSnapshot = LidarSnapshot(),
    val map: MapSnapshot = MapSnapshot(),
    val gimbal: GimbalSnapshot = GimbalSnapshot(),
    val battery: BatterySnapshot = BatterySnapshot(),
    val link: LinkSnapshot = LinkSnapshot(),
    val vision: VisionSnapshot = VisionSnapshot(),
    val task: TaskSnapshot = TaskSnapshot(),
    val memory: MemorySnapshot? = null,
) {
    init {
        require(capturedAtMs >= 0L) { "capturedAtMs 不能为负：$capturedAtMs" }
    }

    /** 所有未知字段的稳定排序路径，例如 `chassis.armed`、`lidar.health`。 */
    fun unknownFields(): List<String> = buildList {
        addAll(chassis.unknownFields())
        addAll(lidar.unknownFields())
        addAll(map.unknownFields())
        addAll(gimbal.unknownFields())
        addAll(battery.unknownFields())
        addAll(link.unknownFields())
        addAll(vision.unknownFields())
        addAll(task.unknownFields())
        if (memory == null) add("memory")
    }

    /**
     * 最小化 JSON。
     *
     * @param maxBytes UTF-8 字节上限，下限 1024（本类保证 MINIMAL 形态小于该值）；
     *   默认 [VEHICLE_SNAPSHOT_MAX_BYTES]。
     */
    fun toMinimalJson(maxBytes: Int = VEHICLE_SNAPSHOT_MAX_BYTES): String {
        require(maxBytes >= MIN_JSON_BYTES) { "maxBytes 不能小于 $MIN_JSON_BYTES，收到 $maxBytes" }
        return renderWithin(maxBytes)
    }

    /**
     * 从 FULL 开始逐级裁剪，**第一个放得下的形态就返回**；只有它是 FULL 时才标 `truncated:false`。
     * 若最精简的形态仍超上限，仍返回它并把 `truncated` 标为真，由调用方判断体积。
     */
    private fun renderWithin(maxBytes: Int): String {
        for (detail in SnapshotDetail.entries) {
            val json = render(detail)
            if (utf8Length(json) <= maxBytes) return json
        }
        return render(SnapshotDetail.MINIMAL)
    }

    private fun render(detail: SnapshotDetail): String {
        val json = MiniJson()
        json.beginObject()
        json.name("v"); json.value(VEHICLE_SNAPSHOT_SCHEMA)
        json.name("t"); json.number(capturedAtMs.toDouble(), 0)
        json.name("chassis"); chassis.write(json, detail)
        json.name("lidar"); lidar.write(json, detail)
        json.name("map"); map.write(json, detail)
        json.name("gimbal"); gimbal.write(json, detail)
        json.name("battery"); battery.write(json, detail)
        json.name("link"); link.write(json, detail)
        if (detail.includesOptionalBlocks) {
            json.name("vision"); vision.write(json, detail)
            json.name("task"); task.write(json, detail)
            if (memory != null) { json.name("memory"); memory.write(json, detail) }
        }
        json.name("unknown"); json.beginArray()
        unknownFields().take(detail.maxUnknownEntries).forEach { json.value(it) }
        json.endArray()
        json.name("truncated"); json.bool(detail != SnapshotDetail.FULL)
        json.endObject()
        return json.toString()
    }

    companion object {
        /** MINIMAL 形态的保守上界；低于它就无法诚实表达必要的安全字段。 */
        const val MIN_JSON_BYTES = 1024

        private fun utf8Length(s: String): Int = s.toByteArray(Charsets.UTF_8).size

        /**
         * 从运行时状态汇出快照。所有参数都是「拿不到就传 null」，构造成员不会补默认值。
         *
         * [armed] 由控制权所有者给出（null = 未知）；[gimbal]/[link]/[power]/[sweep] 可选。
         */
        fun fromWorld(
            world: WorldState,
            nowMs: Long,
            navigation: NavigationSnapshot? = null,
            sweep: LidarSweep? = null,
            gimbal: GimbalObservation? = null,
            link: LinkObservation? = null,
            power: RobotPower? = null,
            armed: Boolean? = null,
            memory: MemorySnapshot? = null,
            landmarks: List<DetectedLandmark> = emptyList(),
            lastVlmDescription: String? = null,
            lastVlmAtMs: Long? = null,
        ): VehicleEnvironmentSnapshot {
            val navPose = navigation?.pose?.takeIf { it.isFinite }
            // 模拟体位姿不是测量：写进 chassis.pose 会让规划器把「仿真模型的数」当成实车位姿。
            // 未知/模拟/跨 boot 一律保持 null（§6.1：拿不到就是 null，绝不补零）。
            val bodyPose = world.body.pose.takeIf {
                it.valid && !it.simulated && it.xM.isFinite() && it.yM.isFinite() && it.headingRad.isFinite()
            }
            val pose = when {
                navPose != null -> PoseSnapshot(navPose.xM, navPose.yM, navPose.yawRad, "lidar-odom")
                bodyPose != null -> PoseSnapshot(
                    bodyPose.xM, bodyPose.yM, bodyPose.headingRad,
                    bodyPose.source ?: if (bodyPose.simulated) "sim" else "odom",
                )
                else -> null
            }
            return VehicleEnvironmentSnapshot(
                capturedAtMs = nowMs,
                chassis = ChassisSnapshot(
                    connected = world.body.bodyConnected,
                    motionState = world.body.motionState.name,
                    armed = armed,
                    stopLatched = world.safety.motionStopLatch,
                    pose = pose,
                    obstacleBlocked = world.body.obstacleBlocked,
                    runtimeState = world.system.runtimeState.name,
                    meanWheelRpm = world.body.wheelRpm
                        ?.takeIf { it.isNotEmpty() }
                        ?.average()
                        ?.takeIf { it.isFinite() },
                ),
                lidar = LidarSnapshot.fromSweep(sweep),
                map = MapSnapshot.from(navigation),
                gimbal = GimbalSnapshot.from(gimbal),
                battery = BatterySnapshot.from(world, power),
                link = LinkSnapshot.from(link),
                vision = VisionSnapshot.from(world, landmarks, lastVlmDescription, lastVlmAtMs),
                task = TaskSnapshot.from(world),
                memory = memory,
            )
        }
    }
}

/** 位姿（米、弧度；0° = 车头 +X，逆时针为正）。[source] 说明这个数从哪来。 */
data class PoseSnapshot(
    val xM: Double,
    val yM: Double,
    val yawRad: Double,
    val source: String? = null,
) {
    init { require(xM.isFinite() && yM.isFinite() && yawRad.isFinite()) { "位姿必须为有限值" } }
}

/** 二维点，只用于目标/前沿，不带朝向。 */
data class PointSnapshot(val xM: Double, val yM: Double) {
    init { require(xM.isFinite() && yM.isFinite()) { "点坐标必须为有限值" } }
}

data class ChassisSnapshot(
    val connected: Boolean? = null,
    val motionState: String? = null,
    val armed: Boolean? = null,
    val stopLatched: Boolean? = null,
    val pose: PoseSnapshot? = null,
    val speedMps: Double? = null,
    val obstacleBlocked: Boolean? = null,
    val runtimeState: String? = null,
    val meanWheelRpm: Double? = null,
) {
    internal fun unknownFields(): List<String> = buildList {
        if (connected == null) add("chassis.connected")
        if (motionState == null) add("chassis.motionState")
        if (armed == null) add("chassis.armed")
        if (stopLatched == null) add("chassis.stopLatched")
        if (pose == null) add("chassis.pose")
        if (speedMps == null) add("chassis.speedMps")
        if (obstacleBlocked == null) add("chassis.obstacleBlocked")
        if (runtimeState == null) add("chassis.runtimeState")
        if (meanWheelRpm == null) add("chassis.meanWheelRpm")
    }

    internal fun write(json: MiniJson, detail: SnapshotDetail) {
        json.beginObject()
        json.name("connected"); json.bool(connected)
        json.name("mode"); json.value(motionState)
        json.name("armed"); json.bool(armed)
        json.name("stopLatched"); json.bool(stopLatched)
        json.name("runtime"); json.value(runtimeState)
        json.name("obstacle"); json.bool(obstacleBlocked)
        json.name("wheelRpm"); json.number(meanWheelRpm, 1)
        json.name("speedMps"); json.number(speedMps, 3)
        json.name("pose")
        if (pose == null) json.value(null) else {
            json.beginObject()
            json.name("x"); json.number(pose.xM, 3)
            json.name("y"); json.number(pose.yM, 3)
            json.name("yaw"); json.number(pose.yawRad, 3)
            // 出处不是可选装饰：MINIMAL 级别也必须保留，否则下游无法区分真实里程计、
            // 旧地图位姿和仿真位姿（B2-19）。
            json.name("source"); json.value(pose.source)
            json.endObject()
        }
        json.endObject()
    }
}

/**
 * 雷达摘要。邻域距离来自 90 格回波按象限取最小；缺失回波（NaN）表示未知，
 * 不是 0 距离，也不代表 FREE。
 */
data class LidarSnapshot(
    val fresh: Boolean? = null,
    val health: String? = null,
    val coveragePct: Int? = null,
    val ageMs: Long? = null,
    val epoch: Long? = null,
    val nearestM: Double? = null,
    val frontM: Double? = null,
    val rearM: Double? = null,
    val leftM: Double? = null,
    val rightM: Double? = null,
) {
    internal fun unknownFields(): List<String> = buildList {
        if (fresh == null) add("lidar.fresh")
        if (health == null) add("lidar.health")
        if (coveragePct == null) add("lidar.coveragePct")
        if (ageMs == null) add("lidar.ageMs")
        if (epoch == null) add("lidar.epoch")
        if (nearestM == null) add("lidar.nearestM")
        if (frontM == null) add("lidar.frontM")
        if (rearM == null) add("lidar.rearM")
        if (leftM == null) add("lidar.leftM")
        if (rightM == null) add("lidar.rightM")
    }

    internal fun write(json: MiniJson, detail: SnapshotDetail) {
        json.beginObject()
        json.name("fresh"); json.bool(fresh)
        json.name("health"); json.value(health)
        json.name("coverage"); json.number(coveragePct?.toDouble(), 0)
        json.name("ageMs"); json.number(ageMs?.toDouble(), 0)
        json.name("epoch"); json.number(epoch?.toDouble(), 0)
        json.name("nearestM"); json.number(nearestM, 2)
        json.name("frontM"); json.number(frontM, 2)
        json.name("rearM"); json.number(rearM, 2)
        json.name("leftM"); json.number(leftM, 2)
        json.name("rightM"); json.number(rightM, 2)
        json.endObject()
    }

    companion object {
        private const val FRONT_MIN_DEG = -45.0
        private const val FRONT_MAX_DEG = 45.0
        private const val LEFT_MIN_DEG = 45.0
        private const val LEFT_MAX_DEG = 135.0
        private const val REAR_MIN_DEG = 135.0
        private const val REAR_MAX_DEG = 225.0
        private const val RIGHT_MIN_DEG = 225.0
        private const val RIGHT_MAX_DEG = 315.0
        private const val FULL_CIRCLE_DEG = 360.0

        fun fromSweep(sweep: LidarSweep?): LidarSnapshot {
            if (sweep == null) return LidarSnapshot()
            val ranges = sweep.rangesM ?: return LidarSnapshot(
                fresh = sweep.fresh,
                health = sweep.health,
                coveragePct = sweep.coveragePct,
                ageMs = sweep.ageMs,
                epoch = sweep.epoch,
            )
            val quadrants = QuadrantMinima()
            for (bin in ranges.indices) {
                val range = ranges[bin]
                if (!range.isFinite() || range <= 0.0) continue
                val value = if (range > LIDAR_CLAMP_M) LIDAR_CLAMP_M else range
                val bearing = normalizeDeg(sweep.bearingDeg(bin))
                quadrants.offer(bearing, value)
            }
            return LidarSnapshot(
                fresh = sweep.fresh,
                health = sweep.health,
                coveragePct = sweep.coveragePct,
                ageMs = sweep.ageMs,
                epoch = sweep.epoch,
                nearestM = listOfNotNull(
                    quadrants.front, quadrants.rear, quadrants.left, quadrants.right,
                ).minOrNull(),
                frontM = quadrants.front,
                rearM = quadrants.rear,
                leftM = quadrants.left,
                rightM = quadrants.right,
            )
        }

        private const val LIDAR_CLAMP_M = 3.5

        private fun normalizeDeg(deg: Double): Double {
            var d = deg % FULL_CIRCLE_DEG
            if (d < 0.0) d += FULL_CIRCLE_DEG
            return d
        }

        private class QuadrantMinima {
            var front: Double? = null
                private set
            var rear: Double? = null
                private set
            var left: Double? = null
                private set
            var right: Double? = null
                private set

            fun offer(bearingDeg: Double, rangeM: Double) {
                when {
                    bearingDeg < FRONT_MAX_DEG || bearingDeg >= RIGHT_MAX_DEG ->
                        front = minOf(front ?: Double.MAX_VALUE, rangeM)
                    bearingDeg < LEFT_MAX_DEG -> left = minOf(left ?: Double.MAX_VALUE, rangeM)
                    bearingDeg < REAR_MAX_DEG -> rear = minOf(rear ?: Double.MAX_VALUE, rangeM)
                    else -> right = minOf(right ?: Double.MAX_VALUE, rangeM)
                }
            }
        }
    }
}

data class MapSnapshot(
    val status: String? = null,
    val pose: PoseSnapshot? = null,
    val widthCells: Int? = null,
    val heightCells: Int? = null,
    val resolutionM: Double? = null,
    val observedPct: Double? = null,
    val goal: PointSnapshot? = null,
    val pathWaypoints: Int? = null,
    val frontierTarget: PointSnapshot? = null,
    val homeRecorded: Boolean? = null,
    val planFailure: String? = null,
    val recovery: String? = null,
    val blocked: Boolean? = null,
) {
    internal fun unknownFields(): List<String> = buildList {
        if (status == null) add("map.status")
        if (pose == null) add("map.pose")
        if (widthCells == null) add("map.widthCells")
        if (heightCells == null) add("map.heightCells")
        if (resolutionM == null) add("map.resolutionM")
        if (observedPct == null) add("map.observedPct")
        if (pathWaypoints == null) add("map.pathWaypoints")
        if (homeRecorded == null) add("map.homeRecorded")
        if (recovery == null) add("map.recovery")
        if (blocked == null) add("map.blocked")
    }

    internal fun write(json: MiniJson, detail: SnapshotDetail) {
        json.beginObject()
        json.name("status"); json.value(status)
        json.name("w"); json.number(widthCells?.toDouble(), 0)
        json.name("h"); json.number(heightCells?.toDouble(), 0)
        json.name("res"); json.number(resolutionM, 3)
        json.name("observedPct"); json.number(observedPct, 1)
        json.name("pathWaypoints"); json.number(pathWaypoints?.toDouble(), 0)
        json.name("home"); json.bool(homeRecorded)
        json.name("blocked"); json.bool(blocked)
        json.name("recovery"); json.value(recovery)
        json.name("planFailure"); json.value(planFailure)
        json.name("pose")
        if (pose == null) json.value(null) else {
            json.beginObject()
            json.name("x"); json.number(pose.xM, 3)
            json.name("y"); json.number(pose.yM, 3)
            json.name("yaw"); json.number(pose.yawRad, 3)
            json.endObject()
        }
        if (detail.includesOptionalBlocks) {
            json.name("goal")
            if (goal == null) json.value(null) else {
                json.beginObject()
                json.name("x"); json.number(goal.xM, 3)
                json.name("y"); json.number(goal.yM, 3)
                json.endObject()
            }
            json.name("frontier")
            if (frontierTarget == null) json.value(null) else {
                json.beginObject()
                json.name("x"); json.number(frontierTarget.xM, 3)
                json.name("y"); json.number(frontierTarget.yM, 3)
                json.endObject()
            }
        }
        json.endObject()
    }

    companion object {
        fun from(navigation: NavigationSnapshot?): MapSnapshot {
            if (navigation == null) return MapSnapshot()
            val grid = navigation.grid
            val pose = navigation.pose?.takeIf { it.isFinite }?.let {
                PoseSnapshot(it.xM, it.yM, it.yawRad, "lidar-odom")
            }
            return MapSnapshot(
                status = navigation.status.name,
                pose = pose,
                widthCells = grid.width,
                heightCells = grid.height,
                resolutionM = grid.resolutionM,
                observedPct = roundedPercent(grid.observedFraction),
                goal = navigation.currentGoal?.takeIf { it.isFinite }?.let { PointSnapshot(it.xM, it.yM) },
                // currentPath 为 null 表示设备没有给出路线（未知），不是“0 个路点”。
                pathWaypoints = navigation.currentPath?.size,
                frontierTarget = navigation.frontierTarget?.targetWorld?.takeIf { it.isFinite }
                    ?.let { PointSnapshot(it.xM, it.yM) },
                homeRecorded = navigation.homeRecorded,
                planFailure = navigation.lastPlanFailure?.code?.name,
                recovery = navigation.recovery.state.name,
                blocked = navigation.status == dev.mibot.core.navigation.facade.NavigationStatus.BLOCKED ||
                    navigation.status == dev.mibot.core.navigation.facade.NavigationStatus.STUCK,
            )
        }

        private fun roundedPercent(fraction: Double): Double? {
            if (!fraction.isFinite()) return null
            val pct = fraction * 100.0
            return Math.round(pct * 10.0) / 10.0
        }
    }
}

/** 云台观测；[connected] 已知，角度可能为 null（无回读）。 */
data class GimbalSnapshot(
    val connected: Boolean? = null,
    val yawDeg: Double? = null,
    val pitchDeg: Double? = null,
    val moving: Boolean? = null,
    val owner: String? = null,
    val tracking: String? = null,
) {
    internal fun unknownFields(): List<String> = buildList {
        if (connected == null) add("gimbal.connected")
        if (yawDeg == null) add("gimbal.yawDeg")
        if (pitchDeg == null) add("gimbal.pitchDeg")
        if (moving == null) add("gimbal.moving")
        if (owner == null) add("gimbal.owner")
        if (tracking == null) add("gimbal.tracking")
    }

    internal fun write(json: MiniJson, detail: SnapshotDetail) {
        json.beginObject()
        json.name("connected"); json.bool(connected)
        json.name("yaw"); json.number(yawDeg, 1)
        json.name("pitch"); json.number(pitchDeg, 1)
        json.name("moving"); json.bool(moving)
        json.name("owner"); json.value(owner)
        if (detail.includesOptionalBlocks) { json.name("tracking"); json.value(tracking) }
        json.endObject()
    }

    companion object {
        fun from(observation: GimbalObservation?): GimbalSnapshot {
            if (observation == null) return GimbalSnapshot()
            return GimbalSnapshot(
                connected = observation.connected,
                yawDeg = observation.yawDeg?.takeIf { it.isFinite() },
                pitchDeg = observation.pitchDeg?.takeIf { it.isFinite() },
                moving = observation.moving,
                owner = observation.priority,
                tracking = observation.trackingLabel,
            )
        }
    }
}

/** 应用层采集到的云台事实；算法层不直接依赖 BLE。 */
data class GimbalObservation(
    val connected: Boolean,
    val yawDeg: Double? = null,
    val pitchDeg: Double? = null,
    val moving: Boolean? = null,
    val priority: String? = null,
    val trackingLabel: String? = null,
)

data class BatterySnapshot(
    val robotPercent: Int? = null,
    val phonePercent: Int? = null,
    val charging: Boolean? = null,
    val voltageV: Double? = null,
    val socPercent: Double? = null,
    val socValid: Boolean? = null,
) {
    internal fun unknownFields(): List<String> = buildList {
        if (robotPercent == null) add("battery.robotPercent")
        if (phonePercent == null) add("battery.phonePercent")
        if (charging == null) add("battery.charging")
        if (voltageV == null) add("battery.voltageV")
        if (socPercent == null) add("battery.socPercent")
        if (socValid == null) add("battery.socValid")
    }

    internal fun write(json: MiniJson, @Suppress("UNUSED_PARAMETER") detail: SnapshotDetail) {
        json.beginObject()
        json.name("robotPct"); json.number(robotPercent?.toDouble(), 0)
        json.name("phonePct"); json.number(phonePercent?.toDouble(), 0)
        json.name("charging"); json.bool(charging)
        json.name("voltageV"); json.number(voltageV, 2)
        json.name("socPct"); json.number(socPercent, 1)
        json.name("socValid"); json.bool(socValid)
        json.endObject()
    }

    companion object {
        fun from(world: WorldState, power: RobotPower?): BatterySnapshot = BatterySnapshot(
            robotPercent = world.body.robotBatteryPercent?.takeIf { it in 0..100 },
            phonePercent = world.phone.batteryPercent?.takeIf { it in 0..100 },
            charging = world.phone.charging,
            voltageV = power?.voltageV?.takeIf { it.isFinite() },
            socPercent = power?.socPercent?.takeIf { it.isFinite() },
            socValid = power?.socValid,
        )
    }
}

/** 应用层采集到的链路事实；[lastMessageAgeMs] 为 null 表示没有可信的最近消息。 */
data class LinkObservation(
    val transport: String,
    val connected: Boolean? = null,
    val lastMessageAgeMs: Long? = null,
    val consecutiveFailures: Int? = null,
    val healthy: Boolean? = null,
)

data class LinkSnapshot(
    val transport: String? = null,
    val connected: Boolean? = null,
    val lastMessageAgeMs: Long? = null,
    val healthy: Boolean? = null,
    val stale: Boolean? = null,
) {
    internal fun unknownFields(): List<String> = buildList {
        if (transport == null) add("link.transport")
        if (connected == null) add("link.connected")
        if (lastMessageAgeMs == null) add("link.lastMessageAgeMs")
        if (healthy == null) add("link.healthy")
        if (stale == null) add("link.stale")
    }

    internal fun write(json: MiniJson, @Suppress("UNUSED_PARAMETER") detail: SnapshotDetail) {
        json.beginObject()
        json.name("transport"); json.value(transport)
        json.name("connected"); json.bool(connected)
        json.name("ageMs"); json.number(lastMessageAgeMs?.toDouble(), 0)
        json.name("healthy"); json.bool(healthy)
        json.name("stale"); json.bool(stale)
        json.endObject()
    }

    companion object {
        const val DEFAULT_MAX_MESSAGE_AGE_MS = 1_000L

        fun from(
            observation: LinkObservation?,
            maxMessageAgeMs: Long = DEFAULT_MAX_MESSAGE_AGE_MS,
        ): LinkSnapshot {
            if (observation == null) return LinkSnapshot()
            val age = observation.lastMessageAgeMs?.takeIf { it >= 0L }
            return LinkSnapshot(
                transport = observation.transport,
                connected = observation.connected,
                lastMessageAgeMs = age,
                healthy = observation.healthy,
                stale = age?.let { it > maxMessageAgeMs },
            )
        }
    }
}

data class DetectedLandmark(
    val kind: String,
    val label: String? = null,
    val xM: Double? = null,
    val yM: Double? = null,
)

data class VisionSnapshot(
    val cameraRunning: Boolean? = null,
    val cameraHealthy: Boolean? = null,
    val personVisible: Boolean? = null,
    val objects: List<String>? = null,
    val landmarks: List<DetectedLandmark>? = null,
    val lastVlmDescription: String? = null,
    val lastVlmAtMs: Long? = null,
) {
    internal fun unknownFields(): List<String> = buildList {
        if (cameraRunning == null) add("vision.cameraRunning")
        if (cameraHealthy == null) add("vision.cameraHealthy")
        if (personVisible == null) add("vision.personVisible")
        if (objects == null) add("vision.objects")
        if (landmarks == null) add("vision.landmarks")
        if (lastVlmDescription == null) add("vision.lastVlmDescription")
        if (lastVlmAtMs == null) add("vision.lastVlmAtMs")
    }

    internal fun write(json: MiniJson, detail: SnapshotDetail) {
        json.beginObject()
        json.name("cameraRunning"); json.bool(cameraRunning)
        json.name("cameraHealthy"); json.bool(cameraHealthy)
        json.name("personVisible"); json.bool(personVisible)
        json.name("objects")
        if (objects == null) json.value(null) else {
            json.beginArray()
            objects.take(detail.maxListEntries).forEach { json.value(it) }
            json.endArray()
        }
        if (detail.includesLandmarks) {
            json.name("landmarks")
            val list = landmarks
            if (list == null) json.value(null) else {
                json.beginArray()
                list.take(detail.maxListEntries).forEach { landmark ->
                    json.beginObject()
                    json.name("kind"); json.value(landmark.kind)
                    json.name("label"); json.value(landmark.label?.let { shorten(it, 32) })
                    json.name("x"); json.number(landmark.xM, 2)
                    json.name("y"); json.number(landmark.yM, 2)
                    json.endObject()
                }
                json.endArray()
            }
        }
        if (detail.includesLongText) {
            json.name("lastVlm")
            if (lastVlmDescription == null) json.value(null) else {
                json.beginObject()
                json.name("t"); json.number(lastVlmAtMs?.toDouble(), 0)
                json.name("description"); json.value(shorten(lastVlmDescription, 200))
                json.endObject()
            }
        }
        json.endObject()
    }

    companion object {
        fun from(
            world: WorldState,
            landmarks: List<DetectedLandmark>,
            lastVlmDescription: String?,
            lastVlmAtMs: Long?,
        ): VisionSnapshot {
            val p = world.perception
            return VisionSnapshot(
                cameraRunning = p.cameraRunning,
                cameraHealthy = p.cameraHealthy,
                personVisible = p.personVisible,
                objects = p.visibleObjects ?: p.objects?.map { it.className },
                landmarks = landmarks,
                lastVlmDescription = lastVlmDescription,
                lastVlmAtMs = lastVlmAtMs,
            )
        }
    }
}

data class TaskSnapshot(
    val name: String? = null,
    val phase: String? = null,
    val progress: Double? = null,
    val goalText: String? = null,
    val autonomous: Boolean? = null,
) {
    internal fun unknownFields(): List<String> = buildList {
        if (name == null) add("task.name")
        if (phase == null) add("task.phase")
        if (progress == null) add("task.progress")
        if (goalText == null) add("task.goalText")
        if (autonomous == null) add("task.autonomous")
    }

    internal fun write(json: MiniJson, detail: SnapshotDetail) {
        json.beginObject()
        json.name("name"); json.value(name)
        json.name("phase"); json.value(phase)
        json.name("progress"); json.number(progress, 2)
        json.name("autonomous"); json.bool(autonomous)
        if (detail.includesLongText) { json.name("goalText"); json.value(goalText?.let { shorten(it, 80) }) }
        json.endObject()
    }

    companion object {
        fun from(world: WorldState): TaskSnapshot = TaskSnapshot(
            name = world.task.currentTask,
            phase = world.task.phase?.name,
            progress = null,
            goalText = null,
            autonomous = world.task.autonomous,
        )
    }
}

data class MemorySnapshot(
    val dialogSummary: String? = null,
    val recentEvents: List<String> = emptyList(),
) {
    internal fun write(json: MiniJson, detail: SnapshotDetail) {
        json.beginObject()
        json.name("dialog"); json.value(dialogSummary?.let { shorten(it, 400) })
        json.name("events")
        json.beginArray()
        recentEvents.take(detail.maxListEntries).forEach { json.value(shorten(it, 120)) }
        json.endArray()
        json.endObject()
    }
}

/** 裁剪级别：FULL → COMPACT → MINIMAL。安全字段在三个级别都保留。 */
internal enum class SnapshotDetail(
    val includesOptionalBlocks: Boolean,
    val includesLandmarks: Boolean,
    val includesLongText: Boolean,
    val includesProvenance: Boolean,
    val maxListEntries: Int,
    val maxUnknownEntries: Int,
) {
    FULL(true, true, true, true, 8, 32),
    COMPACT(true, true, false, true, 4, 12),
    MINIMAL(false, false, false, false, 0, 8),
}

private fun shorten(value: String, max: Int): String =
    if (value.length <= max) value else value.substring(0, max) + "..."

/**
 * 极小的确定性 JSON 写出器：固定键顺序、ASCII 之外原样输出（长度按 UTF-8 字节计），
 * 不引入额外序列化依赖。所有浮点在写出前格式化，非有限值写成 null。
 */
internal class MiniJson {
    private val out = StringBuilder(1024)
    private val frames = ArrayDeque<Frame>()
    private var pendingName = false

    private class Frame(var first: Boolean = true)

    fun beginObject() {
        memberPrefix()
        out.append('{')
        frames.addLast(Frame())
    }

    fun endObject() {
        out.append('}')
        frames.removeLast()
    }

    fun beginArray() {
        memberPrefix()
        out.append('[')
        frames.addLast(Frame())
    }

    fun endArray() {
        out.append(']')
        frames.removeLast()
    }

    fun name(name: String) {
        memberPrefix()
        out.append('"')
        escape(name)
        out.append("\":")
        pendingName = true
    }

    fun value(value: String?) {
        memberPrefix()
        if (value == null) out.append("null") else {
            out.append('"')
            escape(value)
            out.append('"')
        }
    }

    fun number(value: Double?, digits: Int) {
        memberPrefix()
        if (value == null || !value.isFinite()) { out.append("null"); return }
        out.append(formatNumber(value, digits))
    }

    fun bool(value: Boolean?) {
        memberPrefix()
        out.append(when (value) { null -> "null"; true -> "true"; false -> "false" })
    }

    private fun memberPrefix() {
        if (pendingName) { pendingName = false; return }
        val frame = frames.lastOrNull() ?: return
        if (!frame.first) out.append(',')
        frame.first = false
    }

    private fun escape(value: String) {
        for (c in value) {
            when (c) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                '\b' -> out.append("\\b")
                '\u000C' -> out.append("\\f")
                else -> if (c.code < 0x20) out.append(String.format(Locale.ROOT, "\\u%04x", c.code)) else out.append(c)
            }
        }
    }

    private fun formatNumber(value: Double, digits: Int): String {
        var text = String.format(Locale.ROOT, "%.${digits}f", value)
        if (text.contains('.')) text = text.trimEnd('0').trimEnd('.')
        if (text.isEmpty() || text == "-0") return "0"
        return text
    }

    override fun toString(): String = out.toString()
}
