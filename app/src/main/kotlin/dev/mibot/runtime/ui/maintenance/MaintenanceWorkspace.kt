package dev.mibot.runtime.ui.maintenance

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.mibot.runtime.RobotViewModel
import dev.mibot.runtime.ui.design.MiBotRadius
import dev.mibot.runtime.ui.design.MiBotSegmentedBar
import dev.mibot.runtime.ui.design.MiBotSpacing
import dev.mibot.runtime.ui.design.MiBotTheme
import dev.mibot.runtime.ui.design.MiBotThemeMode
import dev.mibot.runtime.ui.shell.MaintenanceSection
import dev.mibot.runtime.ui.shell.ShellNavigator

/**
 * 维护模块入口（3 分类，与 ShellNavigator.maintenanceSection 双向联动，支持跨模块深链直达）：
 * - 车体硬件与标定：车轮降级唯一编辑位、运动参数标定（归宿原孤儿 MiBotCalibrationExperience）、深度遥测；
 * - AI 与云端配置：云端大模型唯一编辑位、本地 llama-server 诊断；
 * - 系统、外观与日志：浅/深主题切换、恢复默认布局、导航管理员令牌、日志/诊断导出与独立更新器入口。
 * 按冻结裁定 03-A.12，不包含 FaceReview 入口。
 */
@Composable
fun MaintenanceWorkspace(
    model: RobotViewModel,
    nowMs: Long,
    navigator: ShellNavigator,
    themeMode: MiBotThemeMode,
    onThemeModeChange: (MiBotThemeMode) -> Unit,
    modifier: Modifier = Modifier,
) {
    val selected = navigator.maintenanceSection
    val colors = MiBotTheme.colors

    val detailHost: @Composable (Modifier) -> Unit = { hostModifier ->
        Box(modifier = hostModifier) {
            when (selected) {
                MaintenanceSection.HARDWARE -> MaintenanceHardwarePane(
                    model = model,
                    nowMs = nowMs,
                    modifier = Modifier.fillMaxSize(),
                )
                MaintenanceSection.AI_CONFIG -> MaintenanceAiConfigPane(
                    model = model,
                    modifier = Modifier.fillMaxSize(),
                )
                MaintenanceSection.SYSTEM -> MaintenanceSystemPane(
                    model = model,
                    themeMode = themeMode,
                    onThemeModeChange = onThemeModeChange,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .padding(MiBotSpacing.xs)
            .testTag("maintenance-workspace"),
    ) {
        val isLandscape = maxWidth > maxHeight * 1.25f

        if (isLandscape) {
            Row(
                modifier = Modifier.fillMaxSize(),
                horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
            ) {
                Surface(
                    modifier = Modifier.width(156.dp).fillMaxHeight(),
                    color = colors.surfaceCard,
                    shape = RoundedCornerShape(MiBotRadius.md),
                    border = BorderStroke(1.dp, colors.borderSubtle),
                ) {
                    Column(
                        modifier = Modifier.padding(MiBotSpacing.xs),
                        verticalArrangement = Arrangement.spacedBy(MiBotSpacing.xxs),
                    ) {
                        Text(
                            text = "维护分类",
                            style = MiBotTheme.typography.caption,
                            color = colors.textMuted,
                            modifier = Modifier.padding(horizontal = MiBotSpacing.xs, vertical = MiBotSpacing.xxs),
                        )
                        MaintenanceSection.entries.forEach { section ->
                            val isSelected = section == selected
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(MiBotRadius.sm))
                                    .background(if (isSelected) colors.accentContainer else Color.Transparent)
                                    .clickable { navigator.openMaintenance(section) }
                                    .padding(horizontal = MiBotSpacing.xs, vertical = 10.dp)
                                    .testTag("maintenance-nav-${section.tagKey}"),
                            ) {
                                Text(
                                    text = section.label,
                                    style = MiBotTheme.typography.label,
                                    color = if (isSelected) colors.accentPrimary else colors.textPrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
                detailHost(Modifier.weight(1f).fillMaxHeight())
            }
        } else {
            Column(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
            ) {
                MiBotSegmentedBar(
                    items = MaintenanceSection.entries,
                    selected = selected,
                    labelOf = {
                        when (it) {
                            MaintenanceSection.HARDWARE -> "硬件与标定"
                            MaintenanceSection.AI_CONFIG -> "AI 与云端"
                            MaintenanceSection.SYSTEM -> "系统与日志"
                        }
                    },
                    onSelect = { navigator.openMaintenance(it) },
                    tagOf = { "maintenance-nav-${it.tagKey}" },
                    modifier = Modifier.fillMaxWidth(),
                )
                detailHost(Modifier.fillMaxWidth().weight(1f))
            }
        }
    }
}