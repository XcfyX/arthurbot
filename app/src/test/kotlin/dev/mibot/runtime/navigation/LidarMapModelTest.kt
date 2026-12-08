package dev.mibot.runtime.navigation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * LIDAR-MAP/1 客户端解析与坐标换算的纯 JVM 复核。
 *
 * 覆盖：正常帧、unchanged、MAP_UNAVAILABLE、非法版本/长度/字符（整帧拒绝）、
 * rev 未变不重绘、frameRotation 角度换算、ODOM 位姿落格与越界不吸附、状态文案互不混淆。
 */
class LidarMapModelTest {

    private val side = 80

    /** 与 [frameJson] 默认的 `boot=9`/`originId=3` 同一 ODOM 世代的位姿。 */
    private fun odomPose(xMm: Double = 0.0, yMm: Double = 0.0, headingDeg: Double = 0.0) =
        OdomPose(xMm, yMm, headingDeg, boot = 9L, originId = 3L, ageMs = 120L)

    /** 全空闲的 80×80 图；[marks] 是 (index, char) 覆盖点，index 为行优先序号。 */
    private fun cells(vararg marks: Pair<Int, Char>): String {
        val b = StringBuilder("1".repeat(side * side))
        for ((i, ch) in marks) b.setCharAt(i, ch)
        return b.toString()
    }

    private fun frameJson(
        rev: Long = 7,
        width: Int = side,
        height: Int = side,
        cells: String = cells(),
        mount: String? = null,
        extra: String = "\"resolutionMm\":100,\"originId\":3,\"configured\":true,\"fresh\":true," +
            "\"recovered\":false,\"free\":12,\"blocked\":2,\"sweepAt\":1000,\"ageMs\":250," +
            "\"frameRotationDeg\":0,",
    ): String =
        """{"ok":true,"v":"LIDAR-MAP/1","boot":9,"rev":$rev,"width":$width,"height":$height,""" +
            extra + (mount?.let { "\"mount\":$it," } ?: "") + """"cells":"$cells"}"""

    @Test
    fun `parses a normal frame with all metadata`() {
        val text = frameJson(rev = 42, cells = cells(0 to '0', 1 to '2'))
        val out = LidarMapJson.parse(text)
        assertTrue(out is LidarMapResult.Frame)
        val map = (out as LidarMapResult.Frame).map
        assertEquals(42L, map.rev)
        assertEquals(9L, map.boot)
        assertEquals(80, map.width)
        assertEquals(80, map.height)
        assertEquals(100.0, map.resolutionMm, 1e-9)
        assertEquals(3L, map.originId)
        assertTrue(map.configured)
        assertTrue(map.fresh)
        assertFalse(map.recovered)
        assertEquals(12, map.freeCells)
        assertEquals(2, map.blockedCells)
        assertEquals(250L, map.ageMs)
        assertEquals(LidarCell.UNKNOWN, map.cellAt(0, 0))
        assertEquals(LidarCell.BLOCKED, map.cellAt(1, 0))
        assertEquals(LidarCell.FREE, map.cellAt(2, 0))
        assertTrue(out.requiresRedraw())
    }

    @Test
    fun `recovered map without configured still parses and renders`() {
        val text = """{"ok":true,"v":"LIDAR-MAP/1","boot":4,"rev":2,"width":80,"height":80,""" +
            """"resolutionMm":100,"originId":1,"configured":false,"fresh":false,"recovered":true,""" +
            """"free":0,"blocked":0,"frameRotationDeg":37.5,"cells":"${cells()}"}"""
        val map = (LidarMapJson.parse(text) as LidarMapResult.Frame).map
        assertFalse(map.configured)
        assertTrue(map.recovered)
        assertEquals(37.5, map.frameRotationDeg, 1e-9)
        assertEquals(side * side, map.cells.length)
    }

    @Test
    fun `unchanged response carries rev and does not redraw`() {
        val out = LidarMapJson.parse("""{"ok":true,"v":"LIDAR-MAP/1","boot":9,"rev":7,"unchanged":true}""")
        assertTrue(out is LidarMapResult.Unchanged)
        assertEquals(7L, (out as LidarMapResult.Unchanged).rev)
        assertFalse(out.requiresRedraw())
    }

    @Test
    fun `rev bump brings a frame while the same rev is unchanged`() {
        // 设备在 rev=4 时收到 ?rev=4 且扫入新一圈 → 返回 rev=5 的完整帧；rev=5 再问 → unchanged。
        val newer = LidarMapJson.parse(frameJson(rev = 5))
        val same = LidarMapJson.parse("""{"ok":true,"v":"LIDAR-MAP/1","boot":9,"rev":5,"unchanged":true}""")
        assertTrue(newer.requiresRedraw())
        assertEquals(5L, (newer as LidarMapResult.Frame).map.rev)
        assertFalse(same.requiresRedraw())
        assertEquals(5L, (same as LidarMapResult.Unchanged).rev)
    }

    @Test
    fun `ok false is reported as unavailable with the device reason`() {
        val out = LidarMapJson.parse("""{"ok":false,"v":"LIDAR-MAP/1","boot":9,"reason":"MAP_UNAVAILABLE"}""")
        assertTrue(out is LidarMapResult.Unavailable)
        assertEquals("MAP_UNAVAILABLE", (out as LidarMapResult.Unavailable).reason)
        assertEquals(9L, out.boot)
        assertFalse(out.requiresRedraw())
    }

    @Test
    fun `a wrong protocol version is rejected before anything else`() {
        val out = LidarMapJson.parse(frameJson().replace("LIDAR-MAP/1", "LIDAR-MAP/2"))
        assertTrue(out is LidarMapResult.Failed)
        assertEquals(NavFailureCodes.UNSUPPORTED_MAP, (out as LidarMapResult.Failed).code)
        assertTrue(out.detail.contains("LIDAR-MAP/2"))
    }

    @Test
    fun `cells length must equal width times height`() {
        val out = LidarMapJson.parse(frameJson(cells = "1".repeat(side * side - 1)))
        assertTrue(out is LidarMapResult.Failed)
        val failed = out as LidarMapResult.Failed
        assertEquals(NavFailureCodes.INVALID_LIDAR_MAP, failed.code)
        assertTrue(failed.detail.contains("6399"))
        assertTrue(failed.detail.contains("6400"))
    }

    @Test
    fun `an illegal cell character rejects the whole frame`() {
        val bad = StringBuilder(cells()).apply { setCharAt(17, '9') }.toString()
        val out = LidarMapJson.parse(frameJson(cells = bad))
        assertTrue(out is LidarMapResult.Failed)
        val failed = out as LidarMapResult.Failed
        assertEquals(NavFailureCodes.INVALID_LIDAR_MAP, failed.code)
        assertTrue(failed.detail.contains("第 17 个字符"))
    }

    @Test
    fun `missing cells or non numeric geometry fails instead of guessing`() {
        val noCells = """{"ok":true,"v":"LIDAR-MAP/1","boot":9,"rev":1,"width":80,"height":80,"resolutionMm":100}"""
        assertEquals(NavFailureCodes.BAD_RESPONSE, (LidarMapJson.parse(noCells) as LidarMapResult.Failed).code)

        val zeroSize = frameJson(width = 0, height = 0, cells = "")
        assertEquals(NavFailureCodes.BAD_RESPONSE, (LidarMapJson.parse(zeroSize) as LidarMapResult.Failed).code)

        val badRes = frameJson(cells = cells()).replace("\"resolutionMm\":100", "\"resolutionMm\":0")
        assertEquals(NavFailureCodes.INVALID_LIDAR_MAP, (LidarMapJson.parse(badRes) as LidarMapResult.Failed).code)
    }

    @Test
    fun `frameRotation is subtracted from the odom heading`() {
        val map = (LidarMapJson.parse(frameJson().replace("\"frameRotationDeg\":0", "\"frameRotationDeg\":30"))
            as LidarMapResult.Frame).map
        assertEquals(60.0, map.headingInMapDeg(90.0), 1e-9)
        assertEquals(0.0, map.headingInMapDeg(30.0), 1e-9)
        // 负角同样归一到 0..360：-40 - 30 = -70 → 290。
        assertEquals(290.0, map.headingInMapDeg(-40.0), 1e-9)
        assertEquals(0.0, map.headingInMapDeg(390.0), 1e-9)
    }

    @Test
    fun `frameRotation rotates the pose position and the rays by the same rigid transform`() {
        val rotated = (LidarMapJson.parse(frameJson().replace("\"frameRotationDeg\":0", "\"frameRotationDeg\":90"))
            as LidarMapResult.Frame).map
        val mount = LidarMount(0.0, 0.0, 0.0, 1)

        // 地图帧相对 ODOM 转了 90°：朝向 0° 的位置点按同一个变换落到 (y, −x)。
        assertEquals(0.0, rotated.mapFramePoint(0.0, 0.0).first, 1e-9)
        val moved = rotated.mapFramePoint(1000.0, 0.0)
        assertEquals(0.0, moved.first, 1e-6)
        assertEquals(-1000.0, moved.second, 1e-6)
        assertEquals(0.0, rotated.headingInMapDeg(90.0), 1e-9)

        // 原点处 heading 0°、射线 0°/1000 mm：地图帧方向 = −90°，点落 (0,−1000)。
        val originRay = LidarPointCloud.project(
            rotated, mount, odomPose(), LidarScan(listOf(LidarRay(0.0, 1000.0))),
        )
        assertEquals(1, originRay.size)
        assertEquals(0.5, originRay[0].x.toDouble(), 1e-6)
        assertEquals(0.625, originRay[0].y.toDouble(), 1e-6)

        // 位姿本身也旋转：ODOM (1000,0) 在地图帧是 (0,−1000)，同一束再走 −90° 到 (0,−2000)。
        val shifted = LidarPointCloud.project(
            rotated, mount, odomPose(xMm = 1000.0), LidarScan(listOf(LidarRay(0.0, 1000.0))),
        )
        assertEquals(1, shifted.size)
        assertEquals(0.5, shifted[0].x.toDouble(), 1e-6)
        assertEquals(0.75, shifted[0].y.toDouble(), 1e-6)

        // 旋转是刚性的：位姿位置和朝向必须走同一个变换。把 ODOM 位姿换成它的地图帧等价位姿，
        // 落点必须与「rotation=0 的地图 + 等价位姿」完全一致（旧代码只转朝向不转位置，会错位）。
        val composed = (LidarMapJson.parse(frameJson().replace("\"frameRotationDeg\":0", "\"frameRotationDeg\":30"))
            as LidarMapResult.Frame).map
        val straight = (LidarMapJson.parse(frameJson()) as LidarMapResult.Frame).map
        val scan = LidarScan(listOf(LidarRay(0.0, 1200.0), LidarRay(45.0, 900.0)))
        val a = LidarPointCloud.project(composed, mount,
            odomPose(xMm = 400.0, yMm = -250.0, headingDeg = 45.0), scan)
        val mapped = composed.mapFramePoint(400.0, -250.0)
        val expected = LidarPointCloud.project(straight, mount,
            odomPose(xMm = mapped.first, yMm = mapped.second, headingDeg = 15.0), scan)
        assertEquals(expected.size, a.size)
        assertEquals(2, a.size)
        for (i in expected.indices) {
            assertEquals(expected[i].x.toDouble(), a[i].x.toDouble(), 1e-6)
            assertEquals(expected[i].y.toDouble(), a[i].y.toDouble(), 1e-6)
        }
    }

    @Test
    fun `a pose from another boot or odom origin is never projected onto this map`() {
        val map = (LidarMapJson.parse(frameJson()) as LidarMapResult.Frame).map
        val mount = LidarMount(0.0, 0.0, 0.0, 1)
        val scan = LidarScan(listOf(LidarRay(0.0, 1000.0)))

        assertTrue(map.sameGeneration(odomPose()))
        // 换了一次 ESP 启动、或重新 LOCAL_RESET 过，位姿就不再属于这帧地图。
        assertFalse(map.sameGeneration(odomPose().copy(boot = 8L)))
        assertFalse(map.sameGeneration(odomPose().copy(originId = 4L)))
        assertFalse(map.sameGeneration(odomPose().copy(boot = null)))
        assertFalse(map.sameGeneration(odomPose().copy(originId = null)))

        assertTrue(LidarPointCloud.project(map, mount, odomPose().copy(boot = 8L), scan).isEmpty())
        assertTrue(LidarPointCloud.project(map, mount, odomPose().copy(originId = 2L), scan).isEmpty())

        // 地图自己没报 originId / boot 时同样不画：没有世代就没有可信落点。
        val noOrigin = (LidarMapJson.parse(frameJson().replace("\"originId\":3,", ""))
            as LidarMapResult.Frame).map
        assertNull(noOrigin.originId)
        assertTrue(LidarPointCloud.project(noOrigin, mount, odomPose(), scan).isEmpty())
        assertEquals(1, LidarPointCloud.project(map, mount, odomPose(), scan).size)
    }

    @Test
    fun `a non square grid uses the half extent of each axis`() {
        val width = 40
        val height = 80
        val map = (LidarMapJson.parse(frameJson(width = width, height = height,
            cells = "1".repeat(width * height))) as LidarMapResult.Frame).map

        assertEquals(2000.0, map.halfExtentXMm, 1e-9)
        assertEquals(4000.0, map.halfExtentYMm, 1e-9)
        // 只有 X 方向的半程，非正方形地图不能把它当成两个方向的半程。
        assertEquals(map.halfExtentXMm, map.halfExtentMm, 1e-9)

        assertEquals(CellIndex(20, 40), map.cellOfPose(0.0, 0.0))
        assertEquals(CellIndex(0, 0), map.cellOfPose(-2000.0, -4000.0))
        assertEquals(CellIndex(39, 79), map.cellOfPose(1999.0, 3999.0))
        assertNull(map.cellOfPose(2000.0, 0.0))
        assertNull(map.cellOfPose(0.0, 4000.0))
        assertNull(map.cellOfPose(0.0, -4001.0))

        val corner = map.worldOfCell(0, 0)!!
        assertEquals(-1.95, corner.x, 1e-9)
        assertEquals(-3.95, corner.y, 1e-9)
        assertEquals(CellIndex(0, 0), map.cellOfPose(corner.x * 1000, corner.y * 1000))

        // 点云落到 Y 方向 3000 mm 时必须在网格内：旧代码用 X 半程算 Y，会把这点错放。
        val mount = LidarMount(0.0, 0.0, 0.0, 1)
        val dots = LidarPointCloud.project(map, mount, odomPose(yMm = 3000.0),
            LidarScan(listOf(LidarRay(0.0, 1000.0))))
        assertEquals(1, dots.size)
        assertEquals(0.75, dots[0].x.toDouble(), 1e-6)
        assertEquals(0.125, dots[0].y.toDouble(), 1e-6)
    }

    @Test
    fun `odom mm map onto the centred grid and out of range stays null`() {
        val map = (LidarMapJson.parse(frameJson()) as LidarMapResult.Frame).map
        // gridCoord(mm) = floor((mm + 4000) / 100)：原点落在格 (40,40)。
        assertEquals(CellIndex(40, 40), map.cellOfPose(0.0, 0.0))
        assertEquals(CellIndex(40, 40), map.cellOfPose(50.0, 50.0))
        assertEquals(CellIndex(0, 0), map.cellOfPose(-4000.0, -4000.0))
        assertEquals(CellIndex(79, 79), map.cellOfPose(3999.0, 3999.0))
        // 边界外是 null，绝不吸附到最近的格。
        assertNull(map.cellOfPose(4000.0, 0.0))
        assertNull(map.cellOfPose(-4001.0, 0.0))
        assertNull(map.cellOfPose(Double.NaN, 0.0))
    }

    @Test
    fun `cell centres convert back to world metres and round trip`() {
        val map = (LidarMapJson.parse(frameJson()) as LidarMapResult.Frame).map
        val centre = map.worldOfCell(40, 40)!!
        assertEquals(0.05, centre.x, 1e-9)
        assertEquals(0.05, centre.y, 1e-9)
        assertEquals(CellIndex(40, 40), map.cellOfPose(centre.x * 1000, centre.y * 1000))
        assertNull(map.worldOfCell(80, 0))
        assertNull(map.worldOfCell(0, -1))
    }

    @Test
    fun `status texts keep the four failure causes distinct`() {
        assertTrue(LidarMapStatus.NotServed("404").describe().contains("404"))
        assertTrue(LidarMapStatus.Unavailable("MAP_UNAVAILABLE").describe().contains("MAP_UNAVAILABLE"))
        assertTrue(LidarMapStatus.Invalid("cells 长度不符").describe().contains("解析失败"))
        assertTrue(LidarMapStatus.Transport("timeout").describe().contains("连接或超时"))
        assertTrue(LidarMapStatus.HttpError("HTTP_500", "boom").describe().contains("HTTP_500"))
        assertTrue(LidarMapStatus.Ok(7, unchanged = false, ageMs = 100).describe().contains("rev 7"))
        assertTrue(LidarMapStatus.Ok(7, unchanged = true, ageMs = null).describe().contains("无新数据"))
    }

    @Test
    fun `odom pose parses only when ok and the three numbers are finite`() {
        val ok = """{"ok":true,"result":"ODOMETRY","boot":9,"originId":3,"ageMs":120,""" +
            """"valid":true,"xMm":1234.5,"yMm":-678.25,"headingDeg":179.5}"""
        val pose = OdomPoseJson.parse(ok)
        assertNotNull(pose)
        assertEquals(1234.5, pose!!.xMm, 1e-9)
        assertEquals(-678.25, pose.yMm, 1e-9)
        assertEquals(179.5, pose.headingDeg, 1e-9)
        assertEquals(3L, pose.originId)

        assertNull(OdomPoseJson.parse(ok.replace("\"valid\":true", "\"valid\":false")))
        assertNull(OdomPoseJson.parse(ok.replace("\"xMm\":1234.5", "\"xMm\":null")))
        assertNull(OdomPoseJson.parse(ok.replace("\"headingDeg\":179.5", "\"headingDeg\":\"NaN\"")))
        assertNull(OdomPoseJson.parse("not json"))
    }

    @Test
    fun `odom pose keeps the firmware sample tick when the document carries it`() {
        val withTick = """{"ok":true,"result":"ODOMETRY","boot":9,"originId":3,"ageMs":120,""" +
            """"sampledAtMs":777,"valid":true,"xMm":1234.5,"yMm":-678.25,"headingDeg":179.5}"""
        val pose = OdomPoseJson.parse(withTick)
        assertNotNull(pose)
        assertEquals(777L, pose!!.sampledAtMs)

        val withoutTick = """{"ok":true,"result":"ODOMETRY","boot":9,"originId":3,"ageMs":120,""" +
            """"valid":true,"xMm":1234.5,"yMm":-678.25,"headingDeg":179.5}"""
        val old = OdomPoseJson.parse(withoutTick)
        assertNotNull(old)
        assertNull("an absent firmware tick must stay unknown, not zero", old!!.sampledAtMs)
    }

    @Test
    fun `mount block parses when complete and is absent when incomplete`() {
        val mountJson = """{"forwardMm":-30,"leftMm":-10,"yawDeg":0.0,"directionSign":1}"""
        val map = (LidarMapJson.parse(frameJson(mount = mountJson)) as LidarMapResult.Frame).map
        val mount = map.mount
        assertNotNull(mount)
        assertEquals(-30.0, mount!!.forwardMm, 1e-9)
        assertEquals(-10.0, mount.leftMm, 1e-9)
        assertEquals(0.0, mount.yawDeg, 1e-9)
        assertEquals(1, mount.directionSign)
        assertTrue(mount.valid)

        // 缺 directionSign 或数值非有限 → 视为“固件没给安装参数”，地图本身照常解析。
        val noSign = """{"forwardMm":-30,"leftMm":-10,"yawDeg":0.0}"""
        val noSignMap = (LidarMapJson.parse(frameJson(mount = noSign)) as LidarMapResult.Frame).map
        assertNull(noSignMap.mount)

        val badYaw = """{"forwardMm":-30,"leftMm":-10,"yawDeg":null,"directionSign":1}"""
        val badYawMap = (LidarMapJson.parse(frameJson(mount = badYaw)) as LidarMapResult.Frame).map
        assertNull(badYawMap.mount)

        // 没有 mount 块时是 null，不假装成 0 偏移。
        val plain = (LidarMapJson.parse(frameJson()) as LidarMapResult.Frame).map
        assertNull(plain.mount)

        // directionSign=0 可以解析，但视为无效，不画点云。
        val zeroSign = """{"forwardMm":0,"leftMm":0,"yawDeg":0,"directionSign":0}"""
        val zeroMap = (LidarMapJson.parse(frameJson(mount = zeroSign)) as LidarMapResult.Frame).map
        assertNotNull(zeroMap.mount)
        assertFalse(zeroMap.mount!!.valid)
    }

    @Test
    fun `lidar scan keeps only well formed point pairs`() {
        val ok = """{"ok":true,"v":"LIDAR/1","boot":9,"points":[[2,1200],[6,0],[-178,3400]]}"""
        val scan = LidarScanJson.parse(ok)
        assertNotNull(scan)
        assertEquals(3, scan!!.points.size)
        assertEquals(2.0, scan.points[0].angleDeg, 1e-9)
        assertEquals(1200.0, scan.points[0].rangeMm, 1e-9)

        // 形状不对的单个点跳过，其余照收：点云只是叠加观测，不能拖垮整幅图。
        val mixed = """{"ok":true,"points":[[2,800],[1],[null,5],["a",6],[3,"x"],[4,900]]}"""
        val partial = LidarScanJson.parse(mixed)
        assertEquals(2, partial!!.points.size)
        assertEquals(4.0, partial.points[1].angleDeg, 1e-9)

        assertNull(LidarScanJson.parse("""{"ok":false,"points":[]}"""))
        assertNull(LidarScanJson.parse("""{"ok":true}"""))
        assertNull(LidarScanJson.parse("not json"))
    }

    @Test
    fun `point cloud projects with the firmware formula`() {
        val map = (LidarMapJson.parse(frameJson()) as LidarMapResult.Frame).map
        val mount = LidarMount(forwardMm = 0.0, leftMm = 0.0, yawDeg = 0.0, directionSign = 1)
        // 位姿必须与地图同一 ODOM 世代（boot/originId 一致），否则投影为空、没有可信落点。
        val pose = odomPose()

        // 朝向 0° 时原始角 0°、1000 mm → 正前方 → 归一化 (0.625, 0.5)。
        val ahead = LidarPointCloud.project(map, mount, pose, LidarScan(listOf(LidarRay(0.0, 1000.0))))
        assertEquals(1, ahead.size)
        assertEquals(0.625, ahead[0].x.toDouble(), 1e-6)
        assertEquals(0.5, ahead[0].y.toDouble(), 1e-6)

        // 机器人朝 +90°（世界 +Y）时同一束 → 屏幕 y 变小（0.375）。
        val turned = LidarPointCloud.project(
            map, mount, pose.copy(headingDeg = 90.0), LidarScan(listOf(LidarRay(0.0, 1000.0))),
        )
        assertEquals(0.5, turned[0].x.toDouble(), 1e-6)
        assertEquals(0.375, turned[0].y.toDouble(), 1e-6)
    }

    @Test
    fun `mount offsets shift the ray origin and yaw rotates the frame`() {
        val map = (LidarMapJson.parse(frameJson()) as LidarMapResult.Frame).map
        val pose = odomPose()
        // 雷达装在机头后 30 mm、右侧 10 mm（left=-10），原始角 0°、1000 mm：
        // 起点 (-30,-10)，终点 (970,-10) → (0.62125, 0.50125)。
        val offset = LidarMount(forwardMm = -30.0, leftMm = -10.0, yawDeg = 0.0, directionSign = 1)
        val shifted = LidarPointCloud.project(map, offset, pose, LidarScan(listOf(LidarRay(0.0, 1000.0))))
        assertEquals(0.62125, shifted[0].x.toDouble(), 1e-6)
        assertEquals(0.50125, shifted[0].y.toDouble(), 1e-6)

        // yawDeg=90 把零位转到 +Y：与上一条的方向角等价。
        val yawed = LidarMount(forwardMm = 0.0, leftMm = 0.0, yawDeg = 90.0, directionSign = 1)
        val turned = LidarPointCloud.project(map, yawed, pose, LidarScan(listOf(LidarRay(0.0, 1000.0))))
        assertEquals(0.5, turned[0].x.toDouble(), 1e-6)
        assertEquals(0.375, turned[0].y.toDouble(), 1e-6)

        // directionSign=-1 让采样方向反过来：原始角 90° 落在 -Y。
        val mirrored = LidarMount(forwardMm = 0.0, leftMm = 0.0, yawDeg = 0.0, directionSign = -1)
        val flip = LidarPointCloud.project(map, mirrored, pose, LidarScan(listOf(LidarRay(90.0, 1000.0))))
        assertEquals(0.5, flip[0].x.toDouble(), 1e-6)
        assertEquals(0.625, flip[0].y.toDouble(), 1e-6)
    }

    @Test
    fun `invalid or out of grid rays are dropped never snapped`() {
        val map = (LidarMapJson.parse(frameJson()) as LidarMapResult.Frame).map
        val mount = LidarMount(0.0, 0.0, 0.0, 1)
        val pose = odomPose()
        val points = listOf(
            LidarRay(0.0, 0.0),        // 无回波
            LidarRay(0.0, -5.0),       // 非法负距离
            LidarRay(0.0, 3500.0),     // 达到量程上限 → 丢弃
            LidarRay(0.0, 3499.0),     // 量程内 → 保留
            LidarRay(Double.NaN, 100.0),
            LidarRay(0.0, 3400.0),     // 另一点，量程内
        )
        val kept = LidarPointCloud.project(map, mount, pose, LidarScan(points))
        assertEquals(2, kept.size)

        // 位姿靠近网格边缘、射线把端点推出 80×80 范围 → 直接不画，绝不吸附到边缘格。
        val edgePose = odomPose(3900.0, 0.0)
        val outside = LidarPointCloud.project(
            map, mount, edgePose, LidarScan(listOf(LidarRay(0.0, 1000.0))),
        )
        assertTrue(outside.isEmpty())

        // 没有安装参数 / 没有位姿 / 没有点云 → 空，不猜。
        val scan = LidarScan(listOf(LidarRay(0.0, 1000.0)))
        assertTrue(LidarPointCloud.project(map, null, pose, scan).isEmpty())
        assertTrue(LidarPointCloud.project(map, LidarMount(0.0, 0.0, 0.0, 0), pose, scan).isEmpty())
        assertTrue(LidarPointCloud.project(map, mount, null, scan).isEmpty())
        assertTrue(LidarPointCloud.project(map, mount, pose, null).isEmpty())
    }

    @Test
    fun `a non finite frame rotation is rejected instead of silently falling back to zero`() {
        // 1e400 解析成 Infinity；把旋转当 0 继续画会让位姿与点云整体错位，必须整帧拒绝。
        val out = LidarMapJson.parse(
            frameJson().replace("\"frameRotationDeg\":0", "\"frameRotationDeg\":1e400"),
        )
        assertTrue(out is LidarMapResult.Failed)
        val failed = out as LidarMapResult.Failed
        assertEquals(NavFailureCodes.INVALID_LIDAR_MAP, failed.code)
        assertTrue(failed.detail.contains("frameRotationDeg"))
    }

    @Test
    fun `rotation and the per axis half extents compose on a non square grid`() {
        val map = (LidarMapJson.parse(frameJson(width = 40, height = 80,
            cells = "1".repeat(40 * 80))
            .replace("\"frameRotationDeg\":0", "\"frameRotationDeg\":90"))
            as LidarMapResult.Frame).map
        // 地图帧转 90°：朝向 0° 的射线落到地图帧的 −Y，点 (0,−1000)。
        // X 半程 2000（40×100/2）、Y 半程 4000（80×100/2）；沿用 X 半程算 Y 会得到 0.875。
        val dots = LidarPointCloud.project(map, LidarMount(0.0, 0.0, 0.0, 1), odomPose(),
            LidarScan(listOf(LidarRay(0.0, 1000.0))))
        assertEquals(1, dots.size)
        assertEquals(0.5, dots[0].x.toDouble(), 1e-6)
        assertEquals(0.625, dots[0].y.toDouble(), 1e-6)
    }

    @Test
    fun `a map without a positive odom origin id never accepts a pose`() {
        val map = (LidarMapJson.parse(frameJson().replace("\"originId\":3,", "\"originId\":0,"))
            as LidarMapResult.Frame).map
        assertEquals(0L, map.originId)
        // originId=0 不是「同一原点」：没有世代就没有可信落点。
        assertFalse(map.sameGeneration(odomPose()))
        assertFalse(map.sameGeneration(odomPose().copy(originId = 0L)))
        assertTrue(LidarPointCloud.project(map, LidarMount(0.0, 0.0, 0.0, 1), odomPose(),
            LidarScan(listOf(LidarRay(0.0, 1000.0)))).isEmpty())
    }

    @Test
    fun `live polling stays at 1 s and only a frame advances the rev`() {
        // 需求允许 0.5–1 s；这里固定 1 s，既不是旧值 1.5 s，也没有越界。
        assertTrue(LidarLivePolling.INTERVAL_MS in 500L..1_000L)
        assertEquals(1_000L, LidarLivePolling.INTERVAL_MS)

        val frame = LidarMapJson.parse(frameJson(rev = 5))
        val unchanged = LidarMapJson.parse("""{"ok":true,"v":"LIDAR-MAP/1","boot":9,"rev":5,"unchanged":true}""")
        // 新帧把 rev 推到 5；unchanged 保持 5；失败沿用上一次已知 rev（下轮继续问 5）。
        assertEquals(5L, LidarLivePolling.nextRev(frame, 4L))
        assertEquals(5L, LidarLivePolling.nextRev(unchanged, 5L))
        assertEquals(
            5L,
            LidarLivePolling.nextRev(
                LidarMapResult.Failed(NavFailureCodes.TRANSPORT, "timeout"), 5L,
            ),
        )
        assertNull(LidarLivePolling.nextRev(LidarMapResult.Failed(NavFailureCodes.NOT_CONFIGURED, "x"), null))
        assertNull(
            LidarLivePolling.nextRev(LidarMapResult.Unavailable("MAP_UNAVAILABLE", 9L), null),
        )

        // 只有携带完整格子的帧触发重绘，unchanged 只更新文案。
        assertTrue(frame.requiresRedraw())
        assertFalse(unchanged.requiresRedraw())
    }
}
