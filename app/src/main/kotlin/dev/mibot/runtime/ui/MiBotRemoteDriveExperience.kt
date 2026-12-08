package dev.mibot.runtime.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.mibot.runtime.remote.AndroidRemoteVideoController
import dev.mibot.runtime.remote.RemoteFiniteGoalGate
import dev.mibot.runtime.remote.RemotePressSession
import dev.mibot.runtime.remote.SubmitInFlight
import kotlinx.coroutines.delay

private val remoteInk = Color(0xFF294958)
private val remoteMuted = Color(0xFF718B99)
private val remoteAccent = Color(0xFF278B78)

/** The separate Android APK drives the Mi9 Host; never its own local ESP links. */
@Composable
fun MiBotRemoteDriveExperience(controller: AndroidRemoteVideoController, compact: Boolean = false) {
    val state by controller.remoteControl.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("mibot-ui-v1", 0) }
    var pwm by remember { mutableFloatStateOf(prefs.getInt("manual-pwm", 80).coerceIn(1, 255).toFloat()) }
    var pad by remember { mutableStateOf(prefs.getString("input-mode", "joystick") == "pad") }
    var edit by remember { mutableStateOf(false) }
    var input by remember { mutableStateOf(pwm.toInt().toString()) }
    val esp = state.esp()
    val fresh = state.telemetry != null && state.activeLink != "NONE"
    val fault = esp?.optBoolean("fault") == true
    val espFresh = esp?.optBoolean("fresh") == true
    val espEnabled = esp?.optBoolean("enabled") != false
    // The first remote press performs TAKEOVER/ARM on Mi9. Do not require it beforehand.
    val ready = fresh && espFresh && espEnabled && !fault
    LaunchedEffect(pwm) { prefs.edit().putInt("manual-pwm", pwm.toInt()).apply() }
    DisposableEffect(controller) { onDispose { controller.releaseRemoteDrive() } }
    Column(Modifier.fillMaxWidth().padding(horizontal = 3.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(9.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("最大 PWM", color = remoteInk, style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.weight(1f))
            TextButton(onClick = { input = pwm.toInt().toString(); edit = !edit }) {
                Text("${pwm.toInt()} / 255  ✎", color = remoteAccent)
            }
            Text("${"%.0f".format(pwm * 100f / 255f)}%", color = remoteMuted,
                style = MaterialTheme.typography.labelSmall)
        }
        if (!compact) Slider(value = pwm, onValueChange = { pwm = it.coerceIn(1f, 255f) },
            valueRange = 1f..255f, steps = 253,
            colors = SliderDefaults.colors(thumbColor = remoteAccent, activeTrackColor = remoteAccent),
            modifier = Modifier.semantics { contentDescription = "远程 PWM 上限" })
        if (edit) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            OutlinedTextField(value = input, onValueChange = { value ->
                if (value.length <= 3 && value.all(Char::isDigit)) input = value
            }, label = { Text("PWM 1–255") }, singleLine = true, modifier = Modifier.weight(1f))
            Button(onClick = {
                input.toIntOrNull()?.takeIf { it in 1..255 }?.let { pwm = it.toFloat(); edit = false }
            }) { Text("应用") }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("操控方式", color = remoteInk, style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.weight(1f))
            FilterChip(selected = !pad, onClick = {
                controller.releaseRemoteDrive()
                pad = false; prefs.edit().putString("input-mode", "joystick").apply()
            }, label = { Text("摇杆") }, modifier = Modifier.padding(end = 6.dp))
            FilterChip(selected = pad, onClick = {
                controller.releaseRemoteDrive()
                pad = true; prefs.edit().putString("input-mode", "pad").apply()
            }, label = { Text("八方向") })
        }
        if (fresh && espFresh && !fault) {
            OutlinedButton(onClick = { controller.requestRemoteReady() },
                enabled = state.activeLink != "NONE", modifier = Modifier.fillMaxWidth()) {
                Text("手控就绪 · 恢复 STOP / 检查连接")
            }
        }
        if (pad) RemoteDirectionalPad(controller, ready, pwm.toInt())
        else Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            RemoteJoystick(controller, ready, pwm.toInt())
        }
        val link = when (state.activeLink) {
            "LAN" -> "局域网"
            "INTERNET" -> "互联网"
            else -> "未连接"
        }
        Text(when {
            fault -> "$link · ESP 故障"
            !fresh || !espFresh -> "尚未收到新鲜 ESP 遥测，暂不可控制"
            !espEnabled -> "$link 已连接 · ESP 未启用"
            !ready -> "$link 已连接 · 等待控制链路就绪"
            else -> "$link 驾驶可用 · 按住自动接管 / ARM，松手即 RELEASE"
        }, color = remoteMuted, style = MaterialTheme.typography.bodySmall)
        if (state.controlError.isNotBlank()) {
            Text(state.controlError, color = Color(0xFFBD4540),
                style = MaterialTheme.typography.bodySmall)
        } else if (state.lastAck.isNotBlank()) {
            Text("Host 回执：${state.lastAck}", color = remoteMuted,
                style = MaterialTheme.typography.labelSmall)
        }
    }
}

private data class RemotePad(val symbol: String, val title: String, val x: Float, val y: Float)

@Composable
private fun RemoteDirectionalPad(controller: AndroidRemoteVideoController, enabled: Boolean, speed: Int) {
    val values = listOf(
        RemotePad("↖", "左前", -.5f, 1f), RemotePad("↑", "前进", 0f, 1f), RemotePad("↗", "右前", .5f, 1f),
        RemotePad("←", "左转", -1f, 0f), null, RemotePad("→", "右转", 1f, 0f),
        RemotePad("↙", "左后", -.5f, -1f), RemotePad("↓", "后退", 0f, -1f), RemotePad("↘", "右后", .5f, -1f),
    )
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        values.chunked(3).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                row.forEach { value ->
                    if (value == null) Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                        Text("松手即停", color = remoteMuted, style = MaterialTheme.typography.labelSmall)
                    } else {
                        val left = ((value.y + value.x).coerceIn(-1f, 1f) * speed).toInt()
                        val right = ((value.y - value.x).coerceIn(-1f, 1f) * speed).toInt()
                        RemoteHoldButton(controller, value, left, right, enabled)
                    }
                }
            }
        }
    }
}

@Composable
private fun RemoteHoldButton(
    controller: AndroidRemoteVideoController, pad: RemotePad, left: Int, right: Int, enabled: Boolean,
) {
    Surface(Modifier.size(48.dp)
        .semantics { contentDescription = pad.title; if (!enabled) disabled() }
        .pointerInput(enabled, left, right) {
            try {
                detectTapGestures(onPress = {
                    if (!enabled || !controller.beginRemoteDrive(left, right)) return@detectTapGestures
                    try { tryAwaitRelease() } finally { controller.releaseRemoteDrive() }
                })
            } finally {
                // Cancellation of the pointer coroutine must not leave a remote HOLD running.
                controller.releaseRemoteDrive()
            }
        }, color = Color(0xFFE9F2F5), shape = RoundedCornerShape(12.dp)) {
        Column(horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center) {
            Text(pad.symbol, color = remoteAccent, style = MaterialTheme.typography.titleLarge)
            Text(pad.title, color = remoteMuted, style = MaterialTheme.typography.labelSmall)
        }
    }
}

@Composable
private fun RemoteJoystick(controller: AndroidRemoteVideoController, enabled: Boolean, speed: Int) {
    val latestSpeed by rememberUpdatedState(speed)
    val press = remember(controller) { RemotePressSession { controller.releaseRemoteDrive() } }
    var offset by remember { mutableStateOf(Offset.Zero) }
    fun finish() {
        press.cancel()
        offset = Offset.Zero
    }
    DisposableEffect(controller) {
        onDispose { finish() }
    }
    Canvas(Modifier.size(176.dp).semantics {
        contentDescription = "远程驾驶虚拟摇杆"
        if (!enabled) disabled()
    }.pointerInput(enabled) {
        try {
            detectDragGestures(
                onDragStart = { offset = Offset.Zero; press.begin() },
                onDragEnd = { finish() },
                onDragCancel = { finish() },
            ) { change, _ ->
                if (!enabled) return@detectDragGestures
                change.consume()
                val mapped = JoystickMath.press(change.position.x, change.position.y, size.width.toFloat(), size.height.toFloat())
                offset = Offset(mapped.x, -mapped.y)
                if (mapped.inDeadZone) {
                    press.endVector()
                } else {
                    val (left, right) = JoystickMath.drive(mapped.x, mapped.y, latestSpeed)
                    if (!press.holding) press.markHolding(controller.beginRemoteDrive(left, right))
                    else controller.moveRemoteDrive(left, right)
                }
            }
        } finally {
            // A cancellation of the pointer-input coroutine (the pad flipping to disabled or the
            // page leaving) is not reported as onDragCancel. Release here so the chassis stops
            // immediately instead of waiting for the Host/ESP lease to expire.
            finish()
        }
    }) {
        val radius = size.minDimension / 2f
        drawCircle(remoteInk.copy(alpha = .06f), radius)
        drawCircle(remoteAccent.copy(alpha = .24f), radius * .72f,
            style = androidx.compose.ui.graphics.drawscope.Stroke(width = 2.dp.toPx()))
        drawCircle(remoteInk.copy(alpha = .1f), radius * .45f)
        drawCircle(remoteAccent, radius * .23f,
            Offset(center.x + offset.x * radius * .7f, center.y + offset.y * radius * .7f))
    }
}

/** Host TEXT is the same existing typed command path used by other authorized consoles. */
@Composable
fun MiBotRemoteTaskExperience(controller: AndroidRemoteVideoController,
                                  onPlanChanged: (List<dev.mibot.core.link.EspFiniteGoal.Step>) -> Unit = {}) {
    val control by controller.remoteControl.collectAsStateWithLifecycle()
    var mode by remember { mutableStateOf("MOVE") }
    var distance by remember { mutableStateOf("300") }
    var angle by remember { mutableStateOf("90") }
    var radius by remember { mutableStateOf("400") }
    var pwm by remember { mutableStateOf("60") }
    var reversed by remember { mutableStateOf(false) }
    var left by remember { mutableStateOf(true) }
    var queue by remember { mutableStateOf<List<dev.mibot.core.link.EspFiniteGoal.Step>>(emptyList()) }
    var text by remember { mutableStateOf("") }
    var lastGoalId by remember { mutableStateOf("") }
    var notice by remember { mutableStateOf("") }
    val robot = control.telemetry?.optJSONObject("data")?.optJSONObject("robot")
    val goal = robot?.optJSONObject("goal")
    val active = goal?.optBoolean("active") == true || robot?.optJSONObject("task")?.optBoolean("active") == true
    val taskId = goal?.optString("id").orEmpty().ifBlank { robot?.optJSONObject("task")?.optString("id").orEmpty() }
    val esp = control.esp()
    val safety = control.telemetry?.optJSONObject("data")?.optJSONObject("safety")
    val stopLatched = safety?.optBoolean("motionStopLatch") == true
    val fault = esp?.optBoolean("fault") == true
    val telemetryFresh = esp?.optBoolean("fresh") == true
    val armed = esp?.optBoolean("armed") == true
    val inFlight = remember { SubmitInFlight() }
    var submitting by remember { mutableStateOf(false) }
    var submittedAck by remember { mutableStateOf("") }
    // A submission is settled by the Host ACK (or by the bounded timeout below): until then a
    // second tap must not queue another task behind the first one.
    LaunchedEffect(control.lastAck) {
        if (submitting && control.lastAck != submittedAck) {
            inFlight.settle(); submitting = false
        }
    }
    LaunchedEffect(submitting) {
        if (submitting) {
            delay(5_000L)
            if (submitting) { inFlight.settle(); submitting = false }
        }
    }
    fun draft(): dev.mibot.core.link.EspFiniteGoal.Step? = buildFiniteGoalStep(
        mode = mode,
        distance = distance,
        angle = angle,
        radius = radius,
        pwm = pwm,
        left = left,
        reverse = reversed,
    )
    val next = draft()
    val candidate = if (queue.isEmpty()) listOfNotNull(next) else queue
    val valid = dev.mibot.core.link.EspFiniteGoal.encode(1, candidate) != null
    val gateInputs = RemoteFiniteGoalGate.Inputs(
        activeLink = control.activeLink,
        telemetryFresh = telemetryFresh,
        goalActive = active,
        stopLatched = stopLatched,
        fault = fault,
        armed = armed,
        parametersValid = valid,
        inFlight = submitting,
    )
    val refusal = RemoteFiniteGoalGate.refusal(gateInputs)
    LaunchedEffect(candidate) { onPlanChanged(candidate) }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("ESP 有限目标任务", style = MaterialTheme.typography.titleMedium, color = remoteInk)
        Text(when {
            active -> "任务执行中 · ID " + taskId.ifBlank { "—" }
            goal != null -> "ESP 任务空闲 · " + goal.optString("status", "等待任务")
            else -> "等待 Mi9 转发 ESP /api/goal 状态"
        }, color = remoteMuted, style = MaterialTheme.typography.labelSmall)
        Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            listOf("MOVE" to "直行", "ROT" to "转向", "ARC" to "弧线").forEach { (key, label) ->
                FilterChip(selected = mode == key, onClick = { mode = key }, label = { Text(label) })
            }
        }
        if (mode != "ROT") {
            OutlinedTextField(value = distance, onValueChange = { distance = it.take(7) },
                label = { Text(if (mode == "ARC") "弧长（mm）" else "距离（mm）") },
                singleLine = true, modifier = Modifier.fillMaxWidth())
        }
        if (mode == "ROT") {
            OutlinedTextField(value = angle, onValueChange = { angle = it.take(5) },
                label = { Text("转角（度）") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        } else {
            OutlinedTextField(value = pwm, onValueChange = { pwm = it.take(3) },
                label = { Text("PWM · 有限目标支持 30–200") }, singleLine = true,
                modifier = Modifier.fillMaxWidth())
        }
        if (mode == "ARC") {
            OutlinedTextField(value = radius, onValueChange = { radius = it.take(6) },
                label = { Text("转弯半径（mm）") }, singleLine = true,
                modifier = Modifier.fillMaxWidth())
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (mode != "MOVE") FilterChip(selected = left, onClick = { left = !left },
                label = { Text(if (left) "左" else "右") })
            if (mode != "ROT") FilterChip(selected = reversed, onClick = { reversed = !reversed },
                label = { Text(if (reversed) "倒行" else "前行") })
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { next?.let { queue = queue + it } },
                enabled = next != null && queue.size < 8 &&
                    dev.mibot.core.link.EspFiniteGoal.encode(1, queue + listOfNotNull(next)) != null,
                modifier = Modifier.weight(1f)) { Text("加入步骤 (${queue.size}/8)") }
            Button(onClick = {
                val nowMs = android.os.SystemClock.elapsedRealtime()
                if (!inFlight.tryBegin(nowMs)) {
                    notice = "上一任务尚未结算，等待 Host 回执"
                } else {
                    val id = java.security.SecureRandom().nextInt(Int.MAX_VALUE - 1) + 1
                    val encoded = dev.mibot.core.link.EspFiniteGoal.encode(id, candidate)
                    if (encoded != null && controller.sendRemoteFiniteGoal(encoded)) {
                        submittedAck = control.lastAck
                        submitting = true
                        lastGoalId = id.toString(); notice = "任务已发送，等待 Host / ESP 回执"
                        queue = emptyList()
                    } else {
                        inFlight.settle()
                        notice = "任务未发送：连接不可用或参数非法"
                    }
                }
            }, enabled = refusal == null,
                modifier = Modifier.weight(1f)) { Text("执行任务") }
        }
        // The latch/fault states used to be invisible: a latched ESP reports armed=false, so the
        // old `armed` gate left this button enabled exactly when submission was forbidden.
        if (refusal != null && control.activeLink != "NONE") {
            Text("提交门控：$refusal", color = remoteMuted, style = MaterialTheme.typography.labelSmall)
        }
        if (queue.isNotEmpty()) {
            Text("已编排 ${queue.size} 步", color = remoteMuted)
            queue.forEachIndexed { index, step ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("${index + 1}. $step", modifier = Modifier.weight(1f),
                        color = remoteInk, style = MaterialTheme.typography.labelSmall)
                    TextButton(onClick = { queue = queue.toMutableList().also { it.removeAt(index) } }) { Text("删除") }
                }
            }
            TextButton(onClick = { queue = emptyList() }) { Text("清空队列") }
        }
        if (notice.isNotBlank()) Text(notice, color = remoteMuted)
        if (lastGoalId.isNotBlank()) Text("提交 ID：$lastGoalId · 最终结果以 ESP 回报为准", color = remoteMuted)
        if (control.lastAck.isNotBlank()) Text("Host 回执：" + control.lastAck, color = remoteMuted)
        HorizontalDivider()
        Text("文字任务", style = MaterialTheme.typography.titleSmall, color = remoteInk)
        OutlinedTextField(value = text, onValueChange = { text = it.take(240) },
            label = { Text("输入语音或文字指令") }, minLines = 2,
            modifier = Modifier.fillMaxWidth())
        OutlinedButton(onClick = {
            if (controller.sendRemoteText(text)) text = "" else notice = "文字命令未发送"
        }, enabled = control.activeLink != "NONE" && text.isNotBlank()) {
            Text("发送文字指令")
        }
    }
}
