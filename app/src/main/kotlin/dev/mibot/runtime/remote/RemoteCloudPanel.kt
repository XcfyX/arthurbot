package dev.mibot.runtime.remote

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
fun RemoteCloudPanel(gateway: RemoteCloudGateway, modifier: Modifier = Modifier) {
    val status by gateway.state.collectAsStateWithLifecycle()
    val clipboard = LocalClipboardManager.current
    val saved = remember(gateway) { gateway.savedConfig() }
    var endpoint by remember(saved?.endpoint) { mutableStateOf(saved?.endpoint.orEmpty()) }
    var deviceId by remember(saved?.deviceId) { mutableStateOf(saved?.deviceId.orEmpty()) }
    var viewerId by remember { mutableStateOf("") }
    var viewerJwk by remember { mutableStateOf("") }
    var allowControl by remember { mutableStateOf(false) }
    var viewerCertificate by remember { mutableStateOf("") }
    var revokeViewerId by remember { mutableStateOf("") }
    val publicJwk = remember(gateway, deviceId, status) { if (deviceId.isBlank()) null else gateway.devicePublicJwk() }
    Column(modifier.clip(RoundedCornerShape(10.dp)).background(MaterialTheme.colorScheme.surfaceVariant).padding(12.dp).testTag("remote-cloud-panel"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("互联网远控 / 视频信令", style = MaterialTheme.typography.titleSmall)
        Text("状态：$status。视频与控制独立；Worker 只接受已授权 grant。", style = MaterialTheme.typography.labelSmall)
        OutlinedTextField(endpoint, { endpoint = it.take(2048) }, label = { Text("Worker WSS 地址") }, singleLine = true, placeholder = { Text("wss://example.workers.dev") }, modifier = Modifier.fillMaxWidth().testTag("remote-cloud-endpoint"))
        OutlinedTextField(deviceId, { deviceId = it.take(64) }, label = { Text("设备 ID") }, singleLine = true, modifier = Modifier.fillMaxWidth().testTag("remote-cloud-device"))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { gateway.saveConfig(endpoint, deviceId) }, modifier = Modifier.testTag("remote-cloud-save")) { Text("保存并连接") }
            OutlinedButton(onClick = { gateway.clearConfig() }, modifier = Modifier.testTag("remote-cloud-clear")) { Text("清除") }
        }
        if (publicJwk != null) Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("设备公钥已生成；将此 JWK 登记到 Worker DEVICE_KEYS_JSON：$publicJwk", style = MaterialTheme.typography.labelSmall, modifier = Modifier.weight(1f))
            TextButton(onClick = { clipboard.setText(AnnotatedString(publicJwk)) }) { Text("复制") }
        }
        Text("配对可信 Viewer（一次性授权；浏览器保存本机私钥，证书有效 90 天）", style = MaterialTheme.typography.labelMedium)
        OutlinedTextField(viewerId, { viewerId = it.take(80); viewerCertificate = "" }, label = { Text("Viewer ID") }, singleLine = true, modifier = Modifier.fillMaxWidth().testTag("remote-viewer-id"))
        OutlinedTextField(viewerJwk, { viewerJwk = it.take(2048); viewerCertificate = "" }, label = { Text("浏览器公钥 JWK") }, minLines = 2, modifier = Modifier.fillMaxWidth().testTag("remote-viewer-jwk"))
        Row {
            Checkbox(checked = allowControl, onCheckedChange = { allowControl = it; viewerCertificate = "" }, modifier = Modifier.testTag("remote-viewer-control-scope"))
            Text("允许远程驾驶（包含受限 HOLD/RELEASE 与 STOP）", style = MaterialTheme.typography.bodySmall, modifier = Modifier.align(androidx.compose.ui.Alignment.CenterVertically))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { viewerCertificate = gateway.createViewerCertificate(viewerId, viewerJwk, allowControl).orEmpty() }, enabled = deviceId.isNotBlank() && viewerId.isNotBlank() && viewerJwk.isNotBlank(), modifier = Modifier.testTag("remote-viewer-approve")) {
                Text("签发 Viewer 配对证书")
            }
            if (viewerCertificate.isNotEmpty()) TextButton(onClick = { clipboard.setText(AnnotatedString(viewerCertificate)) }) {
                Text("复制证书")
            }
        }
        if (viewerCertificate.isNotEmpty()) OutlinedTextField(
            value = viewerCertificate, onValueChange = {}, readOnly = true,
            label = { Text(if (allowControl) "已授权信令与控制" else "仅授权信令") }, minLines = 2,
            modifier = Modifier.fillMaxWidth().testTag("remote-viewer-certificate"),
        )
        Text("撤销 Viewer 会立即关闭当前连接并阻止旧证书再次登录。设备离线时，撤销会在下次连线后同步。", style = MaterialTheme.typography.labelSmall)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            OutlinedTextField(revokeViewerId, { revokeViewerId = it.take(80) }, label = { Text("撤销 Viewer ID") }, singleLine = true, modifier = Modifier.weight(1f).testTag("remote-viewer-revoke-id"))
            OutlinedButton(onClick = { if (gateway.revokeViewer(revokeViewerId)) revokeViewerId = "" }, enabled = revokeViewerId.isNotBlank(), modifier = Modifier.testTag("remote-viewer-revoke")) { Text("撤销") }
        }
        Text("WSS 控制/遥测与共享 CameraX 的 WebRTC 发送已接入；STUN/TURN 由 Worker 的 ICE_SERVERS_JSON 提供。", style = MaterialTheme.typography.labelSmall)
    }
}
