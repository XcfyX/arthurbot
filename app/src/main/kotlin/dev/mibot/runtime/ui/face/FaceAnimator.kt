package dev.mibot.runtime.ui.face

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.graphics.Color
import dev.mibot.core.behavior.BlinkController
import dev.mibot.core.behavior.CardSegment
import dev.mibot.core.behavior.CustomExpressionRegistry
import dev.mibot.core.behavior.EyePoseSpec
import dev.mibot.core.behavior.EyeShape
import dev.mibot.core.behavior.FaceExpressionCatalog
import dev.mibot.core.behavior.FaceExpressionSpec
import dev.mibot.core.behavior.FacePriority
import dev.mibot.core.behavior.FaceTint
import dev.mibot.core.behavior.MouthShape
import dev.mibot.core.state.FaceExpression
import dev.mibot.core.state.FaceOverlayState
import dev.mibot.core.state.FaceParameters
import dev.mibot.core.state.OverlayType
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Frozen palette constants from §1 of the face work order.
 * Low-battery ember blends toward [TINT_LOW_BATTERY_EMBER] (#DFC19A), never red.
 */
object FacePalette {
    val TINT_BASE: Color = Color(0xFFEAF4FF)
    val TINT_WARM_COZY: Color = Color(0xFFFFF0D4)
    val TINT_CYAN_TECH: Color = Color(0xFFBCEEFF)
    val TINT_AMBER_ALERT: Color = Color(0xFFFFD166)
    val TINT_LOW_BATTERY_EMBER: Color = Color(0xFFDFC19A)

    fun colorFor(tint: FaceTint): Color = when (tint) {
        FaceTint.BASE -> TINT_BASE
        FaceTint.WARM_COZY -> TINT_WARM_COZY
        FaceTint.CYAN_TECH -> TINT_CYAN_TECH
        FaceTint.AMBER_ALERT -> TINT_AMBER_ALERT
    }
}

/**
 * Zero-GC mutable per-eye state updated in-place inside [FaceAnimator]'s frame loop.
 * All spatial units follow the frozen U-relative coordinate system (`U = min(0.55 * W_f, H_f)`).
 */
@Stable
class EyeRenderState {
    var currentShape: EyeShape = EyeShape.OVAL
        internal set
    var previousShape: EyeShape = EyeShape.OVAL
        internal set
    /** Smoothstepped 0..1 crossfade factor from [previousShape] to [currentShape]. */
    var shapeCrossfade: Float = 1f
        internal set
    internal var rawShapeCrossfade: Float = 1f

    var widthRatio: Float = 1f
        internal set
    var heightRatio: Float = 1f
        internal set
    var cornerRadius: Float = 0.5f
        internal set
    var upperLidCut: Float = 0f
        internal set
    var upperLidDegrees: Float = 0f
        internal set
    var lowerLidArch: Float = 0f
        internal set
    var offsetX: Float = 0f
        internal set
    var offsetY: Float = 0f
        internal set
    var brightness: Float = 0.88f
        internal set
    var highlightAlpha: Float = 0f
        internal set
    /** Combined openness from [BlinkController.opennessAt] or the 90ms shutter blink timeline. */
    var blinkOpenness: Float = 1f
        internal set

    // Spring velocities for impact transitions (stored as primitives to avoid allocations).
    internal var widthVelocity: Float = 0f
    internal var heightVelocity: Float = 0f
    internal var offsetYVelocity: Float = 0f

    internal fun snapTo(spec: EyePoseSpec) {
        currentShape = spec.shape
        previousShape = spec.shape
        rawShapeCrossfade = 1f
        shapeCrossfade = 1f
        widthRatio = spec.widthRatio.toFloat()
        heightRatio = spec.heightRatio.toFloat()
        cornerRadius = spec.cornerRadius.toFloat()
        upperLidCut = spec.upperLidCut.toFloat()
        upperLidDegrees = spec.upperLidDegrees.toFloat()
        lowerLidArch = spec.lowerLidArch.toFloat()
        offsetX = spec.offsetX.toFloat()
        offsetY = spec.offsetY.toFloat()
        brightness = spec.brightness.toFloat()
        highlightAlpha = if (spec.highlight) 1f else 0f
        blinkOpenness = 1f
        widthVelocity = 0f
        heightVelocity = 0f
        offsetYVelocity = 0f
    }

    internal fun hasMotion(target: EyePoseSpec): Boolean {
        return rawShapeCrossfade < 1f ||
            blinkOpenness < 0.995f ||
            abs(widthRatio - target.widthRatio.toFloat()) > EPSILON ||
            abs(heightRatio - target.heightRatio.toFloat()) > EPSILON ||
            abs(cornerRadius - target.cornerRadius.toFloat()) > EPSILON ||
            abs(upperLidCut - target.upperLidCut.toFloat()) > EPSILON ||
            abs(upperLidDegrees - target.upperLidDegrees.toFloat()) > EPSILON ||
            abs(lowerLidArch - target.lowerLidArch.toFloat()) > EPSILON ||
            abs(offsetX - target.offsetX.toFloat()) > EPSILON ||
            abs(offsetY - target.offsetY.toFloat()) > EPSILON ||
            abs(brightness - target.brightness.toFloat()) > EPSILON ||
            abs(highlightAlpha - (if (target.highlight) 1f else 0f)) > EPSILON ||
            abs(widthVelocity) > VEL_EPSILON ||
            abs(heightVelocity) > VEL_EPSILON ||
            abs(offsetYVelocity) > VEL_EPSILON
    }

    private companion object {
        const val EPSILON = 0.002f
        const val VEL_EPSILON = 0.01f
    }
}

/**
 * Complete zero-GC render snapshot produced by [rememberFaceAnimationState] at 60fps (active) or
 * 30fps (static). Read [frameTick] inside Canvas/graphicsLayer scopes so animations never recompose
 * the composable tree.
 */
@Stable
class FaceRenderState {
    /** Incremented only when a frame is committed; read inside draw/layer lambdas to invalidate. */
    var frameTick: Long by mutableLongStateOf(0L)
        internal set

    /** Synchronized 0..1 split-screen progress consumed by [FaceCanvas] and [SplitResultCardOverlay]. */
    var splitProgress: Float by mutableFloatStateOf(0f)
        internal set

    val leftEye: EyeRenderState = EyeRenderState()
    val rightEye: EyeRenderState = EyeRenderState()

    // Clamped U-relative gaze offsets (§1: dx in [-0.11, +0.11], dy in [-0.08, +0.08]).
    var gazeX: Float = 0f
        internal set
    var gazeY: Float = 0f
        internal set
    var gazeOffsetXU: Float = 0f
        internal set
    var gazeOffsetYU: Float = 0f
        internal set

    // Head roll and overall face scale (FaceEngine already applies low-battery ×0.75 roll and 12–15% shrink).
    var headRollDegrees: Float = 0f
        internal set
    var faceScale: Float = 1f
        internal set

    // Low-battery visual modifiers computed in the animator.
    var lowBatteryBlend: Float = 0f
        internal set
    var lowBatterySeverity: Float = 0f
        internal set
    /** Vertical sink fraction of face container height H_f (0.10..0.14 when active). */
    var lowBatterySinkHf: Float = 0f
        internal set
    /** Brightness retention multiplier from low battery (0.50..0.60 when active, 1.0 otherwise). */
    var lowBatteryBrightness: Float = 1f
        internal set

    // Ambient light EMA + 15% deadband + log mapping.
    var ambientBrightness: Float = 1f
        internal set
    /** Combined global luminance factor (ambient * lowBattery), clamped to floor 0.18. */
    var effectiveLuminance: Float = 1f
        internal set

    // Interpolated RGB tint (including low-battery ember blend toward #DFC19A).
    var tintColor: Color = FacePalette.TINT_BASE
        internal set
    internal var tintR: Float = FacePalette.TINT_BASE.red
    internal var tintG: Float = FacePalette.TINT_BASE.green
    internal var tintB: Float = FacePalette.TINT_BASE.blue

    // Breathing modulation (§1: 4.2s normal / 6.0s sleepy, ×1.25 low battery; ±1.8% hScale, ±0.006U dy, ±4% glow).
    var breathHeightScale: Float = 1f
        internal set
    var breathOffsetYU: Float = 0f
        internal set
    var breathGlowScale: Float = 1f
        internal set

    // Mouth interpolation + shape crossfade.
    var currentMouthShape: MouthShape = MouthShape.NONE
        internal set
    var previousMouthShape: MouthShape = MouthShape.NONE
        internal set
    var mouthCrossfade: Float = 1f
        internal set
    internal var rawMouthCrossfade: Float = 1f
    var mouthWidthU: Float = 0f
        internal set
    var mouthCurvatureU: Float = 0f
        internal set
    /** 0..1 speaking mouth amplitude used when [currentMouthShape] is [MouthShape.VOICE_SYNC]. */
    var voiceMouthLevel: Float = 0f
        internal set

    // Lissajous OLED burn-in offset in dp (dx=10dp*sin(2πt/720s), dy=6dp*sin(2πt/1080s); frozen when microMotion==0).
    var burnInOffsetXDp: Float = 0f
        internal set
    var burnInOffsetYDp: Float = 0f
        internal set

    // Active overlay and timing references for FaceOverlayRenderer / animated eye shapes.
    var overlay: FaceOverlayState = FaceOverlayState()
        internal set
    var overlayPeriodMs: Long = 0L
        internal set
    /** Continuous monotonic animation clock in seconds (for smooth waves/rotations/orbits). */
    var elapsedSec: Float = 0f
        internal set
    /** Domain timestamp matching [FaceParameters] / [FaceOverlayState.startedAtMs]. */
    var nowMs: Long = 0L
        internal set

    /** Computes per-eye display luminance honoring the §1 0.18 OLED visibility floor. */
    fun effectiveEyeBrightness(eye: EyeRenderState): Float =
        (eye.brightness * ambientBrightness * lowBatteryBrightness).coerceIn(MIN_LUMINANCE_FLOOR, 1f)

    companion object {
        const val MIN_LUMINANCE_FLOOR: Float = 0.18f
    }
}

/**
 * Runs a single [LaunchedEffect] + [withFrameNanos] zero-GC animation loop driving [FaceRenderState].
 *
 * - Reads [FaceExpressionCatalog.specFor] purely from data (zero per-enum drawing/animation branches).
 * - Uses impact springs for fast shock/alert transitions and exponential damping for standard ones.
 * - Crossfades non-oval [EyeShape] and [MouthShape] changes smoothly.
 * - Samples [BlinkController.opennessAt] at 60fps and supports the 90ms shutter-blink timeline.
 * - Applies low-battery ember color blending, sink, brightness retention, and breathing slowdown
 *   (without duplicating the scale/roll/blink-interval factors already applied in [dev.mibot.core.behavior.FaceEngine]).
 * - Computes ambient-light EMA (α=0.08, 15% deadband, log mapping, floor 0.18).
 * - Drives Lissajous burn-in drift (frozen when `face.microMotion == 0.0`).
 * - Synchronizes `splitProgress` with [cardSegment] and throttles commits to 30fps when static.
 */
@Composable
fun rememberFaceAnimationState(
    face: FaceParameters,
    cardSegment: CardSegment = CardSegment.IDLE,
    ambientLux: Float? = null,
    voiceLevel: Float = 0f,
    drawerOpen: Boolean = false,
    clockMs: () -> Long = { System.currentTimeMillis() },
): FaceRenderState {
    val state = remember { FaceRenderState() }
    val driver = remember { FaceAnimationDriver() }

    val latestFace = rememberUpdatedState(face)
    val latestCardSegment = rememberUpdatedState(cardSegment)
    val latestAmbientLux = rememberUpdatedState(ambientLux)
    val latestVoiceLevel = rememberUpdatedState(voiceLevel)
    val latestDrawerOpen = rememberUpdatedState(drawerOpen)
    val latestClockMs = rememberUpdatedState(clockMs)

    LaunchedEffect(state) {
        var lastFrameNanos = 0L
        var staticAccumNanos = 0L

        while (true) {
            withFrameNanos { frameNanos ->
                val currentFace = latestFace.value
                val currentSegment = latestCardSegment.value
                val currentLux = latestAmbientLux.value
                val currentVoice = latestVoiceLevel.value
                val isDrawerOpen = latestDrawerOpen.value
                val nowMs = latestClockMs.value.invoke()

                if (lastFrameNanos == 0L) {
                    lastFrameNanos = frameNanos
                    driver.initialize(state, currentFace, currentSegment, currentLux, nowMs)
                    state.frameTick = 1L
                    return@withFrameNanos
                }

                val rawDeltaNanos = (frameNanos - lastFrameNanos).coerceAtLeast(0L)
                lastFrameNanos = frameNanos

                val activeMotion = driver.needsFullFrameRate(
                    state = state,
                    face = currentFace,
                    cardSegment = currentSegment,
                    drawerOpen = isDrawerOpen,
                    nowMs = nowMs,
                )

                if (!activeMotion) {
                    staticAccumNanos += rawDeltaNanos
                    if (staticAccumNanos < STATIC_FRAME_INTERVAL_NS) {
                        return@withFrameNanos
                    }
                    val stepDt = (staticAccumNanos / 1_000_000_000.0).toFloat().coerceIn(0f, MAX_DT_SEC)
                    staticAccumNanos = 0L
                    driver.step(
                        state = state,
                        face = currentFace,
                        cardSegment = currentSegment,
                        ambientLux = currentLux,
                        voiceLevel = currentVoice,
                        nowMs = nowMs,
                        dt = stepDt,
                    )
                    state.frameTick += 1L
                } else {
                    val totalNanos = rawDeltaNanos + staticAccumNanos
                    staticAccumNanos = 0L
                    val stepDt = (totalNanos / 1_000_000_000.0).toFloat().coerceIn(0f, MAX_DT_SEC)
                    driver.step(
                        state = state,
                        face = currentFace,
                        cardSegment = currentSegment,
                        ambientLux = currentLux,
                        voiceLevel = currentVoice,
                        nowMs = nowMs,
                        dt = stepDt,
                    )
                    state.frameTick += 1L
                }
            }
        }
    }

    return state
}

private const val MAX_DT_SEC: Float = 0.05f
private const val STATIC_FRAME_INTERVAL_NS: Long = 33_000_000L // ~30fps when static

/**
 * Pure stateful stepper holding all internal filter/spring/clock accumulators with zero per-frame allocations.
 */
internal class FaceAnimationDriver {
    private var lastExpression: FaceExpression? = null
    private var useImpactSpring: Boolean = false
    private var activeTransitionSec: Float = 0.28f

    // Breathing accumulators.
    private var breathPhaseRad: Float = 0f
    private var breathWeight: Float = 1f

    // Lissajous burn-in clock (seconds); stops advancing whenever microMotion == 0.0.
    private var burnInClockSec: Double = 0.0

    // Ambient light EMA + 15% deadband state.
    private var luxInitialized: Boolean = false
    private var luxEma: Float = 300f
    private var luxCommitted: Float = 300f
    private var luxSampleAccumSec: Float = 0f

    // G5 deterministic micro-saccade state (active only when face.microMotion > 0.0).
    private var microSaccadeTimerSec: Float = 0f
    private var microSaccadeStep: Int = 0
    private var microTargetX: Float = 0f
    private var microTargetY: Float = 0f
    private var microCurrentX: Float = 0f
    private var microCurrentY: Float = 0f

    fun initialize(
        state: FaceRenderState,
        face: FaceParameters,
        cardSegment: CardSegment,
        ambientLux: Float?,
        nowMs: Long,
    ) {
        val spec = CustomExpressionRegistry.resolve(face.customExpressionId)
            ?: FaceExpressionCatalog.specFor(face.expression)
        lastExpression = face.expression
        activeTransitionSec = resolveTransitionSec(spec, face)
        useImpactSpring = isImpactSpec(spec)

        state.leftEye.snapTo(spec.eyes.left)
        state.rightEye.snapTo(spec.eyes.right)

        val splitTarget = targetSplitProgress(cardSegment)
        state.splitProgress = splitTarget

        state.gazeX = face.gazeX.toFloat().coerceIn(-1f, 1f)
        state.gazeY = face.gazeY.toFloat().coerceIn(-1f, 1f)
        state.gazeOffsetXU = (state.gazeX * GAZE_X_GAIN).coerceIn(-GAZE_X_MAX, GAZE_X_MAX)
        state.gazeOffsetYU = (state.gazeY * GAZE_Y_GAIN).coerceIn(-GAZE_Y_MAX, GAZE_Y_MAX)

        state.headRollDegrees = clampHeadRoll(face.headRollDegrees.toFloat(), splitTarget)
        state.faceScale = face.scale.toFloat().coerceIn(0.6f, 1.35f)

        state.lowBatteryBlend = if (face.lowBattery.active) 1f else 0f
        state.lowBatterySeverity = face.lowBattery.severity.coerceIn(0f, 1f)
        updateLowBatteryDerived(state)

        if (ambientLux != null && ambientLux.isFinite() && ambientLux >= 0f) {
            luxInitialized = true
            luxEma = ambientLux
            luxCommitted = ambientLux
            state.ambientBrightness = mapLuxToBrightness(luxCommitted)
        } else {
            luxInitialized = false
            state.ambientBrightness = 1f
        }
        state.effectiveLuminance =
            (state.ambientBrightness * state.lowBatteryBrightness).coerceIn(FaceRenderState.MIN_LUMINANCE_FLOOR, 1f)

        val baseColor = FacePalette.colorFor(spec.tint)
        val emberWeight = emberBlendFactor(state.lowBatteryBlend, state.lowBatterySeverity)
        state.tintR = lerp(baseColor.red, FacePalette.TINT_LOW_BATTERY_EMBER.red, emberWeight)
        state.tintG = lerp(baseColor.green, FacePalette.TINT_LOW_BATTERY_EMBER.green, emberWeight)
        state.tintB = lerp(baseColor.blue, FacePalette.TINT_LOW_BATTERY_EMBER.blue, emberWeight)
        state.tintColor = Color(state.tintR, state.tintG, state.tintB, 1f)

        state.currentMouthShape = spec.mouth.shape
        state.previousMouthShape = spec.mouth.shape
        state.rawMouthCrossfade = 1f
        state.mouthCrossfade = 1f
        state.mouthWidthU = spec.mouth.width.toFloat()
        state.mouthCurvatureU = spec.mouth.curvature.toFloat()
        state.voiceMouthLevel = 0f

        breathWeight = if (isBreathingFrozen(spec)) 0f else 1f
        state.breathHeightScale = 1f
        state.breathOffsetYU = 0f
        state.breathGlowScale = 1f

        state.burnInOffsetXDp = 0f
        state.burnInOffsetYDp = 0f

        state.overlay = face.overlay
        state.overlayPeriodMs = spec.overlay.periodMs
        state.elapsedSec = 0f
        state.nowMs = nowMs

        updateBlinkOpenness(state, spec, face, nowMs)
    }

    fun needsFullFrameRate(
        state: FaceRenderState,
        face: FaceParameters,
        cardSegment: CardSegment,
        drawerOpen: Boolean,
        nowMs: Long,
    ): Boolean {
        if (drawerOpen) return false
        if (face.expression != lastExpression) return true

        val spec = FaceExpressionCatalog.specFor(face.expression)
        val splitTarget = targetSplitProgress(cardSegment)
        if (abs(state.splitProgress - splitTarget) > 0.002f) return true

        if (state.leftEye.hasMotion(spec.eyes.left) || state.rightEye.hasMotion(spec.eyes.right)) return true

        // Active blink or shutter blink needs 60fps so the 50ms closed phase is never skipped.
        if (face.blink.startedAtMs != null) return true
        if (spec.eyes.left.shutterBlink || spec.eyes.right.shutterBlink) {
            if (nowMs - face.expressionSinceMs in 0L..160L) return true
        }

        // Animated non-oval eye shapes (spiral spin, heat wave, scan bar sweep) run at 60fps.
        if (isAnimatedEyeShape(state.leftEye.currentShape) || isAnimatedEyeShape(state.rightEye.currentShape)) {
            return true
        }

        // Active voice-sync mouth or mouth crossfade.
        if (spec.mouth.shape == MouthShape.VOICE_SYNC || state.rawMouthCrossfade < 1f) return true

        // Gaze / roll / scale / low-battery convergence.
        val targetGazeX = face.gazeX.toFloat().coerceIn(-1f, 1f)
        val targetGazeY = face.gazeY.toFloat().coerceIn(-1f, 1f)
        if (abs(state.gazeX - targetGazeX) > 0.004f || abs(state.gazeY - targetGazeY) > 0.004f) return true
        val targetRoll = clampHeadRoll(face.headRollDegrees.toFloat(), splitTarget)
        if (abs(state.headRollDegrees - targetRoll) > 0.05f) return true
        val targetScale = face.scale.toFloat().coerceIn(0.6f, 1.35f)
        if (abs(state.faceScale - targetScale) > 0.002f) return true
        val targetLowBatt = if (face.lowBattery.active) 1f else 0f
        if (abs(state.lowBatteryBlend - targetLowBatt) > 0.004f) return true

        // Active high-frequency overlay animations (spinner, radar, voice wave, sparkles, etc.).
        if (isHighRateOverlay(face.overlay, nowMs)) return true

        return false
    }

    fun step(
        state: FaceRenderState,
        face: FaceParameters,
        cardSegment: CardSegment,
        ambientLux: Float?,
        voiceLevel: Float,
        nowMs: Long,
        dt: Float,
    ) {
        val spec = CustomExpressionRegistry.resolve(face.customExpressionId)
            ?: FaceExpressionCatalog.specFor(face.expression)
        if (face.expression != lastExpression) {
            lastExpression = face.expression
            activeTransitionSec = resolveTransitionSec(spec, face)
            useImpactSpring = isImpactSpec(spec)
        }

        state.elapsedSec += dt
        state.nowMs = nowMs
        state.overlay = if (!face.customExpressionId.isNullOrBlank() && spec.overlay.type != OverlayType.NONE) {
            FaceOverlayState(
                type = spec.overlay.type,
                anchor = spec.overlay.anchor,
                text = spec.overlay.text,
                animation = spec.overlay.animation,
                intensity = 1.0,
                durationMs = 0L,
                startedAtMs = face.expressionSinceMs,
            )
        } else {
            face.overlay
        }
        state.overlayPeriodMs = spec.overlay.periodMs

        // 1. Split-screen progress synchronization.
        stepSplitProgress(state, cardSegment, dt)

        // 2. Per-eye pose interpolation (normal damping vs impact spring) & non-oval crossfade.
        stepEye(state.leftEye, spec.eyes.left, activeTransitionSec, useImpactSpring, dt)
        stepEye(state.rightEye, spec.eyes.right, activeTransitionSec, useImpactSpring, dt)

        // 3. Blink & #64 90ms shutter blink.
        updateBlinkOpenness(state, spec, face, nowMs)

        // 4. Gaze interpolation (G0..G5 tau + subtle G5 free micro-saccades + interactive vector prop gaze tracking).
        stepGaze(state, spec, face, cardSegment, dt)
        val activeProps = CustomExpressionRegistry.activeVectorProps(face.customExpressionId, nowMs)
        CustomExpressionRegistry.gazeAttractionForProps(activeProps, state.elapsedSec)?.let { (px, py) ->
            state.gazeOffsetXU = expDamp(state.gazeOffsetXU, px.coerceIn(-0.11f, 0.11f), 0.14f, dt)
            state.gazeOffsetYU = expDamp(state.gazeOffsetYU, py.coerceIn(-0.08f, 0.08f), 0.14f, dt)
        }

        // 5. Head roll (split-screen ±6° clamp) and overall scale.
        val targetRoll = clampHeadRoll(face.headRollDegrees.toFloat(), state.splitProgress)
        val rollTau = if (useImpactSpring) 0.075f else (activeTransitionSec * 0.36f).coerceIn(0.08f, 0.22f)
        state.headRollDegrees = expDamp(state.headRollDegrees, targetRoll, rollTau, dt)

        val targetScale = face.scale.toFloat().coerceIn(0.6f, 1.35f)
        val scaleTau = if (useImpactSpring) 0.07f else (activeTransitionSec * 0.36f).coerceIn(0.08f, 0.22f)
        state.faceScale = expDamp(state.faceScale, targetScale, scaleTau, dt)

        // 6. Low-battery modifiers (sink 10–14% H_f, brightness retention 50–60%, ember blend).
        val targetLowBatt = if (face.lowBattery.active) 1f else 0f
        val targetSeverity = face.lowBattery.severity.coerceIn(0f, 1f)
        state.lowBatteryBlend = expDamp(state.lowBatteryBlend, targetLowBatt, LOW_BATTERY_TAU_SEC, dt)
        if (abs(state.lowBatteryBlend - targetLowBatt) < 0.001f) state.lowBatteryBlend = targetLowBatt
        state.lowBatterySeverity = expDamp(state.lowBatterySeverity, targetSeverity, LOW_BATTERY_TAU_SEC, dt)
        updateLowBatteryDerived(state)

        // 7. Ambient light EMA (α=0.08, 15% deadband, log mapping, floor 0.18).
        stepAmbientLight(state, ambientLux, dt)
        state.effectiveLuminance =
            (state.ambientBrightness * state.lowBatteryBrightness).coerceIn(FaceRenderState.MIN_LUMINANCE_FLOOR, 1f)

        // 8. Tint interpolation + low-battery ember blend (#DFC19A, never red) + dark-room warm cozy护眼.
        val baseTint = FacePalette.colorFor(spec.tint)
        val darkWarmWeight = if (ambientLux != null && ambientLux.isFinite() && ambientLux < 6f) 0.55f else 0f
        val warmR = lerp(baseTint.red, FacePalette.TINT_WARM_COZY.red, darkWarmWeight)
        val warmG = lerp(baseTint.green, FacePalette.TINT_WARM_COZY.green, darkWarmWeight)
        val warmB = lerp(baseTint.blue, FacePalette.TINT_WARM_COZY.blue, darkWarmWeight)
        val emberWeight = emberBlendFactor(state.lowBatteryBlend, state.lowBatterySeverity)
        val targetR = lerp(warmR, FacePalette.TINT_LOW_BATTERY_EMBER.red, emberWeight)
        val targetG = lerp(warmG, FacePalette.TINT_LOW_BATTERY_EMBER.green, emberWeight)
        val targetB = lerp(warmB, FacePalette.TINT_LOW_BATTERY_EMBER.blue, emberWeight)
        val tintTau = (activeTransitionSec * 0.45f).coerceIn(0.10f, 0.30f)
        state.tintR = expDamp(state.tintR, targetR, tintTau, dt)
        state.tintG = expDamp(state.tintG, targetG, tintTau, dt)
        state.tintB = expDamp(state.tintB, targetB, tintTau, dt)
        state.tintColor = Color(
            red = state.tintR.coerceIn(0f, 1f),
            green = state.tintG.coerceIn(0f, 1f),
            blue = state.tintB.coerceIn(0f, 1f),
            alpha = 1f,
        )

        // 9. Breathing (4.2s normal / 6.0s sleepy, ×1.25 low battery, frozen on acute P0 shock/alert).
        stepBreathing(state, spec, dt)

        // 10. Mouth interpolation & voice-sync modulation.
        stepMouth(state, spec, voiceLevel, activeTransitionSec, dt)

        // 11. Lissajous OLED burn-in drift (frozen when microMotion == 0.0).
        stepBurnIn(state, face, dt)
    }

    private fun stepSplitProgress(state: FaceRenderState, segment: CardSegment, dt: Float) {
        val target = targetSplitProgress(segment)
        val tau = when (segment) {
            CardSegment.S_ABORT -> 0.055f
            CardSegment.S1_ENTER_GUIDE -> 0.110f
            CardSegment.S4_DISMISS_FAREWELL -> 0.105f
            else -> 0.110f
        }
        var next = expDamp(state.splitProgress, target, tau, dt)
        if (abs(next - target) < 0.0015f) next = target
        state.splitProgress = next.coerceIn(0f, 1f)
    }

    private fun stepEye(
        eye: EyeRenderState,
        target: EyePoseSpec,
        transitionSec: Float,
        impactSpring: Boolean,
        dt: Float,
    ) {
        if (target.shape != eye.currentShape) {
            eye.previousShape = eye.currentShape
            eye.currentShape = target.shape
            eye.rawShapeCrossfade = 0f
            eye.shapeCrossfade = 0f
        }
        if (eye.rawShapeCrossfade < 1f) {
            val crossfadeSec = transitionSec.coerceIn(0.12f, 0.30f)
            val next = (eye.rawShapeCrossfade + dt / crossfadeSec).coerceAtMost(1f)
            eye.rawShapeCrossfade = next
            eye.shapeCrossfade = smoothstep(next)
        }

        val targetW = target.widthRatio.toFloat()
        val targetH = target.heightRatio.toFloat()
        val targetR = target.cornerRadius.toFloat()
        val targetCut = target.upperLidCut.toFloat()
        val targetDeg = target.upperLidDegrees.toFloat()
        val targetArch = target.lowerLidArch.toFloat()
        val targetOx = target.offsetX.toFloat()
        val targetOy = target.offsetY.toFloat()
        val targetBright = target.brightness.toFloat()
        val targetHighlight = if (target.highlight) 1f else 0f

        if (impactSpring) {
            val omega = (4.0f / transitionSec.coerceIn(0.10f, 0.22f)).coerceIn(22f, 36f)
            stepSpringChannel(
                current = eye.widthRatio,
                velocity = eye.widthVelocity,
                target = targetW,
                omega = omega,
                dampingRatio = IMPACT_DAMPING_RATIO,
                dt = dt,
            ) { v, vel ->
                eye.widthRatio = v.coerceAtLeast(0.08f)
                eye.widthVelocity = vel
            }
            stepSpringChannel(
                current = eye.heightRatio,
                velocity = eye.heightVelocity,
                target = targetH,
                omega = omega,
                dampingRatio = IMPACT_DAMPING_RATIO,
                dt = dt,
            ) { v, vel ->
                eye.heightRatio = v.coerceAtLeast(0.06f)
                eye.heightVelocity = vel
            }
            stepSpringChannel(
                current = eye.offsetY,
                velocity = eye.offsetYVelocity,
                target = targetOy,
                omega = omega,
                dampingRatio = IMPACT_DAMPING_RATIO,
                dt = dt,
            ) { v, vel ->
                eye.offsetY = v
                eye.offsetYVelocity = vel
            }
        } else {
            val tau = (transitionSec * 0.33f).coerceIn(0.055f, 0.24f)
            eye.widthRatio = expDamp(eye.widthRatio, targetW, tau, dt).coerceAtLeast(0.08f)
            eye.heightRatio = expDamp(eye.heightRatio, targetH, tau, dt).coerceAtLeast(0.06f)
            eye.offsetY = expDamp(eye.offsetY, targetOy, tau, dt)
            eye.widthVelocity = 0f
            eye.heightVelocity = 0f
            eye.offsetYVelocity = 0f
        }

        val lidTau = (transitionSec * 0.30f).coerceIn(0.05f, 0.22f)
        eye.cornerRadius = expDamp(eye.cornerRadius, targetR, lidTau, dt).coerceIn(0f, 0.5f)
        eye.upperLidCut = expDamp(eye.upperLidCut, targetCut, lidTau, dt).coerceIn(0f, 0.9f)
        eye.upperLidDegrees = expDamp(eye.upperLidDegrees, targetDeg, lidTau, dt)
        eye.lowerLidArch = expDamp(eye.lowerLidArch, targetArch, lidTau, dt).coerceIn(0f, 0.9f)
        eye.offsetX = expDamp(eye.offsetX, targetOx, lidTau, dt)
        eye.brightness = expDamp(eye.brightness, targetBright, lidTau, dt).coerceIn(0.1f, 1f)
        eye.highlightAlpha = expDamp(eye.highlightAlpha, targetHighlight, lidTau, dt).coerceIn(0f, 1f)
    }

    private fun updateBlinkOpenness(
        state: FaceRenderState,
        spec: FaceExpressionSpec,
        face: FaceParameters,
        nowMs: Long,
    ) {
        val normalOpenness = BlinkController.opennessAt(face.blink, nowMs).toFloat().coerceIn(0f, 1f)
        state.leftEye.blinkOpenness = if (spec.eyes.left.shutterBlink) {
            shutterBlinkOpenness(nowMs - face.expressionSinceMs)
        } else {
            normalOpenness
        }
        state.rightEye.blinkOpenness = if (spec.eyes.right.shutterBlink) {
            shutterBlinkOpenness(nowMs - face.expressionSinceMs)
        } else {
            normalOpenness
        }
    }

    /** #64's 90ms shutter blink: 35ms snap close, 20ms hold closed, 35ms snap reopen. */
    private fun shutterBlinkOpenness(ageMs: Long): Float {
        if (ageMs < 0L || ageMs >= 90L) return 1f
        return when {
            ageMs < 35L -> 1f - smoothstep(ageMs / 35f) * 0.94f
            ageMs < 55L -> 0.06f
            else -> 0.06f + smoothstep((ageMs - 55L) / 35f) * 0.94f
        }
    }

    private fun stepGaze(
        state: FaceRenderState,
        spec: FaceExpressionSpec,
        face: FaceParameters,
        cardSegment: CardSegment,
        dt: Float,
    ) {
        // G5 deterministic subtle free micro-saccade only when microMotion > 0 (IDLE & unfocused).
        val microAmp = face.microMotion.toFloat().coerceIn(0f, 1f)
        if (microAmp > 0.001f) {
            microSaccadeTimerSec -= dt
            if (microSaccadeTimerSec <= 0f) {
                microSaccadeStep += 1
                // Deterministic pseudo-random interval 1.8s..4.2s and small gaze offsets.
                val h1 = deterministicHash(microSaccadeStep * 3 + 1)
                val h2 = deterministicHash(microSaccadeStep * 3 + 2)
                val h3 = deterministicHash(microSaccadeStep * 3 + 3)
                microSaccadeTimerSec = 1.8f + h1 * 2.4f
                microTargetX = (h2 * 2f - 1f) * 0.22f * microAmp
                microTargetY = (h3 * 2f - 1f) * 0.14f * microAmp
            }
            microCurrentX = expDamp(microCurrentX, microTargetX, 0.24f, dt)
            microCurrentY = expDamp(microCurrentY, microTargetY, 0.24f, dt)
        } else {
            microTargetX = 0f
            microTargetY = 0f
            microCurrentX = expDamp(microCurrentX, 0f, 0.10f, dt)
            microCurrentY = expDamp(microCurrentY, 0f, 0.10f, dt)
        }

        val targetX = (face.gazeX.toFloat() + microCurrentX).coerceIn(-1f, 1f)
        val targetY = (face.gazeY.toFloat() + microCurrentY).coerceIn(-1f, 1f)

        // §1 gaze damping: G0/G1/G2 fast tau=85ms, G4 attention tracking tau=160ms, calm G3/G5 tau=180ms.
        val gazeTau = when {
            spec.priority == FacePriority.P0 ||
                cardSegment == CardSegment.S1_ENTER_GUIDE ||
                face.transitionMs <= 120 -> 0.085f
            face.focus >= 0.55 -> 0.160f
            else -> 0.180f
        }

        state.gazeX = expDamp(state.gazeX, targetX, gazeTau, dt)
        state.gazeY = expDamp(state.gazeY, targetY, gazeTau, dt)
        state.gazeOffsetXU = (state.gazeX * GAZE_X_GAIN).coerceIn(-GAZE_X_MAX, GAZE_X_MAX)
        state.gazeOffsetYU = (state.gazeY * GAZE_Y_GAIN).coerceIn(-GAZE_Y_MAX, GAZE_Y_MAX)
    }

    private fun updateLowBatteryDerived(state: FaceRenderState) {
        val blend = state.lowBatteryBlend
        val s = state.lowBatterySeverity
        // §1: sink 10%..14% H_f, brightness retention 50%..60% (60% at s=0, 50% at s=1).
        state.lowBatterySinkHf = (0.10f + 0.04f * s) * blend
        val activeRetention = 0.60f - 0.10f * s
        state.lowBatteryBrightness = lerp(1f, activeRetention, blend)
    }

    private fun stepAmbientLight(state: FaceRenderState, ambientLux: Float?, dt: Float) {
        val targetBrightness = if (ambientLux != null && ambientLux.isFinite() && ambientLux >= 0f) {
            if (!luxInitialized) {
                luxInitialized = true
                luxEma = ambientLux
                luxCommitted = ambientLux
                luxSampleAccumSec = 0f
            } else {
                // Fixed 10Hz EMA step so α=0.08 is independent of 60fps/30fps frame throttling.
                luxSampleAccumSec += dt
                while (luxSampleAccumSec >= LUX_EMA_STEP_SEC) {
                    luxSampleAccumSec -= LUX_EMA_STEP_SEC
                    luxEma += LUX_EMA_ALPHA * (ambientLux - luxEma)
                }
                val deadbandRef = max(luxCommitted, 1f)
                if (abs(luxEma - luxCommitted) >= deadbandRef * LUX_DEADBAND_RATIO) {
                    luxCommitted = luxEma
                }
            }
            mapLuxToBrightness(luxCommitted)
        } else {
            1f
        }
        state.ambientBrightness = expDamp(state.ambientBrightness, targetBrightness, 0.35f, dt)
            .coerceIn(FaceRenderState.MIN_LUMINANCE_FLOOR, 1f)
    }

    private fun stepBreathing(state: FaceRenderState, spec: FaceExpressionSpec, dt: Float) {
        val frozen = isBreathingFrozen(spec)
        val targetWeight = if (frozen) 0f else 1f
        breathWeight = expDamp(breathWeight, targetWeight, 0.14f, dt)

        // §1: 4.2s normal, 6.0s sleepy/drowsy (data-driven via ZZZ overlay channel), ×1.25 when low battery.
        val basePeriodSec = if (spec.overlay.type == OverlayType.ZZZ) 6.0f else 4.2f
        val effectivePeriodSec = basePeriodSec * (1f + 0.25f * state.lowBatteryBlend)

        if (breathWeight > 0.001f) {
            breathPhaseRad += (dt * TWO_PI / effectivePeriodSec)
            if (breathPhaseRad >= TWO_PI) breathPhaseRad -= TWO_PI
            val wave = sin(breathPhaseRad.toDouble()).toFloat() * breathWeight
            state.breathHeightScale = 1f + 0.018f * wave
            state.breathOffsetYU = 0.006f * wave
            state.breathGlowScale = 1f + 0.04f * wave
        } else {
            state.breathHeightScale = 1f
            state.breathOffsetYU = 0f
            state.breathGlowScale = 1f
        }
    }

    private fun stepMouth(
        state: FaceRenderState,
        spec: FaceExpressionSpec,
        voiceLevel: Float,
        transitionSec: Float,
        dt: Float,
    ) {
        val targetShape = spec.mouth.shape
        if (targetShape != state.currentMouthShape) {
            state.previousMouthShape = state.currentMouthShape
            state.currentMouthShape = targetShape
            state.rawMouthCrossfade = 0f
            state.mouthCrossfade = 0f
        }
        if (state.rawMouthCrossfade < 1f) {
            val crossfadeSec = transitionSec.coerceIn(0.12f, 0.28f)
            val next = (state.rawMouthCrossfade + dt / crossfadeSec).coerceAtMost(1f)
            state.rawMouthCrossfade = next
            state.mouthCrossfade = smoothstep(next)
        }

        val mouthTau = (transitionSec * 0.30f).coerceIn(0.06f, 0.22f)
        state.mouthWidthU = expDamp(state.mouthWidthU, spec.mouth.width.toFloat(), mouthTau, dt).coerceAtLeast(0f)
        state.mouthCurvatureU = expDamp(state.mouthCurvatureU, spec.mouth.curvature.toFloat(), mouthTau, dt)

        val targetVoice = if (targetShape == MouthShape.VOICE_SYNC) {
            val clamped = voiceLevel.coerceIn(0f, 1f)
            if (clamped > 0.02f) {
                clamped
            } else {
                // Organic fallback cadence when real-time TTS RMS is not fed.
                val t = state.elapsedSec.toDouble()
                val cadence = 0.50 + 0.28 * sin(t * 11.5) + 0.16 * sin(t * 19.3 + 1.1)
                cadence.toFloat().coerceIn(0.12f, 0.95f)
            }
        } else {
            0f
        }
        state.voiceMouthLevel = expDamp(state.voiceMouthLevel, targetVoice, 0.045f, dt).coerceIn(0f, 1f)
    }

    private fun stepBurnIn(state: FaceRenderState, face: FaceParameters, dt: Float) {
        // §1: dx = 10dp * sin(2πt / 720s), dy = 6dp * sin(2πt / 1080s); freeze when microMotion == 0.0.
        if (face.microMotion > 0.0) {
            burnInClockSec += dt.toDouble()
            if (burnInClockSec >= BURN_IN_WRAP_SEC) burnInClockSec -= BURN_IN_WRAP_SEC
            state.burnInOffsetXDp = (10.0 * sin(2.0 * PI * burnInClockSec / 720.0)).toFloat()
            state.burnInOffsetYDp = (6.0 * sin(2.0 * PI * burnInClockSec / 1080.0)).toFloat()
        }
    }

    private companion object {
        const val TWO_PI: Float = (2.0 * PI).toFloat()
        const val GAZE_X_GAIN: Float = 0.24f
        const val GAZE_X_MAX: Float = 0.11f
        const val GAZE_Y_GAIN: Float = 0.18f
        const val GAZE_Y_MAX: Float = 0.08f
        const val IMPACT_DAMPING_RATIO: Float = 0.62f
        const val LOW_BATTERY_TAU_SEC: Float = 0.65f
        const val LUX_EMA_ALPHA: Float = 0.08f
        const val LUX_EMA_STEP_SEC: Float = 0.10f
        const val LUX_DEADBAND_RATIO: Float = 0.15f
        const val BURN_IN_WRAP_SEC: Double = 2160.0 // LCM(720, 1080)

        val LOG10_5: Float = log10(5.0).toFloat()
        val LOG10_50: Float = log10(50.0).toFloat()
        val LOG10_300: Float = log10(300.0).toFloat()
        val LOG10_1000: Float = log10(1000.0).toFloat()

        fun resolveTransitionSec(spec: FaceExpressionSpec, face: FaceParameters): Float {
            val ms = if (face.transitionMs > 0) {
                face.transitionMs.coerceIn(spec.transitionMs.first.coerceAtMost(80), spec.transitionMs.last.coerceAtLeast(350))
            } else {
                (spec.transitionMs.first + spec.transitionMs.last) / 2
            }
            return (ms / 1000f).coerceIn(0.08f, 0.70f)
        }

        /** Data-driven impact classification: fast attack (<=140ms) or acute P0 safety rows use underdamped spring. */
        fun isImpactSpec(spec: FaceExpressionSpec): Boolean =
            spec.transitionMs.first <= 140 || spec.priority == FacePriority.P0

        /** Data-driven breathing freeze: acute P0 shock/alert rows (transitionMs.first <= 100ms). */
        fun isBreathingFrozen(spec: FaceExpressionSpec): Boolean =
            spec.priority == FacePriority.P0 && spec.transitionMs.first <= 100

        fun targetSplitProgress(segment: CardSegment): Float = when (segment) {
            CardSegment.S1_ENTER_GUIDE,
            CardSegment.S2_RESULT_REACT,
            CardSegment.S3_HOLD -> 1f
            CardSegment.IDLE,
            CardSegment.PRE_WAIT,
            CardSegment.S4_DISMISS_FAREWELL,
            CardSegment.S_ABORT -> 0f
        }

        fun clampHeadRoll(degrees: Float, splitProgress: Float): Float {
            val limit = if (splitProgress > 0.01f) 6f else 8f
            return degrees.coerceIn(-limit, limit)
        }

        fun emberBlendFactor(blend: Float, severity: Float): Float =
            (blend * (0.50f + 0.50f * severity)).coerceIn(0f, 1f)

        /** §1 piecewise log10 ambient light mapping: ≤5→0.30, 50→0.52, 300→0.80, ≥1000→1.00. */
        fun mapLuxToBrightness(lux: Float): Float = when {
            lux <= 5f -> 0.30f
            lux <= 50f -> {
                val t = (log10(lux.toDouble()).toFloat() - LOG10_5) / (LOG10_50 - LOG10_5)
                lerp(0.30f, 0.52f, t)
            }
            lux <= 300f -> {
                val t = (log10(lux.toDouble()).toFloat() - LOG10_50) / (LOG10_300 - LOG10_50)
                lerp(0.52f, 0.80f, t)
            }
            lux < 1000f -> {
                val t = (log10(lux.toDouble()).toFloat() - LOG10_300) / (LOG10_1000 - LOG10_300)
                lerp(0.80f, 1.00f, t)
            }
            else -> 1.00f
        }

        fun isAnimatedEyeShape(shape: EyeShape): Boolean = when (shape) {
            EyeShape.SPIRAL, EyeShape.WAVE_HEAT, EyeShape.SCAN_BAR -> true
            EyeShape.OVAL, EyeShape.STAR_4, EyeShape.HEART, EyeShape.CHEVRON_SQUINT -> false
        }

        fun isHighRateOverlay(overlay: FaceOverlayState, nowMs: Long): Boolean {
            if (overlay.type == OverlayType.NONE) return false
            val age = nowMs - overlay.startedAtMs
            // Fade-in (160ms) or fade-out (260ms) window always runs at 60fps.
            if (age in 0L..200L) return true
            if (overlay.durationMs > 0L && overlay.durationMs - age in 0L..300L) return true
            return when (overlay.type) {
                OverlayType.SPINNER,
                OverlayType.VOICE_WAVE_ARC,
                OverlayType.NOISE_WAVE,
                OverlayType.RADAR_ARC,
                OverlayType.RADAR_RING,
                OverlayType.SYNC_ARCS,
                OverlayType.SPARKLE_ORBIT,
                OverlayType.HEART_FLOAT,
                OverlayType.CHEVRON_FLOW,
                OverlayType.WARM_MOTES,
                OverlayType.SWEAT_DROP,
                OverlayType.SUN_FLARE,
                OverlayType.VIEWFINDER_CORNERS -> true
                OverlayType.NONE,
                OverlayType.QUESTION_MARK,
                OverlayType.EXCLAMATION,
                OverlayType.LIGHTBULB,
                OverlayType.ELLIPSIS,
                OverlayType.ZZZ,
                OverlayType.SPARKLE,
                OverlayType.SPARKLE_TRIO,
                OverlayType.SPARKLE_PLUS,
                OverlayType.CHECK_MARK,
                OverlayType.SHORT_TEXT -> false
            }
        }

        fun expDamp(current: Float, target: Float, tauSec: Float, dt: Float): Float {
            if (dt <= 0f || tauSec <= 0f) return target
            val factor = 1f - exp((-dt / tauSec).toDouble()).toFloat()
            val next = current + (target - current) * factor
            return if (next.isFinite()) next else target
        }

        inline fun stepSpringChannel(
            current: Float,
            velocity: Float,
            target: Float,
            omega: Float,
            dampingRatio: Float,
            dt: Float,
            assign: (Float, Float) -> Unit,
        ) {
            var x = current
            var v = velocity
            var remaining = dt
            val omegaSq = omega * omega
            val twoZetaOmega = 2f * dampingRatio * omega
            while (remaining > 0f) {
                val h = if (remaining > 0.008f) 0.008f else remaining
                val acc = omegaSq * (target - x) - twoZetaOmega * v
                v += acc * h
                x += v * h
                remaining -= h
            }
            if (!x.isFinite() || !v.isFinite()) {
                assign(target, 0f)
            } else if (abs(target - x) < 0.0005f && abs(v) < 0.002f) {
                assign(target, 0f)
            } else {
                assign(x, v)
            }
        }

        fun smoothstep(t: Float): Float {
            val c = t.coerceIn(0f, 1f)
            return c * c * (3f - 2f * c)
        }

        fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t.coerceIn(0f, 1f)

        /** Pure deterministic 0..1 hash (no Random allocation in frame loop). */
        fun deterministicHash(seed: Int): Float {
            var n = seed * 747796405 + 289133645
            n = ((n ushr ((n ushr 28) + 4)) xor n) * 277803737
            n = (n ushr 22) xor n
            return ((n and 0x7FFFFFFF).toDouble() / 0x7FFFFFFF.toDouble()).toFloat()
        }
    }
}
