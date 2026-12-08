package dev.mibot.runtime.ui.connection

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
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.mibot.host.protocol.HostProtocol
import dev.mibot.runtime.RobotViewModel
import dev.mibot.runtime.remote.HostRemoteController
import dev.mibot.runtime.remote.RemoteCloudGateway
import dev.mibot.runtime.ui.design.ConfirmDestructiveDialog
import dev.mibot.runtime.ui.design.MiBotRadius
import dev.mibot.runtime.ui.design.MiBotSpacing
import dev.mibot.runtime.ui.design.MiBotTheme
import dev.mibot.runtime.ui.design.SemanticTone
import dev.mibot.runtime.ui.design.StatusBadge
import dev.mibot.runtime.ui.design.WorkspaceSectionCard

/**
 * L2 子页：远程 Host（局域网/Tailscale）与云端信令中继（Worker WSS + Viewer 证书）高级管理。
 * 采用统一设计系统令牌直接绑定 HostRemoteController 与 RemoteCloudGateway。
 */
@Composable
fun ConnectionRemoteAdvancedPage(
    model: RobotViewModel,
    landscape: Boolean,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MiBotTheme.colors
    Column(
        modifier = modifier.testTag("connection-remote-advanced-page"),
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
                modifier = Modifier.height(34.dp).testTag("connection-remote-back"),
            ) { Text("← 返回连接", style = MiBotTheme.typography.label) }
            Text("远程 Host 与云端中继高级管理", style = MiBotTheme.typography.sectionTitle, color = colors.textPrimary)
        }
        HorizontalDivider(color = colors.borderSubtle)

        if (landscape) {
            Row(
                modifier = Modifier.fillMaxWidth().weight(1f),
                horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
            ) {
                Column(
                    modifier = Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()),
                ) { HostRemoteDetailCard(controller = model.host) }
                Column(
                    modifier = Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()),
                ) { CloudGatewayDetailCard(gateway = model.cloudGateway) }
            }
        } else {
            Column(
                modifier = Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
            ) {
                HostRemoteDetailCard(controller = model.host)
                CloudGatewayDetailCard(gateway = model.cloudGateway)
            }
        }
    }
}

@Composable
private fun HostRemoteDetailCard(controller: HostRemoteController) {
    val enabled by controller.enabled.collectAsState()
    val notice by controller.notice.collectAsState()
    val labels by controller.pairedLabels.collectAsState()
    val requests by controller.pendingRequests.collectAsStateWithLifecycle()
    val status by remember(controller) { controller.statusTicker() }
        .collectAsStateWithLifecycle(initialValue = controller.status())
    val listening = status?.running == true
    val port = status?.port
    var showRevokeAllDialog by remember { mutableStateOf(false) }
    val colors = MiBotTheme.colors

    WorkspaceSectionCard(
        modifier = Modifier.testTag("connection-host-detail-card"),
        title = "局域网 Host 接入（Windows / iPad）",
        subtitle = "局域网自动发现；首次连接必须在手机上逐台批准。Host 远程连续驾驶默认开启。",
        trailing = {
            Switch(
                checked = enabled,
                onCheckedChange = controller::setEnabled,
                modifier = Modifier.testTag("connection-host-detail-switch"),
            )
        },
    ) {
        if (enabled) {
            StatusBadge(
                label = if (listening) "监听端口 $port（局域网明文 HTTP）" else "服务未在监听",
                tone = if (listening) SemanticTone.ONLINE else SemanticTone.STALE,
                leadingDot = true,
            )

            Text(
                text = if (requests.isEmpty()) "没有待批准连接请求" else "待批准连接（${requests.size}）",
                style = MiBotTheme.typography.label,
                color = colors.textPrimary,
            )
            requests.forEach { request ->
                Surface(
                    color = colors.surfaceSunken,
                    shape = RoundedCornerShape(MiBotRadius.sm),
                    border = BorderStroke(1.dp, colors.borderSubtle),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(MiBotSpacing.xs),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(request.label, style = MiBotTheme.typography.label, color = colors.textPrimary)
                            Text(
                                text = "${request.sourceAddress} · ${HostProtocol.PAIRING_CODE_TTL_MS / 1_000L}s 有效",
                                style = MiBotTheme.typography.caption,
                                color = colors.textSecondary,
                            )
                        }
                        OutlinedButton(
                            onClick = { controller.denyPairing(request.requestId) },
                            shape = RoundedCornerShape(MiBotRadius.xs),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                            modifier = Modifier.height(32.dp).testTag("connection-pair-deny-${request.requestId}"),
                        ) { Text("拒绝", style = MiBotTheme.typography.caption) }
                        Button(
                            onClick = { controller.approvePairing(request.requestId) },
                            shape = RoundedCornerShape(MiBotRadius.xs),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                            modifier = Modifier.height(32.dp).testTag("connection-pair-approve-${request.requestId}"),
                        ) { Text("批准", style = MiBotTheme.typography.caption) }
                    }
                }
            }

            Text(
                text = "已配对终端：${if (labels.isEmpty()) "无" else labels.joinToString("、")}",
                style = MiBotTheme.typography.caption,
                color = colors.textSecondary,
                modifier = Modifier.testTag("connection-host-paired"),
            )

            OutlinedButton(
                onClick = { showRevokeAllDialog = true },
                enabled = labels.isNotEmpty(),
                shape = RoundedCornerShape(MiBotRadius.sm),
                modifier = Modifier.fillMaxWidth().height(36.dp).testTag("connection-host-revoke-all"),
            ) { Text("移除全部终端并停止服务", style = MiBotTheme.typography.label, color = colors.statusDanger) }

            Text(
                text = "按住即续租（≤${HostProtocol.DRIVER_RENEW_INTERVAL_MS}ms），${HostProtocol.DRIVER_HOLD_TIMEOUT_MS}ms 无续租自动撤销；断线即交还驾驶权，不恢复旧运动。任何已配对终端均可发 STOP。",
                style = MiBotTheme.typography.caption,
                color = colors.textMuted,
            )
        } else {
            Text(
                text = "服务已关闭；开启后才开放局域网监听与配对。",
                style = MiBotTheme.typography.caption,
                color = colors.textMuted,
            )
        }

        if (notice.isNotBlank()) {
            Text(notice, style = MiBotTheme.typography.caption, color = colors.textSecondary)
        }
    }

    if (showRevokeAllDialog) {
        ConfirmDestructiveDialog(
            title = "移除全部已配对终端",
            message = "确认清除全部 ${labels.size} 台已配对终端并立刻停止 Host 服务？当前在线远控连接将被断开。",
            confirmLabel = "确认移除",
            onConfirm = {
                controller.revokeAllConsoles()
                showRevokeAllDialog = false
            },
            onDismiss = { showRevokeAllDialog = false },
        )
    }
}

@Composable
private fun CloudGatewayDetailCard(gateway: RemoteCloudGateway) {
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
    var showClearDialog by remember { mutableStateOf(false) }
    var copyHint by remember { mutableStateOf("") }
    val publicJwk = remember(gateway, deviceId, status) {
        if (deviceId.isBlank()) null else gateway.devicePublicJwk()
    }
    val colors = MiBotTheme.colors

    WorkspaceSectionCard(
        modifier = Modifier.testTag("connection-cloud-gateway-card"),
        title = "互联网远控与视频信令（Worker）",
        subtitle = "视频与控制独立；Worker 仅接受已授权 grant。",
        trailing = { StatusBadge(label = status.toString(), tone = SemanticTone.NEUTRAL) },
    ) {
        OutlinedTextField(
            value = endpoint,
            onValueChange = { endpoint = it.take(2048) },
            label = { Text("Worker WSS 地址") },
            placeholder = { Text("wss://example.workers.dev") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().testTag("connection-cloud-endpoint"),
        )
        OutlinedTextField(
            value = deviceId,
            onValueChange = { deviceId = it.take(64) },
            label = { Text("设备 ID") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().testTag("connection-cloud-device"),
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
        ) {
            Button(
                onClick = { gateway.saveConfig(endpoint, deviceId) },
                shape = RoundedCornerShape(MiBotRadius.sm),
                modifier = Modifier.weight(1f).height(36.dp).testTag("connection-cloud-save"),
            ) { Text("保存并连接", style = MiBotTheme.typography.label) }
            OutlinedButton(
                onClick = { showClearDialog = true },
                shape = RoundedCornerShape(MiBotRadius.sm),
                modifier = Modifier.weight(1f).height(36.dp).testTag("connection-cloud-clear"),
            ) { Text("清除配置", style = MiBotTheme.typography.label) }
        }

        if (publicJwk != null) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
            ) {
                Text(
                    text = "设备公钥 JWK（登记至 Worker DEVICE_KEYS_JSON）：$publicJwk",
                    style = MiBotTheme.typography.caption,
                    color = colors.textSecondary,
                    maxLines = 2,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    onClick = {
                        clipboard.setText(AnnotatedString(publicJwk))
                        copyHint = "已复制设备公钥 JWK"
                    },
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                ) { Text("复制", style = MiBotTheme.typography.caption) }
            }
        }

        HorizontalDivider(color = colors.borderSubtle)

        Text("签发可信 Viewer 配对证书（有效 90 天）", style = MiBotTheme.typography.label, color = colors.textPrimary)
        OutlinedTextField(
            value = viewerId,
            onValueChange = {
                viewerId = it.take(80)
                viewerCertificate = ""
            },
            label = { Text("Viewer ID") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().testTag("connection-viewer-id"),
        )
        OutlinedTextField(
            value = viewerJwk,
            onValueChange = {
                viewerJwk = it.take(2048)
                viewerCertificate = ""
            },
            label = { Text("浏览器公钥 JWK") },
            minLines = 2,
            modifier = Modifier.fillMaxWidth().testTag("connection-viewer-jwk"),
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(
                checked = allowControl,
                onCheckedChange = {
                    allowControl = it
                    viewerCertificate = ""
                },
                modifier = Modifier.testTag("connection-viewer-control-scope"),
            )
            Text(
                text = "授予此 Viewer 证书远程驾驶权限（受限 HOLD/RELEASE 与 STOP）",
                style = MiBotTheme.typography.caption,
                color = colors.textSecondary,
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
        ) {
            Button(
                onClick = {
                    viewerCertificate = gateway.createViewerCertificate(viewerId, viewerJwk, allowControl).orEmpty()
                },
                enabled = deviceId.isNotBlank() && viewerId.isNotBlank() && viewerJwk.isNotBlank(),
                shape = RoundedCornerShape(MiBotRadius.sm),
                modifier = Modifier.weight(1f).height(36.dp).testTag("connection-viewer-approve"),
            ) { Text("签发配对证书", style = MiBotTheme.typography.label) }
            if (viewerCertificate.isNotEmpty()) {
                OutlinedButton(
                    onClick = {
                        clipboard.setText(AnnotatedString(viewerCertificate))
                        copyHint = "已复制 Viewer 配对证书"
                    },
                    shape = RoundedCornerShape(MiBotRadius.sm),
                    modifier = Modifier.height(36.dp),
                ) { Text("复制证书", style = MiBotTheme.typography.label) }
            }
        }
        if (viewerCertificate.isNotEmpty()) {
            OutlinedTextField(
                value = viewerCertificate,
                onValueChange = {},
                readOnly = true,
                label = { Text(if (allowControl) "已授权信令与控制" else "仅授权信令") },
                minLines = 2,
                modifier = Modifier.fillMaxWidth().testTag("connection-viewer-certificate"),
            )
        }

        HorizontalDivider(color = colors.borderSubtle)

        Text(
            text = "撤销 Viewer 会立即断开其在线会话并阻止旧证书复用（离线时将在下次连线同步）。",
            style = MiBotTheme.typography.caption,
            color = colors.textMuted,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
        ) {
            OutlinedTextField(
                value = revokeViewerId,
                onValueChange = { revokeViewerId = it.take(80) },
                label = { Text("撤销 Viewer ID") },
                singleLine = true,
                modifier = Modifier.weight(1f).testTag("connection-viewer-revoke-id"),
            )
            OutlinedButton(
                onClick = {
                    if (gateway.revokeViewer(revokeViewerId)) {
                        copyHint = "已提交撤销：$revokeViewerId"
                        revokeViewerId = ""
                    }
                },
                enabled = revokeViewerId.isNotBlank(),
                shape = RoundedCornerShape(MiBotRadius.sm),
                modifier = Modifier.height(44.dp).testTag("connection-viewer-revoke"),
            ) { Text("撤销", style = MiBotTheme.typography.label) }
        }

        if (copyHint.isNotBlank()) {
            Text(copyHint, style = MiBotTheme.typography.caption, color = colors.statusOnline)
        }
    }

    if (showClearDialog) {
        ConfirmDestructiveDialog(
            title = "清除互联网中继配置",
            message = "确认清除 Worker WSS 地址与设备 ID？清除后互联网远控将断开。",
            confirmLabel = "确认清除",
            onConfirm = {
                gateway.clearConfig()
                endpoint = ""
                deviceId = ""
                showClearDialog = false
            },
            onDismiss = { showClearDialog = false },
        )
    }
}