package dev.mibot.runtime.ui.shell

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.mibot.runtime.ui.design.MiBotRadius
import dev.mibot.runtime.ui.design.MiBotSegmentedBar
import dev.mibot.runtime.ui.design.MiBotSpacing
import dev.mibot.runtime.ui.design.MiBotTheme
import dev.mibot.runtime.ui.design.MiBotThemeMode

/**
 * 横屏左侧导航轨（固定 68dp，4 个一级模块，不含 STOP）。
 */
@Composable
fun ShellNavigationRail(
    selected: ShellModule,
    onSelect: (ShellModule) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MiBotTheme.colors
    Row(modifier = modifier.fillMaxHeight().background(colors.surfaceBar)) {
        Column(
            modifier = Modifier
                .width(MiBotSpacing.navRailWidth)
                .fillMaxHeight()
                .padding(vertical = MiBotSpacing.xs, horizontal = 6.dp),
            verticalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            ShellModule.entries.forEach { module ->
                val isSelected = module == selected
                val fg = if (isSelected) colors.accentPrimary else colors.textSecondary
                val bg = if (isSelected) colors.accentContainer else Color.Transparent

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(MiBotRadius.sm))
                        .background(bg)
                        .clickable { onSelect(module) }
                        .padding(vertical = 8.dp)
                        .testTag("shell-nav-${module.tagKey}"),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    ShellModuleIcon(module = module, color = fg, modifier = Modifier.size(20.dp))
                    Text(
                        text = module.label,
                        style = MiBotTheme.typography.label,
                        color = fg,
                        maxLines = 1,
                    )
                }
            }
        }
        Box(
            modifier = Modifier
                .fillMaxHeight()
                .width(1.dp)
                .background(colors.borderSubtle),
        )
    }
}

/**
 * 竖屏底部导航栏（固定 56dp，4 个一级模块，不含 STOP）。
 */
@Composable
fun ShellBottomBar(
    selected: ShellModule,
    onSelect: (ShellModule) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MiBotTheme.colors
    Column(modifier = modifier.fillMaxWidth().background(colors.surfaceBar)) {
        HorizontalDivider(color = colors.borderSubtle, thickness = 1.dp)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(MiBotSpacing.navBottomHeight)
                .padding(horizontal = MiBotSpacing.xs, vertical = MiBotSpacing.xxs),
            horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xxs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ShellModule.entries.forEach { module ->
                val isSelected = module == selected
                val fg = if (isSelected) colors.accentPrimary else colors.textSecondary
                val bg = if (isSelected) colors.accentContainer else Color.Transparent

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(MiBotRadius.sm))
                        .background(bg)
                        .clickable { onSelect(module) }
                        .testTag("shell-nav-${module.tagKey}"),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    ShellModuleIcon(module = module, color = fg, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = module.label,
                        style = MiBotTheme.typography.caption,
                        color = fg,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

/**
 * 顶部状态栏点击展开的速览浮层（不打断下方工作台状态）。
 */
@Composable
fun StatusDetailPopover(
    model: StatusPopoverModel,
    themeMode: MiBotThemeMode,
    onThemeModeChange: (MiBotThemeMode) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MiBotTheme.colors
    Surface(
        modifier = modifier
            .widthIn(min = 280.dp, max = 460.dp)
            .testTag("shell-popover"),
        color = colors.surfaceCard,
        shape = RoundedCornerShape(MiBotRadius.md),
        border = BorderStroke(1.dp, colors.borderStrong),
        shadowElevation = 4.dp,
    ) {
        Column(
            modifier = Modifier.padding(MiBotSpacing.sm),
            verticalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "链路与状态速览",
                    style = MiBotTheme.typography.sectionTitle,
                    color = colors.textPrimary,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    onClick = onDismiss,
                    modifier = Modifier.testTag("shell-popover-close"),
                ) {
                    Text("收起", style = MiBotTheme.typography.label, color = colors.textSecondary)
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(MiBotSpacing.xxs)) {
                model.linkLines.forEach { (name, state) ->
                    PopoverKvRow(name, state)
                }
            }

            HorizontalDivider(color = colors.borderSubtle)

            Column(verticalArrangement = Arrangement.spacedBy(MiBotSpacing.xxs)) {
                PopoverKvRow("选路模式 / 择优", "${model.routeMode} / ${model.routeSelected}")
                PopoverKvRow("运动通道 / 控制权", "${model.routeActive} / ${model.espOwner}")
                if (model.handoff.isNotBlank()) {
                    PopoverKvRow("通道切换态", model.handoff)
                }
                if (model.routeReason.isNotBlank()) {
                    PopoverKvRow("选路说明", model.routeReason)
                }
                PopoverKvRow("车体电量源 / 手机", "${model.powerSourceLabel} · 机 ${model.phoneSummary}")
            }

            HorizontalDivider(color = colors.borderSubtle)

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.sm),
            ) {
                Text(
                    text = "控制台主题",
                    style = MiBotTheme.typography.label,
                    color = colors.textSecondary,
                )
                MiBotSegmentedBar(
                    items = MiBotThemeMode.entries,
                    selected = themeMode,
                    labelOf = { if (it == MiBotThemeMode.LIGHT) "浅色" else "深色" },
                    onSelect = onThemeModeChange,
                    tagOf = {
                        if (it == MiBotThemeMode.LIGHT) "shell-popover-theme-light"
                        else "shell-popover-theme-dark"
                    },
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun PopoverKvRow(label: String, value: String) {
    val colors = MiBotTheme.colors
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            text = label,
            style = MiBotTheme.typography.caption,
            color = colors.textSecondary,
        )
        Spacer(Modifier.width(MiBotSpacing.sm))
        Text(
            text = value,
            style = MiBotTheme.typography.telemetrySm,
            color = colors.textPrimary,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * 顶部居中悬浮消息条，展示 model.notice 的即时回执，不遮挡右下角 STOP。
 */
@Composable
fun NoticeToastHost(
    message: String,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (message.isBlank()) return
    val colors = MiBotTheme.colors
    Surface(
        modifier = modifier
            .widthIn(max = 520.dp)
            .testTag("shell-notice-toast"),
        color = colors.surfaceCard,
        shape = RoundedCornerShape(MiBotRadius.md),
        border = BorderStroke(1.dp, colors.accentPrimary.copy(alpha = 0.45f)),
        shadowElevation = 3.dp,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = MiBotSpacing.sm, vertical = MiBotSpacing.xs),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
        ) {
            Text(
                text = message,
                style = MiBotTheme.typography.body,
                color = colors.textPrimary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            Text(
                text = "关闭",
                style = MiBotTheme.typography.label,
                color = colors.accentPrimary,
                modifier = Modifier
                    .clip(RoundedCornerShape(MiBotRadius.xs))
                    .clickable(onClick = onDismiss)
                    .padding(horizontal = 6.dp, vertical = 4.dp)
                    .testTag("shell-notice-dismiss"),
            )
        }
    }
}

@Composable
private fun ShellModuleIcon(
    module: ShellModule,
    color: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val stroke = (size.minDimension * 0.10f).coerceAtLeast(1.5.dp.toPx())
        when (module) {
            ShellModule.DRIVE -> {
                // 方向十字 / 摇杆盘
                drawCircle(color, radius = w * 0.42f, style = Stroke(width = stroke))
                drawCircle(color, radius = w * 0.12f)
                drawLine(color, Offset(w * 0.5f, h * 0.16f), Offset(w * 0.5f, h * 0.28f), stroke, StrokeCap.Round)
                drawLine(color, Offset(w * 0.5f, h * 0.72f), Offset(w * 0.5f, h * 0.84f), stroke, StrokeCap.Round)
                drawLine(color, Offset(w * 0.16f, h * 0.5f), Offset(w * 0.28f, h * 0.5f), stroke, StrokeCap.Round)
                drawLine(color, Offset(w * 0.72f, h * 0.5f), Offset(w * 0.84f, h * 0.5f), stroke, StrokeCap.Round)
            }
            ShellModule.INTELLIGENCE -> {
                // 节点连线 / 智能核
                val p = Path().apply {
                    moveTo(w * 0.5f, h * 0.12f)
                    lineTo(w * 0.62f, h * 0.38f)
                    lineTo(w * 0.88f, h * 0.5f)
                    lineTo(w * 0.62f, h * 0.62f)
                    lineTo(w * 0.5f, h * 0.88f)
                    lineTo(w * 0.38f, h * 0.62f)
                    lineTo(w * 0.12f, h * 0.5f)
                    lineTo(w * 0.38f, h * 0.38f)
                    close()
                }
                drawPath(p, color, style = Stroke(width = stroke, join = StrokeJoin.Round))
            }
            ShellModule.CONNECTION -> {
                // 双环互联
                drawRoundRect(
                    color = color,
                    topLeft = Offset(w * 0.10f, h * 0.32f),
                    size = Size(w * 0.48f, h * 0.36f),
                    cornerRadius = CornerRadius(h * 0.18f, h * 0.18f),
                    style = Stroke(width = stroke),
                )
                drawRoundRect(
                    color = color,
                    topLeft = Offset(w * 0.42f, h * 0.32f),
                    size = Size(w * 0.48f, h * 0.36f),
                    cornerRadius = CornerRadius(h * 0.18f, h * 0.18f),
                    style = Stroke(width = stroke),
                )
            }
            ShellModule.MAINTENANCE -> {
                // 调节滑轨图标
                val ys = listOf(h * 0.26f, h * 0.50f, h * 0.74f)
                val xs = listOf(w * 0.34f, w * 0.68f, w * 0.44f)
                ys.forEachIndexed { idx, y ->
                    drawLine(color, Offset(w * 0.14f, y), Offset(w * 0.86f, y), stroke, StrokeCap.Round)
                    drawCircle(color, radius = w * 0.10f, center = Offset(xs[idx], y))
                }
            }
        }
    }
}
