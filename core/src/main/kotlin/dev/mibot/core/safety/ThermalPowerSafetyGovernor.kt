package dev.mibot.core.safety

enum class PowerThermalMode {
    NOMINAL,
    CHARGING_DESKTOP_ONLY,
    THERMAL_THROTTLE,
    RETURN_HOME_CONSERVE,
    CRITICAL_HALT
}

data class ThermalPowerTelemetry(
    val phoneBatteryPct: Int,
    val phoneTempC: Double,
    val isCharging: Boolean = false,
    val chassisVolts: Double? = null,
    val externalEstopActive: Boolean = false
)

data class ThermalPowerConfig(
    val throttleTempC: Double = 42.0,
    val criticalTempC: Double = 46.0,
    val tempHysteresisC: Double = 2.0,
    val returnHomeBatteryPct: Int = 20,
    val criticalBatteryPct: Int = 10,
    val batteryHysteresisPct: Int = 3,
    val returnHomeChassisVolts: Double = 10.8,
    val criticalChassisVolts: Double = 10.2,
    val chassisVoltsHysteresis: Double = 0.25,
    val throttleMotionScale: Double = 0.65,
    val returnHomeMotionScale: Double = 0.60
) {
    init {
        require(throttleTempC < criticalTempC) { "throttleTempC must be < criticalTempC" }
        require(tempHysteresisC >= 0.0) { "tempHysteresisC must be >= 0" }
        require(criticalBatteryPct in 1 until returnHomeBatteryPct) {
            "criticalBatteryPct must be in 1 until returnHomeBatteryPct"
        }
        require(criticalChassisVolts < returnHomeChassisVolts) {
            "criticalChassisVolts must be < returnHomeChassisVolts"
        }
        require(throttleMotionScale in 0.1..1.0) { "throttleMotionScale must be in [0.1, 1.0]" }
        require(returnHomeMotionScale in 0.1..1.0) { "returnHomeMotionScale must be in [0.1, 1.0]" }
    }
}

data class ThermalPowerDecision(
    val mode: PowerThermalMode,
    val allowMotorArm: Boolean,
    val motionScale: Double,
    val mustReturnHome: Boolean,
    val mustHaltImmediately: Boolean,
    val allowVisionCapture: Boolean,
    val visionIntervalMultiplier: Int,
    val shouldNotifyWechat: Boolean,
    val reason: String,
    val alertSummary: String? = null
)

/**
 * Unified phone + chassis power/thermal safety governor for ArthurBot.
 *
 * Enforces fail-closed motor locking on ESTOP, critical battery/thermal faults, and active charging
 * (seamlessly keeping pure desktop voice/remote/L0 companionship active while preventing cable drag),
 * with hysteresis to avoid threshold chatter and state-transition-only remote alerts (zero artificial
 * time cooldown).
 */
class ThermalPowerSafetyGovernor(
    private val config: ThermalPowerConfig = ThermalPowerConfig()
) {
    private var lastMode: PowerThermalMode = PowerThermalMode.NOMINAL
    private var thermalCriticalLatched: Boolean = false
    private var thermalThrottleLatched: Boolean = false
    private var lowPowerReturnLatched: Boolean = false

    fun reset() {
        lastMode = PowerThermalMode.NOMINAL
        thermalCriticalLatched = false
        thermalThrottleLatched = false
        lowPowerReturnLatched = false
    }

    fun evaluate(telemetry: ThermalPowerTelemetry): ThermalPowerDecision {
        val batteryPct = telemetry.phoneBatteryPct.coerceIn(0, 100)
        val tempC = telemetry.phoneTempC
        val validChassisV = telemetry.chassisVolts?.takeIf { it.isFinite() && it > 0.0 }

        // 1. External ESTOP always wins and never weakens STOP/ESTOP chain.
        if (telemetry.externalEstopActive) {
            return commit(
                mode = PowerThermalMode.CRITICAL_HALT,
                allowMotorArm = false,
                motionScale = 0.0,
                mustReturnHome = false,
                mustHaltImmediately = true,
                allowVisionCapture = false,
                visionIntervalMultiplier = 4,
                reason = "external_estop_active",
                alertSummary = "急停已触发，底盘运动已锁定"
            )
        }

        // 2. Non-finite temperature sensor reading fails closed.
        if (!tempC.isFinite()) {
            thermalCriticalLatched = true
            return commit(
                mode = PowerThermalMode.CRITICAL_HALT,
                allowMotorArm = false,
                motionScale = 0.0,
                mustReturnHome = false,
                mustHaltImmediately = true,
                allowVisionCapture = false,
                visionIntervalMultiplier = 4,
                reason = "invalid_temp_sensor_reading",
                alertSummary = "温度传感器读数异常，已 fail-closed 锁定底盘"
            )
        }

        // Update thermal hysteresis latches
        if (tempC >= config.criticalTempC) {
            thermalCriticalLatched = true
            thermalThrottleLatched = true
        } else if (thermalCriticalLatched && tempC <= config.criticalTempC - config.tempHysteresisC) {
            thermalCriticalLatched = false
        }

        if (tempC >= config.throttleTempC) {
            thermalThrottleLatched = true
        } else if (thermalThrottleLatched && tempC <= config.throttleTempC - config.tempHysteresisC) {
            thermalThrottleLatched = false
        }

        // 3. Critical thermal fault overrides even charging/desktop vision load.
        if (thermalCriticalLatched) {
            return commit(
                mode = PowerThermalMode.CRITICAL_HALT,
                allowMotorArm = false,
                motionScale = 0.0,
                mustReturnHome = false,
                mustHaltImmediately = true,
                allowVisionCapture = false,
                visionIntervalMultiplier = 4,
                reason = "phone_temp_critical",
                alertSummary = "机身温度过高（${formatOneDecimal(tempC)}°C），已停止运动并暂停视觉采集降温"
            )
        }

        // 4. Charging locks motors to prevent cable/dock drag while allowing desktop companionship.
        if (telemetry.isCharging) {
            lowPowerReturnLatched = false
            return commit(
                mode = PowerThermalMode.CHARGING_DESKTOP_ONLY,
                allowMotorArm = false,
                motionScale = 0.0,
                mustReturnHome = false,
                mustHaltImmediately = false,
                allowVisionCapture = !thermalThrottleLatched,
                visionIntervalMultiplier = if (thermalThrottleLatched) 2 else 1,
                reason = "charging_desktop_lock",
                alertSummary = if (lastMode == PowerThermalMode.CRITICAL_HALT || lastMode == PowerThermalMode.RETURN_HOME_CONSERVE) {
                    "已接入充电（${batteryPct}%），切换为桌面陪伴模式并锁定电机"
                } else {
                    null
                }
            )
        }

        // 5. Critical phone or chassis battery -> immediate halt & disarm.
        val phoneCritical = batteryPct <= config.criticalBatteryPct
        val chassisCritical = validChassisV != null && validChassisV <= config.criticalChassisVolts
        if (phoneCritical || chassisCritical) {
            val detail = when {
                phoneCritical && chassisCritical ->
                    "手机电量过低（${batteryPct}%）且底盘电压过低（${formatOneDecimal(validChassisV!!)}V）"
                phoneCritical ->
                    "手机电量过低（${batteryPct}%）"
                else ->
                    "底盘电压过低（${formatOneDecimal(validChassisV!!)}V）"
            }
            return commit(
                mode = PowerThermalMode.CRITICAL_HALT,
                allowMotorArm = false,
                motionScale = 0.0,
                mustReturnHome = false,
                mustHaltImmediately = true,
                allowVisionCapture = false,
                visionIntervalMultiplier = 4,
                reason = if (phoneCritical) "phone_battery_critical" else "chassis_voltage_critical",
                alertSummary = "${detail}，已触发安全停机与电机失能"
            )
        }

        // 6. Low phone or chassis battery -> return-home conservation with hysteresis.
        val phoneLowNow = batteryPct <= config.returnHomeBatteryPct
        val chassisLowNow = validChassisV != null && validChassisV <= config.returnHomeChassisVolts
        val phoneRecovered = batteryPct >= config.returnHomeBatteryPct + config.batteryHysteresisPct
        val chassisRecovered = validChassisV == null || validChassisV >= config.returnHomeChassisVolts + config.chassisVoltsHysteresis

        if (phoneLowNow || chassisLowNow) {
            lowPowerReturnLatched = true
        } else if (lowPowerReturnLatched && phoneRecovered && chassisRecovered) {
            lowPowerReturnLatched = false
        }

        if (lowPowerReturnLatched) {
            val scale = if (thermalThrottleLatched) {
                minOf(config.returnHomeMotionScale, config.throttleMotionScale)
            } else {
                config.returnHomeMotionScale
            }
            val detail = if (chassisLowNow && validChassisV != null) {
                "底盘电压偏低（${formatOneDecimal(validChassisV)}V）"
            } else {
                "手机电量偏低（${batteryPct}%）"
            }
            return commit(
                mode = PowerThermalMode.RETURN_HOME_CONSERVE,
                allowMotorArm = true,
                motionScale = scale,
                mustReturnHome = true,
                mustHaltImmediately = false,
                allowVisionCapture = false,
                visionIntervalMultiplier = 3,
                reason = if (chassisLowNow) "chassis_voltage_low_return_home" else "phone_battery_low_return_home",
                alertSummary = "${detail}，已切入节能返航模式"
            )
        }

        // 7. Thermal throttle (non-critical).
        if (thermalThrottleLatched) {
            return commit(
                mode = PowerThermalMode.THERMAL_THROTTLE,
                allowMotorArm = true,
                motionScale = config.throttleMotionScale,
                mustReturnHome = false,
                mustHaltImmediately = false,
                allowVisionCapture = true,
                visionIntervalMultiplier = 2,
                reason = "phone_temp_throttle",
                alertSummary = null
            )
        }

        // 8. Nominal full-capability state.
        return commit(
            mode = PowerThermalMode.NOMINAL,
            allowMotorArm = true,
            motionScale = 1.0,
            mustReturnHome = false,
            mustHaltImmediately = false,
            allowVisionCapture = true,
            visionIntervalMultiplier = 1,
            reason = "nominal",
            alertSummary = if (lastMode == PowerThermalMode.CRITICAL_HALT) {
                "温控与电源已恢复正常，解除安全停机限制"
            } else {
                null
            }
        )
    }

    private fun commit(
        mode: PowerThermalMode,
        allowMotorArm: Boolean,
        motionScale: Double,
        mustReturnHome: Boolean,
        mustHaltImmediately: Boolean,
        allowVisionCapture: Boolean,
        visionIntervalMultiplier: Int,
        reason: String,
        alertSummary: String?
    ): ThermalPowerDecision {
        val transitioned = mode != lastMode
        val shouldNotify = transitioned && alertSummary != null && (
            mode == PowerThermalMode.CRITICAL_HALT ||
                mode == PowerThermalMode.RETURN_HOME_CONSERVE ||
                lastMode == PowerThermalMode.CRITICAL_HALT ||
                (lastMode == PowerThermalMode.RETURN_HOME_CONSERVE && mode == PowerThermalMode.CHARGING_DESKTOP_ONLY)
            )
        lastMode = mode
        return ThermalPowerDecision(
            mode = mode,
            allowMotorArm = allowMotorArm,
            motionScale = motionScale,
            mustReturnHome = mustReturnHome,
            mustHaltImmediately = mustHaltImmediately,
            allowVisionCapture = allowVisionCapture,
            visionIntervalMultiplier = visionIntervalMultiplier,
            shouldNotifyWechat = shouldNotify,
            reason = reason,
            alertSummary = if (shouldNotify) alertSummary else null
        )
    }

    private fun formatOneDecimal(value: Double): String {
        val scaled = kotlin.math.round(value * 10.0).toLong()
        val whole = scaled / 10
        val frac = kotlin.math.abs(scaled % 10)
        return "$whole.$frac"
    }
}
