package dev.mibot.runtime.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import dev.mibot.core.brain.*
import dev.mibot.core.control.ConsoleRequestGate
import dev.mibot.core.perception.perceptionSnapshot
import dev.mibot.core.state.BrainStatus
import dev.mibot.runtime.RobotViewModel
import dev.mibot.runtime.diagnostics.diagnosticText
import kotlinx.coroutines.delay

@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun RobotIntelligencePage(model: RobotViewModel) {
    val world by model.world.state.collectAsStateWithLifecycle()
    val service by model.brainServiceState.collectAsStateWithLifecycle()
    val local by model.localEnabled.collectAsStateWithLifecycle()
    val wanted by model.localRequested.collectAsStateWithLifecycle()
    val preparing by model.brainConnecting.collectAsStateWithLifecycle()
    val cameraWanted by model.cameraRequested.collectAsStateWithLifecycle()
    val mode by model.brainMode.collectAsStateWithLifecycle()
    val configSnapshot by model.configState.state.collectAsStateWithLifecycle()
    val cloudConfigured = configSnapshot.cloudKeyPresent
    val cloudModel by model.cloudModel.collectAsStateWithLifecycle()
    val cloudRoute by model.cloudRouteState.collectAsStateWithLifecycle()
    val cloudCall by model.cloudCallState.collectAsStateWithLifecycle()
    val cloudBaseUrl by model.cloudBaseUrl.collectAsStateWithLifecycle()
    val cloudTimeoutSeconds by model.cloudTimeoutSeconds.collectAsStateWithLifecycle()
    val cloudFallback by model.cloudFallback.collectAsStateWithLifecycle()
    val cloudTest by model.cloudTestResult.collectAsStateWithLifecycle()
    var command by rememberSaveable { mutableStateOf("") }
    var cloudKey by remember { mutableStateOf("") }
    var selectedCloudModel by remember(cloudModel) { mutableStateOf(cloudModel) }
    var cloudBase by rememberSaveable(cloudBaseUrl) { mutableStateOf("") }
    var cloudTimeout by remember(cloudTimeoutSeconds) { mutableStateOf(cloudTimeoutSeconds.toString()) }
    var cloudFallbackWanted by remember(cloudFallback) { mutableStateOf(cloudFallback) }
    val owner = LocalLifecycleOwner.current
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(owner) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                now = SystemClock.elapsedRealtime()
                delay(250)
            }
        }
    }
    val gate = ConsoleRequestGate.evaluate(command, world, wanted || mode != BrainMode.LOCAL, local || mode != BrainMode.LOCAL, preparing)
    val context = LocalContext.current
    DisposableEffect(cloudKey.isNotEmpty()) {
        val window = (context as? android.app.Activity)?.window
        val added = cloudKey.isNotEmpty() && window?.attributes?.flags?.and(android.view.WindowManager.LayoutParams.FLAG_SECURE) == 0
        if (added) window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        onDispose { if (added) window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE) }
    }
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val send = { if (model.submitConsole(command)) { command = ""; focus.clearFocus(); keyboard?.hide() } }
    val cameraPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted && owner.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) model.setCameraEnabled(true, owner)
        else { model.perception.permissionDenied(); model.notice.value = "相机权限未授予，请在系统设置中允许后重试。" }
    }
    val perception = world.perceptionSnapshot(now)
    val camera = perception.camera
    val preview = model.cameraPreview().status
    val brainLabel = when { preparing -> "准备中"; mode == BrainMode.CLOUD -> "云端"; mode == BrainMode.AUTO -> "自动路由"; local -> "本地 Brain"; else -> "待启用" }
    val accent = Color(0xFF71D8C0)
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(20.dp).testTag("robot-intelligence"), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Column { Text("INTELLIGENCE", color = accent, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold); Text("理解与感知", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold) }
            Surface(color = accent.copy(alpha = .14f), shape = RoundedCornerShape(24.dp), modifier = Modifier.semantics { contentDescription = "Brain 状态：${brainLabel}" }) { Text(brainLabel, Modifier.padding(horizontal = 13.dp, vertical = 9.dp), color = accent, style = MaterialTheme.typography.labelLarge) }
        }
        IntelligenceSurface(Modifier.fillMaxWidth().testTag("console-interaction")) {
            Text("和 MiBot 对话", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Text("语音与文字请求由 Brain 和 Runtime 处理。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(command, { command = it.take(240) }, Modifier.weight(1f).testTag("console-command"), label = { Text(if (mode == BrainMode.LOCAL && !wanted) "演示请求" else "输入请求") }, singleLine = true, keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send), keyboardActions = KeyboardActions(onSend = { send() }))
                Button(onClick = send, enabled = gate in listOf(ConsoleRequestGate.Result.ALLOW, ConsoleRequestGate.Result.STOP), modifier = Modifier.heightIn(min = 52.dp).testTag("console-send")) { Text("发送") }
            }
            BrainRequestHint(gate)
            if (world.interaction.lastRobotText.isNotBlank()) Text(world.interaction.lastRobotText, Modifier.testTag("console-reply"))
            world.interaction.brainFeedback?.let { Text("模型反馈 · ${it.mode}：${it.text}（反馈不代表动作已执行）", Modifier.testTag("console-brain-feedback")) }
            Text("${world.interaction.interactionState} · ${world.task.currentSkill ?: "暂无运行中的任务"}", style = MaterialTheme.typography.labelMedium)
            if (world.safety.motionStopLatch) Text("STOP 已锁存；请求仍受 Runtime 安全校验。", color = MaterialTheme.colorScheme.error)
        }
        IntelligenceSurface(Modifier.fillMaxWidth().testTag("console-brain-controls")) {
            Text("Brain · ${world.brain.provider} / ${world.brain.modelName ?: cloudModel}", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Text("${mode.name} · ${world.brain.status} · ${if (preparing) "${service.state}：${diagnosticText(service.detail.orEmpty())}" else if (local) "本地模型已启用" else "本地模型未就绪"}", Modifier.testTag("console-brain"), style = MaterialTheme.typography.bodySmall)
            if (preparing) LinearProgressIndicator(Modifier.fillMaxWidth().testTag("console-brain-progress"))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton({ model.enableLocal(true) }, enabled = !preparing, modifier = Modifier.testTag("console-brain-retry")) { Text("启动本地") }
                OutlinedButton(model::stop, enabled = preparing || world.task.currentTask != null, modifier = Modifier.testTag("console-cancel-request")) { Text("取消请求") }
                TextButton({ model.enableLocal(false) }, modifier = Modifier.testTag("console-use-mock")) { Text("演示模式") }
            }
            Text("云端 ${cloudRoute.provider} / ${cloudRoute.model ?: "UNKNOWN"} · ${cloudRoute.state} · ${if (mode == BrainMode.AUTO) "失败按策略回退" else "云端不可用时明确失败"}", style = MaterialTheme.typography.bodySmall)
        }
        IntelligenceSurface(Modifier.fillMaxWidth()) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) { Text("相机与视觉", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold); Text(if (cameraWanted) camera.health.toString() else "已关闭", Modifier.testTag("console-camera-choice"), color = accent) }
            Text("${if (preview.running) "采集中" else "未采集"} · ${if (preview.live) "画面正常" else diagnosticText(preview.reason ?: "UNKNOWN")} · 帧龄 ${preview.frameAgeMs?.let { "${it} ms" } ?: "未知"}", Modifier.testTag("console-camera-preview-status"), style = MaterialTheme.typography.bodySmall)
            Text("人物：${perception.primaryPerson?.let { "已发现" } ?: "未确认"} · ${diagnosticText(world.perception.error.orEmpty())}", style = MaterialTheme.typography.bodySmall)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) model.setCameraEnabled(true, owner) else cameraPermission.launch(Manifest.permission.CAMERA) }, modifier = Modifier.testTag("console-camera-retry")) { Text(if (cameraWanted) "重试相机" else "开启相机") }
                OutlinedButton({ model.setCameraEnabled(false, owner) }, modifier = Modifier.testTag("console-camera-disable")) { Text("关闭") }
            }
        }
        IntelligenceSurface(Modifier.fillMaxWidth().testTag("console-cloud-state")) {
            Text("云端大模型（OpenAI 兼容）", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            val keyMasked = configSnapshot.cloudKeyMasked
            Text("密钥 ${if (cloudConfigured) "已安全保存" + (keyMasked?.let { "（$it）" } ?: "") else "未设置"} · ${cloudCall.outcome} · ${cloudCall.latencyMs?.let { "${it} ms" } ?: "耗时未知"} · Token ${cloudCall.totalTokens ?: "未知"}", style = MaterialTheme.typography.bodySmall)
            Text("地址与模型都由你填，任何 OpenAI 兼容接口都可以；旧地址只是默认值。语义请求最多一次云端调用，不发送图像、日志或记忆。", style = MaterialTheme.typography.bodySmall)
            OutlinedTextField(cloudBase, { cloudBase = it.take(256) }, Modifier.fillMaxWidth().testTag("console-cloud-base-url"),
                label = { Text("Base URL（例如 https://api.openai.com/v1）") }, placeholder = { Text(cloudBaseUrl) }, singleLine = true)
            OutlinedTextField(selectedCloudModel, { selectedCloudModel = it.take(128) }, Modifier.fillMaxWidth().testTag("console-cloud-model-field"),
                label = { Text("模型 ID（可自由填写）") }, singleLine = true)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) { CloudModels.verified.forEach { id -> FilterChip(selectedCloudModel == id, { selectedCloudModel = id }, label = { Text(id) }, modifier = Modifier.testTag("cloud-model-${id}")) } }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(cloudTimeout, { cloudTimeout = it.filter { c -> c.isDigit() }.take(2) }, Modifier.weight(1f).testTag("console-cloud-timeout"),
                    label = { Text("超时（秒）") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Number))
                Row(Modifier.weight(1.6f), verticalAlignment = Alignment.CenterVertically) {
                    Text("云端失败回退本地", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                    Switch(checked = cloudFallbackWanted, onCheckedChange = { cloudFallbackWanted = it },
                        modifier = Modifier.testTag("console-cloud-fallback"))
                }
            }
            OutlinedTextField(cloudKey, { cloudKey = it.take(512) }, Modifier.fillMaxWidth().testTag("console-cloud-key"), label = { Text("API 密钥（留空保留已保存密钥）") }, singleLine = true, visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Password))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Button({
                    if (model.configureCloud(
                            selectedCloudModel, cloudKey, baseUrl = cloudBase.takeIf { it.isNotBlank() },
                            timeoutSeconds = cloudTimeout.toIntOrNull() ?: 10,
                            fallback = cloudFallbackWanted,
                        )
                    ) { cloudKey = ""; focus.clearFocus(); keyboard?.hide() }
                }, modifier = Modifier.testTag("console-cloud-save")) { Text("保存并生效") }
                OutlinedButton({
                    model.testCloudConnection(cloudKey.takeIf { it.isNotBlank() })
                }, modifier = Modifier.testTag("console-cloud-test")) { Text("测试云端连通性") }
                OutlinedButton({ model.setBrainMode(BrainMode.LOCAL); cloudKey = "" }, modifier = Modifier.testTag("console-mode-local")) { Text("仅本地") }
                OutlinedButton({ model.setBrainMode(BrainMode.CLOUD); cloudKey = "" }, enabled = cloudConfigured, modifier = Modifier.testTag("console-mode-cloud")) { Text("仅云端") }
                TextButton({ model.forgetCloudKey(); cloudKey = "" }, modifier = Modifier.testTag("console-cloud-forget")) { Text("删除密钥") }
            }
            cloudTest?.let { result ->
                Text(
                    "${result.message}" +
                        (result.statusCode?.let { " · HTTP $it" } ?: "") +
                        " · ${result.latencyMs} ms",
                    style = MaterialTheme.typography.bodySmall,
                    color = if (result.ok) accent else MaterialTheme.colorScheme.error,
                    modifier = Modifier.testTag("console-cloud-test-result"),
                )
            }
            Text("密钥输入启用屏幕录制保护；保存后只显示密文，不回显明文。", style = MaterialTheme.typography.labelSmall)
        }
    }
}

@Composable private fun IntelligenceSurface(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Surface(modifier, shape = RoundedCornerShape(24.dp), color = MaterialTheme.colorScheme.surfaceVariant, tonalElevation = 1.dp) { Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp), content = content) }
}

@Composable internal fun BrainRequestHint(result: ConsoleRequestGate.Result) {
    val hint = when (result) { ConsoleRequestGate.Result.PREPARING -> "本地服务准备中；可等待或取消，不会自动切换演示。"; ConsoleRequestGate.Result.LOCAL_UNAVAILABLE -> "本地 Brain 未就绪；可重试或显式选演示。"; ConsoleRequestGate.Result.BUSY -> "请求执行中，请先取消。"; ConsoleRequestGate.Result.TOO_LONG -> "请求上限为 240 字。"; ConsoleRequestGate.Result.EMPTY -> "输入一句话开始交互。"; else -> "" }
    if (hint.isNotBlank()) Text(hint, Modifier.testTag("brain-request-hint"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}
