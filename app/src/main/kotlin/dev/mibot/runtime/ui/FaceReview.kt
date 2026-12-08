package dev.mibot.runtime.ui

import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.mibot.core.behavior.CardFrameOutput
import dev.mibot.core.behavior.CardSegment
import dev.mibot.core.behavior.FaceEngine
import dev.mibot.core.behavior.FaceExpressionCatalog
import dev.mibot.core.behavior.FaceExpressionSpec
import dev.mibot.core.behavior.FacePriority
import dev.mibot.core.behavior.LivingReducer
import dev.mibot.core.behavior.MouthShape
import dev.mibot.core.behavior.SplitCardKind
import dev.mibot.core.behavior.SplitCardTiming
import dev.mibot.core.behavior.SplitCardView
import dev.mibot.core.behavior.WeighTier
import dev.mibot.core.state.ActionResult
import dev.mibot.core.state.AttentionInfo
import dev.mibot.core.state.AttentionType
import dev.mibot.core.state.BehaviorInfo
import dev.mibot.core.state.BehaviorKind
import dev.mibot.core.state.BrainInfo
import dev.mibot.core.state.BrainStatus
import dev.mibot.core.state.FaceControl
import dev.mibot.core.state.FaceExpression
import dev.mibot.core.state.FaceParameters
import dev.mibot.core.state.InteractionInfo
import dev.mibot.core.state.InteractionState
import dev.mibot.core.state.LivingInfo
import dev.mibot.core.state.LowBatteryState
import dev.mibot.core.state.OverlayType
import dev.mibot.core.state.PetState
import dev.mibot.core.state.SystemInfo
import dev.mibot.core.state.SystemState
import dev.mibot.core.state.TaskInfo
import dev.mibot.core.state.WorldState
import kotlinx.coroutines.delay

private const val REVIEW_SCENE_DURATION_MS = 3_000L

/** Grounded 16 base expressions plus directly grounded world-state triggers. */
private val GROUNDED_REVIEW_EXPRESSIONS = setOf(
    FaceExpression.IDLE,
    FaceExpression.ATTENTIVE,
    FaceExpression.TRACKING,
    FaceExpression.THINKING,
    FaceExpression.CURIOUS,
    FaceExpression.DISCOVERY,
    FaceExpression.CONFUSED,
    FaceExpression.HAPPY,
    FaceExpression.EXCITED,
    FaceExpression.SLEEPY,
    FaceExpression.SEARCHING,
    FaceExpression.FOCUSED,
    FaceExpression.SUCCESS,
    FaceExpression.FAILED,
    FaceExpression.ALERT,
    FaceExpression.WAITING,
    FaceExpression.LISTENING,
    FaceExpression.SPEAKING,
    FaceExpression.BORED_SIGHS,
)

/**
 * Debug-only synthetic observations covering every row in [FaceExpressionCatalog].
 * Never writes Runtime/WorldStateStore or executes a Skill.
 */
internal fun reviewInput(expression: FaceExpression, previous: FaceParameters, now: Long): WorldState {
    val safePrevious = if (previous.expression == expression) previous else previous.copy(atomicLockUntilMs = 0L)
    val since = if (safePrevious.expression == expression) safePrevious.expressionSinceMs else now
    var living = LivingInfo(
        face = safePrevious,
        lastTickAtMs = now,
        lastResultFeedbackAtMs = when (expression) {
            FaceExpression.SUCCESS -> now - 1500
            FaceExpression.DISCOVERY, FaceExpression.FAILED -> now
            else -> 0
        },
    )
    living = when (expression) {
        FaceExpression.ATTENTIVE -> living.copy(
            behavior = BehaviorInfo(BehaviorKind.OBSERVE),
            attention = AttentionInfo(AttentionType.PERSON, "review", strength = .9, gazeX = -.65, sinceMs = now),
        )
        FaceExpression.TRACKING -> living.copy(
            attention = AttentionInfo(AttentionType.PERSON, "review", strength = .9, gazeX = .65, sinceMs = now - 1500),
        )
        FaceExpression.CURIOUS -> living.copy(
            behavior = BehaviorInfo(BehaviorKind.INSPECT_OBJECT),
            attention = AttentionInfo(AttentionType.OBJECT, "review", strength = .8, gazeX = .4, sinceMs = since),
        )
        FaceExpression.SEARCHING -> living.copy(
            behavior = BehaviorInfo(BehaviorKind.SEARCH),
            attention = AttentionInfo(AttentionType.DIRECTION, gazeX = -.45, sinceMs = since),
        )
        FaceExpression.FOCUSED -> living.copy(
            behavior = BehaviorInfo(BehaviorKind.USER_TASK),
            attention = AttentionInfo(AttentionType.TASK_TARGET, "review", gazeX = .5, sinceMs = since),
        )
        FaceExpression.HAPPY -> living.copy(pet = PetState(confidence = .9, socialNeed = .1))
        FaceExpression.EXCITED -> living.copy(pet = PetState(arousal = .9))
        FaceExpression.CONFUSED -> living.copy(pet = PetState(confidence = .1))
        FaceExpression.SLEEPY -> living.copy(behavior = BehaviorInfo(BehaviorKind.REST))
        FaceExpression.BORED_SIGHS -> living.copy(pet = PetState(boredom = .9))
        else -> if (expression in GROUNDED_REVIEW_EXPRESSIONS) {
            living
        } else {
            val guideGaze = expression == FaceExpression.GUIDE_GLANCE
            living.copy(
                control = FaceControl(
                    expression = expression,
                    expressionUntilMs = now + 5_000L,
                    gazeX = if (guideGaze) SplitCardTiming.GUIDE_GAZE_X else null,
                    gazeY = if (guideGaze) 0.0 else null,
                    gazeUntilMs = if (guideGaze) now + 5_000L else 0L,
                ),
            )
        }
    }
    val interaction = when (expression) {
        FaceExpression.LISTENING -> InteractionInfo(InteractionState.LISTENING)
        FaceExpression.SPEAKING -> InteractionInfo(InteractionState.SPEAKING)
        else -> InteractionInfo()
    }
    return WorldState(
        system = SystemInfo(if (expression == FaceExpression.ALERT) SystemState.EMERGENCY else SystemState.READY),
        brain = BrainInfo(status = if (expression == FaceExpression.THINKING) BrainStatus.RUNNING else BrainStatus.IDLE),
        interaction = interaction,
        task = when (expression) {
            FaceExpression.WAITING -> TaskInfo(currentSkill = "wait")
            FaceExpression.DISCOVERY, FaceExpression.SUCCESS ->
                TaskInfo(lastAction = "review", lastActionResult = ActionResult.SUCCESS)
            FaceExpression.FAILED ->
                TaskInfo(lastAction = "review", lastActionResult = ActionResult.FAILED)
            else -> TaskInfo()
        },
        living = living,
    )
}

internal data class FaceReviewScene(
    val title: String,
    val expression: FaceExpression,
    val mode: FaceMode,
    val lowBatterySeverity: Float? = null,
    val charging: Boolean = false,
    val cardState: CardFrameOutput? = null,
)

internal data class FaceReviewFrame(
    val label: String,
    val mode: FaceMode,
    val face: FaceParameters,
    val charging: Boolean = false,
    val cardState: CardFrameOutput? = null,
)

/** Data-driven review mode derivation from [FaceExpressionSpec] metadata (no per-enum branches). */
private fun reviewModeFor(spec: FaceExpressionSpec): FaceMode = when {
    spec.priority == FacePriority.P0 -> FaceMode.FAULT
    spec.mouth.shape == MouthShape.VOICE_SYNC -> FaceMode.SPEAKING
    spec.overlay.type == OverlayType.ZZZ -> FaceMode.SLEEP
    spec.overlay.type == OverlayType.SPINNER -> FaceMode.THINKING
    else -> FaceMode.IDLE
}

/**
 * Builds the full review sequence: all 60 frozen rows from [FaceExpressionCatalog], followed by
 * low-battery modifier frames and 60/40 split-screen result card frames.
 */
internal fun buildFaceReviewScenes(): List<FaceReviewScene> {
    val catalogScenes = FaceExpressionCatalog.entries.map { spec ->
        FaceReviewScene(
            title = "#${spec.number} ${spec.expression.name} (${spec.priority.name})",
            expression = spec.expression,
            mode = reviewModeFor(spec),
        )
    }

    val lowBatteryScenes = listOf(
        FaceReviewScene(
            title = "低电修饰 · 轻度 (18%)",
            expression = FaceExpression.IDLE,
            mode = FaceMode.LOW_BATTERY,
            lowBatterySeverity = 0.2f,
        ),
        FaceReviewScene(
            title = "低电修饰 · 重度 (11%)",
            expression = FaceExpression.IDLE,
            mode = FaceMode.LOW_BATTERY,
            lowBatterySeverity = 0.9f,
        ),
    )

    val splitScenes = listOf(
        FaceReviewScene(
            title = "60/40 分屏 · S1 引视",
            expression = FaceExpression.GUIDE_GLANCE,
            mode = FaceMode.IDLE,
            cardState = CardFrameOutput(
                segment = CardSegment.S1_ENTER_GUIDE,
                card = SplitCardView(
                    cardId = 1L,
                    kind = SplitCardKind.WEIGH,
                    segment = CardSegment.S1_ENTER_GUIDE,
                    weighTier = WeighTier.IMPROVED,
                    weightKg = 68.4,
                    bodyFatPercent = 16.2,
                    narrationText = "体重 68.4 公斤，体脂率 16.2%，状态稳步向好。",
                ),
                cardExpression = FaceExpression.GUIDE_GLANCE,
                cardGazeLockX = SplitCardTiming.GUIDE_GAZE_X,
            ),
        ),
        FaceReviewScene(
            title = "60/40 分屏 · 称重结果卡",
            expression = FaceExpression.EXCITED,
            mode = FaceMode.HAPPY,
            cardState = CardFrameOutput(
                segment = CardSegment.S3_HOLD,
                card = SplitCardView(
                    cardId = 2L,
                    kind = SplitCardKind.WEIGH,
                    segment = CardSegment.S3_HOLD,
                    weighTier = WeighTier.IMPROVED,
                    weightKg = 68.4,
                    bodyFatPercent = 16.2,
                    narrationText = "体重 68.4 公斤，体脂率 16.2%，比上次下降 0.3%，继续保持。",
                ),
                cardExpression = FaceExpression.EXCITED,
            ),
        ),
        FaceReviewScene(
            title = "60/40 分屏 · 导航到达卡",
            expression = FaceExpression.PROUD_BEAM,
            mode = FaceMode.IDLE,
            cardState = CardFrameOutput(
                segment = CardSegment.S3_HOLD,
                card = SplitCardView(
                    cardId = 3L,
                    kind = SplitCardKind.NAV_ARRIVAL,
                    segment = CardSegment.S3_HOLD,
                    destination = "客厅充电座",
                    elapsedMs = 42_000L,
                    distanceM = 6.8,
                ),
                cardExpression = FaceExpression.PROUD_BEAM,
            ),
        ),
        FaceReviewScene(
            title = "60/40 分屏 · 满电卡",
            expression = FaceExpression.SUCCESS,
            mode = FaceMode.IDLE,
            charging = true,
            cardState = CardFrameOutput(
                segment = CardSegment.S3_HOLD,
                card = SplitCardView(
                    cardId = 4L,
                    kind = SplitCardKind.FULL_BATTERY,
                    segment = CardSegment.S3_HOLD,
                    narrationText = "电池已充满，随时可以出发。",
                ),
                cardExpression = FaceExpression.SUCCESS,
            ),
        ),
    )

    return catalogScenes + lowBatteryScenes + splitScenes
}

private fun applyReviewLowBattery(
    face: FaceParameters,
    severity: Float,
    now: Long,
): FaceParameters {
    val s = severity.coerceIn(0f, 1f)
    val lowBattery = LowBatteryState(
        active = true,
        severity = s,
        belowSinceMs = (now - 4_000L).coerceAtLeast(1L),
    )
    return face.copy(
        scale = face.scale * (1.0 - (0.12 + 0.03 * s.toDouble())),
        headRollDegrees = (face.headRollDegrees * 0.75).coerceIn(-6.0, 6.0),
        blinkIntervalMs = if (face.blinkIntervalMs > 0L) (face.blinkIntervalMs * 1.30).toLong() else 0L,
        lowBattery = lowBattery,
    )
}

private fun evaluateReviewScene(
    scene: FaceReviewScene,
    index: Int,
    total: Int,
    previous: FaceParameters,
    now: Long,
): FaceReviewFrame {
    val input = reviewInput(scene.expression, previous, now)
    val baseFace = if (scene.cardState != null) {
        FaceEngine.update(input, input.living, now, scene.cardState.toFaceExtras())
    } else {
        FaceEngine.update(input, input.living, now)
    }
    val finalFace = scene.lowBatterySeverity?.let { severity ->
        applyReviewLowBattery(baseFace, severity, now)
    } ?: baseFace
    return FaceReviewFrame(
        label = "${index + 1}/$total ${scene.title} · ${scene.mode}",
        mode = scene.mode,
        face = finalFace,
        charging = scene.charging,
        cardState = scene.cardState,
    )
}

/** One full pass over 60 catalog rows + low-battery + split-screen frames, then quiet Idle. */
@Composable
internal fun faceReviewFrame(): FaceReviewFrame {
    val owner = LocalLifecycleOwner.current
    var elapsed by rememberSaveable { mutableLongStateOf(0L) }
    val scenes = remember { buildFaceReviewScenes() }
    val initial = remember {
        val index = (elapsed / REVIEW_SCENE_DURATION_MS).toInt()
        val scene = scenes.getOrNull(index)
        val now = SystemClock.elapsedRealtime()
        if (scene != null) {
            evaluateReviewScene(scene, index, scenes.size, FaceParameters(), now)
        } else {
            val input = reviewInput(FaceExpression.IDLE, FaceParameters(), now)
            FaceReviewFrame("自然待机", FaceMode.IDLE, FaceEngine.update(input, input.living, now))
        }
    }
    val frame by produceState(initial, owner) {
        var previous = FaceParameters(openness = .8485)
        var idleWorld = WorldState(system = SystemInfo(SystemState.READY))
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                val now = SystemClock.elapsedRealtime()
                val index = (elapsed / REVIEW_SCENE_DURATION_MS).toInt()
                val scene = scenes.getOrNull(index)
                if (scene != null) {
                    val evaluated = evaluateReviewScene(scene, index, scenes.size, previous, now)
                    previous = evaluated.face
                    value = evaluated
                } else {
                    idleWorld = LivingReducer.tick(idleWorld, now)
                    value = FaceReviewFrame(
                        label = "自然待机 · 长按退出 / STOP",
                        mode = faceMode(idleWorld),
                        face = idleWorld.living.face,
                        charging = false,
                        cardState = null,
                    )
                }
                delay(100)
                elapsed += 100
            }
        }
    }
    return frame
}
