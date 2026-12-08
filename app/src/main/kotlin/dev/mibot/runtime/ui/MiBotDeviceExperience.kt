package dev.mibot.runtime.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.mibot.runtime.RobotViewModel
import kotlinx.coroutines.launch
import java.io.File

/** Product device center; connection and motion ownership remain in the shared service clients. */
@Composable
internal fun MiBotDeviceExperience(model: RobotViewModel, modifier: Modifier = Modifier) {
    val wifi by model.esp.state.collectAsStateWithLifecycle()
    val robot by model.esp.robotState.collectAsStateWithLifecycle()
    val ble by model.espBle.state.collectAsStateWithLifecycle()
    val usb by model.usb.state.collectAsStateWithLifecycle()
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(Unit) { while (true) { now = SystemClock.elapsedRealtime(); delay(250) } }
    val telemetryFresh = wifi.receivedAt > 0L && now - wifi.receivedAt in 0..500L
    var endpoint by remember(model) { mutableStateOf(model.esp.savedEndpoint()) }
    var token by remember(model) { mutableStateOf(model.esp.savedToken()) }
    var reconnect by remember(model) { mutableStateOf(model.esp.autoReconnectEnabled()) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var pendingExport by remember { mutableStateOf<File?>(null) }
    var maintenanceStatus by remember { mutableStateOf("") }
    val exportDocument = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val file = pendingExport
        pendingExport = null
        if (uri == null || file == null) {
            maintenanceStatus = "导出已取消"
        } else {
            maintenanceStatus = runCatching {
                val output = requireNotNull(context.contentResolver.openOutputStream(uri))
                file.inputStream().use { input -> output.use(input::copyTo) }
                "已保存 ${file.name}"
            }.getOrElse { "保存失败：${it.javaClass.simpleName}" }
        }
    }
    fun saveExport(file: File) { pendingExport = file; exportDocument.launch(file.name) }

    LazyColumn(
        modifier = modifier.testTag("mibot-device-experience"),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("设备与连接", style = MaterialTheme.typography.headlineSmall)
                Text("管理本地链路、网络后备和硬件状态", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        item {
            DeviceCard("MiBot · ${deviceConnectionLabel(wifi.connection)}", deviceConnectionLabel(wifi.connection)) {
                DeviceLine("ESP 地址", wifi.endpoint.ifBlank { wifi.ip.takeUnless { it == "UNKNOWN" } ?: "未知" })
                DeviceLine("固件", wifi.firmware.takeUnless { it == "UNKNOWN" }.orEmpty().ifBlank { "未知" })
                DeviceLine("控制权", if (wifi.receivedAt > 0L && !robot.stale) deviceOwnerLabel(wifi.owner) else "未知")
                DeviceLine("遥测", when {
                    wifi.receivedAt <= 0L -> "等待设备数据"
                    !telemetryFresh -> "已过期 · ${((now - wifi.receivedAt).coerceAtLeast(0L))} ms"
                    else -> "在线${wifi.roundTripMs?.let { " · 往返 ${it} ms" } ?: ""}"
                })
                if (wifi.estopLatched != null) DeviceLine("急停锁存",
                    if (wifi.estopLatched == true) "已锁存 · ${wifi.estopLatchReason} · 解除后仍需 ARM"
                    else "未锁存")
                if (wifi.estopClearResult != "NOT_SENT") DeviceLine("解除急停回执", wifi.estopClearResult)
                if (ble.estopLatched == true) DeviceLine("BLE 急停回执", "ESTOP_LATCHED · 解除后仍需 ARM")
                if (ble.estopClearResult != "NOT_SENT") DeviceLine("BLE 解除回执", ble.estopClearResult)
                if (wifi.fault && telemetryFresh) DeviceLine("ESP 故障", "设备报告故障")
                if (telemetryFresh) {
                    val wheelNames = listOf("左前", "左后", "右前", "右后")
                    wheelNames.forEachIndexed { index, name ->
                        val count = wifi.counts.getOrNull(index)?.toString() ?: "未知"
                        val pwm = wifi.pwm.getOrNull(index)?.toString() ?: "未知"
                        val measured = wifi.measuredCps.getOrNull(index)?.let { metric(it, "计数/秒") } ?: "未知"
                        val target = wifi.targetCps.getOrNull(index)?.let { metric(it, "计数/秒") } ?: "未知"
                        val fault = wifi.speedFault.getOrNull(index)?.let(::deviceFaultLabel) ?: "未知"
                        DeviceLine("$name · 编码器 / PWM", "$count · $pwm")
                        DeviceLine("$name · 实测 / 目标", "$measured · $target")
                        DeviceLine("$name · 速度故障", fault)
                    }
                }
                robot.snapshot?.takeIf { telemetryFresh && !robot.stale }?.let { snapshot ->
                    val attitude = snapshot.attitude
                    DeviceLine("IMU 姿态", when {
                        attitude == null -> "未知"
                        !attitude.valid -> "无效 · ${attitude.reason ?: "未知原因"}"
                        else -> "俯仰 ${metric(attitude.pitchDeg, "°")} · 横滚 ${metric(attitude.rollDeg, "°")} · 航向 ${metric(attitude.yawDeg, "°")}"
                    })
                    val pose = snapshot.pose
                    DeviceLine("里程姿态", when {
                        pose == null -> "未知"
                        !pose.valid -> "无效 · ${pose.reason ?: "未知原因"}"
                        else -> "${metric(pose.distanceMm, "mm")} · ${metric(pose.headingDeg, "°")} · ${if (pose.estimated) "估算" else if (pose.calibrated) "已标定" else "未标定"}"
                    })
                    val power = snapshot.power
                    DeviceLine("电池电压", power?.let { validMetric(it.voltageV, it.voltageValid, "V") } ?: "未知")
                    DeviceLine("电池电流", power?.let { validMetric(it.currentA, it.currentValid, "A") } ?: "未知")
                    DeviceLine("电量估计", power?.let { validMetric(it.socPercent, it.socValid, "%") } ?: "未知")
                    DeviceLine("设备任务", snapshot.task?.let { it.kind ?: it.id ?: "任务状态未知" } ?: "未知")
                }
                if (wifi.error.isNotBlank()) DeviceLine("最近状态", deviceErrorLabel(wifi.error))
            }
        }
        item {
            DeviceCard("局域网 Wi-Fi", wifi.connection) {
                OutlinedTextField(endpoint, { endpoint = it.take(256) }, label = { Text("设备地址或 .local") }, singleLine = true, modifier = Modifier.fillMaxWidth().testTag("device-esp-endpoint"))
                OutlinedTextField(token, { token = it.take(512) }, label = { Text("设备凭据") }, singleLine = true, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth().testTag("device-esp-token"))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { model.esp.connect(endpoint, token) }, enabled = endpoint.isNotBlank() && token.isNotBlank()) { Text("连接") }
                    OutlinedButton(onClick = model.esp::query, enabled = wifi.connection == "CONNECTED" && wifi.statusResult != "PENDING") { Text("刷新") }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { if (wifi.discoveryRunning) model.esp.stopDiscovery() else model.esp.discover() }, enabled = wifi.connection != "CONNECTING") { Text(if (wifi.discoveryRunning) "停止发现" else "发现设备") }
                    if (model.esp.restoreAuthorized() && wifi.connection != "CONNECTED") OutlinedButton(onClick = model.esp::restoreConnection) { Text("恢复已授权设备") }
                    TextButton(onClick = { model.esp.forgetConnection(); token = ""; reconnect = false }, enabled = model.esp.savedToken().isNotBlank()) { Text("忘记") }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(checked = reconnect, onCheckedChange = { reconnect = it; model.esp.setAutoReconnect(it) }, modifier = Modifier.testTag("device-esp-auto-reconnect"))
                    Text("自动恢复已确认设备（不恢复旧动作）", style = MaterialTheme.typography.bodySmall)
                }
                wifi.discovered.forEach { address -> TextButton(onClick = { endpoint = address }, modifier = Modifier.fillMaxWidth().testTag("device-esp-discovered")) { Text("选择发现地址：$address", maxLines = 1, overflow = TextOverflow.Ellipsis) } }
                Text("发现结果须由你确认；HTTP 局域网凭据不要用于公网连接。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
        }
        item { MobileFallbackCard(model) }
        item {
            DeviceCard("设备记录", if (robot.stale) "数据过期" else "ESP 原始遥测") {
                Text("记录仅在 ESP 在线时读取；缺失值保持未知。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { scope.launch { model.esp.refreshTrajectory() } }, enabled = wifi.connection == "CONNECTED", modifier = Modifier.testTag("device-refresh-trajectory")) { Text("刷新轨迹") }
                    OutlinedButton(onClick = { scope.launch { model.esp.refreshHistory() } }, enabled = wifi.connection == "CONNECTED", modifier = Modifier.testTag("device-refresh-history")) { Text("刷新任务记录") }
                    OutlinedButton(onClick = { scope.launch { model.esp.refreshPowerHistory() } }, enabled = wifi.connection == "CONNECTED", modifier = Modifier.testTag("device-refresh-power")) { Text("刷新功率") }
                }
                Text("轨迹点 ${robot.trajectory.count { it.plottable }} / ${robot.trajectory.size}${if (robot.trajectoryEstimated) " · 含估算" else " · ESP 报告"}${if (robot.trajectoryTruncated) " · 已截断" else ""}", style = MaterialTheme.typography.bodySmall)
                robot.trajectory.filter { it.plottable }.takeLast(8).forEach { point ->
                    DeviceLine("轨迹 · ${point.at ?: "时间未知"}", "X ${point.xMm} mm · Y ${point.yMm} mm · 航向 ${point.headingDeg ?: "未知"}°")
                }
                Text("功率历史 ${robot.powerHistory.size} 点", style = MaterialTheme.typography.labelLarge)
                robot.powerHistory.takeLast(8).forEach { point -> DeviceLine("功率 · ${point.at ?: "时间未知"}", point.powerW?.let { metric(it, "W") } ?: "未知") }
                Text("任务历史 ${robot.tasks.size} 条", style = MaterialTheme.typography.labelLarge)
                robot.tasks.takeLast(8).forEach { task ->
                    DeviceLine("${task.kind ?: "任务"} · ${task.id ?: "ID 未知"}", "${task.success?.let { if (it) "完成" else "未完成" } ?: "结果未知"} · ${task.distanceMm?.let { metric(it, "mm") } ?: "距离未知"} · ${task.reason ?: "原因未知"}")
                }
                if (robot.trajectory.isEmpty() && robot.powerHistory.isEmpty() && robot.tasks.isEmpty()) Text("尚无设备历史记录。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        item {
            DeviceCard("BLE 设备", ble.connection) {
                DeviceLine("配对", ble.bond); DeviceLine("GATT 状态读取", ble.access)
                if (ble.error.isNotBlank()) DeviceLine("最近错误", ble.error)
                Text("详细配对、诊断与 Wi-Fi 配网位于本页顶部“配网”。", style = MaterialTheme.typography.bodySmall)
            }
        }
        item {
            DeviceCard("USB 诊断", usb.status.name) {
                DeviceLine("USB 设备", usb.device?.let { "${it.vendorId.toString(16)}:${it.productId.toString(16)}" } ?: "未发现")
                DeviceLine("授权", if (usb.permission) "已授权" else "未授权或未知")
                usb.lastError?.let { DeviceLine("最近错误", it) }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = model::connectUsb) { Text("连接诊断 USB") }
                    OutlinedButton(onClick = model::disconnectUsb) { Text("断开") }
                    TextButton(onClick = model.usb::refresh) { Text("刷新设备") }
                }
                Text("USB 诊断链路不获得电机控制权。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        item {
            DeviceCard("诊断与更新", "按需") {
                Text("诊断报告不含密钥、会话票据或对话内容；事件日志只包含时间、类别和耗时，不导出自由文本。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { saveExport(model.exportDiagnostics()) }, modifier = Modifier.testTag("device-export-diagnostics")) { Text("导出诊断") }
                    OutlinedButton(onClick = { saveExport(model.exportLogs()) }, modifier = Modifier.testTag("device-export-logs")) { Text("导出事件日志") }
                }
                OutlinedButton(onClick = {
                    runCatching { context.startActivity(Intent().setClassName("dev.mibot.updater", "dev.mibot.updater.UpdaterActivity")) }
                        .onSuccess { maintenanceStatus = "已打开独立更新管理器" }
                        .onFailure { maintenanceStatus = "更新管理器不可用：${it.javaClass.simpleName}" }
                }, modifier = Modifier.testTag("device-open-updater")) { Text("应用更新管理") }
                if (maintenanceStatus.isNotBlank()) Text(maintenanceStatus, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                Text("应用更新由独立更新器执行并保留 App 数据。ESP 固件 OTA 需设备端支持；当前未宣称已部署或已验收。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun MobileFallbackCard(model: RobotViewModel) {
    val state by model.mobileFallback.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) model.mobileFallback.setEnabled(true)
    }
    DeviceCard("家庭网络与手机热点", mobileFallbackStateLabel(state.state)) {
        Text("自动选择互联网出口，同时尽量保持 ESP 本地链路。系统并发能力报告不等于 Mi 9 实测。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        DeviceLine("系统互联网", when (state.internetValidated) { true -> "已验证"; false -> "未验证"; null -> "未知" })
        DeviceLine("家庭 Wi-Fi", when (state.wifiTransport) { true -> if (state.wifiValidated == true) "在线 · 可上网" else "本地可用 · 互联网未验证"; false -> "不可用"; null -> "未知" })
        DeviceLine("蜂窝出口", when (state.cellularValidated) { true -> "已验证"; false -> "未验证"; null -> "未知" })
        DeviceLine("远程云路由", cloudEgressLabel(state.cloudEgress))
        DeviceLine("ESP STA 本地并发", state.staConcurrencyForLocalOnlyConnectionsSupported?.let { if (it) "系统报告支持" else "系统报告不支持" } ?: "未知")
        DeviceLine("STA + AP 并发", state.staApConcurrencySupported?.let { if (it) "系统报告支持" else "系统报告不支持" } ?: "未知")
        DeviceLine("手机热点", state.ssid ?: if (state.hotspotActive) "已启用" else "关闭")
        state.error?.let { Text(mobileFallbackErrorLabel(it), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = {
                if (Build.VERSION.SDK_INT >= 33 && androidx.core.content.ContextCompat.checkSelfPermission(context, Manifest.permission.NEARBY_WIFI_DEVICES) != PackageManager.PERMISSION_GRANTED) permission.launch(Manifest.permission.NEARBY_WIFI_DEVICES)
                else model.mobileFallback.setEnabled(true)
            }, enabled = !state.enabled) { Text("启用自动后备") }
            OutlinedButton(onClick = { model.mobileFallback.setEnabled(false) }, enabled = state.enabled) { Text("关闭") }
        }
        if (state.error == "NEARBY_WIFI_DEVICES") OutlinedButton(onClick = { permission.launch(Manifest.permission.NEARBY_WIFI_DEVICES) }) { Text("授予附近 Wi-Fi 权限") }
    }
}

@Composable
private fun DeviceCard(title: String, status: String, content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Text(status, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
            }
            content()
        }
    }
}

@Composable
private fun DeviceLine(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.Top) {
        Text(label, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        Text(value, modifier = Modifier.weight(1f).padding(start = 12.dp), style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

private fun validMetric(value: Double?, valid: Boolean?, unit: String): String = when {
    valid == false -> "无效"
    value == null -> "未知"
    else -> metric(value, unit)
}

private fun deviceFaultLabel(reason: String): String = when (reason) {
    "NONE", "OK" -> "无"
    "ENCODER_INVALID" -> "编码器无效"
    "COUNT_JUMP" -> "编码器计数跳变"
    "NO_RESPONSE" -> "电机无响应"
    "WRONG_DIRECTION" -> "方向错误"
    "CONTROL_TIMING", "TIMING" -> "控制时序故障"
    "TRACKING", "TRACKING_ERROR" -> "速度跟踪异常"
    else -> reason
}

private fun metric(value: Double?, unit: String): String = value?.let {
    "${String.format(java.util.Locale.US, "%.1f", it)} $unit"
} ?: "未知"
