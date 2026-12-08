package dev.mibot.runtime.ui

import android.os.SystemClock
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import dev.mibot.core.behavior.CardFrameOutput
import dev.mibot.core.behavior.CardSegment
import dev.mibot.core.state.FaceExpression
import dev.mibot.core.state.FaceParameters
import dev.mibot.runtime.ui.face.FaceCanvas
import dev.mibot.runtime.ui.face.SplitResultCardOverlay
import dev.mibot.runtime.ui.face.rememberFaceAnimationState

/**
 * Legacy rig parameter holder retained for source/binary compatibility with callers and tests
 * that still reference [EyeRigSpec] or [FaceSize]. Active rendering is driven by
 * [dev.mibot.core.behavior.FaceExpressionCatalog] inside [FaceCanvas].
 */
data class EyeRigSpec(
    val eyeWidth: Float = .18f, val eyeHeight: Float = .18f,
    val leftEyeX: Float = .408f, val rightEyeX: Float = .592f, val eyeY: Float = .50f,
    val pupilScale: Float = .70f * .90f, val pupilTravelX: Float = .075f, val pupilTravelY: Float = .065f,
    val neutralPupilX: Float = .003f, val neutralPupilY: Float = -.003f,
    val highlightEnabled: Boolean = true, val highlightSize: Float = .007f,
    val highlightOffsetX: Float = .008f, val highlightOffsetY: Float = -.012f,
    val upperArcX: Float = .022f, val upperArcY: Float = -.120f,
    val upperArcWidth: Float = .075f, val upperArcRise: Float = .009f,
    val upperArcRotation: Float = 6f, val upperArcStroke: Float = .014f,
    val eyelidOpenness: Float = 1f, val mouthWidth: Float = .040f, val mouthY: Float = .610f,
    val mouthStroke: Float = .008f, val mouthRise: Float = .004f, val upperArcAlpha: Float = 1f,
    val faceScale: Float = 1.69f, val neutralOpenness: Float = .8485f,
)

enum class FaceSize(val scale: Float) { COMPACT(1.30f), LARGE(1.69f) }

/** All 60 catalogue rows share the Phase 2 data-driven renderer. */
internal fun faceV2Supported(mode: FaceMode, expression: FaceExpression) = true

/**
 * 5-argument compatibility entry point preserved for existing callers and tests.
 * Delegates to the L0 overload; legacy sclera/pupil/eyebrow arcs and bottom battery wireframes
 * are removed in favor of the Phase 2 pure-black OLED renderer.
 */
@Composable
fun MiBotFaceV2(
    mode: FaceMode,
    parameters: FaceParameters,
    spec: EyeRigSpec = EyeRigSpec(),
    charging: Boolean? = null,
    backgroundColor: Color? = Color.Black,
) {
    @Suppress("UNUSED_VARIABLE")
    val legacySpec = spec
    @Suppress("UNUSED_VARIABLE")
    val legacyCharging = charging
    MiBotFaceV2(
        mode = mode,
        parameters = parameters,
        cardState = null,
        ambientLux = null,
        drawerOpen = false,
        onTouchPetChanged = null,
        backgroundColor = backgroundColor,
    )
}

/**
 * Full L0 face entry point composing [rememberFaceAnimationState], [FaceCanvas], and
 * [SplitResultCardOverlay] over a pure-black OLED surface.
 */
@Composable
fun MiBotFaceV2(
    mode: FaceMode,
    parameters: FaceParameters,
    cardState: CardFrameOutput?,
    ambientLux: Float? = null,
    drawerOpen: Boolean = false,
    onTouchPetChanged: ((Boolean) -> Unit)? = null,
    voiceLevel: Float = 0f,
    modifier: Modifier = Modifier,
    backgroundColor: Color? = Color.Black,
) {
    @Suppress("UNUSED_VARIABLE")
    val requestedBackground = backgroundColor

    // When living is disabled (e.g., synthetic mode tests passing neutral IDLE parameters),
    // align the rendered expression with explicit mode overrides without mutating active specs.
    val effectiveParameters = remember(mode, parameters) {
        if (parameters.expression != FaceExpression.IDLE) {
            parameters
        } else {
            when (mode) {
                FaceMode.HAPPY -> parameters.copy(expression = FaceExpression.HAPPY)
                FaceMode.SLEEP -> parameters.copy(expression = FaceExpression.SLEEPY)
                FaceMode.FAULT -> parameters.copy(expression = FaceExpression.ALERT)
                else -> parameters
            }
        }
    }

    val cardSegment = cardState?.segment ?: CardSegment.IDLE
    val cardActive = cardState?.card != null

    val renderState = rememberFaceAnimationState(
        face = effectiveParameters,
        cardSegment = cardSegment,
        ambientLux = ambientLux,
        voiceLevel = voiceLevel,
        drawerOpen = drawerOpen,
        clockMs = SystemClock::elapsedRealtime,
    )

    Box(
        modifier = modifier
            .fillMaxSize()
            .testTag("robot-face")
            .semantics {
                contentDescription = "MiBot face ${mode.name} v2"
            },
    ) {
        FaceCanvas(
            state = renderState,
            face = effectiveParameters,
            modifier = Modifier.fillMaxSize(),
            cardActive = cardActive,
            drawerOpen = drawerOpen,
            onTouchPetChanged = onTouchPetChanged,
        )
        SplitResultCardOverlay(
            cardState = cardState,
            faceState = renderState,
            modifier = Modifier.fillMaxSize(),
        )
    }
}
