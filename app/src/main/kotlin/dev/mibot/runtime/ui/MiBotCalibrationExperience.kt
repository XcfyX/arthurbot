package dev.mibot.runtime.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.testTag
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.mibot.core.link.EspGateStatus
import dev.mibot.runtime.RobotViewModel

/** ESP-side wheel calibration maintenance. This page never arms or drives the robot. */
@Composable
fun MiBotCalibrationExperience(model: RobotViewModel, modifier: Modifier = Modifier) {
    val esp by model.esp.state.collectAsStateWithLifecycle()
    val gate by model.esp.gate.collectAsStateWithLifecycle()
    val feedback by model.esp.calibrationFeedback.collectAsStateWithLifecycle()
    val connected = esp.connection == "CONNECTED"
    val context = androidx.compose.ui.platform.LocalContext.current
    val draft = remember { MotionCalibrationDraft.load(context) }
    var confirmedDraft by remember { mutableStateOf(draft) }
    var cpr by remember { mutableStateOf((0..3).map { draft.cpr[it].toString() }) }
    var diameter by remember { mutableStateOf((0..3).map { draft.diameterMm[it].toString() }) }
    var compensation by remember { mutableStateOf((0..3).map { draft.compensationPermille[it].toString() }) }
    var measured by remember { mutableStateOf(draft.asserted) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    val names = listOf("左前", "左后", "右前", "右后")

    fun applyDraftToInputs(target: MotionCalibrationDraft) {
        cpr = (0..3).map { target.cpr[it].toString() }
        diameter = (0..3).map { target.diameterMm[it].toString() }
        compensation = (0..3).map { target.compensationPermille[it].toString() }
        measured = target.asserted
    }

    Column(modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("运动参数维护", style = MaterialTheme.typography.headlineSmall)
        Text(chassisStatusLabel(model.bodyIsSimulated),
            style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("chassis-body-kind"))
        Text("参数只是候选值；只有操作者完成实测并明确勾选，ESP 才记录为已测量。此页不启动运动。",
            style = MaterialTheme.typography.bodyMedium)
        Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("ESP 计数闸状态", style = MaterialTheme.typography.titleMedium)
                Text(if (!connected) "未连接：板端标定和闸门状态未知" else gate?.let {
                    "闸门${if (it.gateEnabled) "开启" else "关闭"} · ${if (it.qualified) "固件判定合格" else "未合格：${it.refusalText()}"} · 已测轮位 ${wheelNames(it.calibratedMask)}"
                } ?: "尚未读取；请读取板端状态")
                if (feedback.isNotBlank()) Text("板端反馈：$feedback", style = MaterialTheme.typography.bodySmall)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = model.esp::readGateStatus, enabled = connected) { Text("读取状态") }
                    Button(onClick = model.esp::openCountGate, enabled = connected && gate != null) { Text("请求开闸") }
                    OutlinedButton(onClick = model.esp::closeCountGate, enabled = connected) { Text("关闸") }
                }
                Text("开闸是否允许由固件根据硬件、故障、watchdog 和标定记录决定；App 不代替判定。",
                    style = MaterialTheme.typography.labelSmall)
            }
        }
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("四轮参数 · 默认值为未测量候选", style = MaterialTheme.typography.titleMedium)
                Text("初始候选：2800 CPR、43 mm、1000‰。请依据实际测量填写；默认值不会自动成为实测数据。",
                    style = MaterialTheme.typography.bodySmall)
                names.forEachIndexed { i, name ->
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(name, style = MaterialTheme.typography.labelLarge)
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            NumberInput("CPR", cpr[i], Modifier.weight(1f)) { cpr = cpr.updated(i, it) }
                            NumberInput("轮径 mm", diameter[i], Modifier.weight(1f)) { diameter = diameter.updated(i, it) }
                            NumberInput("补偿 ‰", compensation[i], Modifier.weight(1f)) { compensation = compensation.updated(i, it) }
                        }
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(measured, { measured = it })
                    Text("我已实测以上所有轮位参数")
                }
                if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = {
                        val parsed = parseValues(cpr, diameter, compensation)
                        if (parsed == null) { error = "请填写有效整数：CPR 1–100000，轮径 5–500 mm，补偿 500–2000‰。"; return@Button }
                        val candidate = MotionCalibrationDraft(parsed.first, parsed.second, parsed.third, measured)
                        saving = true
                        error = ""
                        scope.launch {
                            try {
                                val outcome = model.esp.saveWheelCalibrationAwait(
                                    candidate.cpr, candidate.diameterMm, candidate.compensationPermille,
                                    candidate.asserted, closedLoop = true,
                                )
                                if (outcome.ok) {
                                    candidate.save(context)
                                    confirmedDraft = candidate
                                    error = ""
                                } else {
                                    applyDraftToInputs(rollbackCalibrationBaseline(model.esp.gate.value, confirmedDraft))
                                    error = "保存到 ESP 失败（${outcome.reason}），已回滚本地显示"
                                }
                            } finally {
                                saving = false
                            }
                        }
                    }, enabled = connected && !saving) { Text(if (saving) "等待回执…" else "保存到 ESP") }
                    OutlinedButton(onClick = {
                        saving = true
                        error = ""
                        scope.launch {
                            try {
                                val outcome = model.esp.resetStoredCalibrationAwait()
                                if (outcome.ok) {
                                    val resetDraft = MotionCalibrationDraft()
                                    resetDraft.save(context)
                                    confirmedDraft = resetDraft
                                    applyDraftToInputs(resetDraft)
                                    error = ""
                                } else {
                                    applyDraftToInputs(rollbackCalibrationBaseline(model.esp.gate.value, confirmedDraft))
                                    error = "恢复默认失败（${outcome.reason}），已回滚本地显示"
                                }
                            } finally {
                                saving = false
                            }
                        }
                    }, enabled = connected && !saving) { Text("恢复未测量候选") }
                }
                Text("保存参数不等于运动许可；固件会关闭闸门。页面不会 ARM、续租或输出电机指令，运动仍受 ESP owner、lease 与 watchdog 约束。",
                    style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

@Composable
private fun NumberInput(label: String, value: String, modifier: Modifier, onValue: (String) -> Unit) {
    OutlinedTextField(value, onValue, modifier, label = { Text(label) }, singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
}

private fun List<String>.updated(index: Int, value: String) = toMutableList().also { it[index] = value }

private fun parseValues(cpr: List<String>, diameter: List<String>, compensation: List<String>): Triple<List<Int>, List<Int>, List<Int>>? {
    fun parse(values: List<String>, range: IntRange): List<Int>? = values.map { it.trim().toIntOrNull() }
        .takeIf { it.size == 4 && it.all { n -> n != null && n in range } }?.map { it!! }
    val c = parse(cpr, EspGateStatus.CPR_RANGE) ?: return null
    val d = parse(diameter, EspGateStatus.DIAMETER_MM_RANGE) ?: return null
    val p = parse(compensation, EspGateStatus.COMPENSATION_PERMILLE_RANGE) ?: return null
    return Triple(c, d, p)
}

private fun wheelNames(mask: Int): String = listOf("左前", "左后", "右前", "右后")
    .filterIndexed { index, _ -> mask and (1 shl index) != 0 }.ifEmpty { listOf("无") }.joinToString("、")

/** 写入或复位失败时的回滚基线：优先采用板端最近回报的 NVS 参数，无板端快照则回退到上次已确认草稿。 */
internal fun rollbackCalibrationBaseline(
    gate: EspGateStatus?,
    confirmedDraft: MotionCalibrationDraft,
): MotionCalibrationDraft = if (gate != null) {
    MotionCalibrationDraft(
        cpr = gate.cpr.toList(),
        diameterMm = gate.diameterMm.toList(),
        compensationPermille = gate.compensationPermille.toList(),
        asserted = gate.allWheelsCalibrated,
    )
} else {
    confirmedDraft
}
