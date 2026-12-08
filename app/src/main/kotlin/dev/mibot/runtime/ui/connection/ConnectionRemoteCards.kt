package dev.mibot.runtime.ui.connection

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.mibot.runtime.RobotViewModel
import dev.mibot.runtime.config.QrBitmap
import dev.mibot.runtime.config.TailscaleValidation
import dev.mibot.runtime.ui.design.MiBotRadius
import dev.mibot.runtime.ui.design.MiBotSpacing
import dev.mibot.runtime.ui.design.MiBotTheme
import dev.mibot.runtime.ui.design.SemanticTone
import dev.mibot.runtime.ui.design.StatusBadge
import dev.mibot.runtime.ui.design.WorkspaceSectionCard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 扫码远程配置卡（由原设置页迁入连接域）：
 * 二维码固定纯白底色，确保深色主题下同样可顺畅扫码。
 */
@Composable
fun RemoteConfigQrCard(
    model: RobotViewModel,
    modifier: Modifier = Modifier,
) {
    val state by model.remoteConfig.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val colors = MiBotTheme.colors
    var openHint by remember(state.primaryUrl) { mutableStateOf("") }

    LaunchedEffect(state.enabled) {
        if (state.enabled) model.refreshRemoteConfigAddresses()
    }

    val qrBitmap by produceState<ImageBitmap?>(initialValue = null, state.primaryUrl) {
        value = state.primaryUrl?.let { url ->
            withContext(Dispatchers.Default) {
                QrBitmap.encode(url, 768)?.asImageBitmap()
            }
        }
    }

    WorkspaceSectionCard(
        modifier = modifier.testTag("connection-qr-config-card"),
        title = "扫码远程配置",
        subtitle = "在手机或电脑浏览器修改设置，立即生效无需重启。",
        trailing = {
            Switch(
                checked = state.enabled,
                onCheckedChange = { model.setRemoteConfigEnabled(it) },
                modifier = Modifier.testTag("connection-qr-toggle"),
            )
        },
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            StatusBadge(
                label = when {
                    !state.enabled -> "未开启"
                    state.primaryLabel == null -> "暂无可用地址"
                    else -> "${state.primaryLabel} · 端口 ${state.port}"
                },
                tone = when {
                    !state.enabled -> SemanticTone.OFFLINE
                    state.primaryLabel != null -> SemanticTone.ONLINE
                    else -> SemanticTone.STALE
                },
                modifier = Modifier.testTag("connection-qr-address"),
            )
            if (state.enabled) {
                TextButton(
                    onClick = { model.refreshRemoteConfigToken() },
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                    modifier = Modifier.height(30.dp).testTag("connection-qr-refresh-token"),
                ) { Text("刷新 Token", style = MiBotTheme.typography.caption) }
            }
        }

        if (state.enabled && state.primaryUrl != null) {
            qrBitmap?.let { image ->
                Box(
                    modifier = Modifier.fillMaxWidth(),
                    contentAlignment = Alignment.Center,
                ) {
                    Image(
                        bitmap = image,
                        contentDescription = "远程配置二维码",
                        modifier = Modifier
                            .size(196.dp)
                            .background(Color.White, RoundedCornerShape(MiBotRadius.sm))
                            .padding(8.dp)
                            .testTag("connection-qr-image"),
                    )
                }
            }
            Text(
                text = state.primaryUrl!!,
                style = MiBotTheme.typography.telemetrySm,
                color = colors.textPrimary,
                modifier = Modifier.testTag("connection-qr-url"),
            )
            state.alternates.forEach { (label, url) ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
                ) {
                    Text("$label 备用", style = MiBotTheme.typography.caption, color = colors.textMuted)
                    Text(
                        text = url,
                        style = MiBotTheme.typography.caption,
                        color = colors.textSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }

        if (state.message.isNotBlank()) {
            Text(
                text = state.message,
                style = MiBotTheme.typography.caption,
                color = colors.textSecondary,
            )
        }

        if (state.primaryUrl != null) {
            OutlinedButton(
                onClick = {
                    val url = state.primaryUrl ?: return@OutlinedButton
                    val ok = launchExternalIntent(
                        context = context,
                        primary = Intent(Intent.ACTION_VIEW, Uri.parse(url)),
                    )
                    openHint = if (ok) "" else "无法打开本机浏览器，请复制地址在其他设备打开"
                },
                shape = RoundedCornerShape(MiBotRadius.sm),
                modifier = Modifier.fillMaxWidth().height(36.dp).testTag("connection-qr-open-browser"),
            ) { Text("在本机浏览器打开", style = MiBotTheme.typography.label) }
        }

        if (openHint.isNotBlank()) {
            Text(openHint, style = MiBotTheme.typography.caption, color = colors.statusDanger)
        }
    }
}

/**
 * 局域网 Host 与互联网远控摘要卡：
 * - 显式注明 Host 远程连续驾驶默认开启，不加手机端运行期开关（2026-11-30 裁定）；
 * - 提供进入 L2 高级管理页的入口。
 */
@Composable
fun HostAndCloudSummaryCard(
    model: RobotViewModel,
    onOpenAdvanced: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val hostEnabled by model.host.enabled.collectAsStateWithLifecycle()
    val pairedLabels by model.host.pairedLabels.collectAsStateWithLifecycle()
    val pendingRequests by model.host.pendingRequests.collectAsStateWithLifecycle()
    val cloudState by model.cloudGateway.state.collectAsStateWithLifecycle()
    val colors = MiBotTheme.colors

    WorkspaceSectionCard(
        modifier = modifier.testTag("connection-host-summary-card"),
        title = "远程 Host 与互联网中继",
        subtitle = "Host 远程连续驾驶默认开启（无手机端运行期开关）；首次接入须在本机批准。",
        trailing = {
            if (pendingRequests.isNotEmpty()) {
                StatusBadge(label = "待批准 ${pendingRequests.size}", tone = SemanticTone.WARNING, leadingDot = true)
            } else {
                StatusBadge(
                    label = if (hostEnabled) "Host 监听中" else "Host 未启",
                    tone = if (hostEnabled) SemanticTone.ONLINE else SemanticTone.OFFLINE,
                )
            }
        },
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("局域网 Host 监听服务", style = MiBotTheme.typography.body, color = colors.textPrimary)
                Text(
                    text = "同时承载局域网视频/控制与扫码配置页共享端口。",
                    style = MiBotTheme.typography.caption,
                    color = colors.textMuted,
                )
            }
            Switch(
                checked = hostEnabled,
                onCheckedChange = model.host::setEnabled,
                modifier = Modifier.testTag("connection-host-toggle"),
            )
        }

        Text(
            text = "已配对终端：${if (pairedLabels.isEmpty()) "无" else pairedLabels.joinToString("、")}",
            style = MiBotTheme.typography.caption,
            color = colors.textSecondary,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = "互联网信令网关：$cloudState",
            style = MiBotTheme.typography.caption,
            color = colors.textSecondary,
        )

        OutlinedButton(
            onClick = onOpenAdvanced,
            shape = RoundedCornerShape(MiBotRadius.sm),
            modifier = Modifier.fillMaxWidth().height(36.dp).testTag("connection-host-open-advanced"),
        ) {
            Text("远程 Host 与云端中继高级管理 →", style = MiBotTheme.typography.label)
        }
    }
}

/**
 * Tailscale 寻址配置卡（已从地图文件剥离归位至连接域）：
 * 仅保存主机与 tailnet 供远程寻址；预授权密钥只校验不落盘，不自动登录或启 VPN。
 */
@Composable
fun TailscaleConfigCard(
    model: RobotViewModel,
    modifier: Modifier = Modifier,
) {
    val initial = remember(model) { model.tailscaleConfig() }
    var host by rememberSaveable { mutableStateOf(initial.host) }
    var tailnet by rememberSaveable { mutableStateOf(initial.tailnet) }
    var authKey by remember { mutableStateOf("") }
    var hint by remember { mutableStateOf("") }
    var savedHost by remember { mutableStateOf(initial.host) }
    val colors = MiBotTheme.colors

    WorkspaceSectionCard(
        modifier = modifier.testTag("connection-tailscale-card"),
        title = "Tailscale 寻址配置",
        subtitle = "仅保存主机名或 100.x 地址便于远程找到 MiBot；不在此登录或开启 VPN。",
        trailing = {
            StatusBadge(
                label = if (savedHost.isNotBlank()) "已配置" else "未配置",
                tone = if (savedHost.isNotBlank()) SemanticTone.ONLINE else SemanticTone.OFFLINE,
            )
        },
    ) {
        OutlinedTextField(
            value = host,
            onValueChange = { host = it.take(TailscaleValidation.MAX_HOST) },
            label = { Text("主机名 / 100.x.y.z（可带 :端口）") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().testTag("connection-tailscale-host"),
        )
        OutlinedTextField(
            value = tailnet,
            onValueChange = { tailnet = it.take(TailscaleValidation.MAX_TAILNET) },
            label = { Text("Tailnet（可选）") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().testTag("connection-tailscale-tailnet"),
        )
        OutlinedTextField(
            value = authKey,
            onValueChange = { authKey = it.take(TailscaleValidation.MAX_KEY) },
            label = { Text("预授权密钥（可选，仅校验不落盘）") },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            modifier = Modifier.fillMaxWidth().testTag("connection-tailscale-key"),
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
        ) {
            OutlinedButton(
                onClick = {
                    hint = model.saveTailscale(host, tailnet, authKey)
                    authKey = ""
                    savedHost = model.tailscaleConfig().host
                },
                shape = RoundedCornerShape(MiBotRadius.sm),
                modifier = Modifier.weight(1f).height(36.dp).testTag("connection-tailscale-save"),
            ) { Text("保存", style = MiBotTheme.typography.label) }
            OutlinedButton(
                onClick = {
                    model.clearTailscale()
                    host = ""
                    tailnet = ""
                    authKey = ""
                    savedHost = ""
                    hint = "已清空 Tailscale 配置"
                },
                shape = RoundedCornerShape(MiBotRadius.sm),
                modifier = Modifier.weight(1f).height(36.dp).testTag("connection-tailscale-clear"),
            ) { Text("清空", style = MiBotTheme.typography.label) }
        }

        if (hint.isNotBlank()) {
            Text(
                text = hint,
                style = MiBotTheme.typography.caption,
                color = if (hint.startsWith("已")) colors.statusOnline else colors.statusDanger,
                modifier = Modifier.testTag("connection-tailscale-hint"),
            )
        }
    }
}