package dev.mibot.runtime.esp.gimbal

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * 飞利浦 DLK35102 蓝牙全景云台（广播名 TL-6A_201810000000）。
 *
 * 协议是从 MoisPano v1.1.8 的 `libcorenew.so`
 * (`Java_com_dermandar_dmd_lib_VRkitRotatorManager_sendCommand`, arm64 va=0xb2f4c)
 * 静态反汇编 + 真机实测还原出来的，17 字节定长帧、无校验位：
 *
 * ```
 * 11 01 55 01 | 02 08 | angH angL | dir | ch | 88 88 88 88 | 00 0D | 0A
 * ```
 *
 * - `angH/angL`：uint16 大端角度，`raw = round(deg / 360 * 4096)`，实测 45°/90°/360° 线性吻合
 * - `dir`：`0x01` 逆时针(CCW)、`0x00` 顺时针(CW)；往返测试确认能精确回到原点
 * - `ch`：通道 `0x01..0x04`，实测转速 8.95 / 6.00 / 34.3 / 11.8 °/s
 * - `FFF4` 回包是同格式镜像，`byte[1]=0x10` 表示应答、`byte[10]` 为 `0x01` 启动 / `0x02` 完成
 *   （真机帧 `11 10 11 01 02 08 02 00 01 03 01 88` → `11 10 11 01 02 08 02 00 01 03 02 88`）
 *
 * 设计约束（与 MiBot 现有 BLE 层一致）：
 * - 安全永远由设备自己的动作计时器兜底：转满角度自动停止并上报，不需要应用侧心跳续租
 * - [stop] 是独立指令，实测 149 ms 抢断正在进行的动作
 * - 所有状态回调都投递到主线程，UI 读到的是单线程顺序状态
 * - 连接状态机严格推进，任何一步失败都落到 [State.ERROR] 而不是静默半连接
 *
 * 帧构造、角度折算与回包解析在 [GimbalProtocol]（纯 Kotlin），本类只做 GATT 收发与状态推进，
 * 因此协议本身可以脱离真机在 JVM 单测里复核。
 */
class PhilipsGimbalController(
    context: Context,
    parentScope: CoroutineScope,
    private val onStateChanged: (State) -> Unit = {},
) {

    enum class State { DISCONNECTED, CONNECTING, READY, ROTATING, DONE, ERROR }

    /** 一个可寻址的物理通道及其实测转速（度/秒）。 */
    enum class Channel(val code: Int, val dps: Float, val label: String) {
        /** 最慢，适合精细构图微调。 */
        SLOW(0x01, 8.95f, "慢速通道 1"),
        /** 最慢的俯仰档。 */
        SLOWEST(0x02, 6.00f, "最慢通道 2"),
        /** 最快，实测 22.5° 仅 601 ms。默认档位。 */
        FAST(0x03, 34.3f, "快速通道 3"),
        /** 中速。 */
        MEDIUM(0x04, 11.8f, "中速通道 4");

        companion object {
            fun of(code: Int): Channel = entries.firstOrNull { it.code == code } ?: FAST
        }
    }

    private val app = context.applicationContext
    private val scope = CoroutineScope(
        parentScope.coroutineContext +
            SupervisorJob(parentScope.coroutineContext[Job]) +
            kotlinx.coroutines.Dispatchers.Main.immediate
    )

    private val adapter = (app.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    private val generation = AtomicInteger(0)
    // The GATT objects are written on the connect/disconnect path and read by the (now
    // synchronous) rotate call, which may run on the UI thread or a caller's coroutine.
    @Volatile private var gatt: BluetoothGatt? = null
    @Volatile private var charWrite: BluetoothGattCharacteristic? = null
    @Volatile private var charNotify: BluetoothGattCharacteristic? = null

    /** 超时任务句柄：任何新动作 / 停止 / 断连都必须先清掉它，否则旧定时器会误报。 */
    @Volatile private var timeoutJob: Job? = null

    /** 动作序号与 DONE 去重门（纯逻辑，见 [GimbalActionTracker]）。 */
    private val tracker = GimbalActionTracker()

    /** 本次动作的预期完成时长，兜底定时器在此基础上叠加容差。只在 [scope] 线程上读写。 */
    @Volatile private var expectDoneAfterMs = 0L
    @Volatile private var actionStartedAtMs = 0L

    private fun publish(state: State) {
        // 统一在主线程回调：调用方不必自己做线程切换，也不会收到乱序状态。
        scope.launch { onStateChanged(state) }
    }

    private fun trace(event: String, detail: String = "") {
        Log.i(TAG, "gen=${generation.get()} event=$event $detail")
    }

    private fun hasPermissions(needScan: Boolean): Boolean {
        val required = if (Build.VERSION.SDK_INT >= 31) {
            if (needScan) {
                listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
            } else {
                listOf(Manifest.permission.BLUETOOTH_CONNECT)
            }
        } else if (needScan) {
            listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        } else {
            emptyList()
        }
        return required.all { app.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
    }

    /** 连接指定 MAC。地址必须来自上一次扫描，调用方负责先做权限检查。 */
    fun connect(address: String) {
        scope.launch {
            if (!hasPermissions(needScan = false)) {
                trace("CONNECT_REFUSED", "reason=BLUETOOTH_PERMISSION_REQUIRED")
                publish(State.ERROR)
                return@launch
            }
            if (!BluetoothAdapter.checkBluetoothAddress(address)) {
                trace("CONNECT_REFUSED", "reason=INVALID_ADDRESS")
                publish(State.ERROR)
                return@launch
            }
            val local = adapter
            if (local == null || !local.isEnabled) {
                trace("CONNECT_REFUSED", "reason=BLUETOOTH_DISABLED")
                publish(State.ERROR)
                return@launch
            }

            disconnectInternal()
            val gen = generation.incrementAndGet()
            publish(State.CONNECTING)

            val device = local.getRemoteDevice(address)
            // connectGatt 的 autoConnect=false：只有真正的直连才推进状态机，避免"假连接"。
            gatt = device.connectGatt(app, false, callback(gen), BluetoothDevice.TRANSPORT_LE)
            if (gatt == null) {
                trace("CONNECT_FAILED", "reason=CONNECT_GATT_NULL")
                publish(State.ERROR)
            }
        }
    }

    fun disconnect() {
        scope.launch {
            cancelTimeout()
            disconnectInternal()
            publish(State.DISCONNECTED)
        }
    }

    fun close() {
        cancelTimeout()
        disconnectInternal()
        scope.cancel()
    }

    /**
     * 转动指定角度。
     *
     * 负角度会被折算成正角度并把方向取反，因此 `rotate(-45, clockwise=false)` 等价于
     * `rotate(45, clockwise=true)`；这样调用方传什么符号都不会被截断成 0。
     *
     * @return true 仅表示帧已被 GATT 受理（写入返回成功）。调用方据此才可推进估算角；
     *   false 表示本地拒绝或写入失败，云台没有收到动作。
     */
    fun rotate(deg: Float, clockwise: Boolean, channel: Channel = Channel.FAST): Boolean {
        val turn = GimbalProtocol.normalizeTurn(deg, clockwise)
        if (turn is GimbalProtocol.Turn.Rejected) {
            trace("ROTATE_REFUSED", "reason=${turn.reason} deg=$deg")
            publish(State.ERROR)
            return false
        }
        turn as GimbalProtocol.Turn.Valid
        val g = gatt
        val characteristic = charWrite
        if (g == null || characteristic == null) {
            trace("ROTATE_REFUSED", "reason=NOT_READY")
            publish(State.ERROR)
            return false
        }

        cancelTimeout()
        val seq = tracker.beginAction()
        actionStartedAtMs = SystemClock.elapsedRealtime()
        expectDoneAfterMs = GimbalProtocol.estimateDurationMs(turn.degrees, channel.dps)
        val frame = GimbalProtocol.buildFrame(turn.degrees, turn.clockwise, channel.code)
        trace(
            "ROTATE_TX",
            "seq=$seq deg=${turn.degrees} cw=${turn.clockwise} ch=${channel.code} " +
                "expect=${expectDoneAfterMs}ms frame=${frame.joinToString("") { "%02X".format(it) }}"
        )
        val started = writeFrame(g, characteristic, frame)
        if (!started) {
            trace("ROTATE_FAILED", "reason=WRITE_REJECTED")
            publish(State.ERROR)
            return false
        }
        publish(State.ROTATING)
        armBachelorTimeout()
        return true
    }

    /**
     * 急停。返回时帧已经交给 GATT；真正的"已停止"仍以设备回包为准。
     *
     * 这里刻意保留一个短兜底：如果设备在 [GimbalProtocol.STOP_FALLBACK_MS] 内没回 `0x02`，
     * 仍然报 [State.DONE]，因为停止帧实测 149 ms 生效且设备自身计时器是权威。
     */
    fun stop(): Boolean {
        val g = gatt
        val writeChar = charWrite
        when (val decision = GimbalProtocol.decideStop(g != null, writeChar != null)) {
            is GimbalProtocol.StopDecision.Refused -> {
                trace("STOP_REFUSED", "reason=${decision.reason}")
                publish(State.ERROR)
                return false
            }
            GimbalProtocol.StopDecision.Send -> Unit
        }
        val link = g ?: return false
        val characteristic = writeChar ?: return false
        scope.launch {
            cancelTimeout()
            val seq = tracker.beginAction()
            actionStartedAtMs = SystemClock.elapsedRealtime()
            expectDoneAfterMs = 0L
            trace("STOP_TX", "seq=$seq")
            if (!writeFrame(link, characteristic, GimbalProtocol.stopFrame())) {
                trace("STOP_FAILED", "reason=WRITE_REJECTED")
                cancelTimeout()
                tracker.abortAction()
                publish(State.ERROR)
                return@launch
            }
            // 兜底：仅当设备的 0x02 回包在窗口内没有到达时才用；正常路径由回包触发 DONE，
            // 两条路径都经 [GimbalActionTracker.deliverDone] 去重，因此不会重复推两次。
            armStopFallback(seq)
        }
        return true
    }

    /** 预计动作耗时（毫秒），叠加一次回包余量后给 UI 参考，不参与安全判定。 */
    fun estimateDurationMs(deg: Float, channel: Channel = Channel.FAST): Long =
        GimbalProtocol.estimateDurationMs(deg, channel.dps)

    // ---------------------------------------------------------------- gatt io

    @SuppressLint("MissingPermission")
    private fun writeFrame(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, frame: ByteArray): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= 33) {
                g.writeCharacteristic(
                    characteristic,
                    frame,
                    BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                ) == BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                characteristic.value = frame
                @Suppress("DEPRECATION")
                characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                @Suppress("DEPRECATION")
                g.writeCharacteristic(characteristic)
            }
        } catch (error: Exception) {
            trace("WRITE_EXCEPTION", "reason=${error.message ?: error.javaClass.simpleName}")
            false
        }
    }

    @SuppressLint("MissingPermission")
    private fun enableNotifications(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic): Boolean {
        return try {
            if (!g.setCharacteristicNotification(characteristic, true)) {
                trace("NOTIFY_SETUP_FAILED", "reason=SET_CHARACTERISTIC_NOTIFICATION_FALSE")
                return false
            }
            val descriptor = characteristic.getDescriptor(CCCD) ?: run {
                trace("NOTIFY_SETUP_FAILED", "reason=CCCD_MISSING")
                return false
            }
            if (Build.VERSION.SDK_INT >= 33) {
                g.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) ==
                    BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                @Suppress("DEPRECATION")
                g.writeDescriptor(descriptor)
            }
        } catch (error: Exception) {
            trace("NOTIFY_SETUP_FAILED", "reason=${error.message ?: error.javaClass.simpleName}")
            false
        }
    }

    private fun cancelTimeout() {
        timeoutJob?.cancel()
        timeoutJob = null
    }

    /** 动作完成的兜底定时器：设备没回包时不能假装动作已经完成。 */
    private fun armBachelorTimeout() {
        val gen = generation.get()
        val seq = tracker.actionSequence
        timeoutJob = scope.launch {
            delay(expectDoneAfterMs + GimbalProtocol.TIMEOUT_SLACK_MS)
            if (gen == generation.get() && seq == tracker.actionSequence && !tracker.isDoneDelivered(seq)) {
                trace("DONE_TIMEOUT", "seq=$seq reason=NO_DONE_REPLY")
                // B5e-16: no completion reply means "unconfirmed", not DONE. The device may still be
                // turning or may never have received the frame. Keep the tracker gate open so a late
                // valid 0x02 can still finish this action instead of being discarded.
                publish(State.ERROR)
            }
        }
    }

    /** 停止帧的短兜底：正常由 0x02 回包触发，这里只是保证状态机不停在 ROTATING。 */
    private fun armStopFallback(seq: Int) {
        val gen = generation.get()
        timeoutJob = scope.launch {
            delay(GimbalProtocol.STOP_FALLBACK_MS)
            if (gen == generation.get() && seq == tracker.actionSequence && !tracker.isDoneDelivered(seq)) {
                trace("DONE_FALLBACK", "seq=$seq reason=STOP_REPLY_ABSENT")
                deliverDone(seq)
            }
        }
    }

    /** 完成只投递一次：回包与兜底定时器共用 [GimbalActionTracker] 的门，避免 DONE 双触发。 */
    private fun deliverDone(seq: Int) {
        if (tracker.deliverDone(seq)) publish(State.DONE)
    }

    private val callback: (Int) -> BluetoothGattCallback = { gen ->
        object : BluetoothGattCallback() {

            @SuppressLint("MissingPermission")
            override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
                scope.launch {
                    if (gen != generation.get() || g !== gatt) return@launch
                    when {
                        status == BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_CONNECTED -> {
                            trace("CONNECTED", "status=$status")
                            if (!g.discoverServices()) {
                                trace("DISCOVER_FAILED", "reason=START_REJECTED")
                                publish(State.ERROR)
                            }
                        }
                        newState == BluetoothProfile.STATE_DISCONNECTED -> {
                            trace("DISCONNECTED", "status=$status")
                            cancelTimeout()
                            disconnectInternal()
                            publish(State.DISCONNECTED)
                        }
                        else -> {
                            trace("CONNECT_ERROR", "status=$status state=$newState")
                            cancelTimeout()
                            disconnectInternal()
                            publish(State.ERROR)
                        }
                    }
                }
            }

            @SuppressLint("MissingPermission")
            override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
                scope.launch {
                    if (gen != generation.get() || g !== gatt) return@launch
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        trace("SERVICES_FAILED", "status=$status")
                        publish(State.ERROR)
                        return@launch
                    }
                    val service: BluetoothGattService? = g.getService(SERVICE_UUID)
                    if (service == null) {
                        trace("SERVICES_FAILED", "reason=SERVICE_1910_MISSING")
                        publish(State.ERROR)
                        return@launch
                    }
                    val write = service.getCharacteristic(CHAR_WRITE_UUID)
                    val notify = service.getCharacteristic(CHAR_NOTIFY_UUID)
                    if (write == null || notify == null) {
                        trace("SERVICES_FAILED", "reason=FFF1_OR_FFF4_MISSING")
                        publish(State.ERROR)
                        return@launch
                    }
                    // 写通道必须真的可写；只读特征值一律拒绝，避免"能连不能控"的假 READY。
                    val props = write.properties
                    if (props and BluetoothGattCharacteristic.PROPERTY_WRITE == 0 &&
                        props and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE == 0
                    ) {
                        trace("SERVICES_FAILED", "reason=FFF1_NOT_WRITABLE")
                        publish(State.ERROR)
                        return@launch
                    }
                    charWrite = write
                    charNotify = notify
                    if (!enableNotifications(g, notify)) {
                        publish(State.ERROR)
                    }
                    // READY 的判定在 onDescriptorWrite 确认后推进；这里只是把两张特征值表备好。
                }
            }

            override fun onDescriptorWrite(
                g: BluetoothGatt,
                descriptor: BluetoothGattDescriptor,
                status: Int,
            ) {
                scope.launch {
                    if (gen != generation.get() || g !== gatt) return@launch
                    if (descriptor.uuid != CCCD) return@launch
                    if (status == BluetoothGatt.GATT_SUCCESS) {
                        trace("READY", "notifyEnabled=true")
                        publish(State.READY)
                    } else {
                        trace("NOTIFY_SETUP_FAILED", "status=$status")
                        publish(State.ERROR)
                    }
                }
            }

            override fun onCharacteristicWrite(
                g: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                status: Int,
            ) {
                // Binder thread: hop to the controller's serial thread before touching any state.
                // A failed write used to raise ERROR while the already-armed fallback timer later
                // published DONE over it, so the operator saw success after a failed command.
                scope.launch {
                    if (gen != generation.get() || g !== gatt) return@launch
                    if (characteristic.uuid != CHAR_WRITE_UUID) return@launch
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        trace("WRITE_ACK_FAILED", "status=$status")
                        cancelTimeout()
                        tracker.abortAction()
                        publish(State.ERROR)
                    }
                }
            }

            override fun onCharacteristicChanged(
                g: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray,
            ) {
                // Binder thread: serialise on the same dispatcher as rotate/stop/fallback timers.
                scope.launch {
                    if (gen != generation.get() || g !== gatt) return@launch
                    if (characteristic.uuid != CHAR_NOTIFY_UUID) return@launch
                    handleNotification(value)
                }
            }
        }
    }

    /**
     * 解析 FFF4 回包。真机帧：`11 10 11 01 02 08 AH AL dir ch T1 88 …`，
     * `T1`（第 10 字节）是启动/完成标记（`0x01` 启动、`0x02` 完成）。
     * 字段位置与判定规则见 [GimbalProtocol.parseReply] / [GimbalActionTracker.decide]。
     */
    private fun handleNotification(value: ByteArray) {
        when (val reply = GimbalProtocol.parseReply(value)) {
            is GimbalProtocol.Reply.Ignored -> trace("NOTIFY_IGNORED", "reason=${reply.reason}")
            is GimbalProtocol.Reply.Accepted -> {
                trace(
                    "NOTIFY",
                    "tag=${reply.tag} dir=${reply.direction} hex=${value.joinToString("") { "%02X".format(it) }}"
                )
                val elapsed = SystemClock.elapsedRealtime() - actionStartedAtMs
                when (val decision = tracker.decide(reply.tag, elapsed, expectDoneAfterMs)) {
                    is ReplyDecision.Start -> publish(State.ROTATING)
                    is ReplyDecision.Done -> {
                        trace("NOTIFY_DONE", "seq=${decision.sequence} elapsed=${elapsed}ms deliver=${decision.deliver}")
                        cancelTimeout()
                        if (decision.deliver) publish(State.DONE)
                    }
                    is ReplyDecision.Ignore -> trace("NOTIFY_SKIPPED", "reason=${decision.reason}")
                }
            }
        }
    }

    private fun disconnectInternal() {
        generation.incrementAndGet()
        val previous = gatt
        gatt = null
        charWrite = null
        charNotify = null
        if (previous != null) {
            runCatching { previous.disconnect() }
            runCatching { previous.close() }
        }
    }

    companion object {
        private const val TAG = "MiBotGimbal"

        /**
         * 实测设备：`FC:58:FA:3E:2D:DD`，广播名 `TL-6A_201810000000`，
         * OUI `FC:58:FA`（Shen Zhen Shi Xin Zhong Xin）。
         * 固件身份串：厂商 `JZG_LXJ`、硬件 `SM-1`、固件/软件 `01.1`。
         */
        const val DEFAULT_ADDRESS = "FC:58:FA:3E:2D:DD"

        val SERVICE_UUID: UUID = UUID.fromString("00001910-0000-1000-8000-00805F9B34FB")
        val CHAR_WRITE_UUID: UUID = UUID.fromString("0000FFF1-0000-1000-8000-00805F9B34FB")
        val CHAR_NOTIFY_UUID: UUID = UUID.fromString("0000FFF4-0000-1000-8000-00805F9B34FB")
        private val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805F9B34FB")
    }
}
