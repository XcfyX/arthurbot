package dev.mibot.runtime.ui.intelligence

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.mibot.core.personality.BodySituation
import dev.mibot.core.personality.EmbodiedGesture
import dev.mibot.core.personality.EmbodiedMoodState
import dev.mibot.runtime.RobotViewModel
import dev.mibot.runtime.voice.EdgeNeuralVoice
import dev.mibot.runtime.ui.design.*

/**
 * 子页 D：智能性格、持久记忆、具身自感知与自创技能管理。
 */
@Composable
fun IntelligencePersonalityPane(
    model: RobotViewModel,
    modifier: Modifier = Modifier,
) {
    val controller = model.personalityController
    val enabled by controller.enabled.collectAsStateWithLifecycle()
    val floorMode by controller.floorModeEnabled.collectAsStateWithLifecycle()
    val mindStatus by controller.mindStatus.collectAsStateWithLifecycle()
    val pState by controller.personalityState.collectAsStateWithLifecycle()
    val skillState by controller.skillState.collectAsStateWithLifecycle()
    val endpoint by controller.endpoint.collectAsStateWithLifecycle()
    val cloudModel by controller.model.collectAsStateWithLifecycle()
    val keyMasked by controller.keyMasked.collectAsStateWithLifecycle()
    val selectedVoice by model.speechOutput.selectedVoice.collectAsStateWithLifecycle()
    val ttsStatus by model.speechOutput.status.collectAsStateWithLifecycle()

    val colors = MiBotTheme.colors
    var chatInput by rememberSaveable { mutableStateOf("") }
    var endpointDraft by rememberSaveable(endpoint) { mutableStateOf(endpoint) }
    var modelDraft by rememberSaveable(cloudModel) { mutableStateOf(cloudModel) }
    var keyDraft by rememberSaveable { mutableStateOf("") }
    var configNotice by remember { mutableStateOf<String?>(null) }

    Column(
        modifier = modifier
            .verticalScroll(rememberScrollState())
            .testTag("intelligence-personality-pane"),
        verticalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
    ) {
        // 1. 自主心智状态与快捷对话
        WorkspaceSectionCard(
            title = "自主心智与具身状态",
            subtitle = "联网用 ${cloudModel}，断网无缝切本地兜底；连续行动完成后自主决定下次醒来时间。",
            trailing = {
                StatusBadge(
                    label = situationLabel(mindStatus.bodySituation),
                    tone = when (mindStatus.bodySituation) {
                        BodySituation.NORMAL_GROUND -> SemanticTone.ONLINE
                        BodySituation.LIFTED_OR_TILTED,
                        BodySituation.CONFINED_OR_COVERED,
                        BodySituation.OVERHEATED,
                        -> SemanticTone.DANGER
                        BodySituation.LOW_BATTERY -> SemanticTone.STALE
                        else -> SemanticTone.ACCENT
                    },
                    leadingDot = true,
                )
            },
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("启用智能性格主脑", style = MiBotTheme.typography.body, color = colors.textPrimary)
                Switch(
                    checked = enabled,
                    onCheckedChange = controller::setEnabled,
                    modifier = Modifier.testTag("personality-enable-switch"),
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("地面自由活动模式", style = MiBotTheme.typography.body, color = colors.textPrimary)
                    Text(
                        "开启后允许自主跑轮子探索；关闭时为桌面防摔模式（仍可自由说话/表情/转云台）",
                        style = MiBotTheme.typography.caption,
                        color = colors.textMuted,
                    )
                }
                Switch(
                    checked = floorMode,
                    onCheckedChange = controller::setFloorModeEnabled,
                    modifier = Modifier.testTag("personality-floor-switch"),
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "晚间勿扰（${pState.quietHours.startHour}:00–${pState.quietHours.endHour}:00）",
                    style = MiBotTheme.typography.body,
                    color = colors.textPrimary,
                )
                Switch(
                    checked = pState.quietHours.enabled,
                    onCheckedChange = {
                        controller.updateQuietHours(it, pState.quietHours.startHour, pState.quietHours.endHour)
                    },
                    modifier = Modifier.testTag("personality-quiet-switch"),
                )
            }

            HorizontalDivider(color = colors.borderSubtle)

            val wakeHint = mindStatus.nextWakeAtMs?.let { target ->
                val remain = ((target - System.currentTimeMillis()) / 1000L).coerceAtLeast(0L)
                "${remain}s 后自主醒来"
            } ?: "活动中 / 待命"
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                StatusBadge(
                    label = "情绪：${mindStatus.moodState.labelZh}",
                    tone = when (mindStatus.moodState) {
                        EmbodiedMoodState.EXCITED -> SemanticTone.ONLINE
                        EmbodiedMoodState.CURIOUS, EmbodiedMoodState.FOCUSED -> SemanticTone.ACCENT
                        EmbodiedMoodState.STARTLED -> SemanticTone.DANGER
                        EmbodiedMoodState.SLEEPY -> SemanticTone.STALE
                        EmbodiedMoodState.COZY_IDLE -> SemanticTone.OFFLINE
                    },
                    leadingDot = true,
                )
                mindStatus.activeGesture?.let { g ->
                    StatusBadge(
                        label = "动作中：${g.labelZh}",
                        tone = SemanticTone.ACCENT,
                    )
                }
            }
            Text(
                text = "当前大脑：${mindStatus.activeProvider} · 步数 ${mindStatus.continuousStep} · $wakeHint",
                style = MiBotTheme.typography.telemetrySm,
                color = colors.textSecondary,
            )
            if (mindStatus.lastThought.isNotBlank()) {
                Text(
                    text = "内心想法：${mindStatus.lastThought}",
                    style = MiBotTheme.typography.caption,
                    color = colors.textSecondary,
                )
            }
            if (!mindStatus.lastSpeech.isNullOrBlank()) {
                Surface(
                    color = colors.accentContainer.copy(alpha = if (colors.isDark) 0.45f else 0.4f),
                    shape = RoundedCornerShape(MiBotRadius.sm),
                    border = BorderStroke(1.dp, colors.accentPrimary.copy(alpha = 0.25f)),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = mindStatus.lastSpeech.orEmpty(),
                        style = MiBotTheme.typography.body,
                        color = colors.textPrimary,
                        modifier = Modifier.padding(MiBotSpacing.xs).testTag("personality-last-speech"),
                    )
                }
            }
            if (!mindStatus.lastError.isNullOrBlank()) {
                Text(
                    text = mindStatus.lastError.orEmpty(),
                    style = MiBotTheme.typography.caption,
                    color = colors.statusStale,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedTextField(
                    value = chatInput,
                    onValueChange = { chatInput = it.take(240) },
                    label = { Text("和它聊点什么") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = {
                        if (controller.onUserMessage(chatInput)) chatInput = ""
                    }),
                    modifier = Modifier.weight(1f).testTag("personality-chat-input"),
                )
                Button(
                    onClick = { if (controller.onUserMessage(chatInput)) chatInput = "" },
                    enabled = chatInput.isNotBlank(),
                    shape = RoundedCornerShape(MiBotRadius.sm),
                    modifier = Modifier.heightIn(min = MiBotSpacing.touchMin).testTag("personality-chat-send"),
                ) {
                    Text("发送")
                }
            }
            OutlinedButton(
                onClick = controller::triggerAdventureNow,
                shape = RoundedCornerShape(MiBotRadius.sm),
                modifier = Modifier.fillMaxWidth().testTag("personality-wake-now"),
            ) {
                Text("15 秒后唤醒它去自主小冒险")
            }

            HorizontalDivider(color = colors.borderSubtle)
            Text(
                text = "灵动动作快捷触发（桌面模式自动降级为纯云台+表情）",
                style = MiBotTheme.typography.caption,
                color = colors.textMuted,
            )
            EmbodiedGesture.entries.chunked(3).forEach { rowItems ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
                ) {
                    rowItems.forEach { gesture ->
                        OutlinedButton(
                            onClick = { controller.triggerGesture(gesture) },
                            shape = RoundedCornerShape(MiBotRadius.sm),
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 36.dp)
                                .testTag("personality-gesture-${gesture.wireName}"),
                        ) {
                            Text(
                                text = gesture.labelZh,
                                style = MiBotTheme.typography.caption,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }

            HorizontalDivider(color = colors.borderSubtle)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "神经语音音色（$ttsStatus）",
                    style = MiBotTheme.typography.caption,
                    color = colors.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    onClick = model::previewTtsVoice,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                    modifier = Modifier.height(28.dp).testTag("personality-tts-preview"),
                ) {
                    Text("试听音色", style = MiBotTheme.typography.caption)
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
            ) {
                EdgeNeuralVoice.entries.forEach { voice ->
                    val chosen = voice == selectedVoice
                    if (chosen) {
                        Button(
                            onClick = { model.speechOutput.selectVoice(voice) },
                            shape = RoundedCornerShape(MiBotRadius.sm),
                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp),
                            modifier = Modifier.weight(1f).heightIn(min = 34.dp).testTag("tts-voice-${voice.name}"),
                        ) {
                            Text(voice.shortLabel, style = MiBotTheme.typography.caption, maxLines = 1)
                        }
                    } else {
                        OutlinedButton(
                            onClick = { model.speechOutput.selectVoice(voice) },
                            shape = RoundedCornerShape(MiBotRadius.sm),
                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp),
                            modifier = Modifier.weight(1f).heightIn(min = 34.dp).testTag("tts-voice-${voice.name}"),
                        ) {
                            Text(voice.shortLabel, style = MiBotTheme.typography.caption, maxLines = 1)
                        }
                    }
                }
            }
        }

        // 2. Open Design 云端主脑配置
        WorkspaceSectionCard(
            title = "Open Design 云端主脑配置",
            subtitle = "密钥通过 Android KeyStore 加密保存，不落明文日志。",
            trailing = {
                StatusBadge(
                    label = if (!keyMasked.isNullOrBlank()) "已配密钥" else "未配密钥",
                    tone = if (!keyMasked.isNullOrBlank()) SemanticTone.ONLINE else SemanticTone.STALE,
                )
            },
        ) {
            OutlinedTextField(
                value = endpointDraft,
                onValueChange = { endpointDraft = it },
                label = { Text("OpenAI 兼容接口地址") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = modelDraft,
                onValueChange = { modelDraft = it },
                label = { Text("模型 ID") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = keyDraft,
                onValueChange = { keyDraft = it },
                label = { Text(if (keyMasked != null) "更新 API Key（当前 $keyMasked）" else "输入 Open Design API Key") },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth().testTag("personality-key-input"),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
            ) {
                Button(
                    onClick = {
                        val err = controller.saveCloudConfig(endpointDraft, modelDraft, keyDraft.ifBlank { null })
                        configNotice = err ?: "已保存云端性格主脑配置"
                        if (err == null) keyDraft = ""
                    },
                    shape = RoundedCornerShape(MiBotRadius.sm),
                    modifier = Modifier.weight(1f).testTag("personality-save-config"),
                ) {
                    Text("保存配置")
                }
                if (keyMasked != null) {
                    OutlinedButton(
                        onClick = {
                            controller.clearOpenDesignKey()
                            configNotice = "已清除独立密钥"
                        },
                        shape = RoundedCornerShape(MiBotRadius.sm),
                    ) {
                        Text("清除密钥")
                    }
                }
            }
            configNotice?.let {
                Text(it, style = MiBotTheme.typography.caption, color = colors.textSecondary)
            }
        }

        // 3. 演化性格档案与长期记忆
        WorkspaceSectionCard(
            title = "性格演化档案（互动 ${pState.totalInteractions} 次）",
            subtitle = pState.selfSummary,
            trailing = {
                TextButton(onClick = controller::resetPersonality) {
                    Text("重置", style = MiBotTheme.typography.caption, color = colors.statusDanger)
                }
            },
        ) {
            TraitRow("好奇心", pState.traits.curiosity)
            TraitRow("俏皮度", pState.traits.playfulness)
            TraitRow("探索胆量", pState.traits.boldness)
            TraitRow("爱聊度", pState.traits.chattiness)
            TraitRow("温暖度", pState.traits.warmth)
            TraitRow("机智吐槽", pState.traits.wit)

            if (pState.quirks.isNotEmpty()) {
                HorizontalDivider(color = colors.borderSubtle)
                Text(
                    "养成的习惯/口头禅：${pState.quirks.joinToString(" · ")}",
                    style = MiBotTheme.typography.caption,
                    color = colors.textSecondary,
                )
            }

            HorizontalDivider(color = colors.borderSubtle)
            Text(
                "本地持久记忆（${pState.memories.size} 条）",
                style = MiBotTheme.typography.label,
                color = colors.textPrimary,
            )
            if (pState.memories.isEmpty()) {
                Text("还没有记住什么，多和它聊聊或让它逛一逛吧。", style = MiBotTheme.typography.caption, color = colors.textMuted)
            } else {
                pState.memories.takeLast(12).reversed().forEach { mem ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "[${mem.category.name}] ${mem.content}",
                            style = MiBotTheme.typography.caption,
                            color = colors.textPrimary,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = { controller.forgetMemory(mem.id) }) {
                            Text("删", style = MiBotTheme.typography.caption, color = colors.textMuted)
                        }
                    }
                }
            }
        }

        // 4. 自创技能与底层能力愿望单
        WorkspaceSectionCard(
            title = "自扩展能力（自创技能 ${skillState.skills.size} · 愿望单 ${skillState.wishes.size}）",
            subtitle = "机器人可自主编排安全复合技能当场生效；超出原子能力的想法会记入愿望单。",
        ) {
            if (skillState.skills.isEmpty()) {
                Text("暂未自创技能。你可以鼓励它给自己编个新习惯或庆祝动作。", style = MiBotTheme.typography.caption, color = colors.textMuted)
            } else {
                skillState.skills.forEach { sk ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("${sk.name}（${sk.steps.size} 步 · 已触发 ${sk.runCount} 次）", style = MiBotTheme.typography.body, color = colors.textPrimary)
                            Text(sk.description, style = MiBotTheme.typography.caption, color = colors.textMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        Switch(checked = sk.enabled, onCheckedChange = { controller.setCustomSkillEnabled(sk.id, it) })
                        TextButton(onClick = { controller.removeCustomSkill(sk.id) }) {
                            Text("删", style = MiBotTheme.typography.caption, color = colors.statusDanger)
                        }
                    }
                }
            }

            if (skillState.wishes.isNotEmpty()) {
                HorizontalDivider(color = colors.borderSubtle)
                Text("底层能力愿望单", style = MiBotTheme.typography.label, color = colors.textPrimary)
                skillState.wishes.takeLast(8).reversed().forEach { w ->
                    Text(
                        text = "• ${w.title}：${w.desiredCapability}（动机：${w.motivation}）",
                        style = MiBotTheme.typography.caption,
                        color = colors.textSecondary,
                    )
                }
            }
        }
    }
}

@Composable
private fun TraitRow(label: String, value: Double) {
    val colors = MiBotTheme.colors
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
    ) {
        Text(label, style = MiBotTheme.typography.caption, color = colors.textSecondary, modifier = Modifier.width(60.dp))
        LinearProgressIndicator(
            progress = { value.toFloat().coerceIn(0f, 1f) },
            modifier = Modifier.weight(1f).height(6.dp),
        )
        Text("${(value * 100).toInt()}%", style = MiBotTheme.typography.telemetrySm, color = colors.textPrimary)
    }
}

private fun situationLabel(s: BodySituation): String = when (s) {
    BodySituation.NORMAL_GROUND -> "地面自由"
    BodySituation.NORMAL_DESK -> "桌面防摔"
    BodySituation.LIFTED_OR_TILTED -> "被抱起/倾斜"
    BodySituation.CONFINED_OR_COVERED -> "被包住/遮挡"
    BodySituation.CHARGING -> "充电陪伴"
    BodySituation.LOW_BATTERY -> "低电待机"
    BodySituation.OVERHEATED -> "过温保护"
}
