package dev.mibot.core.link

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RobotStateClientTest {

    private fun store() = RobotStateStore(maxTrajectoryPoints = 3, maxPowerPoints = 2, maxTasks = 2)

    // --- null vs real 0 -----------------------------------------------------

    @Test
    fun `absent values stay null and are not zero`() {
        val r = RobotStateParser.parseSnapshot(
            """{"ok":true,"boot":"b1","at":5,
                "power":{"voltageV":null,"currentA":0,"socPercent":null,"currentValid":false,"voltageValid":true,"socValid":false}}""",
        )
        val snap = assertIs<RobotStateResult.Ok<RobotSnapshot>>(r).value
        val p = assertNotNull(snap.power)
        assertNull(p.voltageV, "null voltage must not become 0.0")
        assertEquals(0.0, p.currentA, "a real 0 A is a measurement")
        assertNull(p.socPercent)
        assertEquals(false, p.currentValid)
        assertEquals(true, p.voltageValid)
        assertEquals(false, p.socValid)
        assertEquals(5L, snap.at)
    }

    @Test
    fun `each power validity bit is independent`() {
        val r = RobotStateParser.parseSnapshot(
            """{"ok":true,"boot":"b1","power":{"voltageV":12.1,"voltageValid":true,"socValid":false,"reason":"no shunt"}}""",
        )
        val p = assertNotNull(assertIs<RobotStateResult.Ok<RobotSnapshot>>(r).value.power)
        assertEquals(true, p.voltageValid)
        assertNull(p.currentValid, "unspecified valid bit stays unknown")
        assertEquals(false, p.socValid)
        assertEquals("no shunt", p.reason)
    }

    // --- attitude / pose flags ---------------------------------------------

    @Test
    fun `estimated and calibrated flags survive parsing`() {
        val r = RobotStateParser.parseSnapshot(
            """{"ok":true,"boot":"b1",
                "attitude":{"valid":true,"pitchDeg":1.5,"gyroDps":[0.1,0.2,0.3],"estimated":true},
                "pose":{"valid":true,"xMm":120,"yMm":-40,"headingDeg":90,"estimated":true,"calibrated":false,"slipSuspected":true}}""",
        )
        val snap = assertIs<RobotStateResult.Ok<RobotSnapshot>>(r).value
        val a = assertNotNull(snap.attitude)
        assertTrue(a.estimated)
        assertEquals(listOf(0.1, 0.2, 0.3), a.gyroDps)
        val p = assertNotNull(snap.pose)
        assertTrue(p.estimated)
        assertFalse(p.calibrated, "uncalibrated pose must not claim calibration")
        assertTrue(p.slipSuspected)
        assertEquals(120.0, p.xMm)
    }

    @Test
    fun `missing estimated defaults to estimated not measured`() {
        val r = RobotStateParser.parseSnapshot("""{"ok":true,"boot":"b1","pose":{"valid":true,"xMm":1,"yMm":2}}""")
        val p = assertNotNull(assertIs<RobotStateResult.Ok<RobotSnapshot>>(r).value.pose)
        assertTrue(p.estimated, "absent estimated flag must be treated as estimated")
        assertFalse(p.calibrated)
    }

    // --- error typing -------------------------------------------------------

    @Test
    fun `malformed json is typed malformed`() {
        assertIs<RobotStateResult.Malformed>(RobotStateParser.parseSnapshot("{not json"))
        assertIs<RobotStateResult.Malformed>(RobotStateParser.parseSnapshot("[1,2,3]"))
    }

    @Test
    fun `ok false is malformed`() {
        assertIs<RobotStateResult.Malformed>(RobotStateParser.parseSnapshot("""{"ok":false,"boot":"b1"}"""))
    }

    @Test
    fun `missing boot is refused instead of silently unfenced`() {
        val r = RobotStateParser.parseSnapshot("""{"ok":true,"at":1,"power":{"voltageV":12}}""")
        assertIs<RobotStateResult.MissingBoot>(r)
        assertIs<RobotStateResult.MissingBoot>(RobotStateParser.parseTrajectory("""{"ok":true,"points":[]}"""))
    }

    @Test
    fun `404 maps to unsupported firmware with user visible text`() {
        val r = RobotStateParser.httpFailure(404, "not found")
        assertIs<RobotStateResult.UnsupportedFirmware>(r)
        assertTrue(r.message.contains("不支持该固件"), r.message)
    }

    @Test
    fun `non 404 http and transport are distinct`() {
        val e = RobotStateParser.httpFailure(503, "busy")
        assertIs<RobotStateResult.HttpError>(e)
        assertEquals(503, e.code)
        assertTrue(RobotStateResult.Transport("timeout").message.contains("连接失败"))
    }

    // --- trajectory ---------------------------------------------------------

    @Test
    fun `trajectory merges by seq dedupes and stays bounded`() {
        val s = store()
        s.acceptTrajectory(RobotStateParser.parseTrajectory(
            """{"ok":true,"boot":"b1","estimated":true,"truncated":false,"points":[
                {"seq":1,"at":10,"xMm":0,"yMm":0},{"seq":2,"at":20,"xMm":10,"yMm":0},{"seq":3,"at":30,"xMm":20,"yMm":0}]}""",
        ), nowMs = 1)
        assertEquals(3, s.trajectory.size)
        s.acceptTrajectory(RobotStateParser.parseTrajectory(
            """{"ok":true,"boot":"b1","estimated":true,"points":[
                {"seq":3,"at":30,"xMm":21,"yMm":0},{"seq":4,"at":40,"xMm":30,"yMm":0}]}""",
        ), nowMs = 2)
        assertEquals(listOf(2L, 3L, 4L), s.trajectory.map { it.seq }, "bounded to newest 3, deduped by seq")
        assertEquals(21.0, s.trajectory.first { it.seq == 3L }.xMm, "overlapping point updated in place")
        assertTrue(s.trajectoryEstimated)
    }

    @Test
    fun `point with no position is not plottable`() {
        val page = assertIs<RobotStateResult.Ok<TrajectoryPage>>(RobotStateParser.parseTrajectory(
            """{"ok":true,"boot":"b1","points":[{"seq":7,"at":1},{"seq":8,"at":2,"xMm":5,"yMm":6}]}""",
        )).value
        assertFalse(page.points[0].plottable)
        assertTrue(page.points[1].plottable)
    }

    @Test
    fun `trajectory query encodes goal id and skips invalid after`() {
        assertEquals("", RobotStateParser.trajectoryQuery(null, null))
        assertEquals("?after=0", RobotStateParser.trajectoryQuery(null, 0))
        assertEquals("?after=12", RobotStateParser.trajectoryQuery("  ", 12))
        assertEquals("?goalId=g1%20%26%3Dx", RobotStateParser.trajectoryQuery("g1 &=x", null))
        assertEquals("?goalId=g", RobotStateParser.trajectoryQuery("g", -5), "negative after is dropped, not sent")
    }

    @Test
    fun `main trajectory API parses seq, origin and discontinuities without synthesis`() {
        val response = """{"ok":true,"result":"TRAJECTORY","boot":25,"originId":3,
            "frame":"LOCAL_RESET","absolute":false,"nextAfter":7,"hasMore":false,
            "truncated":false,"points":[
              {"seq":6,"atMs":900,"xMm":0.0,"yMm":0.0,"headingDeg":0.0,"auto":false,"breakBefore":true},
              {"seq":7,"atMs":1100,"xMm":25.5,"yMm":0.0,"headingDeg":0.3,"auto":true,"breakBefore":false}
            ]}"""
        val page = assertIs<RobotStateResult.Ok<TrajectoryPage>>(
            RobotStateParser.parseEspTrajectory(response)).value
        assertEquals("25", page.boot)
        assertEquals(3L, page.originId)
        assertEquals(7L, page.nextAfter)
        assertEquals(listOf(900L, 1100L), page.points.map { it.at })
        assertEquals(listOf(false, true), page.points.map { it.auto })
        assertEquals(listOf(true, false), page.points.map { it.breakBefore })
        assertEquals(25.5, page.points.last().xMm)
        assertIs<RobotStateResult.Malformed>(RobotStateParser.parseEspTrajectory(
            response.replace("\"originId\":3,", "")))
    }

    @Test
    fun `main trajectory reset fences origin and missing seq adds break`() {
        fun page(origin: Int, seq: Int, truncated: Boolean = false) =
            RobotStateParser.parseEspTrajectory(
                """{"ok":true,"result":"TRAJECTORY","boot":25,"originId":$origin,
                    "frame":"LOCAL_RESET","absolute":false,"nextAfter":$seq,
                    "hasMore":false,"truncated":$truncated,
                    "points":[{"seq":$seq,"atMs":1000,"xMm":10,"yMm":20,
                               "headingDeg":0,"auto":false,"breakBefore":false}]}""")
        val s = store()
        s.acceptSnapshot(RobotStateParser.parseSnapshot("""{"boot":25,"ok":true}"""), 1)
        assertTrue(s.acceptTrajectory(page(1, 1), 2))
        assertEquals(1L, s.trajectoryCursor)
        assertTrue(s.acceptTrajectory(page(1, 4, truncated = true), 3))
        assertTrue(s.trajectory.last().breakBefore)
        assertTrue(s.trajectoryTruncated)
        assertTrue(s.acceptTrajectory(page(2, 1), 4))
        assertEquals(2L, s.trajectoryOriginId)
        assertEquals(listOf(1L), s.trajectory.map { it.seq })
        assertFalse(s.trajectoryTruncated)
        assertNotNull(s.snapshot, "origin reset must not erase live sensor snapshot")
    }

    // --- boot fence / staleness --------------------------------------------

    @Test
    fun `boot change clears previous session`() {
        val s = store()
        s.acceptSnapshot(RobotStateParser.parseSnapshot("""{"ok":true,"boot":"b1","pose":{"valid":true,"xMm":5,"yMm":5}}"""), 1)
        s.acceptTrajectory(RobotStateParser.parseTrajectory(
            """{"ok":true,"boot":"b1","points":[{"seq":1,"at":1,"xMm":1,"yMm":1}]}""",
        ), 1)
        assertEquals("b1", s.boot)

        s.acceptSnapshot(RobotStateParser.parseSnapshot("""{"ok":true,"boot":"b2"}"""), 2)
        assertEquals("b2", s.boot)
        assertTrue(s.trajectory.isEmpty(), "old-boot points must not survive a reboot fence")
    }

    @Test
    fun `failed read marks stale but keeps data, clear removes it`() {
        val s = store()
        s.acceptSnapshot(RobotStateParser.parseSnapshot("""{"ok":true,"boot":"b1"}"""), 10)
        assertFalse(s.stale)
        s.acceptSnapshot(RobotStateParser.httpFailure(500, "boom"), 11)
        assertTrue(s.stale)
        assertNotNull(s.snapshot, "stale keeps last known snapshot")
        assertNotNull(s.errorOf())
        s.clear()
        assertNull(s.snapshot)
        assertFalse(s.stale)
        assertNull(s.errorOf())
    }

    @Test
    fun `history and power history are bounded`() {
        val s = store()
        s.acceptHistory(RobotStateParser.parseHistory(
            """{"ok":true,"boot":"b1","tasks":[
                {"id":"a","kind":"MOVE","success":true},{"id":"b","kind":"MOVE"},
                {"id":"c","kind":"ARC","success":false,"reason":"ESTOP"}]}""",
        ), 1)
        assertEquals(listOf("b", "c"), s.tasks.map { it.id })
        assertNull(s.tasks[0].success, "unknown success stays null")
        assertEquals(false, s.tasks[1].success)

        s.acceptPowerHistory(RobotStateParser.parsePowerHistory(
            """{"ok":true,"boot":"b1","points":[{"at":1,"voltageV":12},{"at":2,"voltageV":11.9},{"at":3,"voltageV":11.8}]}""",
        ), 1)
        assertEquals(listOf(2L, 3L), s.powerHistory.map { it.at })
    }
}