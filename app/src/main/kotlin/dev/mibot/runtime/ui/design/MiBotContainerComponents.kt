package dev.mibot.runtime.ui.design

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * 标准分区卡片：1dp 细描边 + 表面色差，不堆叠厚重阴影。
 */
@Composable
fun WorkspaceSectionCard(
    modifier: Modifier = Modifier,
    title: String? = null,
    subtitle: String? = null,
    trailing: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = MiBotTheme.colors
    Surface(
        modifier = modifier.fillMaxWidth(),
        color = colors.surfaceCard,
        shape = RoundedCornerShape(MiBotRadius.md),
        border = BorderStroke(1.dp, colors.borderSubtle),
    ) {
        Column(
            modifier = Modifier.padding(MiBotSpacing.sm),
            verticalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
        ) {
            if (title != null || trailing != null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        if (title != null) {
                            Text(
                                text = title,
                                style = MiBotTheme.typography.sectionTitle,
                                color = colors.textPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (!subtitle.isNullOrBlank()) {
                            Text(
                                text = subtitle,
                                style = MiBotTheme.typography.caption,
                                color = colors.textSecondary,
                            )
                        }
                    }
                    trailing?.invoke()
                }
            }
            content()
        }
    }
}

/**
 * 统一前置门控占位卡：用于 ESP 未连接、相机未授权、前台门未满足等状态，
 * 明示阻塞原因并提供单步恢复出口，不留空白或静默失效控件。
 */
@Composable
fun GatePlaceholderCard(
    title: String,
    reason: String,
    modifier: Modifier = Modifier,
    tone: SemanticTone = SemanticTone.OFFLINE,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    testTag: String? = null,
) {
    val colors = MiBotTheme.colors
    val fg = tone.foregroundColor()
    val bg = tone.containerColor()
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .then(if (testTag != null) Modifier.testTag(testTag) else Modifier),
        color = bg,
        shape = RoundedCornerShape(MiBotRadius.md),
        border = BorderStroke(1.dp, fg.copy(alpha = 0.28f)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(MiBotSpacing.sm),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.sm),
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = title,
                    style = MiBotTheme.typography.barTitle,
                    color = fg,
                )
                Text(
                    text = reason,
                    style = MiBotTheme.typography.caption,
                    color = colors.textSecondary,
                )
            }
            if (!actionLabel.isNullOrBlank() && onAction != null) {
                OutlinedButton(
                    onClick = onAction,
                    shape = RoundedCornerShape(MiBotRadius.sm),
                    border = BorderStroke(1.dp, fg.copy(alpha = 0.45f)),
                    contentPadding = PaddingValues(horizontal = MiBotSpacing.sm, vertical = MiBotSpacing.xxs),
                    modifier = Modifier.heightIn(min = 36.dp),
                ) {
                    Text(
                        text = actionLabel,
                        style = MiBotTheme.typography.label,
                        color = fg,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

/**
 * 紧凑分段切换条：用于观察视口切换、操控子模式、智能子页等平级切换。
 */
@Composable
fun <T> MiBotSegmentedBar(
    items: List<T>,
    selected: T,
    labelOf: (T) -> String,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    tagOf: ((T) -> String)? = null,
) {
    val colors = MiBotTheme.colors
    val containerShape = RoundedCornerShape(MiBotRadius.sm)
    val itemShape = RoundedCornerShape(6.dp)

    Row(
        modifier = modifier
            .clip(containerShape)
            .background(colors.surfaceSunken)
            .border(1.dp, colors.borderSubtle, containerShape)
            .padding(2.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        items.forEach { item ->
            val isSelected = item == selected
            Box(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 32.dp)
                    .then(if (tagOf != null) Modifier.testTag(tagOf(item)) else Modifier)
                    .clip(itemShape)
                    .background(if (isSelected) colors.surfaceCard else colors.surfaceSunken)
                    .then(
                        if (isSelected) Modifier.border(1.dp, colors.borderSubtle, itemShape)
                        else Modifier,
                    )
                    .clickable { onSelect(item) }
                    .padding(horizontal = MiBotSpacing.xs, vertical = 5.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = labelOf(item),
                    style = MiBotTheme.typography.label,
                    color = if (isSelected) colors.accentPrimary else colors.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/**
 * 水平云台控制条（仅水平 Yaw，接口层面不包含任何俯仰参数）。
 */
@Composable
fun GimbalYawBar(
    connected: Boolean,
    stateLabel: String,
    yawLabel: String,
    softLimitsLabel: String,
    canDrive: Boolean,
    canStop: Boolean,
    canZero: Boolean,
    feedbackHint: String,
    onConnect: () -> Unit,
    onTurnLeft: () -> Unit,
    onTurnRight: () -> Unit,
    onRecenter: () -> Unit,
    onStop: () -> Unit,
    onSetZero: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MiBotTheme.colors
    var expanded by remember { mutableStateOf(false) }

    Surface(
        modifier = modifier.fillMaxWidth().testTag("drive-gimbal-bar"),
        color = colors.surfaceSunken,
        shape = RoundedCornerShape(MiBotRadius.sm),
        border = BorderStroke(1.dp, colors.borderSubtle),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = MiBotSpacing.xs, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(MiBotSpacing.xxs),
        ) {
            if (!connected) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
                ) {
                    Text(
                        text = "云台（仅水平 Yaw）· $stateLabel",
                        style = MiBotTheme.typography.caption,
                        color = colors.textSecondary,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    OutlinedButton(
                        onClick = onConnect,
                        shape = RoundedCornerShape(MiBotRadius.xs),
                        contentPadding = PaddingValues(horizontal = MiBotSpacing.xs, vertical = 0.dp),
                        modifier = Modifier.height(32.dp).testTag("drive-gimbal-connect"),
                    ) {
                        Text("连接云台", style = MiBotTheme.typography.label)
                    }
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xxs),
                ) {
                    Text(
                        text = "Yaw $yawLabel",
                        style = MiBotTheme.typography.telemetrySm,
                        color = colors.textPrimary,
                        modifier = Modifier.width(66.dp),
                        maxLines = 1,
                    )
                    OutlinedButton(
                        onClick = onTurnLeft,
                        enabled = canDrive,
                        shape = RoundedCornerShape(MiBotRadius.xs),
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                        modifier = Modifier.weight(1f).height(34.dp).testTag("drive-gimbal-left"),
                    ) {
                        Text("-45°", style = MiBotTheme.typography.label, maxLines = 1)
                    }
                    OutlinedButton(
                        onClick = onRecenter,
                        enabled = canDrive,
                        shape = RoundedCornerShape(MiBotRadius.xs),
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                        modifier = Modifier.weight(1f).height(34.dp).testTag("drive-gimbal-recenter"),
                    ) {
                        Text("回中", style = MiBotTheme.typography.label, maxLines = 1)
                    }
                    Button(
                        onClick = onStop,
                        enabled = canStop,
                        shape = RoundedCornerShape(MiBotRadius.xs),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = colors.statusWarning,
                            contentColor = colors.onAccentPrimary,
                        ),
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                        modifier = Modifier.height(34.dp).testTag("drive-gimbal-stop"),
                    ) {
                        Text("停", style = MiBotTheme.typography.label, maxLines = 1)
                    }
                    OutlinedButton(
                        onClick = onTurnRight,
                        enabled = canDrive,
                        shape = RoundedCornerShape(MiBotRadius.xs),
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                        modifier = Modifier.weight(1f).height(34.dp).testTag("drive-gimbal-right"),
                    ) {
                        Text("+45°", style = MiBotTheme.typography.label, maxLines = 1)
                    }
                    TextButton(
                        onClick = { expanded = !expanded },
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                        modifier = Modifier.height(34.dp).testTag("drive-gimbal-more"),
                    ) {
                        Text(
                            text = if (expanded) "收起" else "限位",
                            style = MiBotTheme.typography.caption,
                            color = colors.textSecondary,
                        )
                    }
                }
                if (expanded) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
                    ) {
                        Text(
                            text = "软限位 $softLimitsLabel · $stateLabel",
                            style = MiBotTheme.typography.caption,
                            color = colors.textSecondary,
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        OutlinedButton(
                            onClick = onSetZero,
                            enabled = canZero,
                            shape = RoundedCornerShape(MiBotRadius.xs),
                            contentPadding = PaddingValues(horizontal = MiBotSpacing.xs, vertical = 0.dp),
                            modifier = Modifier.height(30.dp).testTag("drive-gimbal-zero"),
                        ) {
                            Text("设零点", style = MiBotTheme.typography.caption)
                        }
                    }
                }
            }

            if (feedbackHint.isNotBlank()) {
                Text(
                    text = feedbackHint,
                    style = MiBotTheme.typography.caption,
                    color = colors.statusWarning,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
