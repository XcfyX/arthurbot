package dev.mibot.runtime.ui.connection

import android.os.SystemClock
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.mibot.runtime.RobotViewModel
import dev.mibot.runtime.ui.design.MiBotSpacing
import dev.mibot.runtime.ui.shell.ShellNavigator
import kotlinx.coroutines.delay

private enum class ConnectionSubpage {
    OVERVIEW,
    BLE_SETUP,
    REMOTE_ADVANCED,
}

/**
 * 连接模块入口：
 * - 总览页：横屏左右双列（左：车体三链路对等卡 + Wi-Fi 发现/修复 + 云台建链/转速 + 移动网络后备；
 *   右：扫码远程配置 + 局域网 Host/云端摘要 + Tailscale 寻址）；竖屏单列顺序排布；
 * - L2 子页（最多一层，无深层嵌套）：BLE 扫描配对与 Wi-Fi 配网、远程 Host 与云端中继高级管理。
 */
@Composable
fun ConnectionWorkspace(
    model: RobotViewModel,
    navigator: ShellNavigator,
    modifier: Modifier = Modifier,
) {
    @Suppress("UNUSED_VARIABLE")
    val nav = navigator
    val lifecycleOwner = LocalLifecycleOwner.current
    var subpage by rememberSaveable { mutableStateOf(ConnectionSubpage.OVERVIEW) }
    var nowMs by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }

    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                nowMs = SystemClock.elapsedRealtime()
                delay(500L)
            }
        }
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .padding(MiBotSpacing.xs)
            .testTag("connection-workspace"),
    ) {
        val isLandscape = maxWidth > maxHeight * 1.25f

        when (subpage) {
            ConnectionSubpage.BLE_SETUP -> ConnectionBleSetupPage(
                model = model,
                landscape = isLandscape,
                onBack = { subpage = ConnectionSubpage.OVERVIEW },
                modifier = Modifier.fillMaxSize(),
            )
            ConnectionSubpage.REMOTE_ADVANCED -> ConnectionRemoteAdvancedPage(
                model = model,
                landscape = isLandscape,
                onBack = { subpage = ConnectionSubpage.OVERVIEW },
                modifier = Modifier.fillMaxSize(),
            )
            ConnectionSubpage.OVERVIEW -> {
                if (isLandscape) {
                    Row(
                        modifier = Modifier.fillMaxSize().testTag("connection-overview"),
                        horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
                    ) {
                        Column(
                            modifier = Modifier
                                .weight(1.08f)
                                .fillMaxHeight()
                                .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
                        ) {
                            ChassisThreeLinkCard(
                                model = model,
                                nowMs = nowMs,
                                onOpenBleSetup = { subpage = ConnectionSubpage.BLE_SETUP },
                            )
                            EspWifiRepairCard(model = model)
                            GimbalConnectionCard(model = model)
                            MobileFallbackCard(model = model)
                        }
                        Column(
                            modifier = Modifier
                                .weight(0.92f)
                                .fillMaxHeight()
                                .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
                        ) {
                            RemoteConfigQrCard(model = model)
                            HostAndCloudSummaryCard(
                                model = model,
                                onOpenAdvanced = { subpage = ConnectionSubpage.REMOTE_ADVANCED },
                            )
                            TailscaleConfigCard(model = model)
                        }
                    }
                } else {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .testTag("connection-overview"),
                        verticalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
                    ) {
                        ChassisThreeLinkCard(
                            model = model,
                            nowMs = nowMs,
                            onOpenBleSetup = { subpage = ConnectionSubpage.BLE_SETUP },
                        )
                        EspWifiRepairCard(model = model)
                        GimbalConnectionCard(model = model)
                        RemoteConfigQrCard(model = model)
                        HostAndCloudSummaryCard(
                            model = model,
                            onOpenAdvanced = { subpage = ConnectionSubpage.REMOTE_ADVANCED },
                        )
                        MobileFallbackCard(model = model)
                        TailscaleConfigCard(model = model)
                    }
                }
            }
        }
    }
}