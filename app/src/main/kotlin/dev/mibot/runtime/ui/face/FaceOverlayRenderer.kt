package dev.mibot.runtime.ui.face

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Density
import dev.mibot.core.state.FaceOverlayState
import dev.mibot.core.state.OverlayAnchor
import dev.mibot.core.state.OverlayType
import dev.mibot.core.state.SymbolAnimation
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Reusable zero-GC drawing resources for [FaceOverlayRenderer].
 * Holds a [TextMeasurer] with a fast single-slot + bounded cache for [OverlayType.SHORT_TEXT]
 * and pre-allocated [Path] objects so the 60fps draw pass creates no heap garbage.
 */
@Stable
class FaceOverlayResources internal constructor(
    private val textMeasurer: TextMeasurer,
) {
    internal val primaryPath: Path = Path()
    internal val secondaryPath: Path = Path()

    private var lastText: String = ""
    private var lastFontSizeBucketPx: Int = -1
    private var lastLayout: TextLayoutResult? = null
    private val cache: HashMap<String, TextLayoutResult> = HashMap(8)

    internal fun measureShortText(
        text: String,
        fontSizePx: Float,
        density: Density,
    ): TextLayoutResult {
        val bucketPx = ((fontSizePx.coerceIn(14f, 160f) + 2f) / 4f).toInt() * 4
        val cachedFast = lastLayout
        if (cachedFast != null && bucketPx == lastFontSizeBucketPx && text == lastText) {
            return cachedFast
        }

        val key = "$text@$bucketPx"
        cache[key]?.let { hit ->
            lastText = text
            lastFontSizeBucketPx = bucketPx
            lastLayout = hit
            return hit
        }

        if (cache.size >= MAX_TEXT_CACHE_ENTRIES) {
            cache.clear()
        }
        val measured = with(density) {
            textMeasurer.measure(
                text = text,
                style = TextStyle(
                    fontSize = bucketPx.toFloat().toSp(),
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = (bucketPx * 0.02f).toSp(),
                ),
                maxLines = 1,
                softWrap = false,
            )
        }
        cache[key] = measured
        lastText = text
        lastFontSizeBucketPx = bucketPx
        lastLayout = measured
        return measured
    }

    private companion object {
        const val MAX_TEXT_CACHE_ENTRIES = 16
    }
}

@Composable
fun rememberFaceOverlayResources(): FaceOverlayResources {
    val textMeasurer = rememberTextMeasurer(cacheSize = 16)
    return remember(textMeasurer) { FaceOverlayResources(textMeasurer) }
}

/**
 * Pure [DrawScope] vector renderer for all 24 [OverlayType] values.
 *
 * - Strictly data-driven: inspects only [FaceOverlayState] and [FaceRenderState], never expression enums.
 * - Inherits both ambient-light and low-battery luminance via [FaceRenderState.effectiveLuminance].
 * - Pulls [OverlayAnchor.TOP_RIGHT] inward to `x <= 0.86 * W_f` when split-screen is active.
 */
object FaceOverlayRenderer {

    private const val TWO_PI: Float = (2.0 * PI).toFloat()

    fun draw(
        scope: DrawScope,
        state: FaceRenderState,
        resources: FaceOverlayResources,
        unitU: Float,
        faceCenterX: Float,
        faceCenterY: Float,
    ) {
        val overlay = state.overlay
        if (overlay.type == OverlayType.NONE || unitU <= 1f) return

        val envelopeAlpha = computeEnvelopeAlpha(overlay, state.nowMs, state.overlayPeriodMs, state.elapsedSec)
        if (envelopeAlpha <= 0.004f) return

        // Scale emitted RGB by effectiveLuminance (ambient * lowBattery, floored at 0.18) so overlapping
        // strokes keep uniform brightness on pure black OLED while respecting dimming.
        val lum = state.effectiveLuminance.coerceIn(FaceRenderState.MIN_LUMINANCE_FLOOR, 1f)
        val dimmedTint = Color(
            red = (state.tintColor.red * lum).coerceIn(0f, 1f),
            green = (state.tintColor.green * lum).coerceIn(0f, 1f),
            blue = (state.tintColor.blue * lum).coerceIn(0f, 1f),
            alpha = 1f,
        )

        val w = scope.size.width
        val h = scope.size.height
        val split = state.splitProgress.coerceIn(0f, 1f)
        val anchor = resolveAnchor(
            anchor = overlay.anchor,
            w = w,
            h = h,
            unitU = unitU,
            faceCenterX = faceCenterX,
            faceCenterY = faceCenterY,
            splitProgress = split,
        )
        val ageSec = ((state.nowMs - overlay.startedAtMs).coerceAtLeast(0L)) / 1000f
        val periodSec = if (state.overlayPeriodMs > 0L) state.overlayPeriodMs / 1000f else 2.4f

        with(scope) {
            when (overlay.type) {
                OverlayType.NONE -> Unit
                OverlayType.SPINNER -> drawSpinner(anchor, unitU, dimmedTint, envelopeAlpha, ageSec, periodSec)
                OverlayType.QUESTION_MARK -> drawQuestionMark(anchor, unitU, dimmedTint, envelopeAlpha, ageSec, resources.primaryPath)
                OverlayType.EXCLAMATION -> drawExclamation(anchor, unitU, dimmedTint, envelopeAlpha, ageSec, overlay.text)
                OverlayType.LIGHTBULB -> drawLightbulb(anchor, unitU, dimmedTint, envelopeAlpha, ageSec, resources.primaryPath)
                OverlayType.ELLIPSIS -> drawEllipsis(anchor, unitU, dimmedTint, envelopeAlpha, state.elapsedSec, overlay.text)
                OverlayType.ZZZ -> drawZzz(anchor, unitU, dimmedTint, envelopeAlpha, state.elapsedSec, periodSec, overlay.text, resources.primaryPath)
                OverlayType.HEART_FLOAT -> drawHeartFloat(anchor, unitU, dimmedTint, envelopeAlpha, state.elapsedSec, resources.primaryPath)
                OverlayType.SPARKLE -> drawSingleSparkle(anchor, unitU, dimmedTint, envelopeAlpha, state.elapsedSec, resources.primaryPath)
                OverlayType.SPARKLE_TRIO -> drawSparkleTrio(anchor, unitU, dimmedTint, envelopeAlpha, state.elapsedSec, resources.primaryPath)
                OverlayType.SPARKLE_ORBIT -> drawSparkleOrbit(anchor, overlay.anchor, unitU, dimmedTint, envelopeAlpha, state.elapsedSec, resources.primaryPath)
                OverlayType.SPARKLE_PLUS -> drawSparklePlus(anchor, unitU, dimmedTint, envelopeAlpha, state.elapsedSec, resources.primaryPath)
                OverlayType.SWEAT_DROP -> drawSweatDrop(anchor, unitU, dimmedTint, envelopeAlpha, state.elapsedSec, resources.primaryPath)
                OverlayType.RADAR_ARC -> drawRadarArc(anchor, unitU, dimmedTint, envelopeAlpha, state.elapsedSec)
                OverlayType.RADAR_RING -> drawRadarRing(anchor, unitU, dimmedTint, envelopeAlpha, state.elapsedSec)
                OverlayType.SYNC_ARCS -> drawSyncArcs(anchor, unitU, dimmedTint, envelopeAlpha, state.elapsedSec, resources.primaryPath)
                OverlayType.VOICE_WAVE_ARC -> drawVoiceWaveArc(anchor, unitU, dimmedTint, envelopeAlpha, state.elapsedSec, state.voiceMouthLevel)
                OverlayType.NOISE_WAVE -> drawNoiseWave(anchor, unitU, dimmedTint, envelopeAlpha, state.elapsedSec, resources.primaryPath)
                OverlayType.VIEWFINDER_CORNERS -> drawViewfinderCorners(anchor, overlay.anchor, unitU, dimmedTint, envelopeAlpha, ageSec)
                OverlayType.SUN_FLARE -> drawSunFlare(anchor, unitU, dimmedTint, envelopeAlpha, state.elapsedSec)
                OverlayType.CHECK_MARK -> drawCheckMark(anchor, unitU, dimmedTint, envelopeAlpha, ageSec, resources.primaryPath)
                OverlayType.CHEVRON_FLOW -> drawChevronFlow(anchor, unitU, dimmedTint, envelopeAlpha, state.elapsedSec, resources.primaryPath)
                OverlayType.WARM_MOTES -> drawWarmMotes(anchor, unitU, dimmedTint, envelopeAlpha, state.elapsedSec)
                OverlayType.SHORT_TEXT -> drawShortText(
                    anchor = anchor,
                    overlay = overlay,
                    unitU = unitU,
                    w = w,
                    splitProgress = split,
                    tint = dimmedTint,
                    alpha = envelopeAlpha,
                    resources = resources,
                )
            }
        }
    }

    private fun computeEnvelopeAlpha(
        overlay: FaceOverlayState,
        nowMs: Long,
        periodMs: Long,
        elapsedSec: Float,
    ): Float {
        val ageMs = nowMs - overlay.startedAtMs
        if (ageMs < 0L) return 0f

        val fadeIn = (ageMs / 160f).coerceIn(0f, 1f)
        val envelope = if (overlay.durationMs > 0L) {
            if (ageMs >= overlay.durationMs) return 0f
            val fadeOut = ((overlay.durationMs - ageMs) / 260f).coerceIn(0f, 1f)
            min(fadeIn, fadeOut)
        } else {
            fadeIn
        }

        val breatheMod = if (overlay.animation == SymbolAnimation.BREATHE) {
            val periodSec = if (periodMs > 0L) periodMs / 1000f else 2.2f
            0.78f + 0.22f * (0.5f + 0.5f * sin((elapsedSec * TWO_PI / periodSec).toDouble()).toFloat())
        } else {
            1f
        }

        val baseIntensity = overlay.intensity.toFloat().coerceIn(0f, 1f)
        return (envelope * baseIntensity * breatheMod).coerceIn(0f, 1f)
    }

    private fun resolveAnchor(
        anchor: OverlayAnchor,
        w: Float,
        h: Float,
        unitU: Float,
        faceCenterX: Float,
        faceCenterY: Float,
        splitProgress: Float,
    ): Offset = when (anchor) {
        OverlayAnchor.TOP_RIGHT -> {
            // §1 & §3: pull TOP_RIGHT inward to x <= 0.86 * W_f in split-screen mode.
            val maxRightX = lerp(w * 0.90f, w * 0.86f, splitProgress)
            val safeCenterLimit = maxRightX - 0.055f * unitU * splitProgress
            val preferredX = faceCenterX + 0.42f * unitU
            val x = min(preferredX, min(maxRightX, max(faceCenterX + 0.20f * unitU, safeCenterLimit)))
                .coerceAtMost(maxRightX)
            val y = (faceCenterY - 0.28f * unitU).coerceIn(0.14f * h, 0.42f * h)
            Offset(x, y)
        }
        OverlayAnchor.TOP_LEFT -> {
            val x = max(faceCenterX - 0.42f * unitU, w * 0.12f)
            val y = (faceCenterY - 0.28f * unitU).coerceIn(0.14f * h, 0.42f * h)
            Offset(x, y)
        }
        OverlayAnchor.TOP_CENTER -> {
            val y = (faceCenterY - 0.31f * unitU).coerceIn(0.11f * h, 0.36f * h)
            Offset(faceCenterX, y)
        }
        OverlayAnchor.BOTTOM_CENTER -> {
            val y = (faceCenterY + 0.32f * unitU).coerceIn(0.62f * h, 0.88f * h)
            Offset(faceCenterX, y)
        }
        OverlayAnchor.AROUND_EYES -> {
            Offset(faceCenterX, faceCenterY)
        }
    }

    // -------------------------------------------------------------------------
    // Individual vector overlay drawers (pure DrawScope, zero allocations)
    // -------------------------------------------------------------------------

    private fun DrawScope.drawSpinner(
        center: Offset,
        u: Float,
        tint: Color,
        alpha: Float,
        ageSec: Float,
        periodSec: Float,
    ) {
        val r = 0.068f * u
        val strokeW = max(2.5f, 0.015f * u)
        val effectivePeriod = periodSec.coerceAtLeast(0.8f)
        val startAngle = ((ageSec / effectivePeriod) * 360f) % 360f
        val topLeft = Offset(center.x - r, center.y - r)
        val arcSize = Size(r * 2f, r * 2f)

        drawCircle(
            color = tint.copy(alpha = alpha * 0.20f),
            radius = r,
            center = center,
            style = Stroke(width = strokeW),
        )
        drawArc(
            color = tint.copy(alpha = alpha),
            startAngle = startAngle - 90f,
            sweepAngle = 250f,
            useCenter = false,
            topLeft = topLeft,
            size = arcSize,
            style = Stroke(width = strokeW, cap = StrokeCap.Round),
        )
    }

    private fun DrawScope.drawQuestionMark(
        center: Offset,
        u: Float,
        tint: Color,
        alpha: Float,
        ageSec: Float,
        path: Path,
    ) {
        val s = 0.085f * u
        val bobY = sin((ageSec * 3.2f).toDouble()).toFloat() * 0.008f * u
        val cy = center.y + bobY
        val strokeW = max(2.8f, 0.017f * u)

        path.reset()
        path.moveTo(center.x - s * 0.42f, cy - s * 0.44f)
        path.cubicTo(
            center.x - s * 0.40f, cy - s * 0.96f,
            center.x + s * 0.56f, cy - s * 0.96f,
            center.x + s * 0.48f, cy - s * 0.34f,
        )
        path.cubicTo(
            center.x + s * 0.42f, cy + s * 0.04f,
            center.x, cy - s * 0.02f,
            center.x, cy + s * 0.30f,
        )

        drawPath(
            path = path,
            color = tint.copy(alpha = alpha),
            style = Stroke(width = strokeW, cap = StrokeCap.Round, join = StrokeJoin.Round),
        )
        drawCircle(
            color = tint.copy(alpha = alpha),
            radius = strokeW * 0.62f,
            center = Offset(center.x, cy + s * 0.68f),
        )
    }

    private fun DrawScope.drawExclamation(
        center: Offset,
        u: Float,
        tint: Color,
        alpha: Float,
        ageSec: Float,
        text: String,
    ) {
        val isDouble = text.count { it == '!' } >= 2
        val popScale = if (ageSec < 0.16f) 0.78f + 0.22f * smoothstep(ageSec / 0.16f) else 1f
        val h = 0.135f * u * popScale
        val strokeW = max(3f, 0.020f * u * popScale)
        val color = tint.copy(alpha = alpha)

        fun drawOne(x: Float) {
            drawLine(
                color = color,
                start = Offset(x, center.y - h * 0.52f),
                end = Offset(x, center.y + h * 0.14f),
                strokeWidth = strokeW,
                cap = StrokeCap.Round,
            )
            drawCircle(
                color = color,
                radius = strokeW * 0.58f,
                center = Offset(x, center.y + h * 0.46f),
            )
        }

        if (isDouble) {
            val dx = 0.036f * u
            drawOne(center.x - dx)
            drawOne(center.x + dx)
        } else {
            drawOne(center.x)
        }
    }

    private fun DrawScope.drawLightbulb(
        center: Offset,
        u: Float,
        tint: Color,
        alpha: Float,
        ageSec: Float,
        path: Path,
    ) {
        val r = 0.056f * u
        val strokeW = max(2.4f, 0.014f * u)
        val bulbCenterY = center.y - 0.012f * u
        val color = tint.copy(alpha = alpha)

        // Bulb outline + tapered neck.
        path.reset()
        path.moveTo(center.x - r * 0.48f, bulbCenterY + r * 0.85f)
        path.cubicTo(
            center.x - r * 1.15f, bulbCenterY + r * 0.35f,
            center.x - r * 1.05f, bulbCenterY - r * 1.05f,
            center.x, bulbCenterY - r * 1.05f,
        )
        path.cubicTo(
            center.x + r * 1.05f, bulbCenterY - r * 1.05f,
            center.x + r * 1.15f, bulbCenterY + r * 0.35f,
            center.x + r * 0.48f, bulbCenterY + r * 0.85f,
        )
        drawPath(
            path = path,
            color = color,
            style = Stroke(width = strokeW, cap = StrokeCap.Round, join = StrokeJoin.Round),
        )

        // Screw base lines.
        val baseY1 = bulbCenterY + r * 1.10f
        val baseY2 = bulbCenterY + r * 1.38f
        drawLine(
            color = color,
            start = Offset(center.x - r * 0.42f, baseY1),
            end = Offset(center.x + r * 0.42f, baseY1),
            strokeWidth = strokeW,
            cap = StrokeCap.Round,
        )
        drawLine(
            color = tint.copy(alpha = alpha * 0.80f),
            start = Offset(center.x - r * 0.28f, baseY2),
            end = Offset(center.x + r * 0.28f, baseY2),
            strokeWidth = strokeW * 0.9f,
            cap = StrokeCap.Round,
        )

        // 5 pulsing light rays around top dome.
        val pulse = 0.72f + 0.28f * sin((ageSec * 8f).toDouble()).toFloat()
        val rayColor = tint.copy(alpha = alpha * pulse)
        val innerR = r * 1.35f
        val outerR = r * (1.72f + 0.16f * pulse)
        for (i in -2..2) {
            val angleRad = (-90.0 + i * 38.0) * PI / 180.0
            val cs = cos(angleRad).toFloat()
            val sn = sin(angleRad).toFloat()
            drawLine(
                color = rayColor,
                start = Offset(center.x + cs * innerR, bulbCenterY + sn * innerR),
                end = Offset(center.x + cs * outerR, bulbCenterY + sn * outerR),
                strokeWidth = strokeW * 0.82f,
                cap = StrokeCap.Round,
            )
        }
    }

    private fun DrawScope.drawEllipsis(
        center: Offset,
        u: Float,
        tint: Color,
        alpha: Float,
        elapsedSec: Float,
        text: String,
    ) {
        val count = if (text.length >= 2) 4 else 3
        val dotR = 0.015f * u
        val spacing = 0.046f * u
        val startX = center.x - spacing * (count - 1) * 0.5f

        for (i in 0 until count) {
            val phase = elapsedSec * 3.6f - i * 0.65f
            val wave = 0.5f + 0.5f * sin(phase.toDouble()).toFloat()
            val dotAlpha = alpha * (0.40f + 0.60f * wave)
            val dy = -0.012f * u * wave
            drawCircle(
                color = tint.copy(alpha = dotAlpha),
                radius = dotR * (0.88f + 0.18f * wave),
                center = Offset(startX + i * spacing, center.y + dy),
            )
        }
    }

    private fun DrawScope.drawZzz(
        center: Offset,
        u: Float,
        tint: Color,
        alpha: Float,
        elapsedSec: Float,
        periodSec: Float,
        text: String,
        path: Path,
    ) {
        val count = if (text.equals("z", ignoreCase = true)) 1 else 3
        val loopPeriod = periodSec.coerceAtLeast(1.8f)

        for (i in 0 until count) {
            val phase = ((elapsedSec / loopPeriod) + i.toFloat() / count.toFloat()) % 1f
            val fade = sin((phase * PI).toDouble()).toFloat().coerceIn(0f, 1f)
            val zAlpha = alpha * fade
            if (zAlpha <= 0.01f) continue

            val size = (0.032f + 0.030f * phase) * u
            val x = center.x + (phase - 0.35f) * 0.08f * u + sin((phase * TWO_PI).toDouble()).toFloat() * 0.012f * u
            val y = center.y + (0.45f - phase) * 0.14f * u
            val strokeW = max(2f, 0.011f * u * (0.75f + 0.45f * phase))

            path.reset()
            path.moveTo(x - size * 0.5f, y - size * 0.5f)
            path.lineTo(x + size * 0.5f, y - size * 0.5f)
            path.lineTo(x - size * 0.5f, y + size * 0.5f)
            path.lineTo(x + size * 0.5f, y + size * 0.5f)
            drawPath(
                path = path,
                color = tint.copy(alpha = zAlpha),
                style = Stroke(width = strokeW, cap = StrokeCap.Round, join = StrokeJoin.Round),
            )
        }
    }

    private fun DrawScope.drawHeartFloat(
        center: Offset,
        u: Float,
        tint: Color,
        alpha: Float,
        elapsedSec: Float,
        path: Path,
    ) {
        val loopPeriod = 2.4f
        for (i in 0 until 3) {
            val phase = ((elapsedSec / loopPeriod) + i / 3f) % 1f
            val fade = sin((phase * PI).toDouble()).toFloat().coerceIn(0f, 1f)
            val heartAlpha = alpha * fade
            if (heartAlpha <= 0.01f) continue

            val swayX = sin((phase * TWO_PI + i * 2.1f).toDouble()).toFloat() * 0.024f * u
            val baseOffsetX = (i - 1) * 0.030f * u
            val x = center.x + baseOffsetX + swayX
            val y = center.y + (0.40f - phase) * 0.16f * u
            val r = (0.026f + 0.016f * sin((phase * PI).toDouble()).toFloat()) * u

            buildHeartPath(path, x, y, r)
            drawPath(path = path, color = tint.copy(alpha = heartAlpha))
        }
    }

    private fun DrawScope.drawSingleSparkle(
        center: Offset,
        u: Float,
        tint: Color,
        alpha: Float,
        elapsedSec: Float,
        path: Path,
    ) {
        val pulse = 0.82f + 0.18f * sin((elapsedSec * 5.2f).toDouble()).toFloat()
        val r = 0.064f * u * pulse
        buildFourPointStarPath(path, center.x, center.y, r, r * 0.24f)
        drawPath(path = path, color = tint.copy(alpha = alpha * (0.85f + 0.15f * pulse)))
    }

    private fun DrawScope.drawSparkleTrio(
        center: Offset,
        u: Float,
        tint: Color,
        alpha: Float,
        elapsedSec: Float,
        path: Path,
    ) {
        // Primary sparkle + two staggered smaller satellites.
        val p0 = 0.80f + 0.20f * sin((elapsedSec * 5.0f).toDouble()).toFloat()
        val p1 = 0.72f + 0.28f * sin((elapsedSec * 5.0f + 2.1f).toDouble()).toFloat()
        val p2 = 0.72f + 0.28f * sin((elapsedSec * 5.0f + 4.2f).toDouble()).toFloat()

        val r0 = 0.056f * u * p0
        buildFourPointStarPath(path, center.x - 0.015f * u, center.y + 0.008f * u, r0, r0 * 0.24f)
        drawPath(path = path, color = tint.copy(alpha = alpha * p0))

        val r1 = 0.036f * u * p1
        buildFourPointStarPath(path, center.x + 0.052f * u, center.y - 0.044f * u, r1, r1 * 0.25f)
        drawPath(path = path, color = tint.copy(alpha = alpha * p1))

        val r2 = 0.028f * u * p2
        buildFourPointStarPath(path, center.x + 0.046f * u, center.y + 0.046f * u, r2, r2 * 0.25f)
        drawPath(path = path, color = tint.copy(alpha = alpha * p2))
    }

    private fun DrawScope.drawSparkleOrbit(
        center: Offset,
        anchor: OverlayAnchor,
        u: Float,
        tint: Color,
        alpha: Float,
        elapsedSec: Float,
        path: Path,
    ) {
        val rx = if (anchor == OverlayAnchor.AROUND_EYES) 0.37f * u else 0.095f * u
        val ry = if (anchor == OverlayAnchor.AROUND_EYES) 0.14f * u else 0.045f * u
        val orbitY = if (anchor == OverlayAnchor.AROUND_EYES) center.y - 0.20f * u else center.y
        val strokeW = max(1.8f, 0.008f * u)

        drawOval(
            color = tint.copy(alpha = alpha * 0.24f),
            topLeft = Offset(center.x - rx, orbitY - ry),
            size = Size(rx * 2f, ry * 2f),
            style = Stroke(width = strokeW),
        )

        val starCount = 3
        for (i in 0 until starCount) {
            val angle = elapsedSec * 2.8f + i * (TWO_PI / starCount)
            val sx = center.x + cos(angle.toDouble()).toFloat() * rx
            val sy = orbitY + sin(angle.toDouble()).toFloat() * ry
            val depth = 0.72f + 0.28f * sin(angle.toDouble()).toFloat()
            val starR = (if (anchor == OverlayAnchor.AROUND_EYES) 0.034f else 0.024f) * u * depth
            buildFourPointStarPath(path, sx, sy, starR, starR * 0.25f)
            drawPath(path = path, color = tint.copy(alpha = alpha * depth))
        }
    }

    private fun DrawScope.drawSparklePlus(
        center: Offset,
        u: Float,
        tint: Color,
        alpha: Float,
        elapsedSec: Float,
        path: Path,
    ) {
        val pulse = 0.85f + 0.15f * sin((elapsedSec * 4.5f).toDouble()).toFloat()
        val starR = 0.052f * u * pulse
        buildFourPointStarPath(path, center.x - 0.028f * u, center.y + 0.006f * u, starR, starR * 0.24f)
        drawPath(path = path, color = tint.copy(alpha = alpha * pulse))

        val px = center.x + 0.048f * u
        val py = center.y - 0.036f * u
        val arm = 0.028f * u
        val strokeW = max(2.2f, 0.013f * u)
        val plusColor = tint.copy(alpha = alpha)
        drawLine(plusColor, Offset(px - arm, py), Offset(px + arm, py), strokeWidth = strokeW, cap = StrokeCap.Round)
        drawLine(plusColor, Offset(px, py - arm), Offset(px, py + arm), strokeWidth = strokeW, cap = StrokeCap.Round)
    }

    private fun DrawScope.drawSweatDrop(
        center: Offset,
        u: Float,
        tint: Color,
        alpha: Float,
        elapsedSec: Float,
        path: Path,
    ) {
        val phase = (elapsedSec / 1.8f) % 1f
        val dropY = center.y + (phase - 0.35f) * 0.055f * u
        val dropAlpha = alpha * (if (phase > 0.80f) (1f - phase) / 0.20f else 1f)
        val r = 0.044f * u

        path.reset()
        path.moveTo(center.x, dropY - r * 1.45f)
        path.cubicTo(
            center.x + r * 0.92f, dropY - r * 0.25f,
            center.x + r * 1.08f, dropY + r * 0.95f,
            center.x, dropY + r * 1.05f,
        )
        path.cubicTo(
            center.x - r * 1.08f, dropY + r * 0.95f,
            center.x - r * 0.92f, dropY - r * 0.25f,
            center.x, dropY - r * 1.45f,
        )
        path.close()

        val strokeW = max(2.2f, 0.013f * u)
        drawPath(path = path, color = tint.copy(alpha = dropAlpha * 0.28f))
        drawPath(
            path = path,
            color = tint.copy(alpha = dropAlpha),
            style = Stroke(width = strokeW, cap = StrokeCap.Round, join = StrokeJoin.Round),
        )
        // Small inner specular highlight.
        drawArc(
            color = tint.copy(alpha = dropAlpha * 0.85f),
            startAngle = 118f,
            sweepAngle = 52f,
            useCenter = false,
            topLeft = Offset(center.x - r * 0.56f, dropY - r * 0.12f),
            size = Size(r * 1.12f, r * 0.92f),
            style = Stroke(width = strokeW * 0.65f, cap = StrokeCap.Round),
        )
    }

    private fun DrawScope.drawRadarArc(
        center: Offset,
        u: Float,
        tint: Color,
        alpha: Float,
        elapsedSec: Float,
    ) {
        val sweepOffset = sin((elapsedSec * 2.2f).toDouble()).toFloat() * 18f
        val strokeW = max(2.2f, 0.013f * u)
        for (i in 0 until 3) {
            val phase = ((elapsedSec * 1.15f) - i * 0.28f) % 1f
            val normalized = if (phase < 0f) phase + 1f else phase
            val waveAlpha = alpha * (0.28f + 0.72f * sin((normalized * PI).toDouble()).toFloat())
            val r = (0.036f + i * 0.032f) * u
            drawArc(
                color = tint.copy(alpha = waveAlpha),
                startAngle = -55f + sweepOffset,
                sweepAngle = 110f,
                useCenter = false,
                topLeft = Offset(center.x - r, center.y - r),
                size = Size(r * 2f, r * 2f),
                style = Stroke(width = strokeW, cap = StrokeCap.Round),
            )
        }
    }

    private fun DrawScope.drawRadarRing(
        center: Offset,
        u: Float,
        tint: Color,
        alpha: Float,
        elapsedSec: Float,
    ) {
        val strokeW = max(2.0f, 0.012f * u)
        drawCircle(
            color = tint.copy(alpha = alpha * 0.85f),
            radius = 0.014f * u,
            center = center,
        )
        for (i in 0 until 2) {
            val phase = ((elapsedSec * 0.85f) + i * 0.5f) % 1f
            val r = (0.022f + 0.075f * phase) * u
            val ringAlpha = alpha * (1f - phase)
            drawCircle(
                color = tint.copy(alpha = ringAlpha),
                radius = r,
                center = center,
                style = Stroke(width = strokeW * (1.1f - 0.4f * phase)),
            )
        }
    }

    private fun DrawScope.drawSyncArcs(
        center: Offset,
        u: Float,
        tint: Color,
        alpha: Float,
        elapsedSec: Float,
        path: Path,
    ) {
        val r = 0.064f * u
        val strokeW = max(2.4f, 0.014f * u)
        val color = tint.copy(alpha = alpha)
        val angleDeg = (elapsedSec * 145f) % 360f

        rotate(degrees = angleDeg, pivot = center) {
            val topLeft = Offset(center.x - r, center.y - r)
            val arcSize = Size(r * 2f, r * 2f)
            drawArc(
                color = color,
                startAngle = -150f,
                sweepAngle = 125f,
                useCenter = false,
                topLeft = topLeft,
                size = arcSize,
                style = Stroke(width = strokeW, cap = StrokeCap.Round),
            )
            drawArc(
                color = color,
                startAngle = 30f,
                sweepAngle = 125f,
                useCenter = false,
                topLeft = topLeft,
                size = arcSize,
                style = Stroke(width = strokeW, cap = StrokeCap.Round),
            )
            // Two small arrowheads at arc ends (-25° and 155°).
            val headSize = 0.024f * u
            drawArcArrowhead(path, center, r, -25f, headSize, color)
            drawArcArrowhead(path, center, r, 155f, headSize, color)
        }
    }

    private fun DrawScope.drawArcArrowhead(
        path: Path,
        center: Offset,
        radius: Float,
        angleDeg: Float,
        headSize: Float,
        color: Color,
    ) {
        val rad = angleDeg * PI / 180.0
        val tipX = center.x + (cos(rad) * radius).toFloat()
        val tipY = center.y + (sin(rad) * radius).toFloat()
        // Tangent points along clockwise rotation (+90° from radial).
        val tx = -sin(rad).toFloat()
        val ty = cos(rad).toFloat()
        val rx = cos(rad).toFloat()
        val ry = sin(rad).toFloat()

        path.reset()
        path.moveTo(tipX + tx * headSize * 0.45f, tipY + ty * headSize * 0.45f)
        path.lineTo(tipX - tx * headSize * 0.55f + rx * headSize * 0.50f, tipY - ty * headSize * 0.55f + ry * headSize * 0.50f)
        path.lineTo(tipX - tx * headSize * 0.55f - rx * headSize * 0.50f, tipY - ty * headSize * 0.55f - ry * headSize * 0.50f)
        path.close()
        drawPath(path = path, color = color)
    }

    private fun DrawScope.drawVoiceWaveArc(
        center: Offset,
        u: Float,
        tint: Color,
        alpha: Float,
        elapsedSec: Float,
        voiceLevel: Float,
    ) {
        val barCount = 7
        val spacing = 0.032f * u
        val startX = center.x - spacing * (barCount - 1) * 0.5f
        val strokeW = max(2.6f, 0.013f * u)
        val energy = max(0.32f, voiceLevel.coerceIn(0f, 1f))

        for (i in 0 until barCount) {
            val norm = (i - (barCount - 1) * 0.5f) / ((barCount - 1) * 0.5f) // -1..1
            val archEnvelope = 1f - 0.55f * norm * norm
            val wave = 0.50f + 0.50f * sin((elapsedSec * 9.0f + i * 0.85f).toDouble()).toFloat()
            val halfH = (0.012f + 0.034f * energy * archEnvelope * wave) * u
            val arcLiftY = 0.018f * u * norm * norm
            val x = startX + i * spacing
            val y = center.y + arcLiftY
            drawLine(
                color = tint.copy(alpha = alpha * (0.55f + 0.45f * archEnvelope)),
                start = Offset(x, y - halfH),
                end = Offset(x, y + halfH),
                strokeWidth = strokeW,
                cap = StrokeCap.Round,
            )
        }
    }

    private fun DrawScope.drawNoiseWave(
        center: Offset,
        u: Float,
        tint: Color,
        alpha: Float,
        elapsedSec: Float,
        path: Path,
    ) {
        val halfW = 0.088f * u
        val amp = 0.034f * u
        val segments = 16
        val strokeW = max(2.2f, 0.012f * u)

        path.reset()
        for (i in 0..segments) {
            val t = i.toFloat() / segments.toFloat()
            val x = center.x - halfW + t * halfW * 2f
            val env = sin((t * PI).toDouble()).toFloat()
            val jitter = sin((t * 22.0 + elapsedSec * 17.0)).toFloat() * 0.65f +
                sin((t * 41.0 - elapsedSec * 29.0)).toFloat() * 0.35f
            val y = center.y + jitter * amp * env
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        drawPath(
            path = path,
            color = tint.copy(alpha = alpha),
            style = Stroke(width = strokeW, cap = StrokeCap.Round, join = StrokeJoin.Round),
        )
    }

    private fun DrawScope.drawViewfinderCorners(
        center: Offset,
        anchor: OverlayAnchor,
        u: Float,
        tint: Color,
        alpha: Float,
        ageSec: Float,
    ) {
        // Brief inward focus-lock settle during the first 140ms.
        val settle = 1f + 0.08f * (1f - smoothstep((ageSec / 0.14f).coerceIn(0f, 1f)))
        val halfW = (if (anchor == OverlayAnchor.AROUND_EYES) 0.40f else 0.085f) * u * settle
        val halfH = (if (anchor == OverlayAnchor.AROUND_EYES) 0.25f else 0.065f) * u * settle
        val leg = (if (anchor == OverlayAnchor.AROUND_EYES) 0.075f else 0.028f) * u
        val strokeW = max(2.4f, 0.013f * u)
        val color = tint.copy(alpha = alpha)

        fun corner(sx: Float, sy: Float) {
            val x = center.x + sx * halfW
            val y = center.y + sy * halfH
            drawLine(color, Offset(x, y), Offset(x - sx * leg, y), strokeWidth = strokeW, cap = StrokeCap.Round)
            drawLine(color, Offset(x, y), Offset(x, y - sy * leg), strokeWidth = strokeW, cap = StrokeCap.Round)
        }
        corner(-1f, -1f)
        corner(1f, -1f)
        corner(-1f, 1f)
        corner(1f, 1f)
    }

    private fun DrawScope.drawSunFlare(
        center: Offset,
        u: Float,
        tint: Color,
        alpha: Float,
        elapsedSec: Float,
    ) {
        val coreR = 0.032f * u
        val strokeW = max(2.0f, 0.011f * u)
        val pulse = 0.88f + 0.12f * sin((elapsedSec * 4.2f).toDouble()).toFloat()

        drawCircle(
            color = tint.copy(alpha = alpha * 0.25f),
            radius = coreR * 1.65f * pulse,
            center = center,
        )
        drawCircle(
            color = tint.copy(alpha = alpha),
            radius = coreR,
            center = center,
        )

        val baseDeg = elapsedSec * 22f
        for (i in 0 until 8) {
            val angleRad = (baseDeg + i * 45f) * PI / 180.0
            val cs = cos(angleRad).toFloat()
            val sn = sin(angleRad).toFloat()
            val inner = coreR * 1.40f
            val outer = coreR * (if (i % 2 == 0) 2.45f else 1.98f) * pulse
            drawLine(
                color = tint.copy(alpha = alpha * (if (i % 2 == 0) 0.95f else 0.72f)),
                start = Offset(center.x + cs * inner, center.y + sn * inner),
                end = Offset(center.x + cs * outer, center.y + sn * outer),
                strokeWidth = strokeW,
                cap = StrokeCap.Round,
            )
        }
    }

    private fun DrawScope.drawCheckMark(
        center: Offset,
        u: Float,
        tint: Color,
        alpha: Float,
        ageSec: Float,
        path: Path,
    ) {
        val r = 0.068f * u
        val strokeW = max(2.8f, 0.016f * u)
        val progress = smoothstep((ageSec / 0.22f).coerceIn(0f, 1f))

        drawCircle(
            color = tint.copy(alpha = alpha * 0.26f),
            radius = r,
            center = center,
            style = Stroke(width = strokeW * 0.85f),
        )

        val x0 = center.x - r * 0.44f
        val y0 = center.y + r * 0.04f
        val x1 = center.x - r * 0.10f
        val y1 = center.y + r * 0.38f
        val x2 = center.x + r * 0.48f
        val y2 = center.y - r * 0.34f

        path.reset()
        path.moveTo(x0, y0)
        if (progress <= 0.38f) {
            val seg = (progress / 0.38f).coerceIn(0f, 1f)
            path.lineTo(lerp(x0, x1, seg), lerp(y0, y1, seg))
        } else {
            path.lineTo(x1, y1)
            val seg = ((progress - 0.38f) / 0.62f).coerceIn(0f, 1f)
            path.lineTo(lerp(x1, x2, seg), lerp(y1, y2, seg))
        }

        drawPath(
            path = path,
            color = tint.copy(alpha = alpha),
            style = Stroke(width = strokeW, cap = StrokeCap.Round, join = StrokeJoin.Round),
        )
    }

    private fun DrawScope.drawChevronFlow(
        center: Offset,
        u: Float,
        tint: Color,
        alpha: Float,
        elapsedSec: Float,
        path: Path,
    ) {
        val spacing = 0.036f * u
        val armW = 0.026f * u
        val armH = 0.042f * u
        val strokeW = max(2.4f, 0.014f * u)

        for (i in 0 until 3) {
            val wave = 0.5f + 0.5f * sin((elapsedSec * 4.5f - i * 1.1f).toDouble()).toFloat()
            val cx = center.x + (i - 1) * spacing
            path.reset()
            path.moveTo(cx - armW * 0.5f, center.y - armH)
            path.lineTo(cx + armW * 0.5f, center.y)
            path.lineTo(cx - armW * 0.5f, center.y + armH)
            drawPath(
                path = path,
                color = tint.copy(alpha = alpha * (0.30f + 0.70f * wave)),
                style = Stroke(width = strokeW, cap = StrokeCap.Round, join = StrokeJoin.Round),
            )
        }
    }

    private fun DrawScope.drawWarmMotes(
        center: Offset,
        u: Float,
        tint: Color,
        alpha: Float,
        elapsedSec: Float,
    ) {
        val count = 5
        for (i in 0 until count) {
            val phase = ((elapsedSec * 0.36f) + i * 0.21f) % 1f
            val fade = sin((phase * PI).toDouble()).toFloat().coerceIn(0f, 1f)
            val moteAlpha = alpha * fade
            if (moteAlpha <= 0.01f) continue

            val spreadX = ((i - 2) * 0.030f + sin((phase * TWO_PI + i * 1.7f).toDouble()).toFloat() * 0.016f) * u
            val driftY = (0.45f - phase) * 0.16f * u
            val pos = Offset(center.x + spreadX, center.y + driftY)
            val r = (0.011f + 0.007f * ((i % 3) / 2f)) * u

            drawCircle(color = tint.copy(alpha = moteAlpha * 0.26f), radius = r * 2.2f, center = pos)
            drawCircle(color = tint.copy(alpha = moteAlpha), radius = r, center = pos)
        }
    }

    private fun DrawScope.drawShortText(
        anchor: Offset,
        overlay: FaceOverlayState,
        unitU: Float,
        w: Float,
        splitProgress: Float,
        tint: Color,
        alpha: Float,
        resources: FaceOverlayResources,
    ) {
        val label = overlay.text.trim()
        if (label.isEmpty()) return

        val fontSizePx = (0.088f * unitU).coerceIn(18f, 96f)
        val layout = resources.measureShortText(label, fontSizePx, this)
        val textW = layout.size.width.toFloat()
        val textH = layout.size.height.toFloat()

        val maxRightEdge = if (overlay.anchor == OverlayAnchor.TOP_RIGHT) {
            lerp(w * 0.94f, w * 0.86f, splitProgress)
        } else {
            w * 0.96f
        }
        val minLeftEdge = w * 0.04f
        val clampedLeft = (anchor.x - textW * 0.5f)
            .coerceIn(minLeftEdge, max(minLeftEdge, maxRightEdge - textW))
        val top = anchor.y - textH * 0.5f

        drawText(
            textLayoutResult = layout,
            color = tint.copy(alpha = alpha),
            topLeft = Offset(clampedLeft, top),
        )
    }

    // -------------------------------------------------------------------------
    // Geometry helpers
    // -------------------------------------------------------------------------

    private fun buildFourPointStarPath(
        path: Path,
        cx: Float,
        cy: Float,
        outerR: Float,
        innerR: Float,
    ) {
        path.reset()
        path.moveTo(cx, cy - outerR)
        path.cubicTo(cx, cy - innerR, cx + innerR, cy, cx + outerR, cy)
        path.cubicTo(cx + innerR, cy, cx, cy + innerR, cx, cy + outerR)
        path.cubicTo(cx, cy + innerR, cx - innerR, cy, cx - outerR, cy)
        path.cubicTo(cx - innerR, cy, cx, cy - innerR, cx, cy - outerR)
        path.close()
    }

    private fun buildHeartPath(path: Path, cx: Float, cy: Float, r: Float) {
        path.reset()
        path.moveTo(cx, cy + r * 0.92f)
        path.cubicTo(
            cx - r * 1.25f, cy + r * 0.20f,
            cx - r * 1.18f, cy - r * 0.95f,
            cx, cy - r * 0.28f,
        )
        path.cubicTo(
            cx + r * 1.18f, cy - r * 0.95f,
            cx + r * 1.25f, cy + r * 0.20f,
            cx, cy + r * 0.92f,
        )
        path.close()
    }

    private fun smoothstep(t: Float): Float {
        val c = t.coerceIn(0f, 1f)
        return c * c * (3f - 2f * c)
    }

    private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t.coerceIn(0f, 1f)
}
