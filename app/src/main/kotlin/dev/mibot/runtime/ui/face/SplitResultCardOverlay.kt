package dev.mibot.runtime.ui.face

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.mibot.core.behavior.CardFrameOutput
import dev.mibot.core.behavior.SplitCardKind
import dev.mibot.core.behavior.SplitCardView
import dev.mibot.core.behavior.WeighTier
import java.util.Locale

private object CardPalette {
    val SurfaceTop = Color(0xFF121924)
    val SurfaceBottom = Color(0xFF0A0F16)
    val MetricTileBg = Color(0xFF161F2D)
    val MetricTileBorder = Color(0x26EAF4FF)
    val TextPrimary = Color(0xFFF2F7FF)
    val TextSecondary = Color(0xFF9EB0C7)
    val TextMuted = Color(0xFF6F829B)
    val Divider = Color(0x1FEAF4FF)

    val AccentImproved = Color(0xFF6FE3BE)
    val AccentStable = FacePalette.TINT_CYAN_TECH
    val AccentWorse = FacePalette.TINT_AMBER_ALERT
    val AccentNav = FacePalette.TINT_CYAN_TECH
    val AccentBattery = Color(0xFF7CE8B5)
}

private class LastCardHolder(var value: SplitCardView? = null)

/**
 * Host convenience overload binding directly to [CardFrameOutput] and [FaceRenderState].
 */
@Composable
fun SplitResultCardOverlay(
    cardState: CardFrameOutput?,
    faceState: FaceRenderState,
    modifier: Modifier = Modifier,
) {
    SplitResultCardOverlay(
        card = cardState?.card,
        splitProgress = { faceState.splitProgress },
        modifier = modifier,
        luminance = { faceState.effectiveLuminance },
    )
}

/**
 * Fixed right-40% split-screen result card container (never mirrored in RTL).
 *
 * - Reads [splitProgress] inside `graphicsLayer` (`translationX` + `alpha`) so enter/exit motion
 *   runs without per-frame recomposition.
 * - Retains the last active [SplitCardView] briefly during slide-out (`S_ABORT` / post-`S4`) so the
 *   panel glides off smoothly instead of disappearing on a single frame.
 * - Renders all three frozen card types: [SplitCardKind.WEIGH], [SplitCardKind.NAV_ARRIVAL], and
 *   [SplitCardKind.FULL_BATTERY].
 */
@Composable
fun SplitResultCardOverlay(
    card: SplitCardView?,
    splitProgress: () -> Float,
    modifier: Modifier = Modifier,
    luminance: () -> Float = { 1f },
) {
    val latestCard = rememberUpdatedState(card)
    val latestSplitProgress = rememberUpdatedState(splitProgress)
    val latestLuminance = rememberUpdatedState(luminance)
    val holder = remember { LastCardHolder() }

    if (card != null) {
        holder.value = card
    }

    val visible by remember {
        derivedStateOf {
            latestCard.value != null || latestSplitProgress.value.invoke() > 0.002f
        }
    }

    LaunchedEffect(visible) {
        if (!visible) {
            holder.value = null
        }
    }

    val displayCard = card ?: holder.value
    if (!visible || displayCard == null) return

    // Lock LTR so the 40% card zone is always physically anchored on the right edge (no mirroring).
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Box(modifier = modifier.fillMaxSize()) {
            Box(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .fillMaxWidth(0.40f)
                    .fillMaxHeight()
                    .testTag("split-result-card")
                    .graphicsLayer {
                        val p = latestSplitProgress.value.invoke().coerceIn(0f, 1f)
                        val slideAlpha = ((p - 0.06f) / 0.94f).coerceIn(0f, 1f)
                        // Softly follow ambient/low-battery luminance while preserving text legibility.
                        val lum = latestLuminance.value.invoke().coerceIn(FaceRenderState.MIN_LUMINANCE_FLOOR, 1f)
                        val dimFactor = 0.35f + 0.65f * lum
                        translationX = (1f - p) * size.width
                        alpha = slideAlpha * dimFactor
                    }
                    .padding(start = 4.dp, end = 14.dp, top = 14.dp, bottom = 14.dp),
            ) {
                SplitCardFrame(card = displayCard)
            }
        }
    }
}

@Composable
private fun SplitCardFrame(card: SplitCardView) {
    val accent = accentFor(card)
    val shape = RoundedCornerShape(20.dp)
    val kindTag = when (card.kind) {
        SplitCardKind.WEIGH -> "split-card-weigh"
        SplitCardKind.NAV_ARRIVAL -> "split-card-nav"
        SplitCardKind.FULL_BATTERY -> "split-card-full-battery"
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .testTag(kindTag)
            .clip(shape)
            .background(
                Brush.verticalGradient(
                    colors = listOf(CardPalette.SurfaceTop, CardPalette.SurfaceBottom),
                ),
            )
            .border(width = 1.dp, color = accent.copy(alpha = 0.34f), shape = shape),
    ) {
        // Subtle top accent bar matching the card category.
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(3.dp)
                .align(Alignment.TopCenter)
                .background(
                    Brush.horizontalGradient(
                        colors = listOf(
                            accent.copy(alpha = 0.15f),
                            accent.copy(alpha = 0.90f),
                            accent.copy(alpha = 0.15f),
                        ),
                    ),
                ),
        )

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            when (card.kind) {
                SplitCardKind.WEIGH -> WeighCardContent(card = card, accent = accent)
                SplitCardKind.NAV_ARRIVAL -> NavArrivalCardContent(card = card, accent = accent)
                SplitCardKind.FULL_BATTERY -> FullBatteryCardContent(card = card, accent = accent)
            }
        }
    }
}

// -----------------------------------------------------------------------------
// Card 1: Weighing Result (称重结果卡)
// -----------------------------------------------------------------------------

@Composable
private fun WeighCardContent(
    card: SplitCardView,
    accent: Color,
) {
    val tier = card.weighTier ?: WeighTier.STABLE
    val tierLabel = when (tier) {
        WeighTier.IMPROVED -> "状态向好"
        WeighTier.STABLE -> "保持平稳"
        WeighTier.WORSE -> "小幅波动"
    }

    // Header row: icon + title + tier pill.
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            WeighIcon(color = accent, modifier = Modifier.size(18.dp))
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = "称重记录",
                color = CardPalette.TextSecondary,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
            )
        }
        StatusPill(label = tierLabel, accent = accent)
    }

    // Primary metrics: weight (kg) + optional body fat (%).
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(verticalAlignment = Alignment.Bottom) {
                Text(
                    text = card.weightKg?.let { String.format(Locale.ROOT, "%.1f", it) } ?: "--",
                    color = CardPalette.TextPrimary,
                    style = TextStyle(
                        fontSize = 40.sp,
                        fontWeight = FontWeight.Bold,
                        fontFeatureSettings = "tnum",
                        lineHeight = 42.sp,
                    ),
                    maxLines = 1,
                )
                Spacer(modifier = Modifier.width(5.dp))
                Text(
                    text = "kg",
                    color = CardPalette.TextSecondary,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.padding(bottom = 5.dp),
                    maxLines = 1,
                )
            }

            if (card.bodyFatPercent != null) {
                Column(horizontalAlignment = Alignment.End) {
                    Text(
                        text = "体脂率",
                        color = CardPalette.TextMuted,
                        fontSize = 11.sp,
                        maxLines = 1,
                    )
                    Text(
                        text = String.format(Locale.ROOT, "%.1f%%", card.bodyFatPercent),
                        color = accent,
                        style = TextStyle(
                            fontSize = 22.sp,
                            fontWeight = FontWeight.SemiBold,
                            fontFeatureSettings = "tnum",
                        ),
                        maxLines = 1,
                    )
                }
            }
        }

        if (card.bodyFatPercent == null) {
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "本次仅测量体重（未检出体脂阻抗）",
                color = CardPalette.TextMuted,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }

    // Divider + narration summary.
    Column(modifier = Modifier.fillMaxWidth()) {
        HorizontalDivider(color = CardPalette.Divider, thickness = 1.dp)
        Spacer(modifier = Modifier.height(10.dp))
        val narrative = card.narrationText.trim().ifEmpty {
            when (tier) {
                WeighTier.IMPROVED -> "数据稳步向好，继续保持这个节奏。"
                WeighTier.STABLE -> "本次数据保持平稳，已同步记录。"
                WeighTier.WORSE -> "单次波动很正常，稳住节奏慢慢来。"
            }
        }
        Text(
            text = narrative,
            color = CardPalette.TextPrimary.copy(alpha = 0.90f),
            fontSize = 13.sp,
            lineHeight = 19.sp,
            maxLines = 4,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

// -----------------------------------------------------------------------------
// Card 2: Navigation Arrival (导航到达卡)
// -----------------------------------------------------------------------------

@Composable
private fun NavArrivalCardContent(
    card: SplitCardView,
    accent: Color,
) {
    val destination = card.destination?.trim().orEmpty().ifEmpty { "目的地" }
    val elapsedLabel = formatElapsed(card.elapsedMs)
    val distanceLabel = card.distanceM?.let { d ->
        if (d.isFinite() && d >= 0.0) String.format(Locale.ROOT, "%.1f m", d) else "--"
    } ?: "--"

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            NavPinIcon(color = accent, modifier = Modifier.size(18.dp))
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = "导航到达",
                color = CardPalette.TextSecondary,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
            )
        }
        StatusPill(label = "已抵达", accent = accent)
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = "目标点位",
            color = CardPalette.TextMuted,
            fontSize = 11.sp,
            maxLines = 1,
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = destination,
            color = CardPalette.TextPrimary,
            fontSize = 26.sp,
            fontWeight = FontWeight.Bold,
            lineHeight = 31.sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        MetricTile(
            label = "耗时",
            value = elapsedLabel,
            accent = accent,
            modifier = Modifier.weight(1f),
        )
        MetricTile(
            label = "里程",
            value = distanceLabel,
            accent = accent,
            modifier = Modifier.weight(1f),
        )
    }
}

// -----------------------------------------------------------------------------
// Card 3: Full Battery (充电完成卡)
// -----------------------------------------------------------------------------

@Composable
private fun FullBatteryCardContent(
    card: SplitCardView,
    accent: Color,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            BatteryFullBadgeIcon(color = accent, modifier = Modifier.size(20.dp))
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = "电量状态",
                color = CardPalette.TextSecondary,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
            )
        }
        StatusPill(label = "已充满", accent = accent)
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        BatteryFullHeroGraphic(
            accent = accent,
            modifier = Modifier
                .fillMaxWidth(0.68f)
                .height(46.dp),
        )
        Spacer(modifier = Modifier.height(10.dp))
        Text(
            text = "100%",
            color = CardPalette.TextPrimary,
            style = TextStyle(
                fontSize = 38.sp,
                fontWeight = FontWeight.Bold,
                fontFeatureSettings = "tnum",
            ),
            maxLines = 1,
        )
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        HorizontalDivider(color = CardPalette.Divider, thickness = 1.dp)
        Spacer(modifier = Modifier.height(10.dp))
        val message = card.narrationText.trim().ifEmpty { "电池已充满，随时可以出发。" }
        Text(
            text = message,
            color = CardPalette.TextPrimary.copy(alpha = 0.90f),
            fontSize = 13.sp,
            lineHeight = 19.sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

// -----------------------------------------------------------------------------
// Shared small components & vector icons (pure Compose Canvas, no icon-pack dep)
// -----------------------------------------------------------------------------

@Composable
private fun StatusPill(label: String, accent: Color) {
    val pillShape = RoundedCornerShape(999.dp)
    Box(
        modifier = Modifier
            .clip(pillShape)
            .background(accent.copy(alpha = 0.16f))
            .border(width = 1.dp, color = accent.copy(alpha = 0.45f), shape = pillShape)
            .padding(horizontal = 9.dp, vertical = 3.dp),
    ) {
        Text(
            text = label,
            color = accent,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
        )
    }
}

@Composable
private fun MetricTile(
    label: String,
    value: String,
    accent: Color,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(12.dp)
    Column(
        modifier = modifier
            .clip(shape)
            .background(CardPalette.MetricTileBg)
            .border(width = 1.dp, color = CardPalette.MetricTileBorder, shape = shape)
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Text(
            text = label,
            color = CardPalette.TextMuted,
            fontSize = 11.sp,
            maxLines = 1,
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = value,
            color = accent,
            style = TextStyle(
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold,
                fontFeatureSettings = "tnum",
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun WeighIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val stroke = w * 0.11f
        drawRoundRect(
            color = color,
            topLeft = Offset(stroke, stroke),
            size = Size(w - stroke * 2f, h - stroke * 2f),
            cornerRadius = CornerRadius(w * 0.22f, w * 0.22f),
            style = Stroke(width = stroke),
        )
        drawArc(
            color = color,
            startAngle = 210f,
            sweepAngle = 120f,
            useCenter = false,
            topLeft = Offset(w * 0.24f, h * 0.28f),
            size = Size(w * 0.52f, h * 0.46f),
            style = Stroke(width = stroke * 0.9f, cap = StrokeCap.Round),
        )
        drawLine(
            color = color,
            start = Offset(w * 0.50f, h * 0.56f),
            end = Offset(w * 0.64f, h * 0.36f),
            strokeWidth = stroke * 0.9f,
            cap = StrokeCap.Round,
        )
    }
}

@Composable
private fun NavPinIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val stroke = w * 0.11f
        val path = Path().apply {
            moveTo(w * 0.50f, h * 0.92f)
            cubicTo(w * 0.20f, h * 0.62f, w * 0.14f, h * 0.46f, w * 0.14f, h * 0.36f)
            cubicTo(w * 0.14f, h * 0.16f, w * 0.30f, h * 0.08f, w * 0.50f, h * 0.08f)
            cubicTo(w * 0.70f, h * 0.08f, w * 0.86f, h * 0.16f, w * 0.86f, h * 0.36f)
            cubicTo(w * 0.86f, h * 0.46f, w * 0.80f, h * 0.62f, w * 0.50f, h * 0.92f)
            close()
        }
        drawPath(
            path = path,
            color = color,
            style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round),
        )
        drawCircle(
            color = color,
            radius = w * 0.14f,
            center = Offset(w * 0.50f, h * 0.36f),
        )
    }
}

@Composable
private fun BatteryFullBadgeIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val stroke = h * 0.10f
        val bodyW = w * 0.82f
        val bodyH = h * 0.58f
        val bodyTop = (h - bodyH) * 0.5f
        drawRoundRect(
            color = color,
            topLeft = Offset(stroke, bodyTop),
            size = Size(bodyW - stroke, bodyH),
            cornerRadius = CornerRadius(h * 0.14f, h * 0.14f),
            style = Stroke(width = stroke),
        )
        // Filled inner charge core.
        val pad = stroke * 1.7f
        drawRoundRect(
            color = color,
            topLeft = Offset(stroke + pad, bodyTop + pad),
            size = Size((bodyW - stroke - pad * 2f).coerceAtLeast(1f), (bodyH - pad * 2f).coerceAtLeast(1f)),
            cornerRadius = CornerRadius(h * 0.08f, h * 0.08f),
        )
        // Positive battery terminal cap on the right.
        val capH = bodyH * 0.42f
        drawRoundRect(
            color = color,
            topLeft = Offset(bodyW + stroke * 0.6f, (h - capH) * 0.5f),
            size = Size(w * 0.12f, capH),
            cornerRadius = CornerRadius(h * 0.06f, h * 0.06f),
        )
    }
}

@Composable
private fun BatteryFullHeroGraphic(accent: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val stroke = 2.5.dp.toPx()
        val capW = 6.dp.toPx()
        val gap = 4.dp.toPx()
        val bodyW = (w - capW - gap).coerceAtLeast(16f)
        val bodyRadius = h * 0.24f

        // Outer shell.
        drawRoundRect(
            color = accent.copy(alpha = 0.60f),
            topLeft = Offset(stroke * 0.5f, stroke * 0.5f),
            size = Size(bodyW - stroke, h - stroke),
            cornerRadius = CornerRadius(bodyRadius, bodyRadius),
            style = Stroke(width = stroke),
        )

        // Four full-charge segments.
        val innerPad = 5.dp.toPx()
        val segGap = 4.dp.toPx()
        val segCount = 4
        val usableW = (bodyW - innerPad * 2f - segGap * (segCount - 1)).coerceAtLeast(4f)
        val segW = usableW / segCount
        val segH = (h - innerPad * 2f).coerceAtLeast(4f)
        val segRadius = segH * 0.16f

        for (i in 0 until segCount) {
            val left = innerPad + i * (segW + segGap)
            drawRoundRect(
                brush = Brush.verticalGradient(
                    colors = listOf(accent, accent.copy(alpha = 0.72f)),
                    startY = innerPad,
                    endY = innerPad + segH,
                ),
                topLeft = Offset(left, innerPad),
                size = Size(segW, segH),
                cornerRadius = CornerRadius(segRadius, segRadius),
            )
        }

        // Terminal cap.
        val capH = h * 0.40f
        drawRoundRect(
            color = accent.copy(alpha = 0.72f),
            topLeft = Offset(bodyW + gap * 0.6f, (h - capH) * 0.5f),
            size = Size(capW, capH),
            cornerRadius = CornerRadius(capW * 0.4f, capW * 0.4f),
        )
    }
}

private fun accentFor(card: SplitCardView): Color = when (card.kind) {
    SplitCardKind.WEIGH -> when (card.weighTier ?: WeighTier.STABLE) {
        WeighTier.IMPROVED -> CardPalette.AccentImproved
        WeighTier.STABLE -> CardPalette.AccentStable
        WeighTier.WORSE -> CardPalette.AccentWorse
    }
    SplitCardKind.NAV_ARRIVAL -> CardPalette.AccentNav
    SplitCardKind.FULL_BATTERY -> CardPalette.AccentBattery
}

private fun formatElapsed(ms: Long?): String {
    if (ms == null || ms <= 0L) return "--"
    val totalSec = ms / 1000L
    return if (totalSec < 60L) {
        "${totalSec} 秒"
    } else {
        "${totalSec / 60L} 分 ${totalSec % 60L} 秒"
    }
}
