package dev.mibot.runtime.ui.design

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

/**
 * 全局唯一的红底急停按钮（status.danger 红色专权）。
 * 触控高度下限 56dp，严禁用于普通取消或非急停操作。
 */
@Composable
fun SafetyStopButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    label: String = "STOP（急停）",
    testTag: String = "drive-safety-stop",
) {
    val colors = MiBotTheme.colors
    Button(
        onClick = onClick,
        colors = ButtonDefaults.buttonColors(
            containerColor = colors.statusDanger,
            contentColor = colors.onStatusDanger,
        ),
        shape = RoundedCornerShape(MiBotRadius.md),
        contentPadding = PaddingValues(horizontal = MiBotSpacing.md, vertical = MiBotSpacing.xs),
        modifier = modifier
            .heightIn(min = MiBotSpacing.touchCritical)
            .testTag(testTag),
    ) {
        Text(
            text = label,
            style = MiBotTheme.typography.sectionTitle,
            color = colors.onStatusDanger,
            maxLines = 1,
        )
    }
}

/**
 * 急停锁存解除按钮：保留「一次手动点击 + 静止确认」既有语义。
 * 点击后等待固件 HELLO -> CLEARSTOP 回执，不做乐观置绿。
 */
@Composable
fun ClearEstopButton(
    latched: Boolean,
    pending: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    testTag: String = "shell-recovery-clear-estop",
) {
    val colors = MiBotTheme.colors
    Button(
        onClick = onClick,
        enabled = latched && !pending,
        colors = ButtonDefaults.buttonColors(
            containerColor = colors.statusDanger,
            contentColor = colors.onStatusDanger,
            disabledContainerColor = colors.statusOfflineContainer,
            disabledContentColor = colors.textMuted,
        ),
        shape = RoundedCornerShape(MiBotRadius.sm),
        contentPadding = PaddingValues(
            horizontal = if (compact) MiBotSpacing.sm else MiBotSpacing.md,
            vertical = MiBotSpacing.xxs,
        ),
        modifier = modifier
            .heightIn(min = if (compact) 34.dp else MiBotSpacing.touchMin)
            .testTag(testTag),
    ) {
        if (pending) {
            CircularProgressIndicator(
                modifier = Modifier.size(14.dp),
                strokeWidth = 2.dp,
                color = colors.onStatusDanger,
            )
            Spacer(Modifier.width(MiBotSpacing.xs))
            Text(
                text = "等待固件回执…",
                style = MiBotTheme.typography.label,
                color = colors.onStatusDanger,
                maxLines = 1,
            )
        } else {
            Text(
                text = "确认静止并解除急停",
                style = MiBotTheme.typography.label,
                color = colors.onStatusDanger,
                maxLines = 1,
            )
        }
    }
}

@Immutable
sealed interface AckActionState {
    data object Idle : AckActionState
    data object Submitting : AckActionState
    data class Confirmed(val message: String) : AckActionState
    data class Failed(val reason: String) : AckActionState
}

enum class AckButtonStyle {
    PRIMARY,
    OUTLINED,
    DANGER,
}

/**
 * 回执型写入按钮：用于标定保存、车轮降级、配网下发、地图上传等写操作。
 * 遵循数据诚实铁律：提交中禁用防连点，等真实回执后呈现确认或失败原因。
 */
@Composable
fun AckActionButton(
    label: String,
    state: AckActionState,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    submittingLabel: String = "等待回执…",
    style: AckButtonStyle = AckButtonStyle.PRIMARY,
    showInlineFeedback: Boolean = true,
    testTag: String? = null,
) {
    val colors = MiBotTheme.colors
    val busy = state is AckActionState.Submitting
    val canClick = enabled && !busy
    val btnModifier = Modifier
        .fillMaxWidth()
        .heightIn(min = MiBotSpacing.touchMin)
        .then(if (testTag != null) Modifier.testTag(testTag) else Modifier)

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(MiBotSpacing.xxs)) {
        when (style) {
            AckButtonStyle.PRIMARY -> {
                Button(
                    onClick = onClick,
                    enabled = canClick,
                    shape = RoundedCornerShape(MiBotRadius.sm),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = colors.accentPrimary,
                        contentColor = colors.onAccentPrimary,
                    ),
                    modifier = btnModifier,
                ) {
                    AckButtonLabel(busy, label, submittingLabel, colors.onAccentPrimary)
                }
            }
            AckButtonStyle.OUTLINED -> {
                OutlinedButton(
                    onClick = onClick,
                    enabled = canClick,
                    shape = RoundedCornerShape(MiBotRadius.sm),
                    border = BorderStroke(1.dp, if (canClick) colors.borderStrong else colors.borderSubtle),
                    modifier = btnModifier,
                ) {
                    AckButtonLabel(busy, label, submittingLabel, if (canClick) colors.textPrimary else colors.textMuted)
                }
            }
            AckButtonStyle.DANGER -> {
                Button(
                    onClick = onClick,
                    enabled = canClick,
                    shape = RoundedCornerShape(MiBotRadius.sm),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = colors.statusDanger,
                        contentColor = colors.onStatusDanger,
                    ),
                    modifier = btnModifier,
                ) {
                    AckButtonLabel(busy, label, submittingLabel, colors.onStatusDanger)
                }
            }
        }

        if (showInlineFeedback) {
            when (state) {
                is AckActionState.Confirmed -> Text(
                    text = state.message,
                    style = MiBotTheme.typography.caption,
                    color = colors.statusOnline,
                )
                is AckActionState.Failed -> Text(
                    text = state.reason,
                    style = MiBotTheme.typography.caption,
                    color = colors.statusDanger,
                )
                else -> Unit
            }
        }
    }
}

@Composable
private fun AckButtonLabel(
    busy: Boolean,
    label: String,
    submittingLabel: String,
    contentColor: Color,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        if (busy) {
            CircularProgressIndicator(
                modifier = Modifier.size(14.dp),
                strokeWidth = 2.dp,
                color = contentColor,
            )
            Spacer(Modifier.width(MiBotSpacing.xs))
            Text(text = submittingLabel, style = MiBotTheme.typography.label, color = contentColor, maxLines = 1)
        } else {
            Text(text = label, style = MiBotTheme.typography.label, color = contentColor, maxLines = 1)
        }
    }
}

/**
 * 高影响/不可逆操作确认弹窗（清空多步任务、删除密钥、恢复默认布局等）。
 * 严禁套在 STOP 或解除急停上。
 */
@Composable
fun ConfirmDestructiveDialog(
    title: String,
    message: String,
    confirmLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    dismissLabel: String = "取消",
) {
    val colors = MiBotTheme.colors
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.surfaceCard,
        shape = RoundedCornerShape(MiBotRadius.lg),
        title = {
            Text(
                text = title,
                style = MiBotTheme.typography.sectionTitle,
                color = colors.textPrimary,
            )
        },
        text = {
            Text(
                text = message,
                style = MiBotTheme.typography.body,
                color = colors.textSecondary,
            )
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                colors = ButtonDefaults.buttonColors(
                    containerColor = colors.statusDanger,
                    contentColor = colors.onStatusDanger,
                ),
                shape = RoundedCornerShape(MiBotRadius.sm),
            ) {
                Text(text = confirmLabel, style = MiBotTheme.typography.label)
            }
        },
        dismissButton = {
            OutlinedButton(
                onClick = onDismiss,
                shape = RoundedCornerShape(MiBotRadius.sm),
                border = BorderStroke(1.dp, colors.borderSubtle),
            ) {
                Text(text = dismissLabel, style = MiBotTheme.typography.label, color = colors.textPrimary)
            }
        },
    )
}
