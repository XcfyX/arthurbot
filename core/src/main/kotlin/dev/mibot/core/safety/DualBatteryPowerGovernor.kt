package dev.mibot.core.safety

/**
 * Root sysfs control intent for Android reference device (/sys/class/power_supply/battery/).
 * - inputSuspend = 1: cuts USB input draw (protects 3S battery off-dock, ensures clean V_base).
 * - inputSuspend = 0, chargingEnabled = 1: draws power from USB to charge phone battery.
 * - inputSuspend = 0, chargingEnabled = 0: bypass mode on dock once phone reaches 100%.
 */
data class PhoneChargeSysfsCommand(
    val inputSuspend: Int,
    val chargingEnabled: Int,
) {
    init {
        require(inputSuspend == 0 || inputSuspend == 1) { "inputSuspend must be 0 or 1" }
        require(chargingEnabled == 0 || chargingEnabled == 1) { "chargingEnabled must be 0 or 1" }
    }

    companion object {
        val CUT_USB = PhoneChargeSysfsCommand(inputSuspend = 1, chargingEnabled = 1)
        val CHARGE_PHONE = PhoneChargeSysfsCommand(inputSuspend = 0, chargingEnabled = 1)
        val BYPASS_FULL = PhoneChargeSysfsCommand(inputSuspend = 0, chargingEnabled = 0)
    }
}

enum class DualBatteryPowerMode {
    OFF_DOCK_NORMAL,
    OFF_DOCK_TOPPING_PHONE,
    NEED_DOCK_LOW_CHASSIS,
    NEED_DOCK_DUAL_LOW,
    DOCKING_CONSERVE,
    ON_DOCK_CHARGING_PHONE,
    ON_DOCK_PHONE_FULL_CHARGING_3S,
    ON_DOCK_BOTH_FULL_READY_UNDOCK,
    UNDOCKING,
}

data class DualBatteryTelemetry(
    val phoneBatteryPct: Int? = null,
    val phoneCharging: Boolean = false,
    val phoneUsbOnline: Boolean = false,
    val chassisVolts: Double? = null,
    val chassisSocPct: Int? = null,
    val chassisCurrentA: Double? = null,
    val isDocked: Boolean = false,
    val isDockingActive: Boolean = false,
    val isUndockingActive: Boolean = false,
    val nowMs: Long = 0L,
)

data class DualBatteryPowerConfig(
    /** Off-dock: when phone drops below this %, top up from 3S if 3S has reserve. */
    val phoneTopUpStartPct: Int = 60,
    /** Off-dock: hysteresis stop threshold for 3S-to-phone top-up. */
    val phoneTopUpStopPct: Int = 85,
    /** Off-dock: if phone is below this % AND 3S cannot top up, trigger auto-dock. */
    val phoneDualLowDockPct: Int = 50,
    /** Minimum 3S SoC % required to share power with the phone off-dock. */
    val chassisReserveForPhoneSocPct: Int = 30,
    /** Minimum 3S bus voltage required to share power with the phone off-dock. */
    val chassisReserveForPhoneVolts: Double = 11.4,
    /** 3S SoC % at or below which auto-dock triggers regardless of phone level. */
    val chassisLowDockSocPct: Int = 20,
    /** 3S bus voltage at or below which (sustained) auto-dock triggers regardless of phone level. */
    val chassisLowDockVolts: Double = 11.1,
    /** Debounce duration for low 3S voltage to ignore transient motor-acceleration sag. */
    val lowVoltageSustainMs: Long = 10_000L,
    /** On-dock phone battery % considered full (switch to bypass). */
    val phoneOnDockFullPct: Int = 99,
    /** On-dock hysteresis % below which phone charging re-enables if still docked. */
    val phoneOnDockRechargePct: Int = 96,
    /** On-dock 3S bus voltage considered full when held steadily in CV taper. */
    val chassisFullVolts: Double = 12.55,
    /** On-dock 3S SoC % considered full only when bus voltage is unavailable. */
    val chassisFullSocPct: Int = 99,
    /**
     * Max |INA226 current| (A) required for CV taper completion when current telemetry is present.
     * Calibrated on ArthurBot hardware where quiescent on-dock chassis draw is ~0.17–0.20 A.
     */
    val chassisFullTaperCurrentA: Double = 0.28,
    /** Steady hold time (3 min) before declaring 3S full and triggering auto-undock. */
    val chassisFullSteadyMs: Long = 180_000L,
    /** Fallback max on-dock duration when 3S telemetry is unavailable (default 3 hours). */
    val maxOnDockFallbackMs: Long = 180 * 60_000L,
)

data class DualBatteryPowerDecision(
    val mode: DualBatteryPowerMode,
    val sysfsCommand: PhoneChargeSysfsCommand,
    val shouldTriggerAutoDock: Boolean,
    val shouldTriggerAutoUndock: Boolean,
    val allowMotionWhileCharging: Boolean,
    val reason: String,
    val summaryZh: String,
)

/**
 * Dual-battery power governance state machine (Android phone + 3S Li-ion chassis).
 *
 * Hardware topology: MBR1045G x2 Schottky OR-ing powers IP6505 (20V on-dock, 3S off-dock).
 * Policy:
 * - Off-dock normal: cut USB (input_suspend=1) to preserve 3S.
 * - Off-dock phone < 60% & 3S healthy (>30% & >11.4V): top up phone from 3S until 85%.
 * - Trigger auto-dock when 3S itself is low (<=20% or <=11.1V sustained), OR both phone (<50%)
 *   and 3S (<=30% or <=11.4V) are low.
 * - During docking/undocking: cut USB immediately to preserve 3S & keep V_base clean.
 * - On-dock: charge phone to 100% (input_suspend=0, charging_enabled=1), then bypass
 *   (charging_enabled=0) while 3S finishes charging.
 * - Once both phone and 3S are full: hold bypass until actual undock begins, and request
 *   automatic straight-forward undock.
 */
class DualBatteryPowerGovernor(
    private val config: DualBatteryPowerConfig = DualBatteryPowerConfig(),
) {
    private var toppingPhoneActive: Boolean = false
    private var onDockPhoneBypassActive: Boolean = false
    private var lowChassisSinceMs: Long? = null
    private var reserveChassisLowSinceMs: Long? = null
    private var chassisFullSinceMs: Long? = null
    private var dockedSinceMs: Long? = null

    fun reset() {
        toppingPhoneActive = false
        onDockPhoneBypassActive = false
        lowChassisSinceMs = null
        reserveChassisLowSinceMs = null
        chassisFullSinceMs = null
        dockedSinceMs = null
    }

    fun evaluate(t: DualBatteryTelemetry): DualBatteryPowerDecision {
        val phonePct = t.phoneBatteryPct?.coerceIn(0, 100)
        val busV = t.chassisVolts?.takeIf { it.isFinite() && it > 0.0 }
        val soc = t.chassisSocPct?.coerceIn(0, 100)
        val now = t.nowMs

        // 1. Active undocking: cut USB so robot leaves dock cleanly on 3S power.
        if (t.isUndockingActive) {
            clearDockTimers()
            toppingPhoneActive = false
            return DualBatteryPowerDecision(
                mode = DualBatteryPowerMode.UNDOCKING,
                sysfsCommand = PhoneChargeSysfsCommand.CUT_USB,
                shouldTriggerAutoDock = false,
                shouldTriggerAutoUndock = false,
                allowMotionWhileCharging = true,
                reason = "undocking_active",
                summaryZh = "正在自动离桩，已切断 USB 取电",
            )
        }

        // 2. Active docking approach/align/push/confirm: cut USB to preserve 3S & keep V_base unpolluted.
        if (t.isDockingActive) {
            clearDockTimers()
            toppingPhoneActive = false
            return DualBatteryPowerDecision(
                mode = DualBatteryPowerMode.DOCKING_CONSERVE,
                sysfsCommand = PhoneChargeSysfsCommand.CUT_USB,
                shouldTriggerAutoDock = false,
                shouldTriggerAutoUndock = false,
                allowMotionWhileCharging = true,
                reason = "docking_conserve_3s",
                summaryZh = "自动回充中，已关闭 3S 给手机补电以保留返航电量",
            )
        }

        // 3. On-dock state: charge phone to 100%, then bypass while 3S finishes; auto-undock when both full.
        if (t.isDocked) {
            toppingPhoneActive = false
            lowChassisSinceMs = null
            reserveChassisLowSinceMs = null
            if (dockedSinceMs == null) dockedSinceMs = now

            val phoneFull = when {
                phonePct == null -> false
                onDockPhoneBypassActive -> phonePct >= config.phoneOnDockRechargePct
                else -> phonePct >= config.phoneOnDockFullPct
            }
            onDockPhoneBypassActive = phoneFull

            // Never trust off-shunt OCV-snapped SoC alone when bus voltage is present;
            // require busV >= 12.55V AND (if current telemetry is present) CV tail current <= 0.15A.
            val currentTapered = t.chassisCurrentA == null || !t.chassisCurrentA.isFinite() ||
                kotlin.math.abs(t.chassisCurrentA) <= config.chassisFullTaperCurrentA
            val chassisFullInstant = when {
                busV != null -> busV >= config.chassisFullVolts && currentTapered
                soc != null -> soc >= config.chassisFullSocPct && currentTapered
                else -> false
            }
            val chassisFullSteady = if (chassisFullInstant) {
                val since = chassisFullSinceMs ?: now.also { chassisFullSinceMs = it }
                (now - since) >= config.chassisFullSteadyMs
            } else {
                chassisFullSinceMs = null
                false
            }
            val fallbackTimeout = (busV == null && soc == null) &&
                ((now - (dockedSinceMs ?: now)) >= config.maxOnDockFallbackMs)

            if (phoneFull && (chassisFullSteady || fallbackTimeout)) {
                return DualBatteryPowerDecision(
                    mode = DualBatteryPowerMode.ON_DOCK_BOTH_FULL_READY_UNDOCK,
                    // Stay on 20V bypass until actual undock motion begins (prevents quiet-hours oscillation).
                    sysfsCommand = PhoneChargeSysfsCommand.BYPASS_FULL,
                    shouldTriggerAutoDock = false,
                    shouldTriggerAutoUndock = true,
                    allowMotionWhileCharging = true,
                    reason = if (chassisFullSteady) "both_batteries_full" else "phone_full_dock_timeout_fallback",
                    summaryZh = "手机与 3S 电池均已充满，旁路稳供待命自动离桩",
                )
            }

            if (phoneFull) {
                return DualBatteryPowerDecision(
                    mode = DualBatteryPowerMode.ON_DOCK_PHONE_FULL_CHARGING_3S,
                    sysfsCommand = PhoneChargeSysfsCommand.BYPASS_FULL,
                    shouldTriggerAutoDock = false,
                    shouldTriggerAutoUndock = false,
                    allowMotionWhileCharging = true,
                    reason = "on_dock_phone_bypass_charging_3s",
                    summaryZh = "在桩充电：手机已满切旁路供电，等待 3S 电池充满",
                )
            }

            return DualBatteryPowerDecision(
                mode = DualBatteryPowerMode.ON_DOCK_CHARGING_PHONE,
                sysfsCommand = PhoneChargeSysfsCommand.CHARGE_PHONE,
                shouldTriggerAutoDock = false,
                shouldTriggerAutoUndock = false,
                allowMotionWhileCharging = true,
                reason = "on_dock_charging_both",
                summaryZh = "在桩充电：20V 同时为手机(${phonePct ?: "?"}%)与 3S 电池充电",
            )
        }

        // Off-dock path
        clearDockTimers()

        // Track sustained low 3S voltage to filter transient motor acceleration dips.
        // Guard against off-shunt INA226 Coulomb-counter drift (e.g. overnight on-dock idle draw
        // drifting soc down while busV stays >12.2V): only trust low soc when busV is absent or
        // plausibly near the low-voltage band.
        val socTrustedLow = (soc != null && soc <= config.chassisLowDockSocPct) &&
            (busV == null || busV <= config.chassisLowDockVolts + 0.3)
        val chassisLowInstant = socTrustedLow ||
            (busV != null && busV <= config.chassisLowDockVolts)
        val chassisLowSustained = if (chassisLowInstant) {
            if (socTrustedLow) {
                true
            } else {
                val since = lowChassisSinceMs ?: now.also { lowChassisSinceMs = it }
                (now - since) >= config.lowVoltageSustainMs
            }
        } else {
            lowChassisSinceMs = null
            false
        }

        val socTrustedReserveLow = (soc != null && soc <= config.chassisReserveForPhoneSocPct) &&
            (busV == null || busV <= config.chassisReserveForPhoneVolts + 0.3)
        val chassisReserveLowInstant = socTrustedReserveLow ||
            (busV != null && busV <= config.chassisReserveForPhoneVolts)
        val chassisReserveLow = if (chassisReserveLowInstant) {
            if (socTrustedReserveLow) {
                true
            } else {
                val since = reserveChassisLowSinceMs ?: now.also { reserveChassisLowSinceMs = it }
                (now - since) >= config.lowVoltageSustainMs
            }
        } else {
            reserveChassisLowSinceMs = null
            false
        }
        val chassisTelemetryKnown = (busV != null || soc != null)
        val chassisCanShareWithPhone = chassisTelemetryKnown && !chassisReserveLow && !chassisLowSustained

        // 4. 3S itself is low -> trigger auto-dock immediately, cut USB draw.
        if (chassisLowSustained) {
            toppingPhoneActive = false
            return DualBatteryPowerDecision(
                mode = DualBatteryPowerMode.NEED_DOCK_LOW_CHASSIS,
                sysfsCommand = PhoneChargeSysfsCommand.CUT_USB,
                shouldTriggerAutoDock = true,
                shouldTriggerAutoUndock = false,
                allowMotionWhileCharging = true,
                reason = "chassis_3s_low_trigger_dock",
                summaryZh = "3S 底盘电量偏低(${soc?.let { "$it%" } ?: busV?.let { "%.2fV".format(it) } ?: "?"})，触发自动回充",
            )
        }

        // 5. Both phone (<50%) and 3S (<=30% / <=11.4V or unknown) are low -> trigger auto-dock.
        if (phonePct != null && phonePct < config.phoneDualLowDockPct && !chassisCanShareWithPhone) {
            toppingPhoneActive = false
            return DualBatteryPowerDecision(
                mode = DualBatteryPowerMode.NEED_DOCK_DUAL_LOW,
                sysfsCommand = PhoneChargeSysfsCommand.CUT_USB,
                shouldTriggerAutoDock = true,
                shouldTriggerAutoUndock = false,
                allowMotionWhileCharging = true,
                reason = "dual_battery_low_trigger_dock",
                summaryZh = "手机(${phonePct}%)与 3S 电量均不足，触发自动回充",
            )
        }

        // 6. Off-dock phone < 60% and 3S has healthy reserve -> top up phone from 3S (hysteresis up to 85%).
        if (phonePct != null && chassisCanShareWithPhone) {
            if (phonePct < config.phoneTopUpStartPct) {
                toppingPhoneActive = true
            } else if (toppingPhoneActive && phonePct >= config.phoneTopUpStopPct) {
                toppingPhoneActive = false
            }
        } else {
            toppingPhoneActive = false
        }

        if (toppingPhoneActive) {
            return DualBatteryPowerDecision(
                mode = DualBatteryPowerMode.OFF_DOCK_TOPPING_PHONE,
                sysfsCommand = PhoneChargeSysfsCommand.CHARGE_PHONE,
                shouldTriggerAutoDock = false,
                shouldTriggerAutoUndock = false,
                allowMotionWhileCharging = true,
                reason = "off_dock_3s_topping_phone",
                summaryZh = "离桩补电：手机(${phonePct}%) < ${config.phoneTopUpStartPct}%，优先用 3S 给手机补电至 ${config.phoneTopUpStopPct}%",
            )
        }

        // 7. Off-dock normal: phone in 60..100% band, cut USB to preserve 3S battery.
        return DualBatteryPowerDecision(
            mode = DualBatteryPowerMode.OFF_DOCK_NORMAL,
            sysfsCommand = PhoneChargeSysfsCommand.CUT_USB,
            shouldTriggerAutoDock = false,
            shouldTriggerAutoUndock = false,
            allowMotionWhileCharging = true,
            reason = "off_dock_normal_cut_usb",
            summaryZh = "离桩运行：手机(${phonePct ?: "?"}%)电量正常，已切断 3S 对手机供电",
        )
    }

    private fun clearDockTimers() {
        dockedSinceMs = null
        chassisFullSinceMs = null
        onDockPhoneBypassActive = false
    }
}
