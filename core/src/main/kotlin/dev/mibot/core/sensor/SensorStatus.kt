package dev.mibot.core.sensor


/**
 * One physical quantity that may be **unavailable**.
 *
 * The contract is blunt about this: a sensor that is not wired, not enabled or not calibrated reports
 * `null`, never `0`. Zero is a measurement and would be shown to the operator as one — `0.00 V` looks like a
 * dead battery, `0.00 A` looks like a stalled motor. So every value here carries its own presence, and the
 * whole package carries [SensorStatus.reason] so the interface can say *why* something is missing.
 *
 * [valid] is the source's own claim about the number. A value can be present and still invalid (a stale
 * sample); the interface shows it as unavailable with the reason, not as a reading.
 */
data class SensorReading<T>(
    val value: T?,
    val valid: Boolean,
    val reason: String,
) {
    companion object {
        fun <T> missing(reason: String): SensorReading<T> = SensorReading(null, false, reason)
    }
}

/** The I²C bus the two modules sit on, exactly as the firmware reports it. */
data class SensorBusInfo(
    val sda: Int,
    val scl: Int,
    val enabled: Boolean,
    val bus: String,
)

/**
 * MPU6050 as the firmware reports it.
 *
 * [headingIntegrated] is part of the contract for a reason: the heading is an **integral of the gyro**, not a
 * measurement, so it drifts and must never be presented as an absolute compass reading. [yawRateDps] and
 * [headingDeltaDeg] are the only numbers a future yaw-regulation loop may read, and nothing in this file
 * acts on them.
 */
data class ImuStatus(
    val present: Boolean,
    val valid: Boolean,
    val reason: String,
    val atMs: Long?,
    val accelG: List<Double>?,
    val gyroDps: List<Double>?,
    val pitchDeg: Double?,
    val rollDeg: Double?,
    val yawRateDps: Double?,
    val headingDeg: Double?,
    val headingIntegrated: Boolean,
    val biasCalibrated: Boolean,
    val biasDps: List<Double>?,
)

/**
 * INA226 as the firmware reports it.
 *
 * [voltageValid] and [currentValid] are independent on purpose. The shunt may not be in the battery's main
 * path, in which case voltage is a real measurement and current/power/charge are not measurements at all —
 * [SensorStatus.power] then carries `null` for those and the interface says 不可用 instead of printing a
 * plausible-looking `0.00 A`.
 */
data class PowerStatus(
    val present: Boolean,
    val valid: Boolean,
    val reason: String,
    val atMs: Long?,
    val busV: Double?,
    val shuntMv: Double?,
    val currentA: Double?,
    val powerW: Double?,
    val chargeMah: Double?,
    val energyWh: Double?,
    val voltageValid: Boolean,
    val currentValid: Boolean,
    val shuntOhm: Double?,
    val calibrationRegister: Int?,
    val underVoltage: Boolean,
    val overCurrent: Boolean,
)

/**
 * One `SENSORSTATUS` reply.
 *
 * [usable] is false when the reply itself could not be trusted (malformed JSON, or `ok:false`), and then
 * [reason] says why and the two module blocks are [absent]. A parse failure is reported, never thrown: the
 * console must still draw, and the rest of the app (four wheels, STOP, telemetry) must not care.
 */
data class SensorStatus(
    val ok: Boolean,
    val reason: String,
    val protocol: String?,
    val boot: Long?,
    val atMs: Long?,
    val i2c: SensorBusInfo?,
    val imu: ImuStatus?,
    val power: PowerStatus?,
    val receivedAtMs: Long,
) {
    /** Whether anything at all is readable: the bus is up and at least one module answered. */
    val usable: Boolean get() = ok && i2c?.enabled == true && (imu != null || power != null)

    /** Anomalies to show in the warning strip. Only flags the firmware raised — nothing is inferred here. */
    val warnings: List<SensorWarning>
        get() {
            val out = mutableListOf<SensorWarning>()
            power?.let { p ->
                if (p.overCurrent) out += SensorWarning(SensorWarning.Kind.OVER_CURRENT, true)
                if (p.underVoltage) out += SensorWarning(SensorWarning.Kind.UNDER_VOLTAGE, true)
                // A module that is on the bus but not reporting valid data is a warning, not an error: the
                // wheels, STOP and the watchdog are unaffected by it.
                if (p.present && !p.valid) out += SensorWarning(SensorWarning.Kind.POWER_INVALID, false)
            }
            imu?.let { i ->
                if (i.present && !i.valid) out += SensorWarning(SensorWarning.Kind.IMU_INVALID, false)
                if (i.present && i.valid && !i.biasCalibrated) out += SensorWarning(SensorWarning.Kind.IMU_UNCALIBRATED, false)
            }
            if (i2c?.enabled != true) out += SensorWarning(SensorWarning.Kind.BUS_DISABLED, false)
            return out
        }

    companion object {
        fun unavailable(reason: String, atMs: Long = 0L) =
            SensorStatus(false, reason, null, null, null, null, null, null, atMs)
    }
}

/**
 * One entry of the warning strip.
 *
 * [critical] is true only for the two flags the firmware raises about the power path. Everything else is
 * advisory — this class never decides that a sensor problem stops anything, because nothing in the product
 * does that today and the owner's instruction is that nothing may start doing it.
 */
data class SensorWarning(val kind: Kind, val critical: Boolean) {
    enum class Kind { UNDER_VOLTAGE, OVER_CURRENT, POWER_INVALID, IMU_INVALID, IMU_UNCALIBRATED, BUS_DISABLED }
}

/**
 * Parses one `SENSORSTATUS` JSON body into [SensorStatus].
 *
 * Parsing lives in `dev.mibot.core.sensor.SensorStatusParser`, not here: the :app unit tests run against
 * the android.jar stub, where org.json throws "not mocked", so a parser in this module could not be tested
 * on the JVM. Keeping the model here and the parser there means the frozen field names have exactly one
 * implementation and that implementation has tests.
 */
