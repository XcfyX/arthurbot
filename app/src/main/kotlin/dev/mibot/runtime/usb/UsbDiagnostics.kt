package dev.mibot.runtime.usb

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.mibot.core.usb.*
import dev.mibot.runtime.RobotViewModel

@OptIn(ExperimentalComposeUiApi::class)
@Composable fun UsbDiagnostics(model: RobotViewModel) {
    var open by remember { mutableStateOf(false) }
    TextButton(onClick = { model.stop(); open = true }, modifier = Modifier.testTag("usb-diagnostics-open")) { Text("硬件诊断") }
    if (!open) return
    val state by model.usb.state.collectAsState()
    val motor by model.motors.state.collectAsState()
    val events by model.journal.events.collectAsState()
    val config = motor.calibration
    fun close() { model.motors.stop(); open = false }
    AlertDialog(
        modifier = Modifier.semantics { testTagsAsResourceId = true },
        onDismissRequest = ::close,
        title = { Text("硬件诊断 · 电机测试", fontSize = 18.sp) },
        text = {
            Column {
                Button(onClick = model::stop, modifier = Modifier.testTag("motor-stop")) { Text("STOP · 全部归零") }
                Column(Modifier.heightIn(max = 430.dp).verticalScroll(rememberScrollState()).testTag("motor-scroll")) {
                    Text("Device=${state.device?.id ?: "未连接 ESP"} Serial=${state.status} Open=${state.portOpen} Permission=${state.permission}\nPING=${state.lastPingResponse ?: "—"} RTT=${state.lastPingRoundTripMs ?: "—"}ms\nError=${state.lastError ?: "—"}", fontSize = 12.sp, modifier = Modifier.testTag("usb-diagnostics"))
                    Row {
                        TextButton(onClick = model::connectUsb, enabled = !state.busy, modifier = Modifier.testTag("usb-connect")) { Text("连接") }
                        TextButton(onClick = model::disconnectUsb, modifier = Modifier.testTag("usb-disconnect")) { Text("断开") }
                        TextButton(onClick = { model.testUsb(DiagnosticCommand.PING) }, enabled = state.portOpen && !state.busy, modifier = Modifier.testTag("usb-ping")) { Text("PING") }
                    }
                    Row {
                        TextButton(onClick = { model.testUsb(DiagnosticCommand.STATUS) }, enabled = state.portOpen && !state.busy, modifier = Modifier.testTag("usb-status")) { Text("旧 STATUS") }
                        TextButton(onClick = { model.motors.handshake() }, enabled = state.portOpen && !motor.busy, modifier = Modifier.testTag("motor-hello")) { Text("M1握手") }
                        TextButton(onClick = { model.motors.status() }, enabled = motor.ready && !motor.busy, modifier = Modifier.testTag("motor-status")) { Text("ESP状态") }
                    }
                    Text("${motor.message}\n最近 ACK=${motor.latest ?: "—"}\n审计门禁=${model.motors.physicalGateApproved}；每次仅 ${config.leaseMs}ms 脉冲；车轮须架空", fontSize = 12.sp, modifier = Modifier.testTag("motor-state"))
                    TextButton(onClick = { model.motors.arm() }, enabled = motor.ready && !motor.busy && model.motors.physicalGateApproved, modifier = Modifier.testTag("motor-arm")) { Text("架空确认 · 启用下一次脉冲") }
                    val rows = listOf(
                        listOf("左前" to MotorAction.LEFT_FORWARD, "左后" to MotorAction.LEFT_BACK),
                        listOf("右前" to MotorAction.RIGHT_FORWARD, "右后" to MotorAction.RIGHT_BACK),
                        listOf("双前" to MotorAction.FORWARD, "双后" to MotorAction.BACK),
                        listOf("左转" to MotorAction.TURN_LEFT, "右转" to MotorAction.TURN_RIGHT))
                    rows.forEach { row -> Row { row.forEach { (label, action) ->
                        TextButton(onClick = { model.motors.drive(action) }, enabled = motor.armed && !motor.busy,
                            modifier = Modifier.testTag("motor-${action.name.lowercase()}")) { Text(label) }
                    } } }
                    Text("PWM=${config.pwm} 上限=${config.maximum} 最低有效=${config.minimum}", fontSize = 12.sp)
                    Slider(value = config.pwm.toFloat(), onValueChange = { model.configureMotor(config.copy(pwm = it.toInt())) }, valueRange = 0f..config.maximum.toFloat())
                    Text("上限（仍受固件独立上限限制）", fontSize = 12.sp)
                    Slider(value = config.maximum.toFloat(), onValueChange = { val max = it.toInt().coerceAtLeast(1); model.configureMotor(config.copy(maximum = max, pwm = minOf(config.pwm,max), minimum = minOf(config.minimum,max))) }, valueRange = 1f..255f)
                    Text("最低有效 PWM（未知时保持0，实测标定）", fontSize = 12.sp)
                    Slider(value = config.minimum.toFloat(), onValueChange = { model.configureMotor(config.copy(minimum = it.toInt())) }, valueRange = 0f..config.maximum.toFloat())
                    Row { Checkbox(config.invertLeft, { model.configureMotor(config.copy(invertLeft = it)) }); Text("左侧反向") }
                    Row { Checkbox(config.invertRight, { model.configureMotor(config.copy(invertRight = it)) }); Text("右侧反向") }
                    Text("收发日志（最近20条；导出使用现有日志按钮）", fontSize = 12.sp)
                    Text(events.filter { it.module == "usb" }.takeLast(20).joinToString("\n") { "${it.timestampMs}: ${it.state ?: it.error ?: it.event}" }, fontSize = 10.sp)
                }
            }
        },
        confirmButton = { TextButton(onClick = ::close, modifier = Modifier.testTag("usb-diagnostics-close")) { Text("关闭并STOP") } },
    )
}
