package dev.mibot.core.personality

import dev.mibot.core.state.FaceExpression
import kotlin.math.abs

/**
 * 具身物理状态：基于现有传感器（MPU6050 IMU、FM1828 激光雷达、摄像头亮度、电量/温控）
 * 推断机器人此刻的真实处境，让它既能守住物理安全底线，又能对“被抱起来/被包住/充电”等产生鲜活反应。
 */
enum class BodySituation {
    NORMAL_GROUND,
    NORMAL_DESK,
    LIFTED_OR_TILTED,
    CONFINED_OR_COVERED,
    CHARGING,
    LOW_BATTERY,
    OVERHEATED,
}

data class BodySensorSnapshot(
    val pitchDeg: Double? = null,
    val rollDeg: Double? = null,
    val accelZG: Double? = null,
    val gyroMagDps: Double? = null,
    val lidarBinsMm: List<Int> = emptyList(),
    val cameraHealthy: Boolean? = null,
    val sceneBrightness: Double? = null,
    val batteryPercent: Int? = null,
    val charging: Boolean? = null,
    val batteryTempC: Double? = null,
    val commandedMotion: Boolean = false,
    /** 因底盘无朝下悬崖传感器，需显式确认放在地面才放开自主轮子漫游。 */
    val floorModeEnabled: Boolean = false,
    /** 固件上报的可疑/卡滞车轮位掩码（bit0..3 = LF/LR/RF/RR）。 */
    val wheelSuspectMask: Int = 0,
)

data class BodySituationAssessment(
    val situation: BodySituation,
    val allowAutonomousWheelMotion: Boolean,
    val allowAutonomousGimbal: Boolean,
    val instinctExpression: FaceExpression?,
    val urgentInterrupt: Boolean,
    val summary: String,
    val sinceMs: Long,
)

class BodySituationDetector(
    private val tiltThresholdDeg: Double = 26.0,
    private val liftAccelDeltaG: Double = 0.55,
    private val liftGyroDps: Double = 140.0,
    private val confinedBinThresholdMm: Int = 250,
    private val confinedBinFraction: Double = 0.70,
    private val darkBrightnessThreshold: Double = 0.06,
    private val lowBatteryPercent: Int = 15,
    private val overheatTempC: Double = 45.0,
    private val settleRecoveryMs: Long = 2_500L,
    private val joltConfirmSamples: Int = 2,
) {
    private var current: BodySituation = BodySituation.NORMAL_DESK
    private var sinceMs: Long = 0L
    private var liftedClearedAtMs: Long? = null
    private var joltStreak: Int = 0

    fun currentSituation(): BodySituation = current

    fun evaluate(snapshot: BodySensorSnapshot, nowMs: Long): BodySituationAssessment {
        val raw = classifyRaw(snapshot)
        // 大倾角（>=26°）立即响应；但纯加速度/角速度瞬时冲击需连续 2 帧确认，避免正常启停/过地板缝误报“被拿起”。
        val tilted = (snapshot.pitchDeg != null && snapshot.pitchDeg.isFinite() && abs(snapshot.pitchDeg) >= tiltThresholdDeg) ||
            (snapshot.rollDeg != null && snapshot.rollDeg.isFinite() && abs(snapshot.rollDeg) >= tiltThresholdDeg)
        val debouncedRaw = if (raw == BodySituation.LIFTED_OR_TILTED && !tilted) {
            joltStreak++
            if (current == BodySituation.LIFTED_OR_TILTED || joltStreak >= joltConfirmSamples) {
                BodySituation.LIFTED_OR_TILTED
            } else {
                if (snapshot.floorModeEnabled) BodySituation.NORMAL_GROUND else BodySituation.NORMAL_DESK
            }
        } else {
            joltStreak = 0
            raw
        }
        val resolved = if (current == BodySituation.LIFTED_OR_TILTED && debouncedRaw != BodySituation.LIFTED_OR_TILTED) {
            val clearedAt = liftedClearedAtMs ?: nowMs.also { liftedClearedAtMs = it }
            if (nowMs - clearedAt < settleRecoveryMs) BodySituation.LIFTED_OR_TILTED else {
                liftedClearedAtMs = null
                debouncedRaw
            }
        } else {
            liftedClearedAtMs = null
            debouncedRaw
        }

        val changed = resolved != current
        if (changed) {
            current = resolved
            sinceMs = nowMs
        } else if (sinceMs == 0L) {
            sinceMs = nowMs
        }

        val urgent = changed && resolved in setOf(
            BodySituation.LIFTED_OR_TILTED,
            BodySituation.CONFINED_OR_COVERED,
            BodySituation.OVERHEATED,
            BodySituation.LOW_BATTERY,
        )

        return when (resolved) {
            BodySituation.OVERHEATED -> BodySituationAssessment(
                situation = resolved,
                allowAutonomousWheelMotion = false,
                allowAutonomousGimbal = false,
                instinctExpression = FaceExpression.OVERHEAT_PANT,
                urgentInterrupt = urgent,
                summary = "机身温度偏高（${snapshot.batteryTempC?.let { "%.1f°C".format(it) } ?: "未知"}），暂停自主移动散热",
                sinceMs = sinceMs,
            )
            BodySituation.LIFTED_OR_TILTED -> BodySituationAssessment(
                situation = resolved,
                allowAutonomousWheelMotion = false,
                allowAutonomousGimbal = false,
                instinctExpression = FaceExpression.LIFTED_PANIC,
                urgentInterrupt = urgent,
                summary = "检测到机身被抱起、悬空或明显倾斜，已锁止自主轮动",
                sinceMs = sinceMs,
            )
            BodySituation.CONFINED_OR_COVERED -> BodySituationAssessment(
                situation = resolved,
                allowAutonomousWheelMotion = false,
                allowAutonomousGimbal = false,
                instinctExpression = FaceExpression.BLIND_OBSCURED,
                urgentInterrupt = urgent,
                summary = "周围被严密包住/盖住或视线完全遮挡，停在原地避免乱撞",
                sinceMs = sinceMs,
            )
            BodySituation.LOW_BATTERY -> BodySituationAssessment(
                situation = resolved,
                allowAutonomousWheelMotion = false,
                allowAutonomousGimbal = true,
                instinctExpression = FaceExpression.SLEEPY,
                urgentInterrupt = urgent,
                summary = "电量偏低（${snapshot.batteryPercent ?: "?"}%），停止自主漫游节省电量",
                sinceMs = sinceMs,
            )
            BodySituation.CHARGING -> BodySituationAssessment(
                situation = resolved,
                allowAutonomousWheelMotion = snapshot.floorModeEnabled,
                allowAutonomousGimbal = true,
                instinctExpression = FaceExpression.CHARGING_COZY,
                urgentInterrupt = false,
                summary = if (snapshot.floorModeEnabled) "充电中（已允许地面自由活动）" else "充电中（桌面防摔模式）",
                sinceMs = sinceMs,
            )
            BodySituation.NORMAL_DESK -> BodySituationAssessment(
                situation = resolved,
                allowAutonomousWheelMotion = false,
                allowAutonomousGimbal = true,
                instinctExpression = null,
                urgentInterrupt = false,
                summary = "桌面安全模式（未确认在地面，禁止自主跑轮子，允许表情、说话与云台转头）",
                sinceMs = sinceMs,
            )
            BodySituation.NORMAL_GROUND -> BodySituationAssessment(
                situation = resolved,
                allowAutonomousWheelMotion = true,
                allowAutonomousGimbal = true,
                instinctExpression = null,
                urgentInterrupt = false,
                summary = "地面自由活动模式，所有安全范围内的自主行动均已开放",
                sinceMs = sinceMs,
            )
        }
    }

    private fun classifyRaw(s: BodySensorSnapshot): BodySituation {
        if (s.batteryTempC != null && s.batteryTempC.isFinite() && s.batteryTempC >= overheatTempC) {
            return BodySituation.OVERHEATED
        }
        val tilted = (s.pitchDeg != null && s.pitchDeg.isFinite() && abs(s.pitchDeg) >= tiltThresholdDeg) ||
            (s.rollDeg != null && s.rollDeg.isFinite() && abs(s.rollDeg) >= tiltThresholdDeg)
        val uncommandedJolt = !s.commandedMotion && (
            (s.accelZG != null && s.accelZG.isFinite() && abs(s.accelZG - 1.0) >= liftAccelDeltaG) ||
                (s.gyroMagDps != null && s.gyroMagDps.isFinite() && abs(s.gyroMagDps) >= liftGyroDps)
            )
        if (tilted || uncommandedJolt) {
            return BodySituation.LIFTED_OR_TILTED
        }

        val validBins = s.lidarBinsMm.filter { it > 0 }
        val lidarSurrounded = validBins.size >= 18 &&
            validBins.count { it <= confinedBinThresholdMm }.toDouble() / validBins.size >= confinedBinFraction
        // 摄像头是可选按需感知，未开启或暗光黑屏绝不应误判为“被盖住”而锁死轮动；仅以激光雷达四面围死为准。
        if (lidarSurrounded) {
            return BodySituation.CONFINED_OR_COVERED
        }

        // 充电不再限制地面运动：地面自由模式下允许正常行动
        if (s.batteryPercent != null && s.batteryPercent in 0..lowBatteryPercent) {
            return BodySituation.LOW_BATTERY
        }
        return if (s.floorModeEnabled) BodySituation.NORMAL_GROUND else BodySituation.NORMAL_DESK
    }
}
