package dev.mibot.core.link

import com.google.gson.JsonObject
import com.google.gson.JsonParser

/**
 * Runtime count-gate and bench calibration, as the firmware reports them.
 *
 * The main-line firmware open-sourced in `firmware/motor-bench/motor_bench/Safety.h` +
 * `MotionParams.h` keeps the count-goal qualification in **runtime state** (switch + NVS calibration),
 * not in a compile-time constant. This file is the host-side reading of that state and the frame
 * builders that change it; it never decides on its own whether motion is allowed.
 *
 * Two rules that matter for callers:
 *
 *  - **[qualified] is the firmware's answer, not ours.** A host may render it, but must not recompute
 *    it from the numbers it received: the preconditions include hardware readiness and the watchdog,
 *    which the gate status does not expose separately.
 *  - **A stored switch does not outrank the calibration.** The firmware closes the count gate on every
 *    calibration write, so a host that saves a parameter has to re-open the gate deliberately.
 *
 * @param cpr per-wheel counts per revolution in LF/LR/RF/RR order, as stored.
 * @param diameterMm per-wheel wheel diameter in millimetres, as stored.
 * @param compensationPermille per-wheel speed trim in per-mille (1000 == 100%).
 * @param calibratedMask bit i set == the operator asserted wheel i and it passed the sanity gate.
 * @param closedLoopRequested whether the stored record asks for closed-loop motion at all.
 * @param gateEnabled the runtime switch (`GATEOPEN`/`GATECLOSE`).
 * @param gateLatched the switch was closed by a refusal and needs an explicit open.
 * @param calibrationOnly the gate is in the bounded calibration mode (`GATECAL`).
 * @param qualified the build-time ceiling, hardware readiness, watchdog and calibration all agree.
 */
data class EspGateStatus(
    val cpr: List<Int>,
    val diameterMm: List<Int>,
    val compensationPermille: List<Int>,
    val calibratedMask: Int,
    val closedLoopRequested: Boolean,
    val gateEnabled: Boolean,
    val gateLatched: Boolean,
    val qualified: Boolean,
    val calibrationOnly: Boolean,
    val hil: Boolean,
    val refusal: String,
) {
    init {
        require(cpr.size == 4 && diameterMm.size == 4 && compensationPermille.size == 4) {
            "gate status must carry four wheels"
        }
    }

    fun calibrated(wheel: Int): Boolean = wheel in 0..3 && (calibratedMask and (1 shl wheel)) != 0

    /** True only when every wheel carries an operator-asserted, in-range record. */
    val allWheelsCalibrated: Boolean get() = calibratedMask and 0xF == 0xF

    /** The one-line reason the operator sees; never blank. */
    fun refusalText(): String = when {
        qualified -> "已合格（实体运动仍需 ARM 与租约）"
        refusal.isNotBlank() && refusal != "NONE" -> refusal
        else -> "未合格"
    }

    companion object {
        /** Firmware bounds, mirrored so a host never sends a value the board must reject. */
        val CPR_RANGE = 1..100000
        val DIAMETER_MM_RANGE = 5..500
        val COMPENSATION_PERMILLE_RANGE = 500..2000

        /**
         * Parse a `GATESTATUS` reply. Returns null for anything that is not that envelope, so a caller
         * cannot mistake a normal status frame for gate state. Never throws.
         */
        fun parse(raw: String): EspGateStatus? = runCatching {
            require(raw.length <= 2048)
            val root = JsonParser.parseString(raw)
            require(root.isJsonObject) { "not an object" }
            val json = root.asJsonObject
            require(json.stringOrNull("result") == "GATESTATUS") { "not a gate status" }
            EspGateStatus(
                cpr = intQuad(json, "cpr"),
                diameterMm = intQuad(json, "diameterMm"),
                compensationPermille = intQuad(json, "compensation"),
                calibratedMask = json.intOr(0, "calibratedMask"),
                closedLoopRequested = json.boolOr("closedLoopRequested"),
                gateEnabled = json.boolOr("enabled"),
                gateLatched = json.boolOr("latched"),
                qualified = json.boolOr("qualified"),
                calibrationOnly = json.boolOr("calibrationOnly"),
                hil = json.boolOr("hil"),
                refusal = json.stringOrNull("refusal") ?: "",
            )
        }.getOrNull()

        private fun JsonObject.stringOrNull(key: String): String? =
            if (has(key) && get(key).isJsonPrimitive) get(key).asString else null

        private fun JsonObject.boolOr(key: String): Boolean =
            has(key) && get(key).isJsonPrimitive && runCatching { get(key).asBoolean }.getOrDefault(false)

        private fun JsonObject.intOr(fallback: Int, key: String): Int =
            if (has(key) && get(key).isJsonPrimitive) runCatching { get(key).asInt }.getOrDefault(fallback)
            else fallback

        private fun intQuad(json: JsonObject, key: String): List<Int> {
            val array = json.getAsJsonArray(key)
            require(array != null && array.size() == 4) { "$key must carry four values" }
            return (0 until 4).map { array[it].asInt }
        }
    }
}
