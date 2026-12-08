package dev.mibot.runtime.navigation

import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/**
 * 地图渲染模型：把 MBT-MAP/1 的 int8 栅格**一次性**降采样成一张 ARGB 像素表，外加
 * 归一化（0..1，y 向上）的路线/位姿/目标点。
 *
 * 目的对 §16.2 的“不要每帧整幅重绘、点/边控制在千级”：
 * - 像素表只在**地图版本变化时**构建一次，界面把它转成一张 ImageBitmap 直接贴图；
 * - 每帧只画一条 ≤[MAX_PATH_POINTS] 的折线、一个位姿箭头和一个目标点，不存在逐格重绘；
 * - 大图按 [MAX_PIXELS_PER_SIDE] 分块降采样，输出像素数有上限。
 *
 * 纯 JVM：只用 IntArray 与几何，不引用 android.graphics，可在单测里复核颜色与坐标映射。
 */
object MapColors {
    /** 三态颜色（0xAARRGGBB），与表情/控制台的浅色底不冲突。 */
    val UNKNOWN: Int = 0xFF0C1620.toInt()
    val FREE: Int = 0xFF17323D.toInt()
    val OCCUPIED: Int = 0xFFF1F3F2.toInt()
}

/** 归一化点：x、y 都在 0..1，y=0 在地图下缘、y=1 在上缘。 */
data class RenderPoint(val x: Float, val y: Float)

/**
 * 一张可直接贴图的降采样地图。
 *
 * [argb] 行主序，长度 = pixelWidth × pixelHeight；计数是对**采样后**的格子统计，
 * 用于界面显示“已观测/占用”的量级，不是原始格子的精确比例。
 */
data class MapRenderModel(
    val pixelWidth: Int,
    val pixelHeight: Int,
    val argb: IntArray,
    val worldWidthM: Double,
    val worldHeightM: Double,
    /** 地图原点（世界坐标，米），用于把点击的归一化点换回世界坐标。 */
    val originXM: Double,
    val originYM: Double,
    val observedCount: Int,
    val freeCount: Int,
    val occupiedCount: Int,
    val path: List<RenderPoint>,
    val goal: RenderPoint?,
    val pose: RenderPoint?,
    val poseYawDeg: Float?,
) {
    /**
     * 归一化点（0..1，y 向上）→ 世界坐标（米）。用于「在地图上点一个目标再规划」；
     * 只做坐标换算，不判断该格是否空闲——是否可规划由设备侧规划器回答。
     */
    fun worldOf(renderX: Float, renderY: Float): WorldPoint = WorldPoint(
        x = originXM + renderX.coerceIn(0f, 1f).toDouble() * worldWidthM,
        y = originYM + (1.0 - renderY.coerceIn(0f, 1f).toDouble()) * worldHeightM,
    )

    /**
     * 世界坐标 → 归一化点（y 向上）。用于把实时 `nav.path/pose/goal` 画在缓存的地图底图上：
     * 底图只在版本变化时重建，路线/位姿每帧单独画，不需要重画整幅图。
     * 非有限值返回 null（未知就是未知，不画在 (0,0)）。
     */
    fun renderOf(x: Double, y: Double): RenderPoint? {
        if (!x.isFinite() || !y.isFinite() || worldWidthM <= 0 || worldHeightM <= 0) return null
        val rx = (((x - originXM) / worldWidthM).coerceIn(0.0, 1.0)).toFloat()
        val ry = (1.0 - ((y - originYM) / worldHeightM).coerceIn(0.0, 1.0)).toFloat()
        return RenderPoint(rx, ry)
    }
}

object MapRenderModelFactory {
    const val MAX_PIXELS_PER_SIDE = 600
    const val MAX_PATH_POINTS = 1000

    private const val UNKNOWN_BYTE = -1
    private const val FREE_BYTE = 0
    private const val OCCUPIED_BYTE = 100

    /**
     * 构建渲染模型。
     *
     * @param cells 原始格子编码回调：返回 -1/0/100。越界由调用方保证不会发生。
     * @param path 路线路点（世界坐标，米），可为 null；超过 [MAX_PATH_POINTS] 均匀抽稀。
     */
    fun build(
        width: Int,
        height: Int,
        resolutionM: Double,
        originXM: Double,
        originYM: Double,
        cells: (col: Int, row: Int) -> Int,
        path: List<Waypoint>? = null,
        pose: WorldPose? = null,
        goal: WorldPoint? = null,
        maxPixelsPerSide: Int = MAX_PIXELS_PER_SIDE,
    ): MapRenderModel {
        require(width >= 1 && height >= 1) { "grid must be at least 1×1" }
        require(resolutionM.isFinite() && resolutionM > 0) { "resolution must be positive" }
        require(originXM.isFinite() && originYM.isFinite()) { "origin must be finite" }

        val cap = maxPixelsPerSide.coerceIn(1, MAX_PIXELS_PER_SIDE)
        val step = max(1, ceil(max(width, height).toDouble() / cap.toDouble()).toInt())
        val outW = (width + step - 1) / step
        val outH = (height + step - 1) / step
        val argb = IntArray(outW * outH)
        var observed = 0
        var free = 0
        var occupied = 0

        for (py in 0 until outH) {
            for (px in 0 until outW) {
                // 采样块中心格子；边缘块按可用范围收敛，避免越界。
                val cx = min(width - 1, px * step + step / 2)
                val cy = min(height - 1, py * step + step / 2)
                val value = cells(cx, cy)
                val color = when (value) {
                    OCCUPIED_BYTE -> { occupied++; observed++; MapColors.OCCUPIED }
                    FREE_BYTE -> { free++; observed++; MapColors.FREE }
                    else -> MapColors.UNKNOWN
                }
                // 行主序：py=0 对应世界最低 y（地图下缘），界面再把整张贴图按需要翻转。
                argb[py * outW + px] = color
            }
        }

        val worldWidthM = (width.toDouble() * resolutionM)
        val worldHeightM = (height.toDouble() * resolutionM)
        fun normX(x: Double): Float =
            (((x - originXM) / worldWidthM).coerceIn(0.0, 1.0)).toFloat()
        fun normY(y: Double): Float =
            (1.0 - ((y - originYM) / worldHeightM)).coerceIn(0.0, 1.0).toFloat()

        val normalizedPath = path.orEmpty()
            .filter { it.x.isFinite() && it.y.isFinite() }
            .takeCapped(MAX_PATH_POINTS)
            .map { RenderPoint(normX(it.x), normY(it.y)) }

        val normalizedGoal = goal?.takeIf { it.x.isFinite() && it.y.isFinite() }
            ?.let { RenderPoint(normX(it.x), normY(it.y)) }
        val normalizedPose = pose?.takeIf { it.finite }
            ?.let { RenderPoint(normX(it.x), normY(it.y)) }

        return MapRenderModel(
            pixelWidth = outW,
            pixelHeight = outH,
            argb = argb,
            worldWidthM = worldWidthM,
            worldHeightM = worldHeightM,
            originXM = originXM,
            originYM = originYM,
            observedCount = observed,
            freeCount = free,
            occupiedCount = occupied,
            path = normalizedPath,
            goal = normalizedGoal,
            pose = normalizedPose,
            poseYawDeg = pose?.takeIf { it.finite }?.let { Math.toDegrees(it.yaw).toFloat() },
        )
    }

    /** 均匀抽稀到**至多** [max] 个点，保留首尾；绝不因补齐末点而超过上限。 */
    private fun List<Waypoint>.takeCapped(max: Int): List<Waypoint> {
        if (size <= max) return this
        val step = ceil(size.toDouble() / max.toDouble()).toInt()
        val out = ArrayList<Waypoint>(max)
        var i = 0
        while (i < size) {
            out.add(this[i])
            i += step
        }
        if (out.size < max) out.add(this.last())
        else out[out.lastIndex] = this.last()
        return out
    }
}
