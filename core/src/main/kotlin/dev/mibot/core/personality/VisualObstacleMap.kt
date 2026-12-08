package dev.mibot.core.personality

import dev.mibot.core.navigation.mapping.OccupancyGrid
import kotlin.math.*

/**
 * 多模态视觉识别到的低矮小障碍物（激光雷达扫不到的拖鞋、数据线、袜子、门槛、小杂物等）。
 * 不用于“一刀切拒绝运动”，而是结合单目地平面测距 + 当前位姿 + 云台偏航角投影进导航地图，
 * 让 A* 路径规划器直接绕开。
 */
data class VisualLowObstacleObservation(
    val label: String,
    /** 归一化画面水平位置 0.0(最左) ~ 1.0(最右)，0.5 为正中。 */
    val centerX: Double,
    /** 归一化画面底边位置 0.0(最顶) ~ 1.0(最底/贴近车头地面)。 */
    val bottomY: Double,
    /** 大模型结合透视估算的距离（米），可选；会与几何地平面测距融合。 */
    val estimatedDistanceM: Double? = null,
    /** 障碍物估算半径（米），默认 0.10m。 */
    val radiusM: Double = 0.10,
)

data class ProjectedVisualObstacle(
    val id: String,
    val label: String,
    val worldXM: Double,
    val worldYM: Double,
    val radiusM: Double,
    val observedAtMs: Long,
    val expiresAtMs: Long,
)

data class CameraGroundGeometry(
    /** 手机摄像头离地高度（米）。 */
    val cameraHeightM: Double = 0.22,
    /** 水平视场角（度）。 */
    val hfovDeg: Double = 68.0,
    /** 垂直视场角（度）。 */
    val vfovDeg: Double = 52.0,
    /** 摄像头相对水平面的下倾角（度）。 */
    val pitchDownDeg: Double = 12.0,
)

/**
 * 带 TTL 自动过期的临时视觉低矮障碍物图层：
 * - 绝不永久写死进用户的「宿舍」雷达原图；
 * - 规划路径时叠加到临时 OccupancyGrid 副本，让 A* 自动绕行；
 * - 同一位置重复识别自动去重刷新有效期。
 */
class VisualObstacleMap(
    private val geometry: CameraGroundGeometry = CameraGroundGeometry(),
    private val defaultTtlMs: Long = 180_000L,
    private val mergeRadiusM: Double = 0.18,
    private val maxEntries: Int = 32,
) {
    private val entries = mutableListOf<ProjectedVisualObstacle>()

    /** 单目地平面测距 + 大模型距离交叉融合，并投影到世界坐标。 */
    fun estimateDistanceM(obs: VisualLowObstacleObservation): Double {
        val by = obs.bottomY.coerceIn(0.35, 0.99)
        val downAngleDeg = geometry.pitchDownDeg + (by - 0.5) * geometry.vfovDeg
        val geomDist = if (downAngleDeg > 3.0) {
            (geometry.cameraHeightM / tan(Math.toRadians(downAngleDeg))).coerceIn(0.20, 2.60)
        } else null

        val llmDist = obs.estimatedDistanceM?.takeIf { it.isFinite() && it in 0.18..2.60 }
        return when {
            geomDist != null && llmDist != null -> (0.55 * geomDist + 0.45 * llmDist).coerceIn(0.20, 2.50)
            geomDist != null -> geomDist.coerceIn(0.20, 2.50)
            llmDist != null -> llmDist.coerceIn(0.20, 2.50)
            else -> 0.85
        }
    }

    /** 相对云台朝向的水平方位角（弧度，正值 = 向左）。 */
    fun cameraBearingRad(centerX: Double): Double {
        val cx = centerX.coerceIn(0.0, 1.0)
        val deg = (0.5 - cx) * geometry.hfovDeg
        return Math.toRadians(deg)
    }

    @Synchronized
    fun recordObservations(
        observations: List<VisualLowObstacleObservation>,
        robotXM: Double,
        robotYM: Double,
        robotYawRad: Double,
        gimbalYawDeg: Double,
        nowMs: Long,
    ): List<ProjectedVisualObstacle> {
        pruneLocked(nowMs)
        if (!robotXM.isFinite() || !robotYM.isFinite() || !robotYawRad.isFinite()) return emptyList()
        val gimbalRad = Math.toRadians(gimbalYawDeg.takeIf { it.isFinite() } ?: 0.0)
        val added = mutableListOf<ProjectedVisualObstacle>()

        for (obs in observations) {
            if (obs.label.isBlank()) continue
            val dist = estimateDistanceM(obs)
            val bearing = cameraBearingRad(obs.centerX)
            val worldAngle = robotYawRad + gimbalRad + bearing
            val wx = robotXM + dist * cos(worldAngle)
            val wy = robotYM + dist * sin(worldAngle)
            val radius = obs.radiusM.takeIf { it.isFinite() }?.coerceIn(0.05, 0.35) ?: 0.10

            val existingIdx = entries.indexOfFirst { hypot(it.worldXM - wx, it.worldYM - wy) <= mergeRadiusM }
            val projected = ProjectedVisualObstacle(
                id = if (existingIdx >= 0) entries[existingIdx].id else "vobs_${nowMs}_${entries.size + 1}",
                label = obs.label.trim().take(24),
                worldXM = if (existingIdx >= 0) (entries[existingIdx].worldXM + wx) * 0.5 else wx,
                worldYM = if (existingIdx >= 0) (entries[existingIdx].worldYM + wy) * 0.5 else wy,
                radiusM = if (existingIdx >= 0) maxOf(entries[existingIdx].radiusM, radius) else radius,
                observedAtMs = nowMs,
                expiresAtMs = nowMs + defaultTtlMs,
            )
            if (existingIdx >= 0) entries[existingIdx] = projected else entries += projected
            added += projected
        }
        if (entries.size > maxEntries) {
            entries.sortByDescending { it.observedAtMs }
            while (entries.size > maxEntries) entries.removeAt(entries.lastIndex)
        }
        return added
    }

    @Synchronized
    fun recordWorldObstacle(
        label: String,
        worldXM: Double,
        worldYM: Double,
        radiusM: Double = 0.16,
        nowMs: Long,
        ttlMs: Long = defaultTtlMs,
    ): ProjectedVisualObstacle? {
        pruneLocked(nowMs)
        if (label.isBlank() || !worldXM.isFinite() || !worldYM.isFinite()) return null
        val r = radiusM.takeIf { it.isFinite() }?.coerceIn(0.06, 0.35) ?: 0.16
        val existingIdx = entries.indexOfFirst { hypot(it.worldXM - worldXM, it.worldYM - worldYM) <= mergeRadiusM }
        val projected = ProjectedVisualObstacle(
            id = if (existingIdx >= 0) entries[existingIdx].id else "cobs_${nowMs}_${entries.size + 1}",
            label = label.trim().take(24),
            worldXM = if (existingIdx >= 0) (entries[existingIdx].worldXM + worldXM) * 0.5 else worldXM,
            worldYM = if (existingIdx >= 0) (entries[existingIdx].worldYM + worldYM) * 0.5 else worldYM,
            radiusM = if (existingIdx >= 0) maxOf(entries[existingIdx].radiusM, r) else r,
            observedAtMs = nowMs,
            expiresAtMs = nowMs + ttlMs,
        )
        if (existingIdx >= 0) entries[existingIdx] = projected else entries += projected
        if (entries.size > maxEntries) {
            entries.sortByDescending { it.observedAtMs }
            while (entries.size > maxEntries) entries.removeAt(entries.lastIndex)
        }
        return projected
    }

    @Synchronized
    fun activeObstacles(nowMs: Long): List<ProjectedVisualObstacle> {
        pruneLocked(nowMs)
        return entries.toList()
    }

    @Synchronized
    fun clear() {
        entries.clear()
    }

    /**
     * 把当前有效的低矮视觉障碍物叠加到临时 OccupancyGrid 副本上，供 A* 自动绕行，
     * 绝不修改原始雷达地图。
     */
    fun overlayOnto(base: OccupancyGrid, nowMs: Long): OccupancyGrid {
        val active = activeObstacles(nowMs)
        if (active.isEmpty()) return base
        val payload = base.exportInt8()
        val width = base.width
        val height = base.height
        val res = base.resolutionM
        for (obs in active) {
            val center = base.worldToCell(obs.worldXM, obs.worldYM) ?: continue
            val cellRadius = ceil(obs.radiusM / res).toInt().coerceIn(1, 8)
            for (dy in -cellRadius..cellRadius) {
                for (dx in -cellRadius..cellRadius) {
                    if (dx * dx + dy * dy > cellRadius * cellRadius) continue
                    val cx = center.x + dx
                    val cy = center.y + dy
                    if (cx in 0 until width && cy in 0 until height) {
                        payload[cy * width + cx] = 100
                    }
                }
            }
        }
        return OccupancyGrid.fromInt8(
            width = width,
            height = height,
            resolutionM = res,
            originXM = base.originXM,
            originYM = base.originYM,
            payload = payload,
        )
    }

    /**
     * 仅检查“是否真的贴脸堵在车头正前方 32cm、±22° 内”，用于防止单步盲目直冲 MoveCm；
     * 对于带 A* 避障的 Goto/Explore 绝不拦截。
     */
    fun immediateBumperBlocker(
        robotXM: Double,
        robotYM: Double,
        robotYawRad: Double,
        nowMs: Long,
        maxDistM: Double = 0.32,
        halfConeDeg: Double = 22.0,
    ): ProjectedVisualObstacle? {
        val active = activeObstacles(nowMs)
        val halfConeRad = Math.toRadians(halfConeDeg)
        return active.firstOrNull { obs ->
            val dx = obs.worldXM - robotXM
            val dy = obs.worldYM - robotYM
            val dist = hypot(dx, dy) - obs.radiusM
            if (dist > maxDistM) return@firstOrNull false
            val angle = atan2(dy, dx)
            val diff = atan2(sin(angle - robotYawRad), cos(angle - robotYawRad))
            abs(diff) <= halfConeRad
        }
    }

    private fun pruneLocked(nowMs: Long) {
        entries.removeAll { it.expiresAtMs <= nowMs }
    }
}
