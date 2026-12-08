package dev.mibot.runtime.esp

/**
 * Firmware `WHEELMASK` grammar and the operator-facing text built from it.
 *
 * Bit 0..3 = LF, LR, RF, RR (the firmware's fixed order); a set bit means that wheel is **out of
 * service**. The mask is the USER's choice and the only source of driving authority (F2 §3): the
 * firmware's automatic monitor is shadow-only and may only report a suspicion, so nothing here
 * turns a suspicion into a mask change or a recovery action.
 *
 * Kept free of Android/Compose imports so the host JVM tests can run it directly.
 */
object DegradedWheels {
    const val MASK_ALL = 0xF
    val wheelNames: List<String> = listOf("LF", "LR", "RF", "RR")

    /** The four two-wheel modes the App offers: one wheel out of service on each side. */
    val twoWheelChoices: List<TwoWheelChoice> = listOf(5, 6, 9, 10).map { mask ->
        TwoWheelChoice(mask, modeText(mask))
    }

    data class TwoWheelChoice(val mask: Int, val label: String)

    fun sanitize(mask: Int): Int = mask and MASK_ALL

    fun wheelDisabled(wheelMask: Int, wheel: Int): Boolean =
        wheel in 0..3 && sanitize(wheelMask) and (1 shl wheel) != 0

    /** Set when the firmware says so, or when a reported mask has any wheel out of service. */
    fun isDegraded(degraded: Boolean, wheelMask: Int, maskKnown: Boolean): Boolean =
        degraded || (maskKnown && sanitize(wheelMask) != 0)

    fun maskedNames(mask: Int): String =
        wheelNames.filterIndexed { i, _ -> wheelDisabled(mask, i) }.joinToString("+")

    fun activeNames(mask: Int): String =
        wheelNames.filterIndexed { i, _ -> !wheelDisabled(mask, i) }.joinToString("+")

    fun modeText(mask: Int): String {
        val m = sanitize(mask)
        return when {
            m == 0 -> "四轮全开"
            m == MASK_ALL -> "全轮屏蔽"
            Integer.bitCount(m) == 1 -> "三轮（屏蔽 ${maskedNames(m)}）"
            Integer.bitCount(m) == 2 -> "二轮（屏蔽 ${maskedNames(m)}，剩 ${activeNames(m)}）"
            Integer.bitCount(m) == 3 -> "单轮（屏蔽 ${maskedNames(m)}，剩 ${activeNames(m)}）"
            else -> "屏蔽 ${maskedNames(m)}"
        }
    }

    /** The exact single token the firmware parses: NONE / LF / LR / RF / RR / ALL / decimal mask. */
    fun commandToken(mask: Int): String = when (val m = sanitize(mask)) {
        0 -> "NONE"
        1 -> "LF"
        2 -> "LR"
        4 -> "RF"
        8 -> "RR"
        MASK_ALL -> "ALL"
        else -> m.toString()
    }

    /**
     * Shadow-monitor hint. The firmware's `autoSuspect` grants nothing, so the App must not show a
     * restore/apply button next to it; time or a reconnect must never clear it either.
     */
    fun suspectText(autoSuspect: Int): String? {
        val m = sanitize(autoSuspect)
        if (m == 0) return null
        return "检测到怀疑：${maskedNames(m)} 轮（仅提示，不会自动禁用）"
    }

    /**
     * Planning, exploration and going home all depend on a four-wheel chassis being able to follow a
     * route; while a wheel is out of service those entries are refused. Manual driving stays free.
     */
    fun navRefusal(degraded: Boolean, wheelMask: Int, maskKnown: Boolean): String? {
        if (!isDegraded(degraded, wheelMask, maskKnown)) return null
        val m = sanitize(wheelMask)
        val mode = if (m == 0) "降级模式" else modeText(m)
        return "$mode：规划、探索、回家已停用；手动驾驶不受限制。"
    }

    /** The effective manual PWM ceiling as the firmware reports it (120 while degraded). */
    fun speedCeiling(reported: Int): Int = reported.coerceIn(1, 255)

    fun clampSpeed(speed: Int, ceiling: Int): Int = speed.coerceIn(1, speedCeiling(ceiling))

    /**
     * `speedFields.disabled[4]` readback. A partial or wrongly sized array is never folded into
     * wheel numbers: an unknown wheel is left unknown rather than paired with the wrong name.
     */
    fun disabledFieldText(disabled: List<Boolean>): String? {
        if (disabled.size != wheelNames.size || disabled.none { it }) return null
        return wheelNames.filterIndexed { i, _ -> disabled[i] }.joinToString("+")
    }
}
