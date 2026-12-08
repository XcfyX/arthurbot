package dev.mibot.runtime.ui

import android.content.Context
import dev.mibot.core.link.EspGateStatus

/** Local operator draft; the ESP NVS record remains authoritative. */
internal data class MotionCalibrationDraft(
    val cpr: List<Int> = List(4) { 2800 },
    val diameterMm: List<Int> = List(4) { 43 },
    val compensationPermille: List<Int> = List(4) { 1000 },
    val asserted: Boolean = false,
) {
    fun save(context: Context) {
        context.getSharedPreferences(FILE, 0).edit().putString(KEY, encode(this)).apply()
    }

    companion object {
        private const val FILE = "motion-calibration-draft"
        private const val KEY = "draft-v1"

        fun load(context: Context): MotionCalibrationDraft {
            val raw = context.getSharedPreferences(FILE, 0).getString(KEY, null) ?: return MotionCalibrationDraft()
            return decode(raw) ?: MotionCalibrationDraft()
        }

        fun encode(draft: MotionCalibrationDraft): String =
            (draft.cpr + draft.diameterMm + draft.compensationPermille + listOf(if (draft.asserted) 1 else 0)).joinToString(",")

        fun decode(raw: String): MotionCalibrationDraft? = runCatching {
            val values = raw.split(',').map { it.trim().toInt() }
            require(values.size == 13)
            val cpr = values.subList(0, 4)
            val diameter = values.subList(4, 8)
            val compensation = values.subList(8, 12)
            require(cpr.all { it in EspGateStatus.CPR_RANGE })
            require(diameter.all { it in EspGateStatus.DIAMETER_MM_RANGE })
            require(compensation.all { it in EspGateStatus.COMPENSATION_PERMILLE_RANGE })
            require(values[12] in 0..1)
            MotionCalibrationDraft(cpr, diameter, compensation, values[12] == 1)
        }.getOrNull()
    }
}
