import dev.mibot.core.sensor.SensorStatusParser
import dev.mibot.core.sensor.toImuFeedback
import dev.mibot.core.sensor.SensorWarning
import dev.mibot.core.motion.ImuTurnTracker
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue

/**
 * The translation from a reply to the Runtime's rotation view, and the tracker that turns absolute headings
 * into a rotation delta.
 *
 * Both are arithmetic on measurements that already happened, so they are testable without a robot. What is
 * being tested is not the numbers but the refusals: an invalid frame must not produce a delta of zero,
 * because zero is the claim "the robot did not rotate".
 */
class SensorFeedbackTest {

    private fun body(headingDeg: String, atMs: String, valid: Boolean = true) = """
        {"ok":true,"result":"SENSORSTATUS","at":1,
         "i2c":{"sda":8,"scl":9,"enabled":true,"bus":"BOTH_PRESENT"},
         "imu":{"present":$valid,"valid":$valid,"reason":"${if (valid) "NONE" else "READ_FAIL"}","atMs":$atMs,
                "accelG":[0,0,1],"gyroDps":[0,0,0],
                "pitchDeg":0,"rollDeg":0,"yawRateDps":5.0,"headingDeg":$headingDeg,
                "headingIntegrated":true,"biasCalibrated":true,"biasDps":[0,0,0]}}
    """.trimIndent()

    private fun feedback(h: String, at: String, valid: Boolean = true) =
        SensorStatusParser.parse(body(h, at, valid)).toImuFeedback()

    @Test
    fun `invalid frame yields no feedback at all`() {
        val fb = feedback("null", "null", valid = false)
        assertFalse(fb.valid)
        assertNull(fb.headingDeg)
        assertNull(fb.yawRateDps)
        assertEquals("READ_FAIL", fb.reason)
    }

    @Test
    fun `valid frame carries heading and rate`() {
        val fb = feedback("10.0", "1000")
        assertTrue(fb.valid)
        assertEquals(10.0, fb.headingDeg)
        assertEquals(5.0, fb.yawRateDps)
        assertEquals(1000L, fb.atMs)
    }

    @Test
    fun `feedback is never used in control`() {
        // Enabling yaw-based correction is a separate authorised change; this flag records that it is off.
        assertFalse(feedback("10.0", "1000").useInControl)
    }

    @Test
    fun `first frame has no delta`() {
        val t = ImuTurnTracker()
        assertFalse(t.update(feedback("45.0", "1000")))
        assertNull(t.headingDeltaDeg)
    }

    @Test
    fun `consecutive frames produce the rotation between them`() {
        val t = ImuTurnTracker()
        t.update(feedback("0.0", "1000"))
        assertTrue(t.update(feedback("30.0", "1100")))
        assertEquals("", t.headingDeltaDeg!!, 30.0, 1e-9)
    }

    @Test
    fun `wrap is the short way round`() {
        val t = ImuTurnTracker()
        t.update(feedback("179.0", "1000"))
        t.update(feedback("-179.0", "1100"))
        // +179 to -179 is two degrees of rotation, not 358.
        assertEquals("", t.headingDeltaDeg!!, 2.0, 1e-9)
        assertEquals("", ImuTurnTracker.shortestArc(-179.0, 179.0), -2.0, 1e-9)
    }

    @Test
    fun `an invalid frame clears the delta instead of reporting zero`() {
        val t = ImuTurnTracker()
        t.update(feedback("0.0", "1000"))
        t.update(feedback("30.0", "1100"))
        assertEquals("", t.headingDeltaDeg!!, 30.0, 1e-9)
        assertFalse(t.update(feedback("null", "null", valid = false)))
        assertNull(t.headingDeltaDeg)
        assertNull(t.yawRateDps)
    }

    @Test
    fun `a long gap claims nothing`() {
        val t = ImuTurnTracker(maxGapMs = 500)
        t.update(feedback("0.0", "1000"))
        // 2 s with no frames: whatever rotation happened is unknown.
        assertFalse(t.update(feedback("90.0", "3000")))
        assertNull(t.headingDeltaDeg)
    }

    @Test
    fun `reset clears history`() {
        val t = ImuTurnTracker()
        t.update(feedback("0.0", "1000"))
        t.update(feedback("30.0", "1100"))
        t.reset()
        assertNull(t.headingDeltaDeg)
        assertFalse(t.update(feedback("60.0", "1200")))
    }

    @Test
    fun `shortest arc handles full turns`() {
        assertEquals("", ImuTurnTracker.shortestArc(0.0, 360.0), 0.0, 1e-9)
        assertEquals("", ImuTurnTracker.shortestArc(0.0, 90.0), 90.0, 1e-9)
        assertEquals("", ImuTurnTracker.shortestArc(0.0, 270.0), -90.0, 1e-9)
        // -170 to +180: the short way is 10 degrees *backwards*, not 350 forwards.
        assertEquals("", ImuTurnTracker.shortestArc(-170.0, 180.0), -10.0, 1e-9)
    }

    @Test
    fun `absent reply becomes unavailable feedback`() {
        val fb = SensorStatusParser.parse("""{"ok":false,"result":"SENSORSTATUS"}""").toImuFeedback()
        assertFalse(fb.valid)
        assertNull(fb.headingDeg)
    }
}
