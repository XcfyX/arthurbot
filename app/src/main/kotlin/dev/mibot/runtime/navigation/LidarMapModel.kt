package dev.mibot.runtime.navigation

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin

/**
 * LIDAR-MAP/1：ESP 侧 FM1828 局部栅格的只读快照（GET /api/lidar/map）。
 *
 * 协议（已冻结，字段名不得改动）：
 * - 正常 200：`{ok:true, v, boot, rev, width, height, resolutionMm, originId, configured,
 *   fresh, recovered, free, blocked, sweepAt, ageMs, frameRotationDeg, cells}`；
 * - 无新图：`{ok:true, v, boot, rev, unchanged:true}`；
 * - 无地图：`{ok:false, v, boot, reason:"MAP_UNAVAILABLE"}`。
 *
 * `cells` 行优先，先 row0 后 row79，每行 `width` 个字符；`'0'` 未知、`'1'` 射线扫过空闲、
 * `'2'` 命中障碍。格边 [LidarMapFrame.resolutionMm]，`col` 增大 = +X，`row` 增大 = +Y。
 *
 * 本文件是纯 Kotlin（只用 Gson 解析字符串），不引用 Android 类型，可在 JVM 单测直接复核。
 * 严格校验：版本、尺寸、`cells` 长度与字符集任一不符都整帧拒绝（[LidarMapResult.Failed]），
 * 绝不做部分应用，也绝不把非法值补成 0/未知来冒充真实观测。
 */

const val LIDAR_MAP_VERSION = "LIDAR-MAP/1"

/** 上界防护：80×80=6400 的实际取值远低于此，防止畸形响应撑爆内存。 */
const val LIDAR_MAP_MAX_CELLS = 1_000_000

/** 一个格子的三态。字符串协议的 `'0'/'1'/'2'` 一一对应。 */
enum class LidarCell {
    UNKNOWN, FREE, BLOCKED;

    companion object {
        fun of(ch: Char): LidarCell? = when (ch) {
            '0' -> UNKNOWN
            '1' -> FREE
            '2' -> BLOCKED
            else -> null
        }
    }
}

/** 格点索引（col 对应 +X，row 对应 +Y）。 */
data class CellIndex(val col: Int, val row: Int)

/**
 * 雷达在底盘上的安装参数（地图响应里的 `mount` 块）。投影公式与固件一致：
 * `forwardMm` 沿机头、`leftMm` 向左、`yawDeg` 传感器零位相对机头的偏角、
 * `directionSign` 采样方向（+1/-1，0 或无该块表示固件没给安装参数，不画点云）。
 */
data class LidarMount(
    val forwardMm: Double,
    val leftMm: Double,
    val yawDeg: Double,
    val directionSign: Int,
) {
    val valid: Boolean get() = directionSign == 1 || directionSign == -1
}

/** `/api/lidar` 里的一个采样点：原始角（度）与距离（mm）；距离 0 表示无效。 */
data class LidarRay(val angleDeg: Double, val rangeMm: Double)

/** 当前一圈的原始点云；每次都从设备重新取，不缓存跨轮旧点。 */
data class LidarScan(val points: List<LidarRay>)

/**
 * 一帧合法地图。
 *
 * 坐标约定：固件 `FM1828LocalGrid.h` 的 `gridCoord(mm) = floor((mm + 4000) / 100)`，
 * 即 [width]×[resolutionMm] 的网格以 ODOM LOCAL_RESET 原点为中心、覆盖 ±4 m。协议里没有单独
 * 的原点偏移字段，所以这里由 `width × resolutionMm / 2` 推导（80×100 mm 时正好是 4000 mm），
 * 不写死 4000，网格尺寸变化时仍然成立。
 */
data class LidarMapFrame(
    val boot: Long,
    val rev: Long,
    val width: Int,
    val height: Int,
    val resolutionMm: Double,
    val originId: Long?,
    /** false 但 cells 有内容 = 重启后从 flash 恢复的旧图（配合 [recovered]）。 */
    val configured: Boolean,
    val fresh: Boolean,
    val recovered: Boolean,
    val freeCells: Int,
    val blockedCells: Int,
    val sweepAtMs: Long?,
    val ageMs: Long?,
    /** 地图帧相对 ODOM 帧绕原点的旋转：朝向与位置都要减去/转掉此角；无重启时为 0。 */
    val frameRotationDeg: Double,
    /** 雷达安装参数；固件未提供时为 null（地图照常渲染，只是不叠点云）。 */
    val mount: LidarMount?,
    /** 已校验的 `cells` 原串（长度 = width×height，字符只含 0/1/2）。 */
    val cells: String,
) {
    val totalCells: Int get() = width * height

    /** 网格 X 方向的半程（mm），同固件的 `kHalfMm`。 */
    val halfExtentMm: Double get() = halfExtentXMm

    /** X 方向半程：`width × resolution / 2`。旧代码把它也用在 Y 上，非正方形地图会错位。 */
    val halfExtentXMm: Double get() = width * resolutionMm / 2.0

    /** Y 方向半程：`height × resolution / 2`。协议是 80×80 时与 X 相同，但高度改了必须跟着变。 */
    val halfExtentYMm: Double get() = height * resolutionMm / 2.0

    fun cellAt(col: Int, row: Int): LidarCell {
        require(col in 0 until width && row in 0 until height) { "cell ($col,$row) out of ${width}x$height" }
        return LidarCell.of(cells[row * width + col])!!
    }

    /**
     * ODOM 位姿 → 格点。超出网格返回 null，**绝不吸附到最近的格**（不可达就是不可达，
     * 不能画成地图边缘的一格）。X、Y 各用自己的半程，非正方形地图同样正确。
     */
    fun cellOfPose(xMm: Double, yMm: Double): CellIndex? {
        if (!xMm.isFinite() || !yMm.isFinite() || resolutionMm <= 0) return null
        val col = floor((xMm + halfExtentXMm) / resolutionMm).toInt()
        val row = floor((yMm + halfExtentYMm) / resolutionMm).toInt()
        if (col !in 0 until width || row !in 0 until height) return null
        return CellIndex(col, row)
    }

    /** 格心 → 世界坐标（米），供“点选目标再规划”使用；与 [cellOfPose] 严格互逆。 */
    fun worldOfCell(col: Int, row: Int): WorldPoint? {
        if (col !in 0 until width || row !in 0 until height) return null
        return WorldPoint(
            x = ((col + 0.5) * resolutionMm - halfExtentXMm) / 1000.0,
            y = ((row + 0.5) * resolutionMm - halfExtentYMm) / 1000.0,
        )
    }

    /** 机器人在地图帧里的朝向（度，已减去 [frameRotationDeg] 并归一到 0..360）。 */
    fun headingInMapDeg(headingDeg: Double): Double = normalizeDeg(headingDeg - frameRotationDeg)

    /**
     * ODOM 坐标 → 地图帧坐标（mm）。地图帧是 ODOM 帧绕共同原点转 [frameRotationDeg]，
     * 与 [headingInMapDeg] 是同一个刚性变换：方向 θ 映射为 θ − frameRotationDeg。
     * 位姿位置和点云起点都必须走这一步，否则非 0 旋转时点云整体偏离格图。
     */
    fun mapFramePoint(xMm: Double, yMm: Double): Pair<Double, Double> {
        if (!xMm.isFinite() || !yMm.isFinite() || frameRotationDeg == 0.0) return xMm to yMm
        val r = Math.toRadians(frameRotationDeg)
        val c = cos(r)
        val s = sin(r)
        return (xMm * c + yMm * s) to (-xMm * s + yMm * c)
    }

    /**
     * `/api/odom` 位姿与这帧地图是否同一 ODOM 世代。`boot`/`originId` 任一缺失或不等即不画：
     * 拿旧世代的位姿叠加新地图，等于把点云画在一个它从未所在的位置上。
     */
    fun sameGeneration(pose: OdomPose): Boolean =
        boot > 0L && originId != null && originId > 0L &&
            pose.boot == boot && pose.originId == originId
}

/** 角度归一到 [0,360)。 */
fun normalizeDeg(deg: Double): Double {
    if (!deg.isFinite()) return 0.0
    val r = deg % 360.0
    return if (r < 0) r + 360.0 else r
}

/** 与固件 `kRayMaxMm` 一致：≥3500 mm 的采样视为无效，不投影。 */
const val LIDAR_RAY_MAX_MM = 3500.0

/**
 * 把「当前一圈」原始点云投影到地图归一化坐标（0..1，y 向上），公式与固件一致：
 *
 * ```
 * h  = headingDeg 转弧度                    // 地图帧：headingInMapDeg（已在 ODOM 上减去 frameRotationDeg）
 * (xMm,yMm) = mapFramePoint(...)            // 位姿位置同一刚性变换；frameRotationDeg=0 时不变
 * sx = xMm + cos(h)*forwardMm − sin(h)*leftMm
 * sy = yMm + sin(h)*forwardMm + cos(h)*leftMm
 * θi = h + (yawDeg + directionSign*原始角) * π/180
 * px = sx + range*cos(θi),  py = sy + range*sin(θi)
 * ```
 *
 * 位姿与地图必须同一 ODOM 世代（`boot`/`originId` 一致），否则不画（[LidarMapFrame.sameGeneration]）。
 * `range==0` 或 `>=3500` 的点丢弃；落在 `width×height` 网格外的点也不画（不吸附到边缘）。
 * X/Y 各用自己方向的半程，非正方形地图也正确。只做几何换算，纯函数，可在 JVM 单测复核。
 */
object LidarPointCloud {
    fun project(
        frame: LidarMapFrame,
        mount: LidarMount?,
        pose: OdomPose?,
        scan: LidarScan?,
    ): List<RenderPoint> {
        if (mount == null || !mount.valid || pose == null || scan == null) return emptyList()
        if (!pose.xMm.isFinite() || !pose.yMm.isFinite() || !pose.headingDeg.isFinite()) return emptyList()
        if (frame.resolutionMm <= 0 || frame.width <= 0 || frame.height <= 0) return emptyList()
        // 位姿必须与地图是同一次 ESP 启动、同一个 LOCAL_RESET 原点，否则点云没有可信落点。
        if (!frame.sameGeneration(pose)) return emptyList()
        // map frame = ODOM frame rotated by −frameRotationDeg: both the heading and the
        // pose position take that same rigid transform (see LidarMapFrame.mapFramePoint).
        val h = Math.toRadians(frame.headingInMapDeg(pose.headingDeg))
        val (poseX, poseY) = frame.mapFramePoint(pose.xMm, pose.yMm)
        val startX = poseX + cos(h) * mount.forwardMm - sin(h) * mount.leftMm
        val startY = poseY + sin(h) * mount.forwardMm + cos(h) * mount.leftMm
        val widthMm = frame.width * frame.resolutionMm
        val heightMm = frame.height * frame.resolutionMm
        // Each axis uses its own half extent; width×resolution/2 is only right when height == width.
        val halfX = frame.halfExtentXMm
        val halfY = frame.halfExtentYMm
        val out = ArrayList<RenderPoint>(scan.points.size)
        for (p in scan.points) {
            if (!p.angleDeg.isFinite() || !p.rangeMm.isFinite()) continue
            if (p.rangeMm <= 0.0 || p.rangeMm >= LIDAR_RAY_MAX_MM) continue
            val theta = h + Math.toRadians(mount.yawDeg + mount.directionSign * p.angleDeg)
            val px = startX + p.rangeMm * cos(theta)
            val py = startY + p.rangeMm * sin(theta)
            val nx = (px + halfX) / widthMm
            val ny = 1.0 - (py + halfY) / heightMm
            if (nx !in 0.0..1.0 || ny !in 0.0..1.0) continue
            out += RenderPoint(nx.toFloat(), ny.toFloat())
        }
        return out
    }
}

/**
 * 实时地图轮询策略（纯函数，界面与单测共用）。
 *
 * 每 [INTERVAL_MS] 取一轮：ODOM 位姿 → 当前圈点云 → 地图（带上次 rev）。
 * 只有 [LidarMapResult.Frame] 是新图、需要重绘；`unchanged`、无地图和失败只更新状态文案，
 * 下一轮仍带已知 rev，避免设备把同一份图重复整包发回。
 */
object LidarLivePolling {
    /** 1 s 一轮（需求允许 0.5–1 s；80×80 字符串每轮约 6.4 KB，取 1 s 兼顾实时性与带宽）。 */
    const val INTERVAL_MS = 1_000L

    /** 下一轮 `?rev=` 的取值：拿到帧或 `unchanged` 用回报的 rev，失败沿用上次已知 rev。 */
    fun nextRev(result: LidarMapResult, previousRev: Long?): Long? = when (result) {
        is LidarMapResult.Frame -> result.map.rev
        is LidarMapResult.Unchanged -> result.rev
        else -> previousRev
    }
}

/** 一次 LIDAR-MAP/1 请求的解析结果。任何失败都必须由界面显示，不静默吞掉。 */
sealed interface LidarMapResult {
    data class Frame(val map: LidarMapFrame) : LidarMapResult

    /** `?rev=` 与设备当前版本一致且没有新图：不重绘。 */
    data class Unchanged(val rev: Long, val boot: Long?) : LidarMapResult

    /** `ok:false`：设备自己说没有地图（如从未扫过 / 存储不可用）。 */
    data class Unavailable(val reason: String, val boot: Long?) : LidarMapResult

    data class Failed(val code: String, val detail: String) : LidarMapResult
}

/**
 * 这一回合是否需要重绘画布：只有携带完整格子的 [LidarMapResult.Frame] 才是新图；
 * `unchanged`（rev 未变）、无地图、失败都只更新状态文案，不重画整幅。
 */
fun LidarMapResult.requiresRedraw(): Boolean = this is LidarMapResult.Frame

/** 界面上要显示的实时地图状态（与网络/解析结果一一对应，不合并成一句“暂无地图”）。 */
sealed interface LidarMapStatus {
    data class Ok(val rev: Long, val unchanged: Boolean, val ageMs: Long?) : LidarMapStatus
    data class NotServed(val detail: String) : LidarMapStatus
    data class Unavailable(val reason: String) : LidarMapStatus
    data class Invalid(val detail: String) : LidarMapStatus
    data class Transport(val detail: String) : LidarMapStatus
    data class HttpError(val code: String, val detail: String) : LidarMapStatus
}

/** 把人看得懂的一句状态文案放在纯函数里，界面与单测共用同一份。 */
fun LidarMapStatus.describe(): String = when (this) {
    is LidarMapStatus.Ok ->
        "实时地图 rev $rev" + if (unchanged) "（无新数据）" else ""
    is LidarMapStatus.NotServed -> "固件未提供 /api/lidar/map（HTTP 404）"
    is LidarMapStatus.Unavailable -> "设备没有可用地图（$reason）"
    is LidarMapStatus.Invalid -> "地图解析失败：$detail"
    is LidarMapStatus.Transport -> "地图读取失败：连接或超时（$detail）"
    is LidarMapStatus.HttpError -> "地图请求失败：$code${if (detail.isBlank()) "" else " · $detail"}"
}

/** LIDAR-MAP/1 解析器。纯函数，结构问题一律 [LidarMapResult.Failed]，不抛异常。 */
object LidarMapJson {

    fun parse(text: String): LidarMapResult {
        val root = try {
            JsonParser.parseString(text).asJsonObject
        } catch (e: RuntimeException) {
            return LidarMapResult.Failed(NavFailureCodes.BAD_RESPONSE, "响应不是 JSON")
        }
        val version = root.string("v")
        if (version != LIDAR_MAP_VERSION) {
            return LidarMapResult.Failed(
                NavFailureCodes.UNSUPPORTED_MAP,
                "版本 ${version ?: "缺失"}，期望 $LIDAR_MAP_VERSION",
            )
        }
        val boot = root.long("boot")
        if (root.boolean("ok") != true) {
            val reason = root.string("reason") ?: "MAP_UNAVAILABLE"
            return LidarMapResult.Unavailable(reason, boot)
        }
        val rev = root.long("rev")
            ?: return LidarMapResult.Failed(NavFailureCodes.BAD_RESPONSE, "缺少 rev")
        if (rev < 0) return LidarMapResult.Failed(NavFailureCodes.BAD_RESPONSE, "rev 非法：$rev")
        if (root.boolean("unchanged") == true) return LidarMapResult.Unchanged(rev, boot)

        val width = root.int("width")
            ?: return LidarMapResult.Failed(NavFailureCodes.BAD_RESPONSE, "缺少 width")
        val height = root.int("height")
            ?: return LidarMapResult.Failed(NavFailureCodes.BAD_RESPONSE, "缺少 height")
        if (width <= 0 || height <= 0) {
            return LidarMapResult.Failed(NavFailureCodes.BAD_RESPONSE, "尺寸非法：${width}×$height")
        }
        val total = width.toLong() * height.toLong()
        if (total > LIDAR_MAP_MAX_CELLS) {
            return LidarMapResult.Failed(
                NavFailureCodes.INVALID_LIDAR_MAP,
                "尺寸 ${width}×$height 超过上限 $LIDAR_MAP_MAX_CELLS 格",
            )
        }
        val resolutionMm = root.number("resolutionMm")
            ?: return LidarMapResult.Failed(NavFailureCodes.BAD_RESPONSE, "缺少 resolutionMm")
        if (!resolutionMm.isFinite() || resolutionMm <= 0 || resolutionMm > 10_000) {
            return LidarMapResult.Failed(
                NavFailureCodes.INVALID_LIDAR_MAP, "resolutionMm 非法：$resolutionMm",
            )
        }
        val cells = root.string("cells")
            ?: return LidarMapResult.Failed(NavFailureCodes.BAD_RESPONSE, "缺少 cells 字符串")
        if (cells.length.toLong() != total) {
            return LidarMapResult.Failed(
                NavFailureCodes.INVALID_LIDAR_MAP,
                "cells 长度 ${cells.length} 与 ${width}×$height=$total 不符",
            )
        }
        val badAt = cells.indexOfFirst { LidarCell.of(it) == null }
        if (badAt >= 0) {
            return LidarMapResult.Failed(
                NavFailureCodes.INVALID_LIDAR_MAP,
                "cells 第 $badAt 个字符非法：'${cells[badAt]}'（只允许 0/1/2）",
            )
        }
        val rotation = root.number("frameRotationDeg") ?: 0.0
        if (!rotation.isFinite()) {
            return LidarMapResult.Failed(
                NavFailureCodes.INVALID_LIDAR_MAP, "frameRotationDeg 非法：$rotation",
            )
        }
        // mount 只影响点云叠加：缺字段或数值不全时按“没有安装参数”处理，地图本身照常渲染。
        val mount = root.obj("mount")?.let { m ->
            val forward = m.number("forwardMm") ?: return@let null
            val left = m.number("leftMm") ?: return@let null
            val yaw = m.number("yawDeg") ?: return@let null
            val sign = m.int("directionSign") ?: return@let null
            if (!forward.isFinite() || !left.isFinite() || !yaw.isFinite()) null
            else LidarMount(forward, left, yaw, sign)
        }
        return LidarMapResult.Frame(
            LidarMapFrame(
                boot = boot ?: 0L,
                rev = rev,
                width = width,
                height = height,
                resolutionMm = resolutionMm,
                originId = root.long("originId"),
                configured = root.boolean("configured") ?: false,
                fresh = root.boolean("fresh") ?: false,
                recovered = root.boolean("recovered") ?: false,
                freeCells = root.int("free")?.coerceAtLeast(0) ?: 0,
                blockedCells = root.int("blocked")?.coerceAtLeast(0) ?: 0,
                sweepAtMs = root.long("sweepAt"),
                ageMs = root.long("ageMs"),
                frameRotationDeg = rotation,
                mount = mount,
                cells = cells,
            ),
        )
    }

    private fun JsonObject.string(name: String): String? =
        (get(name) as? JsonPrimitive)?.takeIf { it.isString }?.asString

    private fun JsonObject.number(name: String): Double? =
        (get(name) as? JsonPrimitive)?.takeIf { it.isNumber }?.asDouble

    private fun JsonObject.int(name: String): Int? =
        (get(name) as? JsonPrimitive)?.takeIf { it.isNumber }?.asInt

    private fun JsonObject.long(name: String): Long? =
        (get(name) as? JsonPrimitive)?.takeIf { it.isNumber }?.asLong

    private fun JsonObject.boolean(name: String): Boolean? =
        (get(name) as? JsonPrimitive)?.takeIf { it.isBoolean }?.asBoolean

    private fun JsonObject.obj(name: String): JsonObject? = get(name) as? JsonObject
}

/**
 * `GET /api/lidar` 解析：只取 `points:[[原始角, 距离mm], ...]`。
 *
 * 每一轮都重新取、不缓存；`ok:false`、缺 `points` 或整段不是 JSON 时返回 null（不画点云）。
 * 单个点的形状不对就跳过该点，不影响其余点——点云只是观测叠加，绝不能因为它拖垮地图。
 */
object LidarScanJson {
    fun parse(text: String): LidarScan? {
        val root = try {
            JsonParser.parseString(text).asJsonObject
        } catch (_: RuntimeException) {
            return null
        }
        if (root.boolean("ok") != true) return null
        val array = root.get("points") as? JsonArray ?: return null
        val points = ArrayList<LidarRay>(array.size())
        for (element in array) {
            val pair = element as? JsonArray ?: continue
            if (pair.size() < 2) continue
            val angle = (pair[0] as? JsonPrimitive)?.takeIf { it.isNumber }?.asDouble ?: continue
            val range = (pair[1] as? JsonPrimitive)?.takeIf { it.isNumber }?.asDouble ?: continue
            if (!angle.isFinite() || !range.isFinite()) continue
            points += LidarRay(angle, range)
        }
        return LidarScan(points)
    }

    private fun JsonObject.boolean(name: String): Boolean? =
        (get(name) as? JsonPrimitive)?.takeIf { it.isBoolean }?.asBoolean
}

/**
 * `GET /api/lidar/map/info` 的只读摘要（WP-A2 段末等待用）。
 *
 * [scanFresh] 是固件判定的“最后一圈年轻”（info 里叫 `fresh`，与 LIDAR-MAP/1 的
 * `scanFresh` 同一语义）；[acceptedSweeps] 是本次激光会话已整合的圈数。
 * 字段缺失或 `ok:false` 一律返回 null，不拿 0 冒充“没有扫描”。
 */
data class LidarMapInfo(
    val acceptedSweeps: Long,
    val scanFresh: Boolean,
    val boot: Long? = null,
    val originId: Long? = null,
    val sweepAtMs: Long? = null,
    val ageMs: Long? = null,
)

/** `/api/lidar/map/info` 解析器：纯函数，结构问题返回 null。 */
object LidarMapInfoJson {
    fun parse(text: String): LidarMapInfo? {
        val root = try {
            JsonParser.parseString(text).asJsonObject
        } catch (_: RuntimeException) {
            return null
        }
        if (root.boolean("ok") != true) return null
        val sweeps = root.long("acceptedSweeps") ?: return null
        if (sweeps < 0L) return null
        val fresh = root.boolean("scanFresh") ?: root.boolean("fresh") ?: false
        return LidarMapInfo(
            acceptedSweeps = sweeps,
            scanFresh = fresh,
            boot = root.long("boot"),
            originId = root.long("originId"),
            sweepAtMs = root.long("sweepAt"),
            ageMs = root.long("ageMs"),
        )
    }

    private fun JsonObject.long(name: String): Long? =
        (get(name) as? JsonPrimitive)?.takeIf { it.isNumber }?.asLong

    private fun JsonObject.boolean(name: String): Boolean? =
        (get(name) as? JsonPrimitive)?.takeIf { it.isBoolean }?.asBoolean
}

/** `/api/odom` 里画面需要的位姿（mm / 度）。 */data class OdomPose(
    val xMm: Double,
    val yMm: Double,
    val headingDeg: Double,
    val boot: Long?,
    val originId: Long?,
    val ageMs: Long?,
    /**
     * Firmware monotonic sample tick (`millis()`, the same clock as `/api/lidar`
     * `sweepAt`). The old UI parser dropped it; exploration needs it to compare
     * pose age with the sweep without mixing ESP ticks and Android elapsed time.
     * Null means the field was absent, not zero.
     */
    val sampledAtMs: Long? = null,
)

/**
 * `/api/odom` 位姿解析：`ok:true` 且 xMm/yMm/headingDeg 三个数值都有限才返回，否则 null
 * （未知就是未知，不拿 0 冒充原点）。`valid:false` 或 `result` 不是 ODOMETRY 时同样作废。
 */
object OdomPoseJson {
    fun parse(text: String): OdomPose? {
        val root = try {
            JsonParser.parseString(text).asJsonObject
        } catch (_: RuntimeException) {
            return null
        }
        if (root.boolean("ok") != true) return null
        val result = root.string("result")
        if (result != null && result != "ODOMETRY") return null
        if (root.boolean("valid") == false) return null
        val x = root.number("xMm") ?: return null
        val y = root.number("yMm") ?: return null
        val heading = root.number("headingDeg") ?: return null
        if (!x.isFinite() || !y.isFinite() || !heading.isFinite()) return null
        return OdomPose(
            xMm = x,
            yMm = y,
            headingDeg = heading,
            boot = root.long("boot"),
            originId = root.long("originId"),
            ageMs = root.long("ageMs"),
            sampledAtMs = root.long("sampledAtMs"),
        )
    }

    private fun JsonObject.string(name: String): String? =
        (get(name) as? JsonPrimitive)?.takeIf { it.isString }?.asString

    private fun JsonObject.number(name: String): Double? =
        (get(name) as? JsonPrimitive)?.takeIf { it.isNumber }?.asDouble

    private fun JsonObject.long(name: String): Long? =
        (get(name) as? JsonPrimitive)?.takeIf { it.isNumber }?.asLong

    private fun JsonObject.boolean(name: String): Boolean? =
        (get(name) as? JsonPrimitive)?.takeIf { it.isBoolean }?.asBoolean
}
