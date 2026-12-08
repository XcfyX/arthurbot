package dev.mibot.core.personality

import dev.mibot.core.state.FaceExpression

/**
 * 六态具身情绪-行为状态：将分散的表情、云台与微动作收口为高辨识度的活体状态，
 * 在 App UI 与自主心智状态栏中实时展示。
 */
enum class EmbodiedMoodState(val labelZh: String) {
    CURIOUS("好奇探索"),
    EXCITED("开心活跃"),
    FOCUSED("专注执行"),
    STARTLED("受惊警觉"),
    COZY_IDLE("呼吸待机"),
    SLEEPY("低电/打盹"),
}

/**
 * 具身复合微动作原语（面向 MiBot 9 硬件：偏航云台 ±90° + 底盘有限转向 + 表情屏）。
 * 严守硬件红线：绝不发出俯仰角指令，绝不发出无保护后退指令；桌面防摔模式自动降级为纯云台+表情。
 */
enum class EmbodiedGesture(
    val wireName: String,
    val labelZh: String,
    val defaultMood: EmbodiedMoodState,
    val defaultExpression: FaceExpression,
) {
    LOOK_AROUND("look_around", "好奇张望", EmbodiedMoodState.CURIOUS, FaceExpression.CURIOUS),
    WIGGLE_HAPPY("wiggle_happy", "开心摇摆", EmbodiedMoodState.EXCITED, FaceExpression.CHEER_PUMP),
    SHAKE_NO("shake_no", "摇头困惑", EmbodiedMoodState.CURIOUS, FaceExpression.CONFUSED),
    GREET_WAVE("greet_wave", "主动迎宾", EmbodiedMoodState.EXCITED, FaceExpression.PLAYFUL_WINK),
    SHY_PEEK("shy_peek", "害羞探头", EmbodiedMoodState.COZY_IDLE, FaceExpression.SHY_AVERT),
    STRETCH_WAKE("stretch_wake", "伸懒腰醒来", EmbodiedMoodState.EXCITED, FaceExpression.WAKE_PERK),
    ;

    companion object {
        fun fromWireName(raw: String?): EmbodiedGesture? {
            val key = raw?.trim()?.lowercase() ?: return null
            return entries.firstOrNull { it.wireName == key || it.name.lowercase() == key }
        }
    }
}

/** 复合微动作编排步骤。 */
sealed interface GestureStep {
    data class SetExpression(val expression: FaceExpression, val holdMs: Long = 3_500L) : GestureStep
    data class GimbalYaw(val deg: Double) : GestureStep
    data class TurnDeg(val deg: Double) : GestureStep
    data class PauseMs(val durationMs: Long) : GestureStep
}

/**
 * 纯函数动作编排器：根据当前物理权限（地面自由 vs 桌面防摔 vs 悬空/过温）
 * 生成安全、灵动的微动作序列。
 */
object EmbodiedGesturePlanner {

    fun plan(
        gesture: EmbodiedGesture,
        allowWheel: Boolean,
        allowGimbal: Boolean,
        targetYawDeg: Double? = null,
    ): List<GestureStep> {
        val steps = mutableListOf<GestureStep>()
        val clampedTarget = targetYawDeg?.takeIf { it.isFinite() }?.coerceIn(-80.0, 80.0)

        when (gesture) {
            EmbodiedGesture.LOOK_AROUND -> {
                steps += GestureStep.SetExpression(FaceExpression.CURIOUS, 4_500L)
                if (allowGimbal) {
                    steps += GestureStep.GimbalYaw(-45.0)
                    steps += GestureStep.PauseMs(550L)
                    steps += GestureStep.GimbalYaw(45.0)
                    steps += GestureStep.PauseMs(550L)
                    steps += GestureStep.GimbalYaw(0.0)
                }
            }

            EmbodiedGesture.WIGGLE_HAPPY -> {
                steps += GestureStep.SetExpression(FaceExpression.CHEER_PUMP, 4_500L)
                if (allowWheel) {
                    steps += GestureStep.TurnDeg(16.0)
                    if (allowGimbal) steps += GestureStep.GimbalYaw(-18.0)
                    steps += GestureStep.TurnDeg(-32.0)
                    if (allowGimbal) steps += GestureStep.GimbalYaw(18.0)
                    steps += GestureStep.TurnDeg(16.0)
                    if (allowGimbal) steps += GestureStep.GimbalYaw(0.0)
                } else if (allowGimbal) {
                    // 桌面防摔降级：仅用偏航云台轻快摇摆，绝不动轮子
                    steps += GestureStep.GimbalYaw(-24.0)
                    steps += GestureStep.PauseMs(260L)
                    steps += GestureStep.GimbalYaw(24.0)
                    steps += GestureStep.PauseMs(260L)
                    steps += GestureStep.GimbalYaw(-14.0)
                    steps += GestureStep.PauseMs(220L)
                    steps += GestureStep.GimbalYaw(0.0)
                }
                steps += GestureStep.SetExpression(FaceExpression.HAPPY_INTERACT, 3_500L)
            }

            EmbodiedGesture.SHAKE_NO -> {
                steps += GestureStep.SetExpression(FaceExpression.CONFUSED, 4_000L)
                if (allowGimbal) {
                    steps += GestureStep.GimbalYaw(-22.0)
                    steps += GestureStep.PauseMs(220L)
                    steps += GestureStep.GimbalYaw(22.0)
                    steps += GestureStep.PauseMs(220L)
                    steps += GestureStep.GimbalYaw(-14.0)
                    steps += GestureStep.PauseMs(200L)
                    steps += GestureStep.GimbalYaw(0.0)
                }
            }

            EmbodiedGesture.GREET_WAVE -> {
                steps += GestureStep.SetExpression(FaceExpression.PLAYFUL_WINK, 4_500L)
                if (allowGimbal) {
                    val base = clampedTarget ?: 0.0
                    val left = (base + 18.0).coerceIn(-85.0, 85.0)
                    val right = (base - 18.0).coerceIn(-85.0, 85.0)
                    steps += GestureStep.GimbalYaw(left)
                    steps += GestureStep.PauseMs(320L)
                    steps += GestureStep.GimbalYaw(right)
                    steps += GestureStep.PauseMs(320L)
                    steps += GestureStep.GimbalYaw(base)
                }
            }

            EmbodiedGesture.SHY_PEEK -> {
                steps += GestureStep.SetExpression(FaceExpression.SHY_AVERT, 4_000L)
                if (allowGimbal) {
                    steps += GestureStep.GimbalYaw(-36.0)
                    steps += GestureStep.PauseMs(650L)
                    steps += GestureStep.SetExpression(FaceExpression.MISCHIEVOUS_GRIN, 3_000L)
                    steps += GestureStep.GimbalYaw(-10.0)
                    steps += GestureStep.PauseMs(400L)
                    steps += GestureStep.GimbalYaw(0.0)
                }
            }

            EmbodiedGesture.STRETCH_WAKE -> {
                steps += GestureStep.SetExpression(FaceExpression.WAKE_PERK, 4_500L)
                if (allowGimbal) {
                    steps += GestureStep.GimbalYaw(-55.0)
                    steps += GestureStep.PauseMs(450L)
                    steps += GestureStep.GimbalYaw(55.0)
                    steps += GestureStep.PauseMs(450L)
                    steps += GestureStep.GimbalYaw(0.0)
                }
                if (allowWheel) {
                    steps += GestureStep.TurnDeg(12.0)
                    steps += GestureStep.TurnDeg(-12.0)
                }
                steps += GestureStep.SetExpression(FaceExpression.PROUD_BEAM, 3_500L)
            }
        }
        return steps
    }

    /** 根据当前具身处境、表情与活动推断高辨识度的六态情绪。 */
    fun inferMood(
        situation: BodySituation,
        expression: FaceExpression?,
        quiet: Boolean,
        busy: Boolean,
    ): EmbodiedMoodState = when {
        situation == BodySituation.LIFTED_OR_TILTED ||
            situation == BodySituation.CONFINED_OR_COVERED ||
            situation == BodySituation.OVERHEATED -> EmbodiedMoodState.STARTLED
        situation == BodySituation.LOW_BATTERY || quiet -> EmbodiedMoodState.SLEEPY
        expression in setOf(
            FaceExpression.EXCITED,
            FaceExpression.HAPPY,
            FaceExpression.HAPPY_INTERACT,
            FaceExpression.CHEER_PUMP,
            FaceExpression.PLAYFUL_WINK,
            FaceExpression.PROUD_BEAM,
            FaceExpression.LOVE_ADORE,
            FaceExpression.WAKE_PERK,
        ) -> EmbodiedMoodState.EXCITED
        expression in setOf(
            FaceExpression.CURIOUS,
            FaceExpression.DISCOVERY,
            FaceExpression.SEARCHING,
            FaceExpression.AWE_STARSTRUCK,
            FaceExpression.CONFUSED,
            FaceExpression.SKEPTICAL_QUERY,
        ) -> EmbodiedMoodState.CURIOUS
        expression in setOf(
            FaceExpression.SLEEPY,
            FaceExpression.YAWN_DROWSY,
            FaceExpression.WAKE_GROGGY,
            FaceExpression.BORED_SIGHS,
        ) -> EmbodiedMoodState.SLEEPY
        expression in setOf(
            FaceExpression.STARTLED_STUCK,
            FaceExpression.STARTLE_FLINCH,
            FaceExpression.LIFTED_PANIC,
            FaceExpression.WHEEL_STALL_DIZZY,
        ) -> EmbodiedMoodState.STARTLED
        busy || expression in setOf(
            FaceExpression.FOCUSED,
            FaceExpression.NAV_CAUTIOUS,
            FaceExpression.NAV_RETURNING,
            FaceExpression.THINKING,
        ) -> EmbodiedMoodState.FOCUSED
        else -> EmbodiedMoodState.COZY_IDLE
    }
}

/** 待机活体反射事件：无需等待云端大模型，1Hz 心跳下即时产出自然微动与迎宾反应。 */
sealed interface LivelinessReflex {
    data class IdleMicroGlance(
        val yawDeg: Double,
        val expression: FaceExpression,
        val customExpressionId: String? = null,
    ) : LivelinessReflex
    data class CloseApproachGreet(val estimatedYawDeg: Double, val distanceMm: Int) : LivelinessReflex
    data object LandedReliefWiggle : LivelinessReflex
}

/**
 * 活体待机与零延迟传感器反射调度器：
 * 1. 抱起后稳稳放回地面：触发开心轻晃报平安（LandedReliefWiggle）；
 * 2. 待机时前方突然有人走近（雷达近距跳变 350~950mm）：触发迎宾转头（CloseApproachGreet）；
 * 3. 空闲超过 20 秒后每 ~22 秒在 18 种内置待机表情 + 模型自创自定义表情池之间灵动轮播。
 */
class IdleLivelinessDirector(
    private val idleStartDelayMs: Long = 20_000L,
    private val microMotionIntervalMs: Long = 22_000L,
    private val approachCooldownMs: Long = 45_000L,
) {
    private var lastActivityAtMs: Long = 0L
    private var lastMicroMotionAtMs: Long = Long.MIN_VALUE
    private var lastApproachGreetAtMs: Long = Long.MIN_VALUE
    private var lastSituation: BodySituation = BodySituation.NORMAL_DESK
    private var lastFrontMinMm: Int? = null
    private var microCycleIndex: Int = 0

    fun markActive(nowMs: Long) {
        lastActivityAtMs = nowMs
    }

    fun onHeartbeat(
        situation: BodySituation,
        allowGimbal: Boolean,
        lidarBinsMm: List<Int>,
        busy: Boolean,
        quiet: Boolean,
        nowMs: Long,
    ): LivelinessReflex? {
        if (lastActivityAtMs == 0L) lastActivityAtMs = nowMs
        val prevSituation = lastSituation
        lastSituation = situation

        // 1. 抱起/倾斜恢复到平稳状态 -> 落地报平安
        val wasLifted = prevSituation == BodySituation.LIFTED_OR_TILTED
        val nowStable = situation == BodySituation.NORMAL_GROUND ||
            situation == BodySituation.NORMAL_DESK ||
            situation == BodySituation.CHARGING
        if (wasLifted && nowStable && !quiet && !busy) {
            lastActivityAtMs = nowMs
            return LivelinessReflex.LandedReliefWiggle
        }

        if (busy || quiet || !allowGimbal) {
            updateFrontBaseline(lidarBinsMm)
            return null
        }
        if (situation == BodySituation.LIFTED_OR_TILTED ||
            situation == BodySituation.CONFINED_OR_COVERED ||
            situation == BodySituation.OVERHEATED ||
            situation == BodySituation.LOW_BATTERY
        ) {
            updateFrontBaseline(lidarBinsMm)
            return null
        }

        // 2. 前方扇区近距迎宾反射：先前 > 1150mm，突然出现 350..950mm 的靠近目标
        val frontHit = detectFrontApproach(lidarBinsMm)
        val prevMin = lastFrontMinMm
        if (frontHit != null) {
            lastFrontMinMm = frontHit.second
            val approachReady = lastApproachGreetAtMs == Long.MIN_VALUE || nowMs - lastApproachGreetAtMs >= approachCooldownMs
            if (prevMin != null && prevMin >= 1150 && frontHit.second in 350..950 && approachReady) {
                lastApproachGreetAtMs = nowMs
                lastActivityAtMs = nowMs
                return LivelinessReflex.CloseApproachGreet(
                    estimatedYawDeg = frontHit.first,
                    distanceMm = frontHit.second,
                )
            }
        }

        // 3. 待机呼吸微动：在 18 种内置表情与模型自创待机表情之间灵动轮播
        val microReady = lastMicroMotionAtMs == Long.MIN_VALUE || nowMs - lastMicroMotionAtMs >= microMotionIntervalMs
        if (nowMs - lastActivityAtMs >= idleStartDelayMs && microReady) {
            lastMicroMotionAtMs = nowMs
            val customIdleIds = dev.mibot.core.behavior.CustomExpressionRegistry.idleExpressionIds()
            val idx = microCycleIndex
            microCycleIndex += 1
            // 每 3 轮穿插 1 个模型自创待机表情（如果有的话）
            if (customIdleIds.isNotEmpty() && idx % 3 == 2) {
                val cid = customIdleIds[(idx / 3) % customIdleIds.size]
                val yaw = if ((idx / 3) % 2 == 0) 10.0 else -10.0
                return LivelinessReflex.IdleMicroGlance(yaw, FaceExpression.HAPPY_INTERACT, customExpressionId = cid)
            }
            val pattern = MICRO_PATTERNS[idx % MICRO_PATTERNS.size]
            return LivelinessReflex.IdleMicroGlance(pattern.first, pattern.second)
        }

        return null
    }

    private fun updateFrontBaseline(lidarBinsMm: List<Int>) {
        detectFrontApproach(lidarBinsMm)?.let { lastFrontMinMm = it.second }
    }

    /**
     * 假设 lidarBinsMm 为 36 格（每格 10°）或 N 格 360° 扫描，0 格为正前方。
     * 检查车头前方 ±50° 扇区内的最近有效回波，并估算相对偏航角（正值向左）。
     */
    private fun detectFrontApproach(bins: List<Int>): Pair<Double, Int>? {
        val n = bins.size
        if (n < 12) return null
        val sectorRadius = (n * 50 / 360).coerceAtLeast(1)
        var bestDist = Int.MAX_VALUE
        var bestSignedStep = 0
        for (offset in -sectorRadius..sectorRadius) {
            val idx = ((offset % n) + n) % n
            val d = bins[idx]
            if (d in 120..4000 && d < bestDist) {
                bestDist = d
                bestSignedStep = offset
            }
        }
        if (bestDist == Int.MAX_VALUE) return null
        val degPerBin = 360.0 / n.toDouble()
        val yawDeg = (bestSignedStep * degPerBin).coerceIn(-45.0, 45.0)
        return yawDeg to bestDist
    }

    companion object {
        private val MICRO_PATTERNS = listOf(
            12.0 to FaceExpression.CURIOUS,
            -14.0 to FaceExpression.PLAYFUL_WINK,
            0.0 to FaceExpression.YAWN_DROWSY,
            18.0 to FaceExpression.AWE_STARSTRUCK,
            -12.0 to FaceExpression.MISCHIEVOUS_GRIN,
            8.0 to FaceExpression.DEEP_PONDER,
            0.0 to FaceExpression.PET_BLISS,
            -18.0 to FaceExpression.SHY_AVERT,
            15.0 to FaceExpression.SKEPTICAL_QUERY,
            0.0 to FaceExpression.BORED_SIGHS,
            10.0 to FaceExpression.LOVE_ADORE,
            -8.0 to FaceExpression.WAKE_PERK,
            0.0 to FaceExpression.PROUD_BEAM,
            -15.0 to FaceExpression.SPEECHLESS_DOTS,
            6.0 to FaceExpression.LONELY_POUT,
            -10.0 to FaceExpression.CHEER_PUMP,
            14.0 to FaceExpression.ATTENTIVE,
            0.0 to FaceExpression.IDLE,
        )
    }
}
