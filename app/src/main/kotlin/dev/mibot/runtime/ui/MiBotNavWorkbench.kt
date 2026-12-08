package dev.mibot.runtime.ui

import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import dev.mibot.core.brain.CloudTestResult
import java.io.ByteArrayOutputStream
import java.io.InputStream
import dev.mibot.runtime.esp.DegradedWheels
import dev.mibot.runtime.RobotViewModel
import dev.mibot.core.navigation.mapping.OccupancyGrid
import dev.mibot.runtime.config.SettingsCatalog
import dev.mibot.runtime.config.TailscaleValidation
import dev.mibot.runtime.navigation.CellIndex
import dev.mibot.runtime.navigation.ExploreLiveMapFrame
import dev.mibot.runtime.navigation.ExplorePhase
import dev.mibot.runtime.navigation.ExploreStatus
import dev.mibot.runtime.navigation.LIDAR_RAY_MAX_MM
import dev.mibot.runtime.navigation.LidarLivePolling
import dev.mibot.runtime.navigation.LidarMapFrame
import dev.mibot.runtime.navigation.LidarMapStatus
import dev.mibot.runtime.navigation.LidarPointCloud
import dev.mibot.runtime.navigation.LidarScan
import dev.mibot.runtime.navigation.MapColors
import dev.mibot.runtime.navigation.MapRenderModel
import dev.mibot.runtime.navigation.MapRenderModelFactory
import dev.mibot.runtime.navigation.NavSnapshot
import dev.mibot.runtime.navigation.OdomPose
import dev.mibot.runtime.navigation.RenderPoint
import dev.mibot.runtime.navigation.authorityText
import dev.mibot.runtime.navigation.describe
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

private val workBg = Color(0xFFF3F7FA)
private val workInk = Color(0xFF294958)
private val workMuted = Color(0xFF718B99)
private val workAccent = Color(0xFF278B78)
private val workLine = Color(0xFFDDE8EE)
private val mapBg = Color(0xFF0C1620)
private val pathColor = Color(0xFF57E2C1)
private val poseColor = Color(0xFFFFC83D)
private val goalColor = Color(0xFFFF6B8B)
private val pickedColor = Color(0xFF7FB2FF)
private val lidarUnknown = Color(0xFF0A1016)
private val lidarFree = Color(0xFFB9C6CE)
private val lidarBlocked = Color(0xFF8E1B2B)
private val lidarPointColor = Color(0xFF6FE3FF)
private val ringColor = Color(0x33FFFFFF)

/**
 * P6 建图与操控工作台（§16 NAV-HTTP/1）。
 *
 * 只读/写地图与导航建议：下载地图、展示位姿/路线/目标、点选目标后请求规划、开始/停止探索、
 * 记住/回程。**这里没有任何运动下发、STOP 或 ARM 入口**——路线只是建议，真动作仍走既有驾驶链路。
 *
 * 地图底图在下载时一次性降采样成 ARGB 并缓存成 ImageBitmap；每帧只画一条 ≤1000 点的折线、
 * 一个位姿箭头和一个目标点，不逐格重绘。
 *
 * 【仅单测，未真机点按】地图与导航请求的解析/坐标换算已由纯 JVM 单测覆盖；本页交互未在真机点过。
 */
@Composable
internal fun V1NavWorkbench(model: RobotViewModel) {
    val esp by model.esp.state.collectAsStateWithLifecycle()
    val snapshot by model.navSnapshot.collectAsStateWithLifecycle()
    val mapModel by model.navMapModel.collectAsStateWithLifecycle()
    val notice by model.navNotice.collectAsStateWithLifecycle()
    val tokenPresent by model.navTokenPresent.collectAsStateWithLifecycle()
    val lidarFrame by model.lidarFrame.collectAsStateWithLifecycle()
    val lidarStatus by model.lidarStatus.collectAsStateWithLifecycle()
    val lidarScan by model.lidarScan.collectAsStateWithLifecycle()
    val odomPose by model.odomPose.collectAsStateWithLifecycle()
    val explore by model.exploreStatus.collectAsStateWithLifecycle()
    val exploreLive by model.exploreLiveMap.collectAsStateWithLifecycle()
    val connected = esp.connection == "CONNECTED" && esp.endpoint.isNotBlank()
    // Route-following assumes four wheels. While one is out of service these entries are refused
    // and the reason stays visible; manual driving is not affected.
    val degradedWheels = DegradedWheels.isDegraded(esp.degraded, esp.wheelMask, esp.wheelMaskKnown)
    val degradedReason = DegradedWheels.navRefusal(esp.degraded, esp.wheelMask, esp.wheelMaskKnown)
    var picked by remember { mutableStateOf<RenderPoint?>(null) }
    var pickedCell by remember { mutableStateOf<CellIndex?>(null) }
    var token by rememberSaveable { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var hintUpload by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    // 只在 ESP 已连上且页面处于前台生命周期时轮询；地图版本变化才重下整幅。
    LaunchedEffect(connected, lifecycleOwner) {
        if (!connected) return@LaunchedEffect
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            model.refreshNavTokenPresence()
            model.fetchNavMap()
            while (true) {
                model.refreshNavState()
                delay(2_000)
            }
        }
    }

    // LIDAR-MAP/1 实时图：1 s 一轮（扫描期间已扫格子逐圈长出来），带 ?rev=，
    // 设备无新图只回 unchanged（不重绘）；退后台暂停轮询，避免占满 ESP 连接槽。
    LaunchedEffect(connected, lifecycleOwner) {
        if (!connected) {
            model.clearLiveMap()
            return@LaunchedEffect
        }
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                model.pollLiveMap()
                delay(LidarLivePolling.INTERVAL_MS)
            }
        }
    }

    fun run(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch { try { block() } finally { busy = false } }
    }

    Column(
        Modifier.fillMaxSize().background(workBg).verticalScroll(rememberScrollState())
            .padding(12.dp).testTag("v1-nav-workbench"),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("地图与导航", style = MaterialTheme.typography.titleMedium, color = workInk,
                modifier = Modifier.weight(1f))
            Text(model.navBaseUrlLabel(), style = MaterialTheme.typography.labelSmall, color = workMuted)
        }

        Surface(color = Color.White, shape = RoundedCornerShape(16.dp),
            border = androidx.compose.foundation.BorderStroke(1.dp, workLine)) {
            Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                when {
                    // 1) 探索进行中：优先显示探索轮次自己的实时栅格（与执行中的规划同源）。
                    exploreLive != null -> ExploreGridCanvas(
                        frame = exploreLive!!,
                        modifier = Modifier.fillMaxWidth().height(340.dp).testTag("v1-explore-live-map"),
                    )
                    // 2) 设备侧 LIDAR-MAP/1 实时图。
                    lidarFrame != null -> LidarMapCanvas(
                        frame = lidarFrame!!,
                        pose = odomPose,
                        scan = lidarScan,
                        pickedCell = pickedCell,
                        onPickCell = { cell -> pickedCell = cell; picked = null },
                        modifier = Modifier.fillMaxWidth().height(340.dp).testTag("v1-lidar-map"),
                    )
                    // 3) 下载下来的 MBT-MAP/1 底图。
                    mapModel != null -> NavMapCanvas(
                        mapModel = mapModel,
                        snapshot = snapshot,
                        picked = picked,
                        onPick = { p -> picked = p; pickedCell = null },
                        modifier = Modifier.fillMaxWidth().height(340.dp).testTag("v1-nav-map"),
                    )
                    // 4) 只有原始一圈点云：没有栅格也能看车体周围 3.5 m 的回波。
                    lidarScan != null -> LidarScanOnlyCanvas(
                        scan = lidarScan!!,
                        odomPose = odomPose,
                        modifier = Modifier.fillMaxWidth().height(340.dp).testTag("v1-lidar-scan-only"),
                    )
                    // 5) 什么都没有：只给一句状态，不画假地图。
                    else -> Box(
                        Modifier.fillMaxWidth().height(200.dp).background(mapBg, RoundedCornerShape(10.dp)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            liveMapStatusLine(connected, lidarStatus),
                            color = Color(0xFF9DB0BA), style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.padding(14.dp),
                        )
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { run { model.refreshNavState() } }, enabled = !busy,
                        modifier = Modifier.weight(1f).testTag("v1-nav-refresh")) { Text("刷新状态") }
                    OutlinedButton(onClick = { run { model.fetchNavMap() } }, enabled = !busy,
                        modifier = Modifier.weight(1f).testTag("v1-nav-map-refresh")) { Text("下载地图") }
                }
                Text(
                    liveMapStatusLine(connected, lidarStatus),
                    color = if (connected && lidarStatus.isFailureStatus()) MaterialTheme.colorScheme.error
                    else workMuted,
                    style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier.testTag("v1-lidar-status"),
                )
                lidarFrame?.let { frame ->
                    Text(
                        lidarInfoLine(frame, odomPose),
                        color = workMuted, style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.testTag("v1-lidar-info"),
                    )
                }
                Text(
                    exploreStatusLine(explore),
                    color = if (explore.phase == ExplorePhase.FAILED) MaterialTheme.colorScheme.error
                    else workMuted,
                    style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier.testTag("v1-explore-status"),
                )
                OutlinedButton(
                    onClick = { model.exportLatestExploreTrace() },
                    modifier = Modifier.fillMaxWidth().testTag("v1-explore-trace-export"),
                ) { Text("导出探索记录") }
                Text(
                    navSummary(snapshot),
                    color = workMuted, style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier.testTag("v1-nav-summary"),
                )
                if (snapshot?.lastPlanFailure != null) {
                    val f = snapshot!!.lastPlanFailure!!
                    Text("上次规划失败：${f.code}${if (f.detail.isBlank()) "" else " · ${f.detail}"}",
                        color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelSmall)
                }
            }
        }

        Surface(color = Color.White, shape = RoundedCornerShape(16.dp),
            border = androidx.compose.foundation.BorderStroke(1.dp, workLine)) {
            Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("点选目标后请求规划（路线只是建议，不驱动电机）",
                    color = workMuted, style = MaterialTheme.typography.labelSmall)
                degradedReason?.let {
                    Text(it, color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.testTag("v1-nav-degraded"))
                }
                val lidarGoal = pickedCell?.let { cell -> lidarFrame?.worldOfCell(cell.col, cell.row) }
                val pickedWorld = lidarGoal ?: picked?.let { p -> mapModel?.worldOf(p.x, p.y) }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        pickedWorld?.let { "已选 (%.2f, %.2f)".format(it.x, it.y) } ?: "尚未在地图上点选目标",
                        color = workInk, style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f).testTag("v1-nav-picked"),
                    )
                    OutlinedButton(
                        onClick = { picked = null; pickedCell = null },
                        enabled = picked != null || pickedCell != null,
                    ) { Text("清除") }
                }
                Button(
                    onClick = {
                        val goal = pickedWorld ?: return@Button
                        run { model.planNavGoal(goal.x, goal.y) }
                    },
                    enabled = !busy && pickedWorld != null && connected && !degradedWheels,
                    modifier = Modifier.fillMaxWidth().testTag("v1-nav-plan"),
                ) { Text("规划到选中点") }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { run { model.startExplore() } },
                        enabled = !busy && connected && !degradedWheels,
                        modifier = Modifier.weight(1f).testTag("v1-nav-explore-start")) { Text("开始探索") }
                    // Stopping must never be gated by the driving mode.
                    OutlinedButton(onClick = { run { model.stopExplore() } }, enabled = !busy && connected,
                        modifier = Modifier.weight(1f).testTag("v1-nav-explore-stop")) { Text("停止探索") }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    // Recording a home position moves nothing; only planning a route home is gated.
                    OutlinedButton(onClick = { run { model.rememberHome() } }, enabled = !busy && connected,
                        modifier = Modifier.weight(1f).testTag("v1-nav-home-remember")) { Text("记住当前位置为家") }
                    OutlinedButton(onClick = { run { model.planHome() } },
                        enabled = !busy && connected && !degradedWheels,
                        modifier = Modifier.weight(1f).testTag("v1-nav-home-plan")) { Text("规划回家") }
                }
                // 上传 MBT-MAP/1：先经系统文件选择器有界流式读字节（上限 20 MiB 防 OOM），VM 严格校验后再 PUT。
                val pickMap = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                    if (uri != null) run {
                        val readResult = withContext(Dispatchers.IO) {
                            runCatching {
                                val stream = context.contentResolver.openInputStream(uri)
                                    ?: return@runCatching BoundedReadResult.Failed("NULL_STREAM")
                                stream.use { readBoundedBytes(it, MAX_MAP_UPLOAD_BYTES) }
                            }.getOrElse { BoundedReadResult.Failed(it.javaClass.simpleName) }
                        }
                        when (readResult) {
                            is BoundedReadResult.TooLarge -> {
                                val mb = readResult.limitBytes / (1024 * 1024)
                                hintUpload = "地图文件超过上限（最大 $mb MiB），已拒绝读取"
                            }
                            is BoundedReadResult.Failed -> {
                                hintUpload = "无法读取所选文件"
                            }
                            is BoundedReadResult.Ok -> {
                                model.uploadNavMap(readResult.bytes).let { ok ->
                                    hintUpload = if (ok) "地图已上传并重新下载" else "上传失败：${model.navNotice.value}"
                                }
                            }
                        }
                    }
                }
                OutlinedButton(
                    onClick = { pickMap.launch(arrayOf("*/*")) },
                    enabled = !busy && connected,
                    modifier = Modifier.fillMaxWidth().testTag("v1-nav-map-upload"),
                ) { Text("上传地图文件（.mbtmap，需管理员令牌）") }
                if (hintUpload.isNotBlank()) Text(hintUpload, color = workMuted,
                    style = MaterialTheme.typography.labelSmall, modifier = Modifier.testTag("v1-nav-upload-hint"))
                if (!connected) Text("ESP 未连接：地图与导航接口暂不可用。", color = workMuted,
                    style = MaterialTheme.typography.labelSmall)
                if (notice.isNotBlank()) Text(notice, color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.labelSmall, modifier = Modifier.testTag("v1-nav-notice"))
            }
        }

        Surface(color = Color.White, shape = RoundedCornerShape(16.dp),
            border = androidx.compose.foundation.BorderStroke(1.dp, workLine)) {
            Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("工作台控制令牌", style = MaterialTheme.typography.titleSmall, color = workInk)
                Text(
                    "写地图需要 Bearer 管理员令牌（设备侧 MIBOT_ADMIN_TOKEN）。留空则复用已配对 ESP 的 Token；" +
                        "令牌只在本机保存与请求头里使用，不会写进日志或界面。",
                    color = workMuted, style = MaterialTheme.typography.labelSmall,
                )
                Text(if (tokenPresent) "当前：已保存/可复用" else "当前：没有可用令牌",
                    color = if (tokenPresent) workAccent else workMuted,
                    style = MaterialTheme.typography.labelSmall, modifier = Modifier.testTag("v1-nav-token-state"))
                OutlinedTextField(
                    value = token, onValueChange = { token = it.take(512) },
                    label = { Text("令牌（留空＝复用 ESP Token）") },
                    singleLine = true, visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth().testTag("v1-nav-token-input"),
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { model.setNavAdminToken(token); token = "" },
                        modifier = Modifier.weight(1f).testTag("v1-nav-token-save")) { Text("保存") }
                    OutlinedButton(onClick = { model.setNavAdminToken(""); token = "" },
                        modifier = Modifier.weight(1f).testTag("v1-nav-token-clear")) { Text("清空") }
                }
            }
        }
    }
}

private fun navSummary(snap: NavSnapshot?): String {
    if (snap == null) return "尚无导航快照：连接 ESP 后会自动轮询 /api/nav/state。"
    val parts = mutableListOf("状态 ${NavStatusLabels.label(snap.status)}", "恢复 ${snap.recovery}")
    snap.pose?.let { parts += "位姿 (%.2f, %.2f) %.0f°".format(it.x, it.y, Math.toDegrees(it.yaw)) }
    snap.map?.let {
        parts += "地图 ${it.width}×${it.height} @ ${it.resolutionM}m · 修订 ${it.revision} · 已观测 %.0f%%"
            .format(it.observedFraction * 100)
    }
    snap.blockage?.let { parts += "障碍 ${it.status}" }
    snap.frontier?.let { parts += "前沿 ${it.cellCount} 格" }
    parts += snap.authorityText()
    return parts.joinToString(" · ")
}

/** Operator-facing line for the App-side exploration phase; the reason is the real report token. */
internal fun exploreStatusLine(status: ExploreStatus): String {
    val phase = when (status.phase) {
        ExplorePhase.IDLE -> "未开始"
        ExplorePhase.RUNNING -> "进行中"
        ExplorePhase.PAUSED -> "暂停"
        ExplorePhase.COMPLETE -> "完成"
        ExplorePhase.PARTIAL -> "部分完成"
        ExplorePhase.FAILED -> "失败"
        ExplorePhase.STOPPED -> "已停止"
    }
    val text = StringBuilder("探索：").append(phase)
    if (status.reason.isNotBlank() && status.phase in setOf(ExplorePhase.FAILED, ExplorePhase.COMPLETE,
            ExplorePhase.PARTIAL, ExplorePhase.STOPPED)) {
        text.append(" · ").append(status.reason)
    }
    if (status.detail.isNotBlank()) text.append(" · ").append(status.detail)
    val extras = mutableListOf<String>()
    if (status.goalsSent > 0) extras += "已下发 ${status.goalsSent} 个有限目标"
    status.observedFraction?.let { extras += "已观测 %.0f%%".format(it * 100) }
    if (status.frontierX != null && status.frontierY != null) {
        extras += "前沿 (%.2f, %.2f)".format(status.frontierX, status.frontierY)
    }
    if (extras.isNotEmpty()) text.append(" · ").append(extras.joinToString(" · "))
    return text.toString()
}

/** ARGB 行主序（py=0 是世界下缘）→ 位图（第 0 行是画面顶端），因此纵向翻转一次。 */
private fun MapRenderModel.toImageBitmap(): ImageBitmap {
    val flipped = IntArray(argb.size)
    for (row in 0 until pixelHeight) {
        System.arraycopy(argb, row * pixelWidth, flipped, (pixelHeight - 1 - row) * pixelWidth, pixelWidth)
    }
    return Bitmap.createBitmap(flipped, pixelWidth, pixelHeight, Bitmap.Config.ARGB_8888).asImageBitmap()
}

/**
 * 地图画布：底图贴一次缓存的 ImageBitmap，路线/位姿/目标按当前快照实时画。
 * 点击回调给出归一化点（y 向上，0..1），由调用方换算世界坐标。
 */
@Composable
private fun NavMapCanvas(
    mapModel: MapRenderModel?,
    snapshot: NavSnapshot?,
    picked: RenderPoint?,
    onPick: (RenderPoint) -> Unit,
    modifier: Modifier = Modifier,
) {
    val image = remember(mapModel) { mapModel?.toImageBitmap() }
    Box(modifier.background(mapBg, RoundedCornerShape(10.dp)), contentAlignment = Alignment.Center) {
        if (mapModel == null || image == null) {
            Text("暂无地图：连接 ESP 后点「下载地图」。", color = Color(0xFF9DB0BA),
                style = MaterialTheme.typography.labelSmall)
            return@Box
        }
        Canvas(
            Modifier.fillMaxSize().pointerInput(mapModel) {
                detectTapGestures { offset ->
                    val w = size.width.toFloat()
                    val h = size.height.toFloat()
                    if (w > 0f && h > 0f) {
                        onPick(RenderPoint((offset.x / w).coerceIn(0f, 1f), (1f - offset.y / h).coerceIn(0f, 1f)))
                    }
                }
            },
        ) {
            val w = size.width
            val h = size.height
            drawImage(
                image = image,
                srcOffset = IntOffset.Zero,
                srcSize = IntSize(image.width, image.height),
                dstOffset = IntOffset.Zero,
                dstSize = IntSize(w.toInt(), h.toInt()),
                filterQuality = FilterQuality.None,
            )
            fun screen(p: RenderPoint) = Offset(p.x * w, (1f - p.y) * h)

            // 路线：≤1000 点，均匀抽稀；不逐格重绘。
            val route = snapshot?.path
            if (route != null && route.size >= 2) {
                val step = max(1, route.size / 1000)
                val path = Path()
                var first = true
                var lastIndex = -1
                var i = 0
                while (i < route.size) {
                    mapModel.renderOf(route[i].x, route[i].y)?.let { p ->
                        val o = screen(p)
                        if (first) { path.moveTo(o.x, o.y); first = false } else path.lineTo(o.x, o.y)
                        lastIndex = i
                    }
                    i += step
                }
                if (lastIndex != route.lastIndex) {
                    mapModel.renderOf(route.last().x, route.last().y)?.let { p ->
                        val o = screen(p)
                        path.lineTo(o.x, o.y)
                    }
                }
                drawPath(path, pathColor, style = Stroke(width = 2.5f))
            }

            // 目标点
            snapshot?.goal?.let { g ->
                mapModel.renderOf(g.x, g.y)?.let { p ->
                    drawCircle(goalColor, radius = 7f, center = screen(p), style = Stroke(2.5f))
                }
            }

            // 位姿箭头（世界 yaw 逆时针，屏幕 y 向下）
            snapshot?.pose?.takeIf { it.finite }?.let { pose ->
                mapModel.renderOf(pose.x, pose.y)?.let { p ->
                    val o = screen(p)
                    val r = 10f
                    drawCircle(poseColor, radius = r, center = o, style = Stroke(2.5f))
                    val dx = cos(pose.yaw).toFloat() * r * 1.6f
                    val dy = -sin(pose.yaw).toFloat() * r * 1.6f
                    drawLine(poseColor, start = o, end = Offset(o.x + dx, o.y + dy), strokeWidth = 3f)
                }
            }

            // 本次点选
            picked?.let { p ->
                val o = screen(p)
                drawCircle(pickedColor, radius = 9f, center = o, style = Stroke(2f))
                drawLine(pickedColor, Offset(o.x - 12f, o.y), Offset(o.x + 12f, o.y), 1.5f)
                drawLine(pickedColor, Offset(o.x, o.y - 12f), Offset(o.x, o.y + 12f), 1.5f)
            }
        }
    }
}

/** 实时图状态文案：未连接 / 固件无此接口 / 设备无地图 / 解析失败 / 正常，各自一句，不混成“暂无地图”。 */
private fun liveMapStatusLine(connected: Boolean, status: LidarMapStatus?): String = when {
    !connected -> "未连接 ESP：实时地图不可用"
    status == null -> "正在读取实时地图…"
    else -> status.describe()
}

/** 只有真正的失败态用错误色；`Ok` 和尚未取到结果时用普通次要色。 */
private fun LidarMapStatus?.isFailureStatus(): Boolean = when (this) {
    is LidarMapStatus.NotServed,
    is LidarMapStatus.Unavailable,
    is LidarMapStatus.Invalid,
    is LidarMapStatus.Transport,
    is LidarMapStatus.HttpError,
    -> true
    else -> false
}

/** 地图元信息 + 位姿落格情况；位姿超出地图就直说，不画、不吸附到边缘。 */
private fun lidarInfoLine(frame: LidarMapFrame, pose: OdomPose?): String {
    val parts = mutableListOf(
        "rev ${frame.rev}",
        "${frame.width}×${frame.height}",
        "%.0f mm/格".format(frame.resolutionMm),
        "空闲 ${frame.freeCells} · 障碍 ${frame.blockedCells}",
    )
    if (!frame.configured || frame.recovered) parts += "flash 恢复图"
    frame.ageMs?.let { parts += "扫描 ${it} ms 前" }
    if (frame.frameRotationDeg != 0.0) parts += "地图帧旋转 %.0f°".format(frame.frameRotationDeg)
    val cell = pose?.let { frame.cellOfPose(it.xMm, it.yMm) }
    parts += when {
        pose == null -> "无位姿（/api/odom 不可用）"
        cell == null -> "位姿超出地图范围"
        else -> "位姿格 (${cell.col}, ${cell.row})"
    }
    return parts.joinToString(" · ")
}

/** 行优先 '0/1/2' → ARGB 位图；第 0 行是画面顶端，所以把 row 纵向翻转一次（row 增大 = +Y 向上）。 */
private fun LidarMapFrame.toImageBitmap(): ImageBitmap {
    val pixels = IntArray(totalCells)
    for (row in 0 until height) {
        val src = row * width
        val dstRow = (height - 1 - row) * width
        for (col in 0 until width) {
            pixels[dstRow + col] = when (cells[src + col]) {
                '1' -> lidarFree.toArgb()
                '2' -> lidarBlocked.toArgb()
                else -> lidarUnknown.toArgb()
            }
        }
    }
    return Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888).asImageBitmap()
}

/**
 * LIDAR-MAP/1 实时栅格画布：未知=深色、空闲=浅灰、命中=深红；机器人画成带朝向的箭头
 * （heading 减去 frameRotationDeg，有 /api/odom 位姿且落在网格内才画）。
 *
 * 手势在同一个 pointerInput 里统一处理：单指拖动=平移、双指=缩放（1×–12×）、
 * 未移动的按下=点选格子（换算回格心世界坐标供规划）。底部按钮同样能放大/缩小/复位。
 */
@Composable
private fun LidarMapCanvas(
    frame: LidarMapFrame,
    pose: OdomPose?,
    scan: LidarScan?,
    pickedCell: CellIndex?,
    onPickCell: (CellIndex) -> Unit,
    modifier: Modifier = Modifier,
) {
    val image = remember(frame.boot, frame.rev) { frame.toImageBitmap() }
    var zoom by remember { mutableStateOf(1f) }
    var pan by remember { mutableStateOf(Offset.Zero) }
    Box(modifier.clip(RoundedCornerShape(10.dp)).background(mapBg)) {
        Canvas(
            Modifier.fillMaxSize().pointerInput(frame.width, frame.height) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    var moved = false
                    while (true) {
                        val event = awaitPointerEvent()
                        val pressed = event.changes.filter { it.pressed }
                        if (pressed.isEmpty()) break
                        if (pressed.size >= 2) {
                            val zoomChange = event.calculateZoom()
                            val panChange = event.calculatePan()
                            if (zoomChange != 1f || panChange != Offset.Zero) moved = true
                            if (zoomChange != 1f) zoom = (zoom * zoomChange).coerceIn(1f, 12f)
                            if (panChange != Offset.Zero) pan += panChange
                            pressed.forEach { it.consume() }
                        } else {
                            val change = pressed.first()
                            val delta = change.positionChange()
                            if (!moved && delta.getDistance() > 8f) moved = true
                            if (moved && delta != Offset.Zero) {
                                pan += delta
                                change.consume()
                            }
                        }
                    }
                    val fit = min(size.width.toFloat() / frame.width, size.height.toFloat() / frame.height)
                    val dstW = frame.width * fit * zoom
                    val dstH = frame.height * fit * zoom
                    val maxX = max(0f, (dstW - size.width) / 2f)
                    val maxY = max(0f, (dstH - size.height) / 2f)
                    pan = Offset(pan.x.coerceIn(-maxX, maxX), pan.y.coerceIn(-maxY, maxY))
                    if (!moved) {
                        val left = size.width / 2f + pan.x - dstW / 2f
                        val top = size.height / 2f + pan.y - dstH / 2f
                        val nx = (down.position.x - left) / dstW
                        val ny = (down.position.y - top) / dstH
                        if (nx in 0f..1f && ny in 0f..1f) {
                            val col = (nx * frame.width).toInt().coerceIn(0, frame.width - 1)
                            val rowFromTop = (ny * frame.height).toInt().coerceIn(0, frame.height - 1)
                            onPickCell(CellIndex(col, frame.height - 1 - rowFromTop))
                        }
                    }
                }
            },
        ) {
            val w = size.width
            val h = size.height
            val fit = min(w / frame.width, h / frame.height)
            val cell = fit * zoom
            val dstW = frame.width * cell
            val dstH = frame.height * cell
            val maxX = max(0f, (dstW - w) / 2f)
            val maxY = max(0f, (dstH - h) / 2f)
            val left = w / 2f + pan.x.coerceIn(-maxX, maxX) - dstW / 2f
            val top = h / 2f + pan.y.coerceIn(-maxY, maxY) - dstH / 2f
            drawImage(
                image = image,
                srcOffset = IntOffset.Zero,
                srcSize = IntSize(image.width, image.height),
                dstOffset = IntOffset(left.roundToInt(), top.roundToInt()),
                dstSize = IntSize(
                    dstW.roundToInt().coerceAtLeast(1),
                    dstH.roundToInt().coerceAtLeast(1),
                ),
                filterQuality = FilterQuality.None,
            )
            // 每 10 格（1 m）一条淡网格线，放大后方便估距离。
            if (cell >= 4f) {
                val gridColor = Color(0x22FFFFFF)
                var c = 0
                while (c <= frame.width) {
                    drawLine(gridColor, Offset(left + c * cell, top), Offset(left + c * cell, top + dstH), 1f)
                    c += 10
                }
                var r = 0
                while (r <= frame.height) {
                    drawLine(gridColor, Offset(left, top + r * cell), Offset(left + dstW, top + r * cell), 1f)
                    r += 10
                }
            }
            // 当前圈原始点云：每次轮询都重新取（scan 变化即重画），投影公式与固件一致。
            if (scan != null && frame.mount != null) {
                val dots = LidarPointCloud.project(frame, frame.mount, pose, scan)
                for (dot in dots) {
                    drawCircle(
                        color = lidarPointColor,
                        radius = 2.5f,
                        center = Offset(left + dot.x * dstW, top + (1f - dot.y) * dstH),
                    )
                }
            }
            fun center(col: Int, row: Int) = Offset(
                left + (col + 0.5f) * cell,
                top + (frame.height - 1 - row + 0.5f) * cell,
            )
            pickedCell?.takeIf { it.col in 0 until frame.width && it.row in 0 until frame.height }?.let { p ->
                val o = center(p.col, p.row)
                drawCircle(pickedColor, radius = max(5f, cell * 0.8f), center = o, style = Stroke(2f))
            }
            pose?.let { p ->
                frame.cellOfPose(p.xMm, p.yMm)?.let { at ->
                    val o = center(at.col, at.row)
                    val rad = Math.toRadians(frame.headingInMapDeg(p.headingDeg))
                    val dx = cos(rad).toFloat()
                    val dy = -sin(rad).toFloat() // 屏幕 y 向下，地图 row 向上
                    val r = max(7f, min(cell * 1.6f, 26f))
                    val tip = Offset(o.x + dx * r * 1.5f, o.y + dy * r * 1.5f)
                    val backL = Offset(o.x - dx * r * 0.8f - dy * r * 0.8f, o.y - dy * r * 0.8f + dx * r * 0.8f)
                    val backR = Offset(o.x - dx * r * 0.8f + dy * r * 0.8f, o.y - dy * r * 0.8f - dx * r * 0.8f)
                    val arrow = Path().apply {
                        moveTo(tip.x, tip.y)
                        lineTo(backL.x, backL.y)
                        lineTo(backR.x, backR.y)
                        close()
                    }
                    drawPath(arrow, poseColor)
                    drawPath(arrow, Color(0xFF0A1016), style = Stroke(1.5f))
                }
            }
        }
        Row(
            Modifier.align(Alignment.BottomEnd).padding(6.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            val zoomButtons = listOf<Pair<String, () -> Unit>>(
                "＋" to { zoom = (zoom * 1.5f).coerceIn(1f, 12f) },
                "－" to { zoom = (zoom / 1.5f).coerceIn(1f, 12f) },
                "复位" to { zoom = 1f; pan = Offset.Zero },
            )
            zoomButtons.forEach { (label, action) ->
                Surface(color = Color(0xCC16242E), shape = RoundedCornerShape(8.dp)) {
                    TextButton(
                        onClick = action,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                    ) { Text(label, color = Color(0xFFBDEBE0), style = MaterialTheme.typography.labelSmall) }
                }
            }
        }
    }
}

/**
 * 探索轮次的实时栅格画布：底图来自 `ExploreLiveMapFrame.grid`（与执行中的规划同一份 int8 栅格），
 * 按 revision 缓存成一张 ImageBitmap，每次只画路线 / 前沿目标 / 位姿箭头。
 *
 * 坐标换算与 core 的栅格一致：col = (xM − originXM) / resolutionM，row = (yM − originYM) / resolutionM，
 * 屏幕 y 向下，所以画面纵向翻转一次（row 增大 = 世界 +Y 向上）。
 */
@Composable
private fun ExploreGridCanvas(
    frame: ExploreLiveMapFrame,
    modifier: Modifier = Modifier,
) {
    val grid = frame.grid
    val image = remember(frame.revision) {
        if (grid.width > 0 && grid.height > 0 && grid.cellCount == grid.width * grid.height) {
            frame.toGridImageBitmap()
        } else null
    }
    Box(modifier.clip(RoundedCornerShape(10.dp)).background(mapBg)) {
        Canvas(Modifier.fillMaxSize()) {
            if (image == null || grid.resolutionM <= 0.0) return@Canvas
            val fit = min(size.width / grid.width, size.height / grid.height)
            val dstW = grid.width * fit
            val dstH = grid.height * fit
            val left = (size.width - dstW) / 2f
            val top = (size.height - dstH) / 2f
            drawImage(
                image = image,
                srcOffset = IntOffset.Zero,
                srcSize = IntSize(image.width, image.height),
                dstOffset = IntOffset(left.roundToInt(), top.roundToInt()),
                dstSize = IntSize(
                    dstW.roundToInt().coerceAtLeast(1),
                    dstH.roundToInt().coerceAtLeast(1),
                ),
                filterQuality = FilterQuality.None,
            )
            fun screen(xM: Double, yM: Double): Offset {
                val col = ((xM - grid.originXM) / grid.resolutionM).toFloat()
                val row = ((yM - grid.originYM) / grid.resolutionM).toFloat()
                return Offset(left + col * fit, top + (grid.height - row) * fit)
            }

            // 路线：均匀抽稀到 ≤1000 点，不逐格重绘。
            val route = frame.path
            if (route.size >= 2) {
                val step = max(1, route.size / MapRenderModelFactory.MAX_PATH_POINTS)
                val path = Path()
                var first = true
                var i = 0
                while (i < route.size) {
                    val o = screen(route[i].xM, route[i].yM)
                    if (first) { path.moveTo(o.x, o.y); first = false } else path.lineTo(o.x, o.y)
                    i += step
                }
                val last = screen(route.last().xM, route.last().yM)
                path.lineTo(last.x, last.y)
                drawPath(path, pathColor, style = Stroke(width = 2.5f))
            }

            frame.frontier?.takeIf { it.isFinite }?.let { f ->
                drawCircle(goalColor, radius = 7f, center = screen(f.xM, f.yM), style = Stroke(2.5f))
            }

            // 位姿箭头：世界 yaw 逆时针，屏幕 y 向下。
            frame.pose?.takeIf { it.isFinite }?.let { pose ->
                val o = screen(pose.xM, pose.yM)
                val r = 10f
                drawCircle(poseColor, radius = r, center = o, style = Stroke(2.5f))
                val dx = cos(pose.yawRad).toFloat() * r * 1.6f
                val dy = -sin(pose.yawRad).toFloat() * r * 1.6f
                drawLine(poseColor, start = o, end = Offset(o.x + dx, o.y + dy), strokeWidth = 3f)
            }
        }
    }
}

/** 探索栅格 int8（-1 未知 / 0 空闲 / 100 占用）→ ARGB 位图；第 0 行在画面底端，纵向翻转一次。 */
private fun ExploreLiveMapFrame.toGridImageBitmap(): ImageBitmap {
    val width = grid.width
    val height = grid.height
    val cells = grid.copyCells()
    val pixels = IntArray(width * height)
    for (row in 0 until height) {
        val src = row * width
        val dstRow = (height - 1 - row) * width
        for (col in 0 until width) {
            pixels[dstRow + col] = when (cells[src + col].toInt()) {
                OccupancyGrid.FREE_BYTE -> MapColors.FREE
                OccupancyGrid.OCCUPIED_BYTE -> MapColors.OCCUPIED
                else -> MapColors.UNKNOWN
            }
        }
    }
    return Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888).asImageBitmap()
}

/**
 * 只有原始一圈点云时的兜底画布（无栅格、无地图）：车体在画面中心，画 1/2/3 m 同心圆、
 * 朝向箭头和极坐标点云。
 *
 * `LidarScan.points` 的成员是 `LidarRay(angleDeg, rangeMm)`（见 LidarMapModel.kt）。没有
 * `mount` 块时无法知道雷达零位偏角与采样方向，因此这里按“angleDeg 相对机头、逆时针为正、
 * 零偏角 0”作图；这只是一个显示约定，不参与任何规划或运动判断。
 */
@Composable
private fun LidarScanOnlyCanvas(
    scan: LidarScan,
    odomPose: OdomPose?,
    modifier: Modifier = Modifier,
) {
    Box(modifier.clip(RoundedCornerShape(10.dp)).background(mapBg)) {
        Canvas(Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height
            if (w <= 0f || h <= 0f) return@Canvas
            val cx = w / 2f
            val cy = h / 2f
            // 视野覆盖 ±3.5 m（固件自己的射线上限），同心圆按米标注距离。
            val pxPerM = (min(w, h) / 2f) / (LIDAR_RAY_MAX_MM / 1000.0).toFloat()
            for (metres in 1..3) {
                drawCircle(
                    ringColor,
                    radius = metres * pxPerM,
                    center = Offset(cx, cy),
                    style = Stroke(1f),
                )
            }
            val headingRad = Math.toRadians(odomPose?.headingDeg ?: 0.0)
            val hx = cos(headingRad).toFloat()
            val hy = -sin(headingRad).toFloat()
            drawCircle(poseColor, radius = 8f, center = Offset(cx, cy), style = Stroke(2.5f))
            drawLine(poseColor, Offset(cx, cy), Offset(cx + hx * 26f, cy + hy * 26f), strokeWidth = 3f)
            for (ray in scan.points) {
                if (!ray.angleDeg.isFinite() || !ray.rangeMm.isFinite()) continue
                if (ray.rangeMm <= 0.0 || ray.rangeMm >= LIDAR_RAY_MAX_MM) continue
                val theta = headingRad + Math.toRadians(ray.angleDeg)
                val px = cx + (ray.rangeMm / 1000.0 * cos(theta)).toFloat() * pxPerM
                val py = cy - (ray.rangeMm / 1000.0 * sin(theta)).toFloat() * pxPerM
                drawCircle(lidarPointColor, radius = 2f, center = Offset(px, py))
            }
        }
        Text(
            "仅点云（无地图）：车体周围 1/2/3 m，${scan.points.size} 个采样",
            color = Color(0xFF9DB0BA), style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.align(Alignment.BottomStart).padding(8.dp),
        )
    }
}

/**
 * 表情主屏的三行文字：心情 / 状态 / 当前目标。全屏表情本身不承载文字，这里是一块半透明角标。
 * 【仅单测，未真机点按】文案映射由 MoodMapper 单测覆盖。
 */
@Composable
internal fun MoodHomeOverlay(summary: MoodSummary, modifier: Modifier = Modifier) {
    Column(
        modifier.background(Color(0x99071018), RoundedCornerShape(14.dp)).padding(horizontal = 14.dp, vertical = 10.dp)
            .testTag("mibot-mood-overlay"),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(summary.moodLabel + " · " + summary.activity.name, color = Color(0xFFBDEBE0),
            style = MaterialTheme.typography.labelLarge)
        Text(summary.stateLabel, color = Color(0xFF9DB0BA), style = MaterialTheme.typography.labelMedium)
        Text("目标：${summary.goalLabel}", color = Color.White, style = MaterialTheme.typography.bodyMedium)
    }
}

/**
 * 云端模型自定义 URL / Key（复用 SettingsCatalog 的键与 ConfigState 的写入路径：
 * 落盘 → 热更新 → 重建 provider）。Key 只经 AndroidKeyStore 保存，页面只显示指纹，
 * **绝不出现在任何日志或错误文案里**。
 * 【仅单测，未真机点按】
 */
@Composable
internal fun V1CloudModelCard(model: RobotViewModel) {
    val configSnapshot by model.configState.state.collectAsStateWithLifecycle()
    val baseUrl by model.cloudBaseUrl.collectAsStateWithLifecycle()
    val cloudModel by model.cloudModel.collectAsStateWithLifecycle()
    val configured = configSnapshot.cloudKeyPresent
    val test by model.cloudTestResult.collectAsStateWithLifecycle()
    var url by rememberSaveable(baseUrl) { mutableStateOf(baseUrl) }
    var modelId by rememberSaveable(cloudModel) { mutableStateOf(cloudModel) }
    var key by remember { mutableStateOf("") }
    var hint by remember { mutableStateOf("") }
    var hintIsError by remember { mutableStateOf(false) }
    Surface(color = Color.White, shape = RoundedCornerShape(18.dp),
        border = androidx.compose.foundation.BorderStroke(1.dp, workLine)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("云端模型", style = MaterialTheme.typography.titleMedium, color = workInk)
            Text("自定义 OpenAI 兼容的 Base URL、模型 ID 与 API Key；保存后立即重建 provider。",
                color = workMuted, style = MaterialTheme.typography.labelSmall)
            OutlinedTextField(url, { url = it.take(300) }, label = { Text("Base URL") }, singleLine = true,
                modifier = Modifier.fillMaxWidth().testTag("v1-cloud-url"))
            OutlinedTextField(modelId, { modelId = it.take(120) }, label = { Text("模型 ID") }, singleLine = true,
                modifier = Modifier.fillMaxWidth().testTag("v1-cloud-model"))
            OutlinedTextField(key, { key = it.take(512) }, label = { Text("API Key（留空则保留原密钥）") },
                singleLine = true, visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth().testTag("v1-cloud-key"))
            Text(
                cloudKeyStatusLabel(configSnapshot.cloudKeyPresent, configSnapshot.cloudKeyMasked),
                color = workMuted, style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.testTag("v1-cloud-key-state"),
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = {
                    val result = model.configState.apply(
                        mapOf(
                            SettingsCatalog.KEY_CLOUD_BASE_URL to url,
                            SettingsCatalog.KEY_CLOUD_MODEL to modelId,
                            SettingsCatalog.KEY_CLOUD_API_KEY to key,
                        ),
                    )
                    key = ""
                    hintIsError = result.errors.isNotEmpty()
                    hint = if (!hintIsError) "已保存并立即生效"
                    else result.errors.joinToString("；")
                }, modifier = Modifier.weight(1f).testTag("v1-cloud-save")) { Text("保存") }
                OutlinedButton(onClick = { model.testCloudConnection() },
                    modifier = Modifier.weight(1f).testTag("v1-cloud-test")) { Text("测试连接") }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = {
                    model.setBrainMode(dev.mibot.core.brain.BrainMode.AUTO)
                    hintIsError = model.brainMode.value != dev.mibot.core.brain.BrainMode.AUTO
                    hint = if (hintIsError) model.notice.value.ifBlank { "切换在线自动模式失败" }
                    else "已切换到在线自动模式（失败按设置回退本地）"
                }, modifier = Modifier.weight(1f).testTag("v1-cloud-use-auto")) { Text("设为在线自动") }
                OutlinedButton(onClick = {
                    model.forgetCloudKey()
                    hintIsError = model.configState.state.value.cloudKeyPresent
                    hint = if (hintIsError) model.notice.value.ifBlank { "删除本机保存的 API Key 失败" }
                    else "已删除本机保存的 API Key"
                }, enabled = configured, modifier = Modifier.weight(1f).testTag("v1-cloud-forget")) { Text("删除密钥") }
            }
            test?.let { CloudTestResultView(it) }
            if (hint.isNotBlank()) Text(
                hint,
                color = if (hintIsError) MaterialTheme.colorScheme.error else workAccent,
                style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.testTag("v1-cloud-hint"),
            )
        }
    }
}

@Composable
private fun CloudTestResultView(result: CloudTestResult) {
    Text(
        "${if (result.ok) "连接成功" else "连接失败"} · HTTP ${result.statusCode ?: "—"} · ${result.latencyMs} ms" +
            if (result.message.isBlank()) "" else " · ${result.message}",
        color = if (result.ok) workAccent else MaterialTheme.colorScheme.error,
        style = MaterialTheme.typography.labelSmall,
        modifier = Modifier.testTag("v1-cloud-test-result"),
    )
}

/**
 * Tailscale 配置入口：**只保存字段，不自动登录、不启 VPN**。
 * 主机与 tailnet 落盘；预授权密钥校验后只记「已填写」，内容不落盘（本版没有自动登录需要它）。
 * 【仅单测，未真机点按】
 */
@Composable
internal fun V1TailscaleCard(model: RobotViewModel) {
    val stored = remember { model.tailscaleConfig() }
    var host by rememberSaveable { mutableStateOf(stored.host) }
    var tailnet by rememberSaveable { mutableStateOf(stored.tailnet) }
    var authKey by remember { mutableStateOf("") }
    var hint by remember { mutableStateOf("") }
    Surface(color = Color.White, shape = RoundedCornerShape(18.dp),
        border = androidx.compose.foundation.BorderStroke(1.dp, workLine)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Tailscale", style = MaterialTheme.typography.titleMedium, color = workInk)
            Text("填设备主机名或 100.x 地址，方便远程找到 MiBot；只保存配置，不在这里登录或开启 VPN。",
                color = workMuted, style = MaterialTheme.typography.labelSmall)
            OutlinedTextField(host, { host = it.take(TailscaleValidation.MAX_HOST) },
                label = { Text("主机名 / 100.x.y.z（可带 :端口）") }, singleLine = true,
                modifier = Modifier.fillMaxWidth().testTag("v1-tailscale-host"))
            OutlinedTextField(tailnet, { tailnet = it.take(TailscaleValidation.MAX_TAILNET) },
                label = { Text("Tailnet（可留空）") }, singleLine = true,
                modifier = Modifier.fillMaxWidth().testTag("v1-tailscale-tailnet"))
            OutlinedTextField(authKey, { authKey = it.take(TailscaleValidation.MAX_KEY) },
                label = { Text("预授权密钥（可选，只校验不落盘）") }, singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth().testTag("v1-tailscale-key"))
            Text(
                "状态：" + if (model.tailscaleConfig().configured) "已保存主机 ${model.tailscaleConfig().host}"
                else "未配置",
                color = workMuted, style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.testTag("v1-tailscale-state"),
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = {
                    hint = model.saveTailscale(host, tailnet, authKey)
                    authKey = ""
                }, modifier = Modifier.weight(1f).testTag("v1-tailscale-save")) { Text("保存") }
                OutlinedButton(onClick = {
                    model.clearTailscale()
                    host = ""; tailnet = ""; authKey = ""
                    hint = "已清空 Tailscale 配置"
                }, modifier = Modifier.weight(1f).testTag("v1-tailscale-clear")) { Text("清空") }
            }
            if (hint.isNotBlank()) Text(hint,
                color = if (hint.startsWith("已")) workAccent else MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.labelSmall, modifier = Modifier.testTag("v1-tailscale-hint"))
        }
    }
}

/**
 * 客户端上传地图文件上限：20 MiB。
 * 严格低于 MapFileCodec.MAX_DECOMPRESSED_BYTES（64 MiB），同时完整覆盖最大合法栅格（16_000_000 格约 15.26 MiB）
 * 与头部余量，防止在 Mi9 ART 堆中一次读入任意大文件叠加解码副本触发 OOM。
 */
internal const val MAX_MAP_UPLOAD_BYTES: Int = 20 * 1024 * 1024

internal sealed interface BoundedReadResult {
    data class Ok(val bytes: ByteArray) : BoundedReadResult
    data class TooLarge(val limitBytes: Int) : BoundedReadResult
    data class Failed(val reason: String) : BoundedReadResult
}

internal fun readBoundedBytes(
    input: InputStream,
    maxBytes: Int = MAX_MAP_UPLOAD_BYTES,
    chunkSize: Int = 16 * 1024,
): BoundedReadResult {
    require(maxBytes > 0) { "maxBytes must be positive" }
    return try {
        val out = ByteArrayOutputStream(minOf(maxBytes, 64 * 1024))
        val buffer = ByteArray(chunkSize.coerceAtLeast(1024))
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > maxBytes.toLong()) {
                return BoundedReadResult.TooLarge(maxBytes)
            }
            out.write(buffer, 0, read)
        }
        BoundedReadResult.Ok(out.toByteArray())
    } catch (e: Exception) {
        BoundedReadResult.Failed(e.javaClass.simpleName)
    }
}

/** 显式隔离 `+` 与 `?:` 优先级，避免无密钥时拼出 `"密钥状态：null"`。 */
internal fun cloudKeyStatusLabel(keyPresent: Boolean, keyMasked: String?): String =
    "密钥状态：" + when {
        !keyMasked.isNullOrBlank() -> "已保存（$keyMasked）"
        keyPresent -> "已保存"
        else -> "未保存"
    }
