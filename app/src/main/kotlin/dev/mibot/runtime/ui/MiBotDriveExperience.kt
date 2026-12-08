package dev.mibot.runtime.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import android.util.Log
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.mibot.core.link.ControlPadGate
import dev.mibot.core.link.ManualGestureGate
import dev.mibot.core.link.MotionIntent
import dev.mibot.runtime.RobotViewModel
import dev.mibot.runtime.esp.DegradedWheels
import dev.mibot.runtime.esp.DualLinkController
import dev.mibot.runtime.esp.LOCAL_OWNER
import kotlinx.coroutines.delay

private val ink=Color(0xFF294958); private val muted=Color(0xFF718B99); private val accent=Color(0xFF278B78); private val card=Color(0xFFE9F2F5); private val canvas=Color(0xFFF3F7FA); private val warn=Color(0xFFB45309)

@Composable
fun MiBotDriveExperience(model: RobotViewModel, now: Long, compact: Boolean = false, adaptive: Boolean = false) {
    val esp by model.esp.state.collectAsStateWithLifecycle()
    val ble by model.espBle.state.collectAsStateWithLifecycle()
    val usb by model.usbEsp.state.collectAsStateWithLifecycle()
    val control by model.links.view.collectAsStateWithLifecycle()
    val context = androidx.compose.ui.platform.LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("mibot-ui-v1", 0) }
    var speed by remember { mutableFloatStateOf(prefs.getInt("manual-pwm", 80).coerceIn(1, 255).toFloat()) }
    var editing by remember { mutableStateOf(false) }
    var pwmInput by remember { mutableStateOf(speed.toInt().toString()) }
    var inputMode by remember { mutableStateOf(prefs.getString("input-mode", "joystick") ?: "joystick") }
    // The firmware's own manual ceiling is the only speed authority. While a wheel is out of
    // service it reports 120, and the pad/slider may not go past it; there is no client-side
    // degraded constant that could disagree with the board.
    // The console's wheel mode follows the selected command link (Wi-Fi or BLE), so a mask set
    // through BLE also drives the same ceiling/degraded hint the firmware applies (D041).
    val usbStatusFresh = usb.connection == "CONNECTED" &&
        isTelemetryFresh(maxOf(usb.receivedAtMs, usb.lastControlAckAtMs), now, 2_000L)
    val usbWheelSnapshot = usb.status?.takeIf { usbStatusFresh }?.let { status ->
        dev.mibot.runtime.esp.UsbWheelModeSnapshot(
            connected = true,
            fresh = true,
            wheelMask = status.optInt("wheelMask", 0).coerceIn(0, 15),
            wheelMaskKnown = status.has("wheelMask"),
            degraded = status.optBoolean("degraded", false),
            autoSuspect = status.optInt("autoSuspect", 0).coerceIn(0, 15),
            wheelDisabled = status.optJSONArray("disabled")?.takeIf { it.length() == 4 }
                ?.let { arr -> (0..3).map { arr.optBoolean(it, false) } } ?: emptyList(),
            manualPwmCeiling = status.optInt("manualPwmCeiling", 255).coerceIn(0, 255),
        )
    }
    val wheelMode = dev.mibot.runtime.esp.WheelModeLink.resolve(
        control.active, esp, control.wifiFresh, ble,
        mode = control.mode, usb = usbWheelSnapshot,
    )
    val ceiling = DegradedWheels.speedCeiling(wheelMode.manualPwmCeiling)
    val degradedWheels = DegradedWheels.isDegraded(wheelMode.degraded, wheelMode.mask, wheelMode.maskKnown)
    val level = DegradedWheels.clampSpeed(speed.toInt(), ceiling)
    LaunchedEffect(speed) { prefs.edit().putInt("manual-pwm", speed.toInt().coerceIn(1, 255)).apply() }
    val pi = esp.firmware == dev.mibot.runtime.esp.EspWifiClient.MANUAL_PI_FIRMWARE
    val bleStatus = ble.telemetry
    val wifiSelectable = control.mode != "BLE_ONLY" && control.mode != "USB_ONLY"
    // UI only checks whether a healthy control transport is reachable. TAKEOVER, ARM and
    // finite-task exclusivity are decided by the ESP, not by an unrelated history/GATT query.
    // A 500 ms Wi-Fi freshness gate used to flicker while the normal status poll ran.
    // Transport health only. `esp.enabled`/`esp.fault` describe the robot's motor state, and
    // gating the pad on them deadlocks: a robot whose motors are off can only be armed by a
    // press, and the press was refused because the motors were off. TAKEOVER/ARM/DRIVE
    // rejection is the ESP's decision and arrives as a receipt the pane shows.
    //
    // `now` here is the page's 250 ms ticker sample, so it can lag a STATUS that arrived after
    // the tick: `now - receivedAt` is then NEGATIVE. The old `age in 0..2000` treated that as
    // stale and flipped the pad to disabled every other tick (~50% of the time). A press that
    // landed on the disabled half was dropped silently, and one that was live when the pad
    // flipped lost its gesture to the pointerInput key change. Only an upper bound is a
    // freshness test; a not-yet-aged sample is as fresh as it gets.
    // Health is per transport: a Wi-Fi scan can leave the Wi-Fi sample stale for several seconds
    // while BLE keeps reporting, and a fresh BLE link alone must keep the pad open (and vice versa).
    // The OR lives in a pure, unit-tested gate; strict modes still pin the pad to one transport.
    val padGate = ControlPadGate.decide(ControlPadGate.Input(
        mode = control.mode, now = now,
        wifiConnected = esp.connection == "CONNECTED", wifiSession = esp.session,
        wifiReceivedAt = esp.receivedAt,
        bleConnected = ble.connection == "CONNECTED", bleFresh = ble.fresh,
        bleEnabled = bleStatus?.enabled, bleFault = bleStatus?.fault,
        usbConnected = usb.connection == "CONNECTED", usbEnabled = usb.enabled,
        usbFault = usb.fault, usbReceivedAt = usb.receivedAtMs))
    val wifiEligible = padGate.wifi
    val bleEligible = padGate.ble
    val wifiOwned = wifiEligible && esp.motionOwned && esp.owner == "WIFI" &&
        esp.ownerSession == esp.session
    val bleOwned = bleEligible && ble.motionOwned && bleStatus?.source == 1 &&
        bleStatus.ownerSession == bleStatus.session
    val reportedTask by model.currentEspGoal.collectAsStateWithLifecycle()
    val task = reportedTask?.takeIf { it.has("active") }?.optBoolean("active")
    LaunchedEffect(esp.firmware, task, control.mode) {
        if (wifiSelectable && pi && task == false) model.esp.setManualPwmMode(true)
    }
    // Never turn a failed TASKSTATUS read or an old session id into a disabled steering pad.
    // The firmware refuses ARM/DRIVE when a finite task or a live competing lease is active.
    val usbEligible = padGate.usb
    val usbOwned = usbEligible && (usb.owner == "USB" || control.active == "USB")
    val enabled = padGate.enabled
    val reason = when {
        !enabled -> "ESP 控制链路未就绪"
        task == true -> "自动任务运行中 · 手控将由 ESP 判定是否可接管"
        task == null -> "任务状态查询中 · 仍可尝试手控"
        control.foreignOwner -> "已有其他运动会话 · 可尝试接管"
        else -> "按住方向自动接管、ARM"
    }
    val gesture = remember { ManualGestureGate() }
    // UI owns gestures only. The DualLinkController is the sole TAKEOVER/ARM decision maker,
    // so BLE_ONLY and AUTO_BLE cannot ARM different transports from competing call paths.
    val start = { enabled && model.prepareManualMotion() }
    DisposableEffect(model.links) {
        onDispose {
            if (model.links.holdsPress(LOCAL_OWNER)) model.links.endHold("drive closed", LOCAL_OWNER)
            // The gateway is the only motion gateway; the raw client entry is not called from UI.
            model.links.releaseAll("drive closed", dev.mibot.runtime.esp.StopCallerTag.APP_LIFECYCLE_PAUSE)
        }
    }
    val hint = when {
        !enabled -> reason
        control.holding -> if (wifiOwned || bleOwned || usbOwned) "控制中 · 松手即停"
            else "正在申请运动会话：${control.handoff} · ${control.reason}"
        task == true -> reason
        wifiOwned || bleOwned || usbOwned -> "已取得驾驶控制权 · 按住方向即可运动"
        task == null -> "任务状态读取中 · 可直接按住方向尝试接管"
        else -> "按住方向即可自动接管、ARM；松手即停"
    }
    // The firmware latch is authoritative; a refused ARM/DRIVE says ESTOP_LATCHED even before the
    // next /api/status sample carries the estop block. Release never ARM's: the press still has to arm.
    val usbEstop = usb.status?.takeIf { usbStatusFresh }?.optJSONObject("estop")
    val estop = resolveDriveEstop(
        mode = control.mode,
        wifiLatched = esp.estopLatched,
        wifiReason = esp.estopLatchReason,
        bleLatched = ble.estopLatched,
        usbLatched = usbEstop?.let { it.optBoolean("latched", false) },
        usbReason = usbEstop?.optString("reason", "UNKNOWN") ?: "UNKNOWN",
    )
    val estopLatched = estop.latched
    val estopReason = estop.reason
    val showBleReceipt = control.mode != "USB_ONLY" && control.mode != "WIFI_ONLY" &&
        (ble.motionResult.startsWith("TAKEOVER_REJECTED") ||
            ble.motionResult.startsWith("TAKEOVER_INVALID"))
    if (adaptive) {
        // Landscape gives this pane a fixed height (~150 dp under the header and the STOP row).
        // Stacking PWM + mode + hint above the pad consumed that height, so the weighted pad got
        // zero and vanished entirely. Keep the chrome on a narrow right column and let the pad
        // own the whole remaining height on the left, sized to fit rather than clipped.
        Row(Modifier.fillMaxSize().padding(horizontal = 3.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (inputMode == "joystick") {
                    Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                        Joystick(model.links, gesture, enabled, level, start, Modifier.fillMaxSize())
                    }
                } else {
                    DirectionPad(model.links, gesture, enabled, level, start, compact = true,
                        Modifier.fillMaxWidth().weight(1f))
                }
            }
            Column(Modifier.width(150.dp).fillMaxHeight().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                // The hint used to sit above the pad and took a third of the pane, so the pad lost
                // its bottom row to the clip. It says what a press does, so it belongs here in the
                // chrome column where it costs the pad nothing.
                Text(hint, color = muted, style = MaterialTheme.typography.labelSmall)
                if (estopLatched) {
                    Text("ESP 急停锁存：$estopReason · 解除后仍需重新 ARM",
                        color = Color(0xFFB53646), style = MaterialTheme.typography.labelSmall)
                    TextButton(onClick = { model.acknowledgeEmergency() },
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                        modifier = Modifier.height(30.dp)) { Text("解除急停", color = accent) }
                }
                MiBotWheelModePanel(wheelMode, onMask = { model.setWheelMode(it) }, compact = true)
                Text("最大 PWM", color = ink, style = MaterialTheme.typography.labelMedium)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { editing = !editing; pwmInput = level.toString() },
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                        modifier = Modifier.height(30.dp)) { Text("$level / $ceiling ✎", color = accent) }
                    Text("${"%.1f".format(level * 100f / 255f)}%", color = muted,
                        style = MaterialTheme.typography.labelSmall)
                }
                if (degradedWheels) Text("降级模式限速：PWM ≤ $ceiling（固件上报）",
                    color = warn, style = MaterialTheme.typography.labelSmall)
                if (editing) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedTextField(value = pwmInput,
                            onValueChange = { if (it.length <= 3 && it.all(Char::isDigit)) pwmInput = it },
                            label = { Text("PWM 1–$ceiling") }, singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(1f))
                        Button(onClick = {
                            pwmInput.toIntOrNull()?.takeIf { it in 1..ceiling }?.let {
                                speed = it.toFloat(); editing = false
                            }
                        }, contentPadding = PaddingValues(horizontal = 10.dp)) { Text("应用") }
                    }
                }
                Text("操控方式", color = ink, style = MaterialTheme.typography.labelMedium)
                listOf("joystick" to "摇杆", "pad" to "八方向").forEach { (id, title) ->
                    FilterChip(selected = inputMode == id, onClick = {
                        inputMode = id; prefs.edit().putString("input-mode", id).apply()
                    }, label = { Text(title) })
                }
                if (showBleReceipt) {
                    Text("BLE 接管回执：${ble.motionResult}", color = muted, style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    } else {
    Column(Modifier.fillMaxWidth().padding(horizontal = 3.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        MiBotWheelModePanel(wheelMode, onMask = { model.setWheelMode(it) }, compact = true)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("最大 PWM", color = ink, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
            TextButton(onClick = { editing = !editing; pwmInput = level.toString() }) {
                Text("$level / $ceiling  ✎", color = accent)
            }
            Text("${"%.1f".format(level * 100f / 255f)}%", color = muted, style = MaterialTheme.typography.labelSmall)
        }
        if (degradedWheels) Text("降级模式限速：PWM ≤ $ceiling（固件上报）",
            color = warn, style = MaterialTheme.typography.labelSmall)
        if (!compact) {
            Slider(value = speed.coerceIn(1f, ceiling.toFloat()),
                onValueChange = { speed = it.coerceIn(1f, ceiling.toFloat()); pwmInput = speed.toInt().toString() },
                valueRange = 1f..ceiling.toFloat(), steps = if (ceiling > 2) ceiling - 2 else 0,
                modifier = Modifier.semantics { contentDescription = "驾驶 PWM 速度上限，$level / $ceiling" },
                colors = SliderDefaults.colors(thumbColor = accent, activeTrackColor = accent))
        }
        if (editing) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(value = pwmInput,
                    onValueChange = { if (it.length <= 3 && it.all(Char::isDigit)) pwmInput = it },
                    label = { Text("PWM 1–$ceiling") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.weight(1f))
                Button(onClick = {
                    pwmInput.toIntOrNull()?.takeIf { it in 1..ceiling }?.let {
                        speed = it.toFloat(); editing = false
                    }
                }) { Text("应用") }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("操控方式", color = ink, style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1f))
            listOf("joystick" to "摇杆", "pad" to "八方向").forEach { (id, title) ->
                FilterChip(selected = inputMode == id, onClick = {
                    inputMode = id; prefs.edit().putString("input-mode", id).apply()
                }, label = { Text(title) }, modifier = Modifier.padding(start = 5.dp))
            }
        }
        // The hint sits above the pad on purpose: it is the instruction that says a press takes
        // over and ARMs, so it must stay visible when the pane is short — below the pad it was the
        // first line the fixed STOP row covered.
        Text(hint, color = muted, style = MaterialTheme.typography.bodySmall)
        if (estopLatched) {
            Text("ESP 急停锁存：$estopReason · 解除后仍需重新 ARM",
                color = Color(0xFFB53646), style = MaterialTheme.typography.labelSmall)
            TextButton(onClick = { model.acknowledgeEmergency() }) { Text("解除急停", color = accent) }
        }
        if (inputMode == "joystick") {
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                Joystick(model.links, gesture, enabled, level, start)
            }
        } else {
            DirectionPad(model.links, gesture, enabled, level, start, compact, Modifier.fillMaxWidth())
        }
        if (showBleReceipt) {
            Text("BLE 接管回执：${ble.motionResult}", color = muted, style = MaterialTheme.typography.labelSmall)
        }
    }
    }
}

@Composable private fun LinkChip(label:String,state:String,owner:String,ready:Boolean,modifier:Modifier){Surface(modifier,color=card,shape=RoundedCornerShape(14.dp)){Column(Modifier.padding(11.dp)){Text(label,color=muted,style=MaterialTheme.typography.labelSmall);Text(state,color=if(ready)accent else ink,style=MaterialTheme.typography.titleSmall);Text(owner,color=muted,style=MaterialTheme.typography.labelSmall)}}}
private data class Pad(val glyph:String,val name:String,val l:Int,val r:Int)
@Composable private fun DirectionPad(links:DualLinkController,gate:ManualGestureGate,enabled:Boolean,speed:Int,start:()->Boolean,compact:Boolean,modifier:Modifier){val pads=listOf(Pad("↖","左前",speed/2,speed),Pad("↑","前进",speed,speed),Pad("↗","右前",speed,speed/2),Pad("←","左转",-speed,speed),null,Pad("→","右转",speed,-speed),Pad("↙","左后",-speed/2,-speed),Pad("↓","后退",-speed,-speed),Pad("↘","右后",-speed,-speed/2));
    BoxWithConstraints(modifier, contentAlignment=Alignment.Center){
        // A fixed-height pane must shrink the pad to the space it is given; a fixed cell size
        // pushed the bottom row under the STOP row in landscape.
        val ceiling=if(compact)42.dp else 48.dp
        // No 30 dp floor: a pane shorter than the pad must shrink every cell, not overflow and
        // lose the whole bottom row (which hid 后退/左后/右后 in landscape).
        val cell=minOf(ceiling, ((maxHeight-8.dp)/3).coerceAtLeast(22.dp))
        val showName=cell>=38.dp
        Column(verticalArrangement=Arrangement.spacedBy(4.dp),horizontalAlignment=Alignment.CenterHorizontally){
            pads.chunked(3).forEach{row->Row(horizontalArrangement=Arrangement.spacedBy(4.dp)){row.forEach{d->if(d==null)Box(Modifier.size(cell),contentAlignment=Alignment.Center){Text("松手 即停",color=muted,style=MaterialTheme.typography.labelSmall)}else HoldPad(links,gate,d,enabled,start,showName,Modifier.size(cell))}}}
        }
    }
}
@Composable
private fun HoldPad(links: DualLinkController, gate: ManualGestureGate, d: Pad, enabled: Boolean,
                    start: () -> Boolean, showName: Boolean, modifier: Modifier) {
    val current by rememberUpdatedState(start)
    var held by remember { mutableStateOf(false) }
    var started by remember { mutableStateOf(false) }
    val latestPad by rememberUpdatedState(d)
    LaunchedEffect(d.l, d.r, held) { if (held) links.beginHold(MotionIntent.Drive(d.l, d.r), LOCAL_OWNER) }
    fun up() {
        if (held) links.endHold("release", LOCAL_OWNER)
        held = false
        if (started) gate.end()
        started = false
    }
    DisposableEffect(links) { onDispose { up() } }
    Surface(modifier.semantics {
        contentDescription = d.name; if (!enabled) disabled()
    }.pointerInput(enabled, d.name) {
        try {
            detectTapGestures(onPress = {
                started = enabled && gate.begin { current() }
                if (!started) {
                    Log.i("MiBotPad", "PRESS_DROPPED enabled=$enabled"); return@detectTapGestures
                }
                held = links.beginHold(MotionIntent.Drive(latestPad.l, latestPad.r), LOCAL_OWNER)
                if (!held) {
                    Log.i("MiBotPad", "HOLD_REFUSED"); up(); return@detectTapGestures
                }
                try { tryAwaitRelease() } finally { up() }
            })
        } finally {
            // Same cancellation path as the joystick: no onPress release is delivered when the
            // pointer coroutine is cancelled, so the pad must release from its own scope exit.
            up()
        }
    }, color = card, shape = RoundedCornerShape(14.dp)) {
        Column(Modifier.fillMaxSize().border(1.dp, ink.copy(alpha = .06f), RoundedCornerShape(14.dp)),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center) {
            Text(d.glyph, color = accent, style = MaterialTheme.typography.titleLarge)
            if (showName) Text(d.name, color = muted, style = MaterialTheme.typography.labelSmall)
        }
    }
}
@Composable
private fun Joystick(links: DualLinkController, gate: ManualGestureGate, enabled: Boolean, speed: Int,
                     start: () -> Boolean, modifier: Modifier = Modifier.size(176.dp)) {
    val current by rememberUpdatedState(start)
    val latestSpeed by rememberUpdatedState(speed)
    val hold = remember(links, gate) {
        PadHoldSession(
            endHold = { reason -> links.endHold(reason, LOCAL_OWNER) },
            endGate = { gate.end() },
        )
    }
    var pos by remember { mutableStateOf(Offset.Zero) }
    var held by remember { mutableStateOf(false) }
    fun up(reason: String) {
        hold.release(reason)
        held = hold.held
        pos = Offset.Zero
    }
    LaunchedEffect(speed, held) {
        if (held) {
            val (l, r) = JoystickMath.drive(pos.x, -pos.y, latestSpeed)
            links.beginHold(MotionIntent.Drive(l, r), LOCAL_OWNER)
        }
    }
    DisposableEffect(links) { onDispose { up("joystick disposed") } }
    Canvas(modifier.semantics {
        contentDescription = "虚拟摇杆"; if (!enabled) disabled()
    }.pointerInput(enabled) {
        try {
            detectDragGestures(
                onDragStart = {
                    if (!enabled || !hold.beginGate { current() })
                        Log.i("MiBotPad", "JOYSTICK_PRESS_DROPPED enabled=$enabled")
                },
                onDragEnd = { up("joystick release") },
                onDragCancel = { up("joystick cancel") },
            ) { change, _ ->
                if (!hold.gateHeld) return@detectDragGestures
                if (held && !gate.continueWhileOwned(links.holdsPress(LOCAL_OWNER))) {
                    up("joystick ownership lost"); return@detectDragGestures
                }
                if (links.stopLatch?.invoke() == true) {
                    up("joystick stop latch"); return@detectDragGestures
                }
                change.consume()
                val press = JoystickMath.press(change.position.x, change.position.y, size.width.toFloat(), size.height.toFloat())
                pos = Offset(press.x, -press.y)
                if (press.inDeadZone) {
                    if (held) links.endHold("joystick center", LOCAL_OWNER)
                    hold.markHeld(false); held = false
                } else {
                    val (l, r) = JoystickMath.drive(press.x, press.y, latestSpeed)
                    val heldNow = links.beginHold(MotionIntent.Drive(l, r), LOCAL_OWNER)
                    hold.markHeld(heldNow); held = heldNow
                    if (!heldNow) up("joystick refused")
                }
            }
        } finally {
            // Cancelling the pointer-input coroutine (the pad flipping to disabled, the page
            // leaving, or a key change) does not deliver onDragCancel. Without this the hold
            // stayed live, the gesture gate stayed occupied, and a later speed change re-sent
            // motion from the stale position.
            up("joystick gesture cancelled")
        }
    }) {
        val r = size.minDimension / 2f
        drawCircle(ink.copy(alpha = .06f), r)
        drawCircle(accent.copy(alpha = .22f), r * .72f,
            style = androidx.compose.ui.graphics.drawscope.Stroke(width = 2.dp.toPx()))
        drawCircle(ink.copy(alpha = .10f), r * .45f)
        drawCircle(accent, r * .23f, Offset(center.x + pos.x * r * .7f, center.y + pos.y * r * .7f))
    }
}

internal data class DriveEstopView(val latched: Boolean, val reason: String)

internal fun resolveDriveEstop(
    mode: String,
    wifiLatched: Boolean?,
    wifiReason: String,
    bleLatched: Boolean?,
    usbLatched: Boolean?,
    usbReason: String,
): DriveEstopView = when (mode) {
    "USB_ONLY" -> DriveEstopView(
        latched = usbLatched == true,
        reason = usbReason.takeUnless { it.isBlank() || it == "UNKNOWN" } ?: "ESTOP",
    )
    "BLE_ONLY" -> DriveEstopView(
        latched = bleLatched == true,
        reason = "ESTOP",
    )
    "WIFI_ONLY" -> DriveEstopView(
        latched = wifiLatched == true,
        reason = wifiReason.takeUnless { it.isBlank() || it == "UNKNOWN" } ?: "ESTOP",
    )
    else -> DriveEstopView(
        latched = wifiLatched == true || bleLatched == true,
        reason = wifiReason.takeUnless { it.isBlank() || it == "UNKNOWN" } ?: "ESTOP",
    )
}
