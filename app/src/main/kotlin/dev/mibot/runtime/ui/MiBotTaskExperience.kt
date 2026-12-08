package dev.mibot.runtime.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import dev.mibot.core.link.EspFiniteGoal
import dev.mibot.runtime.esp.EspWifiClient
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import dev.mibot.runtime.esp.DualLinkController
import java.security.SecureRandom

/** Finite ESP goals use the existing firmware endpoint; no command is replayed after uncertain delivery. */
@Composable
fun MiBotTaskExperience(esp: EspWifiClient, modifier: Modifier = Modifier, onStop: () -> Unit = {},
                          onPlanChanged: (List<EspFiniteGoal.Step>) -> Unit = {},
                          onPrepareTask: () -> Boolean = { false },
                          onIsForeground: () -> Boolean = { true },
                          links: DualLinkController) {
    val linkView by links.view.collectAsStateWithLifecycle()
    val taskLink = links.navigationTaskStatus()
    val online = taskLink.available
    var goal by remember { mutableStateOf<JSONObject?>(null) }
    var result by remember { mutableStateOf<JSONObject?>(null) }
    var imu by remember { mutableStateOf<JSONObject?>(null) }
    var queue by remember { mutableStateOf<List<EspFiniteGoal.Step>>(emptyList()) }
    var mode by remember { mutableStateOf(Mode.Move) }
    var distance by remember { mutableStateOf("300") }
    var angle by remember { mutableStateOf("90") }
    var radius by remember { mutableStateOf("400") }
    var pwm by remember { mutableStateOf("60") }
    var left by remember { mutableStateOf(true) }
    var reverse by remember { mutableStateOf(false) }
    var id by remember(esp) { mutableIntStateOf(esp.savedFiniteGoalId()) }
    var sending by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var readinessRevision by remember { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(lifecycleOwner, linkView.mode, taskLink.taskLink, taskLink.boot, id) {
        goal = null; result = null
        val boot = taskLink.boot
        if (boot != null) {
            lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    // The coordinator enforces boot identity and BLE_ONLY / WIFI_ONLY boundaries.
                    goal = links.queryFiniteGoal(boot)
                    if (id > 0) result = links.queryFiniteGoalById(id, boot)
                    delay(800)
                }
            }
        }
    }
    LaunchedEffect(lifecycleOwner, linkView.mode, taskLink.taskLink, taskLink.boot, taskLink.available) {
        imu = null
        if (!taskLink.available) return@LaunchedEffect
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                val latestLink = links.navigationTaskStatus()
                if (!latestLink.available) {
                    imu = null
                    delay(2_000)
                    continue
                }
                imu = links.readNavigationImu(maxAgeMs = 2_000L)?.raw
                delay(2_000)
            }
        }
    }
    fun step(): EspFiniteGoal.Step? = buildFiniteGoalStep(
        mode = when (mode) {
            Mode.Move -> "MOVE"
            Mode.Turn -> "ROT"
            Mode.Arc -> "ARC"
        },
        distance = distance,
        angle = angle,
        radius = radius,
        pwm = pwm,
        left = left,
        reverse = reverse,
    )
    val current = step()
    val displayedPlan = if (queue.isEmpty()) listOfNotNull(current) else queue
    LaunchedEffect(displayedPlan) { onPlanChanged(displayedPlan) }
    val idle = goal?.let { it.has("active") && !it.optBoolean("active") } == true
    val stopLatched = taskLink.reason == "STOP_LATCHED"
    val allowed = taskLink.readyToSubmit && idle && !sending
    Column(modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text("自主任务", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
                Text("编排有限动作，由 ESP 执行并回报结果", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Surface(color = MaterialTheme.colorScheme.surfaceVariant, shape = RoundedCornerShape(18.dp)) {
                Text(if (online) if (allowed) "设备就绪" else if (goal?.optBoolean("active") == true) "执行中" else if (stopLatched) "设备已停止，需重新授权运动" else if (!taskLink.readyToSubmit) "设备未就绪" else "检查中" else "设备离线", Modifier.padding(horizontal = 12.dp, vertical = 8.dp), style = MaterialTheme.typography.labelMedium)
            }
            OutlinedButton(onClick = onStop, modifier = Modifier.padding(start = 8.dp).testTag("task-stop")) { Text("STOP") }
        }
        if (stopLatched && online) {
            OutlinedButton(onClick = {
                val ok = onPrepareTask()
                readinessRevision++
                val updated = links.navigationTaskStatus()
                message = if (!ok) {
                    val reason = when {
                        !onIsForeground() -> "应用不在前台"
                        !updated.available -> "ESP 链路断开或遥测过期"
                        updated.fault -> "ESP 报告故障"
                        updated.armed || updated.holding -> "设备尚未确认静止"
                        !updated.stopAcknowledged -> "STOP 尚未得到设备确认"
                        else -> "设备静止状态、运行状态或运动授权条件未满足"
                    }
                    "解除停止失败：" + reason
                } else if (!updated.readyToSubmit) "已授权运动，但任务仍不可提交：" + updated.reason else "停止锁存已解除，设备可准备任务"
            }, modifier = Modifier.testTag("task-prepare")) { Text("解除停止并准备任务") }
        }
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Mode.entries.forEach { item ->
                        FilterChip(selected = mode == item, onClick = { mode = item }, label = { Text(item.title) })
                    }
                }
                when (mode) {
                    Mode.Move -> {
                        Field("距离", distance, "mm", "task-distance") { distance = it }
                        Field("速度上限", pwm, "PWM · 30–200", "task-pwm") { pwm = it }
                        FilterChip(reverse, { reverse = !reverse }, label = { Text(if (reverse) "倒车" else "前进") })
                    }
                    Mode.Turn -> {
                        Field("转角", angle, "度", "task-angle") { angle = it }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(left, { left = true }, label = { Text("左转") })
                            FilterChip(!left, { left = false }, label = { Text("右转") })
                        }
                    }
                    Mode.Arc -> {
                        Field("弧长", distance, "mm", "task-distance") { distance = it }
                        Field("转弯半径", radius, "mm · 50–5000", "task-radius") { radius = it }
                        Field("速度上限", pwm, "PWM · 30–200", "task-pwm") { pwm = it }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(left, { left = true }, label = { Text("左弧") })
                            FilterChip(!left, { left = false }, label = { Text("右弧") })
                            FilterChip(reverse, { reverse = !reverse }, label = { Text(if (reverse) "倒行" else "前行") })
                        }
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedButton(onClick = { current?.let { queue = queue + it; message = "已加入步骤" } }, enabled = current != null && queue.size < 16 && EspFiniteGoal.encode(1, queue + listOfNotNull(current)) != null, modifier = Modifier.weight(1f)) { Text("加入步骤 · ${queue.size}/16") }
                    Button(onClick = {
                        val steps = if (queue.isEmpty()) listOfNotNull(current) else queue
                        val taskId = SecureRandom().nextInt(Int.MAX_VALUE - 1) + 1
                        val command = EspFiniteGoal.encode(taskId, steps) ?: run { message = "参数超出设备支持范围"; return@Button }
                        val latest = links.navigationTaskStatus()
                        val expectedBoot = latest.boot
                        if (!latest.readyToSubmit || expectedBoot == null) { message = "提交被拒绝：" + latest.reason; return@Button }
                        if (goal?.optBoolean("active") != false) { message = "提交被拒绝：设备空闲状态未确认"; return@Button }
                        esp.rememberFiniteGoalId(taskId)
                        sending = true; id = taskId; result = null; message = "任务 $taskId · 单次发送中"
                        scope.launch {
                            try {
                                val receipt = links.submitFiniteGoal(command, expectedBoot = expectedBoot)
                                message = "任务 $taskId · " + receipt.displayText()
                                if (receipt.state == dev.mibot.runtime.esp.EspTaskSubmissionState.ACCEPTED)
                                    queue = emptyList()
                            } finally { sending = false }
                        }
                    }, enabled = !sending && (queue.isNotEmpty() || current != null), modifier = Modifier.weight(1f).testTag("task-send")) { Text(if (queue.isEmpty()) "执行步骤" else "执行 ${queue.size} 步") }
                }
                if (message.isNotBlank()) Text(message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                if (!allowed) Text(
                    when { !online -> "当前控制模式下 ESP 不可达。"; goal?.optBoolean("active") == true -> "设备任务正在运行，当前不能再提交。"; stopLatched -> "设备已停止，需重新授权运动。"; !taskLink.readyToSubmit -> "ESP 尚未允许任务：" + taskLink.reason; else -> "正在确认设备空闲状态。" },
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (queue.isNotEmpty()) {
            Text("步骤队列", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            queue.forEachIndexed { index, item ->
                Surface(Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.surfaceVariant, shape = RoundedCornerShape(16.dp)) {
                    Row(Modifier.padding(start = 14.dp, end = 8.dp, top = 9.dp, bottom = 9.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("${index + 1}", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleMedium)
                        Text(item.title(), Modifier.weight(1f).padding(horizontal = 12.dp), style = MaterialTheme.typography.bodyMedium)
                        TextButton(onClick = { queue = queue.toMutableList().also { it.removeAt(index) } }, enabled = !sending) { Text("移除") }
                    }
                }
            }
            TextButton(onClick = { queue = emptyList() }, enabled = !sending) { Text("清空队列") }
        }
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("设备执行状态", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(goal?.let { if (it.optBoolean("active")) "正在由 ESP 执行" else "设备空闲" } ?: if (online) "尚无有效状态" else "设备离线 · 状态未知", style = MaterialTheme.typography.bodyMedium)
                goal?.takeIf { it.optBoolean("active") }?.let { active ->
                    val count = active.optInt("count").coerceAtLeast(1)
                    val completed = active.optInt("index").coerceIn(0, count)
                    LinearProgressIndicator(progress = { completed.toFloat() / count }, Modifier.fillMaxWidth())
                    Text("${active.optString("kind", "任务")} · ${completed + 1}/${count} 步 · ${active.optString("travelMm", "未知")} mm", style = MaterialTheme.typography.bodySmall)
                }
                result?.let { Text("本次任务 · ${it.optJSONObject("goal")?.optString("reason") ?: it.optString("reason", "结果未知")}", style = MaterialTheme.typography.bodySmall) }
                goal?.optJSONObject("last")?.takeIf { it.optInt("id") > 0 }?.let { Text("最近任务 ${it.optInt("id")} · ${it.optString("reason", "结果未知")}", style = MaterialTheme.typography.bodySmall) }
                Text("发送回执不等于任务完成；断线后仅读取状态，不会重新发送旧任务。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("ESP IMU 实时状态", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                val reading = imu
                val reportedValid = reading?.optBoolean("imuValid", false) == true
                val sampleAgeMs = reading?.takeIf { it.has("ageMs") && !it.isNull("ageMs") }
                    ?.optLong("ageMs", -1L)?.takeIf { it >= 0L }
                val valid = isFreshImuSample(reportedValid, sampleAgeMs)
                val unknown = "\u672a\u77e5"
                val imuReason = reading?.optString("imuReason").orEmpty().ifBlank { "\u8bbe\u5907\u672a\u786e\u8ba4\u6709\u6548" }
                val pitch = if (valid) reading.imuNumber("pitchDeg").imuLabel("\u00b0") else unknown
                val roll = if (valid) reading.imuNumber("rollDeg").imuLabel("\u00b0") else unknown
                val heading = if (valid) reading.imuNumber("yawAngleDeg").imuLabel("\u00b0") else unknown
                val yawRate = if (valid) reading.imuNumber("yawRateDps").imuLabel("\u00b0/s") else unknown
                val gyro = if (valid) reading.imuVector("gyroDps") else unknown
                Text(when {
                    !online -> "当前模式无可用的 IMU 链路"
                    reading == null -> "未知 · 尚无有效读数"
                    !reportedValid -> "\u65e0\u6548 \u00b7 $imuReason"
                    sampleAgeMs == null -> "\u672a\u77e5 \u00b7 \u6837\u672c\u9f84\u4e0d\u53ef\u7528"
                    !valid -> "\u8fc7\u671f \u00b7 \u6837\u672c\u9f84 ${sampleAgeMs} ms"
                    else -> "\u6709\u6548 \u00b7 \u6837\u672c\u9f84 ${sampleAgeMs} ms"
                }, style = MaterialTheme.typography.bodyMedium)
                Text("\u4fef\u4ef0 $pitch \u00b7 \u6a2a\u6eda $roll", style = MaterialTheme.typography.bodySmall)
                Text("\u79ef\u5206\u822a\u5411 $heading \u00b7 \u822a\u5411\u89d2\u901f\u5ea6 $yawRate", style = MaterialTheme.typography.bodySmall)
                Text("\u9640\u87ba\u4eea X/Y/Z $gyro \u00b0/s", style = MaterialTheme.typography.bodySmall)
                Text("航向由陀螺仪积分估算，存在漂移；不是绝对航向或标定结果。", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

private fun JSONObject?.imuNumber(key: String): Double? = this?.let { json ->
    if (!json.has(key) || json.isNull(key)) null else json.optDouble(key, Double.NaN).takeIf { it.isFinite() }
}

private fun JSONObject?.imuVector(key: String): String {
    val values = this?.optJSONArray(key) ?: return "未知"
    if (values.length() != 3) return "未知"
    val components = (0 until 3).map { index ->
        if (values.isNull(index)) null
        else values.optDouble(index, Double.NaN).takeIf { it.isFinite() }
    }
    return imuVectorLabel(components)
}

internal fun Double?.imuLabel(unit: String): String = this?.takeIf { it.isFinite() }
    ?.let { "%.2f %s".format(java.util.Locale.ROOT, it, unit) } ?: "未知"

internal fun imuVectorLabel(values: List<Double?>?): String =

    values?.takeIf { it.size == 3 }?.joinToString(" / ") { it.imuLabel("").trim().ifBlank { "未知" } } ?: "未知"

internal fun isFreshImuSample(valid: Boolean, ageMs: Long?): Boolean =
    valid && ageMs?.let { it in 0L..2_000L } == true

private enum class Mode(val title: String) { Move("直行"), Turn("转向"), Arc("弧线") }

@Composable
private fun Field(label: String, value: String, unit: String, tag: String, change: (String) -> Unit = {}) {
    OutlinedTextField(value, change, Modifier.fillMaxWidth().testTag(tag), label = { Text(label) }, suffix = { Text(unit) }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
}

private fun EspFiniteGoal.Step.title(): String = when (this) {
    is EspFiniteGoal.Step.Move -> "${millimetres} mm · PWM $pwm"
    is EspFiniteGoal.Step.Turn -> "转向 ${degrees}°"
    is EspFiniteGoal.Step.Arc -> "弧线 R$radiusMm · ${degrees}° · PWM $pwm"
}

/** 构造有限目标步骤：仅直行与弧线校验 PWM，转向模式不依赖隐藏的 PWM 输入框。 */
internal fun buildFiniteGoalStep(
    mode: String,
    distance: String,
    angle: String,
    radius: String,
    pwm: String,
    left: Boolean,
    reverse: Boolean,
): EspFiniteGoal.Step? = when (mode) {
    "MOVE" -> {
        val speed = pwm.trim().toIntOrNull() ?: return null
        distance.trim().toIntOrNull()?.let {
            EspFiniteGoal.Step.Move(if (reverse) -kotlin.math.abs(it) else it, speed)
        }
    }
    "ROT" -> angle.trim().toIntOrNull()?.let {
        EspFiniteGoal.Step.Turn(if (left) kotlin.math.abs(it) else -kotlin.math.abs(it))
    }
    else -> {
        val speed = pwm.trim().toIntOrNull() ?: return null
        val r = radius.trim().toIntOrNull() ?: return null
        val mm = distance.trim().toIntOrNull() ?: return null
        val degrees = EspFiniteGoal.arcDegrees(r, mm, left) ?: return null
        EspFiniteGoal.Step.Arc(r, degrees, if (reverse) -speed else speed)
    }
}
