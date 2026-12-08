package dev.mibot.runtime.ui.intelligence

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.mibot.core.behavior.LivingReducer
import dev.mibot.core.perception.perceptionSnapshot
import dev.mibot.core.state.PerceptionInfo
import dev.mibot.runtime.RobotViewModel
import dev.mibot.runtime.diagnostics.diagnosticText
import dev.mibot.runtime.perception.DepthPreviewStore
import dev.mibot.runtime.perception.GroundCameraCalibration
import dev.mibot.runtime.ui.V1VisionPanelPolicy
import dev.mibot.runtime.ui.design.AckActionButton
import dev.mibot.runtime.ui.design.AckActionState
import dev.mibot.runtime.ui.design.AckButtonStyle
import dev.mibot.runtime.ui.design.MiBotRadius
import dev.mibot.runtime.ui.design.MiBotSpacing
import dev.mibot.runtime.ui.design.MiBotTheme
import dev.mibot.runtime.ui.design.SemanticTone
import dev.mibot.runtime.ui.design.StatusBadge
import dev.mibot.runtime.ui.design.TelemetryFreshness
import dev.mibot.runtime.ui.design.TelemetryValueTile
import dev.mibot.runtime.ui.design.WorkspaceSectionCard
import java.util.Locale

/**
 * 子页 B：按需视觉感知与镜头校准（已拆分为 4 个短 Composable 规避 64KB 方法上限）。
 * 严格落实冻结裁定 03-B.6 与第三轮答复：
 * - 视觉导航/自主绕障实验块已彻底退役，不包含任何视觉自主运动入口；
 * - 建图与规划全部以激光雷达为据；视觉仅负责按需人/物识别与低小物品距离校准，未确认候选零限制。
 */
@Composable
fun IntelligenceVisionPane(
    model: RobotViewModel,
    nowMs: Long,
    landscape: Boolean,
    modifier: Modifier = Modifier,
) {
    val world by model.world.state.collectAsStateWithLifecycle()
    val facing by model.perception.cameraFacing.collectAsStateWithLifecycle()
    val cameraWanted by model.cameraRequested.collectAsStateWithLifecycle()
    val front = facing != "back"

    // 激光雷达已接管测距与建图，默认关闭 MiDaS 深度估算以节省算力与电量；离开页面时确保关闭
    DisposableEffect(model) {
        model.perception.setDepthRequested(false)
        onDispose { model.perception.setDepthRequested(false) }
    }

    val effectiveNow = V1VisionPanelPolicy.effectiveNow(nowMs, SystemClock.elapsedRealtime())
    val colors = MiBotTheme.colors

    val scopeBanner: @Composable () -> Unit = {
        Surface(
            color = colors.surfaceSunken,
            shape = RoundedCornerShape(MiBotRadius.sm),
            border = BorderStroke(1.dp, colors.borderSubtle),
            modifier = Modifier.fillMaxWidth().testTag("intelligence-vision-scope"),
        ) {
            Text(
                text = "职责边界：建图、规划与探索以 FM1828 激光雷达为据；视觉仅做按需人/物识别与距离校准，未确认候选零限制（不降速、不封路）。",
                style = MiBotTheme.typography.caption,
                color = colors.textSecondary,
                modifier = Modifier.padding(horizontal = MiBotSpacing.sm, vertical = MiBotSpacing.xs),
            )
        }
    }

    if (landscape) {
        Column(
            modifier = modifier.testTag("intelligence-vision-pane"),
            verticalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
        ) {
            scopeBanner()
            Row(
                modifier = Modifier.fillMaxWidth().weight(1f),
                horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
            ) {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
                ) {
                    VisionCameraHealthCard(
                        model = model,
                        perception = world.perception,
                        cameraWanted = cameraWanted,
                        front = front,
                        nowMs = effectiveNow,
                    )
                    VisionDetectionDepthCard(
                        perception = world.perception,
                        seenPersonFrames = world.living.seenPersonFrames,
                        effectiveNow = effectiveNow,
                    )
                }
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
                ) {
                    VisionMountCalibrationCard(front = front)
                    VisionGroundContactCard(
                        model = model,
                        perception = world.perception,
                        front = front,
                    )
                }
            }
        }
    } else {
        Column(
            modifier = modifier
                .verticalScroll(rememberScrollState())
                .testTag("intelligence-vision-pane"),
            verticalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
        ) {
            scopeBanner()
            VisionCameraHealthCard(
                model = model,
                perception = world.perception,
                cameraWanted = cameraWanted,
                front = front,
                nowMs = effectiveNow,
            )
            VisionDetectionDepthCard(
                perception = world.perception,
                seenPersonFrames = world.living.seenPersonFrames,
                effectiveNow = effectiveNow,
            )
            VisionMountCalibrationCard(front = front)
            VisionGroundContactCard(
                model = model,
                perception = world.perception,
                front = front,
            )
        }
    }
}

@Composable
private fun VisionCameraHealthCard(
    model: RobotViewModel,
    perception: PerceptionInfo,
    cameraWanted: Boolean,
    front: Boolean,
    nowMs: Long,
) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val colors = MiBotTheme.colors
    val world by model.world.state.collectAsStateWithLifecycle()
    val snap = world.perceptionSnapshot(nowMs)
    val preview = model.cameraPreview().status
    var switchHint by remember { mutableStateOf("") }

    val cameraPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            model.setCameraEnabled(true, owner)
        } else {
            model.perception.permissionDenied()
            model.notice.value = "相机权限未授予，请在系统设置中允许后重试。"
        }
    }

    val freshness = when {
        !cameraWanted || !preview.running -> TelemetryFreshness.UNAVAILABLE
        preview.live -> TelemetryFreshness.FRESH
        else -> TelemetryFreshness.STALE
    }

    WorkspaceSectionCard(
        modifier = Modifier.testTag("intelligence-vision-camera"),
        title = "相机与感知健康",
        subtitle = "CameraX · ${if (front) "前置镜头" else "后置镜头"}",
        trailing = {
            StatusBadge(
                label = if (!cameraWanted) "已关闭" else snap.camera.health.toString(),
                tone = when {
                    !cameraWanted -> SemanticTone.OFFLINE
                    preview.live -> SemanticTone.ONLINE
                    preview.running -> SemanticTone.STALE
                    else -> SemanticTone.DANGER
                },
                leadingDot = true,
            )
        },
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xxs),
        ) {
            TelemetryValueTile(
                label = "帧龄",
                value = preview.frameAgeMs?.toString() ?: "—",
                unit = "ms",
                freshness = if (preview.frameAgeMs != null) freshness else TelemetryFreshness.UNAVAILABLE,
                modifier = Modifier.weight(1f),
            )
            TelemetryValueTile(
                label = "相机 / 推理",
                value = String.format(Locale.US, "%.0f / %.0f", perception.cameraFps, perception.inferenceFps),
                unit = "fps",
                freshness = freshness,
                modifier = Modifier.weight(1f),
            )
            TelemetryValueTile(
                label = "耗时 / 丢帧",
                value = "${perception.perceptionLatencyMs ?: "—"} / ${perception.droppedFrames}",
                freshness = freshness,
                modifier = Modifier.weight(1f),
            )
        }

        Text(
            text = "画面：${if (preview.live) "实时正常" else diagnosticText(preview.reason ?: "未知")}" +
                (perception.error?.takeIf { it.isNotBlank() }?.let { " · 错误：${diagnosticText(it)}" } ?: ""),
            style = MiBotTheme.typography.caption,
            color = if (!perception.error.isNullOrBlank()) colors.statusDanger else colors.textSecondary,
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
        ) {
            Button(
                onClick = {
                    if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                        PackageManager.PERMISSION_GRANTED
                    ) {
                        model.setCameraEnabled(true, owner)
                    } else {
                        cameraPermission.launch(Manifest.permission.CAMERA)
                    }
                },
                shape = RoundedCornerShape(MiBotRadius.sm),
                contentPadding = PaddingValues(horizontal = MiBotSpacing.xs, vertical = 0.dp),
                modifier = Modifier.weight(1f).height(36.dp).testTag("intelligence-vision-cam-enable"),
            ) {
                Text(if (cameraWanted) "重试相机" else "开启相机", style = MiBotTheme.typography.label)
            }
            OutlinedButton(
                onClick = { model.setCameraEnabled(false, owner) },
                enabled = cameraWanted,
                shape = RoundedCornerShape(MiBotRadius.sm),
                contentPadding = PaddingValues(horizontal = MiBotSpacing.xs, vertical = 0.dp),
                modifier = Modifier.weight(1f).height(36.dp).testTag("intelligence-vision-cam-disable"),
            ) {
                Text("关闭", style = MiBotTheme.typography.label)
            }
            OutlinedButton(
                onClick = {
                    model.switchRemoteCamera { ok, _ ->
                        switchHint = if (ok) "" else "前后置切换失败"
                    }
                },
                enabled = preview.permission == "GRANTED" && preview.requested && preview.running,
                shape = RoundedCornerShape(MiBotRadius.sm),
                contentPadding = PaddingValues(horizontal = MiBotSpacing.xs, vertical = 0.dp),
                modifier = Modifier.weight(1f).height(36.dp).testTag("intelligence-vision-cam-switch"),
            ) {
                Text(if (front) "切后置" else "切前置", style = MiBotTheme.typography.label)
            }
        }
        if (switchHint.isNotBlank()) {
            Text(switchHint, style = MiBotTheme.typography.caption, color = colors.statusDanger)
        }
    }
}

@Composable
private fun VisionDetectionDepthCard(
    perception: PerceptionInfo,
    seenPersonFrames: Int,
    effectiveNow: Long,
) {
    val depth by DepthPreviewStore.latest.collectAsStateWithLifecycle()
    val colors = MiBotTheme.colors
    val objects = perception.objects

    WorkspaceSectionCard(
        modifier = Modifier.testTag("intelligence-vision-depth"),
        title = "按需识别与相对深度",
        subtitle = "深度为 MiDaS 相对逆深度（非米制距离）；未多帧确认目标按候选显示。",
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            val person = perception.primaryPerson
            val personStatus = when {
                person != null && seenPersonFrames >= 2 ->
                    "多帧已确认人物（${perception.personCount ?: 1} 人 · 连续 $seenPersonFrames 帧）"
                person != null ->
                    "候选未确认人物（单帧 · 置信 ${String.format(Locale.US, "%.0f%%", person.confidence * 100)}）"
                else -> "未检出人物"
            }
            Text(
                text = personStatus,
                style = MiBotTheme.typography.body,
                color = colors.textPrimary,
                modifier = Modifier.weight(1f),
            )
            StatusBadge(
                label = "检测数 ${objects?.size?.toString() ?: "UNKNOWN"}",
                tone = if (objects != null) SemanticTone.NEUTRAL else SemanticTone.OFFLINE,
            )
        }

        if (!objects.isNullOrEmpty()) {
            val summary = objects.take(6).joinToString(" · ") { obj ->
                "${obj.className} ${String.format(Locale.US, "%.0f%%", obj.confidence * 100)}（候选）"
            }
            Text(
                text = summary,
                style = MiBotTheme.typography.caption,
                color = colors.textSecondary,
            )
        }

        val item = depth
        if (item == null) {
            Text(
                text = "等待相对深度图；模型缺失或相机未出帧时保持 UNKNOWN。",
                style = MiBotTheme.typography.caption,
                color = colors.textMuted,
            )
        } else {
            val fresh = V1VisionPanelPolicy.isFrameFresh(
                item.capturedAtMs,
                effectiveNow,
                LivingReducer.FRAME_STALE_MS,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.sm),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (fresh && item.pixels.size == 1024) {
                    val preview = remember(item) {
                        val image = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
                        val pixels = IntArray(1024) { i ->
                            val v = item.pixels[i].coerceIn(0, 255)
                            AndroidColor.rgb(v, v / 2, 255 - v)
                        }
                        image.setPixels(pixels, 0, 32, 0, 0, 32, 32)
                        image.asImageBitmap()
                    }
                    Image(
                        bitmap = preview,
                        contentDescription = "相对逆深度图，不是米制距离",
                        modifier = Modifier.size(124.dp).testTag("intelligence-vision-depth-image"),
                    )
                }
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(MiBotSpacing.xxs),
                ) {
                    StatusBadge(
                        label = if (fresh) "相对深度（非米）" else "STALE / UNKNOWN",
                        tone = if (fresh) SemanticTone.ONLINE else SemanticTone.STALE,
                    )
                    Text(
                        text = "模型：${if (fresh) item.error ?: item.model else "数据已过期"}",
                        style = MiBotTheme.typography.caption,
                        color = colors.textPrimary,
                    )
                    Text(
                        text = "推理耗时：${item.inferenceMs} ms",
                        style = MiBotTheme.typography.telemetrySm,
                        color = colors.textSecondary,
                    )
                }
            }
        }
    }
}

@Composable
private fun VisionMountCalibrationCard(front: Boolean) {
    val context = LocalContext.current
    val existing = remember(context, front) { GroundCameraCalibration.readMount(context, front) }
    var mountHeight by remember(front) {
        mutableStateOf(existing?.let { String.format(Locale.US, "%.1f", it.heightM * 100) } ?: "")
    }
    var mountPitch by remember(front) {
        mutableStateOf(existing?.let { String.format(Locale.US, "%.1f", it.pitchDownDeg) } ?: "")
    }
    var offsetForwardCm by remember(front) {
        mutableStateOf(existing?.let { String.format(Locale.US, "%.1f", it.forwardM * 100) } ?: "0")
    }
    var offsetLeftCm by remember(front) {
        mutableStateOf(existing?.let { String.format(Locale.US, "%.1f", it.leftM * 100) } ?: "0")
    }
    var saveState by remember(front) { mutableStateOf<AckActionState>(AckActionState.Idle) }

    WorkspaceSectionCard(
        modifier = Modifier.testTag("intelligence-vision-mount"),
        title = "镜头安装参数标定（${if (front) "前置" else "后置"}）",
        subtitle = "仅供接地点距离校准，不用于自动驾驶。",
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs)) {
            OutlinedTextField(
                value = mountHeight,
                onValueChange = { mountHeight = it },
                label = { Text("离地高度 cm") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                modifier = Modifier.weight(1f).testTag("intelligence-vision-height"),
            )
            OutlinedTextField(
                value = mountPitch,
                onValueChange = { mountPitch = it },
                label = { Text("向下俯角 °") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                modifier = Modifier.weight(1f).testTag("intelligence-vision-pitch"),
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs)) {
            OutlinedTextField(
                value = offsetForwardCm,
                onValueChange = { offsetForwardCm = it },
                label = { Text("前偏 cm") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                modifier = Modifier.weight(1f).testTag("intelligence-vision-forward"),
            )
            OutlinedTextField(
                value = offsetLeftCm,
                onValueChange = { offsetLeftCm = it },
                label = { Text("左偏 cm") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                modifier = Modifier.weight(1f).testTag("intelligence-vision-left"),
            )
        }
        AckActionButton(
            label = "保存标定参数",
            state = saveState,
            style = AckButtonStyle.PRIMARY,
            testTag = "intelligence-vision-mount-save",
            onClick = {
                val h = mountHeight.trim().toDoubleOrNull()
                val a = mountPitch.trim().toDoubleOrNull()
                val fwd = offsetForwardCm.trim().toDoubleOrNull()
                val left = offsetLeftCm.trim().toDoubleOrNull()
                saveState = if (h != null && a != null && fwd != null && left != null &&
                    GroundCameraCalibration.save(context, front, h, a, fwd, left)
                ) {
                    AckActionState.Confirmed("已保存；请用已知距离的落地物体完成卷尺核对")
                } else {
                    AckActionState.Failed("输入无效：高度需 4–200 cm，俯角需 -30° 至 75°")
                }
            },
        )
    }
}

@Composable
private fun VisionGroundContactCard(
    model: RobotViewModel,
    perception: PerceptionInfo,
    front: Boolean,
) {
    val context = LocalContext.current
    val colors = MiBotTheme.colors
    var tapeCm by remember(front) { mutableStateOf("") }
    var checkState by remember(front) { mutableStateOf<AckActionState>(AckActionState.Idle) }
    var verified by remember(front) { mutableStateOf(GroundCameraCalibration.verified(context, front)) }

    WorkspaceSectionCard(
        modifier = Modifier.testTag("intelligence-vision-ground"),
        title = "接地点测距与卷尺核对",
        subtitle = "在两个不同已知距离核对视野中央同一落地物体。",
        trailing = {
            StatusBadge(
                label = if (verified) "已核对两点" else "待卷尺核对",
                tone = if (verified) SemanticTone.ONLINE else SemanticTone.STALE,
            )
        },
    ) {
        Text(
            text = "接地点状态：${perception.groundContactStatus}",
            style = MiBotTheme.typography.caption,
            color = colors.textSecondary,
        )
        if (perception.groundContactCandidates.isEmpty()) {
            Text(
                text = "尚无可靠的接地点候选（UNKNOWN）。",
                style = MiBotTheme.typography.caption,
                color = colors.textMuted,
            )
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                perception.groundContactCandidates.take(8).forEach { c ->
                    Text(
                        text = String.format(
                            Locale.US,
                            "%s · %.2f ± %.2f m（候选调试）",
                            c.className,
                            c.distance.meters,
                            c.distance.uncertaintyMeters,
                        ),
                        style = MiBotTheme.typography.telemetrySm,
                        color = colors.textPrimary,
                    )
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
        ) {
            OutlinedTextField(
                value = tapeCm,
                onValueChange = { tapeCm = it },
                label = { Text("卷尺实测 cm") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                modifier = Modifier.weight(1f).testTag("intelligence-vision-tape-input"),
            )
            AckActionButton(
                label = "核对距离",
                state = checkState,
                showInlineFeedback = false,
                style = AckButtonStyle.OUTLINED,
                testTag = "intelligence-vision-tape-check",
                onClick = {
                    val actual = tapeCm.trim().toDoubleOrNull()
                    val candidate = perception.groundContactCandidates.firstOrNull()
                    val predicted = candidate?.distance?.meters
                    val timestamp = candidate?.distance?.timestampMs
                    val frame = model.cameraPreview().frame
                    if (actual != null && predicted != null && timestamp != null && frame != null &&
                        SystemClock.elapsedRealtime() - timestamp in 0L..2_200L
                    ) {
                        val reply = GroundCameraCalibration.checkAgainstTape(
                            context,
                            front,
                            predicted,
                            actual / 100.0,
                            timestamp,
                            candidate.boundingBox.bottom,
                            frame.width,
                            frame.height,
                            candidate.className,
                        )
                        verified = GroundCameraCalibration.verified(context, front)
                        checkState = AckActionState.Confirmed(reply)
                    } else {
                        checkState = AckActionState.Failed("请先获取 2.2s 内的新鲜可见接地点候选后再核对")
                    }
                },
                modifier = Modifier.weight(0.75f),
            )
        }

        when (val s = checkState) {
            is AckActionState.Confirmed -> Text(s.message, style = MiBotTheme.typography.caption, color = colors.statusOnline)
            is AckActionState.Failed -> Text(s.reason, style = MiBotTheme.typography.caption, color = colors.statusDanger)
            else -> Unit
        }
    }
}