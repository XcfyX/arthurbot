package dev.mibot.runtime.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import dev.mibot.runtime.esp.DegradedWheels
import dev.mibot.runtime.esp.WheelModeState

private val wheelInk = Color(0xFF294958)
private val wheelMuted = Color(0xFF718B99)
private val wheelAccent = Color(0xFF278B78)
private val wheelWarn = Color(0xFFB45309)
private val wheelCard = Color(0xFFE9F2F5)

/**
 * Driver-facing wheel mode: four wheels, three wheels (choose the bad one) or two wheels (choose the
 * pair to take out of service).
 *
 * Only the user's `WHEELMASK` choice exists here. `autoSuspect` is shown as a hint and nothing else:
 * there is no "auto recover", "apply detection" or latch-clearing button, because the firmware's
 * automatic layer reports a suspicion and grants no authority. `ALL` (all four disabled) is never
 * offered.
 */
@Composable
fun MiBotWheelModePanel(
    state: WheelModeState,
    onMask: (Int) -> Unit,
    compact: Boolean = false,
    onClearFault: (() -> Unit)? = null,
) {
    val connected = state.commandReachable
    val known = state.maskKnown
    // A mask the link cannot read back is still a mask the operator may set: WHEELMASK carries the
    // value to the ESP, and the firmware's ACK/next STATUS is the authority (D041).
    val canSwitch = state.commandReachable
    val mask = DegradedWheels.sanitize(state.mask)
    val degraded = state.degraded
    val mode = if (known) DegradedWheels.modeText(mask) else "未知（此链路不上报掩码）"
    var expanded by remember { mutableStateOf(false) }

    if (compact && !expanded) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = "驱动模式：" + mode,
                color = if (degraded) wheelWarn else wheelInk,
                style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.weight(1f).testTag("v1-wheel-mode-summary"),
            )
            TextButton(
                onClick = { expanded = true },
                enabled = state.commandReachable,
                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                modifier = Modifier.height(28.dp).testTag("v1-wheel-mode-open"),
            ) { Text("更改", color = wheelAccent, style = MaterialTheme.typography.labelSmall) }
        }
        return
    }

    Surface(color = wheelCard, shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth().testTag("v1-wheel-mode-panel")) {
        Column(Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("驱动模式", color = wheelInk, style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f))
                Text(mode, color = if (degraded) wheelWarn else wheelAccent,
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.testTag("v1-wheel-mode-current"))
                if (compact) TextButton(
                    onClick = { expanded = false },
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                    modifier = Modifier.height(28.dp),
                ) { Text("收起", color = wheelMuted, style = MaterialTheme.typography.labelSmall) }
            }

            // What the speed layer itself holds at zero; a mismatch is reported, not smoothed over.
            val speedDisabled = DegradedWheels.disabledFieldText(state.wheelDisabled)
            val maskNames = DegradedWheels.maskedNames(mask)
            when {
                speedDisabled == null -> Text("固件速度层禁用：无（或未上报）", color = wheelMuted,
                    style = MaterialTheme.typography.labelSmall)
                speedDisabled != maskNames && known -> Text(
                    "固件回报不一致：掩码 $maskNames / 速度层 $speedDisabled；以固件为准",
                    color = wheelWarn, style = MaterialTheme.typography.labelSmall)
                else -> Text("固件速度层禁用：$speedDisabled", color = wheelMuted,
                    style = MaterialTheme.typography.labelSmall)
            }

            DegradedWheels.suspectText(state.autoSuspect)?.let {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        it,
                        color = wheelWarn,
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.weight(1f).testTag("v1-wheel-mode-suspect"),
                    )
                    if (onClearFault != null) {
                        OutlinedButton(
                            onClick = onClearFault,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                            modifier = Modifier.height(28.dp).testTag("v1-wheel-clear-fault"),
                        ) { Text("解除报警", style = MaterialTheme.typography.labelSmall) }
                    }
                }
            }

            Text("四轮", color = wheelMuted, style = MaterialTheme.typography.labelSmall)
            FilterChip(selected = mask == 0, enabled = canSwitch,
                onClick = { onMask(0) }, label = { Text("四轮全开") },
                modifier = Modifier.testTag("v1-wheel-mode-four"))

            Text("三轮（选被屏蔽的那一只）", color = wheelMuted, style = MaterialTheme.typography.labelSmall)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                DegradedWheels.wheelNames.forEachIndexed { index, name ->
                    FilterChip(selected = mask == (1 shl index), enabled = canSwitch,
                        onClick = { onMask(1 shl index) }, label = { Text(name) },
                        modifier = Modifier.testTag("v1-wheel-mode-three-$name"))
                }
            }

            Text("二轮（选被屏蔽的两只，每侧各一只）", color = wheelMuted,
                style = MaterialTheme.typography.labelSmall)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                DegradedWheels.twoWheelChoices.forEach { choice ->
                    FilterChip(selected = mask == choice.mask, enabled = canSwitch,
                        onClick = { onMask(choice.mask) },
                        label = { Text(choice.label.removePrefix("二轮（").removeSuffix("）")) },
                        modifier = Modifier.testTag("v1-wheel-mode-two-${choice.mask}"))
                }
            }

            if (degraded) Text(
                "降级限速：PWM ≤ ${state.manualPwmCeiling}（固件上报）；自动规划、探索、回家已停用，手动驾驶可用",
                color = wheelMuted, style = MaterialTheme.typography.labelSmall,
            )
            if (state.receipt.startsWith("WHEELMASK_REJECTED")) Text(
                "切换未生效：" + state.receipt.removePrefix("WHEELMASK_REJECTED:"),
                color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.testTag("v1-wheel-mode-receipt"))
            else if (state.receipt == "SENT_NOT_ACKNOWLEDGED") Text(
                "已发送切换请求，等待 ESP 回执…", color = wheelMuted,
                style = MaterialTheme.typography.labelSmall)
            else if (state.receipt == "WHEELMASK_ACKNOWLEDGED") Text(
                "固件已回执，等待状态确认…", color = wheelMuted,
                style = MaterialTheme.typography.labelSmall)
            if (!connected) Text("连接机器人后可以切换模式", color = wheelMuted,
                style = MaterialTheme.typography.labelSmall)
            else if (!known) Text("当前链路不回读掩码；仍可设置，结果以固件回执/下一帧状态为准",
                color = wheelMuted, style = MaterialTheme.typography.labelSmall)
        }
    }
}
