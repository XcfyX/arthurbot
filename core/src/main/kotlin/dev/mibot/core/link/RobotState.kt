package dev.mibot.core.link

/**
 * Read-only, firmware-authoritative robot state: `/api/robot`, `/api/trajectory`,
 * `/api/power/history`, `/api/history`.
 *
 * Three clients (Windows cockpit, Mi 9 main app, standalone Android remote) share this one
 * parser instead of each re-deriving meaning from raw JSON. Hard rules encoded here:
 *
 *  - **Every value may be absent.** Firmware sends `null` for "not measured", which is *not* a
 *    real `0` (0 V, 0 A, 0 % SOC). So payload fields are nullable and each carries its own
 *    validity, rather than defaulting to zero.
 *  - **Nothing is recomputed.** Attitude fusion, odometry, SOC, energy integration and task
 *    state live on the ESP. This file parses and flags `estimated` / `calibrated`; it never
 *    integrates, fuses, or synthesises a value the firmware did not send.
 *  - **`boot` is the fence.** Points from another boot (or device) must never be joined to the
 *    previous session, so every page carries its boot token and the store drops everything when
 *    the token changes.
 */
sealed class RobotStateResult<out T> {
    data class Ok<T>(val value: T) : RobotStateResult<T>()

    /** HTTP 404: this firmware has no such endpoint. Callers must say so and must not self-compute. */
    data object UnsupportedFirmware : RobotStateResult<Nothing>()

    /** Envelope parsed but violated the contract (wrong shape, `ok:false`, ...). */
    data class Malformed(val detail: String) : RobotStateResult<Nothing>()

    /** Envelope fine but no boot epoch: history cannot be fenced, so it is refused. */
    data class MissingBoot(val detail: String) : RobotStateResult<Nothing>()

    /** Non-404 HTTP status. */
    data class HttpError(val code: Int, val detail: String?) : RobotStateResult<Nothing>()

    /** No response at all (connect/timeout/reset). */
    data class Transport(val detail: String) : RobotStateResult<Nothing>()

    val valueOrNull: T? get() = (this as? Ok)?.value
}

/** Human-facing reason for a non-`Ok` result; the 404 text is user-visible by contract. */
val RobotStateResult<*>.message: String
    get() = when (this) {
        is RobotStateResult.Ok -> "ok"
        RobotStateResult.UnsupportedFirmware -> "不支持该固件（缺少 /api/robot 只读状态接口）"
        is RobotStateResult.Malformed -> "状态数据格式异常: $detail"
        is RobotStateResult.MissingBoot -> "状态数据缺少 boot 标识: $detail"
        is RobotStateResult.HttpError -> "ESP 返回 HTTP $code" + (detail?.let { ": $it" } ?: "")
        is RobotStateResult.Transport -> "ESP 连接失败: $detail"
    }
data class RobotAttitude(
    val valid: Boolean,
    val reason: String?,
    val ageMs: Long?,
    val pitchDeg: Double?,
    val rollDeg: Double?,
    val yawDeg: Double?,
    val gyroDps: List<Double>?,
    /** ESP says these numbers are fused/estimated, not calibration-grade. */
    val estimated: Boolean,
)

data class RobotPose(
    val valid: Boolean,
    val reason: String?,
    val xMm: Double?,
    val yMm: Double?,
    val headingDeg: Double?,
    val speedMmS: Double?,
    val distanceMm: Double?,
    val estimated: Boolean,
    val calibrated: Boolean,
    val slipSuspected: Boolean,
)

data class RobotPower(
    val voltageV: Double?,
    val currentA: Double?,
    val powerW: Double?,
    val averageW: Double?,
    val peakW: Double?,
    val consumedMah: Double?,
    val consumedWh: Double?,
    val socPercent: Double?,
    val remainingWh: Double?,
    val runtimeMin: Double?,
    /** `null` == firmware did not state it, distinct from a stated `false`. */
    val currentValid: Boolean?,
    val voltageValid: Boolean?,
    val socValid: Boolean?,
    val reason: String?,
    val standbyWh: Double?,
    val runningWh: Double?,
)

data class RobotTaskState(val active: Boolean?, val id: String?, val kind: String?)

data class RobotConfig(
    val nominalVoltageV: Double?,
    val capacityMah: Double?,
    val fullBaselineValid: Boolean?,
)

data class RobotSnapshot(
    val boot: String,
    val at: Long?,
    val attitude: RobotAttitude?,
    val pose: RobotPose?,
    val power: RobotPower?,
    val task: RobotTaskState?,
    val config: RobotConfig?,
)