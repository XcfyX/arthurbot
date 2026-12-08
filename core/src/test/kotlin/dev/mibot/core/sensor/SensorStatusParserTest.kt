import dev.mibot.core.sensor.ImuStatus
import dev.mibot.core.sensor.PowerStatus
import dev.mibot.core.sensor.SensorBusInfo
import dev.mibot.core.sensor.SensorStatus
import dev.mibot.core.sensor.SensorStatusParser
import dev.mibot.core.sensor.SensorWarning
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue

/**
 * The parser's job is to keep one promise: a quantity the robot did not measure arrives as `null`. Every
 * test below is a variation on "does a missing number stay missing", because that is the only thing between
 * the operator and a screen full of plausible zeros.
 */
class SensorStatusParserTest {

    private val disabledBody = """
        {"protocol":"ESP-COMM/1.1","boot":1545413599,"at":115482,"ok":true,"result":"SENSORSTATUS",
         "i2c":{"sda":-1,"scl":-1,"enabled":false,"hz":400000,"bus":"DISABLED"},
         "imu":{"present":false,"valid":false,"reason":"I2C_DISABLED","atMs":null,
                "accelG":[null,null,null],"gyroDps":[null,null,null],
                "pitchDeg":null,"rollDeg":null,"yawRateDps":null,"headingDeg":null,
                "headingIntegrated":true,"biasCalibrated":false,"biasDps":[null,null,null]},
         "power":{"present":false,"valid":false,"reason":"I2C_DISABLED","atMs":null,
                  "busV":null,"shuntMv":null,"currentA":null,"powerW":null,
                  "chargeMah":null,"energyWh":null,
                  "voltageValid":false,"currentValid":false,
                  "shuntOhm":0.002,"calibrationRegister":2560,
                  "underVoltage":false,"overCurrent":false}}
    """.trimIndent()

    private val liveBody = """
        {"protocol":"ESP-COMM/1.1","boot":1,"at":2000,"ok":true,"result":"SENSORSTATUS",
         "i2c":{"sda":8,"scl":9,"enabled":true,"hz":400000,"bus":"BOTH_PRESENT"},
         "imu":{"present":true,"valid":true,"reason":"NONE","atMs":1990,
                "accelG":[0.010,-0.020,1.000],"gyroDps":[0.5,-0.5,12.5],
                "pitchDeg":1.2,"rollDeg":-1.1,"yawRateDps":12.5,"headingDeg":-45.5,
                "headingIntegrated":true,"biasCalibrated":true,"biasDps":[0.5,-0.25,1.125]},
         "power":{"present":true,"valid":true,"reason":"NONE","atMs":1990,
                  "busV":12.345,"shuntMv":0.25,"currentA":1.234,"powerW":15.233,
                  "chargeMah":12.5,"energyWh":0.154,
                  "voltageValid":true,"currentValid":true,
                  "shuntOhm":0.002,"calibrationRegister":2560,
                  "underVoltage":false,"overCurrent":false}}
    """.trimIndent()

    @Test
    fun `disabled bus keeps every quantity absent`() {
        val s = SensorStatusParser.parse(disabledBody)
        assertTrue(s.ok)
        assertEquals(false, s.i2c?.enabled)
        assertNull(s.imu?.accelG)
        assertNull(s.imu?.pitchDeg)
        assertNull(s.imu?.headingDeg)
        assertNull(s.power?.busV)
        assertNull(s.power?.currentA)
        assertNull(s.power?.chargeMah)
        assertNull(s.power?.energyWh)
        assertNull(s.power?.atMs)
        assertEquals("I2C_DISABLED", s.imu?.reason)
        assertEquals("I2C_DISABLED", s.power?.reason)
        assertFalse(s.usable)
    }

    @Test
    fun `warnings report the disabled bus without claiming a fault`() {
        val s = SensorStatusParser.parse(disabledBody)
        assertTrue(s.warnings.any { it.kind == SensorWarning.Kind.BUS_DISABLED && !it.critical })
        // A disabled bus is a configuration state, not an emergency: nothing is critical.
        assertTrue(s.warnings.none { it.critical })
    }

    @Test
    fun `live frame parses with units preserved`() {
        val s = SensorStatusParser.parse(liveBody)
        assertEquals(12.345, s.power?.busV)
        assertEquals(1.234, s.power?.currentA)
        assertEquals(15.233, s.power?.powerW)
        assertEquals(-45.5, s.imu?.headingDeg)
        assertEquals(12.5, s.imu?.yawRateDps)
        assertEquals(listOf(0.010, -0.020, 1.000), s.imu?.accelG)
        assertEquals(listOf(0.5, -0.25, 1.125), s.imu?.biasDps)
        assertTrue(s.imu?.headingIntegrated == true)
        assertTrue(s.usable)
        assertTrue(s.warnings.isEmpty())
    }

    @Test
    fun `voltage present with current unavailable is not a zero`() {
        // The exact state of a board whose shunt is not in the battery's main path.
        val body = liveBody
            .replace("\"currentA\":1.234", "\"currentA\":null")
            .replace("\"powerW\":15.233", "\"powerW\":null")
            .replace("\"chargeMah\":12.5", "\"chargeMah\":null")
            .replace("\"energyWh\":0.154", "\"energyWh\":null")
            .replace("\"currentValid\":true", "\"currentValid\":false")
        val s = SensorStatusParser.parse(body)
        assertEquals(12.345, s.power?.busV)
        assertNull(s.power?.currentA)
        assertNull(s.power?.powerW)
        assertNull(s.power?.chargeMah)
        assertNull(s.power?.energyWh)
        assertEquals(true, s.power?.voltageValid)
        assertEquals(false, s.power?.currentValid)
    }

    @Test
    fun `malformed body yields unavailable rather than throwing`() {
        val s = SensorStatusParser.parse("{not json")
        assertFalse(s.ok)
        assertTrue(s.reason.startsWith(SensorStatusParser.INVALID))
        assertNull(s.imu)
        assertNull(s.power)
    }

    @Test
    fun `probe exception`() {
        try {
            org.json.JSONObject("""{"ok":false,"result":"X","at":5}""")
            println("PROBEX no throw")
        } catch (e: Throwable) {
            println("PROBEX " + e.javaClass.name + " :: " + e.message)
        }
        try {
            org.json.JSONObject(disabledBody)
            println("PROBEY no throw")
        } catch (e: Throwable) {
            println("PROBEY " + e.javaClass.name + " :: " + e.message)
        }
    }

    @Test
    fun `probe parser internals`() {
        val root = org.json.JSONObject(disabledBody)
        println("PROBEZ keys=" + root.keys().asSequence().toList())
        println("PROBEZ ok=" + root.optBoolean("ok", false) + " raw=" + root.opt("ok") + " type=" + root.opt("ok")?.javaClass?.name)
        val i2c = root.optJSONObject("i2c")
        println("PROBEZ i2c=" + (i2c != null) + " enabled=" + i2c?.optBoolean("enabled", false))
        val r = SensorStatusParser.parse(disabledBody)
        println("PROBEZ parsed ok=" + r.ok + " reason=" + r.reason)
    }

    @Test
    fun `rejected ack is reported not thrown`() {
        val s = SensorStatusParser.parse("""{"ok":false,"result":"SENSORSTATUS","at":5}""")
        assertFalse(s.ok)
        assertTrue(s.reason.startsWith("SENSORSTATUS_REJECTED"))
    }

    @Test
    fun `partial vector is no vector`() {
        // Two of three axes is not a reading.
        val body = """{"ok":true,"result":"SENSORSTATUS","at":1,
            "i2c":{"sda":8,"scl":9,"enabled":true,"bus":"PARTIAL"},
            "imu":{"present":true,"valid":true,"reason":"NONE","atMs":1,
                   "accelG":[0.0,1.0],"gyroDps":[null,null,null],
                   "pitchDeg":null,"rollDeg":null,"yawRateDps":null,"headingDeg":null,
                   "headingIntegrated":true,"biasCalibrated":false,"biasDps":null}}"""
        val s = SensorStatusParser.parse(body)
        assertNull(s.imu?.accelG)
        assertNull(s.imu?.gyroDps)
    }

    @Test
    fun `missing headingIntegrated is treated as integrated`() {
        // Absent flag falls back to the claim that never overstates.
        val body = """{"ok":true,"result":"SENSORSTATUS","at":1,
            "imu":{"present":true,"valid":true,"reason":"NONE","atMs":1,"pitchDeg":0.0}}"""
        assertTrue(SensorStatusParser.parse(body).imu?.headingIntegrated == true)
    }

    @Test
    fun `uncalibrated imu is advisory not critical`() {
        val body = liveBody.replace("\"biasCalibrated\":true", "\"biasCalibrated\":false")
        val s = SensorStatusParser.parse(body)
        val w = s.warnings.single { it.kind == SensorWarning.Kind.IMU_UNCALIBRATED }
        assertFalse(w.critical)
    }

    @Test
    fun `low voltage and over current are critical`() {
        val body = liveBody
            .replace("\"underVoltage\":false", "\"underVoltage\":true")
            .replace("\"overCurrent\":false", "\"overCurrent\":true")
        val kinds = SensorStatusParser.parse(body).warnings.filter { it.critical }.map { it.kind }
        assertTrue(kinds.contains(SensorWarning.Kind.UNDER_VOLTAGE))
        assertTrue(kinds.contains(SensorWarning.Kind.OVER_CURRENT))
    }

    @Test
    fun `zero is a real reading and must survive parsing`() {
        // The mirror image of the null rule: a genuine 0.000 A is a measurement, not a gap.
        val s = SensorStatusParser.parse(liveBody.replace("\"currentA\":1.234", "\"currentA\":0.0"))
        assertEquals(0.0, s.power?.currentA)
        assertEquals(true, s.power?.currentValid)
    }

    @Test
    fun `unknown extra fields are ignored`() {
        val body = liveBody.replace("\"ok\":true", "\"ok\":true,\"futureField\":{\"a\":1}")
        assertTrue(SensorStatusParser.parse(body).ok)
    }

    @Test
    fun `status defaults are safe when blocks are absent`() {
        // A body with no i2c/imu/power at all must not look like a healthy robot with zero readings.
        val s = SensorStatusParser.parse("""{"ok":true,"result":"SENSORSTATUS","at":7}""")
        assertTrue(s.ok)
        assertNull(s.i2c)
        assertNull(s.imu)
        assertNull(s.power)
        assertFalse(s.usable)
    }
}
