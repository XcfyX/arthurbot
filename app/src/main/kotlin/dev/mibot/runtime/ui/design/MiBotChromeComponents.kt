package dev.mibot.runtime.ui.design

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Immutable
data class TopBarBatteryModel(
    val prefix: String,
    val percent: Int?,
    val freshness: TelemetryFreshness,
    val charging: Boolean = false,
)

@Immutable
data class TopBarSystemBadge(
    val label: String,
    val tone: SemanticTone,
)

/**
 * 顶部常驻状态栏（固定 44dp）：
 * 左：◉ 回脸面 + 设备名（模拟体标记）；
 * 中左：USB / BLE / Wi-Fi 三链路对等芯片 + 外网状态点；
 * 中右：车体 / 手机并排电量；
 * 右：系统状态胶囊（严格不放 STOP 快捷钮）。
 */
@Composable
fun MiBotTopStatusBar(
    links: List<LinkStatusModel>,
    internetOnline: Boolean,
    robotBattery: TopBarBatteryModel,
    phoneBattery: TopBarBatteryModel,
    systemBadge: TopBarSystemBadge,
    isSimulatedBody: Boolean,
    detailExpanded: Boolean,
    onReturnToFace: () -> Unit,
    onToggleDetail: () -> Unit,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
) {
    val colors = MiBotTheme.colors

    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(colors.surfaceBar)
            .statusBarsPadding()
            .displayCutoutPadding()
            .testTag("shell-topbar"),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(MiBotSpacing.topBarHeight)
                .padding(horizontal = MiBotSpacing.xs),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
        ) {
            // 返回 L0 脸面页出口（满足 >=44dp 热区）
            Box(
                modifier = Modifier
                    .size(MiBotSpacing.touchMin)
                    .clip(RoundedCornerShape(MiBotRadius.sm))
                    .clickable(onClick = onReturnToFace)
                    .testTag("shell-topbar-return-face"),
                contentAlignment = Alignment.Center,
            ) {
                Canvas(Modifier.size(20.dp)) {
                    val r = size.minDimension / 2f
                    drawCircle(
                        color = colors.accentPrimary,
                        radius = r * 0.86f,
                        style = Stroke(width = 1.8.dp.toPx()),
                    )
                    drawCircle(
                        color = colors.accentPrimary,
                        radius = r * 0.36f,
                    )
                }
            }

            if (!compact) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = "MiBot 9",
                        style = MiBotTheme.typography.barTitle,
                        color = colors.textPrimary,
                        maxLines = 1,
                    )
                    if (isSimulatedBody) {
                        StatusBadge(label = "模拟体", tone = SemanticTone.STALE)
                    }
                }
            }

            // 中部状态区：三链路对等组 + 外网 + 双电量（点击任一元素展开速览浮层）
            Row(
                modifier = Modifier
                    .weight(1f)
                    .horizontalScroll(rememberScrollState())
                    .clip(RoundedCornerShape(MiBotRadius.sm))
                    .clickable(onClick = onToggleDetail)
                    .padding(horizontal = MiBotSpacing.xxs, vertical = 4.dp)
                    .testTag("shell-topbar-detail-toggle"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(if (compact) 4.dp else 6.dp),
            ) {
                links.forEach { link ->
                    LinkStatusChip(
                        model = link,
                        onClick = onToggleDetail,
                        compact = compact,
                    )
                }

                // 外网紧凑指示
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(MiBotRadius.full))
                        .background(
                            if (internetOnline) colors.statusOnlineContainer else colors.statusOfflineContainer,
                        )
                        .padding(horizontal = 6.dp, vertical = 4.dp)
                        .testTag("shell-topbar-link-internet"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    LinkGlyph(
                        kind = LinkKind.INTERNET,
                        color = if (internetOnline) colors.statusOnline else colors.statusOffline,
                        modifier = Modifier.size(12.dp),
                    )
                    if (!compact) {
                        Text(
                            text = "外网",
                            style = MiBotTheme.typography.caption,
                            color = if (internetOnline) colors.statusOnline else colors.statusOffline,
                            maxLines = 1,
                        )
                    }
                }

                Spacer(Modifier.width(if (compact) 2.dp else 6.dp))

                // 车体 / 手机并排电量
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(MiBotRadius.sm))
                        .background(colors.surfaceSunken)
                        .border(1.dp, colors.borderSubtle, RoundedCornerShape(MiBotRadius.sm))
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    BatteryInlineLabel(
                        model = robotBattery,
                        modifier = Modifier.testTag("shell-topbar-battery-robot"),
                    )
                    Text(
                        text = "|",
                        style = MiBotTheme.typography.caption,
                        color = colors.borderStrong,
                    )
                    BatteryInlineLabel(
                        model = phoneBattery,
                        modifier = Modifier.testTag("shell-topbar-battery-phone"),
                    )
                }
            }

            // 右侧系统态徽标 + 展开指示
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(MiBotRadius.sm))
                    .clickable(onClick = onToggleDetail)
                    .padding(horizontal = 2.dp, vertical = 4.dp)
                    .testTag("shell-topbar-system-badge"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                StatusBadge(
                    label = systemBadge.label,
                    tone = systemBadge.tone,
                    leadingDot = true,
                )
                Text(
                    text = if (detailExpanded) "▲" else "▼",
                    style = MiBotTheme.typography.caption,
                    color = colors.textMuted,
                )
            }
        }
        HorizontalDivider(color = colors.borderSubtle, thickness = 1.dp)
    }
}

@Composable
private fun BatteryInlineLabel(
    model: TopBarBatteryModel,
    modifier: Modifier = Modifier,
) {
    val colors = MiBotTheme.colors
    val text = when (model.freshness) {
        TelemetryFreshness.STALE -> "${model.prefix} 过期"
        TelemetryFreshness.UNAVAILABLE -> "${model.prefix} —%"
        TelemetryFreshness.FRESH -> {
            val pct = model.percent?.let { "${it}%" } ?: "—%"
            if (model.charging) "${model.prefix} ⚡$pct" else "${model.prefix} $pct"
        }
    }
    val color = when {
        model.freshness == TelemetryFreshness.STALE -> colors.statusStale
        model.freshness == TelemetryFreshness.UNAVAILABLE -> colors.textMuted
        model.percent != null && model.percent <= 20 && !model.charging -> colors.statusWarning
        else -> colors.textPrimary
    }
    Text(
        text = text,
        style = MiBotTheme.typography.telemetrySm,
        color = color,
        maxLines = 1,
        modifier = modifier,
    )
}

enum class RecoverySeverity {
    DANGER,
    WARNING,
    STALE,
}

@Immutable
data class RecoveryItem(
    val id: String,
    val severity: RecoverySeverity,
    val message: String,
    val isEstopClearAction: Boolean = false,
    val primaryActionLabel: String? = null,
    val primaryActionPending: Boolean = false,
    val onPrimaryAction: (() -> Unit)? = null,
    val secondaryActionLabel: String? = null,
    val onSecondaryAction: (() -> Unit)? = null,
)

/**
 * 条件异常恢复条：正常时返回空（0dp 不占位），出现急停锁存/全断连/车轮故障/遥测过期时展开。
 */
@Composable
fun MiBotRecoveryBanner(
    items: List<RecoveryItem>,
    modifier: Modifier = Modifier,
) {
    if (items.isEmpty()) return
    val colors = MiBotTheme.colors
    var expanded by remember(items.size) { mutableStateOf(false) }
    val primary = items.first()
    val extras = items.drop(1)

    Column(
        modifier = modifier
            .fillMaxWidth()
            .testTag("shell-recovery-banner"),
    ) {
        RecoveryBannerRow(
            item = primary,
            extraCount = extras.size,
            expanded = expanded,
            onToggleExpand = { expanded = !expanded },
        )
        if (expanded && extras.isNotEmpty()) {
            extras.forEach { extra ->
                HorizontalDivider(color = colors.borderSubtle, thickness = 1.dp)
                RecoveryBannerRow(
                    item = extra,
                    extraCount = 0,
                    expanded = false,
                    onToggleExpand = null,
                )
            }
        }
        HorizontalDivider(color = colors.borderSubtle, thickness = 1.dp)
    }
}

@Composable
private fun RecoveryBannerRow(
    item: RecoveryItem,
    extraCount: Int,
    expanded: Boolean,
    onToggleExpand: (() -> Unit)?,
) {
    val colors = MiBotTheme.colors
    val tone = when (item.severity) {
        RecoverySeverity.DANGER -> SemanticTone.DANGER
        RecoverySeverity.WARNING -> SemanticTone.WARNING
        RecoverySeverity.STALE -> SemanticTone.STALE
    }
    val fg = tone.foregroundColor()
    val bg = tone.containerColor()

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = MiBotSpacing.recoveryBannerHeight)
            .background(bg)
            .padding(horizontal = MiBotSpacing.sm, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
    ) {
        // 警示图标
        Canvas(Modifier.size(16.dp)) {
            val w = size.width
            val h = size.height
            drawCircle(color = fg, radius = w * 0.45f, style = Stroke(width = 1.6.dp.toPx()))
            drawLine(
                color = fg,
                start = Offset(w * 0.5f, h * 0.25f),
                end = Offset(w * 0.5f, h * 0.56f),
                strokeWidth = 1.8.dp.toPx(),
                cap = StrokeCap.Round,
            )
            drawCircle(color = fg, radius = 1.2.dp.toPx(), center = Offset(w * 0.5f, h * 0.72f))
        }

        Text(
            text = item.message,
            style = MiBotTheme.typography.label,
            color = fg,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )

        if (item.isEstopClearAction && item.onPrimaryAction != null) {
            ClearEstopButton(
                latched = true,
                pending = item.primaryActionPending,
                onClick = item.onPrimaryAction,
                compact = true,
                testTag = "shell-recovery-primary-action",
            )
        } else if (!item.primaryActionLabel.isNullOrBlank() && item.onPrimaryAction != null) {
            Button(
                onClick = item.onPrimaryAction,
                colors = ButtonDefaults.buttonColors(
                    containerColor = fg,
                    contentColor = Color.White,
                ),
                shape = RoundedCornerShape(MiBotRadius.xs),
                contentPadding = PaddingValues(horizontal = MiBotSpacing.sm, vertical = 0.dp),
                modifier = Modifier.height(32.dp).testTag("shell-recovery-primary-action"),
            ) {
                Text(text = item.primaryActionLabel, style = MiBotTheme.typography.label, maxLines = 1)
            }
        }

        if (!item.secondaryActionLabel.isNullOrBlank() && item.onSecondaryAction != null) {
            OutlinedButton(
                onClick = item.onSecondaryAction,
                border = BorderStroke(1.dp, fg.copy(alpha = 0.45f)),
                shape = RoundedCornerShape(MiBotRadius.xs),
                contentPadding = PaddingValues(horizontal = MiBotSpacing.xs, vertical = 0.dp),
                modifier = Modifier.height(32.dp).testTag("shell-recovery-secondary-action"),
            ) {
                Text(text = item.secondaryActionLabel, style = MiBotTheme.typography.label, color = fg, maxLines = 1)
            }
        }

        if (extraCount > 0 && onToggleExpand != null) {
            Surface(
                color = colors.surfaceCard,
                shape = RoundedCornerShape(MiBotRadius.xs),
                border = BorderStroke(1.dp, fg.copy(alpha = 0.35f)),
                modifier = Modifier
                    .clickable(onClick = onToggleExpand)
                    .testTag("shell-recovery-expand"),
            ) {
                Text(
                    text = if (expanded) "收起" else "+$extraCount",
                    style = MiBotTheme.typography.caption,
                    color = fg,
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 4.dp),
                )
            }
        }
    }
}
