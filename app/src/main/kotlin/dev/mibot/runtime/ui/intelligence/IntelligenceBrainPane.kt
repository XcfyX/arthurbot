package dev.mibot.runtime.ui.intelligence

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.mibot.core.brain.BrainMode
import dev.mibot.core.control.ConsoleRequestGate
import dev.mibot.core.state.BrainStatus
import dev.mibot.core.state.InteractionState
import dev.mibot.runtime.RobotViewModel
import dev.mibot.runtime.diagnostics.diagnosticText
import dev.mibot.runtime.ui.design.MiBotRadius
import dev.mibot.runtime.ui.design.MiBotSegmentedBar
import dev.mibot.runtime.ui.design.MiBotSpacing
import dev.mibot.runtime.ui.design.MiBotTheme
import dev.mibot.runtime.ui.design.SemanticTone
import dev.mibot.runtime.ui.design.StatusBadge
import dev.mibot.runtime.ui.design.WorkspaceSectionCard
import dev.mibot.runtime.ui.shell.MaintenanceSection
import dev.mibot.runtime.ui.shell.ShellNavigator

/**
 * 子页 A：对话与大脑。
 * - 左列（横屏 58%）：文本/语音输入、最近对话、模型反馈（明示不代表动作已执行）；
 * - 右列（横屏 42%）：BrainMode 切换、本地服务启停、云端调用只读摘要（编辑位归维护页）、语音播报状态位。
 * 注：TtsQueue 未对外暴露 UI StateFlow，语音播报状态仅绑定 world.interaction.interactionState，不虚构队列明细。
 */
@Composable
fun IntelligenceBrainPane(
    model: RobotViewModel,
    navigator: ShellNavigator,
    landscape: Boolean,
    modifier: Modifier = Modifier,
) {
    val world by model.world.state.collectAsStateWithLifecycle()
    val service by model.brainServiceState.collectAsStateWithLifecycle()
    val local by model.localEnabled.collectAsStateWithLifecycle()
    val wanted by model.localRequested.collectAsStateWithLifecycle()
    val preparing by model.brainConnecting.collectAsStateWithLifecycle()
    val mode by model.brainMode.collectAsStateWithLifecycle()
    val configSnapshot by model.configState.state.collectAsStateWithLifecycle()
    val cloudModel by model.cloudModel.collectAsStateWithLifecycle()
    val cloudRoute by model.cloudRouteState.collectAsStateWithLifecycle()
    val cloudCall by model.cloudCallState.collectAsStateWithLifecycle()

    var command by rememberSaveable { mutableStateOf("") }
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current

    val gate = ConsoleRequestGate.evaluate(
        command,
        world,
        wanted || mode != BrainMode.LOCAL,
        local || mode != BrainMode.LOCAL,
        preparing,
    )
    val send = {
        if (model.submitConsole(command)) {
            command = ""
            focus.clearFocus()
            keyboard?.hide()
        }
    }

    val dialogueCard: @Composable (Modifier) -> Unit = { cardModifier ->
        BrainDialogueCard(
            command = command,
            onCommandChange = { command = it.take(240) },
            onSend = send,
            onListen = model::listen,
            gate = gate,
            mode = mode,
            localWanted = wanted,
            world = world,
            modifier = cardModifier,
        )
    }

    val controlColumn: @Composable (Modifier) -> Unit = { colModifier ->
        Column(
            modifier = colModifier.verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
        ) {
            BrainRoutingCard(
                mode = mode,
                brainStatus = world.brain.status,
                provider = world.brain.provider,
                modelName = world.brain.modelName ?: cloudModel,
                preparing = preparing,
                localEnabled = local,
                serviceState = service.state.name,
                serviceDetail = diagnosticText(service.detail.orEmpty()),
                hasActiveTask = world.task.currentTask != null,
                cloudConfigured = configSnapshot.cloudKeyPresent,
                onSelectMode = { next ->
                    if (next == BrainMode.CLOUD && !configSnapshot.cloudKeyPresent) {
                        model.notice.value = "仅云端模式需要先在「维护 → AI 与云端配置」保存 API Key"
                    } else {
                        model.setBrainMode(next)
                    }
                },
                onStartLocal = { model.enableLocal(true) },
                onCancelRequest = model::stop,
                onUseMock = { model.enableLocal(false) },
            )

            BrainCloudSummaryCard(
                keyPresent = configSnapshot.cloudKeyPresent,
                keyMasked = configSnapshot.cloudKeyMasked,
                routeProvider = cloudRoute.provider,
                routeModel = cloudRoute.model,
                routeState = cloudRoute.state.toString(),
                fallbackReason = cloudRoute.fallbackReason,
                callOutcome = cloudCall.outcome,
                callLatencyMs = cloudCall.latencyMs,
                callTotalTokens = cloudCall.totalTokens,
                mode = mode,
                onOpenCloudConfig = { navigator.openMaintenance(MaintenanceSection.AI_CONFIG) },
            )

            SpeechStatusSlotCard(
                interactionState = world.interaction.interactionState,
                userSpeaking = world.interaction.userSpeaking,
            )
        }
    }

    if (landscape) {
        Row(
            modifier = modifier.testTag("intelligence-brain-pane"),
            horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
        ) {
            dialogueCard(Modifier.weight(0.56f).fillMaxHeight())
            controlColumn(Modifier.weight(0.44f).fillMaxHeight())
        }
    } else {
        Column(
            modifier = modifier
                .verticalScroll(rememberScrollState())
                .testTag("intelligence-brain-pane"),
            verticalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
        ) {
            dialogueCard(Modifier.fillMaxWidth())
            BrainRoutingCard(
                mode = mode,
                brainStatus = world.brain.status,
                provider = world.brain.provider,
                modelName = world.brain.modelName ?: cloudModel,
                preparing = preparing,
                localEnabled = local,
                serviceState = service.state.name,
                serviceDetail = diagnosticText(service.detail.orEmpty()),
                hasActiveTask = world.task.currentTask != null,
                cloudConfigured = configSnapshot.cloudKeyPresent,
                onSelectMode = { next ->
                    if (next == BrainMode.CLOUD && !configSnapshot.cloudKeyPresent) {
                        model.notice.value = "仅云端模式需要先在「维护 → AI 与云端配置」保存 API Key"
                    } else {
                        model.setBrainMode(next)
                    }
                },
                onStartLocal = { model.enableLocal(true) },
                onCancelRequest = model::stop,
                onUseMock = { model.enableLocal(false) },
            )
            BrainCloudSummaryCard(
                keyPresent = configSnapshot.cloudKeyPresent,
                keyMasked = configSnapshot.cloudKeyMasked,
                routeProvider = cloudRoute.provider,
                routeModel = cloudRoute.model,
                routeState = cloudRoute.state.toString(),
                fallbackReason = cloudRoute.fallbackReason,
                callOutcome = cloudCall.outcome,
                callLatencyMs = cloudCall.latencyMs,
                callTotalTokens = cloudCall.totalTokens,
                mode = mode,
                onOpenCloudConfig = { navigator.openMaintenance(MaintenanceSection.AI_CONFIG) },
            )
            SpeechStatusSlotCard(
                interactionState = world.interaction.interactionState,
                userSpeaking = world.interaction.userSpeaking,
            )
        }
    }
}

@Composable
private fun BrainDialogueCard(
    command: String,
    onCommandChange: (String) -> Unit,
    onSend: () -> Unit,
    onListen: () -> Unit,
    gate: ConsoleRequestGate.Result,
    mode: BrainMode,
    localWanted: Boolean,
    world: dev.mibot.core.state.WorldState,
    modifier: Modifier = Modifier,
) {
    val colors = MiBotTheme.colors
    val listening = world.interaction.interactionState == InteractionState.LISTENING
    val sendEnabled = gate == ConsoleRequestGate.Result.ALLOW || gate == ConsoleRequestGate.Result.STOP

    WorkspaceSectionCard(
        modifier = modifier.testTag("intelligence-dialogue-card"),
        title = "和 MiBot 对话",
        subtitle = "语音与文本请求由 Brain 与 Runtime 联合处理（上限 240 字）。",
        trailing = {
            StatusBadge(
                label = interactionLabel(world.interaction.interactionState),
                tone = when (world.interaction.interactionState) {
                    InteractionState.LISTENING,
                    InteractionState.THINKING,
                    InteractionState.SPEAKING,
                    -> SemanticTone.ACCENT
                    InteractionState.ATTENDING -> SemanticTone.ONLINE
                    InteractionState.IDLE -> SemanticTone.NEUTRAL
                },
                leadingDot = true,
            )
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f, fill = false)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
        ) {
            if (world.interaction.lastUserText.isNotBlank()) {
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
                        Text("最近输入", style = MiBotTheme.typography.caption, color = colors.textMuted)
                        Text(
                            text = world.interaction.lastUserText,
                            style = MiBotTheme.typography.body,
                            color = colors.textPrimary,
                            modifier = Modifier.testTag("intelligence-last-user"),
                        )
                    }
                }
            }

            if (world.interaction.lastRobotText.isNotBlank()) {
                Surface(
                    color = colors.accentContainer.copy(alpha = if (colors.isDark) 0.5f else 0.45f),
                    shape = RoundedCornerShape(MiBotRadius.sm),
                    border = BorderStroke(1.dp, colors.accentPrimary.copy(alpha = 0.28f)),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(MiBotSpacing.xs),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text("MiBot 回复", style = MiBotTheme.typography.caption, color = colors.accentPrimary)
                        Text(
                            text = world.interaction.lastRobotText,
                            style = MiBotTheme.typography.body,
                            color = colors.textPrimary,
                            modifier = Modifier.testTag("intelligence-last-reply"),
                        )
                    }
                }
            }

            world.interaction.brainFeedback?.let { fb ->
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
                            text = "模型反馈 · ${fb.mode.name}（反馈不代表动作已执行）",
                            style = MiBotTheme.typography.caption,
                            color = colors.textSecondary,
                        )
                        if (fb.text.isNotBlank()) {
                            Text(
                                text = fb.text,
                                style = MiBotTheme.typography.body,
                                color = colors.textPrimary,
                                modifier = Modifier.testTag("intelligence-brain-feedback"),
                            )
                        }
                    }
                }
            }

            if (world.interaction.lastUserText.isBlank() &&
                world.interaction.lastRobotText.isBlank() &&
                world.interaction.brainFeedback == null
            ) {
                Text(
                    text = "暂无对话记录。点击下方「语音」或输入文本开始交互。",
                    style = MiBotTheme.typography.caption,
                    color = colors.textMuted,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "当前技能：${world.task.currentSkill ?: "无运行中任务"}",
                    style = MiBotTheme.typography.caption,
                    color = colors.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                world.task.phase?.let { phase ->
                    StatusBadge(label = phase.name, tone = SemanticTone.NEUTRAL)
                }
            }

            if (world.safety.motionStopLatch) {
                Text(
                    text = "STOP 已锁存；对话请求仍受 Runtime 安全校验约束。",
                    style = MiBotTheme.typography.caption,
                    color = colors.statusDanger,
                )
            }
        }

        HorizontalDivider(color = colors.borderSubtle)

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
        ) {
            OutlinedButton(
                onClick = onListen,
                shape = RoundedCornerShape(MiBotRadius.sm),
                contentPadding = PaddingValues(horizontal = MiBotSpacing.sm, vertical = 0.dp),
                modifier = Modifier.heightIn(min = MiBotSpacing.touchMin).testTag("intelligence-voice-listen"),
            ) {
                Text(
                    text = if (listening) "聆听中…" else "语音",
                    style = MiBotTheme.typography.label,
                    color = if (listening) colors.accentPrimary else colors.textPrimary,
                )
            }
            OutlinedTextField(
                value = command,
                onValueChange = onCommandChange,
                label = {
                    Text(if (mode == BrainMode.LOCAL && !localWanted) "输入演示请求" else "输入请求（≤240字）")
                },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { if (sendEnabled) onSend() }),
                modifier = Modifier.weight(1f).testTag("intelligence-command-input"),
            )
            Button(
                onClick = onSend,
                enabled = sendEnabled,
                shape = RoundedCornerShape(MiBotRadius.sm),
                modifier = Modifier.heightIn(min = MiBotSpacing.touchMin).testTag("intelligence-command-send"),
            ) {
                Text("发送", style = MiBotTheme.typography.label)
            }
        }

        val hintText = when (gate) {
            ConsoleRequestGate.Result.PREPARING -> "本地服务准备中；可等待或取消，不会自动切换演示。"
            ConsoleRequestGate.Result.LOCAL_UNAVAILABLE -> "本地 Brain 未就绪；请启动本地服务或显式切 Mock 演示。"
            ConsoleRequestGate.Result.BUSY -> "当前请求执行中，请先取消请求。"
            ConsoleRequestGate.Result.TOO_LONG -> "请求上限为 240 字。"
            ConsoleRequestGate.Result.BACKGROUND -> "App 不在前台，无法发送请求。"
            else -> ""
        }
        if (hintText.isNotBlank()) {
            Text(
                text = hintText,
                style = MiBotTheme.typography.caption,
                color = colors.textSecondary,
                modifier = Modifier.testTag("intelligence-gate-hint"),
            )
        }
    }
}

@Composable
private fun BrainRoutingCard(
    mode: BrainMode,
    brainStatus: BrainStatus,
    provider: String,
    modelName: String,
    preparing: Boolean,
    localEnabled: Boolean,
    serviceState: String,
    serviceDetail: String,
    hasActiveTask: Boolean,
    cloudConfigured: Boolean,
    onSelectMode: (BrainMode) -> Unit,
    onStartLocal: () -> Unit,
    onCancelRequest: () -> Unit,
    onUseMock: () -> Unit,
) {
    val colors = MiBotTheme.colors
    val statusBadge = when {
        preparing -> "准备中" to SemanticTone.ACCENT
        brainStatus == BrainStatus.ERROR -> "异常" to SemanticTone.DANGER
        brainStatus == BrainStatus.UNAVAILABLE -> "不可用" to SemanticTone.STALE
        mode == BrainMode.CLOUD -> "仅云端" to SemanticTone.ONLINE
        mode == BrainMode.AUTO -> "自动路由" to SemanticTone.ONLINE
        localEnabled -> "本地就绪" to SemanticTone.ONLINE
        else -> "待启用" to SemanticTone.OFFLINE
    }

    WorkspaceSectionCard(
        modifier = Modifier.testTag("intelligence-brain-routing"),
        title = "大脑推理与模式",
        subtitle = "$provider / $modelName",
        trailing = { StatusBadge(label = statusBadge.first, tone = statusBadge.second, leadingDot = true) },
    ) {
        MiBotSegmentedBar(
            items = listOf(BrainMode.LOCAL, BrainMode.AUTO, BrainMode.CLOUD),
            selected = mode,
            labelOf = {
                when (it) {
                    BrainMode.LOCAL -> "仅本地"
                    BrainMode.AUTO -> "自动路由"
                    BrainMode.CLOUD -> "仅云端"
                }
            },
            onSelect = onSelectMode,
            tagOf = { "intelligence-brain-mode-${it.name.lowercase()}" },
            modifier = Modifier.fillMaxWidth(),
        )

        Text(
            text = when {
                preparing -> "本地服务：$serviceState${if (serviceDetail.isNotBlank()) " · $serviceDetail" else ""}"
                localEnabled -> "本地 llama-server 已就绪"
                else -> "本地模型未就绪（当前为 ${brainStatus.name}）"
            },
            style = MiBotTheme.typography.caption,
            color = colors.textSecondary,
        )

        if (preparing) {
            LinearProgressIndicator(
                modifier = Modifier.fillMaxWidth().testTag("intelligence-brain-progress"),
            )
        }

        if (mode == BrainMode.CLOUD && !cloudConfigured) {
            Text(
                text = "尚未配置云端 API Key，仅云端模式不可用。",
                style = MiBotTheme.typography.caption,
                color = colors.statusStale,
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
        ) {
            OutlinedButton(
                onClick = onStartLocal,
                enabled = !preparing,
                shape = RoundedCornerShape(MiBotRadius.sm),
                contentPadding = PaddingValues(horizontal = MiBotSpacing.xs, vertical = 0.dp),
                modifier = Modifier.weight(1f).height(36.dp).testTag("intelligence-brain-start-local"),
            ) {
                Text("启动本地", style = MiBotTheme.typography.label, maxLines = 1)
            }
            // 目标取消语义：非红底急停
            OutlinedButton(
                onClick = onCancelRequest,
                enabled = preparing || hasActiveTask,
                shape = RoundedCornerShape(MiBotRadius.sm),
                contentPadding = PaddingValues(horizontal = MiBotSpacing.xs, vertical = 0.dp),
                modifier = Modifier.weight(1f).height(36.dp).testTag("intelligence-brain-cancel"),
            ) {
                Text("取消请求", style = MiBotTheme.typography.label, maxLines = 1)
            }
            TextButton(
                onClick = onUseMock,
                contentPadding = PaddingValues(horizontal = MiBotSpacing.xs, vertical = 0.dp),
                modifier = Modifier.height(36.dp).testTag("intelligence-brain-mock"),
            ) {
                Text("Mock 演示", style = MiBotTheme.typography.caption)
            }
        }
    }
}

@Composable
private fun BrainCloudSummaryCard(
    keyPresent: Boolean,
    keyMasked: String?,
    routeProvider: String,
    routeModel: String?,
    routeState: String,
    fallbackReason: String?,
    callOutcome: String,
    callLatencyMs: Long?,
    callTotalTokens: Long?,
    mode: BrainMode,
    onOpenCloudConfig: () -> Unit,
) {
    val colors = MiBotTheme.colors
    WorkspaceSectionCard(
        modifier = Modifier.testTag("intelligence-cloud-summary"),
        title = "云端调用摘要",
        trailing = {
            TextButton(
                onClick = onOpenCloudConfig,
                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                modifier = Modifier.height(30.dp).testTag("intelligence-cloud-open-config"),
            ) {
                Text("配置模型 →", style = MiBotTheme.typography.label, color = colors.accentPrimary)
            }
        },
    ) {
        val keyLabel = when {
            !keyMasked.isNullOrBlank() -> "已保存（$keyMasked）"
            keyPresent -> "已保存"
            else -> "未设置"
        }
        Text(
            text = "密钥：$keyLabel · 路由：$routeProvider / ${routeModel ?: "未知"}（$routeState）",
            style = MiBotTheme.typography.caption,
            color = colors.textSecondary,
        )
        Text(
            text = "最近调用：$callOutcome · 耗时 ${callLatencyMs?.let { "${it} ms" } ?: "—"} · Token ${callTotalTokens ?: "—"}",
            style = MiBotTheme.typography.telemetrySm,
            color = colors.textPrimary,
        )
        if (!fallbackReason.isNullOrBlank()) {
            Text(
                text = "回退原因：$fallbackReason",
                style = MiBotTheme.typography.caption,
                color = colors.statusStale,
            )
        }
        Text(
            text = if (mode == BrainMode.AUTO) "自动模式按设置回退本地；详细地址与密钥在「维护 → AI 与云端配置」管理。"
            else "详细地址、超时、回退开关与连通性测试位于「维护 → AI 与云端配置」。",
            style = MiBotTheme.typography.caption,
            color = colors.textMuted,
        )
    }
}

@Composable
private fun SpeechStatusSlotCard(
    interactionState: InteractionState,
    userSpeaking: Boolean,
) {
    val colors = MiBotTheme.colors
    WorkspaceSectionCard(
        modifier = Modifier.testTag("intelligence-speech-slot"),
        title = "语音输入与播报态",
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "当前交互：${interactionLabel(interactionState)}",
                style = MiBotTheme.typography.body,
                color = colors.textPrimary,
            )
            StatusBadge(
                label = when {
                    interactionState == InteractionState.SPEAKING -> "播报中"
                    userSpeaking -> "收音中"
                    else -> "待机"
                },
                tone = when {
                    interactionState == InteractionState.SPEAKING || userSpeaking -> SemanticTone.ACCENT
                    else -> SemanticTone.NEUTRAL
                },
            )
        }
        Spacer(Modifier.height(2.dp))
        Text(
            text = "播报队列明细暂未对外暴露状态流；待云端 TTS 立项接入后在此展示队列与音色状态。",
            style = MiBotTheme.typography.caption,
            color = colors.textMuted,
        )
    }
}

private fun interactionLabel(state: InteractionState): String = when (state) {
    InteractionState.IDLE -> "空闲"
    InteractionState.ATTENDING -> "关注中"
    InteractionState.LISTENING -> "聆听中"
    InteractionState.THINKING -> "思考中"
    InteractionState.SPEAKING -> "播报中"
}