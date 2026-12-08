package dev.mibot.runtime.ui.design

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

enum class SemanticTone {
    NEUTRAL,
    ACCENT,
    ONLINE,
    STALE,
    WARNING,
    DANGER,
    OFFLINE,
}

@Composable
fun SemanticTone.foregroundColor(): Color {
    val c = MiBotTheme.colors
    return when (this) {
        SemanticTone.NEUTRAL -> c.textSecondary
        SemanticTone.ACCENT -> c.accentPrimary
        SemanticTone.ONLINE -> c.statusOnline
        SemanticTone.STALE -> c.statusStale
        SemanticTone.WARNING -> c.statusWarning
        SemanticTone.DANGER -> c.statusDanger
        SemanticTone.OFFLINE -> c.statusOffline
    }
}

@Composable
fun SemanticTone.containerColor(): Color {
    val c = MiBotTheme.colors
    return when (this) {
        SemanticTone.NEUTRAL -> c.surfaceSunken
        SemanticTone.ACCENT -> c.accentContainer
        SemanticTone.ONLINE -> c.statusOnlineContainer
        SemanticTone.STALE -> c.statusStaleContainer
        SemanticTone.WARNING -> c.statusWarningContainer
        SemanticTone.DANGER -> c.statusDangerContainer
        SemanticTone.OFFLINE -> c.statusOfflineContainer
    }
}

/**
 * 双通道状态徽标：背景色差 + 边框 + 文本语义，不单独依赖颜色传递状态。
 */
@Composable
fun StatusBadge(
    label: String,
    tone: SemanticTone,
    modifier: Modifier = Modifier,
    leadingDot: Boolean = false,
) {
    val fg = tone.foregroundColor()
    val bg = tone.containerColor()
    val shape = RoundedCornerShape(MiBotRadius.xs)
    Row(
        modifier = modifier
            .clip(shape)
            .background(bg)
            .border(1.dp, fg.copy(alpha = 0.28f), shape)
            .padding(horizontal = 6.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (leadingDot) {
            Canvas(Modifier.size(6.dp)) {
                drawCircle(color = fg)
            }
        }
        Text(
            text = label,
            style = MiBotTheme.typography.caption,
            color = fg,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

enum class LinkKind {
    USB,
    BLE,
    WIFI,
    INTERNET,
}

enum class LinkHealth {
    CONNECTED,
    CONNECTING,
    STALE,
    DISCONNECTED,
}

@Immutable
data class LinkStatusModel(
    val kind: LinkKind,
    val label: String,
    val health: LinkHealth,
    val isMotionOwner: Boolean = false,
    val detail: String = "",
    val testTag: String? = null,
)

/**
 * D041 三链路对等胶囊：USB / BLE / Wi-Fi 共享同一视觉权重，
 * 仅由 [LinkStatusModel.isMotionOwner] 区分当前实际运动通道（「控」徽标）。
 */
@Composable
fun LinkStatusChip(
    model: LinkStatusModel,
    onClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
) {
    val colors = MiBotTheme.colors
    val tone = when {
        model.isMotionOwner && model.health == LinkHealth.CONNECTED -> SemanticTone.ACCENT
        model.health == LinkHealth.CONNECTED -> SemanticTone.ONLINE
        model.health == LinkHealth.CONNECTING -> SemanticTone.ACCENT
        model.health == LinkHealth.STALE -> SemanticTone.STALE
        else -> SemanticTone.OFFLINE
    }
    val fg = tone.foregroundColor()
    val bg = if (model.isMotionOwner) colors.accentContainer else tone.containerColor()
    val borderColor = if (model.isMotionOwner) colors.accentPrimary.copy(alpha = 0.45f)
    else fg.copy(alpha = 0.24f)
    val shape = RoundedCornerShape(MiBotRadius.full)

    Row(
        modifier = modifier
            .then(if (model.testTag != null) Modifier.testTag(model.testTag) else Modifier)
            .clip(shape)
            .background(bg)
            .border(1.dp, borderColor, shape)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = if (compact) 6.dp else 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        LinkGlyph(kind = model.kind, color = fg, modifier = Modifier.size(13.dp))
        Text(
            text = model.label,
            style = MiBotTheme.typography.label,
            color = fg,
            maxLines = 1,
        )
        if (model.isMotionOwner) {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(MiBotRadius.xs))
                    .background(colors.accentPrimary)
                    .padding(horizontal = 4.dp, vertical = 1.dp),
            ) {
                Text(
                    text = "控",
                    style = MiBotTheme.typography.caption,
                    color = colors.onAccentPrimary,
                    maxLines = 1,
                )
            }
        } else if (model.health == LinkHealth.STALE && !compact) {
            Text(
                text = "过期",
                style = MiBotTheme.typography.caption,
                color = colors.statusStale,
                maxLines = 1,
            )
        }
    }
}

/**
 * D041 三链路对等卡片：供「连接」模块统一呈现 USB / BLE / Wi-Fi，
 * 避免任何一条链路被画成低一等的回退通道。
 */
@Composable
fun LinkParityCard(
    model: LinkStatusModel,
    modifier: Modifier = Modifier,
    metaLines: List<Pair<String, String>> = emptyList(),
    errorText: String? = null,
    actions: (@Composable ColumnScope.() -> Unit)? = null,
) {
    val colors = MiBotTheme.colors
    val healthLabel = when (model.health) {
        LinkHealth.CONNECTED -> "在线"
        LinkHealth.CONNECTING -> "连接中"
        LinkHealth.STALE -> "遥测过期"
        LinkHealth.DISCONNECTED -> "未连接"
    }
    val healthTone = when (model.health) {
        LinkHealth.CONNECTED -> SemanticTone.ONLINE
        LinkHealth.CONNECTING -> SemanticTone.ACCENT
        LinkHealth.STALE -> SemanticTone.STALE
        LinkHealth.DISCONNECTED -> SemanticTone.OFFLINE
    }
    val borderColor = if (model.isMotionOwner) colors.accentPrimary else colors.borderSubtle

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .then(if (model.testTag != null) Modifier.testTag(model.testTag) else Modifier),
        color = colors.surfaceCard,
        shape = RoundedCornerShape(MiBotRadius.md),
        border = BorderStroke(1.dp, borderColor),
    ) {
        Column(
            modifier = Modifier.padding(MiBotSpacing.sm),
            verticalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
            ) {
                LinkGlyph(
                    kind = model.kind,
                    color = if (model.isMotionOwner) colors.accentPrimary else healthTone.foregroundColor(),
                    modifier = Modifier.size(16.dp),
                )
                Text(
                    text = model.label,
                    style = MiBotTheme.typography.sectionTitle,
                    color = colors.textPrimary,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                )
                if (model.isMotionOwner) {
                    StatusBadge(label = "运动通道（控）", tone = SemanticTone.ACCENT)
                }
                StatusBadge(label = healthLabel, tone = healthTone, leadingDot = true)
            }

            if (model.detail.isNotBlank()) {
                Text(
                    text = model.detail,
                    style = MiBotTheme.typography.caption,
                    color = colors.textSecondary,
                )
            }

            if (metaLines.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(MiBotSpacing.xxs)) {
                    metaLines.forEach { (key, value) ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = key,
                                style = MiBotTheme.typography.caption,
                                color = colors.textSecondary,
                            )
                            Spacer(Modifier.width(MiBotSpacing.xs))
                            Text(
                                text = value,
                                style = MiBotTheme.typography.telemetrySm,
                                color = colors.textPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }

            if (!errorText.isNullOrBlank()) {
                Text(
                    text = errorText,
                    style = MiBotTheme.typography.caption,
                    color = colors.statusDanger,
                )
            }

            if (actions != null) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
                    content = actions,
                )
            }
        }
    }
}

enum class TelemetryFreshness {
    FRESH,
    STALE,
    UNAVAILABLE,
}

/**
 * 诚实遥测读数块：强制调用方显式传入 [freshness]。
 * - FRESH：实线描边 + 主色等宽数值；
 * - STALE：琥珀虚线描边 + 数值降不透明度 + 「过期」徽标，杜绝假装实时；
 * - UNAVAILABLE：固定显示「—」及原因，杜绝猜测默认值。
 */
@Composable
fun TelemetryValueTile(
    label: String,
    value: String,
    freshness: TelemetryFreshness,
    modifier: Modifier = Modifier,
    unit: String = "",
    secondaryText: String? = null,
    emphasizeLarge: Boolean = false,
) {
    val colors = MiBotTheme.colors
    val shape = RoundedCornerShape(MiBotRadius.sm)
    val bgColor = when (freshness) {
        TelemetryFreshness.FRESH -> colors.surfaceSunken
        TelemetryFreshness.STALE -> colors.statusStaleContainer.copy(alpha = if (colors.isDark) 0.55f else 0.45f)
        TelemetryFreshness.UNAVAILABLE -> colors.surfaceSunken.copy(alpha = 0.7f)
    }
    val borderColor = when (freshness) {
        TelemetryFreshness.FRESH -> colors.borderSubtle
        TelemetryFreshness.STALE -> colors.statusStale
        TelemetryFreshness.UNAVAILABLE -> colors.borderSubtle
    }
    val displayValue = when (freshness) {
        TelemetryFreshness.UNAVAILABLE -> "—"
        else -> value.ifBlank { "—" }
    }
    val valueColor = when (freshness) {
        TelemetryFreshness.FRESH -> colors.textPrimary
        TelemetryFreshness.STALE -> colors.textPrimary.copy(alpha = 0.65f)
        TelemetryFreshness.UNAVAILABLE -> colors.textMuted
    }

    val borderModifier = if (freshness == TelemetryFreshness.STALE) {
        Modifier.drawBehind {
            val strokePx = 1.2.dp.toPx()
            val radiusPx = MiBotRadius.sm.toPx()
            drawRoundRect(
                color = borderColor,
                topLeft = Offset(strokePx / 2f, strokePx / 2f),
                size = Size(size.width - strokePx, size.height - strokePx),
                cornerRadius = CornerRadius(radiusPx, radiusPx),
                style = Stroke(
                    width = strokePx,
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 7f), 0f),
                ),
            )
        }
    } else {
        Modifier.border(1.dp, borderColor, shape)
    }

    Column(
        modifier = modifier
            .clip(shape)
            .background(bgColor)
            .then(borderModifier)
            .padding(horizontal = MiBotSpacing.xs, vertical = MiBotSpacing.xs),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = label,
                style = MiBotTheme.typography.caption,
                color = colors.textSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (freshness == TelemetryFreshness.STALE) {
                StatusBadge(label = "过期", tone = SemanticTone.STALE)
            }
        }
        Row(
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Text(
                text = displayValue,
                style = if (emphasizeLarge) MiBotTheme.typography.telemetryLg else MiBotTheme.typography.telemetrySm,
                color = valueColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (unit.isNotBlank() && freshness != TelemetryFreshness.UNAVAILABLE) {
                Text(
                    text = unit,
                    style = MiBotTheme.typography.caption,
                    color = colors.textSecondary,
                    maxLines = 1,
                )
            }
        }
        if (!secondaryText.isNullOrBlank()) {
            Text(
                text = secondaryText,
                style = MiBotTheme.typography.caption,
                color = if (freshness == TelemetryFreshness.STALE) colors.statusStale else colors.textMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
fun LinkGlyph(
    kind: LinkKind,
    color: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val stroke = (size.minDimension * 0.12f).coerceAtLeast(1.3.dp.toPx())
        when (kind) {
            LinkKind.USB -> {
                // 简洁串口插头矢量
                drawLine(color, Offset(w * 0.5f, h * 0.14f), Offset(w * 0.5f, h * 0.86f), stroke, StrokeCap.Round)
                drawCircle(color, radius = stroke * 1.15f, center = Offset(w * 0.5f, h * 0.82f))
                drawLine(color, Offset(w * 0.5f, h * 0.62f), Offset(w * 0.22f, h * 0.42f), stroke, StrokeCap.Round)
                drawLine(color, Offset(w * 0.5f, h * 0.52f), Offset(w * 0.78f, h * 0.34f), stroke, StrokeCap.Round)
                drawCircle(color, radius = stroke * 0.9f, center = Offset(w * 0.22f, h * 0.38f))
                drawRect(color, topLeft = Offset(w * 0.70f, h * 0.24f), size = Size(w * 0.16f, w * 0.16f))
            }
            LinkKind.BLE -> {
                val p = Path().apply {
                    moveTo(w * 0.46f, h * 0.08f)
                    lineTo(w * 0.78f, h * 0.30f)
                    lineTo(w * 0.24f, h * 0.74f)
                    moveTo(w * 0.46f, h * 0.92f)
                    lineTo(w * 0.78f, h * 0.70f)
                    lineTo(w * 0.24f, h * 0.26f)
                    moveTo(w * 0.46f, h * 0.08f)
                    lineTo(w * 0.46f, h * 0.92f)
                }
                drawPath(p, color, style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round))
            }
            LinkKind.WIFI -> {
                drawArc(
                    color = color,
                    startAngle = 220f,
                    sweepAngle = 100f,
                    useCenter = false,
                    topLeft = Offset(w * 0.08f, h * 0.14f),
                    size = Size(w * 0.84f, h * 0.84f),
                    style = Stroke(width = stroke, cap = StrokeCap.Round),
                )
                drawArc(
                    color = color,
                    startAngle = 225f,
                    sweepAngle = 90f,
                    useCenter = false,
                    topLeft = Offset(w * 0.27f, h * 0.34f),
                    size = Size(w * 0.46f, h * 0.46f),
                    style = Stroke(width = stroke, cap = StrokeCap.Round),
                )
                drawCircle(color, radius = stroke * 0.95f, center = Offset(w * 0.5f, h * 0.80f))
            }
            LinkKind.INTERNET -> {
                drawCircle(color, radius = w * 0.38f, style = Stroke(width = stroke * 0.9f))
                drawLine(color, Offset(w * 0.12f, h * 0.5f), Offset(w * 0.88f, h * 0.5f), stroke * 0.8f)
                drawOval(
                    color = color,
                    topLeft = Offset(w * 0.32f, h * 0.12f),
                    size = Size(w * 0.36f, h * 0.76f),
                    style = Stroke(width = stroke * 0.8f),
                )
            }
        }
    }
}
