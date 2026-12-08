package dev.mibot.runtime.ui

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.mibot.runtime.RobotViewModel

/** BLE setup only: pairing is not ESP control authorization and this screen emits no motion commands. */
@Composable
internal fun MiBotBleSetupExperience(model: RobotViewModel, modifier: Modifier = Modifier) {
    val ble by model.espBle.state.collectAsStateWithLifecycle()
    var profile by remember(model) { mutableStateOf("PHONE") }
    var ssid by remember(model) { mutableStateOf("") }
    var password by remember(model) { mutableStateOf("") }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
        if (grants.values.all { it }) model.espBle.scan()
    }
    val requestScan = {
        val permissions = if (Build.VERSION.SDK_INT >= 31) arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        permissionLauncher.launch(permissions)
    }

    LazyColumn(modifier = modifier.fillMaxWidth(), contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("BLE 设置", style = MaterialTheme.typography.headlineSmall)
                Text("配对仅是系统蓝牙关系；GATT 可读也不代表获得 ESP 控制权。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        item {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("设备连接", style = MaterialTheme.typography.titleMedium)
                    Text("扫描：${if (ble.scanning) "进行中" else "未运行"} · 蓝牙连接：${deviceConnectionLabel(ble.connection)}")
                    Text("系统配对：${bleBondLabel(ble.bond)} · GATT：${bleAccessLabel(ble.access)}", style = MaterialTheme.typography.bodySmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = requestScan, enabled = !ble.scanning) { Text(if (ble.scanning) "扫描中…" else "授权并扫描") }
                        OutlinedButton(onClick = model.espBle::stopScan, enabled = ble.scanning) { Text("停止扫描") }
                    }
                    if (ble.devices.isEmpty()) Text("未发现设备", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    ble.devices.forEach { device ->
                        FilterChip(
                            selected = ble.selected == device.address,
                            onClick = { model.espBle.select(device.address) },
                            label = { Text("${device.name} · ${device.address} · ${device.rssi} dBm · ${if (device.bonded) "系统已绑定" else "未绑定"}") },
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = model.espBle::pairSelected, enabled = ble.selected.isNotBlank() && ble.bond != "PAIRING") { Text("系统配对") }
                        // 未绑定也能连：加密要求由 ESP 的保护特征触发，系统配对弹窗会在连接过程中出现。
                        Button(onClick = model.espBle::connectSelected, enabled = ble.selected.isNotBlank() && ble.connection != "CONNECTING" && ble.connection != "CONNECTED") { Text("连接 GATT") }
                        OutlinedButton(onClick = model.espBle::disconnect, enabled = ble.connection != "DISCONNECTED") { Text("断开") }
                    }
                    Text("未绑定时直接连接：ESP 的保护特征会要求加密，手机会在通知栏发「配对请求」（配对码 724244）。手机若在配对后自动清掉绑定记录，不影响本次连接。",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (ble.bond != "BONDED") {
                        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text("还没配对？按这个顺序操作", style = MaterialTheme.typography.titleSmall)
                                Text("连接后，手机只在通知栏发一条「配对请求」，不会自己弹框。请下拉通知栏，点「配对请求」，再点「配对」；系统若又弹一次请求，就再点一次「配对」。两次都没点，配对会超时失败，连接会被拒绝。",
                                    style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                    if (ble.error.isNotBlank()) Text(bleErrorLabel(ble.error), color = MaterialTheme.colorScheme.error)
                }
            }
        }
        item {
            var diag by remember { mutableStateOf(model.espBle.taskStatusDiagEnabled()) }
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("诊断", style = MaterialTheme.typography.titleMedium)
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Switch(checked = diag, onCheckedChange = { diag = it; model.espBle.setTaskStatusDiagEnabled(it) })
                        Text("TASKSTATUS 缺包重试（默认关闭）")
                    }
                    Text("开启后，TASKSTATUS 读不到回包会再多试两次，单次最多多等约 17 秒才断链。只在排查「读不回包」时打开。",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        item {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("ESP Wi-Fi 配网", style = MaterialTheme.typography.titleMedium)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf("PC", "PHONE", "AP").forEach { value ->
                            FilterChip(selected = profile == value, onClick = { profile = value }, label = { Text(value) })
                        }
                    }
                    OutlinedTextField(ssid, { ssid = it.take(32) }, label = { Text("Wi-Fi 名称 (SSID)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(password, { password = it.take(63) }, label = { Text("Wi-Fi 密码") }, singleLine = true, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
                    Button(onClick = { model.espBle.provision(profile, ssid, password); password = "" }, enabled = ble.connection == "CONNECTED" && ssid.isNotBlank()) { Text("发送配网资料") }
                    Text("结果：${when (ble.provisionResult) {
                        "QUEUED_ASSOCIATION_UNVERIFIED" -> "已排队；ESP 是否连上 Wi-Fi 未验证"
                        "QUEUE_REJECTED" -> "ESP 拒绝排队"
                        "SENDING" -> "正在发送"
                        "SENT_UNCONFIRMED" -> "已发送；结果未确认"
                        "NOT_SENT" -> "尚未发送"
                        else -> "未知：${ble.provisionResult}"
                    }}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text("凭据只在本页内存中暂存并发送，不保存；配对或读取成功不等于控制授权。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}
