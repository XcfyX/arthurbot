package dev.mibot.runtime.remote

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import java.text.DateFormat
import java.util.Date
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.mibot.host.protocol.HostProtocol

/**
 * The operator's side of the remote service: an explicit switch, phone-only first-connection
 * approval, and the list of consoles already trusted.
 *
 * The service is off unless the switch is on. LAN clients can request access but cannot approve it.
 *
 * Accepting a remote console is a software action only. Nothing on this panel starts motion, and the
 * real-device handshake still needs the operator present.
 */
@Composable
fun HostRemotePanel(controller: HostRemoteController, modifier: Modifier = Modifier) {
    val enabled by controller.enabled.collectAsState()
    val notice by controller.notice.collectAsState()
    val labels by controller.pairedLabels.collectAsState()
    val requests by controller.pendingRequests.collectAsStateWithLifecycle()
    // Collected, not snapshotted: the pairing code expires on the clock and the connection count
    // changes with each console, and neither is a value a remember key could observe.
    val status by remember(controller) { controller.statusTicker() }
        .collectAsStateWithLifecycle(initialValue = controller.status())
    val listening = status?.running == true
    val port = status?.port

    Column(
        modifier.clip(RoundedCornerShape(10.dp)).background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(12.dp).testTag("host-remote-panel"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Column {
                Text("Windows 局域网接入", style = MaterialTheme.typography.titleSmall)
                Text("自动发现；首次连接必须在手机上逐台批准", style = MaterialTheme.typography.labelSmall)
            }
            Switch(checked = enabled, onCheckedChange = controller::setEnabled, modifier = Modifier.testTag("host-remote-switch"))
        }

        if (enabled) {
            Text(
                if (listening) "监听端口 $port（明文 HTTP，仅限局域网）" else "服务未在监听",
                style = MaterialTheme.typography.labelSmall,
            )
            Text(if (requests.isEmpty()) "没有待批准请求" else "待批准连接 (" + requests.size + ")", style = MaterialTheme.typography.titleSmall)
            requests.forEach { request ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text(request.label, style = MaterialTheme.typography.titleSmall)
                        Text(
                            request.sourceAddress + " · " + request.createdAtMs +
                                " · " + (HostProtocol.PAIRING_CODE_TTL_MS / 1_000L) + " 秒内有效",
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                    OutlinedButton(onClick = { controller.denyPairing(request.requestId) }, modifier = Modifier.testTag("pair-deny-" + request.requestId)) { Text("拒绝") }
                    Button(onClick = { controller.approvePairing(request.requestId) }, modifier = Modifier.testTag("pair-approve-" + request.requestId)) { Text("批准") }
                }
            }
            Text(
                "已配对终端：${if (labels.isEmpty()) "无" else labels.joinToString("、")}",
                style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.testTag("host-remote-paired"),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                // Says what the button does, not just what it clears: it also stops the service and
                // drops every live connection, which is what actually ends a remote press.
                OutlinedButton(onClick = controller::revokeAllConsoles, enabled = labels.isNotEmpty()) {
                    Text("移除全部终端并停止服务")
                }
            }
            Text(
                "驾驶者按住即续租（≤" + HostProtocol.DRIVER_RENEW_INTERVAL_MS + "ms），Host " +
                    HostProtocol.DRIVER_HOLD_TIMEOUT_MS + "ms 无续租立即撤销；驾驶者断线立刻交还驾驶权，" +
                    "不自动恢复旧运动。STOP / 急停任何已配对终端都可发。",
                style = MaterialTheme.typography.labelSmall,
            )
            Text(
                "真实两台设备的连接与运动验收需要用户在场（DEVICE-VERIFICATION-PENDING）；" +
                    "本服务不开放任意 shell，也不新增第二条电机输出路径。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        if (notice.isNotBlank()) Text(notice, style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
fun HostPairingApprovalDialog(controller: HostRemoteController) {
    val requests by controller.pendingRequests.collectAsStateWithLifecycle()
    val request = requests.firstOrNull() ?: return
    AlertDialog(
        onDismissRequest = { },
        title = { Text("Windows 连接请求") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(request.label, style = MaterialTheme.typography.titleMedium)
                Text("来源：" + request.sourceAddress)
                Text("请求时间：" + DateFormat.getDateTimeInstance().format(Date(request.createdAtMs)))
                request.verificationCode?.let { code ->
                    Text("一次性配对码：" + code, style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.testTag("pair-verification-code"))
                    Text("另一台设备会显示同一组数字；不一致就拒绝。", style = MaterialTheme.typography.bodySmall)
                }
                Text("批准后此设备将保存为可信控制端。请确认这是你发起的连接。")
            }
        },
        confirmButton = { Button(onClick = { controller.approvePairing(request.requestId) }) { Text("批准一次") } },
        dismissButton = { OutlinedButton(onClick = { controller.denyPairing(request.requestId) }) { Text("拒绝") } },
    )
}
