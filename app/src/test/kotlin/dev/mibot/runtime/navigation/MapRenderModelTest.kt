package dev.mibot.runtime.navigation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 地图渲染模型的纯 JVM 复核：颜色三态、降采样上限、坐标归一化、以及“点/边控制在千级”。
 */
class MapRenderModelTest {

    private fun buildModel(
        width: Int, height: Int, resolution: Double,
        originX: Double = 0.0, originY: Double = 0.0,
        body: (Int, Int) -> Int,
        path: List<Waypoint>? = null,
        pose: WorldPose? = null,
        goal: WorldPoint? = null,
        cap: Int = MapRenderModelFactory.MAX_PIXELS_PER_SIDE,
    ) = MapRenderModelFactory.build(width, height, resolution, originX, originY, body, path, pose, goal, cap)

    @Test fun `three bytes map to three colours and are counted`() {
        // 3×2 网格：一行未知、一行占用、一行空闲（行主序）。
        val model = buildModel(3, 3, 0.05, body = { _, row ->
            when (row) { 0 -> -1; 1 -> 100; else -> 0 }
        })
        assertEquals(3, model.pixelWidth)
        assertEquals(3, model.pixelHeight)
        assertEquals(MapColors.UNKNOWN, model.argb[0])
        assertEquals(MapColors.OCCUPIED, model.argb[3])
        assertEquals(MapColors.FREE, model.argb[6])
        assertEquals(3, model.occupiedCount)
        assertEquals(3, model.freeCount)
        assertEquals(6, model.observedCount)
    }

    @Test fun `an unknown byte is never treated as free`() {
        val model = buildModel(2, 2, 0.05, body = { _, _ -> 7 }) // 非三态值一律按未知处理
        assertEquals(0, model.observedCount)
        assertEquals(MapColors.UNKNOWN, model.argb[0])
    }

    @Test fun `a large grid is downsampled to the pixel cap`() {
        val model = buildModel(5000, 5000, 0.02, body = { _, _ -> 0 })
        assertTrue(model.pixelWidth <= MapRenderModelFactory.MAX_PIXELS_PER_SIDE)
        assertTrue(model.pixelHeight <= MapRenderModelFactory.MAX_PIXELS_PER_SIDE)
        assertEquals(5000 * 0.02, model.worldWidthM, 1e-9)
    }

    @Test fun `world coordinates normalise with y up`() {
        // 10 m × 10 m 地图，原点 (0,0)；世界 (5,5) 应落在画面中心附近。
        val model = buildModel(200, 200, 0.05, body = { _, _ -> 0 }, pose = WorldPose(5.0, 5.0, 0.0))
        assertEquals(0.5f, model.pose!!.x, 1e-3f)
        assertEquals(0.5f, model.pose!!.y, 1e-3f)
    }

    @Test fun `a pose below the origin normalises to the bottom edge`() {
        val model = buildModel(100, 100, 0.05, originX = -2.5, originY = -2.5,
            body = { _, _ -> 0 }, pose = WorldPose(-2.4, -2.4, 0.0))
        assertEquals(0.02f, model.pose!!.x, 2e-3f)
        assertEquals(0.98f, model.pose!!.y, 2e-3f)
    }

    @Test fun `a path longer than the cap is thinned and kept under it`() {
        val dense = (0 until 5000).map { Waypoint(it * 0.01, it * 0.01) }
        val model = buildModel(400, 400, 0.05,
            originX = 0.0, originY = 0.0, body = { _, _ -> 0 }, path = dense)
        assertTrue(model.path.size <= MapRenderModelFactory.MAX_PATH_POINTS)
        // 抽稀仍保留首尾，路线形状不会被截断成半截。
        assertEquals(0.0f, model.path.first().x, 1e-6f)
        // 末点按 8.5 m 的世界坐标归一化（0–1 范围内被夹到上缘）。
        assertTrue(model.path.last().x >= 0.99f)
    }

    @Test fun `a null pose goal and path render as absent`() {
        val model = buildModel(10, 10, 0.05, body = { _, _ -> -1 })
        assertNull(model.pose)
        assertNull(model.goal)
        assertTrue(model.path.isEmpty())
    }

    @Test fun `a tapped point converts back to world metres`() {
        // 200 格 × 0.05 m = 10 m，原点 (-2.5,-2.5)。
        val model = buildModel(200, 200, 0.05, originX = -2.5, originY = -2.5, body = { _, _ -> 0 })
        val centre = model.worldOf(0.5f, 0.5f)
        assertEquals(2.5, centre.x, 1e-6)
        assertEquals(2.5, centre.y, 1e-6)
        // y 归一化是向上的，所以贴底边的点世界 y 最小。
        val bottom = model.worldOf(0.5f, 1.0f)
        assertEquals(-2.5, bottom.y, 1e-6)
        // 越界的点击被夹在地图范围内，不会算出一个地图外的目标。
        val outside = model.worldOf(2.0f, -1.0f)
        assertEquals(7.5, outside.x, 1e-6)
        assertEquals(7.5, outside.y, 1e-6)
    }

    @Test fun `render of a live world point matches the cached base map`() {
        val model = buildModel(200, 200, 0.05, originX = -2.5, originY = -2.5, body = { _, _ -> 0 })
        val p = model.renderOf(2.5, 2.5)!!
        assertEquals(0.5f, p.x, 1e-6f)
        assertEquals(0.5f, p.y, 1e-6f)
        // 与 build() 时的位姿归一化一致：同一点得到同一个结果。
        val built = buildModel(200, 200, 0.05, originX = -2.5, originY = -2.5,
            body = { _, _ -> 0 }, pose = WorldPose(2.5, 2.5, 0.0))
        assertEquals(built.pose!!.x, p.x, 1e-6f)
        assertEquals(built.pose!!.y, p.y, 1e-6f)
        // 非有限值不落到 (0,0)。
        assertNull(model.renderOf(Double.NaN, 1.0))
    }
}
