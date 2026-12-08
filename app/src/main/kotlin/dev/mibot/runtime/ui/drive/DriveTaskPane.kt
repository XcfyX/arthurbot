package dev.mibot.runtime.ui.drive

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import dev.mibot.core.link.EspFiniteGoal
import dev.mibot.runtime.RobotViewModel
import dev.mibot.runtime.esp.EspTaskSubmissionState
import dev.mibot.runtime.ui.design.AckActionButton
import dev.mibot.runtime.ui.design.AckActionState
import dev.mibot.runtime.ui.design.AckButtonStyle
import dev.mibot.runtime.ui.design.ConfirmDestructiveDialog
import dev.mibot.runtime.ui.design.MiBotRadius
import dev.mibot.runtime.ui.design.MiBotSegmentedBar
import dev.mibot.runtime.ui.design.MiBotSpacing
import dev.mibot.runtime.ui.design.MiBotTheme
import dev.mibot.runtime.ui.design.SemanticTone
import dev.mibot.runtime.ui.design.StatusBadge
import dev.mibot.runtime.ui.design.WorkspaceSectionCard
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.security.SecureRandom
import java.util.Locale
import kotlin.math.abs

private enum class FiniteStepKind(val wire: String, val label: String) {
    MOVE("MOVE", "直行"),
    TURN("ROT", "转向"),
    ARC("ARC", "弧线"),
}

/**
 * 有限目标任务子模式（由 ESP 固件执行）：
 * - 支持 MOVE / TURN / ARC 队列编排（上限 16 步），同步至左侧轨迹叠加预览；
 * - 显式区分 App 侧停止围栏（STOP_LATCHED -> 解除停止并准备任务）；
 * - 急停由面板底部常驻红底 STOP 统一承载，本屏不重复放第二枚急停按钮。
 */
@Composable
fun DriveTaskPane(
    model: RobotViewModel,
    onPlanChanged: (List<EspFiniteGoal.Step>) -> Unit,
    modifier: Modifier = Modifier,
) {
    val links = model.links
    val linkView by links.view.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current
    val colors = MiBotTheme.colors

    var readinessRevision by remember { mutableIntStateOf(0) }
    val taskLink = remember(linkView, readinessRevision) { links.navigationTaskStatus() }
    val online = taskLink.available

    var goal by remember { mutableStateOf<JSONObject?>(null) }
    var result by remember { mutableStateOf<JSONObject?>(null) }
    var imu by remember { mutableStateOf<JSONObject?>(null) }
    var queue by remember { mutableStateOf<List<EspFiniteGoal.Step>>(emptyList()) }
    var kind by remember { mutableStateOf(FiniteStepKind.MOVE) }
    var distance by remember { mutableStateOf("300") }
    var angle by remember { mutableStateOf("90") }
    var radius by remember { mutableStateOf("400") }
    var pwm by remember { mutableStateOf("60") }
    var left by remember { mutableStateOf(true) }
    var reverse by remember { mutableStateOf(false) }
    var taskIdState by remember(model.esp) { mutableIntStateOf(model.esp.savedFiniteGoalId()) }
    var submitState by remember { mutableStateOf<AckActionState>(AckActionState.Idle) }
    var prepareMessage by remember { mutableStateOf("") }
    var showClearDialog by remember { mutableStateOf(false) }
    var imuExpanded by remember { mutableStateOf(false) }

    LaunchedEffect(lifecycleOwner, linkView.mode, taskLink.taskLink, taskLink.boot, taskIdState) {
        goal = null
        result = null
        val boot = taskLink.boot
        if (boot != null) {
            lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    goal = links.queryFiniteGoal(boot)
                    if (taskIdState > 0) result = links.queryFiniteGoalById(taskIdState, boot)
                    delay(800L)
                }
            }
        }
    }

    LaunchedEffect(lifecycleOwner, linkView.mode, taskLink.taskLink, taskLink.boot, taskLink.available) {
        imu = null
        if (!taskLink.available) return@LaunchedEffect
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                val latest = links.navigationTaskStatus()
                if (!latest.available) {
                    imu = null
                    delay(2_000L)
                    continue
                }
                imu = links.readNavigationImu(maxAgeMs = 2_000L)?.raw
                delay(2_000L)
            }
        }
    }

    val currentStep = buildDriveFiniteStep(kind, distance, angle, radius, pwm, left, reverse)
    val displayedPlan = if (queue.isEmpty()) listOfNotNull(currentStep) else queue
    LaunchedEffect(displayedPlan) { onPlanChanged(displayedPlan) }

    val idle = goal?.let { it.has("active") && !it.optBoolean("active") } == true
    val stopLatched = taskLink.reason == "STOP_LATCHED"
    val submitting = submitState is AckActionState.Submitting
    val allowed = taskLink.readyToSubmit && idle && !submitting

    val badgePair = when {
        !online -> "设备离线" to SemanticTone.OFFLINE
        goal?.optBoolean("active") == true -> "执行中" to SemanticTone.ACCENT
        allowed -> "设备就绪" to SemanticTone.ONLINE
        stopLatched -> "需重新授权运动" to SemanticTone.STALE
        !taskLink.readyToSubmit -> "设备未就绪" to SemanticTone.WARNING
        else -> "检查中" to SemanticTone.NEUTRAL
    }

    Column(
        modifier = modifier
            .verticalScroll(rememberScrollState())
            .testTag("drive-task-pane"),
        verticalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
    ) {
        // 就绪状态行 + STOP_LATCHED 授权出口
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text("ESP 有限目标队列", style = MiBotTheme.typography.sectionTitle, color = colors.textPrimary)
            StatusBadge(label = badgePair.first, tone = badgePair.second, leadingDot = true)
        }

        if (stopLatched && online) {
            AckActionButton(
                label = "解除停止并准备任务",
                state = AckActionState.Idle,
                style = AckButtonStyle.OUTLINED,
                showInlineFeedback = false,
                testTag = "drive-task-prepare",
                onClick = {
                    val ok = model.prepareManualMotion()
                    readinessRevision++
                    val updated = links.navigationTaskStatus()
                    prepareMessage = if (!ok) {
                        val reason = when {
                            !model.isForegroundForPairingApproval() -> "应用不在前台"
                            !updated.available -> "ESP 链路断开或遥测过期"
                            updated.fault -> "ESP 报告故障"
                            updated.armed || updated.holding -> "设备尚未确认静止"
                            !updated.stopAcknowledged -> "STOP 尚未得到设备确认"
                            else -> "静止状态或运动授权条件未满足"
                        }
                        "解除停止失败：$reason"
                    } else if (!updated.readyToSubmit) {
                        "已授权运动，但任务仍不可提交：${updated.reason}"
                    } else {
                        "停止围栏已解除，可提交新任务"
                    }
                },
            )
            if (prepareMessage.isNotBlank()) {
                Text(prepareMessage, style = MiBotTheme.typography.caption, color = colors.textSecondary)
            }
        }

        // 步骤编辑卡
        WorkspaceSectionCard(title = "步骤编辑") {
            MiBotSegmentedBar(
                items = FiniteStepKind.entries,
                selected = kind,
                labelOf = { it.label },
                onSelect = { kind = it },
                tagOf = { "drive-task-kind-${it.wire.lowercase(Locale.ROOT)}" },
                modifier = Modifier.fillMaxWidth(),
            )

            when (kind) {
                FiniteStepKind.MOVE -> {
                    Row(horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs)) {
                        TaskNumberField("距离", distance, "mm", "drive-task-distance", Modifier.weight(1f)) { distance = it }
                        TaskNumberField("速度 PWM", pwm, "30–200", "drive-task-pwm", Modifier.weight(1f)) { pwm = it }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs)) {
                        FilterChip(selected = !reverse, onClick = { reverse = false }, label = { Text("前进") })
                        FilterChip(selected = reverse, onClick = { reverse = true }, label = { Text("倒车") })
                    }
                }
                FiniteStepKind.TURN -> {
                    TaskNumberField("转角", angle, "度", "drive-task-angle", Modifier.fillMaxWidth()) { angle = it }
                    Row(horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs)) {
                        FilterChip(selected = left, onClick = { left = true }, label = { Text("左转") })
                        FilterChip(selected = !left, onClick = { left = false }, label = { Text("右转") })
                    }
                }
                FiniteStepKind.ARC -> {
                    Row(horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs)) {
                        TaskNumberField("弧长", distance, "mm", "drive-task-distance", Modifier.weight(1f)) { distance = it }
                        TaskNumberField("半径", radius, "50–5000", "drive-task-radius", Modifier.weight(1f)) { radius = it }
                    }
                    TaskNumberField("速度 PWM", pwm, "30–200", "drive-task-pwm", Modifier.fillMaxWidth()) { pwm = it }
                    Row(horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs)) {
                        FilterChip(selected = left, onClick = { left = true }, label = { Text("左弧") })
                        FilterChip(selected = !left, onClick = { left = false }, label = { Text("右弧") })
                        FilterChip(selected = reverse, onClick = { reverse = !reverse }, label = { Text(if (reverse) "倒行" else "前行") })
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
            ) {
                OutlinedButton(
                    onClick = {
                        currentStep?.let {
                            queue = queue + it
                            submitState = AckActionState.Confirmed("已加入队列（${queue.size}/16）")
                        }
                    },
                    enabled = !submitting && currentStep != null && queue.size < 16 &&
                        EspFiniteGoal.encode(1, queue + listOfNotNull(currentStep)) != null,
                    shape = RoundedCornerShape(MiBotRadius.sm),
                    modifier = Modifier.weight(1f).testTag("drive-task-enqueue"),
                ) {
                    Text("加入 · ${queue.size}/16", style = MiBotTheme.typography.label)
                }
                AckActionButton(
                    label = if (queue.isEmpty()) "执行步骤" else "执行 ${queue.size} 步",
                    state = submitState,
                    enabled = queue.isNotEmpty() || currentStep != null,
                    showInlineFeedback = false,
                    testTag = "drive-task-send",
                    onClick = {
                        val steps = if (queue.isEmpty()) listOfNotNull(currentStep) else queue
                        val nextId = SecureRandom().nextInt(Int.MAX_VALUE - 1) + 1
                        val command = EspFiniteGoal.encode(nextId, steps)
                        if (command == null) {
                            submitState = AckActionState.Failed("参数超出设备支持范围")
                            return@AckActionButton
                        }
                        val latest = links.navigationTaskStatus()
                        val expectedBoot = latest.boot
                        if (!latest.readyToSubmit || expectedBoot == null) {
                            submitState = AckActionState.Failed("提交被拒绝：${latest.reason}")
                            return@AckActionButton
                        }
                        if (goal?.optBoolean("active") != false) {
                            submitState = AckActionState.Failed("提交被拒绝：设备空闲状态未确认")
                            return@AckActionButton
                        }
                        model.esp.rememberFiniteGoalId(nextId)
                        taskIdState = nextId
                        result = null
                        submitState = AckActionState.Submitting
                        scope.launch {
                            val receipt = links.submitFiniteGoal(command, expectedBoot = expectedBoot)
                            if (receipt.state == EspTaskSubmissionState.ACCEPTED) {
                                queue = emptyList()
                                submitState = AckActionState.Confirmed("任务 $nextId · ${receipt.displayText()}")
                            } else {
                                submitState = AckActionState.Failed("任务 $nextId · ${receipt.displayText()}")
                            }
                        }
                    },
                    modifier = Modifier.weight(1f),
                )
            }

            when (val s = submitState) {
                is AckActionState.Confirmed -> Text(s.message, style = MiBotTheme.typography.caption, color = colors.statusOnline)
                is AckActionState.Failed -> Text(s.reason, style = MiBotTheme.typography.caption, color = colors.statusDanger)
                else -> Unit
            }

            if (!allowed) {
                Text(
                    text = when {
                        !online -> "当前控制模式下 ESP 不可达。"
                        goal?.optBoolean("active") == true -> "设备任务运行中，当前不可重复提交。"
                        stopLatched -> "设备处于停止围栏态，请先点击「解除停止并准备任务」。"
                        !taskLink.readyToSubmit -> "ESP 尚未允许任务：${taskLink.reason}"
                        else -> "正在确认设备空闲状态。"
                    },
                    style = MiBotTheme.typography.caption,
                    color = colors.textMuted,
                )
            }
        }

        // 步骤队列（非空显示）
        if (queue.isNotEmpty()) {
            WorkspaceSectionCard(
                title = "步骤队列（${queue.size}）",
                trailing = {
                    TextButton(
                        onClick = { showClearDialog = true },
                        enabled = !submitting,
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                        modifier = Modifier.height(30.dp).testTag("drive-task-clear-queue"),
                    ) {
                        Text("清空队列", style = MiBotTheme.typography.caption, color = colors.statusDanger)
                    }
                },
            ) {
                queue.forEachIndexed { idx, step ->
                    Surface(
                        color = colors.surfaceSunken,
                        shape = RoundedCornerShape(MiBotRadius.sm),
                        border = BorderStroke(1.dp, colors.borderSubtle),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = MiBotSpacing.xs, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
                        ) {
                            Text(
                                text = "${idx + 1}",
                                style = MiBotTheme.typography.telemetrySm,
                                color = colors.accentPrimary,
                            )
                            Text(
                                text = step.displayTitle(),
                                style = MiBotTheme.typography.body,
                                color = colors.textPrimary,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(
                                onClick = { queue = queue.toMutableList().also { it.removeAt(idx) } },
                                enabled = !submitting,
                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                modifier = Modifier.height(28.dp),
                            ) {
                                Text("移除", style = MiBotTheme.typography.caption)
                            }
                        }
                    }
                }
            }
        }

        // 执行状态与回执卡
        WorkspaceSectionCard(title = "设备执行状态") {
            Text(
                text = goal?.let { if (it.optBoolean("active")) "正在由 ESP 执行" else "设备空闲" }
                    ?: if (online) "尚无有效状态" else "设备离线 · 状态未知",
                style = MiBotTheme.typography.body,
                color = colors.textPrimary,
            )
            goal?.takeIf { it.optBoolean("active") }?.let { active ->
                val count = active.optInt("count").coerceAtLeast(1)
                val completed = active.optInt("index").coerceIn(0, count)
                LinearProgressIndicator(
                    progress = { completed.toFloat() / count },
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    text = "${active.optString("kind", "任务")} · ${completed + 1}/$count 步 · ${active.optString("travelMm", "未知")} mm",
                    style = MiBotTheme.typography.telemetrySm,
                    color = colors.textSecondary,
                )
            }
            result?.let {
                Text(
                    text = "本次任务：${it.optJSONObject("goal")?.optString("reason") ?: it.optString("reason", "结果未知")}",
                    style = MiBotTheme.typography.caption,
                    color = colors.textSecondary,
                )
            }
            goal?.optJSONObject("last")?.takeIf { it.optInt("id") > 0 }?.let {
                Text(
                    text = "最近任务 ${it.optInt("id")}：${it.optString("reason", "结果未知")}",
                    style = MiBotTheme.typography.caption,
                    color = colors.textSecondary,
                )
            }
            Text(
                text = "发送回执不等于任务完成；断线后仅回读状态，不会自动重发旧任务。",
                style = MiBotTheme.typography.caption,
                color = colors.textMuted,
            )
        }

        // 折叠卡：ESP IMU 实时状态
        WorkspaceSectionCard(
            title = "ESP IMU 实时读数",
            trailing = {
                TextButton(
                    onClick = { imuExpanded = !imuExpanded },
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                    modifier = Modifier.height(30.dp).testTag("drive-task-imu-toggle"),
                ) {
                    Text(if (imuExpanded) "收起" else "展开", style = MiBotTheme.typography.caption)
                }
            },
        ) {
            val reading = imu
            val reportedValid = reading?.optBoolean("imuValid", false) == true
            val sampleAgeMs = reading?.takeIf { it.has("ageMs") && !it.isNull("ageMs") }
                ?.optLong("ageMs", -1L)?.takeIf { it >= 0L }
            val freshValid = reportedValid && sampleAgeMs != null && sampleAgeMs in 0L..2_000L
            val statusLine = when {
                !online -> "当前模式无可用 IMU 链路"
                reading == null -> "未知 · 尚无有效读数"
                !reportedValid -> "无效 · ${reading.optString("imuReason").ifBlank { "设备未确认有效" }}"
                sampleAgeMs == null -> "未知 · 样本龄不可用"
                !freshValid -> "过期 · 样本龄 ${sampleAgeMs} ms"
                else -> "有效 · 样本龄 ${sampleAgeMs} ms"
            }
            Text(
                text = statusLine,
                style = MiBotTheme.typography.caption,
                color = if (reportedValid && !freshValid) colors.statusStale else colors.textSecondary,
            )
            if (imuExpanded) {
                val pitch = if (freshValid) reading.optImuMetric("pitchDeg", "°") else "未知"
                val roll = if (freshValid) reading.optImuMetric("rollDeg", "°") else "未知"
                val heading = if (freshValid) reading.optImuMetric("yawAngleDeg", "°") else "未知"
                val yawRate = if (freshValid) reading.optImuMetric("yawRateDps", "°/s") else "未知"
                val gyro = if (freshValid) reading.optImuVector("gyroDps") else "未知"
                Text("俯仰 $pitch · 横滚 $roll", style = MiBotTheme.typography.telemetrySm, color = colors.textPrimary)
                Text("积分航向 $heading · 角速度 $yawRate", style = MiBotTheme.typography.telemetrySm, color = colors.textPrimary)
                Text("陀螺仪 X/Y/Z $gyro °/s", style = MiBotTheme.typography.telemetrySm, color = colors.textSecondary)
                Text(
                    text = "航向由陀螺仪积分估算，存在漂移，不作为绝对航向或标定依据。",
                    style = MiBotTheme.typography.caption,
                    color = colors.textMuted,
                )
            }
        }
    }

    if (showClearDialog) {
        ConfirmDestructiveDialog(
            title = "清空任务队列",
            message = "确认清空当前尚未提交的 ${queue.size} 个步骤？",
            confirmLabel = "确认清空",
            onConfirm = {
                queue = emptyList()
                showClearDialog = false
            },
            onDismiss = { showClearDialog = false },
        )
    }
}

@Composable
private fun TaskNumberField(
    label: String,
    value: String,
    unit: String,
    tag: String,
    modifier: Modifier = Modifier,
    onChange: (String) -> Unit,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        suffix = { Text(unit, style = MiBotTheme.typography.caption) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        modifier = modifier.testTag(tag),
    )
}

private fun buildDriveFiniteStep(
    kind: FiniteStepKind,
    distance: String,
    angle: String,
    radius: String,
    pwm: String,
    left: Boolean,
    reverse: Boolean,
): EspFiniteGoal.Step? = when (kind) {
    FiniteStepKind.MOVE -> {
        val speed = pwm.trim().toIntOrNull() ?: return null
        distance.trim().toIntOrNull()?.let {
            EspFiniteGoal.Step.Move(if (reverse) -abs(it) else it, speed)
        }
    }
    FiniteStepKind.TURN -> angle.trim().toIntOrNull()?.let {
        EspFiniteGoal.Step.Turn(if (left) abs(it) else -abs(it))
    }
    FiniteStepKind.ARC -> {
        val speed = pwm.trim().toIntOrNull() ?: return null
        val r = radius.trim().toIntOrNull() ?: return null
        val mm = distance.trim().toIntOrNull() ?: return null
        val degrees = EspFiniteGoal.arcDegrees(r, mm, left) ?: return null
        EspFiniteGoal.Step.Arc(r, degrees, if (reverse) -speed else speed)
    }
}

private fun EspFiniteGoal.Step.displayTitle(): String = when (this) {
    is EspFiniteGoal.Step.Move -> "直行 ${millimetres} mm · PWM $pwm"
    is EspFiniteGoal.Step.Turn -> "转向 ${degrees}°"
    is EspFiniteGoal.Step.Arc -> "弧线 R$radiusMm · ${degrees}° · PWM $pwm"
}

private fun JSONObject?.optImuMetric(key: String, unit: String): String {
    if (this == null || !has(key) || isNull(key)) return "未知"
    val value = optDouble(key, Double.NaN)
    return if (value.isFinite()) String.format(Locale.ROOT, "%.2f %s", value, unit) else "未知"
}

private fun JSONObject?.optImuVector(key: String): String {
    val arr = this?.optJSONArray(key) ?: return "未知"
    if (arr.length() != 3) return "未知"
    return (0 until 3).joinToString(" / ") { idx ->
        if (arr.isNull(idx)) "未知"
        else {
            val v = arr.optDouble(idx, Double.NaN)
            if (v.isFinite()) String.format(Locale.ROOT, "%.2f", v) else "未知"
        }
    }
}