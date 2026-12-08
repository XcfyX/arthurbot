package dev.mibot.runtime.ui

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.graphics.BitmapFactory
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.mibot.core.behavior.FaceEngine
import dev.mibot.core.link.EspFiniteGoal
import dev.mibot.core.state.FaceExpression
import dev.mibot.core.state.FaceParameters
import dev.mibot.runtime.BuildConfig
import dev.mibot.runtime.RobotViewModel
import java.util.Calendar
import dev.mibot.runtime.esp.gimbal.PhilipsGimbalController
import dev.mibot.runtime.esp.gimbal.canDispatchTurn
import dev.mibot.runtime.esp.gimbal.gimbalYawLabel
import dev.mibot.runtime.config.QrBitmap
import dev.mibot.runtime.config.SettingsCatalog
import dev.mibot.runtime.remote.HostPairingApprovalDialog
import dev.mibot.runtime.remote.RemoteCloudPanel
import dev.mibot.runtime.remote.HostRemotePanel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.cos
import kotlin.math.sin

private val shellBg = Color(0xFFF3F7FA)
private val shellInk = Color(0xFF294958)
private val shellMuted = Color(0xFF718B99)
private val shellAccent = Color(0xFF278B78)
private val shellLine = Color(0xFFDDE8EE)
private val shellTheme = lightColorScheme(
    primary = shellAccent, onPrimary = Color.White,
    background = shellBg, onBackground = shellInk,
    surface = Color.White, onSurface = shellInk,
    surfaceVariant = Color(0xFFE9F1F4), onSurfaceVariant = shellMuted,
    error = Color(0xFFB53646),
)

private val tabs = listOf("控制", "智能", "连接", "地图", "设置")
private val tabIcons = listOf("⌘", "✳", "⌁", "▦", "⚙")
private val views = listOf("轨迹", "画面", "四轮", "姿态", "电量")

private class L0FaceCache(var face: FaceParameters? = null)

/** New V1 shell. Never embed the legacy dark five-tab cockpit in this navigation. */
@Composable
@OptIn(ExperimentalFoundationApi::class)
fun MiBotConsoleV1(model: RobotViewModel) {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("mibot-ui-v1", 0) }
    val consoleOnly = BuildConfig.CONSOLE_ONLY
    var showFace by rememberSaveable { mutableStateOf(!consoleOnly) }
    val lifecycleOwner = LocalLifecycleOwner.current
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                now = SystemClock.elapsedRealtime()
                delay(250)
            }
        }
    }
    val world by model.world.state.collectAsStateWithLifecycle()
    MaterialTheme(colorScheme = shellTheme) {
        if (showFace && !consoleOnly) {
            val scaleUi by model.scale.state.collectAsStateWithLifecycle()
            val cardState by model.splitCardState.collectAsStateWithLifecycle()
            var ambientLux by remember { mutableStateOf<Float?>(null) }
            var glareAtMs by remember { mutableLongStateOf(0L) }
            var touchPetActive by remember { mutableStateOf(false) }
            var faceTickMs by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
            var navFailedUntilMs by remember { mutableLongStateOf(0L) }
            val l0FaceCache = remember { L0FaceCache() }

            DisposableEffect(model) {
                model.setFaceScreenVisible(true)
                onDispose { model.setFaceScreenVisible(false) }
            }

            DisposableEffect(context) {
                val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
                val lightSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_LIGHT)
                if (sensorManager == null || lightSensor == null) {
                    onDispose {}
                } else {
                    var previousLux: Float? = null
                    val listener = object : SensorEventListener {
                        override fun onSensorChanged(event: SensorEvent) {
                            val lux = event.values.firstOrNull() ?: return
                            if (!lux.isFinite() || lux < 0f) return
                            val prev = previousLux
                            if (prev != null && lux >= 600f && lux >= max(prev * 4f, prev + 450f)) {
                                glareAtMs = SystemClock.elapsedRealtime()
                            }
                            previousLux = lux
                            ambientLux = lux
                        }
                        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
                    }
                    sensorManager.registerListener(listener, lightSensor, SensorManager.SENSOR_DELAY_UI)
                    onDispose { sensorManager.unregisterListener(listener) }
                }
            }

            LaunchedEffect(model) {
                while (true) {
                    val tick = SystemClock.elapsedRealtime()
                    faceTickMs = tick
                    model.stepSplitCard(tick)
                    delay(100)
                }
            }

            LaunchedEffect(
                scaleUi.lastCompleted?.sequence,
                scaleUi.weighing,
                world.navigation.status,
                world.phone.charging,
                world.phone.batteryPercent,
                world.safety.motionStopLatch,
            ) {
                val tick = SystemClock.elapsedRealtime()
                faceTickMs = tick
                model.stepSplitCard(tick)
            }

            LaunchedEffect(cardState.fullScreenExpression) {
                if (cardState.fullScreenExpression != null) {
                    navFailedUntilMs = SystemClock.elapsedRealtime() + 2_400L
                }
            }

            val livingActive = world.living.enabled && !world.living.paused
            val activeCardState = if (livingActive) cardState else null
            val displayFace = remember(
                world,
                livingActive,
                faceTickMs,
                cardState,
                scaleUi.weighing,
                touchPetActive,
                glareAtMs,
                navFailedUntilMs,
            ) {
                if (!livingActive) {
                    l0FaceCache.face = null
                    world.living.face
                } else {
                    val previous = l0FaceCache.face ?: world.living.face
                    val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
                    val isNightHours = hour >= 22 || hour < 7
                    val effectiveCardExpr = cardState.cardExpression
                        ?: if (faceTickMs < navFailedUntilMs) FaceExpression.FAILED else null
                    val extras = cardState.toFaceExtras().copy(
                        cardExpression = effectiveCardExpr,
                        weighingInProgress = scaleUi.weighing,
                        touchPetActive = touchPetActive,
                        isNightHours = isNightHours,
                        glareAtMs = glareAtMs,
                    )
                    val inputWorld = world.copy(living = world.living.copy(face = previous))
                    FaceEngine.update(inputWorld, inputWorld.living, faceTickMs, extras).also {
                        l0FaceCache.face = it
                    }
                }
            }

            Box(Modifier.fillMaxSize().background(Color.Black).testTag("mibot-face-v1")) {
                MiBotFaceV2(
                    mode = faceMode(world),
                    parameters = displayFace,
                    cardState = activeCardState,
                    ambientLux = ambientLux,
                    drawerOpen = false,
                    onTouchPetChanged = { touchPetActive = it },
                )
                // Invisible gesture zone kept at highest zIndex; opening L1 aborts any active split card synchronously.
                Box(
                    Modifier
                        .align(Alignment.TopEnd)
                        .size(70.dp)
                        .zIndex(10f)
                        .combinedClickable(
                            onClick = {},
                            onLongClick = {
                                model.abortSplitCard()
                                showFace = false
                            },
                        )
                        .testTag("open-console-long-press"),
                )
            }
        } else {
            Scaffold(
                modifier = Modifier.fillMaxSize().testTag("mibot-console-v1"),
                containerColor = shellBg,
                topBar = { V1StatusBar(model, !consoleOnly, now, onFace = if (consoleOnly) null else ({ showFace = true })) },
                bottomBar = {
                    NavigationBar(containerColor = Color.White, tonalElevation = 0.dp) {
                        tabs.forEachIndexed { index, label ->
                            NavigationBarItem(
                                selected = tab == index, onClick = { tab = index },
                                modifier = Modifier.testTag("v1-tab-" + index),
                                icon = { Text(tabIcons[index], style = MaterialTheme.typography.titleMedium) },
                                label = { Text(label) }, alwaysShowLabel = true,
                            )
                        }
                    }
                },
            ) { padding ->
                Box(Modifier.fillMaxSize().padding(padding)) {
                    when (tab) {
                        0 -> V1ControlWorkspace(model, now)
                        1 -> V1Intelligence(model)
                        2 -> V1Connection(model, !consoleOnly)
                        3 -> V1NavWorkbench(model)
                        4 -> V1Settings(model, !consoleOnly)
                        else -> Unit
                    }
                }
            }
        }
        // Incoming LAN pairing is approved on Mi9, even while the full-screen face is visible.
        if (!consoleOnly) HostPairingApprovalDialog(model.host)
    }
}

@Composable
private fun V1Card(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Surface(modifier = modifier, color = Color.White, shape = RoundedCornerShape(18.dp),
        border = androidx.compose.foundation.BorderStroke(1.dp, shellLine)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp), content = content)
    }
}

@Composable
@OptIn(ExperimentalFoundationApi::class)
private fun V1StatusBar(model: RobotViewModel, mi9: Boolean, now: Long, onFace: (() -> Unit)?) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val wifi by model.esp.state.collectAsStateWithLifecycle()
    val ble by model.espBle.state.collectAsStateWithLifecycle()
    val bleRich by model.espBle.richData.collectAsStateWithLifecycle()
    val control by model.links.view.collectAsStateWithLifecycle()
    val fallback by model.mobileFallback.state.collectAsStateWithLifecycle()
    val robot by model.esp.robotState.collectAsStateWithLifecycle()
    val remote by model.remoteVideo.status.collectAsStateWithLifecycle()
    val remoteControl by model.remoteVideo.remoteControl.collectAsStateWithLifecycle()
    val wired by model.usbEsp.state.collectAsStateWithLifecycle()
    val usbUp = wired.connection == "CONNECTED" &&
        isTelemetryFresh(maxOf(wired.receivedAtMs, wired.lastControlAckAtMs), now, 2_000L)
    val wifiUp = wifi.connection == "CONNECTED" && isTelemetryFresh(maxOf(wifi.lastRobotAtMs, wifi.receivedAt), now, 2_000L)
    val bleUp = ble.connection == "CONNECTED" && ble.fresh &&
        isTelemetryFresh(maxOf(ble.receivedAt, model.espBle.controlObservedAtMs), now, 2_000L)
    val usbPower = wired.power?.takeIf {
        wired.connection == "CONNECTED" && isTelemetryFresh(wired.sensorReceivedAtMs, now, 4_000L)
    }
    val wifiPower = robot.snapshot?.takeIf {
        wifi.connection == "CONNECTED" && isTelemetryFresh(wifi.receivedAt, now, 4_000L) && !robot.stale
    }?.power
    val blePower = bleRich.power?.takeIf {
        bleUp && bleRich.boot > 0 && bleRich.boot == ble.telemetry?.boot &&
            isTelemetryFresh(bleRich.receivedAtMs, now, 8_000L)
    }
    val powerSource = selectObservationSource(
        mode = control.mode,
        usbFresh = usbPower != null,
        wifiFresh = wifiPower != null,
        bleFresh = blePower != null,
    )
    val reported = remoteControl.telemetry?.takeIf { remoteControl.activeLink != "NONE" }
        ?.optJSONObject("data")?.optJSONObject("robot")
        ?.takeIf { !it.optBoolean("stale", true) }?.optJSONObject("power")
    val soc = if (mi9) {
        when (powerSource) {
            ObservationSource.USB -> usbPower?.nullableDouble("socPercent")
                ?.takeIf { usbPower.optBoolean("socValid") }
            ObservationSource.WIFI -> wifiPower?.socPercent
                ?.takeIf { wifiPower.socValid == true && it.isFinite() }
            ObservationSource.BLE -> blePower?.nullableDouble("socPercent")
                ?.takeIf { blePower.optBoolean("socValid") }
            ObservationSource.NONE -> null
        }
    } else reported?.nullableDouble("socPercent")?.takeIf { reported.optBoolean("socValid") }
        ?: remote.batteryPercent?.toDouble()
    var showDetails by remember { mutableStateOf(false) }
    val online = fallback.internetValidated == true
    // Read the already collected Notify counters: no new BLE read or GATT
    // operation. Aggregate every 10s so Muse can verify actual 5Hz receipt.
    LaunchedEffect(model, lifecycleOwner, mi9, ble.connection) {
        if (!mi9 || ble.connection != "CONNECTED") return@LaunchedEffect
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            var lastAt = SystemClock.elapsedRealtime()
            var last = model.espBle.odomNotifyStats.value
            while (true) {
                delay(10_000L)
                val currentAt = SystemClock.elapsedRealtime()
                val current = model.espBle.odomNotifyStats.value
                val sample = model.espBle.latestNotifiedOdometry(5_000L)
                Log.i("MiBotOdom",
                    "windowMs=${currentAt - lastAt} received=${current.received - last.received}" +
                    " unique=${current.uniqueSampleTimes - last.uniqueSampleTimes}" +
                    " missed=${current.missedSequenceCount - last.missedSequenceCount}" +
                    " total=${current.received} boot=${model.espBle.state.value.telemetry?.boot}" +
                    " origin=${sample?.originId} seq=${current.lastSequence}" +
                    " sampledAtMs=${sample?.sampledAtMs}" +
                    " conservativeAgeMs=${sample?.conservativeAgeMs}" +
                    " sinceLastMs=${current.lastReceivedAtMs.takeIf { it > 0 }?.let { currentAt - it }}")
                lastAt = currentAt
                last = current
            }
        }
    }
    Column(Modifier.fillMaxWidth().background(Color.White)) {
        Row(Modifier.fillMaxWidth().height(54.dp).padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (onFace != null) {
                TextButton(onClick = onFace, modifier = Modifier.testTag("v1-return-face")) { Text("◉", color = shellAccent) }
            }
            Text("MiBot 9", color = shellInk, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
            Text("▰ " + (soc?.let { String.format("%.0f%%", it) } ?: "—%"),
                style = MaterialTheme.typography.labelMedium, color = shellInk,
                modifier = Modifier.combinedClickable(onClick = { showDetails = !showDetails }))
            val localUp = if (mi9) wifiUp else remoteControl.lanConnected
            val secondUp = if (mi9) bleUp else remoteControl.internetConnected
            if (mi9 && (control.mode == "USB_ONLY" || wired.connection == "CONNECTED")) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp),
                    modifier = Modifier.combinedClickable(onClick = { showDetails = !showDetails }).testTag("v1-usb-link")) {
                    Text(if (control.mode == "USB_ONLY") "USB·控" else "USB",
                        color = if (usbUp) shellAccent else shellMuted,
                        style = MaterialTheme.typography.labelSmall)
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp),
                modifier = Modifier.combinedClickable(onClick = { showDetails = !showDetails }).testTag("v1-secondary-link")) {
                V1LinkIcon(if (mi9) "ble" else "internet", secondUp)
                Text(if (mi9) (if (control.active == "BLE") "BLE·控" else "BLE") else "互联网",
                    color = if (secondUp) shellAccent else shellMuted,
                    style = MaterialTheme.typography.labelSmall)
            }
            if (mi9) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp),
                modifier = Modifier.combinedClickable(onClick = { showDetails = !showDetails })) {
                V1LinkIcon("internet", online)
                Text("外网", color = if (online) shellAccent else shellMuted,
                    style = MaterialTheme.typography.labelSmall)
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp),
                modifier = Modifier.combinedClickable(onClick = { showDetails = !showDetails }).testTag("v1-primary-link")) {
                V1LinkIcon(if (mi9) "wifi" else "lan", localUp)
                Text(if (mi9) (if (control.active == "WIFI") "Wi-Fi·控" else "Wi-Fi") else "Host",
                    color = if (localUp) shellAccent else shellMuted,
                    style = MaterialTheme.typography.labelSmall)
            }
        }
        if (showDetails) {
            val usbDetail = wired.connection + if (wired.connection == "CONNECTED" && !usbUp) "（遥测已过期）" else ""
            val bleDetail = ble.connection + if (ble.connection == "CONNECTED" && !bleUp) "（遥测已过期）" else ""
            val wifiDetail = wifi.connection + if (wifi.connection == "CONNECTED" && !wifiUp) "（遥测已过期）" else ""
            Text(
                if (mi9) "USB：" + usbDetail + " · BLE：" + bleDetail + " · ESP Wi-Fi：" + wifiDetail +
                    " · 外网：" + (if (online) "已连接" else "不可用") +
                    " · 控制：" + control.active + " · 选择：" + control.mode +
                    (if (control.reason.isNotBlank()) " · " + control.reason else "")
                else "Host（LAN/Tailscale）：" + (if (remoteControl.lanConnected) "在线" else "离线") + " · Worker：" + (if (remoteControl.internetConnected) "在线" else "离线") + " · 当前控制 " + remoteControl.activeLink,
                color = shellMuted, style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
            )
        }
        HorizontalDivider(color = shellLine)
    }
}

@Composable
private fun V1LinkIcon(type: String, online: Boolean) {
    val tint = if (online) shellAccent else shellMuted
    Canvas(Modifier.size(17.dp)) {
        val w = size.width; val h = size.height
        when (type) {
            "wifi" -> {
                drawArc(tint, startAngle = 220f, sweepAngle = 100f, useCenter = false,
                    topLeft = Offset(w * .10f, h * .08f),
                    size = androidx.compose.ui.geometry.Size(w * .80f, h * .80f),
                    style = Stroke(width = 1.7.dp.toPx(), cap = StrokeCap.Round))
                drawArc(tint, startAngle = 225f, sweepAngle = 90f, useCenter = false,
                    topLeft = Offset(w * .28f, h * .30f),
                    size = androidx.compose.ui.geometry.Size(w * .44f, h * .44f),
                    style = Stroke(width = 1.7.dp.toPx(), cap = StrokeCap.Round))
                drawCircle(tint, 1.8.dp.toPx(), Offset(w * .5f, h * .79f))
            }
            "ble" -> {
                val p = Path().apply {
                    moveTo(w * .47f, 0f); lineTo(w * .79f, h * .29f)
                    lineTo(w * .22f, h * .78f); moveTo(w * .47f, h)
                    lineTo(w * .79f, h * .71f); lineTo(w * .22f, h * .22f)
                    moveTo(w * .47f, 0f); lineTo(w * .47f, h)
                }
                drawPath(p, tint, style = Stroke(width = 1.6.dp.toPx(), cap = StrokeCap.Round))
            }
            "lan" -> {
                drawRect(tint, Offset(w * .1f, h * .15f),
                    androidx.compose.ui.geometry.Size(w * .8f, h * .58f), style = Stroke(width = 1.4.dp.toPx()))
                drawLine(tint, Offset(w * .32f, h * .9f), Offset(w * .68f, h * .9f), 1.5.dp.toPx())
            }
            else -> {
                drawCircle(tint, w * .41f, style = Stroke(width = 1.4.dp.toPx()))
                drawLine(tint, Offset(w*.09f, h*.5f), Offset(w*.91f, h*.5f), 1.dp.toPx())
                drawOval(tint, topLeft = Offset(w*.31f,h*.09f),
                    size = androidx.compose.ui.geometry.Size(w*.38f,h*.82f), style = Stroke(width = 1.dp.toPx()))
            }
        }
    }
}

@Composable
private fun V1ControlWorkspace(model: RobotViewModel, now: Long) {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("mibot-ui-v1", 0) }
    var upperShare by remember { mutableFloatStateOf(prefs.getFloat("upper-share", 0.4f).coerceIn(0.25f, 0.65f)) }
    var full by rememberSaveable { mutableStateOf(false) }
    var manual by remember { mutableStateOf(prefs.getBoolean("operation-manual", true)) }
    LaunchedEffect(manual) { prefs.edit().putBoolean("operation-manual", manual).apply() }
    var taskExpanded by rememberSaveable { mutableStateOf(false) }
    var trajectoryPlan by remember { mutableStateOf<List<EspFiniteGoal.Step>>(emptyList()) }
    val remoteControl by model.remoteVideo.remoteControl.collectAsStateWithLifecycle()
    val remoteTrailCache = remember { V1RemoteTrailCache() }
    var remoteTrail by remember { mutableStateOf<List<V1TrailPoint>>(emptyList()) }
    LaunchedEffect(remoteControl.telemetry) {
        if (BuildConfig.CONSOLE_ONLY) {
            remoteTrail = remoteTrailCache.ingest(
                remoteControl.telemetry?.optJSONObject("data")?.optJSONObject("robot"))
        }
    }
    BoxWithConstraints(Modifier.fillMaxSize().padding(horizontal = 10.dp, vertical = 8.dp)) {
        // The old vertical split reserved 220dp for controls even on a short
        // landscape display: it compressed a 4:3 camera frame into a ~95px strip.
        val wide = maxWidth > maxHeight * 1.5f
        val available = maxHeight
        val density = androidx.compose.ui.platform.LocalDensity.current
        val availablePx = with(density) { available.toPx() }
        val minControls = if (available < 400.dp) 128.dp else 190.dp
        val upper = (available * upperShare).coerceAtLeast(100.dp)
            .coerceAtMost((available - minControls).coerceAtLeast(100.dp))
        val onFull: () -> Unit = { full = !full }

        // Reuse exactly the same controls on both orientations, including STOP
        // and the retained manual/automatic selection.
        val operationPane: @Composable (Modifier) -> Unit = { paneModifier ->
            V1Card(paneModifier) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("操作", color = shellInk, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                    FilterChip(selected = manual, onClick = { manual = true }, label = { Text("手动") })
                    FilterChip(selected = !manual, onClick = { manual = false }, label = { Text("自动") })
                }
                Box(Modifier.fillMaxWidth().weight(1f)) {
                    if (manual) {
                        if (BuildConfig.CONSOLE_ONLY) {
                            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                                MiBotRemoteDriveExperience(model.remoteVideo, compact = wide || upperShare > .50f)
                            }
                        } else if (wide) {
                            // Landscape has a fixed-height pane: the pad must size itself to what is
                            // left after the chrome, never sit below a scroll fold the STOP row hides.
                            MiBotDriveExperience(model, now, compact = true, adaptive = true)
                        } else {
                            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                                MiBotDriveExperience(model, now, compact = wide || upperShare > .50f)
                            }
                        }
                    } else {
                        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("自动任务", modifier = Modifier.weight(1f), color = shellInk)
                                if (!BuildConfig.CONSOLE_ONLY) TextButton(onClick = { taskExpanded = !taskExpanded }) {
                                    Text(if (taskExpanded) "收起编辑" else "展开编辑")
                                }
                            }
                            if (BuildConfig.CONSOLE_ONLY) MiBotRemoteTaskExperience(model.remoteVideo, onPlanChanged = { trajectoryPlan = it })
                            else if (taskExpanded) MiBotTaskExperience(model.esp, onStop = model::emergencyStop,
                                onPlanChanged = { trajectoryPlan = it }, onPrepareTask = model::prepareManualMotion, onIsForeground = model::isForegroundForPairingApproval, links = model.links)
                            else Text("当前序列及执行结果在展开后查看。切换页面不会取消 ESP 任务。",
                                color = shellMuted, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                Button(
                    onClick = { if (BuildConfig.CONSOLE_ONLY) model.remoteVideo.stopRemoteRobot() else model.emergencyStop() },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFB53646)),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth().height(46.dp).testTag("v1-stop"),
                ) { Text("STOP") }
            }
        }

        if (full) {
            // Full-screen preview owns the whole workspace. Reserving another
            // vertical STOP row made the "enlarged" 4:3 image smaller than before.
            // Keep a compact emergency control over the unused right-side area.
            Box(Modifier.fillMaxSize()) {
                V1ObservePager(model, now, Modifier.fillMaxSize(), onFull = onFull,
                    fullScreen = true, plannedSteps = trajectoryPlan, cachedRemoteTrail = remoteTrail)
                Button(
                    onClick = { if (BuildConfig.CONSOLE_ONLY) model.remoteVideo.stopRemoteRobot() else model.emergencyStop() },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFB53646)),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.align(Alignment.BottomEnd).padding(12.dp)
                        .width(148.dp).height(48.dp).testTag("v1-fullscreen-stop"),
                ) { Text("STOP") }
            }
        } else if (wide) {
            // Use the abundant horizontal space: a tall 4:3 camera preview
            // next to, rather than above, the controls and permanent STOP.
            Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                V1ObservePager(model, now, Modifier.weight(1.25f).fillMaxHeight(), onFull = onFull,
                    plannedSteps = trajectoryPlan, cachedRemoteTrail = remoteTrail)
                operationPane(Modifier.weight(0.75f).fillMaxHeight())
            }
        } else {
            Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                V1ObservePager(model, now, Modifier.fillMaxWidth().height(upper), onFull = onFull,
                    plannedSteps = trajectoryPlan, cachedRemoteTrail = remoteTrail)
                Box(Modifier.fillMaxWidth().height(19.dp)
                    .pointerInput(available) {
                        detectDragGestures(onDragEnd = { prefs.edit().putFloat("upper-share", upperShare).apply() }) { change, drag ->
                            change.consume()
                            upperShare = (upperShare + drag.y / availablePx.coerceAtLeast(1f)).coerceIn(.25f, .65f)
                        }
                    }.testTag("v1-splitter"), contentAlignment = Alignment.Center) {
                    Text("━━━━", color = Color(0xFF9DB0BA))
                }
                operationPane(Modifier.fillMaxWidth().weight(1f))
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun V1ObservePager(model: RobotViewModel, now: Long, modifier: Modifier, onFull: () -> Unit,
                           fullScreen: Boolean = false,
                           plannedSteps: List<EspFiniteGoal.Step> = emptyList(),
                           cachedRemoteTrail: List<V1TrailPoint> = emptyList()) {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("mibot-ui-v1", 0) }
    val pager = rememberPagerState(initialPage = prefs.getInt("observation", if (BuildConfig.CONSOLE_ONLY) 1 else 2).coerceIn(0, views.lastIndex),
        pageCount = { views.size })
    LaunchedEffect(pager.currentPage) { prefs.edit().putInt("observation", pager.currentPage).apply() }
    // In enlarged mode, remove card heading and page-dot chrome so the actual
    // image gets the entire height (still ContentScale.Fit, no cropping).
    if (fullScreen) {
        Box(modifier.background(Color(0xFF15242E), RoundedCornerShape(10.dp))) {
            HorizontalPager(state = pager, modifier = Modifier.fillMaxSize()) { page ->
                Box(Modifier.fillMaxSize().combinedClickable(onClick = {}, onDoubleClick = onFull)
                    .testTag("v1-observation-" + page)) {
                    when (page) {
                        0 -> V1Trajectory(model, now, plannedSteps, cachedRemoteTrail)
                        1 -> V1Video(model)
                        2 -> V1Wheels(model, now)
                        3 -> V1Attitude(model, now)
                        else -> V1Power(model, now)
                    }
                }
            }
            TextButton(
                onClick = onFull,
                modifier = Modifier.align(Alignment.TopStart).padding(8.dp)
                    .background(Color(0xCC20343B), RoundedCornerShape(8.dp))
                    .testTag("v1-video-collapse"),
            ) { Text("退出放大", color = Color.White) }
        }
    } else {
        V1Card(modifier) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(views[pager.currentPage], color = shellInk, style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f))
                Text((pager.currentPage + 1).toString() + " / " + views.size,
                    color = shellMuted, style = MaterialTheme.typography.labelSmall)
                if (pager.currentPage == 1) TextButton(
                    onClick = onFull, modifier = Modifier.testTag("v1-video-expand")) {
                    Text(if (fullScreen) "退出放大" else "放大画面", color = shellAccent)
                }
            }
            HorizontalPager(state = pager, modifier = Modifier.fillMaxWidth().weight(1f)) { page ->
                Box(Modifier.fillMaxSize().combinedClickable(onClick = {}, onDoubleClick = onFull).testTag("v1-observation-" + page)) {
                    when (page) {
                        0 -> V1Trajectory(model, now, plannedSteps, cachedRemoteTrail)
                        1 -> V1Video(model)
                        2 -> V1Wheels(model, now)
                        3 -> V1Attitude(model, now)
                        else -> V1Power(model, now)
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                repeat(views.size) { index ->
                    Box(Modifier.padding(horizontal = 3.dp).size(if (pager.currentPage == index) 12.dp else 6.dp)
                        .background(if (pager.currentPage == index) shellAccent else shellLine, RoundedCornerShape(50)))
                }
            }
        }
    }

}

@Composable
private fun V1Trajectory(model: RobotViewModel, now: Long, plannedSteps: List<EspFiniteGoal.Step>,
                         cachedRemoteTrail: List<V1TrailPoint>) {
    if (BuildConfig.CONSOLE_ONLY) {
        V1RemoteTrajectory(model, plannedSteps, cachedRemoteTrail)
        return
    }
    val robot by model.esp.robotState.collectAsStateWithLifecycle()
    val wifi by model.esp.state.collectAsStateWithLifecycle()
    val ble by model.espBle.state.collectAsStateWithLifecycle()
    val rich by model.espBle.richData.collectAsStateWithLifecycle()
    val notifyStats by model.espBle.odomNotifyStats.collectAsStateWithLifecycle()
    val usb by model.usbEsp.state.collectAsStateWithLifecycle()
    val route by model.links.view.collectAsStateWithLifecycle()
    val goal by model.currentEspGoal.collectAsStateWithLifecycle()
    val usbFresh = usb.connection == "CONNECTED" && usb.boot > 0L &&
        isTelemetryFresh(usb.sensorReceivedAtMs, now, 8_000L)
    val wifiFresh = wifi.connection == "CONNECTED" &&
        isTelemetryFresh(wifi.receivedAt, now, 2_000L) &&
        !robot.stale && robot.snapshot != null
    val bleLinkFresh = ble.connection == "CONNECTED" && ble.fresh &&
        isTelemetryFresh(maxOf(ble.receivedAt, model.espBle.controlObservedAtMs), now, 2_000L)
    val bleRichFresh = bleLinkFresh && rich.boot > 0 && rich.boot == ble.telemetry?.boot &&
        isTelemetryFresh(rich.receivedAtMs, now, 8_000L)
    // Reading this cache is non-blocking. Collecting its stats causes recomposition
    // when a 5 Hz Notify arrives, without issuing a new GATT request.
    val notified = if (route.mode != "WIFI_ONLY" && route.mode != "USB_ONLY" && bleLinkFresh &&
        notifyStats.lastSequence != null && isTelemetryFresh(notifyStats.lastReceivedAtMs, now, 1_500L)
    ) model.espBle.latestNotifiedOdometry() else null
    val sourceKind = selectObservationSource(
        mode = route.mode,
        usbFresh = usbFresh,
        wifiFresh = wifiFresh,
        bleFresh = bleRichFresh || notified != null,
    )
    fun parseJsonTrail(points: List<org.json.JSONObject>): List<V1TrailPoint> =
        points.takeLast(1024).mapNotNull { point ->
            val seq = point.optLong("seq", -1L)
            val x = point.optDouble("xMm", Double.NaN)
            val y = point.optDouble("yMm", Double.NaN)
            if (seq <= 0 || !x.isFinite() || !y.isFinite()) null
            else V1TrailPoint(
                seq, x, y,
                point.optDouble("headingDeg", Double.NaN).takeIf { it.isFinite() },
                point.optLong("atMs", -1L).takeIf { it >= 0L },
                point.optBoolean("auto", false),
                point.optBoolean("breakBefore", false),
            )
        }
    fun parseJsonPose(raw: org.json.JSONObject?): V1TrailPose? =
        raw?.takeIf { it.optBoolean("valid", false) }?.let {
            val x = it.optDouble("xMm", Double.NaN)
            val y = it.optDouble("yMm", Double.NaN)
            if (x.isFinite() && y.isFinite()) V1TrailPose(
                x, y, it.optDouble("headingDeg", Double.NaN).takeIf { angle -> angle.isFinite() },
            ) else null
        }
    val trail = when (sourceKind) {
        ObservationSource.USB -> parseJsonTrail(usb.trajectory)
        ObservationSource.WIFI -> robot.trajectory
            .filter { it.plottable && it.xMm!!.isFinite() && it.yMm!!.isFinite() }
            .takeLast(1024).map {
                V1TrailPoint(it.seq, it.xMm!!, it.yMm!!, it.headingDeg, it.at,
                    it.auto == true, it.breakBefore)
            }
        ObservationSource.BLE -> if (bleRichFresh) parseJsonTrail(rich.trajectory) else emptyList()
        ObservationSource.NONE -> emptyList()
    }
    val pose = when (sourceKind) {
        ObservationSource.USB -> parseJsonPose(usb.odometry)
        ObservationSource.WIFI -> robot.snapshot?.pose?.takeIf { it.valid }?.let { p ->
            val x = p.xMm
            val y = p.yMm
            if (x != null && y != null && x.isFinite() && y.isFinite())
                V1TrailPose(x, y, p.headingDeg) else null
        }
        ObservationSource.BLE -> parseJsonPose(notified?.raw ?: rich.odometry?.takeIf { bleRichFresh })
        ObservationSource.NONE -> null
    }
    val goalActive = goal?.optBoolean("active") == true ||
        (sourceKind == ObservationSource.WIFI && robot.snapshot?.task?.active == true)
    val yawRate = when (sourceKind) {
        ObservationSource.USB -> usb.imu?.takeIf { it.optBoolean("imuValid", false) }
            ?.nullableDouble("yawRateDps")
        ObservationSource.WIFI -> robot.snapshot?.attitude?.takeIf { it.valid }?.gyroDps?.getOrNull(2)
        ObservationSource.BLE -> rich.imu?.takeIf { bleRichFresh && it.optBoolean("imuValid", false) }
            ?.nullableDouble("yawRateDps")
        ObservationSource.NONE -> null
    }
    val originId = when (sourceKind) {
        ObservationSource.USB -> usb.trajectoryOriginId.takeIf { it > 0L }
        ObservationSource.WIFI -> robot.trajectoryOriginId
        ObservationSource.BLE -> notified?.originId ?: rich.originId.takeIf { bleRichFresh }
        ObservationSource.NONE -> null
    }
    val source = when {
        sourceKind == ObservationSource.USB || route.mode == "USB_ONLY" -> "ESP USB 轨迹"
        sourceKind == ObservationSource.WIFI -> "ESP Wi-Fi 轨迹"
        sourceKind == ObservationSource.BLE || route.mode == "BLE_ONLY" -> "ESP BLE 轨迹"
        else -> "ESP Wi-Fi 轨迹"
    }
    val canReset = when (route.mode) {
        "USB_ONLY" -> usb.connection == "CONNECTED" && usb.boot > 0L
        "BLE_ONLY" -> false
        else -> wifi.connection == "CONNECTED"
    }
    val scope = rememberCoroutineScope()
    var resetResult by remember { mutableStateOf("") }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.End) {
            if (resetResult.isNotBlank()) Text(resetResult, color = shellMuted,
                style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.weight(1f))
            if (route.mode == "BLE_ONLY") Text("BLE-only 暂不支持轨迹归零",
                color = shellMuted, style = MaterialTheme.typography.labelSmall)
            TextButton(onClick = {
                scope.launch {
                    resetResult = if (route.mode == "USB_ONLY") model.usbEsp.resetOdometryOrigin()
                    else model.esp.resetOdometryOrigin()
                }
            }, enabled = canReset && !goalActive) {
                Text("轨迹原点归零")
            }
        }
        V1TrajectoryPlot(
            trail = trail, currentPose = pose, plannedSteps = plannedSteps,
            goalActive = goalActive, manualOutputActive = route.holding,
            yawRateDps = yawRate, sourceLabel = source,
            originId = originId, stale = sourceKind == ObservationSource.NONE,
            modifier = Modifier.fillMaxWidth().weight(1f),
        )
    }
}

@Composable
private fun V1RemoteTrajectory(model: RobotViewModel, plannedSteps: List<EspFiniteGoal.Step>,
                               cachedRemoteTrail: List<V1TrailPoint>) {
    val control by model.remoteVideo.remoteControl.collectAsStateWithLifecycle()
    val data = control.telemetry?.optJSONObject("data")
    val detail = data?.optJSONObject("robot")
    val available = detail != null && !detail.optBoolean("stale", true)
    val trail = cachedRemoteTrail
    val p = detail?.optJSONObject("pose")?.takeIf { available && it.optBoolean("valid") }
    val pose = p?.let {
        val x = it.nullableDouble("xMm")?.takeIf(Double::isFinite)
        val y = it.nullableDouble("yMm")?.takeIf(Double::isFinite)
        if (x != null && y != null) V1TrailPose(x, y, it.nullableDouble("headingDeg")) else null
    }
    val goalActive = detail?.optJSONObject("goal")?.optBoolean("active") == true ||
        detail?.optJSONObject("task")?.optBoolean("active") == true
    val yawRate = detail?.optJSONObject("attitude")?.nullableDouble("yawRateDps")
    var resetResult by remember { mutableStateOf("") }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.End) {
            if (resetResult.isNotBlank()) Text(resetResult, color = shellMuted,
                style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.weight(1f))
            TextButton(onClick = {
                resetResult = if (model.remoteVideo.resetRemoteTrajectory())
                    "已请求 Mi9 归零 · 等待 ESP 回执" else "未发送：Mi9 Host 未连接"
            }, enabled = control.activeLink != "NONE" && !goalActive) {
                Text("轨迹原点归零")
            }
        }
        V1TrajectoryPlot(
            trail = trail, currentPose = pose, plannedSteps = plannedSteps,
            goalActive = goalActive,
            manualOutputActive = data?.optJSONObject("driver")?.optBoolean("held") == true,
            yawRateDps = yawRate, sourceLabel = "Mi9 转发 ESP 轨迹",
            originId = detail?.optLong("originId")?.takeUnless { detail.isNull("originId") },
            stale = !available, modifier = Modifier.fillMaxWidth().weight(1f),
        )
    }
}

@Composable
private fun V1Video(model: RobotViewModel) {
    if (BuildConfig.CONSOLE_ONLY) {
        val data by model.remoteVideo.status.collectAsStateWithLifecycle()
        val webStatus by model.remoteVideo.internetStatus.collectAsStateWithLifecycle()
        DisposableEffect(model.remoteVideo) {
            model.remoteVideo.requestVideo(true)
            onDispose { model.remoteVideo.requestVideo(false) }
        }
        Box(Modifier.fillMaxSize().background(Color(0xFF15242E), RoundedCornerShape(10.dp)),
            contentAlignment = Alignment.Center) {
            when (data.active) {
                "LAN" -> {
                    if (data.frame != null)
                        Image(bitmap = data.frame!!.asImageBitmap(), contentDescription = "MiBot 9 局域网视频",
                            contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
                    else Text("正在连接局域网视频", color = Color.White)
                }
                "INTERNET" -> {
                    val context = LocalContext.current
                    val renderer = remember(context, model.remoteVideo) { model.remoteVideo.createInternetRenderer(context) }
                    DisposableEffect(renderer) { onDispose { model.remoteVideo.detachInternetRenderer(renderer) } }
                    AndroidView(factory = { renderer }, modifier = Modifier.fillMaxSize())
                    Text(webStatus, color = Color.White, style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.align(Alignment.BottomCenter).background(Color(0x8815242E))
                            .padding(4.dp))
                }
                else -> Text(data.detail, color = Color.White,
                    style = MaterialTheme.typography.bodySmall)
            }
        }
        return
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    val facing by model.perception.cameraFacing.collectAsStateWithLifecycle()
    var switchMessage by remember { mutableStateOf<String?>(null) }
    var shot by remember(model) { mutableStateOf(model.cameraPreview()) }
    LaunchedEffect(model, lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                shot = model.cameraPreview()
                delay(160)
            }
        }
    }
    val frame = shot.frame.takeIf { shot.status.live }
    val bitmap by produceState<ImageBitmap?>(null, shot.status.bootId, frame?.id) {
        value = frame?.let { item -> withContext(Dispatchers.Default) {
            BitmapFactory.decodeByteArray(item.jpeg, 0, item.jpeg.size)?.asImageBitmap()
        } }
    }
    Box(Modifier.fillMaxSize().background(Color(0xFF15242E), RoundedCornerShape(10.dp)),
        contentAlignment = Alignment.Center) {
        if (bitmap != null && shot.status.live)
            Image(bitmap = bitmap!!, contentDescription = "小米9实时摄像头",
                contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
        else Column(horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val status = shot.status
            Text("摄像头无实时画面",
                color = Color(0xFFD5E7E8), style = MaterialTheme.typography.bodySmall)
            Text("CameraX: ${status.reason ?: "等待帧"} · 权限 ${status.permission} · 运行 ${status.running}",
                color = Color(0xFFD5E7E8), style = MaterialTheme.typography.labelSmall)
            when {
                status.permission != "GRANTED" -> Text("请在系统应用权限中允许 MiBot 使用摄像头",
                    color = Color(0xFFD5E7E8), style = MaterialTheme.typography.labelSmall)
            }
        }
        // Overlay controls stay reachable even in the short landscape video card.
        Row(Modifier.align(Alignment.TopEnd).padding(6.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically) {
            if (!shot.status.requested && shot.status.permission == "GRANTED") {
                Button(onClick = { model.setCameraEnabled(true, lifecycleOwner) },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp)) {
                    Text("启用相机", style = MaterialTheme.typography.labelSmall)
                }
            } else if (!shot.status.live && shot.status.permission == "GRANTED" && shot.status.foreground) {
                TextButton(onClick = {
                    model.perception.stop()
                    model.startPerception(lifecycleOwner)
                }, modifier = Modifier.background(Color(0xCC20343B), RoundedCornerShape(6.dp))) {
                    Text("重启相机", color = Color.White, style = MaterialTheme.typography.labelSmall)
                }
            }
            Button(onClick = {
                model.switchRemoteCamera { ok, _ ->
                    switchMessage = if (ok) null else "摄像头切换失败"
                }
            }, enabled = shot.status.permission == "GRANTED" && shot.status.requested && shot.status.running,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp)) {
                Text(if (facing == "front") "切到后置" else "切到前置",
                    style = MaterialTheme.typography.labelSmall)
            }
        }
        switchMessage?.let { message ->
            Text(message, color = Color.White, style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.align(Alignment.BottomCenter)
                    .background(Color(0xB520343B), RoundedCornerShape(4.dp)).padding(4.dp))
        }
    }
}

@Composable
private fun V1Wheels(model: RobotViewModel, now: Long) {
    if (BuildConfig.CONSOLE_ONLY) {
        V1RemoteWheels(model)
        return
    }
    val esp by model.esp.state.collectAsStateWithLifecycle()
    val ble by model.espBle.state.collectAsStateWithLifecycle()
    val usb by model.usbEsp.state.collectAsStateWithLifecycle()
    val control by model.links.view.collectAsStateWithLifecycle()
    val usbFresh = usb.connection == "CONNECTED" && usb.status != null &&
        isTelemetryFresh(maxOf(usb.receivedAtMs, usb.lastControlAckAtMs), now, 2_000L)
    val wifiFresh = esp.connection == "CONNECTED" && isTelemetryFresh(esp.receivedAt, now, 2_000L)
    val bleFresh = ble.connection == "CONNECTED" && ble.fresh && ble.telemetry != null &&
        isTelemetryFresh(maxOf(ble.receivedAt, model.espBle.controlObservedAtMs), now, 2_000L)
    val source = selectObservationSource(control.mode, usbFresh, wifiFresh, bleFresh)
    val usbStatus = if (source == ObservationSource.USB) usb.status else null
    val pwm = when (source) {
        ObservationSource.USB -> usbStatus?.optJSONArray("pwm")?.takeIf { it.length() == 4 }
            ?.let { arr -> (0..3).map { arr.optInt(it) } }.orEmpty()
        ObservationSource.WIFI -> if (esp.pwm.size == 4) esp.pwm else emptyList()
        ObservationSource.BLE -> ble.telemetry?.pwm.orEmpty()
        ObservationSource.NONE -> emptyList()
    }
    val cps = when (source) {
        ObservationSource.USB -> usbStatus?.optJSONArray("measuredCps")?.takeIf { it.length() == 4 }
            ?.let { arr -> (0..3).map { arr.optDouble(it, Double.NaN) }.takeIf { list -> list.all(Double::isFinite) } }.orEmpty()
        ObservationSource.WIFI -> esp.measuredCps
        else -> emptyList()
    }
    val counts = when (source) {
        ObservationSource.USB -> usbStatus?.optJSONArray("counts")?.takeIf { it.length() == 4 }
            ?.let { arr -> (0..3).map { arr.optLong(it) } }.orEmpty()
        ObservationSource.WIFI -> if (esp.counts.size == 4) esp.counts else emptyList()
        ObservationSource.BLE -> ble.telemetry?.counts.orEmpty()
        ObservationSource.NONE -> emptyList()
    }
    val stalePreviouslySeen = when (control.mode) {
        "USB_ONLY" -> usb.receivedAtMs > 0L
        "BLE_ONLY" -> ble.receivedAt > 0L
        "WIFI_ONLY" -> esp.receivedAt > 0L
        else -> esp.receivedAt > 0L || ble.receivedAt > 0L
    }
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.SpaceAround) {
        repeat(2) { row ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween) {
                val left = if (row == 0) 0 else 1
                val right = if (row == 0) 2 else 3
                V1WheelCell(if (row == 0) "LF" else "LR",
                    pwm.getOrNull(left), cps.getOrNull(left), counts.getOrNull(left))
                Box(Modifier.size(width = 60.dp, height = 52.dp)
                    .background(Color(0xFFD9E7ED), RoundedCornerShape(12.dp)), contentAlignment = Alignment.Center) {
                    Text(if (row == 0) "车头 ↑" else "MiBot", color = shellMuted, style = MaterialTheme.typography.labelSmall)
                }
                V1WheelCell(if (row == 0) "RF" else "RR",
                    pwm.getOrNull(right), cps.getOrNull(right), counts.getOrNull(right))
            }
        }
        Text(
            when (source) {
                ObservationSource.USB -> "遥测：USB"
                ObservationSource.WIFI -> "遥测：Wi-Fi"
                ObservationSource.BLE -> "遥测：BLE"
                ObservationSource.NONE -> if (stalePreviouslySeen) "遥测已过期 · 等待新鲜遥测" else "等待新鲜遥测"
            },
            color = if (source == ObservationSource.NONE && stalePreviouslySeen) MaterialTheme.colorScheme.error else shellMuted,
            style = MaterialTheme.typography.labelSmall,
        )
    }
}

@Composable
private fun V1RemoteWheels(model: RobotViewModel) {
    val remote by model.remoteVideo.remoteControl.collectAsStateWithLifecycle()
    val esp = remote.esp()
    val pwm = esp?.optJSONArray("pwm")
    val counts = esp?.optJSONArray("counts")
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.SpaceAround) {
        repeat(2) { row ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween) {
                val left = if (row == 0) 0 else 1
                val right = if (row == 0) 2 else 3
                V1WheelCell(if (row == 0) "LF" else "LR",
                    pwm?.optInt(left)?.takeIf { left < pwm.length() }, null,
                    counts?.optLong(left)?.takeIf { left < counts.length() })
                Box(Modifier.size(width = 60.dp, height = 52.dp)
                    .background(Color(0xFFD9E7ED), RoundedCornerShape(12.dp)),
                    contentAlignment = Alignment.Center) {
                    Text(if (row == 0) "车头 ↑" else "MiBot", color = shellMuted,
                        style = MaterialTheme.typography.labelSmall)
                }
                V1WheelCell(if (row == 0) "RF" else "RR",
                    pwm?.optInt(right)?.takeIf { right < pwm.length() }, null,
                    counts?.optLong(right)?.takeIf { right < counts.length() })
            }
        }
        Text("遥测：" + when (remote.activeLink) {
            "LAN" -> "局域网 Host"
            "INTERNET" -> "互联网 Host"
            else -> "暂无有效遥测"
        }, color = shellMuted, style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
private fun V1WheelCell(name: String, pwm: Int?, cps: Double?, counts: Long?) {
    Column(Modifier.width(90.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(name, color = shellInk, style = MaterialTheme.typography.labelMedium)
        Text("PWM " + (pwm?.toString() ?: "—"), color = shellAccent, style = MaterialTheme.typography.labelSmall)
        Text(if (cps != null) "CPS " + cps.toInt() else "计数 " + (counts?.toString() ?: "—"),
            color = shellMuted, style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
private fun V1Attitude(model: RobotViewModel, now: Long) {
    val remote by model.remoteVideo.remoteControl.collectAsStateWithLifecycle()
    val wifi by model.esp.state.collectAsStateWithLifecycle()
    val robot by model.esp.robotState.collectAsStateWithLifecycle()
    val ble by model.espBle.state.collectAsStateWithLifecycle()
    val bleRich by model.espBle.richData.collectAsStateWithLifecycle()
    val usb by model.usbEsp.state.collectAsStateWithLifecycle()
    val control by model.links.view.collectAsStateWithLifecycle()
    val remoteAtt = if (BuildConfig.CONSOLE_ONLY) remote.telemetry
        ?.takeIf { remote.activeLink != "NONE" }
        ?.optJSONObject("data")?.optJSONObject("robot")
        ?.takeIf { !it.optBoolean("stale", true) }?.optJSONObject("attitude")
    else null
    val usbImu = usb.imu?.takeIf {
        usb.connection == "CONNECTED" && isTelemetryFresh(usb.sensorReceivedAtMs, now, 4_000L) &&
            it.optBoolean("imuValid", false)
    }
    val wifiAtt = robot.snapshot?.attitude?.takeIf {
        wifi.connection == "CONNECTED" && isTelemetryFresh(wifi.receivedAt, now, 2_000L) &&
            !robot.stale && it.valid
    }
    val bleImu = bleRich.imu?.takeIf {
        ble.connection == "CONNECTED" && ble.fresh &&
            isTelemetryFresh(maxOf(ble.receivedAt, model.espBle.controlObservedAtMs), now, 2_000L) &&
            bleRich.boot > 0 && bleRich.boot == ble.telemetry?.boot &&
            isTelemetryFresh(bleRich.receivedAtMs, now, 8_000L) &&
            it.optBoolean("imuValid", false)
    }
    val source = if (BuildConfig.CONSOLE_ONLY) ObservationSource.NONE
    else selectObservationSource(control.mode, usbImu != null, wifiAtt != null, bleImu != null)
    val valid = if (BuildConfig.CONSOLE_ONLY) remoteAtt?.optBoolean("valid") == true
    else source != ObservationSource.NONE
    val yaw = if (BuildConfig.CONSOLE_ONLY) remoteAtt?.nullableDouble("yawDeg")
    else when (source) {
        ObservationSource.USB -> usbImu?.nullableDouble("yawDeg") ?: usbImu?.nullableDouble("yawAngleDeg")
        ObservationSource.WIFI -> wifiAtt?.yawDeg
        ObservationSource.BLE -> bleImu?.nullableDouble("yawDeg") ?: bleImu?.nullableDouble("yawAngleDeg")
        ObservationSource.NONE -> null
    }
    val pitch = if (BuildConfig.CONSOLE_ONLY) remoteAtt?.nullableDouble("pitchDeg")
    else when (source) {
        ObservationSource.USB -> usbImu?.nullableDouble("pitchDeg")
        ObservationSource.WIFI -> wifiAtt?.pitchDeg
        ObservationSource.BLE -> bleImu?.nullableDouble("pitchDeg")
        ObservationSource.NONE -> null
    }
    val roll = if (BuildConfig.CONSOLE_ONLY) remoteAtt?.nullableDouble("rollDeg")
    else when (source) {
        ObservationSource.USB -> usbImu?.nullableDouble("rollDeg")
        ObservationSource.WIFI -> wifiAtt?.rollDeg
        ObservationSource.BLE -> bleImu?.nullableDouble("rollDeg")
        ObservationSource.NONE -> null
    }
    val expired = !BuildConfig.CONSOLE_ONLY && source == ObservationSource.NONE && when (control.mode) {
        "USB_ONLY" -> usb.sensorReceivedAtMs > 0L
        "BLE_ONLY" -> bleRich.receivedAtMs > 0L
        "WIFI_ONLY" -> wifi.receivedAt > 0L || robot.stale
        else -> wifi.receivedAt > 0L || bleRich.receivedAtMs > 0L || robot.stale
    }
    Column(Modifier.fillMaxSize().background(Color(0xFFF5F9FB), RoundedCornerShape(10.dp)).padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text("姿态 · ESP IMU", color = shellInk, style = MaterialTheme.typography.labelMedium)
        if (valid && pitch != null && roll != null) {
            V1Car3d(yaw ?: 0.0, pitch, roll, Modifier.fillMaxWidth().weight(1f))
            Text("Yaw ${yaw?.toInt() ?: "--"}°    Pitch ${pitch.toInt()}°    Roll ${roll.toInt()}°",
                color = shellInk, style = MaterialTheme.typography.labelSmall)
            Text(if (yaw == null) "Yaw 未测得 · 车模仅显示俯仰与横滚" else "IMU 融合估算姿态",
                color = shellMuted, style = MaterialTheme.typography.labelSmall)
        } else {
            Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                Text(
                    if (expired) "ESP 姿态遥测已过期" else "等待 ESP 有效姿态",
                    color = if (expired) MaterialTheme.colorScheme.error else shellMuted,
                )
            }
        }
    }
}

/** Wireframe body is rotated only using actual ESP yaw/pitch/roll. */
@Composable
private fun V1Car3d(yaw: Double, pitch: Double, roll: Double, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val ya = Math.toRadians(yaw); val pi = Math.toRadians(pitch); val ro = Math.toRadians(roll)
        fun point(x: Double, y: Double, z: Double): Offset {
            val a = x * cos(ya) - y * sin(ya)
            val b = x * sin(ya) + y * cos(ya)
            val c = b * cos(pi) - z * sin(pi)
            val d = b * sin(pi) + z * cos(pi)
            val e = a * cos(ro) + d * sin(ro)
            val f = -a * sin(ro) + d * cos(ro)
            val scale = size.minDimension * .28f
            return Offset(center.x + (e - c * .36).toFloat() * scale,
                center.y - (f * .78 + c * .45).toFloat() * scale)
        }
        val vertices = listOf(
            point(-1.4,-.8,-.30),point(1.4,-.8,-.30),
            point(1.4,.8,-.30),point(-1.4,.8,-.30),
            point(-1.4,-.8,.30),point(1.4,-.8,.30),
            point(1.4,.8,.30),point(-1.4,.8,.30),
        )
        val edges = listOf(0 to 1,1 to 2,2 to 3,3 to 0,4 to 5,5 to 6,6 to 7,7 to 4,
            0 to 4,1 to 5,2 to 6,3 to 7,4 to 6)
        edges.forEach { (a,b) -> drawLine(shellAccent, vertices[a],vertices[b],strokeWidth = 2.dp.toPx()) }
        drawLine(Color(0xFFDB8267),point(1.4,0.0,.35),point(2.1,0.0,.35),
            strokeWidth = 4.dp.toPx())
    }
}

private fun org.json.JSONObject.nullableDouble(key: String): Double? =
    if (!has(key) || isNull(key)) null
    else optDouble(key, Double.NaN).takeIf { it.isFinite() }

@Composable
private fun V1Power(model: RobotViewModel, now: Long) {
    val wired by model.usbEsp.state.collectAsStateWithLifecycle()
    val activeLink by model.links.view.collectAsStateWithLifecycle()
    val wifi by model.esp.state.collectAsStateWithLifecycle()
    val ble by model.espBle.state.collectAsStateWithLifecycle()
    val bleRich by model.espBle.richData.collectAsStateWithLifecycle()
    val remote by model.remoteVideo.remoteControl.collectAsStateWithLifecycle()
    val robot by model.esp.robotState.collectAsStateWithLifecycle()
    val detail = if (BuildConfig.CONSOLE_ONLY) remote.telemetry
        ?.takeIf { remote.activeLink != "NONE" }
        ?.optJSONObject("data")?.optJSONObject("robot")
        ?.takeIf { !it.optBoolean("stale", true) } else null
    val usbPower = wired.power?.takeIf {
        wired.connection == "CONNECTED" && isTelemetryFresh(wired.sensorReceivedAtMs, now, 4_000L)
    }
    val wifiPower = robot.snapshot?.power?.takeIf {
        wifi.connection == "CONNECTED" && isTelemetryFresh(wifi.receivedAt, now, 4_000L) && !robot.stale
    }
    val blePower = bleRich.power?.takeIf {
        ble.connection == "CONNECTED" && ble.fresh &&
            isTelemetryFresh(maxOf(ble.receivedAt, model.espBle.controlObservedAtMs), now, 2_000L) &&
            bleRich.boot > 0 && bleRich.boot == ble.telemetry?.boot &&
            isTelemetryFresh(bleRich.receivedAtMs, now, 8_000L)
    }
    val source = if (BuildConfig.CONSOLE_ONLY) ObservationSource.NONE
    else selectObservationSource(activeLink.mode, usbPower != null, wifiPower != null, blePower != null)
    val p = if (BuildConfig.CONSOLE_ONLY) detail?.optJSONObject("power")
    else when (source) {
        ObservationSource.USB -> usbPower
        ObservationSource.BLE -> blePower
        else -> null
    }
    val lp = if (!BuildConfig.CONSOLE_ONLY && source == ObservationSource.WIFI) wifiPower else null
    val voltage = (p?.nullableDouble("voltageV") ?: p?.nullableDouble("busV")) ?: lp?.voltageV
    val voltageValid = if (p != null) p.optBoolean("voltageValid") else lp?.voltageValid == true
    val current = p?.nullableDouble("currentA") ?: lp?.currentA
    val currentValid = if (p != null) p.optBoolean("currentValid") else lp?.currentValid == true
    val watts = p?.nullableDouble("powerW") ?: lp?.powerW
    val soc = p?.nullableDouble("socPercent") ?: lp?.socPercent
    val socValid = if (p != null) p.optBoolean("socValid") else lp?.socValid == true
    val energy = p?.nullableDouble("consumedWh") ?: lp?.consumedWh
    val runtime = p?.nullableDouble("runtimeMin") ?: lp?.runtimeMin
    val history = if (BuildConfig.CONSOLE_ONLY) {
        val json = detail?.optJSONArray("powerHistory")
        (0 until (json?.length() ?: 0)).mapNotNull { json?.optJSONObject(it)?.nullableDouble("powerW") }
    } else if (source == ObservationSource.WIFI) {
        robot.powerHistory.mapNotNull { it.powerW }
    } else emptyList()
    val expired = !BuildConfig.CONSOLE_ONLY && source == ObservationSource.NONE && when (activeLink.mode) {
        "USB_ONLY" -> wired.sensorReceivedAtMs > 0L
        "BLE_ONLY" -> bleRich.receivedAtMs > 0L
        "WIFI_ONLY" -> wifi.receivedAt > 0L || robot.stale
        else -> wifi.receivedAt > 0L || bleRich.receivedAtMs > 0L || robot.stale
    }
    fun metric(n: Double?, valid: Boolean, unit: String): String =
        if (valid && n != null) String.format("%.2f %s", n, unit) else "—"
    Column(Modifier.fillMaxSize().background(Color(0xFFF5F9FB), RoundedCornerShape(10.dp)).padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Text(
            if (expired) "INA226 · ESP 电源统计（遥测已过期）" else "INA226 · ESP 电源统计",
            color = if (expired) MaterialTheme.colorScheme.error else shellInk,
            style = MaterialTheme.typography.labelMedium,
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("电压  " + metric(voltage, voltageValid, "V"), color = shellInk, style = MaterialTheme.typography.labelSmall)
            Text("电流  " + metric(current, currentValid, "A"), color = shellInk, style = MaterialTheme.typography.labelSmall)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("功率  " + metric(watts, currentValid, "W"), color = shellInk, style = MaterialTheme.typography.labelSmall)
            Text("电量  " + metric(soc, socValid, "%"), color = shellInk, style = MaterialTheme.typography.labelSmall)
        }
        if (history.size > 1) {
            Canvas(Modifier.fillMaxWidth().weight(1f)) {
                val lo = history.minOrNull() ?: 0.0
                val hi = history.maxOrNull() ?: 0.0
                val range = (hi - lo).coerceAtLeast(.001)
                val path = Path()
                history.forEachIndexed { index, value ->
                    val x = index.toFloat() / (history.size - 1) * size.width
                    val y = size.height * (.1f + .8f * (1f - ((value - lo) / range).toFloat()))
                    if (index == 0) path.moveTo(x,y) else path.lineTo(x,y)
                }
                drawPath(path, shellAccent, style = Stroke(width = 2.dp.toPx()))
            }
        } else {
            Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                Text("实时功率可用时显示在上方 · 当前固件无功率历史曲线",
                    color = shellMuted, style = MaterialTheme.typography.labelSmall)
            }
        }
        Text("累计能量 ${metric(energy, currentValid, "Wh")}   ·   续航 ${metric(runtime, socValid, "min")}",
            color = shellMuted, style = MaterialTheme.typography.labelSmall)
        if (!currentValid) Text("电流无效或未标定：功率、能耗不显示猜测值" +
            ((p?.optString("reason") ?: lp?.reason)?.takeIf { it.isNotBlank() }?.let { " · $it" } ?: ""),
            color = shellMuted, style = MaterialTheme.typography.labelSmall)
    }
}


@Composable
@OptIn(ExperimentalFoundationApi::class)
private fun V1Intelligence(model: RobotViewModel) {
    var selected by rememberSaveable { mutableStateOf("") }
    val names = listOf("语音交互", "视觉感知", "注意力机制", "自主探索", "外部 AI", "智能记录")
    if (selected == "语音交互" || selected == "外部 AI") {
        Column(Modifier.fillMaxSize().padding(10.dp)) {
            TextButton(onClick = { selected = "" }) { Text("← 返回智能中心") }
            Text(selected, style = MaterialTheme.typography.titleLarge, color = shellInk)
            Box(Modifier.weight(1f)) { RobotIntelligencePage(model) }
        }
    } else {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (selected.isEmpty()) {
                Text("智能中心", color = shellInk, style = MaterialTheme.typography.headlineSmall)
                Text("语音 · 感知 · 智能行为", color = shellMuted)
                names.chunked(2).forEach { pair ->
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        pair.forEach { name ->
                            V1Card(Modifier.weight(1f).height(105.dp)
                                .combinedClickable(onClick = { selected = name })) {
                                Text(name, color = shellInk, style = MaterialTheme.typography.titleMedium)
                                Text("查看功能 →", color = shellMuted, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            } else {
                TextButton(onClick = { selected = "" }) { Text("← 返回智能中心") }
                Text(selected, color = shellInk, style = MaterialTheme.typography.headlineSmall)
                if (selected == "视觉感知" && !BuildConfig.CONSOLE_ONLY) V1VisionPanel(model)
                else if (selected == "自主探索") V1ExplorePanel(model)
                else V1Card(Modifier.fillMaxWidth()) {
                    Text("当前模块尚未接入可用的控制与状态接口", color = shellMuted)
                    Text("保留 UI 入口，不模拟识别结果或自主行为。", color = shellMuted)
                }
            }
        }
    }
}

/**
 * 智能中心的「自主探索」卡片：同一个 ExploreCoordinator 状态与入口，不是第二个探索器。
 * 启动仍是显式点击；停止不依赖驾驶模式。
 */
@Composable
private fun V1ExplorePanel(model: RobotViewModel) {
    val status by model.exploreStatus.collectAsStateWithLifecycle()
    val notice by model.navNotice.collectAsStateWithLifecycle()
    val esp by model.esp.state.collectAsStateWithLifecycle()
    val connected = esp.connection == "CONNECTED" && esp.endpoint.isNotBlank()
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    fun run(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch { try { block() } finally { busy = false } }
    }
    V1Card(Modifier.fillMaxWidth()) {
        Text(exploreStatusLine(status), color = shellInk, style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.testTag("v1-explore-intelligence-status"))
        Text(
            "由 ESP 的 /api/lidar 与 /api/odom 驱动前沿选取；每一步走既有有限目标，" +
                "STOP、ESP 限幅与目标截止时间仍独立生效。",
            color = shellMuted, style = MaterialTheme.typography.labelSmall,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { run { model.startExplore() } },
                enabled = !busy && connected,
                modifier = Modifier.weight(1f).testTag("v1-explore-intelligence-start")) {
                Text("开始探索")
            }
            OutlinedButton(onClick = { run { model.stopExplore() } }, enabled = !busy,
                modifier = Modifier.weight(1f).testTag("v1-explore-intelligence-stop")) {
                Text("停止探索")
            }
        }
        if (notice.isNotBlank()) Text(notice, color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.testTag("v1-explore-intelligence-notice"))
    }
}

@Composable
private fun V1Connection(model: RobotViewModel, mi9: Boolean) {
    val wifi by model.esp.state.collectAsStateWithLifecycle()
    val control by model.links.view.collectAsStateWithLifecycle()
    val ble by model.espBle.state.collectAsStateWithLifecycle()
    val video by model.remoteVideo.status.collectAsStateWithLifecycle()
    val discovery by model.remoteVideo.candidates.collectAsStateWithLifecycle()
    val pairing by model.remoteVideo.pairingState.collectAsStateWithLifecycle()
    val pairingCode by model.remoteVideo.pairingCode.collectAsStateWithLifecycle()
    var pairingCodeInput by remember { mutableStateOf("") }
    val cloudStatus by model.remoteVideo.internetStatus.collectAsStateWithLifecycle()
    val internetCredential by model.remoteVideo.internetCredentialState.collectAsStateWithLifecycle()
    val hostEnabled by model.host.enabled.collectAsStateWithLifecycle()
    val fallback by model.mobileFallback.state.collectAsStateWithLifecycle()
    val hotspotSubnet by model.mobileFallback.hotspotSubnet.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var advanced by rememberSaveable { mutableStateOf(false) }
    var espSetup by rememberSaveable { mutableStateOf(false) }
    var espAddress by remember(model) { mutableStateOf(model.esp.savedEndpoint()) }
    var remoteHostAddress by remember(model) { mutableStateOf(model.remoteVideo.lastHost()) }
    var systemSettingsHint by remember { mutableStateOf("") }
    if (espSetup && mi9) {
        Column(Modifier.fillMaxSize()) {
            TextButton(onClick = { espSetup = false }) { Text("← 返回连接") }
            MiBotBleSetupExperience(model, modifier = Modifier.weight(1f))
        }
        return
    }
    if (advanced && mi9) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            TextButton(onClick = { advanced = false }) { Text("← 返回连接") }
            HostRemotePanel(model.host)
            RemoteCloudPanel(model.cloudGateway)
        }
        return
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("连接", style = MaterialTheme.typography.headlineSmall, color = shellInk)
        V1Card(Modifier.fillMaxWidth()) {
            Text("MiBot 9", style = MaterialTheme.typography.titleLarge, color = shellInk)
            Text("自动连接与自动切换", color = shellMuted)
            if (mi9) {
                val usb by model.usbEsp.state.collectAsStateWithLifecycle()
                Text("USB：" + usb.connection + "   ·   BLE：" + ble.connection + "   ·   ESP Wi-Fi：" + wifi.connection, color = shellInk)
                Text("自动选路：" + control.selected + " · 实际运动通道：" + control.active + " · 控制权：" + control.espOwner +
                    " · 切换：" + control.handoff, color = shellMuted, style = MaterialTheme.typography.bodySmall)
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    listOf(
                        dev.mibot.runtime.esp.EspControlMode.USB_ONLY to "USB 有线",
                        dev.mibot.runtime.esp.EspControlMode.AUTO_BLE to "自动择优",
                        dev.mibot.runtime.esp.EspControlMode.BLE_ONLY to "仅 BLE",
                        dev.mibot.runtime.esp.EspControlMode.WIFI_ONLY to "仅 Wi-Fi"
                    ).forEach { (mode, title) ->
                        FilterChip(selected = control.mode == mode.name,
                            onClick = { model.setEspControlMode(mode) }, label = { Text(title) })
                    }
                }
                if (control.reason.isNotBlank()) Text("链路状态：" + control.reason, color = shellMuted,
                    style = MaterialTheme.typography.bodySmall)
                Text("ESP 地址：" + wifi.endpoint.ifBlank { model.esp.savedEndpoint() },
                    color = shellMuted, style = MaterialTheme.typography.bodySmall)
                Text("网络后备：" + mobileFallbackStateLabel(fallback.state),
                    color = if (fallback.state == "ERROR" || fallback.state == "HOTSPOT_MANUAL_REQUIRED")
                        MaterialTheme.colorScheme.error else shellMuted,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.testTag("v1-fallback-state"))
                Text("手机热点：" + if (fallback.hotspotActive) "已检测到（${hotspotSubnet?.gateway ?: "本地网络"}）" else "未检测到",
                    color = shellMuted, style = MaterialTheme.typography.bodySmall)
                val fallbackErrorText = mobileFallbackErrorLabel(fallback.error.orEmpty())
                if (fallbackErrorText.isNotBlank()) {
                    Text(fallbackErrorText, color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.testTag("v1-fallback-error"))
                }
                if (fallback.state == "HOTSPOT_MANUAL_REQUIRED" ||
                    fallback.error?.startsWith("HOTSPOT_MANUAL_REQUIRED") == true
                ) {
                    OutlinedButton(onClick = {
                        val opened = tryLaunchExternal(
                            primary = android.content.Intent("android.settings.TETHER_SETTINGS"),
                            fallback = android.content.Intent(android.provider.Settings.ACTION_WIRELESS_SETTINGS),
                        ) { context.startActivity(it) }
                        systemSettingsHint = if (opened) "" else "无法打开系统热点设置，请手动前往系统设置开启"
                    }, modifier = Modifier.fillMaxWidth()) { Text("打开系统热点设置") }
                    if (systemSettingsHint.isNotBlank()) {
                        Text(systemSettingsHint, color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
                if (wifi.error.isNotBlank()) Text("Wi-Fi 错误：" + wifi.error,
                    color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                if (wifi.socketFailure.isNotBlank()) Text("Socket：" + wifi.socketFailure,
                    color = shellMuted, style = MaterialTheme.typography.bodySmall)
                if (wifi.discoveryError.isNotBlank()) Text("发现：" + wifi.discoveryError,
                    color = shellMuted, style = MaterialTheme.typography.bodySmall)
                Text("局域网视频服务：" + (if (hostEnabled) "已启用" else "未启用"),
                    color = shellMuted)
                if (!hostEnabled) OutlinedButton(onClick = { model.host.setEnabled(true) }) { Text("启用局域网视频") }
            } else {
                Text("MiBot Host（局域网 / Tailscale）：" + (if (video.lanConnected) "在线" else "离线"), color = shellInk)
                Text("互联网：" + (if (video.internetConnected) "Mi9 已上线 · 可远控" else cloudStatus),
                    color = shellMuted)
                Text("互联网授权：" + (if (model.remoteVideo.hasInternetCredential()) "已保存" else internetCredential),
                    color = shellMuted, style = MaterialTheme.typography.bodySmall)
                if (video.lanConnected && model.remoteVideo.hasPairedDevice()) {
                    OutlinedButton(onClick = { model.remoteVideo.refreshInternetCredential() },
                        modifier = Modifier.fillMaxWidth()) {
                        Text(if (model.remoteVideo.hasInternetCredential()) "更新互联网授权" else "一键领取互联网授权")
                    }
                }
                if (!model.remoteVideo.hasInternetCredential()) {
                    Text("首次需在同一局域网配对，并在小米 9 的「连接 → 高级」配置 Worker。完成后切换移动网络即可远程连接。",
                        color = shellMuted, style = MaterialTheme.typography.bodySmall)
                }
                Text("当前视频：" + when (video.active) {
                    "LAN" -> "Host（局域网 / Tailscale）"
                    "INTERNET" -> "互联网"
                    else -> "待连接"
                }, color = shellMuted)
            }
            Button(onClick = {
                if (mi9) {
                    when (control.mode) {
                        "USB_ONLY" -> { model.usb.refresh(); model.connectUsb() }
                        "BLE_ONLY" -> model.espBle.restoreAuthorizedConnection()
                        "WIFI_ONLY" -> model.esp.retrySavedConnection()
                        else -> {
                            model.esp.retrySavedConnection()
                            model.espBle.restoreAuthorizedConnection()
                        }
                    }
                } else model.remoteVideo.reconnect()
            }, modifier = Modifier.fillMaxWidth()) { Text("重新连接") }
        }
        // 云台: independent BLE hardware, not routed through the ESP link arbitration.
        if (mi9) V1GimbalCard(model)
        if (mi9 && wifi.connection != "CONNECTED") V1Card(Modifier.fillMaxWidth()) {
            Text("修复 ESP Wi-Fi 连接", style = MaterialTheme.typography.titleMedium, color = shellInk)
            Text("BLE 已连接不代表 ESP 已接入当前 Wi-Fi。保存的 IP 变动时请选择新地址。",
                color = shellMuted, style = MaterialTheme.typography.bodySmall)
            OutlinedTextField(value = espAddress, onValueChange = { espAddress = it.take(128) },
                label = { Text("ESP IP 或域名") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            Button(onClick = { model.esp.connect(espAddress, model.esp.savedToken()) },
                enabled = model.esp.savedToken().isNotBlank() && espAddress.isNotBlank(),
                modifier = Modifier.fillMaxWidth()) { Text("使用已保存授权连接此地址") }
            OutlinedButton(onClick = { model.esp.discover() },
                enabled = !wifi.discoveryRunning, modifier = Modifier.fillMaxWidth()) {
                Text(if (wifi.discoveryRunning) "正在搜索 ESP" else "搜索 ESP 局域网地址")
            }
            wifi.discovered.forEach { addr ->
                TextButton(onClick = {
                    espAddress = addr
                    if (model.esp.savedToken().isNotBlank()) model.esp.connect(addr, model.esp.savedToken())
                }) { Text("连接发现的 ESP：$addr") }
            }
            OutlinedButton(onClick = { espSetup = true }, modifier = Modifier.fillMaxWidth()) {
                Text("蓝牙扫描与配对 ESP")
            }
            if (model.esp.savedToken().isBlank())
                Text("尚无已保存的 ESP 授权；请检查设备原有授权配置。",
                    color = shellMuted, style = MaterialTheme.typography.bodySmall)
        }
        if (!mi9) V1Card(Modifier.fillMaxWidth()) {
            Text("连接 MiBot Host", style = MaterialTheme.typography.titleMedium)
            Text("支持局域网和 Tailscale。虚拟网络不会广播 mDNS，可直接输入小米 9 的 Tailscale IP。",
                color = shellMuted, style = MaterialTheme.typography.bodySmall)
            if (model.remoteVideo.hasPairedDevice()) {
                Text("已配对 · 保存的 Host：" + model.remoteVideo.lastHost().ifBlank { "暂无" },
                    color = shellMuted, style = MaterialTheme.typography.bodySmall)
            } else {
                Text("首次连接需在小米 9 上批准一次，后续使用已保存的授权自动连接。",
                    color = shellMuted, style = MaterialTheme.typography.bodySmall)
            }
            OutlinedTextField(
                value = remoteHostAddress,
                onValueChange = { remoteHostAddress = it.take(240) },
                label = { Text("Host 地址 / Tailscale IP") },
                placeholder = { Text("100.x.x.x:18312") },
                singleLine = true, modifier = Modifier.fillMaxWidth().testTag("remote-manual-host"),
            )
            Button(
                onClick = { model.remoteVideo.connectByAddress(remoteHostAddress) },
                enabled = remoteHostAddress.isNotBlank(),
                modifier = Modifier.fillMaxWidth().testTag("remote-manual-connect"),
            ) { Text(if (model.remoteVideo.hasPairedDevice()) "使用原授权连接此地址" else "连接并请求配对") }
            if (model.remoteVideo.hasPairedDevice()) {
                TextButton(onClick = { model.remoteVideo.pair(remoteHostAddress) },
                    enabled = remoteHostAddress.isNotBlank()) { Text("原授权失效？重新配对") }
            }
            Text(pairing, color = shellMuted, style = MaterialTheme.typography.bodySmall)
            pairingCode?.let { code ->
                Text("小米 9 屏幕一次性码：$code",
                    color = shellAccent, style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.testTag("remote-pairing-code"))
                Text("在下方输入手机上显示的同一组数字；不一致说明主机不是这台小米 9。",
                    color = shellMuted, style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(value = pairingCodeInput,
                    onValueChange = { pairingCodeInput = it.filter { c -> c.isDigit() || c == ' ' }.take(7) },
                    label = { Text("一次性码（如 123 456）") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("remote-pairing-input"))
                Button(onClick = { model.remoteVideo.confirmPairingCode(pairingCodeInput) },
                    enabled = pairingCodeInput.isNotBlank(),
                    modifier = Modifier.fillMaxWidth().testTag("remote-pairing-confirm")) {
                    Text("代码一致，保存授权")
                }
            }
            OutlinedButton(onClick = { model.remoteVideo.discover() }) { Text("搜索同一局域网设备") }
            discovery.forEach { addr ->
                OutlinedButton(onClick = {
                    remoteHostAddress = addr
                    model.remoteVideo.connectByAddress(addr)
                }, modifier = Modifier.fillMaxWidth()) { Text("连接发现的设备：$addr") }
            }
        }
        if (mi9) Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            TextButton(onClick = { espSetup = true }) { Text("蓝牙扫描与配对 ESP") }
            TextButton(onClick = { advanced = true }) { Text("高级连接信息与互联网服务") }
        }
    }
}

/**
 * 紧凑「云台」区块。
 *
 * 云台是独立于 ESP 底盘的 BLE 硬件：不经过 ARM / 250ms 租约 / DualLink 仲裁，
 * 设备自带动作计时器，转满角度自动停并上报。
 * ROTATING 与 CONNECTING 期间禁用旋转类按钮；DONE 与 READY 都表示可以下发新动作。
 */
@Composable
private fun V1GimbalCard(model: RobotViewModel) {
    val context = LocalContext.current
    val state by model.gimbalState.collectAsStateWithLifecycle()
    val yawDeg by model.gimbalYawDeg.collectAsStateWithLifecycle()
    /** 通道来自持久化状态流：手机上点了芯片、网页改了通道，这里都会立刻跟着变。 */
    val channel by model.gimbalChannel.collectAsStateWithLifecycle()
    var hint by remember { mutableStateOf("") }
    val canDrive = canDispatchTurn(state)
    val canStop = canDrive || state == PhilipsGimbalController.State.ROTATING
    val canZero = canSetGimbalZero(state)
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        if (grants.values.all { it }) {
            hint = ""
            model.connectGimbal()
        } else hint = "需要蓝牙权限才能连接云台"
    }
    val connect = {
        val missing = if (Build.VERSION.SDK_INT >= 31) {
            listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
                .filter { ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED }
        } else emptyList()
        if (missing.isNotEmpty()) permissionLauncher.launch(missing.toTypedArray())
        else {
            hint = ""
            model.connectGimbal()
        }
    }
    V1Card(Modifier.fillMaxWidth().testTag("v1-gimbal")) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("云台", color = shellInk, style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.weight(1f))
            Text(gimbalStateLabel(state), color = if (canDrive) shellAccent else shellMuted,
                style = MaterialTheme.typography.labelMedium, modifier = Modifier.testTag("v1-gimbal-status"))
        }
        Text("飞利浦 DLK35102 · 当前通道 " + channel.label,
            color = shellMuted, style = MaterialTheme.typography.bodySmall)
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("估算角度 " + gimbalYawLabel(yawDeg),
                color = shellMuted, style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f).testTag("v1-gimbal-yaw"))
            Text("软限位 ${degText(model.gimbalYaw.softMinDeg)}~" +
                degText(model.gimbalYaw.softMaxDeg),
                color = shellMuted, style = MaterialTheme.typography.labelSmall)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Button(onClick = connect,
                enabled = state == PhilipsGimbalController.State.DISCONNECTED ||
                    state == PhilipsGimbalController.State.ERROR,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                modifier = Modifier.weight(1f).height(38.dp).testTag("v1-gimbal-connect")) {
                Text("连接", style = MaterialTheme.typography.labelLarge)
            }
            OutlinedButton(onClick = {
                hint = ""
                model.disconnectGimbal()
            }, enabled = state != PhilipsGimbalController.State.DISCONNECTED,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                modifier = Modifier.weight(1f).height(38.dp).testTag("v1-gimbal-disconnect")) {
                Text("断开", style = MaterialTheme.typography.labelLarge)
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            OutlinedButton(onClick = {
                hint = outcomeHint(model.rotateGimbal(45f, clockwise = false, channel = channel))
            }, enabled = canDrive,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                modifier = Modifier.weight(1f).height(38.dp).testTag("v1-gimbal-left")) {
                Text("左转 45°", style = MaterialTheme.typography.labelMedium)
            }
            OutlinedButton(onClick = {
                hint = outcomeHint(model.rotateGimbal(45f, clockwise = true, channel = channel))
            }, enabled = canDrive,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                modifier = Modifier.weight(1f).height(38.dp).testTag("v1-gimbal-right")) {
                Text("右转 45°", style = MaterialTheme.typography.labelMedium)
            }
            Button(onClick = { model.stopGimbal() }, enabled = canStop,
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFB53646)),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                modifier = Modifier.weight(0.8f).height(38.dp).testTag("v1-gimbal-stop")) {
                Text("急停", style = MaterialTheme.typography.labelMedium)
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            OutlinedButton(onClick = { hint = outcomeHint(model.recenterGimbal()) },
                enabled = canDrive,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                modifier = Modifier.weight(1f).height(38.dp).testTag("v1-gimbal-recenter")) {
                Text("回中", style = MaterialTheme.typography.labelMedium)
            }
            OutlinedButton(onClick = {
                hint = if (model.setGimbalZeroPoint()) "已把当前角度设为零点（纯软件，不下发动作）"
                else "云台转动中，无法设当前为零点"
            }, enabled = canZero,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                modifier = Modifier.weight(1f).height(38.dp).testTag("v1-gimbal-zero")) {
                Text("设当前为零点", style = MaterialTheme.typography.labelMedium)
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            PhilipsGimbalController.Channel.entries.forEachIndexed { index, entry ->
                FilterChip(selected = channel == entry, onClick = {
                    // 通道也走配置写入的唯一路径：落盘 + 立即生效，配网页读到的是同一个值。
                    model.configState.apply(mapOf(SettingsCatalog.KEY_GIMBAL_CHANNEL to entry.name))
                },
                    label = { Text(gimbalChannelLabel(entry), style = MaterialTheme.typography.labelSmall) },
                    modifier = Modifier.weight(1f).testTag("v1-gimbal-channel-$index"))
            }
        }
        if (hint.isNotBlank()) Text(hint, color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.labelSmall)
    }
}

/** 手动动作的回执：超限截断、被拒原因都写在卡片里，而不是只写进日志。 */
private fun outcomeHint(outcome: dev.mibot.runtime.esp.gimbal.GimbalTurnController.Outcome): String = when (outcome) {
    is dev.mibot.runtime.esp.gimbal.GimbalTurnController.Outcome.Sent ->
        if (outcome.clamped) "已下发 ${degText(outcome.turnDeg)}（超出软限位，已截断）"
        else "已下发 ${degText(outcome.turnDeg)}"
    is dev.mibot.runtime.esp.gimbal.GimbalTurnController.Outcome.Refused -> outcome.reason
}

private fun degText(value: Double): String {
    val rounded = Math.round(value * 10.0) / 10.0
    return if (rounded == rounded.toLong().toDouble()) "${rounded.toLong()}°" else "$rounded°"
}

/** 六态中文化；DONE 明确写出"可继续"，因为它与 READY 一样允许下发新动作。 */
private fun gimbalStateLabel(state: PhilipsGimbalController.State): String = when (state) {
    PhilipsGimbalController.State.DISCONNECTED -> "未连接"
    PhilipsGimbalController.State.CONNECTING -> "连接中"
    PhilipsGimbalController.State.READY -> "就绪"
    PhilipsGimbalController.State.ROTATING -> "转动中"
    PhilipsGimbalController.State.DONE -> "已完成 · 可继续"
    PhilipsGimbalController.State.ERROR -> "错误"
}

private fun gimbalChannelLabel(channel: PhilipsGimbalController.Channel): String = when (channel) {
    PhilipsGimbalController.Channel.FAST -> "快速"
    PhilipsGimbalController.Channel.MEDIUM -> "中速"
    PhilipsGimbalController.Channel.SLOW -> "慢速"
    PhilipsGimbalController.Channel.SLOWEST -> "最慢"
}

@Composable
private fun V1Settings(model: RobotViewModel, mi9: Boolean) {
    val context = LocalContext.current
    val esp by model.esp.state.collectAsStateWithLifecycle()
    val ble by model.espBle.state.collectAsStateWithLifecycle()
    val control by model.links.view.collectAsStateWithLifecycle()
    val wheelMode = dev.mibot.runtime.esp.WheelModeLink.resolve(
        control.active, esp, control.wifiFresh, ble, mode = control.mode)
    val prefs = remember(context) { context.getSharedPreferences("mibot-ui-v1", 0) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("设置", style = MaterialTheme.typography.headlineSmall, color = shellInk)
        V1Card(Modifier.fillMaxWidth()) {
            Text("控制台外观", style = MaterialTheme.typography.titleMedium, color = shellInk)
            Text("浅色主题 · 与 Windows V1 保持统一", color = shellMuted)
            Text("观察模块、分屏比例和手动操作偏好会在本机保存。", color = shellMuted)
        }
        V1Card(Modifier.fillMaxWidth()) {
            Text("设备模式", style = MaterialTheme.typography.titleMedium, color = shellInk)
            Text(if (mi9) "机器人本机 · 默认全屏表情" else "安卓遥控端 · 直接显示控制台", color = shellMuted)
            Text("已绑定设备的状态和运动任务以 ESP 回报为准。", color = shellMuted)
        }
        // 轮组降级是驾驶配置，不是一次性提示：四轮 / 三轮（选坏轮）/ 二轮都在这里与 ESP 对齐。
        MiBotWheelModePanel(wheelMode, onMask = { model.setWheelMode(it) })
        V1Card(Modifier.fillMaxWidth()) {
            V1RemoteConfigSection(model)
        }
        V1CloudModelCard(model)
        V1TailscaleCard(model)
        OutlinedButton(onClick = {
            prefs.edit().remove("observation").remove("upper-share").apply()
        }, modifier = Modifier.fillMaxWidth()) { Text("恢复默认布局（下次进入控制页生效）") }
    }
}

/**
 * 扫码远程配置：配网页与远程服务共用 HostServer 的监听端口，二维码里只放一次性会话引导码，
 * 浏览器用它换取 HttpOnly 会话 Cookie；会话令牌本身不进 URL。
 *
 * 二维码是本地生成的位图，不需要相机权限也不需要任何扫码 Activity——用另一台手机/电脑
 * 的相机或浏览器打开即可。地址只认真实的 InternetInterface 快照：Tailscale 优先，
 * 局域网作为备选；一个都没有就明说「暂无可用地址」，不编造。
 */
@Composable
private fun V1RemoteConfigSection(model: RobotViewModel) {
    val state by model.remoteConfig.collectAsStateWithLifecycle()
    val context = LocalContext.current
    // 进入本页时重新枚举一次网卡：可能在开启之后才连上 Wi-Fi / Tailscale。
    LaunchedEffect(state.enabled) { if (state.enabled) model.refreshRemoteConfigAddresses() }
    val qr by produceState<ImageBitmap?>(initialValue = null, state.primaryUrl) {
        value = state.primaryUrl?.let { url ->
            withContext(Dispatchers.Default) { QrBitmap.encode(url, 768)?.asImageBitmap() }
        }
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("扫码远程配置", style = MaterialTheme.typography.titleMedium, color = shellInk)
                Text("手机和电脑都能改设置，改完立刻生效，不用重启 App。",
                    color = shellMuted, style = MaterialTheme.typography.bodySmall)
            }
            Switch(checked = state.enabled,
                onCheckedChange = { model.setRemoteConfigEnabled(it) },
                modifier = Modifier.testTag("v1-remote-config-toggle"))
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                when {
                    !state.enabled -> "未开启"
                    state.primaryLabel == null -> "暂无可用地址"
                    else -> "${state.primaryLabel} · 端口 ${state.port}"
                },
                color = if (state.primaryLabel != null) shellAccent else shellMuted,
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.weight(1f).testTag("v1-remote-config-address"),
            )
            if (state.enabled) {
                TextButton(onClick = { model.refreshRemoteConfigToken() },
                    modifier = Modifier.testTag("v1-remote-config-refresh")) { Text("刷新 Token") }
            }
        }
        if (state.enabled && state.primaryUrl != null) {
            qr?.let { image ->
                Image(bitmap = image, contentDescription = "远程配置二维码",
                    modifier = Modifier.fillMaxWidth().heightIn(min = 240.dp).aspectRatio(1f)
                        .background(Color.White, RoundedCornerShape(8.dp)).padding(8.dp)
                        .testTag("v1-remote-config-qr"))
            }
            Text(state.primaryUrl!!, color = shellInk, style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.testTag("v1-remote-config-url"))
            state.alternates.forEach { (label, url) ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("$label 备用", color = shellMuted, style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.weight(0.3f))
                    Text(url, color = shellMuted, style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.weight(0.7f))
                }
            }
        }
        var openHint by remember(state.primaryUrl) { mutableStateOf("") }
        if (state.message.isNotBlank()) Text(state.message, color = shellMuted,
            style = MaterialTheme.typography.labelSmall)
        TextButton(onClick = {
            val url = state.primaryUrl ?: return@TextButton
            val opened = tryLaunchExternal(
                android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url)),
            ) { context.startActivity(it) }
            openHint = if (opened) "" else "无法打开本机浏览器，请复制地址在其他设备打开"
        }, enabled = state.primaryUrl != null,
            modifier = Modifier.testTag("v1-remote-config-open")) { Text("在本机浏览器打开") }
        if (openHint.isNotBlank()) Text(openHint, color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.testTag("v1-remote-config-open-error"))
    }
}

internal enum class ObservationSource { USB, WIFI, BLE, NONE }

/** 遥测新鲜度判断：容忍周期时钟略滞后于收包时间戳，但超过窗口或未收包一律判过期。 */
internal fun isTelemetryFresh(receivedAtMs: Long, nowMs: Long, maxAgeMs: Long): Boolean =
    receivedAtMs > 0L && nowMs - receivedAtMs in -1_000L..maxAgeMs

/** 严格按当前控制模式选择观察数据源，禁止 USB_ONLY/BLE_ONLY/WIFI_ONLY 串读他链数据。 */
internal fun selectObservationSource(
    mode: String,
    usbFresh: Boolean,
    wifiFresh: Boolean,
    bleFresh: Boolean,
): ObservationSource = when (mode) {
    "USB_ONLY" -> if (usbFresh) ObservationSource.USB else ObservationSource.NONE
    "BLE_ONLY" -> if (bleFresh) ObservationSource.BLE else ObservationSource.NONE
    "WIFI_ONLY" -> if (wifiFresh) ObservationSource.WIFI else ObservationSource.NONE
    else -> when {
        wifiFresh -> ObservationSource.WIFI
        bleFresh -> ObservationSource.BLE
        else -> ObservationSource.NONE
    }
}

/** 云台转动中禁止重置软件零点，避免软限位估算基准失效。 */
internal fun canSetGimbalZero(state: PhilipsGimbalController.State): Boolean =
    state != PhilipsGimbalController.State.ROTATING

/** 安全拉起外部 Activity，捕获 ActivityNotFoundException 等异常并支持降级意图。 */
internal fun <T> tryLaunchExternal(
    primary: T,
    fallback: T? = null,
    starter: (T) -> Unit,
): Boolean {
    if (runCatching { starter(primary) }.isSuccess) return true
    if (fallback != null && runCatching { starter(fallback) }.isSuccess) return true
    return false
}
