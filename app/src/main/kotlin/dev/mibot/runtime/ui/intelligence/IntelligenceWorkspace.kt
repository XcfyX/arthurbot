package dev.mibot.runtime.ui.intelligence

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import dev.mibot.runtime.RobotViewModel
import dev.mibot.runtime.ui.design.MiBotSegmentedBar
import dev.mibot.runtime.ui.design.MiBotSpacing
import dev.mibot.runtime.ui.shell.ShellNavigator

enum class IntelligenceTab(val label: String, val tagKey: String) {
    PERSONALITY("性格", "personality"),
    BRAIN("对话", "brain"),
    VISION("视觉", "vision"),
    LIVING_SCALE("生活", "living-scale"),
}

private const val PREF_FILE = "mibot-ui-v1"
private const val KEY_INTELLIGENCE_TAB = "intelligence-tab"

/**
 * 智能模块入口（无深层返回栈）：
 * - 默认进入「性格」（Open Design 4.1 eco 主脑 + 自主行动）；
 * - 自主探索已统一收口至「操控 → 探索」；
 * - 视觉测距已由激光雷达接管，大模型发消息时按需单帧拍照，MiDaS 深度默认关闭。
 */
@Composable
fun IntelligenceWorkspace(
    model: RobotViewModel,
    nowMs: Long,
    navigator: ShellNavigator,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences(PREF_FILE, 0) }
    var selectedTab by remember {
        mutableStateOf(
            runCatching {
                IntelligenceTab.valueOf(
                    prefs.getString(KEY_INTELLIGENCE_TAB, IntelligenceTab.PERSONALITY.name)!!,
                )
            }.getOrDefault(IntelligenceTab.PERSONALITY),
        )
    }

    LaunchedEffect(selectedTab) {
        prefs.edit().putString(KEY_INTELLIGENCE_TAB, selectedTab.name).apply()
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .padding(MiBotSpacing.xs)
            .testTag("intelligence-workspace"),
    ) {
        val isLandscape = maxWidth > maxHeight * 1.25f

        Column(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
        ) {
            MiBotSegmentedBar(
                items = IntelligenceTab.entries,
                selected = selectedTab,
                labelOf = { it.label },
                onSelect = { selectedTab = it },
                tagOf = { "intelligence-tab-${it.tagKey}" },
                modifier = Modifier.fillMaxWidth(),
            )

            Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
                when (selectedTab) {
                    IntelligenceTab.PERSONALITY -> IntelligencePersonalityPane(
                        model = model,
                        modifier = Modifier.fillMaxSize(),
                    )
                    IntelligenceTab.BRAIN -> IntelligenceBrainPane(
                        model = model,
                        navigator = navigator,
                        landscape = isLandscape,
                        modifier = Modifier.fillMaxSize(),
                    )
                    IntelligenceTab.VISION -> IntelligenceVisionPane(
                        model = model,
                        nowMs = nowMs,
                        landscape = isLandscape,
                        modifier = Modifier.fillMaxSize(),
                    )
                    IntelligenceTab.LIVING_SCALE -> IntelligenceLivingScalePane(
                        model = model,
                        landscape = isLandscape,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
    }
}