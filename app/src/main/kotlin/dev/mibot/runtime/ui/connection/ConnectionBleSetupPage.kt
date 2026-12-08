package dev.mibot.runtime.ui.connection

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.mibot.runtime.RobotViewModel
import dev.mibot.runtime.ui.bleAccessLabel
import dev.mibot.runtime.ui.bleBondLabel
import dev.mibot.runtime.ui.bleErrorLabel
import dev.mibot.runtime.ui.design.MiBotRadius
import dev.mibot.runtime.ui.design.MiBotSegmentedBar
import dev.mibot.runtime.ui.design.MiBotSpacing
import dev.mibot.runtime.ui.design.MiBotTheme
import dev.mibot.runtime.ui.design.SemanticTone
import dev.mibot.runtime.ui.design.StatusBadge
import dev.mibot.runtime.ui.design.WorkspaceSectionCard
import dev.mibot.runtime.ui.deviceConnectionLabel

private val WifiProfiles = listOf("PC", "PHONE", "AP")

/**
 * L2 子页：BLE 扫描配对、GATT 建链诊断与 ESP Wi-Fi 配网。
 * 配对仅建立系统蓝牙关系，本页不发送任何底盘运动指令。
 */
@Composable
fun ConnectionBleSetupPage(
    model: RobotViewModel,
    landscape: Boolean,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val ble by model.espBle.state.collectAsStateWithLifecycle()
    val colors = MiBotTheme.colors

    var profile by remember(model) { mutableStateOf("PHONE") }
    var ssid by remember(model) { mutableStateOf("") }
    var password by remember(model) { mutableStateOf("") }
    var diagRetry by remember(model) { mutableStateOf(model.espBle.taskStatusDiagEnabled()) }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { grants ->
        if (grants.values.all { it }) model.espBle.scan()
    }
    val requestScan = {
        val permissions = if (Build.VERSION.SDK_INT >= 31) {
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        permissionLauncher.launch(permissions)
    }

    val scanAndConnectCard: @Composable () -> Unit = {
        WorkspaceSectionCard(
            modifier = Modifier.testTag("connection-ble-scan-card"),
            title = "BLE 设备扫描与 GATT 连接",
            subtitle = "配对仅是系统蓝牙关系；GATT 可读不代表已获得 ESP 运动控制权。",
            trailing = {
                StatusBadge(
                    label = deviceConnectionLabel(ble.connection),
                    tone = when (ble.connection) {
                        "CONNECTED" -> SemanticTone.ONLINE
                        "CONNECTING" -> SemanticTone.ACCENT
                        else -> SemanticTone.OFFLINE
                    },
                    leadingDot = true,
                )
            },
        ) {
            Text(
                text = "扫描：${if (ble.scanning) "进行中" else "未运行"} · 配对：${bleBondLabel(ble.bond)} · GATT：${bleAccessLabel(ble.access)}",
                style = MiBotTheme.typography.caption,
                color = colors.textSecondary,
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
            ) {
                Button(
                    onClick = requestScan,
                    enabled = !ble.scanning,
                    shape = RoundedCornerShape(MiBotRadius.sm),
                    modifier = Modifier.weight(1f).height(36.dp).testTag("connection-ble-scan"),
                ) { Text(if (ble.scanning) "扫描中…" else "授权并扫描", style = MiBotTheme.typography.label) }
                OutlinedButton(
                    onClick = model.espBle::stopScan,
                    enabled = ble.scanning,
                    shape = RoundedCornerShape(MiBotRadius.sm),
                    modifier = Modifier.weight(1f).height(36.dp).testTag("connection-ble-stop-scan"),
                ) { Text("停止扫描", style = MiBotTheme.typography.label) }
            }

            if (ble.devices.isEmpty()) {
                Text("尚未发现 BLE 设备。", style = MiBotTheme.typography.caption, color = colors.textMuted)
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    ble.devices.forEach { device ->
                        FilterChip(
                            selected = ble.selected == device.address,
                            onClick = { model.espBle.select(device.address) },
                            label = {
                                Text(
                                    text = "${device.name} · ${device.address} · ${device.rssi} dBm · ${
                                        if (device.bonded) "已绑定" else "未绑定"
                                    }",
                                    style = MiBotTheme.typography.caption,
                                )
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
            ) {
                OutlinedButton(
                    onClick = model.espBle::pairSelected,
                    enabled = ble.selected.isNotBlank() && ble.bond != "PAIRING",
                    shape = RoundedCornerShape(MiBotRadius.sm),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                    modifier = Modifier.weight(1f).height(36.dp).testTag("connection-ble-pair"),
                ) { Text("系统配对", style = MiBotTheme.typography.label) }
                Button(
                    onClick = model.espBle::connectSelected,
                    enabled = ble.selected.isNotBlank() && ble.connection != "CONNECTING" && ble.connection != "CONNECTED",
                    shape = RoundedCornerShape(MiBotRadius.sm),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                    modifier = Modifier.weight(1f).height(36.dp).testTag("connection-ble-connect"),
                ) { Text("连接 GATT", style = MiBotTheme.typography.label) }
                OutlinedButton(
                    onClick = model.espBle::disconnect,
                    enabled = ble.connection != "DISCONNECTED",
                    shape = RoundedCornerShape(MiBotRadius.sm),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                    modifier = Modifier.weight(0.8f).height(36.dp).testTag("connection-ble-disconnect-sub"),
                ) { Text("断开", style = MiBotTheme.typography.label) }
            }

            if (ble.bond != "BONDED") {
                Surface(
                    color = colors.accentContainer.copy(alpha = if (colors.isDark) 0.45f else 0.55f),
                    shape = RoundedCornerShape(MiBotRadius.sm),
                    border = BorderStroke(1.dp, colors.accentPrimary.copy(alpha = 0.3f)),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(MiBotSpacing.xs),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text("未绑定设备配对步骤（配对码 724244）", style = MiBotTheme.typography.label, color = colors.accentPrimary)
                        Text(
                            text = "点「连接 GATT」后，ESP 保护特征会触发系统在通知栏发「配对请求」（不会自动弹框）。请下拉通知栏点「配对请求 → 配对」；若系统再次弹出，请再点一次「配对」。",
                            style = MiBotTheme.typography.caption,
                            color = colors.textSecondary,
                        )
                    }
                }
            }

            if (ble.error.isNotBlank()) {
                Text(
                    text = bleErrorLabel(ble.error),
                    style = MiBotTheme.typography.caption,
                    color = colors.statusDanger,
                )
            }
        }
    }

    val provisionAndDiagColumn: @Composable () -> Unit = {
        Column(verticalArrangement = Arrangement.spacedBy(MiBotSpacing.xs)) {
            WorkspaceSectionCard(
                modifier = Modifier.testTag("connection-ble-provision-card"),
                title = "经 BLE 下发 ESP Wi-Fi 配网",
                subtitle = "凭据仅在本页内存中暂存并下发，不落盘保存。",
            ) {
                MiBotSegmentedBar(
                    items = WifiProfiles,
                    selected = profile,
                    labelOf = { it },
                    onSelect = { profile = it },
                    tagOf = { "connection-ble-profile-${it.lowercase()}" },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = ssid,
                    onValueChange = { ssid = it.take(32) },
                    label = { Text("Wi-Fi 名称（SSID）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("connection-ble-ssid"),
                )
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it.take(63) },
                    label = { Text("Wi-Fi 密码") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth().testTag("connection-ble-password"),
                )
                Button(
                    onClick = {
                        model.espBle.provision(profile, ssid, password)
                        password = ""
                    },
                    enabled = ble.connection == "CONNECTED" && ssid.isNotBlank(),
                    shape = RoundedCornerShape(MiBotRadius.sm),
                    modifier = Modifier.fillMaxWidth().testTag("connection-ble-provision-send"),
                ) { Text("发送配网资料", style = MiBotTheme.typography.label) }

                val resultLabel = when (ble.provisionResult) {
                    "QUEUED_ASSOCIATION_UNVERIFIED" -> "已排队；ESP 是否连上 Wi-Fi 未验证"
                    "QUEUE_REJECTED" -> "ESP 拒绝排队"
                    "SENDING" -> "正在发送…"
                    "SENT_UNCONFIRMED" -> "已发送；结果未确认"
                    "NOT_SENT" -> "尚未发送"
                    else -> "状态：${ble.provisionResult}"
                }
                Text(
                    text = "配网结果：$resultLabel",
                    style = MiBotTheme.typography.caption,
                    color = if (ble.provisionResult == "QUEUE_REJECTED") colors.statusDanger else colors.textSecondary,
                    modifier = Modifier.testTag("connection-ble-provision-result"),
                )
            }

            WorkspaceSectionCard(
                modifier = Modifier.testTag("connection-ble-diag-card"),
                title = "BLE 协议诊断",
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("TASKSTATUS 缺包重试", style = MiBotTheme.typography.body, color = colors.textPrimary)
                        Text(
                            text = "默认关闭；开启后缺包会再试两次（单次最多多等约 17 秒才断链），仅排查读不回包时开启。",
                            style = MiBotTheme.typography.caption,
                            color = colors.textMuted,
                        )
                    }
                    Switch(
                        checked = diagRetry,
                        onCheckedChange = {
                            diagRetry = it
                            model.espBle.setTaskStatusDiagEnabled(it)
                        },
                        modifier = Modifier.testTag("connection-ble-diag-retry"),
                    )
                }
            }
        }
    }

    Column(
        modifier = modifier.testTag("connection-ble-setup-page"),
        verticalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
        ) {
            TextButton(
                onClick = onBack,
                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                modifier = Modifier.height(34.dp).testTag("connection-ble-back"),
            ) { Text("← 返回连接", style = MiBotTheme.typography.label) }
            Text("BLE 扫描配对与 Wi-Fi 配网", style = MiBotTheme.typography.sectionTitle, color = colors.textPrimary)
        }
        HorizontalDivider(color = colors.borderSubtle)

        if (landscape) {
            Row(
                modifier = Modifier.fillMaxWidth().weight(1f),
                horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
            ) {
                Column(
                    modifier = Modifier.weight(1.05f).fillMaxHeight().verticalScroll(rememberScrollState()),
                ) { scanAndConnectCard() }
                Column(
                    modifier = Modifier.weight(0.95f).fillMaxHeight().verticalScroll(rememberScrollState()),
                ) { provisionAndDiagColumn() }
            }
        } else {
            Column(
                modifier = Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
            ) {
                scanAndConnectCard()
                provisionAndDiagColumn()
            }
        }
    }
}