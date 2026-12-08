package dev.mibot.runtime.ui.face

import android.os.SystemClock
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import dev.mibot.core.behavior.EyeShape
import dev.mibot.core.behavior.FaceExpressionCatalog
import dev.mibot.core.behavior.FacePriority
import dev.mibot.core.behavior.MouthShape
import dev.mibot.core.state.FaceParameters
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Zero-GC reusable drawing resources for [FaceCanvas].
 * Caches size- & color-bucketed [RadialGradient] glow brushes and reusable [Path] buffers so
 * steady-state 60fps rendering produces no heap allocations.
 */
@Stable
internal class FaceCanvasResources {
    val eyePath: Path = Path()
    val secondaryEyePath: Path = Path()
    val lowerLidPath: Path = Path()
    val mouthPath: Path = Path()

    private var cachedGlowRadiusBucket: Int = -1
    private var cachedGlowColorArgb: Int = 0
    private var cachedGlowBrush: Brush? = null

    fun glowBrush(tint: Color, luminance: Float, radiusPx: Float): Brush {
        val safeRadius = radiusPx.coerceAtLeast(8f)
        val radiusBucket = ((safeRadius + 2f) / 4f).toInt() * 4
        val lum = luminance.coerceIn(FaceRenderState.MIN_LUMINANCE_FLOOR, 1f)
        val coreColor = Color(
            red = (tint.red * lum).coerceIn(0f, 1f),
            green = (tint.green * lum).coerceIn(0f, 1f),
            blue = (tint.blue * lum).coerceIn(0f, 1f),
            alpha = 0.20f,
        )
        val argb = coreColor.toArgb()
        val existing = cachedGlowBrush
        if (existing != null && radiusBucket == cachedGlowRadiusBucket && argb == cachedGlowColorArgb) {
            return existing
        }

        val midColor = coreColor.copy(alpha = 0.08f)
        val brush = Brush.radialGradient(
            0.0f to coreColor,
            0.48f to midColor,
            1.0f to Color.Transparent,
            center = Offset.Zero,
            radius = radiusBucket.toFloat().coerceAtLeast(8f),
        )
        cachedGlowRadiusBucket = radiusBucket
        cachedGlowColorArgb = argb
        cachedGlowBrush = brush
        return brush
    }
}

/**
 * State controller for the #49 touch-petting gesture (§1).
 * Tracks active petting, 1200ms release linger, 800ms post-linger cooldown, and a zero-GC 400ms
 * sliding distance window.
 */
@Stable
internal class TouchPetController(
    private val onChanged: (Boolean) -> Unit,
) {
    var isActive: Boolean = false
        private set
    var isLingering: Boolean = false
        private set
    var cooldownUntilMs: Long = 0L
        private set

    private var lingerJob: Job? = null

    // Fixed ring buffer for the 400ms trigger distance window (zero allocation).
    private val sampleTimes = LongArray(WINDOW_CAPACITY)
    private val sampleDists = FloatArray(WINDOW_CAPACITY)
    private var sampleHead: Int = 0
    private var sampleCount: Int = 0

    fun resetWindow() {
        sampleHead = 0
        sampleCount = 0
    }

    fun recordAndSumWindow(nowMs: Long, distPx: Float): Float {
        if (distPx > 0f) {
            val idx = (sampleHead + sampleCount) % WINDOW_CAPACITY
            if (sampleCount == WINDOW_CAPACITY) {
                sampleHead = (sampleHead + 1) % WINDOW_CAPACITY
            } else {
                sampleCount += 1
            }
            sampleTimes[idx] = nowMs
            sampleDists[idx] = distPx
        }
        var sum = 0f
        var kept = 0
        var newHead = sampleHead
        for (i in 0 until sampleCount) {
            val idx = (sampleHead + i) % WINDOW_CAPACITY
            if (nowMs - sampleTimes[idx] <= TRIGGER_WINDOW_MS) {
                if (kept == 0) newHead = idx
                sum += sampleDists[idx]
                kept += 1
            }
        }
        sampleHead = newHead
        sampleCount = kept
        return sum
    }

    fun activate() {
        lingerJob?.cancel()
        lingerJob = null
        isLingering = false
        if (!isActive) {
            isActive = true
            onChanged(true)
        }
    }

    fun startLinger(scope: CoroutineScope) {
        if (!isActive || isLingering) return
        isLingering = true
        lingerJob?.cancel()
        lingerJob = scope.launch {
            delay(LINGER_MS)
            isLingering = false
            isActive = false
            cooldownUntilMs = SystemClock.uptimeMillis() + COOLDOWN_MS
            onChanged(false)
        }
    }

    fun cancelImmediately() {
        lingerJob?.cancel()
        lingerJob = null
        isLingering = false
        if (isActive) {
            isActive = false
            onChanged(false)
        }
        resetWindow()
    }

    companion object {
        private const val WINDOW_CAPACITY = 64
        const val TRIGGER_WINDOW_MS = 400L
        const val SUSTAIN_WINDOW_MS = 500L
        const val LINGER_MS = 1200L
        const val COOLDOWN_MS = 800L
        val TRIGGER_DISTANCE_DP = 48.dp
        val SUSTAIN_DISTANCE_DP = 8.dp
        val TOP_RIGHT_EXCLUDE_DP = 70.dp
    }
}

/**
 * Pure OLED black face canvas driven exclusively by [FaceRenderState] (data-driven, no per-enum
 * expression drawing branches).
 *
 * - Pure black `#000000` background.
 * - Size-cached [RadialGradient] glow behind each eye modulated by breathing and luminance.
 * - All 7 [EyeShape] vector eyes with smooth shape crossfade and `+P` specular highlight.
 * - Pure black upper & lower eyelid masks (no `saveLayer`).
 * - All 5 [MouthShape] vector mouths via pre-allocated [Path].
 * - [FaceOverlayRenderer] for all 24 overlay types.
 * - Outer `graphicsLayer` applying Lissajous burn-in drift and split-clamped (±6°) `headRollDegrees`.
 * - L0 #49 touch-petting `pointerInput` respecting top-right 70dp, split right 40%, and P0–P3 shields.
 */
@Composable
fun FaceCanvas(
    state: FaceRenderState,
    face: FaceParameters,
    modifier: Modifier = Modifier,
    cardActive: Boolean = false,
    drawerOpen: Boolean = false,
    onTouchPetChanged: ((Boolean) -> Unit)? = null,
) {
    val density = LocalDensity.current
    val canvasResources = remember { FaceCanvasResources() }
    val overlayResources = rememberFaceOverlayResources()
    val coroutineScope = rememberCoroutineScope()

    val latestOnTouchPetChanged = rememberUpdatedState(onTouchPetChanged)
    val petController = remember {
        TouchPetController { active -> latestOnTouchPetChanged.value?.invoke(active) }
    }

    // §1 #49 shield: P4 priority is blocked whenever P0..P3 is active, split card is active, or drawer is open.
    val priorityOrdinal = FaceExpressionCatalog.priorityOf(face.expression).ordinal
    val pettingBlocked = drawerOpen || cardActive || priorityOrdinal <= FacePriority.P3.ordinal
    val latestPettingBlocked = rememberUpdatedState(pettingBlocked)
    val latestCardActive = rememberUpdatedState(cardActive)

    LaunchedEffect(pettingBlocked) {
        if (pettingBlocked) {
            petController.cancelImmediately()
        }
    }

    DisposableEffect(petController) {
        onDispose {
            petController.cancelImmediately()
        }
    }

    val topRightExcludePx = with(density) { TouchPetController.TOP_RIGHT_EXCLUDE_DP.toPx() }
    val triggerDistPx = with(density) { TouchPetController.TRIGGER_DISTANCE_DP.toPx() }
    val sustainDistPx = with(density) { TouchPetController.SUSTAIN_DISTANCE_DP.toPx() }

    val petModifier = if (onTouchPetChanged != null) {
        Modifier.pointerInput(petController, topRightExcludePx, triggerDistPx, sustainDistPx) {
            awaitPointerEventScope {
                while (true) {
                    val downEvent = awaitPointerEvent(PointerEventPass.Main)
                    if (downEvent.changes.size != 1) continue
                    val first = downEvent.changes[0]
                    if (!first.pressed || first.previousPressed) continue
                    if (latestPettingBlocked.value) continue

                    val startPos = first.position
                    val inTopRightZone = startPos.x >= size.width - topRightExcludePx &&
                        startPos.y <= topRightExcludePx
                    if (inTopRightZone) continue

                    val splitActiveAtDown = latestCardActive.value || state.splitProgress > 0.05f
                    if (splitActiveAtDown && startPos.x >= size.width * 0.60f) continue

                    val pointerId = first.id
                    petController.resetWindow()
                    var sustainWindowStartMs = first.uptimeMillis
                    var sustainAccumPx = 0f

                    while (true) {
                        if (latestPettingBlocked.value) {
                            petController.cancelImmediately()
                            break
                        }

                        val event = if (petController.isActive && !petController.isLingering) {
                            val elapsed = SystemClock.uptimeMillis() - sustainWindowStartMs
                            val remaining = (TouchPetController.SUSTAIN_WINDOW_MS - elapsed).coerceAtLeast(1L)
                            withTimeoutOrNull(remaining) {
                                awaitPointerEvent(PointerEventPass.Main)
                            }
                        } else {
                            awaitPointerEvent(PointerEventPass.Main)
                        }

                        if (event == null) {
                            // 500ms elapsed with a stationary finger: sustain failed -> release linger.
                            if (sustainAccumPx >= sustainDistPx) {
                                sustainWindowStartMs = SystemClock.uptimeMillis()
                                sustainAccumPx = 0f
                                continue
                            } else {
                                petController.startLinger(coroutineScope)
                                break
                            }
                        }

                        // Multi-touch cancels the single-finger petting gesture.
                        var pressedCount = 0
                        for (i in event.changes.indices) {
                            if (event.changes[i].pressed) pressedCount += 1
                        }
                        if (pressedCount > 1) {
                            if (petController.isActive && !petController.isLingering) {
                                petController.startLinger(coroutineScope)
                            }
                            break
                        }

                        val change = event.changes.firstOrNull { it.id == pointerId }
                        if (change == null || !change.pressed) {
                            if (petController.isActive && !petController.isLingering) {
                                petController.startLinger(coroutineScope)
                            }
                            break
                        }

                        val splitNow = latestCardActive.value || state.splitProgress > 0.05f
                        if (splitNow && change.position.x >= size.width * 0.60f) {
                            if (petController.isActive && !petController.isLingering) {
                                petController.startLinger(coroutineScope)
                            }
                            break
                        }

                        val stepPx = change.positionChange().getDistance()
                        val nowMs = change.uptimeMillis

                        if (!petController.isActive || petController.isLingering) {
                            if (nowMs >= petController.cooldownUntilMs && !petController.isLingering) {
                                val windowSum = petController.recordAndSumWindow(nowMs, stepPx)
                                if (windowSum >= triggerDistPx) {
                                    petController.activate()
                                    sustainWindowStartMs = nowMs
                                    sustainAccumPx = 0f
                                    change.consume()
                                }
                            }
                        } else {
                            sustainAccumPx += stepPx
                            if (stepPx > 0f) change.consume()
                            if (nowMs - sustainWindowStartMs >= TouchPetController.SUSTAIN_WINDOW_MS) {
                                if (sustainAccumPx >= sustainDistPx) {
                                    sustainWindowStartMs = nowMs
                                    sustainAccumPx = 0f
                                } else {
                                    petController.startLinger(coroutineScope)
                                    break
                                }
                            }
                        }
                    }
                }
            }
        }
    } else {
        Modifier
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black)
            .then(petModifier),
    ) {
        Canvas(
            modifier = Modifier
                .layout { measurable, constraints ->
                    // Face box width W_f shrinks smoothly from 100% to 60% during split-screen.
                    val split = state.splitProgress.coerceIn(0f, 1f)
                    val faceWidth = (constraints.maxWidth * (1f - 0.40f * split))
                        .roundToInt()
                        .coerceIn(1, constraints.maxWidth.coerceAtLeast(1))
                    val faceHeight = if (constraints.hasBoundedHeight) {
                        constraints.maxHeight
                    } else {
                        constraints.minHeight
                    }
                    val childConstraints = constraints.copy(
                        minWidth = faceWidth,
                        maxWidth = faceWidth,
                        minHeight = faceHeight,
                        maxHeight = faceHeight,
                    )
                    val placeable = measurable.measure(childConstraints)
                    layout(constraints.maxWidth, constraints.maxHeight) {
                        placeable.place(0, 0)
                    }
                }
                .graphicsLayer {
                    // Read frameTick inside the layer scope so burn-in and roll update without recomposition.
                    @Suppress("UNUSED_VARIABLE")
                    val tick = state.frameTick
                    translationX = state.burnInOffsetXDp * this.density
                    translationY = state.burnInOffsetYDp * this.density
                    val maxRoll = if (state.splitProgress > 0.01f) 6f else 8f
                    rotationZ = state.headRollDegrees.coerceIn(-maxRoll, maxRoll)
                    transformOrigin = TransformOrigin(0.5f, 0.46f)
                },
        ) {
            // Read frameTick inside draw scope to subscribe cleanly to 60fps / 30fps animator updates.
            @Suppress("UNUSED_VARIABLE")
            val tick = state.frameTick

            val wf = size.width
            val hf = size.height
            if (wf <= 1f || hf <= 1f) return@Canvas

            // §1 frozen coordinate system: U = min(0.55 * W_f, H_f), w0 = 0.24U, h0 = 0.34U, spacing = 0.38U, cy = 0.46 * H_f.
            val u = min(0.55f * wf, hf)
            val faceCenterX = wf * 0.5f
            val faceCenterY = hf * 0.46f + state.lowBatterySinkHf * hf

            val scale = state.faceScale
            val baseEyeW = 0.24f * u * scale
            val baseEyeH = 0.34f * u * scale
            val halfEyeSpacing = 0.19f * u * scale

            val leftEye = state.leftEye
            val rightEye = state.rightEye

            val leftCx = faceCenterX - halfEyeSpacing + (state.gazeOffsetXU + leftEye.offsetX) * u * scale
            val leftCy = faceCenterY + (state.gazeOffsetYU + leftEye.offsetY + state.breathOffsetYU) * u * scale
            val rightCx = faceCenterX + halfEyeSpacing + (state.gazeOffsetXU + rightEye.offsetX) * u * scale
            val rightCy = faceCenterY + (state.gazeOffsetYU + rightEye.offsetY + state.breathOffsetYU) * u * scale

            // 1. Cached RadialGradient ambient glow behind each eye.
            drawEyeGlow(
                cx = leftCx,
                cy = leftCy,
                eyeW = baseEyeW * leftEye.widthRatio,
                eyeH = baseEyeH * leftEye.heightRatio * state.breathHeightScale,
                eye = leftEye,
                state = state,
                resources = canvasResources,
            )
            drawEyeGlow(
                cx = rightCx,
                cy = rightCy,
                eyeW = baseEyeW * rightEye.widthRatio,
                eyeH = baseEyeH * rightEye.heightRatio * state.breathHeightScale,
                eye = rightEye,
                state = state,
                resources = canvasResources,
            )

            // 2. Vector eyes (multi-EyeShape + crossfade + +P highlight) + pure-black eyelid masks (no saveLayer).
            drawCompleteEye(
                cx = leftCx,
                cy = leftCy,
                baseEyeW = baseEyeW,
                baseEyeH = baseEyeH,
                eye = leftEye,
                isRightEye = false,
                state = state,
                resources = canvasResources,
            )
            drawCompleteEye(
                cx = rightCx,
                cy = rightCy,
                baseEyeW = baseEyeW,
                baseEyeH = baseEyeH,
                eye = rightEye,
                isRightEye = true,
                state = state,
                resources = canvasResources,
            )

            // 3. Vector mouth (Path arc / open O / wavy / voice sync) with shape crossfade.
            val mouthCx = faceCenterX + state.gazeOffsetXU * 0.45f * u * scale
            val mouthCy = faceCenterY + (0.255f + state.gazeOffsetYU * 0.35f + state.breathOffsetYU) * u * scale
            drawMouthWithCrossfade(
                cx = mouthCx,
                cy = mouthCy,
                u = u * scale,
                state = state,
                path = canvasResources.mouthPath,
            )

            // 4. All 24 vector/text overlays (inherits ambient + low-battery luminance & split-screen TOP_RIGHT clamp).
            FaceOverlayRenderer.draw(
                scope = this,
                state = state,
                resources = overlayResources,
                unitU = u,
                faceCenterX = faceCenterX,
                faceCenterY = faceCenterY,
            )

            // 5. Expression-interactive vector props + model-drawn custom vector shapes (60fps).
            val activeProps = dev.mibot.core.behavior.CustomExpressionRegistry.activeVectorProps(
                customExpressionId = face.customExpressionId,
                nowMs = state.nowMs.takeIf { it > 0L } ?: System.currentTimeMillis(),
            )
            val activeShapes = dev.mibot.core.behavior.CustomExpressionRegistry.activeCustomShapes(face.customExpressionId)
            FaceVectorPropsRenderer.draw(
                scope = this,
                props = activeProps,
                customShapes = activeShapes,
                state = state,
                unitU = u,
                faceCenterX = faceCenterX,
                faceCenterY = faceCenterY,
            )
        }
    }
}

// -----------------------------------------------------------------------------
// Eye glow, shapes, highlight, and pure-black eyelid masks (no saveLayer)
// -----------------------------------------------------------------------------

private fun DrawScope.drawEyeGlow(
    cx: Float,
    cy: Float,
    eyeW: Float,
    eyeH: Float,
    eye: EyeRenderState,
    state: FaceRenderState,
    resources: FaceCanvasResources,
) {
    val opennessVis = (eye.blinkOpenness * (1f - eye.upperLidCut * 0.45f)).coerceIn(0f, 1f)
    if (opennessVis <= 0.02f) return

    val lum = state.effectiveEyeBrightness(eye) * opennessVis
    val radius = max(eyeW, eyeH) * 1.18f * state.breathGlowScale
    val brush = resources.glowBrush(state.tintColor, lum, radius)
    translate(left = cx, top = cy) {
        drawCircle(
            brush = brush,
            radius = radius,
            center = Offset.Zero,
            alpha = (state.breathGlowScale * opennessVis).coerceIn(0f, 1f),
        )
    }
}

private fun DrawScope.drawCompleteEye(
    cx: Float,
    cy: Float,
    baseEyeW: Float,
    baseEyeH: Float,
    eye: EyeRenderState,
    isRightEye: Boolean,
    state: FaceRenderState,
    resources: FaceCanvasResources,
) {
    val eyeW = (baseEyeW * eye.widthRatio).coerceAtLeast(4f)
    val eyeH = (baseEyeH * eye.heightRatio * state.breathHeightScale).coerceAtLeast(4f)

    val lum = state.effectiveEyeBrightness(eye)
    val eyeColor = Color(
        red = (state.tintColor.red * lum).coerceIn(0f, 1f),
        green = (state.tintColor.green * lum).coerceIn(0f, 1f),
        blue = (state.tintColor.blue * lum).coerceIn(0f, 1f),
        alpha = 1f,
    )

    // Crossfade between previousShape and currentShape when transitioning across non-oval shapes.
    if (eye.shapeCrossfade < 0.999f && eye.previousShape != eye.currentShape) {
        val prevAlpha = (1f - eye.shapeCrossfade).coerceIn(0f, 1f)
        if (prevAlpha > 0.005f) {
            drawEyeShape(
                shape = eye.previousShape,
                cx = cx,
                cy = cy,
                w = eyeW,
                h = eyeH,
                cornerRadiusRatio = eye.cornerRadius,
                isRightEye = isRightEye,
                color = eyeColor.copy(alpha = prevAlpha),
                elapsedSec = state.elapsedSec,
                primaryPath = resources.eyePath,
                secondaryPath = resources.secondaryEyePath,
            )
        }
        val currAlpha = eye.shapeCrossfade.coerceIn(0f, 1f)
        if (currAlpha > 0.005f) {
            drawEyeShape(
                shape = eye.currentShape,
                cx = cx,
                cy = cy,
                w = eyeW,
                h = eyeH,
                cornerRadiusRatio = eye.cornerRadius,
                isRightEye = isRightEye,
                color = eyeColor.copy(alpha = currAlpha),
                elapsedSec = state.elapsedSec,
                primaryPath = resources.eyePath,
                secondaryPath = resources.secondaryEyePath,
            )
        }
    } else {
        drawEyeShape(
            shape = eye.currentShape,
            cx = cx,
            cy = cy,
            w = eyeW,
            h = eyeH,
            cornerRadiusRatio = eye.cornerRadius,
            isRightEye = isRightEye,
            color = eyeColor,
            elapsedSec = state.elapsedSec,
            primaryPath = resources.eyePath,
            secondaryPath = resources.secondaryEyePath,
        )
    }

    // +P specular highlight dot (drawn before eyelid masks so lids naturally cover it).
    if (eye.highlightAlpha > 0.01f && eye.blinkOpenness > 0.15f) {
        val hlAlpha = (eye.highlightAlpha * 0.92f).coerceIn(0f, 1f)
        val hlColor = Color(
            red = lerp(eyeColor.red, 1f, 0.72f),
            green = lerp(eyeColor.green, 1f, 0.72f),
            blue = lerp(eyeColor.blue, 1f, 0.72f),
            alpha = hlAlpha,
        )
        val mainR = min(eyeW, eyeH) * 0.125f
        val hlX = cx - eyeW * 0.18f
        val hlY = cy - eyeH * 0.21f
        drawCircle(color = hlColor, radius = mainR, center = Offset(hlX, hlY))
        drawCircle(
            color = hlColor.copy(alpha = hlAlpha * 0.65f),
            radius = mainR * 0.45f,
            center = Offset(hlX + mainR * 1.15f, hlY + mainR * 1.05f),
        )
    }

    // Pure-black upper & lower eyelid masks (no saveLayer).
    drawBlackEyelidMasks(
        cx = cx,
        cy = cy,
        eyeW = eyeW,
        eyeH = eyeH,
        eye = eye,
        isRightEye = isRightEye,
        lowerLidPath = resources.lowerLidPath,
    )
}

private fun DrawScope.drawEyeShape(
    shape: EyeShape,
    cx: Float,
    cy: Float,
    w: Float,
    h: Float,
    cornerRadiusRatio: Float,
    isRightEye: Boolean,
    color: Color,
    elapsedSec: Float,
    primaryPath: Path,
    secondaryPath: Path,
) {
    when (shape) {
        EyeShape.OVAL -> {
            val radius = min(w, h) * cornerRadiusRatio.coerceIn(0f, 0.5f)
            drawRoundRect(
                color = color,
                topLeft = Offset(cx - w * 0.5f, cy - h * 0.5f),
                size = Size(w, h),
                cornerRadius = CornerRadius(radius, radius),
            )
        }

        EyeShape.STAR_4 -> {
            val pulse = 0.96f + 0.04f * sin((elapsedSec * 4.5f).toDouble()).toFloat()
            val rx = w * 0.54f * pulse
            val ry = h * 0.54f * pulse
            val ix = rx * 0.28f
            val iy = ry * 0.28f

            primaryPath.reset()
            primaryPath.moveTo(cx, cy - ry)
            primaryPath.cubicTo(cx, cy - iy, cx + ix, cy, cx + rx, cy)
            primaryPath.cubicTo(cx + ix, cy, cx, cy + iy, cx, cy + ry)
            primaryPath.cubicTo(cx, cy + iy, cx - ix, cy, cx - rx, cy)
            primaryPath.cubicTo(cx - ix, cy, cx, cy - iy, cx, cy - ry)
            primaryPath.close()
            drawPath(path = primaryPath, color = color)
        }

        EyeShape.HEART -> {
            val pulse = 0.97f + 0.03f * sin((elapsedSec * 3.8f).toDouble()).toFloat()
            val rx = w * 0.52f * pulse
            val ry = h * 0.48f * pulse

            primaryPath.reset()
            primaryPath.moveTo(cx, cy + ry * 0.92f)
            primaryPath.cubicTo(
                cx - rx * 1.18f, cy + ry * 0.22f,
                cx - rx * 1.12f, cy - ry * 0.96f,
                cx, cy - ry * 0.24f,
            )
            primaryPath.cubicTo(
                cx + rx * 1.12f, cy - ry * 0.96f,
                cx + rx * 1.18f, cy + ry * 0.22f,
                cx, cy + ry * 0.92f,
            )
            primaryPath.close()
            drawPath(path = primaryPath, color = color)
        }

        EyeShape.SPIRAL -> {
            val maxR = min(w, h) * 0.48f
            val strokeW = max(3f, maxR * 0.17f)
            val spinDir = if (isRightEye) -1f else 1f
            val startAngle = elapsedSec * 5.2f * spinDir
            val turns = 2.65f
            val steps = 44

            primaryPath.reset()
            for (i in 0..steps) {
                val t = i.toFloat() / steps.toFloat()
                val angle = startAngle + t * turns * (2.0 * PI).toFloat() * spinDir
                val r = maxR * (0.10f + 0.90f * t)
                val x = cx + cos(angle.toDouble()).toFloat() * r
                val y = cy + sin(angle.toDouble()).toFloat() * r
                if (i == 0) primaryPath.moveTo(x, y) else primaryPath.lineTo(x, y)
            }
            drawPath(
                path = primaryPath,
                color = color,
                style = Stroke(width = strokeW, cap = StrokeCap.Round, join = StrokeJoin.Round),
            )
        }

        EyeShape.CHEVRON_SQUINT -> {
            // Left eye forms '>', right eye forms '<' for expressive inward squint / wink.
            val halfW = w * 0.42f
            val halfH = max(h * 0.36f, w * 0.22f)
            val strokeW = max(4f, min(w, max(h, w * 0.55f)) * 0.20f)
            val tipSign = if (isRightEye) -1f else 1f

            primaryPath.reset()
            primaryPath.moveTo(cx - tipSign * halfW, cy - halfH)
            primaryPath.lineTo(cx + tipSign * halfW * 0.85f, cy)
            primaryPath.lineTo(cx - tipSign * halfW, cy + halfH)
            drawPath(
                path = primaryPath,
                color = color,
                style = Stroke(width = strokeW, cap = StrokeCap.Round, join = StrokeJoin.Round),
            )
        }

        EyeShape.WAVE_HEAT -> {
            val halfW = w * 0.48f
            val bandHalfH = h * 0.26f
            val waveAmp = h * 0.14f
            val strokeW = max(3.5f, min(w, h) * 0.16f)
            val phase = elapsedSec * 6.5f
            val steps = 20

            primaryPath.reset()
            secondaryPath.reset()
            for (i in 0..steps) {
                val t = i.toFloat() / steps.toFloat()
                val x = cx - halfW + t * halfW * 2f
                val env = sin((t * PI).toDouble()).toFloat()
                val dy = sin((t * 3.0 * PI + phase).toDouble()).toFloat() * waveAmp * env
                val yTop = cy - bandHalfH * 0.52f + dy
                val yBot = cy + bandHalfH * 0.52f - dy * 0.6f
                if (i == 0) {
                    primaryPath.moveTo(x, yTop)
                    secondaryPath.moveTo(x, yBot)
                } else {
                    primaryPath.lineTo(x, yTop)
                    secondaryPath.lineTo(x, yBot)
                }
            }
            drawPath(
                path = primaryPath,
                color = color,
                style = Stroke(width = strokeW, cap = StrokeCap.Round, join = StrokeJoin.Round),
            )
            drawPath(
                path = secondaryPath,
                color = color.copy(alpha = color.alpha * 0.72f),
                style = Stroke(width = strokeW * 0.82f, cap = StrokeCap.Round, join = StrokeJoin.Round),
            )
        }

        EyeShape.SCAN_BAR -> {
            val trackH = h.coerceAtLeast(w * 0.16f)
            val r = trackH * 0.5f
            val topLeft = Offset(cx - w * 0.5f, cy - trackH * 0.5f)

            // Dimmer visor track.
            drawRoundRect(
                color = color.copy(alpha = color.alpha * 0.28f),
                topLeft = topLeft,
                size = Size(w, trackH),
                cornerRadius = CornerRadius(r, r),
            )
            // Sweeping bright calibration slug.
            val slugW = w * 0.34f
            val travel = (w - slugW) * 0.5f
            val sweepOffset = sin((elapsedSec * 3.4f).toDouble()).toFloat() * travel
            drawRoundRect(
                color = color,
                topLeft = Offset(cx + sweepOffset - slugW * 0.5f, cy - trackH * 0.5f),
                size = Size(slugW, trackH),
                cornerRadius = CornerRadius(r, r),
            )
        }
    }
}

private fun DrawScope.drawBlackEyelidMasks(
    cx: Float,
    cy: Float,
    eyeW: Float,
    eyeH: Float,
    eye: EyeRenderState,
    isRightEye: Boolean,
    lowerLidPath: Path,
) {
    val closeProgress = (1f - eye.blinkOpenness).coerceIn(0f, 1f)
    val effectiveUpperCut = max(eye.upperLidCut, lerp(eye.upperLidCut, 0.78f, closeProgress))
    val blinkLowerRise = 0.25f * closeProgress

    val topY = cy - eyeH * 0.5f
    val bottomY = cy + eyeH * 0.5f
    val margin = max(eyeW, eyeH) * 0.28f

    // 1. Upper eyelid pure-black mask (tilts symmetrically across left/right eyes).
    if (effectiveUpperCut > 0.002f || abs(eye.upperLidDegrees) > 0.2f) {
        val cutY = topY + eyeH * effectiveUpperCut.coerceIn(0f, 1.05f)
        // Flatten lid tilt toward horizontal as the blink reaches full closure so corners never leak.
        val rawSignedDeg = if (isRightEye) -eye.upperLidDegrees else eye.upperLidDegrees
        val effectiveDeg = rawSignedDeg * (1f - closeProgress * 0.85f)
        val maskW = eyeW * 1.55f + margin * 2f
        val maskH = eyeH * 1.25f + margin

        rotate(degrees = effectiveDeg, pivot = Offset(cx, cutY)) {
            drawRect(
                color = Color.Black,
                topLeft = Offset(cx - maskW * 0.5f, cutY - maskH),
                size = Size(maskW, maskH),
            )
        }
    }

    // 2. Lower eyelid pure-black arch / blink-close mask.
    val arch = eye.lowerLidArch.coerceIn(0f, 0.9f)
    if (arch > 0.002f || blinkLowerRise > 0.002f) {
        val leftX = cx - eyeW * 0.5f - margin
        val rightX = cx + eyeW * 0.5f + margin
        val baseY = bottomY - eyeH * blinkLowerRise
        // Quadratic Bézier midpoint sits at 0.5*(baseY + controlY); 2x arch places curve crest at `bottomY - eyeH * arch`.
        val crestDrop = arch * (1f - closeProgress * 0.70f)
        val controlY = baseY - eyeH * crestDrop * 2.0f

        lowerLidPath.reset()
        lowerLidPath.moveTo(leftX, bottomY + margin)
        lowerLidPath.lineTo(leftX, baseY)
        lowerLidPath.quadraticTo(cx, controlY, rightX, baseY)
        lowerLidPath.lineTo(rightX, bottomY + margin)
        lowerLidPath.close()

        drawPath(path = lowerLidPath, color = Color.Black)
    }
}

// -----------------------------------------------------------------------------
// Vector mouth renderer (NONE, ARC, OPEN_O, WAVY, VOICE_SYNC)
// -----------------------------------------------------------------------------

private fun DrawScope.drawMouthWithCrossfade(
    cx: Float,
    cy: Float,
    u: Float,
    state: FaceRenderState,
    path: Path,
) {
    val mouthW = state.mouthWidthU * u
    if (mouthW <= 2f && state.currentMouthShape == MouthShape.NONE && state.previousMouthShape == MouthShape.NONE) {
        return
    }

    val lum = state.effectiveLuminance.coerceIn(FaceRenderState.MIN_LUMINANCE_FLOOR, 1f)
    val baseColor = Color(
        red = (state.tintColor.red * lum).coerceIn(0f, 1f),
        green = (state.tintColor.green * lum).coerceIn(0f, 1f),
        blue = (state.tintColor.blue * lum).coerceIn(0f, 1f),
        alpha = 1f,
    )

    if (state.mouthCrossfade < 0.999f && state.previousMouthShape != state.currentMouthShape) {
        val prevAlpha = (1f - state.mouthCrossfade).coerceIn(0f, 1f)
        if (prevAlpha > 0.01f && state.previousMouthShape != MouthShape.NONE) {
            drawMouthShape(
                shape = state.previousMouthShape,
                cx = cx,
                cy = cy,
                u = u,
                mouthW = max(mouthW, 0.10f * u),
                curvature = state.mouthCurvatureU * u,
                voiceLevel = state.voiceMouthLevel,
                elapsedSec = state.elapsedSec,
                color = baseColor.copy(alpha = prevAlpha),
                path = path,
            )
        }
        val currAlpha = state.mouthCrossfade.coerceIn(0f, 1f)
        if (currAlpha > 0.01f && state.currentMouthShape != MouthShape.NONE) {
            drawMouthShape(
                shape = state.currentMouthShape,
                cx = cx,
                cy = cy,
                u = u,
                mouthW = max(mouthW, 0.10f * u),
                curvature = state.mouthCurvatureU * u,
                voiceLevel = state.voiceMouthLevel,
                elapsedSec = state.elapsedSec,
                color = baseColor.copy(alpha = currAlpha),
                path = path,
            )
        }
    } else if (state.currentMouthShape != MouthShape.NONE && mouthW > 2f) {
        drawMouthShape(
            shape = state.currentMouthShape,
            cx = cx,
            cy = cy,
            u = u,
            mouthW = mouthW,
            curvature = state.mouthCurvatureU * u,
            voiceLevel = state.voiceMouthLevel,
            elapsedSec = state.elapsedSec,
            color = baseColor,
            path = path,
        )
    }
}

private fun DrawScope.drawMouthShape(
    shape: MouthShape,
    cx: Float,
    cy: Float,
    u: Float,
    mouthW: Float,
    curvature: Float,
    voiceLevel: Float,
    elapsedSec: Float,
    color: Color,
    path: Path,
) {
    val strokeW = max(3f, 0.018f * u)
    val halfW = mouthW * 0.5f

    when (shape) {
        MouthShape.NONE -> Unit

        MouthShape.ARC -> {
            // Positive curvature = smile (center bows downward +Y); negative = downturn (center arches upward -Y).
            val edgeY = cy - curvature * 0.35f
            val controlY = cy + curvature * 1.90f
            path.reset()
            path.moveTo(cx - halfW, edgeY)
            path.quadraticTo(cx, controlY, cx + halfW, edgeY)
            drawPath(
                path = path,
                color = color,
                style = Stroke(width = strokeW, cap = StrokeCap.Round, join = StrokeJoin.Round),
            )
        }

        MouthShape.OPEN_O -> {
            val ow = mouthW * 0.56f
            val oh = mouthW * 0.68f
            val topLeft = Offset(cx - ow * 0.5f, cy - oh * 0.5f)
            drawOval(
                color = color.copy(alpha = color.alpha * 0.18f),
                topLeft = topLeft,
                size = Size(ow, oh),
            )
            drawOval(
                color = color,
                topLeft = topLeft,
                size = Size(ow, oh),
                style = Stroke(width = strokeW),
            )
        }

        MouthShape.WAVY -> {
            val amp = max(0.014f * u, mouthW * 0.11f)
            val phase = elapsedSec * 5.2f
            val steps = 18
            path.reset()
            for (i in 0..steps) {
                val t = i.toFloat() / steps.toFloat()
                val x = cx - halfW + t * mouthW
                val env = sin((t * PI).toDouble()).toFloat()
                val y = cy + sin((t * 4.0 * PI + phase).toDouble()).toFloat() * amp * env
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            drawPath(
                path = path,
                color = color,
                style = Stroke(width = strokeW, cap = StrokeCap.Round, join = StrokeJoin.Round),
            )
        }

        MouthShape.VOICE_SYNC -> {
            val level = voiceLevel.coerceIn(0f, 1f)
            val dynW = mouthW * (0.86f + 0.24f * level)
            val dynH = (0.014f + 0.062f * level) * u
            val corner = min(dynW, dynH) * 0.5f
            val topLeft = Offset(cx - dynW * 0.5f, cy - dynH * 0.5f)

            drawRoundRect(
                color = color.copy(alpha = color.alpha * (0.14f + 0.16f * level)),
                topLeft = topLeft,
                size = Size(dynW, dynH),
                cornerRadius = CornerRadius(corner, corner),
            )
            drawRoundRect(
                color = color,
                topLeft = topLeft,
                size = Size(dynW, dynH),
                cornerRadius = CornerRadius(corner, corner),
                style = Stroke(width = strokeW),
            )
        }
    }
}

private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t.coerceIn(0f, 1f)
