package dev.mibot.runtime.ui.maintenance

import android.app.Activity
import android.view.WindowManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.mibot.core.brain.BrainMode
import dev.mibot.core.brain.CloudModels
import dev.mibot.runtime.RobotViewModel
import dev.mibot.runtime.config.SettingsCatalog
import dev.mibot.runtime.diagnostics.diagnosticText
import dev.mibot.runtime.ui.design.AckActionButton
import dev.mibot.runtime.ui.design.AckActionState
import dev.mibot.runtime.ui.design.ConfirmDestructiveDialog
import dev.mibot.runtime.ui.design.MiBotRadius
import dev.mibot.runtime.ui.design.MiBotSegmentedBar
import dev.mibot.runtime.ui.design.MiBotSpacing
import dev.mibot.runtime.ui.design.MiBotTheme
import dev.mibot.runtime.ui.design.SemanticTone
import dev.mibot.runtime.ui.design.StatusBadge
import dev.mibot.runtime.ui.design.WorkspaceSectionCard

/**
 * 维护分类 B：AI 与云端配置。
 * - 卡 1：云端大模型唯一编辑位（合并原 V1CloudModelCard 与 RobotIntelligencePage 表单，支持自定义 URL/Model/超时/回退、录屏保护、连通性测试与删除确认）；
 * - 卡 2：本地 llama-server 服务诊断与重启。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MaintenanceAiConfigPane(
    model: RobotViewModel,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val colors = MiBotTheme.colors

    val configSnapshot by model.configState.state.collectAsStateWithLifecycle()
    val baseUrlState by model.cloudBaseUrl.collectAsStateWithLifecycle()
    val cloudModelState by model.cloudModel.collectAsStateWithLifecycle()
    val timeoutState by model.cloudTimeoutSeconds.collectAsStateWithLifecycle()
    val fallbackState by model.cloudFallback.collectAsStateWithLifecycle()
    val cloudTest by model.cloudTestResult.collectAsStateWithLifecycle()
    val cloudCall by model.cloudCallState.collectAsStateWithLifecycle()
    val cloudRoute by model.cloudRouteState.collectAsStateWithLifecycle()
    val brainMode by model.brainMode.collectAsStateWithLifecycle()
    val service by model.brainServiceState.collectAsStateWithLifecycle()
    val localEnabled by model.localEnabled.collectAsStateWithLifecycle()
    val localRequested by model.localRequested.collectAsStateWithLifecycle()
    val preparing by model.brainConnecting.collectAsStateWithLifecycle()

    var baseUrl by rememberSaveable(baseUrlState) { mutableStateOf(baseUrlState) }
    var modelId by rememberSaveable(cloudModelState) { mutableStateOf(cloudModelState) }
    var timeoutText by remember(timeoutState) { mutableStateOf(timeoutState.toString()) }
    var fallbackEnabled by remember(fallbackState) { mutableStateOf(fallbackState) }
    var apiKey by remember { mutableStateOf("") }
    var saveState by remember { mutableStateOf<AckActionState>(AckActionState.Idle) }
    var showForgetDialog by remember { mutableStateOf(false) }

    // 输入 API Key 期间启用 FLAG_SECURE 防录屏/截屏
    DisposableEffect(apiKey.isNotEmpty()) {
        val window = (context as? Activity)?.window
        val added = apiKey.isNotEmpty() &&
            window?.attributes?.flags?.and(WindowManager.LayoutParams.FLAG_SECURE) == 0
        if (added) window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose { if (added) window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
    }

    val keyPresent = configSnapshot.cloudKeyPresent
    val keyLabel = when {
        !configSnapshot.cloudKeyMasked.isNullOrBlank() -> "已保存（${configSnapshot.cloudKeyMasked}）"
        keyPresent -> "已保存"
        else -> "未保存"
    }

    Column(
        modifier = modifier
            .verticalScroll(rememberScrollState())
            .testTag("maintenance-ai-pane"),
        verticalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
    ) {
        WorkspaceSectionCard(
            modifier = Modifier.testTag("maintenance-cloud-config-card"),
            title = "云端大模型配置（OpenAI 兼容）",
            subtitle = "全 App 唯一配置位；保存后立即热更新 provider，无需重启 App。",
            trailing = {
                StatusBadge(
                    label = if (keyPresent) "密钥已存" else "未配密钥",
                    tone = if (keyPresent) SemanticTone.ONLINE else SemanticTone.OFFLINE,
                )
            },
        ) {
            Text(
                text = "当前密钥：$keyLabel · 最近调用：${cloudCall.outcome} · 耗时 ${
                    cloudCall.latencyMs?.let { "${it} ms" } ?: "—"
                } · Token ${cloudCall.totalTokens ?: "—"}",
                style = MiBotTheme.typography.caption,
                color = colors.textSecondary,
                modifier = Modifier.testTag("maintenance-cloud-key-state"),
            )

            OutlinedTextField(
                value = baseUrl,
                onValueChange = { baseUrl = it.take(300) },
                label = { Text("Base URL（如 https://api.openai.com/v1）") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().testTag("maintenance-cloud-url"),
            )
            OutlinedTextField(
                value = modelId,
                onValueChange = { modelId = it.take(128) },
                label = { Text("模型 ID（可自由填写）") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().testTag("maintenance-cloud-model"),
            )

            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                CloudModels.verified.forEach { preset ->
                    FilterChip(
                        selected = modelId == preset,
                        onClick = { modelId = preset },
                        label = { Text(preset, style = MiBotTheme.typography.caption) },
                        modifier = Modifier.testTag("maintenance-cloud-preset-$preset"),
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.sm),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedTextField(
                    value = timeoutText,
                    onValueChange = { timeoutText = it.filter(Char::isDigit).take(2) },
                    label = { Text("超时（3–60 秒）") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.weight(0.85f).testTag("maintenance-cloud-timeout"),
                )
                Row(
                    modifier = Modifier.weight(1.15f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text("云端失败回退本地", style = MiBotTheme.typography.body, color = colors.textPrimary)
                    Switch(
                        checked = fallbackEnabled,
                        onCheckedChange = { fallbackEnabled = it },
                        modifier = Modifier.testTag("maintenance-cloud-fallback"),
                    )
                }
            }

            OutlinedTextField(
                value = apiKey,
                onValueChange = { apiKey = it.take(512) },
                label = { Text("API Key（留空保留已存密钥；输入时启用防录屏）") },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                modifier = Modifier.fillMaxWidth().testTag("maintenance-cloud-key"),
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
            ) {
                AckActionButton(
                    label = "保存并生效",
                    state = saveState,
                    showInlineFeedback = false,
                    testTag = "maintenance-cloud-save",
                    onClick = {
                        val timeout = (timeoutText.toIntOrNull() ?: 10).coerceIn(3, 60)
                        timeoutText = timeout.toString()
                        val updates = mutableMapOf(
                            SettingsCatalog.KEY_CLOUD_BASE_URL to baseUrl.trim(),
                            SettingsCatalog.KEY_CLOUD_MODEL to modelId.trim(),
                            SettingsCatalog.KEY_CLOUD_TIMEOUT to timeout.toString(),
                            SettingsCatalog.KEY_CLOUD_FALLBACK to fallbackEnabled.toString(),
                        )
                        if (apiKey.isNotBlank()) {
                            updates[SettingsCatalog.KEY_CLOUD_API_KEY] = apiKey
                        }
                        val result = model.configState.apply(updates)
                        if (result.errors.isEmpty()) {
                            apiKey = ""
                            focus.clearFocus()
                            keyboard?.hide()
                            saveState = AckActionState.Confirmed("云端配置已保存并立即生效")
                        } else {
                            saveState = AckActionState.Failed(result.errors.joinToString("；"))
                        }
                    },
                    modifier = Modifier.weight(1f),
                )
                OutlinedButton(
                    onClick = { model.testCloudConnection(apiKey.takeIf { it.isNotBlank() }) },
                    shape = RoundedCornerShape(MiBotRadius.sm),
                    modifier = Modifier.weight(0.9f).height(44.dp).testTag("maintenance-cloud-test"),
                ) { Text("测试连通性", style = MiBotTheme.typography.label) }
            }

            when (val s = saveState) {
                is AckActionState.Confirmed -> Text(s.message, style = MiBotTheme.typography.caption, color = colors.statusOnline)
                is AckActionState.Failed -> Text(s.reason, style = MiBotTheme.typography.caption, color = colors.statusDanger)
                else -> Unit
            }

            cloudTest?.let { res ->
                Text(
                    text = "${if (res.ok) "连接成功" else "连接失败"} · HTTP ${res.statusCode ?: "—"} · ${res.latencyMs} ms" +
                        if (res.message.isBlank()) "" else " · ${res.message}",
                    style = MiBotTheme.typography.telemetrySm,
                    color = if (res.ok) colors.statusOnline else colors.statusDanger,
                    modifier = Modifier.testTag("maintenance-cloud-test-result"),
                )
            }

            HorizontalDivider(color = colors.borderSubtle)

            Text("当前推理模式", style = MiBotTheme.typography.label, color = colors.textPrimary)
            MiBotSegmentedBar(
                items = listOf(BrainMode.LOCAL, BrainMode.AUTO, BrainMode.CLOUD),
                selected = brainMode,
                labelOf = {
                    when (it) {
                        BrainMode.LOCAL -> "仅本地"
                        BrainMode.AUTO -> "在线自动"
                        BrainMode.CLOUD -> "仅云端"
                    }
                },
                onSelect = { next ->
                    if (next == BrainMode.CLOUD && !keyPresent) {
                        saveState = AckActionState.Failed("仅云端模式需先保存 API Key")
                    } else {
                        model.setBrainMode(next)
                    }
                },
                tagOf = { "maintenance-cloud-mode-${it.name.lowercase()}" },
                modifier = Modifier.fillMaxWidth(),
            )

            Text(
                text = "路由态：${cloudRoute.provider} / ${cloudRoute.model ?: "—"} · ${cloudRoute.state}" +
                    (cloudRoute.fallbackReason?.let { " · 回退：$it" } ?: ""),
                style = MiBotTheme.typography.caption,
                color = colors.textSecondary,
            )

            OutlinedButton(
                onClick = { showForgetDialog = true },
                enabled = keyPresent,
                shape = RoundedCornerShape(MiBotRadius.sm),
                modifier = Modifier.fillMaxWidth().height(36.dp).testTag("maintenance-cloud-forget"),
            ) { Text("删除本机已保存的 API Key", style = MiBotTheme.typography.label, color = colors.statusDanger) }
        }

        // 卡 2：本地 llama-server 诊断
        WorkspaceSectionCard(
            modifier = Modifier.testTag("maintenance-local-brain-card"),
            title = "本地大模型服务诊断（llama-server :18311）",
            trailing = {
                StatusBadge(
                    label = when {
                        preparing -> "预热/探测中"
                        localEnabled -> "已连接"
                        else -> "未就绪"
                    },
                    tone = when {
                        preparing -> SemanticTone.ACCENT
                        localEnabled -> SemanticTone.ONLINE
                        else -> SemanticTone.STALE
                    },
                    leadingDot = true,
                )
            },
        ) {
            Text(
                text = "服务态：${service.state.name} · 尝试次数 ${service.attempt} · 请求启用 $localRequested",
                style = MiBotTheme.typography.telemetrySm,
                color = colors.textPrimary,
            )
            if (!service.errorCode.isNullOrBlank() || !service.detail.isNullOrBlank()) {
                Text(
                    text = listOfNotNull(
                        service.errorCode?.let { "错误码：$it" },
                        service.detail?.takeIf { it.isNotBlank() }?.let { diagnosticText(it) },
                    ).joinToString(" · "),
                    style = MiBotTheme.typography.caption,
                    color = if (!service.errorCode.isNullOrBlank()) colors.statusDanger else colors.textSecondary,
                )
            }
            if (preparing) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
            OutlinedButton(
                onClick = { model.enableLocal(true) },
                enabled = !preparing,
                shape = RoundedCornerShape(MiBotRadius.sm),
                modifier = Modifier.fillMaxWidth().height(36.dp).testTag("maintenance-local-brain-restart"),
            ) { Text("检查并启动本地服务", style = MiBotTheme.typography.label) }
        }
    }

    if (showForgetDialog) {
        ConfirmDestructiveDialog(
            title = "删除云端 API Key",
            message = "确认删除 Android Keystore 中保存的 API Key？删除后仅云端模式将不可用。",
            confirmLabel = "确认删除",
            onConfirm = {
                model.forgetCloudKey()
                apiKey = ""
                saveState = AckActionState.Confirmed("已删除本机保存的 API Key")
                showForgetDialog = false
            },
            onDismiss = { showForgetDialog = false },
        )
    }
}