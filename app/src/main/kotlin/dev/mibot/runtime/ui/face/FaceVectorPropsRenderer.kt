package dev.mibot.runtime.ui.face

import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import dev.mibot.core.behavior.CustomVectorShape
import dev.mibot.core.behavior.VectorPropAnchor
import dev.mibot.core.behavior.VectorPropMotion
import dev.mibot.core.behavior.VectorPropSpec
import dev.mibot.core.behavior.VectorPropType
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * 60fps 表情共生矢量道具与大模型自画配饰渲染器：
 * - 所有道具坐标均挂接在脸部 U 相对坐标系与眼睛视线/呼吸相位上，随表情呼吸、眨眼、音乐节拍实时互动；
 * - 支持 19 种高辨识度内置矢量道具 + 任意 [CustomVectorShape] 原语（圆/折线/线段）。
 */
object FaceVectorPropsRenderer {

    fun draw(
        scope: DrawScope,
        props: List<VectorPropSpec>,
        customShapes: List<CustomVectorShape>,
        state: FaceRenderState,
        unitU: Float,
        faceCenterX: Float,
        faceCenterY: Float,
        beatPulse: Float = 0f,
    ) {
        if (props.isEmpty() && customShapes.isEmpty()) return
        val lum = state.effectiveLuminance.coerceIn(FaceRenderState.MIN_LUMINANCE_FLOOR, 1f)
        val t = state.elapsedSec
        val breathY = state.breathOffsetYU * unitU * state.faceScale

        for (i in props.indices) {
            val prop = props[i]
            val color = resolvePropColor(prop, state.tintColor, lum)
            val baseScale = (prop.scale.toFloat().coerceIn(0.45f, 1.8f)) * (1f + beatPulse * 0.14f)
            val motion = computeMotionOffset(prop.motion, t + i * 0.7f, unitU)
            val anchor = computeAnchorOffset(prop.anchor, prop.type, unitU, state.faceScale, faceCenterX, faceCenterY + breathY)
            val cx = anchor.x + motion.dx
            val cy = anchor.y + motion.dy
            val sizeU = unitU * 0.15f * baseScale * motion.scaleMul
            val strokePx = (sizeU * 0.16f).coerceIn(2f, 9f)

            scope.drawProp(
                type = prop.type,
                cx = cx,
                cy = cy,
                sizeU = sizeU,
                unitU = unitU * state.faceScale,
                faceCenterX = faceCenterX,
                faceCenterY = faceCenterY + breathY,
                color = color,
                strokePx = strokePx,
                elapsedSec = t,
            )
        }

        // 大模型自画极简矢量配饰
        for (shape in customShapes) {
            val c = parseHexColor(shape.colorHex, state.tintColor, lum)
            val halfSpan = unitU * 0.5f * state.faceScale
            val strokePx = (shape.strokeWidth.toFloat().coerceIn(0.008f, 0.08f) * unitU).coerceAtLeast(2f)
            when (shape.kind.trim().uppercase()) {
                "CIRCLE" -> {
                    val pt = shape.points.firstOrNull() ?: continue
                    val x = faceCenterX + pt.x.toFloat().coerceIn(-1.1f, 1.1f) * halfSpan
                    val y = faceCenterY + breathY + pt.y.toFloat().coerceIn(-1.1f, 1.1f) * halfSpan
                    val r = (shape.radius.toFloat().coerceIn(0.02f, 0.35f) * halfSpan)
                    if (shape.filled) {
                        scope.drawCircle(color = c, radius = r, center = Offset(x, y))
                    } else {
                        scope.drawCircle(color = c, radius = r, center = Offset(x, y), style = Stroke(width = strokePx))
                    }
                }
                "LINE", "POLYLINE" -> {
                    if (shape.points.size < 2) continue
                    val path = Path()
                    shape.points.forEachIndexed { idx, pt ->
                        val x = faceCenterX + pt.x.toFloat().coerceIn(-1.1f, 1.1f) * halfSpan
                        val y = faceCenterY + breathY + pt.y.toFloat().coerceIn(-1.1f, 1.1f) * halfSpan
                        if (idx == 0) path.moveTo(x, y) else path.lineTo(x, y)
                    }
                    if (shape.filled && shape.points.size >= 3) {
                        path.close()
                        scope.drawPath(path, color = c.copy(alpha = 0.85f))
                    } else {
                        scope.drawPath(
                            path,
                            color = c,
                            style = Stroke(width = strokePx, cap = StrokeCap.Round, join = StrokeJoin.Round),
                        )
                    }
                }
            }
        }
    }

    private data class MotionOffset(val dx: Float, val dy: Float, val scaleMul: Float)

    private fun computeMotionOffset(motion: VectorPropMotion, t: Float, u: Float): MotionOffset = when (motion) {
        VectorPropMotion.FLOAT -> MotionOffset(
            dx = sin(t * 1.5f) * u * 0.015f,
            dy = -abs(sin(t * 1.8f)) * u * 0.028f,
            scaleMul = 1f,
        )
        VectorPropMotion.BOUNCE -> MotionOffset(
            dx = 0f,
            dy = -abs(sin(t * 3.8f)) * u * 0.045f,
            scaleMul = 1f + 0.08f * abs(sin(t * 3.8f)),
        )
        VectorPropMotion.PULSE -> MotionOffset(
            dx = 0f,
            dy = 0f,
            scaleMul = 0.92f + 0.16f * (0.5f + 0.5f * sin(t * 3.4f)),
        )
        VectorPropMotion.ORBIT -> MotionOffset(
            dx = cos(t * 1.6f) * u * 0.08f,
            dy = sin(t * 1.6f) * u * 0.045f,
            scaleMul = 1f,
        )
        VectorPropMotion.GAZE_TRACK -> MotionOffset(
            dx = cos(t * 1.4f) * u * 0.05f,
            dy = sin(t * 1.4f) * u * 0.03f,
            scaleMul = 1.05f,
        )
    }

    private fun computeAnchorOffset(
        anchor: VectorPropAnchor,
        type: VectorPropType,
        u: Float,
        scale: Float,
        cx: Float,
        cy: Float,
    ): Offset {
        if (type == VectorPropType.CAT_EARS || type == VectorPropType.CROWN) {
            return Offset(cx, cy - 0.30f * u * scale)
        }
        if (type == VectorPropType.GLASSES) {
            return Offset(cx, cy)
        }
        if (type == VectorPropType.BLUSH) {
            return Offset(cx, cy + 0.14f * u * scale)
        }
        return when (anchor) {
            VectorPropAnchor.TOP_RIGHT -> Offset(cx + 0.38f * u * scale, cy - 0.25f * u * scale)
            VectorPropAnchor.TOP_LEFT -> Offset(cx - 0.38f * u * scale, cy - 0.25f * u * scale)
            VectorPropAnchor.CHEEKS -> Offset(cx, cy + 0.14f * u * scale)
            VectorPropAnchor.FRONT_EYE -> Offset(cx + 0.19f * u * scale, cy)
            VectorPropAnchor.ORBIT -> Offset(cx + 0.32f * u * scale, cy - 0.18f * u * scale)
            VectorPropAnchor.CROWN -> Offset(cx, cy - 0.30f * u * scale)
        }
    }

    private fun DrawScope.drawProp(
        type: VectorPropType,
        cx: Float,
        cy: Float,
        sizeU: Float,
        unitU: Float,
        faceCenterX: Float,
        faceCenterY: Float,
        color: Color,
        strokePx: Float,
        elapsedSec: Float,
    ) {
        val stroke = Stroke(width = strokePx, cap = StrokeCap.Round, join = StrokeJoin.Round)
        when (type) {
            VectorPropType.ENVELOPE -> {
                val w = sizeU * 1.25f
                val h = sizeU * 0.85f
                drawRoundRect(
                    color = color,
                    topLeft = Offset(cx - w / 2f, cy - h / 2f),
                    size = Size(w, h),
                    cornerRadius = CornerRadius(h * 0.18f, h * 0.18f),
                    style = stroke,
                )
                val flap = Path().apply {
                    moveTo(cx - w * 0.45f, cy - h * 0.36f)
                    lineTo(cx, cy + h * 0.08f)
                    lineTo(cx + w * 0.45f, cy - h * 0.36f)
                }
                drawPath(flap, color = color, style = stroke)
            }
            VectorPropType.MAP_PIN -> {
                val r = sizeU * 0.44f
                val pin = Path().apply {
                    moveTo(cx, cy + sizeU * 0.65f)
                    lineTo(cx - r * 0.82f, cy + r * 0.15f)
                    lineTo(cx, cy - r * 0.95f)
                    lineTo(cx + r * 0.82f, cy + r * 0.15f)
                    close()
                }
                drawPath(pin, color = color.copy(alpha = 0.28f))
                drawCircle(color = color, radius = r, center = Offset(cx, cy - r * 0.25f), style = stroke)
                drawCircle(color = color, radius = r * 0.32f, center = Offset(cx, cy - r * 0.25f))
            }
            VectorPropType.MAGNIFIER -> {
                val r = sizeU * 0.46f
                drawCircle(color = color, radius = r, center = Offset(cx - r * 0.15f, cy - r * 0.15f), style = stroke)
                drawLine(
                    color = color,
                    start = Offset(cx + r * 0.2f, cy + r * 0.2f),
                    end = Offset(cx + sizeU * 0.58f, cy + sizeU * 0.58f),
                    strokeWidth = strokePx * 1.2f,
                    cap = StrokeCap.Round,
                )
            }
            VectorPropType.RADAR_ARC -> {
                val sweep = (elapsedSec * 90f) % 360f
                for (ring in 1..3) {
                    val r = sizeU * (0.35f * ring)
                    drawArc(
                        color = color.copy(alpha = 0.9f - ring * 0.22f),
                        startAngle = sweep - 35f,
                        sweepAngle = 70f,
                        useCenter = false,
                        topLeft = Offset(cx - r, cy - r),
                        size = Size(r * 2f, r * 2f),
                        style = stroke,
                    )
                }
            }
            VectorPropType.MUSIC_NOTE -> {
                val headR = sizeU * 0.24f
                drawCircle(color = color, radius = headR, center = Offset(cx - sizeU * 0.22f, cy + sizeU * 0.34f))
                drawLine(color = color, start = Offset(cx - sizeU * 0.02f, cy + sizeU * 0.32f), end = Offset(cx - sizeU * 0.02f, cy - sizeU * 0.44f), strokeWidth = strokePx, cap = StrokeCap.Round)
                drawLine(color = color, start = Offset(cx - sizeU * 0.02f, cy - sizeU * 0.44f), end = Offset(cx + sizeU * 0.38f, cy - sizeU * 0.32f), strokeWidth = strokePx * 1.15f, cap = StrokeCap.Round)
                drawLine(color = color, start = Offset(cx + sizeU * 0.38f, cy - sizeU * 0.32f), end = Offset(cx + sizeU * 0.38f, cy + sizeU * 0.18f), strokeWidth = strokePx, cap = StrokeCap.Round)
                drawCircle(color = color, radius = headR * 0.9f, center = Offset(cx + sizeU * 0.18f, cy + sizeU * 0.20f))
            }
            VectorPropType.LIGHTBULB -> {
                val r = sizeU * 0.38f
                drawCircle(color = color.copy(alpha = 0.25f), radius = r * 1.25f, center = Offset(cx, cy - r * 0.18f))
                drawCircle(color = color, radius = r, center = Offset(cx, cy - r * 0.18f), style = stroke)
                drawLine(color = color, start = Offset(cx - r * 0.42f, cy + r * 0.92f), end = Offset(cx + r * 0.42f, cy + r * 0.92f), strokeWidth = strokePx, cap = StrokeCap.Round)
                for (deg in listOf(-140f, -90f, -40f)) {
                    val rad = deg * PI.toFloat() / 180f
                    drawLine(
                        color = color,
                        start = Offset(cx + cos(rad) * r * 1.35f, cy - r * 0.18f + sin(rad) * r * 1.35f),
                        end = Offset(cx + cos(rad) * r * 1.75f, cy - r * 0.18f + sin(rad) * r * 1.75f),
                        strokeWidth = strokePx * 0.85f,
                        cap = StrokeCap.Round,
                    )
                }
            }
            VectorPropType.QUESTION -> {
                val r = sizeU * 0.28f
                drawArc(
                    color = color,
                    startAngle = 190f,
                    sweepAngle = 225f,
                    useCenter = false,
                    topLeft = Offset(cx - r, cy - sizeU * 0.48f),
                    size = Size(r * 2f, r * 2f),
                    style = stroke,
                )
                drawLine(color = color, start = Offset(cx, cy + sizeU * 0.04f), end = Offset(cx, cy + sizeU * 0.24f), strokeWidth = strokePx, cap = StrokeCap.Round)
                drawCircle(color = color, radius = strokePx * 0.65f, center = Offset(cx, cy + sizeU * 0.46f))
            }
            VectorPropType.EXCLAMATION -> {
                drawLine(color = color, start = Offset(cx, cy - sizeU * 0.50f), end = Offset(cx, cy + sizeU * 0.16f), strokeWidth = strokePx * 1.25f, cap = StrokeCap.Round)
                drawCircle(color = color, radius = strokePx * 0.72f, center = Offset(cx, cy + sizeU * 0.44f))
            }
            VectorPropType.ANGER_VEIN -> {
                val d = sizeU * 0.22f
                val arms = listOf(
                    Pair(Offset(cx - d, cy - d * 2f), Offset(cx - d * 2f, cy - d)),
                    Pair(Offset(cx + d, cy - d * 2f), Offset(cx + d * 2f, cy - d)),
                    Pair(Offset(cx - d, cy + d * 2f), Offset(cx - d * 2f, cy + d)),
                    Pair(Offset(cx + d, cy + d * 2f), Offset(cx + d * 2f, cy + d)),
                )
                for ((a, b) in arms) {
                    val p = Path().apply {
                        moveTo(a.x, a.y)
                        quadraticTo(cx + (a.x + b.x - 2 * cx) * 0.18f, cy + (a.y + b.y - 2 * cy) * 0.18f, b.x, b.y)
                    }
                    drawPath(p, color = color, style = stroke)
                }
            }
            VectorPropType.BLUSH -> {
                val cheekDx = unitU * 0.34f
                val blushColor = color.copy(alpha = 0.65f)
                for (sign in listOf(-1f, 1f)) {
                    val bx = faceCenterX + sign * cheekDx
                    val by = faceCenterY + unitU * 0.14f
                    for (k in -1..1) {
                        val ox = bx + k * sizeU * 0.22f
                        drawLine(
                            color = blushColor,
                            start = Offset(ox - sizeU * 0.08f, by + sizeU * 0.14f),
                            end = Offset(ox + sizeU * 0.08f, by - sizeU * 0.14f),
                            strokeWidth = strokePx * 0.9f,
                            cap = StrokeCap.Round,
                        )
                    }
                }
            }
            VectorPropType.HEART -> {
                val s = sizeU * 0.52f
                val p = Path().apply {
                    moveTo(cx, cy + s * 0.72f)
                    cubicTo(cx - s * 1.1f, cy + s * 0.05f, cx - s * 0.95f, cy - s * 0.95f, cx, cy - s * 0.32f)
                    cubicTo(cx + s * 0.95f, cy - s * 0.95f, cx + s * 1.1f, cy + s * 0.05f, cx, cy + s * 0.72f)
                    close()
                }
                drawPath(p, color = color.copy(alpha = 0.88f))
            }
            VectorPropType.STAR -> {
                val r = sizeU * 0.52f
                val p = Path().apply {
                    moveTo(cx, cy - r)
                    quadraticTo(cx + r * 0.18f, cy - r * 0.18f, cx + r, cy)
                    quadraticTo(cx + r * 0.18f, cy + r * 0.18f, cx, cy + r)
                    quadraticTo(cx - r * 0.18f, cy + r * 0.18f, cx - r, cy)
                    quadraticTo(cx - r * 0.18f, cy - r * 0.18f, cx, cy - r)
                    close()
                }
                drawPath(p, color = color)
            }
            VectorPropType.MOON_ZZZ -> {
                val r = sizeU * 0.42f
                drawArc(
                    color = color,
                    startAngle = -55f,
                    sweepAngle = 235f,
                    useCenter = false,
                    topLeft = Offset(cx - r, cy - r),
                    size = Size(r * 2f, r * 2f),
                    style = stroke,
                )
                // 小 Z 折线
                val zx = cx + r * 1.1f
                val zy = cy - r * 0.55f
                val zs = sizeU * 0.24f
                val zPath = Path().apply {
                    moveTo(zx - zs, zy - zs)
                    lineTo(zx + zs, zy - zs)
                    lineTo(zx - zs, zy + zs)
                    lineTo(zx + zs, zy + zs)
                }
                drawPath(zPath, color = color.copy(alpha = 0.85f), style = stroke)
            }
            VectorPropType.LIGHTNING -> {
                val s = sizeU * 0.55f
                val p = Path().apply {
                    moveTo(cx + s * 0.12f, cy - s)
                    lineTo(cx - s * 0.42f, cy + s * 0.06f)
                    lineTo(cx + s * 0.05f, cy + s * 0.06f)
                    lineTo(cx - s * 0.16f, cy + s)
                    lineTo(cx + s * 0.44f, cy - s * 0.12f)
                    lineTo(cx - s * 0.04f, cy - s * 0.12f)
                    close()
                }
                drawPath(p, color = color)
            }
            VectorPropType.RAIN_DROP -> {
                for (k in -1..1) {
                    val rx = cx + k * sizeU * 0.36f
                    val ry = cy + ((elapsedSec * 40f + k * 17f) % (sizeU * 0.7f)) - sizeU * 0.35f
                    drawLine(
                        color = color.copy(alpha = 0.8f),
                        start = Offset(rx, ry - sizeU * 0.18f),
                        end = Offset(rx - sizeU * 0.06f, ry + sizeU * 0.18f),
                        strokeWidth = strokePx * 0.85f,
                        cap = StrokeCap.Round,
                    )
                }
            }
            VectorPropType.WATER_CUP -> {
                val w = sizeU * 0.65f
                val h = sizeU * 0.85f
                val cup = Path().apply {
                    moveTo(cx - w * 0.55f, cy - h * 0.45f)
                    lineTo(cx - w * 0.42f, cy + h * 0.48f)
                    lineTo(cx + w * 0.42f, cy + h * 0.48f)
                    lineTo(cx + w * 0.55f, cy - h * 0.45f)
                }
                drawPath(cup, color = color, style = stroke)
                drawLine(color = color.copy(alpha = 0.7f), start = Offset(cx - w * 0.45f, cy + h * 0.05f), end = Offset(cx + w * 0.45f, cy + h * 0.05f), strokeWidth = strokePx * 0.8f)
            }
            VectorPropType.CAT_EARS -> {
                val earDx = unitU * 0.28f
                val earY = faceCenterY - unitU * 0.26f
                val ew = sizeU * 0.78f
                val eh = sizeU * 0.88f
                for (sign in listOf(-1f, 1f)) {
                    val ex = faceCenterX + sign * earDx
                    val ear = Path().apply {
                        moveTo(ex - ew * 0.5f, earY + eh * 0.25f)
                        lineTo(ex + sign * ew * 0.18f, earY - eh * 0.75f)
                        lineTo(ex + ew * 0.5f, earY + eh * 0.25f)
                    }
                    drawPath(ear, color = color, style = stroke)
                }
            }
            VectorPropType.CROWN -> {
                val w = sizeU * 1.55f
                val h = sizeU * 0.88f
                val crown = Path().apply {
                    moveTo(cx - w * 0.5f, cy + h * 0.35f)
                    lineTo(cx - w * 0.55f, cy - h * 0.35f)
                    lineTo(cx - w * 0.2f, cy + h * 0.02f)
                    lineTo(cx, cy - h * 0.52f)
                    lineTo(cx + w * 0.2f, cy + h * 0.02f)
                    lineTo(cx + w * 0.55f, cy - h * 0.35f)
                    lineTo(cx + w * 0.5f, cy + h * 0.35f)
                    close()
                }
                drawPath(crown, color = color.copy(alpha = 0.25f))
                drawPath(crown, color = color, style = stroke)
            }
            VectorPropType.GLASSES -> {
                val halfSpacing = unitU * 0.19f
                val lensR = unitU * 0.165f
                drawCircle(color = color, radius = lensR, center = Offset(faceCenterX - halfSpacing, faceCenterY), style = stroke)
                drawCircle(color = color, radius = lensR, center = Offset(faceCenterX + halfSpacing, faceCenterY), style = stroke)
                drawLine(
                    color = color,
                    start = Offset(faceCenterX - halfSpacing + lensR, faceCenterY - lensR * 0.1f),
                    end = Offset(faceCenterX + halfSpacing - lensR, faceCenterY - lensR * 0.1f),
                    strokeWidth = strokePx,
                    cap = StrokeCap.Round,
                )
            }
        }
    }

    private fun resolvePropColor(prop: VectorPropSpec, baseTint: Color, lum: Float): Color {
        if (!prop.colorHex.isNullOrBlank()) return parseHexColor(prop.colorHex, baseTint, lum)
        val raw = when (prop.type) {
            VectorPropType.HEART, VectorPropType.BLUSH -> Color(0xFFFF8FA3)
            VectorPropType.ANGER_VEIN -> Color(0xFFFF6B6B)
            VectorPropType.LIGHTBULB, VectorPropType.STAR, VectorPropType.CROWN, VectorPropType.LIGHTNING -> Color(0xFFFFD166)
            VectorPropType.MAP_PIN, VectorPropType.RADAR_ARC, VectorPropType.WATER_CUP, VectorPropType.RAIN_DROP -> Color(0xFF72EFDD)
            VectorPropType.ENVELOPE -> Color(0xFF95F985)
            VectorPropType.MUSIC_NOTE -> Color(0xFFCDB4DB)
            VectorPropType.MOON_ZZZ -> Color(0xFFFFE5B4)
            else -> baseTint
        }
        return Color(
            red = (raw.red * lum).coerceIn(0f, 1f),
            green = (raw.green * lum).coerceIn(0f, 1f),
            blue = (raw.blue * lum).coerceIn(0f, 1f),
            alpha = 1f,
        )
    }

    private fun parseHexColor(hex: String?, fallback: Color, lum: Float): Color {
        val clean = hex?.trim()?.removePrefix("#") ?: return fallback
        val parsed = runCatching {
            if (clean.length == 6) Color((0xFF000000L or clean.toLong(16)).toInt()) else fallback
        }.getOrDefault(fallback)
        return Color(
            red = (parsed.red * lum).coerceIn(0f, 1f),
            green = (parsed.green * lum).coerceIn(0f, 1f),
            blue = (parsed.blue * lum).coerceIn(0f, 1f),
            alpha = 1f,
        )
    }
}
