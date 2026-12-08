package dev.mibot.core.link

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser

/**
 * Adapter for the *deployed main firmware* read-only endpoints:
 * /api/odom, /api/power, /api/imu.
 *
 * Never infers missing history, runtime, SOC or pose. Every optional response must
 * refer to the same ESP boot as odometry. A failed optional sensor read is unknown,
 * not a zero value; a cross-boot response invalidates the whole composite frame.
 */
object RobotMainApiParser {
    fun parseSnapshot(
        odomJson: String,
        powerJson: String?,
        imuJson: String?,
    ): RobotStateResult<RobotSnapshot> {
        val odom = json(odomJson) ?: return RobotStateResult.Malformed("invalid /api/odom JSON")
        if (odom.boolean("ok") != true || odom.string("result") != "ODOMETRY")
            return RobotStateResult.Malformed("invalid /api/odom envelope")
        val boot = odom.string("boot")?.takeIf { it.isNotBlank() }
            ?: return RobotStateResult.MissingBoot("/api/odom")
        var crossBoot = false
        fun optional(body: String?, result: String?): JsonObject? {
            val obj = body?.let(::json) ?: return null
            if (obj.boolean("ok") != true || result != null && obj.string("result") != result) return null
            val sensorBoot = obj.string("boot")
            if (sensorBoot == null || sensorBoot != boot) {
                crossBoot = true
                return null
            }
            return obj
        }
        val power = optional(powerJson, "POWERSTATUS")
        val imu = optional(imuJson, null)
        if (crossBoot) return RobotStateResult.Malformed("sensor boot differs from odometry boot")

        val poseValid = odom.boolean("valid") == true &&
            odom.number("xMm") != null && odom.number("yMm") != null &&
            odom.number("headingDeg") != null
        val pose = RobotPose(
            valid = poseValid,
            reason = odom.string("reason"),
            xMm = odom.number("xMm").takeIf { poseValid },
            yMm = odom.number("yMm").takeIf { poseValid },
            headingDeg = odom.number("headingDeg").takeIf { poseValid },
            speedMmS = odom.number("linearMmS").takeIf { poseValid },
            distanceMm = odom.number("distanceMm").takeIf { poseValid },
            estimated = true, // the firmware explicitly reports local relative odometry
            calibrated = odom.boolean("geometryCalibrated") == true,
            slipSuspected = odom.boolean("slipSuspected") == true,
        )
        val attitude = imu?.let {
            val valid = it.boolean("imuValid") == true &&
                it.number("pitchDeg") != null && it.number("rollDeg") != null
            val gyro = (it.get("gyroDps") as? JsonArray)?.takeIf { a -> a.size() == 3 }
                ?.mapNotNull { component -> component.finiteNumber() }
                ?.takeIf { axes -> axes.size == 3 }
            RobotAttitude(
                valid = valid,
                reason = it.string("imuReason"),
                ageMs = it.long("ageMs"),
                pitchDeg = it.number("pitchDeg").takeIf { valid },
                rollDeg = it.number("rollDeg").takeIf { valid },
                yawDeg = it.number("yawAngleDeg").takeIf { valid },
                gyroDps = gyro.takeIf { valid },
                estimated = true, // integrated relative yaw, not absolute compass heading
            )
        }
        val battery = power?.let {
            val voltageValid = it.boolean("voltageValid") == true
            val currentValid = it.boolean("currentValid") == true
            val busV = it.number("busV").takeIf { voltageValid }
            val rawSoc = it.number("socPercent")
            val rawSocValid = it.boolean("socValid") == true && rawSoc != null && rawSoc in 0.0..100.0
            // 兼容旧固件 BatterySoc 库仑计卡死 0% 的情况：仅当固件明确声明 socValid=true 且 socPercent==0、
            // 同时母线电压有效且 >=10.2V（3.4V/节以上）时，按 3S LiPo OCV 曲线纠偏；socValid=false 时绝不捏造电量。
            val estimatedFromVoltage = if (busV != null && busV >= 10.2 && rawSocValid && rawSoc == 0.0) {
                estimate3SLipoPercent(busV)
            } else null
            val effectiveSoc = estimatedFromVoltage ?: rawSoc.takeIf { rawSocValid }
            val socValid = effectiveSoc != null
            RobotPower(
                voltageV = busV,
                currentA = it.number("currentA").takeIf { currentValid },
                powerW = it.number("powerW").takeIf { currentValid },
                averageW = null, peakW = null,
                // Firmware values are signed accumulations since boot; see the UI label.
                consumedMah = it.number("chargeMah").takeIf { currentValid },
                consumedWh = it.number("energyWh").takeIf { currentValid },
                socPercent = effectiveSoc,
                remainingWh = null, runtimeMin = null,
                currentValid = currentValid, voltageValid = voltageValid,
                socValid = socValid,
                reason = it.string("reason"),
                standbyWh = null, runningWh = null,
            )
        }
        return RobotStateResult.Ok(RobotSnapshot(
            boot = boot, at = odom.long("at"),
            attitude = attitude, pose = pose, power = battery,
            task = null, config = null, // goal is fetched independently from /api/goal
        ))
    }

    private fun json(text: String): JsonObject? =
        runCatching { JsonParser.parseString(text) as? JsonObject }.getOrNull()

    private fun JsonObject.string(key: String): String? = get(key)?.let { value ->
        if (value.isJsonNull || !value.isJsonPrimitive) null
        else runCatching { value.asString }.getOrNull()
    }

    private fun JsonObject.boolean(key: String): Boolean? {
        val p = get(key)?.takeIf { it.isJsonPrimitive }?.asJsonPrimitive ?: return null
        return when {
            p.isBoolean -> p.asBoolean
            p.isString -> when (p.asString) { "true" -> true; "false" -> false; else -> null }
            else -> null
        }
    }

    private fun JsonObject.number(key: String): Double? = get(key)?.finiteNumber()

    private fun JsonElement.finiteNumber(): Double? {
        if (!isJsonPrimitive) return null
        val p = asJsonPrimitive
        if (!p.isNumber) return null
        return runCatching { p.asDouble }.getOrNull()?.takeIf { it.isFinite() }
    }

    private fun JsonObject.long(key: String): Long? =
        number(key)?.takeIf { it >= 0.0 && it <= Long.MAX_VALUE.toDouble() }?.toLong()

    /** 3S LiPo OCV 分段线性估算（与固件 battery_percent.c 曲线一致，单位 V）。 */
    private fun estimate3SLipoPercent(busV: Double): Double {
        val cellMv = (busV * 1000.0) / 3.0
        val table = arrayOf(
            3306.0 to 0.0, 3675.0 to 5.0, 3687.0 to 10.0, 3710.0 to 15.0, 3741.0 to 20.0,
            3762.0 to 25.0, 3775.0 to 30.0, 3784.0 to 35.0, 3793.0 to 40.0, 3806.0 to 45.0,
            3821.0 to 50.0, 3841.0 to 55.0, 3884.0 to 60.0, 3918.0 to 65.0, 3945.0 to 70.0,
            3975.0 to 75.0, 4008.0 to 80.0, 4045.0 to 85.0, 4086.0 to 90.0, 4129.0 to 95.0,
            4177.0 to 100.0,
        )
        if (cellMv <= table.first().first) return 0.0
        if (cellMv >= table.last().first) return 100.0
        for (i in 1 until table.size) {
            val (v0, p0) = table[i - 1]
            val (v1, p1) = table[i]
            if (cellMv <= v1) {
                val frac = (cellMv - v0) / (v1 - v0)
                return kotlin.math.round(p0 + frac * (p1 - p0))
            }
        }
        return 100.0
    }
}
