package dev.mibot.core.sensor

import org.json.JSONObject

object SensorStatusParser {

    const val INVALID = "SENSORSTATUS_INVALID"

    fun parse(json: String, receivedAtMs: Long = 0L): SensorStatus = try {
        parseObject(JSONObject(json), receivedAtMs)
    } catch (e: Exception) {
        // A body that does not even parse is a whole-package problem, reported as such.
        SensorStatus.unavailable(INVALID + ":" + e.javaClass.simpleName, receivedAtMs)
    }

    private fun parseObject(root: JSONObject, receivedAtMs: Long): SensorStatus {
        val ok = root.optBoolean("ok", false)
        val result = root.optString("result").takeIf { it.isNotEmpty() }
        if (!ok) {
            return SensorStatus(false, "SENSORSTATUS_REJECTED" + (result?.let { ":$it" } ?: ""), null, null,
                longOrNull(root, "at"), null, null, null, receivedAtMs)
        }
        return SensorStatus(
            ok = true,
            reason = "",
            protocol = root.optString("protocol").takeIf { it.isNotEmpty() },
            boot = longOrNull(root, "boot"),
            atMs = longOrNull(root, "at"),
            i2c = root.optJSONObject("i2c")?.let(::parseBus),
            imu = root.optJSONObject("imu")?.let(::parseImu),
            power = root.optJSONObject("power")?.let(::parsePower),
            receivedAtMs = receivedAtMs,
        )
    }

    private fun parseBus(o: JSONObject) = SensorBusInfo(
        sda = o.optInt("sda", -1),
        scl = o.optInt("scl", -1),
        enabled = o.optBoolean("enabled", false),
        bus = o.optString("bus").ifEmpty { "UNKNOWN" },
    )

    private fun parseImu(o: JSONObject) = ImuStatus(
        present = o.optBoolean("present", false),
        valid = o.optBoolean("valid", false),
        reason = o.optString("reason").ifEmpty { "UNKNOWN" },
        atMs = longOrNull(o, "atMs"),
        accelG = doubles(o, "accelG", 3),
        gyroDps = doubles(o, "gyroDps", 3),
        pitchDeg = doubleOrNull(o, "pitchDeg"),
        rollDeg = doubleOrNull(o, "rollDeg"),
        yawRateDps = doubleOrNull(o, "yawRateDps"),
        headingDeg = doubleOrNull(o, "headingDeg"),
        // Absent flag means "assume integrated": the safe reading, which never claims a measured heading.
        headingIntegrated = if (o.has("headingIntegrated")) o.optBoolean("headingIntegrated") else true,
        biasCalibrated = o.optBoolean("biasCalibrated", false),
        biasDps = doubles(o, "biasDps", 3),
    )

    private fun parsePower(o: JSONObject) = PowerStatus(
        present = o.optBoolean("present", false),
        valid = o.optBoolean("valid", false),
        reason = o.optString("reason").ifEmpty { "UNKNOWN" },
        atMs = longOrNull(o, "atMs"),
        busV = doubleOrNull(o, "busV"),
        shuntMv = doubleOrNull(o, "shuntMv"),
        currentA = doubleOrNull(o, "currentA"),
        powerW = doubleOrNull(o, "powerW"),
        chargeMah = doubleOrNull(o, "chargeMah"),
        energyWh = doubleOrNull(o, "energyWh"),
        voltageValid = o.optBoolean("voltageValid", false),
        currentValid = o.optBoolean("currentValid", false),
        shuntOhm = doubleOrNull(o, "shuntOhm"),
        calibrationRegister = if (o.has("calibrationRegister") && !o.isNull("calibrationRegister")) o.optInt("calibrationRegister") else null,
        underVoltage = o.optBoolean("underVoltage", false),
        overCurrent = o.optBoolean("overCurrent", false),
    )

    /** A `null`, absent or non-finite number is no measurement at all. */
    private fun doubleOrNull(o: JSONObject, name: String): Double? {
        if (!o.has(name) || o.isNull(name)) return null
        val v = o.optDouble(name, Double.NaN)
        return if (v.isNaN() || v.isInfinite()) null else v
    }

    private fun longOrNull(o: JSONObject, name: String): Long? {
        if (!o.has(name) || o.isNull(name)) return null
        val v = o.optLong(name, Long.MIN_VALUE)
        return if (v == Long.MIN_VALUE) null else v
    }

    /** A three-axis vector is all-or-nothing: a partial vector is no vector. */
    private fun doubles(o: JSONObject, name: String, size: Int): List<Double>? {
        if (!o.has(name) || o.isNull(name)) return null
        val array = o.optJSONArray(name) ?: return null
        if (array.length() != size) return null
        return (0 until size).map { i ->
            if (array.isNull(i)) return null
            val v = array.optDouble(i, Double.NaN)
            if (v.isNaN() || v.isInfinite()) return null
            v
        }
    }
}
