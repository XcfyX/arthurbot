package dev.mibot.runtime.ui.intelligence

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.mibot.core.state.AttentionInfo
import dev.mibot.core.state.BehaviorInfo
import dev.mibot.core.state.LivingInfo
import dev.mibot.core.state.PetState
import dev.mibot.runtime.RobotViewModel
import dev.mibot.runtime.scale.ScaleRuntime
import dev.mibot.runtime.ui.design.MiBotRadius
import dev.mibot.runtime.ui.design.MiBotSpacing
import dev.mibot.runtime.ui.design.MiBotTheme
import dev.mibot.runtime.ui.design.SemanticTone
import dev.mibot.runtime.ui.design.StatusBadge
import dev.mibot.runtime.ui.design.TelemetryFreshness
import dev.mibot.runtime.ui.design.TelemetryValueTile
import dev.mibot.runtime.ui.design.WorkspaceSectionCard
import dev.mibot.runtime.ui.faceMode
import java.util.Locale

/**
 * 子页 C：体脂秤与生活态（全程只读监测，不模拟未接通的写入/编辑能力）。
 * - 左列：严格仅绑定第三轮核实的 ScaleRuntime.Ui 已暴露字段；
 * - 右列：严格仅绑定 WorldState.living（LivingState.kt）已暴露字段。
 */
@Composable
fun IntelligenceLivingScalePane(
    model: RobotViewModel,
    landscape: Boolean,
    modifier: Modifier = Modifier,
) {
    val scaleUi by model.scale.state.collectAsStateWithLifecycle()
    val world by model.world.state.collectAsStateWithLifecycle()
    val currentFaceMode = faceMode(world)

    if (landscape) {
        Row(
            modifier = modifier.testTag("intelligence-living-scale-pane"),
            horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
            ) {
                ScaleReadoutCard(ui = scaleUi)
            }
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
            ) {
                LivingReadoutCard(
                    living = world.living,
                    faceModeName = currentFaceMode.name,
                )
            }
        }
    } else {
        Column(
            modifier = modifier
                .verticalScroll(rememberScrollState())
                .testTag("intelligence-living-scale-pane"),
            verticalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
        ) {
            ScaleReadoutCard(ui = scaleUi)
            LivingReadoutCard(
                living = world.living,
                faceModeName = currentFaceMode.name,
            )
        }
    }
}

@Composable
private fun ScaleReadoutCard(ui: ScaleRuntime.Ui) {
    val colors = MiBotTheme.colors
    val statusBadge = when {
        !ui.available -> "不可用" to SemanticTone.OFFLINE
        ui.weighing -> "称重中" to SemanticTone.ACCENT
        ui.scanning -> "扫描中" to SemanticTone.ACCENT
        else -> "待机就绪" to SemanticTone.ONLINE
    }

    WorkspaceSectionCard(
        modifier = Modifier.testTag("intelligence-scale-card"),
        title = "AFU-WL 蓝牙体脂秤",
        subtitle = "称重完成自动同步并驱动 L0 脸面分屏卡与播报。",
        trailing = { StatusBadge(label = statusBadge.first, tone = statusBadge.second, leadingDot = true) },
    ) {
        if (!ui.available && !ui.unavailableReason.isNullOrBlank()) {
            Text(
                text = "不可用原因：${ui.unavailableReason}",
                style = MiBotTheme.typography.caption,
                color = colors.statusStale,
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
        ) {
            TelemetryValueTile(
                label = "最近体重",
                value = ui.lastWeightKg?.let { String.format(Locale.US, "%.1f", it) } ?: "—",
                unit = "kg",
                freshness = if (ui.lastWeightKg != null) TelemetryFreshness.FRESH else TelemetryFreshness.UNAVAILABLE,
                secondaryText = ui.lastAt ?: "尚无记录",
                emphasizeLarge = true,
                modifier = Modifier.weight(1f).testTag("intelligence-scale-weight"),
            )
            TelemetryValueTile(
                label = "最近体脂率",
                value = ui.lastFatPercent?.let { String.format(Locale.US, "%.1f", it) } ?: "—",
                unit = "%",
                freshness = if (ui.lastFatPercent != null) TelemetryFreshness.FRESH else TelemetryFreshness.UNAVAILABLE,
                secondaryText = ui.lastUserId?.let { "用户 $it" } ?: "未检出体脂或无记录",
                emphasizeLarge = true,
                modifier = Modifier.weight(1f).testTag("intelligence-scale-fat"),
            )
        }

        if (!ui.lastNarration.isNullOrBlank()) {
            Surface(
                color = colors.surfaceSunken,
                shape = RoundedCornerShape(MiBotRadius.sm),
                border = BorderStroke(1.dp, colors.borderSubtle),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(MiBotSpacing.xs),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = "最近播报" + (ui.lastNarrationSource?.let { "（来源：$it）" } ?: ""),
                        style = MiBotTheme.typography.caption,
                        color = colors.textSecondary,
                    )
                    Text(
                        text = ui.lastNarration,
                        style = MiBotTheme.typography.body,
                        color = colors.textPrimary,
                        modifier = Modifier.testTag("intelligence-scale-narration"),
                    )
                }
            }
        }

        // 趋势折线：严格绑定 weightPoints / fatPoints: List<Pair<Long, Double>>
        if (ui.weightPoints.size > 1 || ui.fatPoints.size > 1) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
            ) {
                if (ui.weightPoints.size > 1) {
                    ScaleTrendBox(
                        title = "体重趋势（${ui.weightPoints.size} 点）",
                        values = ui.weightPoints.map { it.second },
                        lineColor = colors.accentPrimary,
                        modifier = Modifier.weight(1f),
                    )
                }
                if (ui.fatPoints.size > 1) {
                    ScaleTrendBox(
                        title = "体脂趋势（${ui.fatPoints.size} 点）",
                        values = ui.fatPoints.map { it.second },
                        lineColor = colors.statusOnline,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }

        HorizontalDivider(color = colors.borderSubtle)

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "历史 ${ui.history.size} 条 · 待补传 ${ui.pending} 条 · 探测窗 ${ui.windows.size}",
                style = MiBotTheme.typography.caption,
                color = colors.textSecondary,
            )
            StatusBadge(
                label = if (ui.baselineReady) "基线就绪" else "基线未就绪",
                tone = if (ui.baselineReady) SemanticTone.ONLINE else SemanticTone.NEUTRAL,
            )
        }
        Text(
            text = "同步状态：${ui.uploadState.ifBlank { "未知" }}",
            style = MiBotTheme.typography.caption,
            color = colors.textSecondary,
        )
        if (ui.profileNote.isNotBlank()) {
            Text(
                text = "档案备注：${ui.profileNote}",
                style = MiBotTheme.typography.caption,
                color = colors.textMuted,
            )
        }
        if (!ui.message.isNullOrBlank()) {
            Text(
                text = ui.message,
                style = MiBotTheme.typography.caption,
                color = colors.textSecondary,
            )
        }
    }
}

@Composable
private fun ScaleTrendBox(
    title: String,
    values: List<Double>,
    lineColor: Color,
    modifier: Modifier = Modifier,
) {
    val colors = MiBotTheme.colors
    Surface(
        modifier = modifier,
        color = colors.surfaceSunken,
        shape = RoundedCornerShape(MiBotRadius.sm),
        border = BorderStroke(1.dp, colors.borderSubtle),
    ) {
        Column(
            modifier = Modifier.padding(MiBotSpacing.xs),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(title, style = MiBotTheme.typography.caption, color = colors.textSecondary, maxLines = 1)
            Canvas(modifier = Modifier.fillMaxWidth().height(40.dp)) {
                val lo = values.minOrNull() ?: 0.0
                val hi = values.maxOrNull() ?: 0.0
                val range = (hi - lo).coerceAtLeast(0.1)
                val path = Path()
                values.forEachIndexed { idx, v ->
                    val x = idx.toFloat() / (values.size - 1) * size.width
                    val y = size.height * (0.12f + 0.76f * (1f - ((v - lo) / range).toFloat()))
                    if (idx == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                drawPath(path, lineColor, style = Stroke(width = 2.dp.toPx()))
            }
        }
    }
}

@Composable
private fun LivingReadoutCard(
    living: LivingInfo,
    faceModeName: String,
) {
    val colors = MiBotTheme.colors
    val livingBadge = when {
        !living.enabled -> "已停用" to SemanticTone.OFFLINE
        living.paused -> "已暂停" to SemanticTone.STALE
        else -> "运行中" to SemanticTone.ONLINE
    }

    WorkspaceSectionCard(
        modifier = Modifier.testTag("intelligence-living-card"),
        title = "生活态与表情编排（只读）",
        subtitle = "性格档案：${living.personality} · 节拍 #${living.tickCount}（${living.tickLatencyMs} ms）",
        trailing = { StatusBadge(label = livingBadge.first, tone = livingBadge.second, leadingDot = true) },
    ) {
        LivingKvLine("当前表情 / 模式", "${living.face.expression.name} / $faceModeName")
        LivingKvLine("表情原因", living.face.reason)
        if (living.face.lowBattery.active) {
            LivingKvLine(
                "低电修饰层",
                "激活（强度 ${String.format(Locale.US, "%.0f%%", living.face.lowBattery.severity * 100f)}）",
            )
        }

        HorizontalDivider(color = colors.borderSubtle)

        BehaviorBlock(living.behavior)
        AttentionBlock(living.attention)

        HorizontalDivider(color = colors.borderSubtle)

        PetStateBars(living.pet)

        Spacer(Modifier.height(2.dp))
        Text(
            text = "跟踪统计：人物连续 ${living.seenPersonFrames} 帧 · 跟踪物体 ${living.trackedObjects.size} 个",
            style = MiBotTheme.typography.caption,
            color = colors.textMuted,
        )
    }
}

@Composable
private fun BehaviorBlock(behavior: BehaviorInfo) {
    LivingKvLine("当前行为", "${behavior.kind.name}（优先级 P${behavior.priority}）")
    LivingKvLine("行为原因", behavior.reason)
}

@Composable
private fun AttentionBlock(attention: AttentionInfo) {
    LivingKvLine(
        "当前注意力",
        "${attention.type.name} · ${attention.direction.name} · 强度 ${String.format(Locale.US, "%.2f", attention.strength)}",
    )
    LivingKvLine(
        "凝视向量 / 原因",
        "(${String.format(Locale.US, "%.2f", attention.gazeX)}, ${String.format(Locale.US, "%.2f", attention.gazeY)}) · ${attention.reason}",
    )
}

@Composable
private fun PetStateBars(pet: PetState) {
    val colors = MiBotTheme.colors
    val dimensions = listOf(
        "精力 Energy" to pet.energy,
        "好奇 Curiosity" to pet.curiosity,
        "社交需求 Social" to pet.socialNeed,
        "唤醒度 Arousal" to pet.arousal,
        "信心 Confidence" to pet.confidence,
        "无聊 Boredom" to pet.boredom,
    )
    Column(verticalArrangement = Arrangement.spacedBy(MiBotSpacing.xxs)) {
        Text("内在状态（PetState 六维）", style = MiBotTheme.typography.label, color = colors.textPrimary)
        dimensions.forEach { (label, raw) ->
            val clamped = raw.coerceIn(0.0, 1.0).toFloat()
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
            ) {
                Text(
                    text = label,
                    style = MiBotTheme.typography.caption,
                    color = colors.textSecondary,
                    modifier = Modifier.weight(0.42f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                LinearProgressIndicator(
                    progress = { clamped },
                    color = colors.accentPrimary,
                    trackColor = colors.surfaceSunken,
                    modifier = Modifier.weight(0.44f).height(6.dp),
                )
                Text(
                    text = String.format(Locale.US, "%.0f%%", clamped * 100f),
                    style = MiBotTheme.typography.telemetrySm,
                    color = colors.textPrimary,
                    modifier = Modifier.weight(0.14f),
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun LivingKvLine(label: String, value: String) {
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
            modifier = Modifier.padding(end = MiBotSpacing.xs),
        )
        Text(
            text = value,
            style = MiBotTheme.typography.telemetrySm,
            color = colors.textPrimary,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}