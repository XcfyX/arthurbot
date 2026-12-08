package dev.mibot.runtime.esp.ble

import dev.mibot.runtime.esp.NoopStopAttributionSink
import dev.mibot.runtime.esp.StopAttribution
import dev.mibot.runtime.esp.StopAttributionSink
import dev.mibot.runtime.esp.StopCallerTag

import dev.mibot.runtime.esp.DegradedWheels

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.*
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelUuid
import android.os.SystemClock
import android.util.Log
import dev.mibot.core.ble.BleOperationFence
import dev.mibot.core.ble.FiniteGoalCommitFence
import dev.mibot.runtime.esp.EspTaskSubmission
import dev.mibot.runtime.esp.EspNavigationClock
import dev.mibot.runtime.esp.EspTaskSubmissionState
import dev.mibot.core.ble.BleRules
import dev.mibot.core.ble.RetiredSessionRecovery
import dev.mibot.core.ble.WheelMaskFlow
import dev.mibot.core.link.EspLinkProtocol
import dev.mibot.core.link.LinkCloseStopPolicy
import dev.mibot.core.link.LatchClearRules
import dev.mibot.core.link.LatchClearVerdict
import dev.mibot.core.link.LinkSessionFence
import dev.mibot.core.ble.EspBleProtocol
import dev.mibot.core.ble.EspClearStopPolicy
import dev.mibot.core.ble.EspBleOdomNotify
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import dev.mibot.core.ble.BleOperationScheduler
import dev.mibot.core.ble.BleOpLane
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONObject

data class EspBleDevice(val address: String, val name: String, val rssi: Int, val bonded: Boolean)

/**
 * Read-only firmware-authored navigation sample. Times from the ESP use its unsigned millis()
 * clock, never the Android wall clock. conservativeAgeMs includes the entire BLE round trip.
 */
data class EspBleNavigationSample(
    val raw: JSONObject,
    val boot: Long,
    val sampledAtMs: Long,
    val espAtMs: Long,
    val originId: Long?,
    val hostReceivedAtMs: Long,
    val conservativeAgeMs: Long,
)

data class EspBleNotifyStats(
    val received: Long = 0,
    val uniqueSampleTimes: Long = 0,
    val missedSequenceCount: Long = 0,
    val lastSequence: Long? = null,
    val lastReceivedAtMs: Long = 0,
    val lastAgeAtEmitMs: Long? = null,
)

data class EspBleReadMetric(
    val kind: String, val writeReadMs: Long, val pages: Int, val boot: Long?,
    val sampledAtMs: Long?, val espAtMs: Long?, val ageMs: Long?, val originId: Long?,
    val valid: Boolean?, val conservativeAgeMs: Long?, val error: String? = null,
    val pageTimingsMs: List<Long> = emptyList(),
)

/** Firmware-authored rich telemetry, sampled over BLE when the motion ATT lane is idle. */
data class EspBleRichData(
    val boot: Long = 0,
    val receivedAtMs: Long = 0,
    val odometry: JSONObject? = null,
    val power: JSONObject? = null,
    val imu: JSONObject? = null,
    val trajectory: List<JSONObject> = emptyList(),
    val originId: Long? = null,
)
data class EspBleState(
    val connection: String = "DISCONNECTED", val error: String = "", val scanning: Boolean = false,
    val devices: List<EspBleDevice> = emptyList(), val selected: String = "", val bond: String = "UNKNOWN",
    val access: String = "UNVERIFIED", val mtu: Int = 23,
    val telemetry: EspBleProtocol.Status? = null, val receivedAt: Long = 0, val fresh: Boolean = false,
    val stopResult: String = "NOT_SENT", val provisionResult: String = "NOT_SENT",
    /** Session generation of this snapshot; a reconnect starts a new one. */
    val linkGeneration: Long = 0,
    /** Generation in which the last explicit STOP/ESTOP was requested; 0 = none in this session. */
    val stopGeneration: Long = 0,
    /** Generation whose STOP acknowledgement the snapshot carries; 0 = no acknowledgement. */
    val stopAckGeneration: Long = 0,
    /** A requested STOP has no proof in the current session yet; it is replayed after reconnect. */
    val stopOwed: Boolean = false,
    /** Firmware e-stop latch, proven by an E-STOP_LATCHED refusal or a CLEARSTOP reply. */
    val estopLatched: Boolean? = null, val estopClearResult: String = "NOT_SENT",
    /** Batch-1 STATUS read path: latch attribution, never inferred from a refusal alone. */
    val estopReason: String? = null, val latchSeq: Long? = null, val latchSource: String? = null,
    /** The board's own snapshot identity and motion-owner token, from the newest validated STATUS. */
    val boot: Long = 0, val armed: Boolean = false, val owner: String = "UNKNOWN",
    /** Result of the last ARM / DRIVE / WHEEL / SPEED / RELEASE / TAKEOVER on this link. */
    val motionResult: String = "NOT_SENT",
    /** This client holds the ESP motion session only after an acknowledged TAKEOVER. */
    val motionOwned: Boolean = false,
    val motionCapability: String = "UNSUPPORTED",
    val stopReachable: Boolean = false,
    /** Receipt of the last WHEELMASK frame: NOT_SENT, WHEELMASK_ACKNOWLEDGED, WHEELMASK_OK or WHEELMASK_REJECTED:<reason>. */
    val wheelModeResult: String = "NOT_SENT",
)

/** Authenticated BLE diagnostics and bounded manual control; Wi-Fi stays independently connected. */
@SuppressLint("MissingPermission")
class EspBleClient(context: Context, parentScope: CoroutineScope,
    /** WP-C2 attribution sink; no-op by default so a trace failure can never block a STOP. */
    private val stopTrace: StopAttributionSink = NoopStopAttributionSink,
    private val closeWifiSession: suspend () -> Boolean) {
    private val app = context.applicationContext
    private val preferences = app.getSharedPreferences("esp-ble", 0)
    private var restoreSuppressed = false
    /** Start of the active CONNECTING attempt; used to detect a latched, dead connect. */
    @Volatile private var connectingSinceMs = 0L
    private val scope = CoroutineScope(parentScope.coroutineContext + SupervisorJob(parentScope.coroutineContext[Job]) + Dispatchers.Main.immediate)
    private val adapter = (app.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
    private val mutable = MutableStateFlow(EspBleState())
    val state = mutable.asStateFlow()
    @Volatile var readMetricObserver: ((EspBleReadMetric) -> Unit)? = null
    @Volatile var reconnectCount: Long = 0
        private set
    /** Count successfully established follow-up BLE sessions, not unused RECONNECTING states. */
    private var hasConnectedOnce = false
    /** Prevent overlapping asynchronous GATT connection attempts. */
    private val connectInFlight = AtomicBoolean(false)
    /** One TAKEOVER in flight: retries must wait for the actual GATT operation to finish. */
    private val takeoverInFlight = AtomicBoolean(false)
    /** Q38 (#549): one ARM in flight, for the same reason as [takeoverInFlight]. */
    private val armInFlight = AtomicBoolean(false)
    /**
     * Q61-(1) (#549): true once the current session has been used for control (TAKEOVER / STOP).
     * The ESP retires such a session after 1.5 s of idleness, and the next press then pays for a
     * RETIRED_SESSION rejection plus a full SESSION renewal + replay. Renewing during the idle
     * window instead removes both from the press's critical path.
     */
    private var sessionUsedForControl = false
    /** Q61-(2): recent `reply.at - writtenAtMs` observations, see [BleClockOffsetWindow]. */
    private val clockOffsetWindow = BleClockOffsetWindow()
    fun authorizedPeerAddress(): String? = preferences.getString("authorizedPeer", null)
    /** Field-diagnosis switch for the TASKSTATUS missing-reply ladder; off by default (v15 behaviour). */
    fun taskStatusDiagEnabled(): Boolean =
        preferences.getBoolean(BleTaskStatusDiag.PREF_KEY, BleTaskStatusDiag.DEFAULT_ENABLED)
    fun setTaskStatusDiagEnabled(enabled: Boolean) {
        preferences.edit().putBoolean(BleTaskStatusDiag.PREF_KEY, enabled).apply()
    }
    private val mutableRichData = MutableStateFlow(EspBleRichData())
    val richData = mutableRichData.asStateFlow()
    private data class PushedOdom(val frame: EspBleOdomNotify.Frame, val receivedAtMs: Long)
    private val odomLock = Any()
    @Volatile private var pushedOdom: PushedOdom? = null
    @Volatile private var odomNotifySubscribed = false
    @Volatile private var odomNotifySubscribedAt = 0L
    private val mutableNotifyStats = MutableStateFlow(EspBleNotifyStats())
    val odomNotifyStats = mutableNotifyStats.asStateFlow()
    /** Conservative engineering allowance for uncaptured radio/Android delivery delay.
     *  It is not an absolute one-way latency measurement; compare real P95 on hardware.
     */
    private val odomNotifyTransportAllowanceMs = 120L
    private val devices = linkedMapOf<String, BluetoothDevice>()
    private val fence = BleOperationFence()
    /** STOP bumps this before the frame is queued; an upload may commit only on its entry token. */
    private val goalCommitFence = FiniteGoalCommitFence()
    private val scheduler = BleOperationScheduler()
    /** Session generations for queued TASK chunks and for a STOP the old session could not carry. */
    private val stopFence = LinkSessionFence()
    /**
     * Monotonic id of the latest STOP/ESTOP request. The session generation above cannot tell two
     * STOPs in the same session apart, so a late ACK from an older frame must not republish
     * `ACK_ACCEPTED` (or clear the owed stop) for the newer request.
     */
    private var stopRequestGeneration = 0L
    /** Every ESTOP the App asked this link to send; the log line ties it to a caller and a reason. */
    private val estopTxCount = AtomicLong()
    /** What the owed STOP must be: the ordinary STOP or the latching ESTOP the operator asked for. */
    private var stopOwedCommand = "STOP"
    /** Original caller of the owed STOP; reconnect/close replay keeps that attribution. */
    private var stopOwedCallerTag: StopCallerTag? = null
    /** Only prevents BLEPAGE snapshot interleaving. STOP/DRIVE never wait on this mutex. */
    private val snapshotMutex = Mutex()
    private var lastNavigationRequestAtMs = 0L
    private var taskUploadActive = false
    private var scan: ScanCallback? = null
    private var scanJob: Job? = null
    private var bondReceiver: BroadcastReceiver? = null
    private var bondJob: Job? = null
    // GATT callbacks arrive on a binder thread. These three are read there by [callback]'s deliver
    // path, which completes the ATT waiter directly so a teardown flush cannot be swallowed by a
    // blocked main looper.
    @Volatile private var gatt: BluetoothGatt? = null
    @Volatile private var generation = 0L
    @Volatile private var pending: CompletableDeferred<ByteArray>? = null
    private var commandAckWaiter: CompletableDeferred<ByteArray>? = null
    @Volatile private var commandAckSequence: Long = 0L
    @Volatile private var session: EspBleProtocol.Session? = null
    private var sequence = 0L
    private var epoch = 1L
    private var statusJob: Job? = null
    private var richDataJob: Job? = null
    private var trajectoryBoot = 0L
    private var trajectoryOrigin = 0L
    private var trajectoryCursor = 0L
    private val trajectoryPoints = LinkedHashMap<Long, JSONObject>()
    private var controlSession = false
    private var holdJob: Job? = null
    /** The target the running renewal loop is holding, so a repeated holdMotion() is a no-op. */
    private var holdTarget: Pair<Int, Int>? = null
    /** Last WHEELMASK value sent; a later STATUS confirms it instead of trusting the request. */
    private var pendingWheelMask: Int? = null
    /** When the ESP last acknowledged a DRIVE for the current press (transport evidence, not state). */
    var lastMotionAckAtMs: Long = 0L
        private set
    private var motionClock: Pair<EspBleProtocol.CommandReply, Long>? = null
    /** Control liveness from matched DRIVE ACKs; receivedAt remains the sensor snapshot timestamp. */
    val controlObservedAtMs: Long get() {
        val clock = motionClock
        return if (holdJob?.isActive == true && mutable.value.motionOwned &&
            clock?.first?.result == "DRIVE" && clock.first.boot == session?.boot &&
            clock.first.session == session?.session && clock.first.epoch == epoch)
            maxOf(mutable.value.receivedAt, clock.second) else mutable.value.receivedAt
    }
    private val cccd = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    private fun trace(event: String, detail: String) {
        Log.i("MiBotBle", "t=${SystemClock.elapsedRealtime()} event=$event gen=$generation $detail")
    }
    private fun traceReply(command: String, bytes: ByteArray) {
        val reply = EspBleProtocol.commandReply(bytes)
        trace("${command}_ACK", reply?.let {
            "boot=${it.boot} session=${it.session} epoch=${it.epoch} seq=${it.sequence} at=${it.at} ok=${it.ok} result=${it.result}"
        } ?: "reply=INVALID")
    }
    private fun uuid(value: String) = UUID.fromString(value)

    /**
     * Read-modify-write the single BLE state flow atomically.
     *
     * Several coroutines (connect, status poll, hold renewal, GATT callbacks) publish into it, so a
     * plain `value = block(value)` loses one writer's fields whenever two overlap. [MutableStateFlow.update]
     * retries the transform on the current value instead of on a stale copy.
     */
    private fun update(block: (EspBleState) -> EspBleState) {
        mutable.update { current ->
            val next = block(current)
            next.copy(fresh = next.connection == "CONNECTED" && EspBleProtocol.fresh(
                maxOf(next.receivedAt, controlObservedAtMs), SystemClock.elapsedRealtime()),
                stopReachable = BleRules.stopReachable(next.connection,
                gatt != null && session != null, permission(), sequence,
                maxOf(epoch, next.telemetry?.epoch ?: 0), scheduler.stopQueued))
        }
    }
    private fun permission(scan: Boolean = false): Boolean {
        val permissions = if (Build.VERSION.SDK_INT >= 31) {
            if (scan) listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
            else listOf(Manifest.permission.BLUETOOTH_CONNECT)
        } else if (scan) listOf(Manifest.permission.ACCESS_FINE_LOCATION) else emptyList()
        return permissions.all { app.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
    }
    fun scan() { scope.launch {
        stopScanInternal()
        if (!permission(true)) { update { it.copy(error = "BLUETOOTH_PERMISSION_REQUIRED") }; return@launch }
        if (adapter?.isEnabled != true) { update { it.copy(error = "BLUETOOTH_DISABLED_OR_UNAVAILABLE") }; return@launch }
        devices.clear(); update { it.copy(devices = emptyList(), scanning = true, error = "") }
        val callback = object : ScanCallback() {
            override fun onScanResult(type: Int, result: ScanResult) { val owner = this; scope.launch {
                if (scan !== owner) return@launch
                if (!permission(true)) { stopScanInternal(); update { it.copy(error = "BLUETOOTH_PERMISSION_REQUIRED") }; return@launch }
                if (result.scanRecord?.serviceUuids?.contains(ParcelUuid(uuid(EspBleProtocol.SERVICE))) != true) return@launch
                val device = result.device
                if (devices.size >= 16 && device.address !in devices) return@launch
                devices[device.address] = device
                val entry = EspBleDevice(device.address, result.scanRecord?.deviceName?.take(40) ?: "MiBot BLE", result.rssi,
                    device.bondState == BluetoothDevice.BOND_BONDED)
                update { it.copy(devices = (it.devices.filterNot { d -> d.address == entry.address } + entry).sortedByDescending { d -> d.rssi }) }
            } }
            override fun onScanFailed(code: Int) { scope.launch {
                stopScanInternal(); update { it.copy(error = "SCAN_FAILED_$code") }
            } }
        }
        scan = callback
        runCatching { adapter.bluetoothLeScanner.startScan(listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(uuid(EspBleProtocol.SERVICE))).build()),
            ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), callback) }
            .onFailure { stopScanInternal(); update { it.copy(error = "SCAN_START_FAILED") } }
        scanJob = scope.launch { delay(10_000); stopScanInternal() }
    } }
    fun stopScan() { scope.launch { stopScanInternal() } }
    private fun stopScanInternal() {
        scanJob?.cancel(); scanJob = null
        scan?.let { runCatching { adapter?.bluetoothLeScanner?.stopScan(it) } }; scan = null
        update { it.copy(scanning = false) }
    }
    fun select(address: String) { scope.launch {
        if (!permission()) { update { it.copy(error = "BLUETOOTH_PERMISSION_REQUIRED") }; return@launch }
        if (address !in devices) { update { it.copy(error = "SELECT_DISCOVERED_DEVICE") }; return@launch }
        disconnectInternal()
        clearBondReceiver(); bondJob?.cancel()
        val device = devices.getValue(address)
        update { it.copy(selected = address, bond = if (device.bondState == BluetoothDevice.BOND_BONDED) "BONDED" else "NOT_BONDED", error = "") }
    } }
    /** Android's system pairing dialog owns passkey entry; no passkey is captured or stored here. */
    fun pairSelected() { scope.launch {
        if (!permission()) { update { it.copy(error = "BLUETOOTH_PERMISSION_REQUIRED") }; return@launch }
        val device = devices[mutable.value.selected] ?: return@launch
        if (device.bondState == BluetoothDevice.BOND_BONDED) { update { it.copy(bond = "BONDED", error = "") }; return@launch }
        if (bondJob?.isActive == true) return@launch
        bondJob = scope.launch {
            val result = CompletableDeferred<Int>()
            val receiver = object : BroadcastReceiver() {
                @Suppress("DEPRECATION")
                override fun onReceive(context: Context, intent: Intent) {
                    val changed = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return
                    if (changed.address != device.address) return
                    val bond = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.BOND_NONE)
                    if (bond != BluetoothDevice.BOND_BONDING) result.complete(bond)
                }
            }
            bondReceiver = receiver
            try {
                if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(receiver, IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED), Context.RECEIVER_EXPORTED)
                else app.registerReceiver(receiver, IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED))
                update { it.copy(bond = "PAIRING", error = "") }
                check(device.createBond())
                val bonded = withTimeout(60_000) { result.await() } == BluetoothDevice.BOND_BONDED && device.bondState == BluetoothDevice.BOND_BONDED
                update { it.copy(bond = if (bonded) "BONDED" else "NOT_BONDED", error = if (bonded) "" else "PAIRING_REJECTED") }
            } catch (error: CancellationException) {
                if (error is TimeoutCancellationException) update { it.copy(bond = "UNKNOWN", error = "PAIRING_TIMEOUT") }
            } catch (_: Exception) { update { it.copy(bond = "UNKNOWN", error = "PAIRING_FAILED") } }
            finally { if (bondReceiver === receiver) clearBondReceiver() }
        }
    } }
    private fun clearBondReceiver() { bondReceiver?.let { runCatching { app.unregisterReceiver(it) } }; bondReceiver = null }

    /** True when a previously authorised peer exists. Independent of the Wi-Fi link's state (D041). */
    fun restoreAuthorized(): Boolean {
        val address = preferences.getString("authorizedPeer", "").orEmpty()
        return BluetoothAdapter.checkBluetoothAddress(address) && permission() && adapter?.isEnabled == true
    }

    /** True after a deliberate disconnect: automatic restore is suppressed for BLE only. */
    fun restoreIsSuppressed(): Boolean = restoreSuppressed

    /** Only a previously successful user-selected protected link may be restored; never ARM. */
    fun restoreAuthorizedConnection(): Boolean {
        if (restoreSuppressed) {
            android.util.Log.i("MiBotRestore", "restore: suppressed")
            return false
        }
        val current = mutable.value.connection
        if (current == "CONNECTED") return true
        if (current == "CONNECTING") {
            // A lost connection callback used to leave CONNECTING latched forever, so every later
            // restore returned true without touching the link and only killing the process helped.
            // A live attempt always finishes inside its own operation timeouts; anything older than
            // that budget is a dead attempt and must be rebuilt from a fresh GATT.
            val since = connectingSinceMs
            if (connectInFlight.get() && since == 0L) return true // Still queued, no GATT clock yet.
            if (since != 0L && SystemClock.elapsedRealtime() - since < CONNECTING_STALE_MS) return true
            trace("CONNECT_STALE_RESET", "stuckMs=${if (since == 0L) -1 else SystemClock.elapsedRealtime() - since}")
            disconnectInternal()
        }
        val address = preferences.getString("authorizedPeer", "").orEmpty()
        if (!BluetoothAdapter.checkBluetoothAddress(address) || !permission() || adapter?.isEnabled != true) {
            android.util.Log.i("MiBotRestore", "restore: precheck addr=$address permission=${permission()} enabled=${adapter?.isEnabled}")
            return false
        }
        val device = adapter.getRemoteDevice(address)
        // The saved peer address is the authorization (it is written only after a fully
        // authenticated connect). The bond record is not: HyperOS drops it seconds after pairing,
        // and refusing to restore in that state left the link permanently down.
        if (device.bondState != BluetoothDevice.BOND_BONDED)
            android.util.Log.i("MiBotRestore", "restore: bond=${device.bondState} (pairing deferred to GATT)")
        devices[address] = device
        update { it.copy(selected = address,
            bond = if (device.bondState == BluetoothDevice.BOND_BONDED) "BONDED" else "NOT_BONDED") }
        android.util.Log.i("MiBotRestore", "restore: submitting connect to $address")
        connectSelected()
        return true
    }

    fun connectSelected(addressOverride: String? = null) {
        val state = mutable.value
        // Do not close a healthy GATT because the UI or restore caller repeated Connect.
        if (state.connection == "CONNECTED" && state.fresh &&
            (addressOverride == null || addressOverride == state.selected)) {
            trace("CONNECT_REUSED", "reason=already_fresh")
            return
        }
        // Reserve before the async block starts: even pending requests are single-flight.
        if (!connectInFlight.compareAndSet(false, true)) {
            trace("CONNECT_COALESCED", "state=${state.connection}")
            return
        }
        submit(connectionAttempt = true, onDone = { connectInFlight.set(false) }) {
        restoreSuppressed = false
        disconnectInternal()
        check(permission()) { "BLUETOOTH_PERMISSION_REQUIRED" }
        val address = addressOverride ?: mutable.value.selected
        val device = devices[address] ?: adapter?.getRemoteDevice(address)?.also { devices[address] = it }
            ?: error("SELECT_DISCOVERED_DEVICE")
        update { it.copy(selected = device.address) }
        // No pre-existing system bond is required any more.
        // On HyperOS the phone drops a freshly created bond about 2.3 s after its own post-bond
        // service discovery finishes (BONDED -> BTA_DM_API_DISCOVER_EVT -> BTA_DM_DISC_CLOSE_TOUT_EVT
        // -> BOND_STATE_NONE), so requiring BOND_BONDED here dead-ended every connect even though
        // pairing had succeeded. The real gate is on the ESP: COMMAND/RESPONSE/STATUS are
        // READ_ENC|READ_AUTHEN|WRITE_ENC and the firmware only serves a peer that is encrypted,
        // authenticated and bonded (securePeer()). The link is therefore refused if pairing did not
        // actually happen; the phone-side bond record is bookkeeping, not authorization.
        trace("BOND_GATE_SKIPPED", "bondState=${device.bondState}")
        check(withTimeout(EspBleProtocol.OPERATION_MS) { closeWifiSession() }) { "WIFI_SESSION_NOT_CLOSED" }
        stopScanInternal()
        // Some Android BLE stacks occasionally never return onServicesDiscovered immediately
        // after MTU negotiation (observed on Mi 9 after an APK replacement). Do not retry
        // discovery on a stale GATT: close it and make at most one fresh connection attempt.
        for (attempt in 1..2) {
            generation = fence.reset()
            val gen = generation
            update { it.copy(connection = "CONNECTING", error = "",
                bond = if (device.bondState == BluetoothDevice.BOND_BONDED) "BONDED" else "NOT_BONDED",
                stopResult = if (stopFence.owesStop()) "UNCONFIRMED_OWED" else "NOT_SENT",
                provisionResult = "NOT_SENT") }
            connectingSinceMs = SystemClock.elapsedRealtime()
            var discoveryStarted = false
            try {
                operation("CONNECT") {
                    gatt = device.connectGatt(app, false, callback(gen), BluetoothDevice.TRANSPORT_LE)
                    gatt != null
                }
                // Serial ATT at the balanced interval can consume the entire motion lease before its ACK.
                // Requesting BALANCED at rest was measured to change nothing (the ESP keeps reporting
                // bleIntervalUnits=[12,0], i.e. 15 ms), so the Wi-Fi side is relieved by lowering its
                // own polling cadence in EspWifiClient instead of touching the motion-grade interval.
                trace("CONNECTION_PRIORITY", "highRequested=${requireGatt().requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)}")
                operation("MTU") { requireGatt().requestMtu(517) }
                check(mutable.value.mtu >= 247) { "MTU_247_REQUIRED" }
                // Allow the controller to settle before starting a new ATT procedure.
                delay(300L)
                discoveryStarted = true
                operation("SERVICES") { requireGatt().discoverServices() }
                break
            } catch (error: Exception) {
                // Cancellation, failed pairing or MTU negotiation are not discovery failures.
                if (!discoveryStarted || attempt == 2 || error is SecurityException ||
                    (error is CancellationException && error !is TimeoutCancellationException)) throw error
                trace("SERVICES_RETRY", "attempt=$attempt reason=${error.javaClass.simpleName}")
                disconnectInternal() // invalidate callback generation and close old GATT
                delay(750L)
            }
        }
        // The successful attempt owns the live GATT; its generation is the current one.
        val gen = generation
        val service = requireGatt().getService(uuid(EspBleProtocol.SERVICE)) ?: error("SERVICE_UNSUPPORTED")
        check((service.getCharacteristic(uuid(EspBleProtocol.COMMAND))?.properties?.and(BluetoothGattCharacteristic.PROPERTY_WRITE) ?: 0) != 0) { "COMMAND_UNSUPPORTED" }
        characteristic(EspBleProtocol.PROVISION); characteristic(EspBleProtocol.STATUS)
        // Android bonds lazily: touching a characteristic that requires encryption/authentication
        // makes the controller answer INSUFFICIENT_AUTHENTICATION, and the stack then starts its own
        // LE pairing (SMP). Do that here, outside the 8 s ATT budget, instead of asking the user to
        // pair on a separate screen and then discovering the bond is already gone.
        ensureLinkAuthenticated(device)
        // Refuse to continue into the protected CCCD/SESSION exchanges without a live bond, so the
        // failure reads as "pairing did not happen" instead of an opaque GATT_STATUS_5.
        check(device.bondState == BluetoothDevice.BOND_BONDED) { "PAIRING_REQUIRED" }
        val response = characteristic(EspBleProtocol.RESPONSE)
        val descriptor = response.getDescriptor(cccd) ?: error("RESPONSE_CCCD_UNSUPPORTED")
        check(requireGatt().setCharacteristicNotification(response, true)) { "NOTIFY_SETUP_FAILED" }
        operation("DESCRIPTOR:$cccd") { writeDescriptor(descriptor) }
        write(EspBleProtocol.COMMAND, "SESSION".toByteArray())
        session = EspBleProtocol.session(read(EspBleProtocol.RESPONSE)) ?: error("SESSION_OR_AUTH_REJECTED")
        sequence = 0; epoch = 1
        readStatus()
        // RESPONSE CCCD was already subscribed above for W1 ACK. New firmware
        // advertises multiplexed ODOM on that same characteristic in SESSION.
        // Old firmware has no navNotify capability and keeps plain BLEPAGE.
        odomNotifySubscribed = session?.navNotify == true
        if (odomNotifySubscribed) {
            odomNotifySubscribedAt = SystemClock.elapsedRealtime()
            trace("ODOM_NOTIFY_SUBSCRIBED", "channel=RESPONSE mtu=${mutable.value.mtu}")
        } else {
            trace("ODOM_NOTIFY_FALLBACK", "reason=NO_SESSION_CAPABILITY")
        }
        // GATT authentication is read-only. Never auto-HELLO/claim motion ownership on connect:
        // the Wi-Fi link may be connected at the same time. DualLinkController alone chooses
        // the transport and sends TAKEOVER after a live human gesture.
        controlSession = false
        update { it.copy(motionOwned = false, error = "") }
        trace("LINK_AUTHENTICATED_NO_OWNER",
            "boot=${session?.boot} observedSource=${mutable.value.telemetry?.source}")
        connectingSinceMs = 0L
        if (hasConnectedOnce) reconnectCount++ else hasConnectedOnce = true
        // B4b-11: a reconnect is a new session generation. An owed STOP survives it; no receipt
        // from the previous session does, and no chunk queued under it may continue.
        val sessionGen = stopFence.open()
        update { it.copy(connection = "CONNECTED", access = "PROTECTED_GATT_READ_SUCCEEDED",
            motionCapability = "MANUAL_AND_FINITE_GOAL",
            linkGeneration = sessionGen, stopGeneration = 0, stopAckGeneration = 0,
            stopOwed = stopFence.owesStop(),
            stopResult = if (stopFence.owesStop()) "UNCONFIRMED_OWED" else it.stopResult) }
        if (stopFence.owesStop()) stopWith(if (stopOwedCommand == "ESTOP") "ESTOP" else "STOP", owedStopTag())
        preferences.edit().putString("authorizedPeer", device.address).apply()
        richDataJob?.cancel()
        richDataJob = scope.launch {
            while (isActive && gen == generation) {
                delay(3_500L)
                if (SystemClock.elapsedRealtime() - lastNavigationRequestAtMs in 0..1_500L) continue
                if (mutable.value.connection != "CONNECTED" || diagnosticBlockedByPress() ||
                    scheduler.stopQueued) continue
                val boot = session?.boot ?: continue
                // Q77 (#549): re-check before every step. A press can start between two snapshot
                // reads, and each one costs the same ATT slot the TAKEOVER→ARM→DRIVE chain needs.
                if (diagnosticBlockedByPress()) continue
                val odom = readBleSnapshot("ODOM")
                if (SystemClock.elapsedRealtime() - lastNavigationRequestAtMs in 0..1_500L) continue
                if (diagnosticBlockedByPress()) continue
                val power = readBleSnapshot("POWER")
                if (SystemClock.elapsedRealtime() - lastNavigationRequestAtMs in 0..1_500L) continue
                if (diagnosticBlockedByPress()) continue
                val imu = readBleSnapshot("IMU")
                if (SystemClock.elapsedRealtime() - lastNavigationRequestAtMs in 0..1_500L) continue
                if (diagnosticBlockedByPress()) continue
                refreshBleTrajectory(boot)
                if (gen == generation && session?.boot == boot && mutable.value.connection == "CONNECTED" &&
                    (odom != null || power != null || imu != null || trajectoryPoints.isNotEmpty())) {
                    mutableRichData.value = EspBleRichData(
                        boot = boot, receivedAtMs = SystemClock.elapsedRealtime(),
                        odometry = odom, power = power, imu = imu,
                        trajectory = trajectoryPoints.values.toList(),
                        originId = trajectoryOrigin.takeIf { it > 0L })
                }
            }
        }
        statusJob = scope.launch {
            var lastStatusRan = true
            while (isActive && gen == generation) {
                // ATT reply/status reads consume part of the firmware's1500ms idle window.
                // A diagnostic bystander leaves airtime to the Wi-Fi owner; it has no owner lease.
                // Ownership lands before holdJob starts: TAKEOVER -> ARM -> first DRIVE all have to
                // share the slot with the diagnostic poll. Counting only holdJob let a 600 ms STATUS
                // read slip into that window and push the first DRIVE past the press's first second.
                val motionHolding = holdJob?.isActive == true || mutable.value.motionOwned
                val navigationActive = !motionHolding &&
                    SystemClock.elapsedRealtime() - lastNavigationRequestAtMs in 0..1_500L
                // During a 200 ms DRIVE lease, avoid a 250 ms stream of
                // HEARTBEAT+STATUS ATT transactions competing with every renewal.
                // A read-only status still refreshes the authoritative ARM/STOP clock.
                //
                // After a successful read the loop keeps polling at the idle cadence, not tighter:
                // an ATT transaction occupies the shared 2.4 GHz radio for 70-220 ms, and the ESP's
                // Wi-Fi replies queue behind it. A 100 ms follow-up pushed the status job to ~270 ms
                // and starved the parallel Wi-Fi link into ESP_LINK_HOLD / INVALID_ESP_REPLY loops.
                // Waiting for the slot already removes the dropped-tick stalls, so the cadence can
                // stay at the pre-existing idle rate.
                // During a live press the DRIVE renewal owns the ATT slot: a STATUS read that wins the
                // race costs the press a whole lease (250 ms) plus a retry, which the operator feels as
                // "moved once then stopped". Drop the diagnostic cadence to 1.5 s while held so the
                // renewal keeps the slot it needs.
                // Cadence, in the order the branches actually matter (ruling #548 Q5):
                //   1. a failed read retries short - it never got the slot, so waiting a full cycle
                //      only delays the next attempt and leaves receivedAt ageing;
                //   2. a live press sits at 750 ms, NOT the 1.5 s this job briefly used: 1.5 s plus
                //      one uncontested ATT round trip lands on top of TELEMETRY_FRESH_MS = 2 s, and a
                //      single missed slot then trips bleFresh=false and HOLD_NO_TELEMETRY_CLOCK;
                //   3. otherwise the pre-existing 600 ms idle cadence, which is already the rate that
                //      kept STA telemetry alive without starving the parallel Wi-Fi link.
                delay(if (!lastStatusRan) 100L
                    else if (motionHolding || navigationActive) 750L
                    else 600L)
                update { it.copy(fresh = EspBleProtocol.fresh(it.receivedAt, SystemClock.elapsedRealtime())) }
                // A STATUS read plus the following DRIVE can exhaust the short lease.
                // Matched DRIVE ACKs provide control liveness during a hold; sensors keep their timestamps.
                if (!scheduler.stopQueued && !taskUploadActive) {
                    // Q5: a normal telemetry read never takes the slot from a queued DRIVE frame.
                    // Once this job's own sample is about to fall out of TELEMETRY_FRESH_MS = 2 s it
                    // declares itself urgent and is allowed to cut in once, so the poll cannot age out
                    // while a press keeps the control lane busy.
val sampleAgeMs = SystemClock.elapsedRealtime() - mutable.value.receivedAt
                val urgent = mutable.value.receivedAt <= 0L || sampleAgeMs >= 1_200L
                // Q61-(2)-B (#549): the build-up window (TAKEOVER granted, hold loop not yet
                // started) is where a 45 ms STATUS read used to slip in 179 ms after the previous
                // one and push the first DRIVE 4 ms past its deadline. Yield the slot there unless
                // the sample is genuinely about to age out.
                val pressSetupActive = takeoverInFlight.get() || armInFlight.get() ||
                    (mutable.value.motionOwned && holdJob?.isActive != true)
                // Q78 (#549): 900 ms was longer than the 750 ms press cadence itself, so waking up
                // from `delay(750)` always found the sample "still fresh", skipped the read, and
                // slept another full 750 ms. The BLE STATUS interval then doubled to ~1500+ ms and
                // tripped the 1800 ms acceptance line. 500 ms is below the cadence, so a wake-up
                // after a completed read always reads; the worst case stays
                // 499 + 750 + ATT(~150) ≈ 1400 ms, still well under 1800.
                val pressSampleFresh =
                    holdJob?.isActive == true && mutable.value.receivedAt > 0L && sampleAgeMs < 500L
                lastStatusRan = when {
                    pressSetupActive && !urgent -> true
                    pressSampleFresh -> true
                    else -> execute(waitForSlot = true, lane = BleOpLane.TELEMETRY,
                        urgentTelemetry = urgent) {
                        if (holdJob?.isActive != true && !mutable.value.motionOwned) heartbeat()
                        if (!scheduler.stopQueued) readStatus()
                        // Q61-(1): the idle window is the only place a retired session can be
                        // replaced without the next press paying for it.
                        if (!scheduler.stopQueued) proactiveRenewSessionIfRetired()
                    }
                }
                } else {
                    lastStatusRan = true
                }
            }
        }
        }
    }

    /**
     * Bring the LE link to encrypted+authenticated without depending on a bond that already exists.
     *
     * A protected STATUS read is answered with INSUFFICIENT_AUTHENTICATION while the link is
     * unsecured; the refusal itself is the trigger Android uses to run pairing (SMP), so it is
     * expected and swallowed. The passkey dialog is a human step, so the wait has its own budget -
     * running it inside the 8 s ATT budget turned a slow operator into OPERATION_TIMEOUT.
     *
     * If the user cancels, the protected CCCD write that follows fails with GATT_STATUS_5 and the
     * connect is reported as such; nothing is faked and no command reaches the ESP unencrypted.
     */
    private suspend fun ensureLinkAuthenticated(device: BluetoothDevice) {
        if (device.bondState == BluetoothDevice.BOND_BONDED) {
            update { it.copy(bond = "BONDED") }
            return
        }
        val result = CompletableDeferred<Int>()
        val receiver = object : BroadcastReceiver() {
            @Suppress("DEPRECATION")
            override fun onReceive(context: Context, intent: Intent) {
                val changed = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return
                if (changed.address != device.address) return
                val bond = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.BOND_NONE)
                if (bond != BluetoothDevice.BOND_BONDING && !result.isCompleted) result.complete(bond)
            }
        }
        try {
            if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(receiver,
                IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED), Context.RECEIVER_EXPORTED)
            else app.registerReceiver(receiver, IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED))
            update { it.copy(bond = "PAIRING") }
            trace("PAIR_TRIGGER", "bondState=${device.bondState} via=GATT_PROTECTED_READ")
            // Fire-and-forget: the ATT response is irrelevant, what matters is that the stack sees
            // a read on an encrypted/authenticated characteristic and starts SMP itself. Taking the
            // operation fence here would let a stack that keeps the request pending expire it after
            // 8 s and close the GATT under the pairing dialog.
            val triggerAtMs = SystemClock.elapsedRealtime()
            val sent = runCatching { requireGatt().readCharacteristic(characteristic(EspBleProtocol.STATUS)) }
            trace("PAIR_TRIGGER_SENT", "accepted=${sent.getOrDefault(false)}")
            // A stack that never starts pairing gets one explicit request so the operator still sees
            // the dialog. It is withheld while the system is already BONDING: a second createBond()
            // there starts a competing round and aborts the one the operator is answering.
            var outcome = withTimeoutOrNull(PAIR_TRIGGER_GRACE_MS) { result.await() }
            val sinceTriggerMs = SystemClock.elapsedRealtime() - triggerAtMs
            if (outcome == null &&
                BlePairingPolicy.mayRequestExplicitBond(device.bondState, sinceTriggerMs, PAIR_TRIGGER_GRACE_MS)) {
                trace("PAIR_TRIGGER_FALLBACK",
                    "createBond=${runCatching { device.createBond() }.getOrDefault(false)} sinceTriggerMs=$sinceTriggerMs")
            } else if (outcome == null) {
                trace("PAIR_TRIGGER_FALLBACK_SKIPPED",
                    "bondState=${device.bondState} sinceTriggerMs=$sinceTriggerMs")
            }
            outcome = outcome ?: withTimeoutOrNull(PAIRING_WAIT_MS) { result.await() } ?: device.bondState
            val bonded = outcome == BluetoothDevice.BOND_BONDED &&
                device.bondState == BluetoothDevice.BOND_BONDED
            trace("PAIR_RESULT", "broadcast=$outcome bondState=${device.bondState} bonded=$bonded")
            update { it.copy(bond = if (bonded) "BONDED" else "NOT_BONDED") }
        } finally { runCatching { app.unregisterReceiver(receiver) } }
    }

    /**
     * Read the actual ESP odometry sample immediately, independently of the 3.5s UI poll.
     * Use short read budgets while navigating; null means pause/reobserve, NOT zero motion.
     */
    suspend fun readNavigationOdometry(maxAgeMs: Long = 500L): EspBleNavigationSample? {
        if (maxAgeMs !in 1L..5_000L || mutable.value.connection != "CONNECTED" ||
            scheduler.stopQueued || taskUploadActive || holdJob?.isActive == true) return null
        val now = SystemClock.elapsedRealtime()
        lastNavigationRequestAtMs = now
        if (odomNotifySubscribed) {
            val pushed = pushedOdom
            if (pushed != null && session?.boot == pushed.frame.boot) {
                val sinceReceived = now - pushed.receivedAtMs
                if (sinceReceived in 0..1_000L) {
                    // A recent invalid/old ESP sample is not replaced by an old BLEPAGE result.
                    if (!pushed.frame.valid) return null
                    val age = pushed.frame.sourceAgeAtEmitMs + sinceReceived + odomNotifyTransportAllowanceMs
                    if (age > maxAgeMs) return null
                    val frame = pushed.frame
                    val raw = JSONObject().put("ok", true).put("result", "ODOMETRY")
                        .put("source", "BLE_NOTIFY").put("boot", frame.boot)
                        .put("originId", frame.originId).put("seq", frame.sequence)
                        .put("sampledAtMs", frame.sampledAtMs).put("at", frame.emittedAtMs)
                        .put("ageMs", frame.sourceAgeAtEmitMs).put("valid", true)
                        .put("xMm", frame.xMm.toDouble()).put("yMm", frame.yMm.toDouble())
                        .put("headingDeg", frame.headingDeg.toDouble()).put("imuUsed", frame.imuUsed)
                    return EspBleNavigationSample(raw, frame.boot, frame.sampledAtMs,
                        frame.emittedAtMs, frame.originId, now, age)
                }
            }
            // A claim of navNotify capability is not evidence that packets arrive.
            // Restore the original unthrottled BLEPAGE path if the stream stays silent,
            // rather than degrading a working 4.9Hz fallback to one read / 2 seconds.
            if (now - odomNotifySubscribedAt in 0..1_500L) return null
            val silenceMs = pushed?.let { now - it.receivedAtMs } ?: Long.MAX_VALUE
            if (silenceMs <= 1_500L) return null
            odomNotifySubscribed = false
            pushedOdom = null
            trace("ODOM_NOTIFY_FALLBACK", "reason=STREAM_SILENT")

        }
        return readNavigationSample("ODOM", maxAgeMs)
    }

    /**
     * Non-blocking display/Host read of the already received 5 Hz Notify.
     * Unlike readNavigationOdometry this never occupies GATT, so remote viewers
     * cannot delay STOP, DRIVE or vision requests just to render a pose.
     */
    fun latestNotifiedOdometry(maxAgeMs: Long = 750L): EspBleNavigationSample? {
        val observed = pushedOdom ?: return null
        val frame = observed.frame
        val current = mutable.value
        if (!odomNotifySubscribed || current.connection != "CONNECTED" ||
            !current.fresh || !frame.valid || session?.boot != frame.boot ||
            maxAgeMs !in 1L..5_000L) return null
        val now = SystemClock.elapsedRealtime()
        val since = now - observed.receivedAtMs
        if (since !in 0L..1_000L) return null
        val age = frame.sourceAgeAtEmitMs + since + odomNotifyTransportAllowanceMs
        if (age > maxAgeMs) return null
        val raw = JSONObject().put("ok", true).put("result", "ODOMETRY")
            .put("source", "BLE_NOTIFY").put("boot", frame.boot)
            .put("originId", frame.originId).put("seq", frame.sequence)
            .put("sampledAtMs", frame.sampledAtMs).put("at", frame.emittedAtMs)
            .put("ageMs", frame.sourceAgeAtEmitMs).put("valid", true)
            .put("xMm", frame.xMm.toDouble()).put("yMm", frame.yMm.toDouble())
            .put("headingDeg", frame.headingDeg.toDouble()).put("imuUsed", frame.imuUsed)
        return EspBleNavigationSample(raw, frame.boot, frame.sampledAtMs,
            frame.emittedAtMs, frame.originId, now, age)
    }

    /** Same non-invented sample-time contract as odometry, sourced from BLEPAGE IMU. */
    suspend fun readNavigationImu(maxAgeMs: Long = 500L): EspBleNavigationSample? =
        readNavigationSample("IMU", maxAgeMs)

    private suspend fun readNavigationSample(kind: String, maxAgeMs: Long): EspBleNavigationSample? {
        if (maxAgeMs !in 1L..5_000L || mutable.value.connection != "CONNECTED" ||
            scheduler.stopQueued || taskUploadActive || holdJob?.isActive == true) return null
        lastNavigationRequestAtMs = SystemClock.elapsedRealtime()
        val boot = session?.boot ?: return null
        val generationAtStart = generation
        val start = SystemClock.elapsedRealtime()
        var transferStartedAt = start
        val raw = readBleSnapshot(kind, onFirstWrite = { transferStartedAt = SystemClock.elapsedRealtime() }) ?: return null
        val receivedAt = SystemClock.elapsedRealtime()
        if (generationAtStart != generation || session?.boot != boot ||
            mutable.value.connection != "CONNECTED" || scheduler.stopQueued ||
            holdJob?.isActive == true || raw.optLong("boot", -1L) != boot ||
            !raw.optBoolean(if (kind == "ODOM") "valid" else "imuValid", false)) return null

        val sampledAt = raw.optLong("sampledAtMs", -1L)
        val espAt = raw.optLong("at", -1L)
        val age = raw.optLong("ageMs", -1L)
        val conservativeAge = EspNavigationClock.conservativeAgeMs(
            espAt, sampledAt, age, receivedAt - transferStartedAt) ?: return null
        if (conservativeAge > maxAgeMs) return null
        val origin = if (kind == "ODOM") raw.optLong("originId", -1L).takeIf { it > 0 } else null
        if (kind == "ODOM" && origin == null) return null
        return EspBleNavigationSample(raw, boot, sampledAt, espAt, origin, receivedAt, conservativeAge)
    }

    /** One 384/160-character raw-JSON page per GATT transaction; STOP retains priority. */
    private suspend fun readBleSnapshot(kind: String, after: Long = 0L, onFirstWrite: (() -> Unit)? = null): JSONObject? =
        snapshotMutex.withLock { readBleSnapshotPages(kind, after, onFirstWrite) }

    /** Read-only load probe reuses the same bounded snapshot protocol and STOP scheduler. */
    internal suspend fun readDiagnosticSnapshot(kind: String): JSONObject? = readBleSnapshot(kind)

    private suspend fun readBleSnapshotPages(kind: String, after: Long, onFirstWrite: (() -> Unit)?): JSONObject? {
        if (kind !in setOf("ODOM", "POWER", "IMU", "TRAIL") || after !in 0..0xffffffffL) return null
        val readStarted = SystemClock.elapsedRealtime()
        val original = session ?: return null
        var offset = 0
        var total = 0
        var pages = 0
        val pageTimings = mutableListOf<Long>()
        val assembled = StringBuilder(1536)
        repeat(12) {
            if (scheduler.stopQueued || taskUploadActive || holdJob?.isActive == true ||
                mutable.value.connection != "CONNECTED" || session?.boot != original.boot) return null
            var packet: ByteArray? = null
            var completed = false
            val pageStarted = SystemClock.elapsedRealtime()
            for (attempt in 0 until 6) {
                if (completed || scheduler.stopQueued || holdJob?.isActive == true) break
                completed = execute(lane = BleOpLane.DIAGNOSTIC) {
                    val frame = if (kind == "TRAIL") "BLEPAGE TRAIL $offset $after" else "BLEPAGE $kind $offset"
                    if (offset == 0) onFirstWrite?.invoke()
                    write(EspBleProtocol.COMMAND, frame.toByteArray(Charsets.US_ASCII))
                    packet = read(EspBleProtocol.RESPONSE)
                }
                if (!completed) delay(35L)
            }
            if (!completed) {
                runCatching { readMetricObserver?.invoke(EspBleReadMetric(kind, SystemClock.elapsedRealtime()-readStarted,
                    pages, original.boot, null, null, null, null, null, null, mutable.value.error.ifBlank { "GATT_NULL_OR_STOP_PREEMPTED" })) }
                return null
            }
            pageTimings += SystemClock.elapsedRealtime() - pageStarted
            pages++
            val raw = packet?.toString(Charsets.UTF_8) ?: return null
            val fields = raw.split(' ', limit = 6)
            if (fields.size != 6 || fields[0] != "P1" || fields[1] != kind) return null
            val boot = fields[2].toLongOrNull() ?: return null
            val count = fields[3].toIntOrNull() ?: return null
            val returnedOffset = fields[4].toIntOrNull() ?: return null
            val fragment = fields[5]
            if (boot != original.boot || count !in 1..1535 || returnedOffset != offset ||
                (total != 0 && count != total) || fragment.isEmpty() ||
                offset + fragment.length > count) return null
            total = count
            assembled.append(fragment)
            offset += fragment.length
            if (offset == count) {
                val parsed = runCatching { JSONObject(assembled.toString()) }.getOrNull()
                val accepted = parsed?.takeIf { it.optBoolean("ok") && it.optLong("boot") == original.boot }
                val end = SystemClock.elapsedRealtime()
                val kindValid = when (kind) { "ODOM" -> "valid"; "IMU" -> "imuValid"; else -> "valid" }
                runCatching { readMetricObserver?.invoke(EspBleReadMetric(kind, end-readStarted, pages,
                    accepted?.optLong("boot")?.takeIf { it > 0 },
                    accepted?.optLong("sampledAtMs")?.takeIf { it >= 0 },
                    accepted?.optLong("at")?.takeIf { it >= 0 },
                    accepted?.optLong("ageMs")?.takeIf { it >= 0 },
                    accepted?.optLong("originId")?.takeIf { it > 0 },
                    accepted?.optBoolean(kindValid), null, if (accepted == null) "INVALID_OR_BOOT_MISMATCH" else null, pageTimings.toList())) }
                return accepted
            }
        }
        runCatching { readMetricObserver?.invoke(EspBleReadMetric(kind,
            SystemClock.elapsedRealtime()-readStarted, pages, original.boot, null, null, null, null, null, null, "PAGE_LIMIT")) }
        return null
    }


    /** Keep ESP-sequenced history, not client-integrated coordinates, across BLE reconnects. */
    private suspend fun refreshBleTrajectory(boot: Long) {
        if (trajectoryBoot != boot) {
            trajectoryBoot = boot; trajectoryOrigin = 0L; trajectoryCursor = 0L
            trajectoryPoints.clear()
        }
        repeat(4) {
            if (scheduler.stopQueued || holdJob?.isActive == true) return
            val page = readBleSnapshot("TRAIL", trajectoryCursor) ?: return
            val origin = page.optLong("originId", -1L)
            if (origin <= 0L) return
            if (trajectoryOrigin != 0L && trajectoryOrigin != origin) {
                trajectoryOrigin = origin; trajectoryCursor = 0L; trajectoryPoints.clear()
                return@repeat // Re-read this new origin from its first record.
            }
            trajectoryOrigin = origin
            val points = page.optJSONArray("points") ?: return
            for (i in 0 until points.length()) {
                val point = points.optJSONObject(i) ?: continue
                val seq = point.optLong("seq", 0L)
                if (seq <= trajectoryCursor || !point.has("xMm") || !point.has("yMm") ||
                    !point.has("headingDeg")) continue
                trajectoryPoints[seq] = point
            }
            val next = page.optLong("nextAfter", trajectoryCursor)
            if (next < trajectoryCursor) return
            trajectoryCursor = next
            while (trajectoryPoints.size > 128) trajectoryPoints.remove(trajectoryPoints.keys.first())
            if (!page.optBoolean("hasMore", false)) return
        }
    }

    // A staged BLE task is never executed until TASKCOMMIT succeeds on the ESP.
    private suspend fun taskRequest(frame: String): JSONObject? {
        check(frame.length in 1..128 && frame.all { it.code in 32..126 }) { "BAD_TASK_FRAME" }
        val verb = frame.substringBefore(' ')
        trace("TASK_REQUEST_TX", "verb=$verb")
        write(EspBleProtocol.COMMAND, frame.toByteArray(Charsets.UTF_8))
        val reply = if (BleTaskStatusDiag.ladderEnabled(verb, taskStatusDiagEnabled()))
            readTaskStatusResponse() else read(EspBleProtocol.RESPONSE)
        if (reply.size !in 1..512) {
            trace("TASK_REQUEST_INVALID", "verb=$verb reason=REPLY_LENGTH bytes=${reply.size}")
            return null
        }
        val raw = reply.toString(Charsets.UTF_8)
        if (verb == "TASKSTATUS" || verb == "TASKQUERY")
            trace("TASK_REQUEST_RX", "verb=$verb bytes=${reply.size} body=$raw")
        else trace("TASK_REQUEST_RX", "verb=$verb bytes=${reply.size}")
        return try {
            JSONObject(raw)
        } catch (error: Exception) {
            trace("TASK_REQUEST_INVALID", "verb=$verb reason=JSON_PARSE bytes=${reply.size} body=$raw")
            null
        }
    }

    /**
     * Diagnostic-only response read for TASKSTATUS; only reached when [BleTaskStatusDiag.ladderEnabled]
     * says the switch is on (default off - the v15 single-read path runs otherwise).
     *
     * The ESP computes a TASKSTATUS reply inside its GATT write callback and needs no claim or
     * session for it, so a missing reply means either the read request never reached the host
     * task or the reply never left the ESP. A timeout therefore must not tear the link down
     * before that can be told apart: retry the response read, probe STATUS, then retry the
     * response read once more. Only when all three stages fail does the original timeout reach
     * [execute] and close the link. User-visible behaviour is unchanged; this only stretches
     * the window to roughly 8 s + 3 x 3 s and adds log lines.
     */
    private suspend fun readTaskStatusResponse(): ByteArray {
        val firstError = try {
            return operation("READ:${EspBleProtocol.RESPONSE}",
                start = { requireGatt().readCharacteristic(characteristic(EspBleProtocol.RESPONSE)) },
                abandonOnFailure = true)
        } catch (error: Exception) {
            // An outer cancellation (STOP pre-empt or backgrounding) must not start a retry.
            if (!currentCoroutineContext().isActive) throw error
            error
        }
        listOf(
            "RESP_RETRY_1" to EspBleProtocol.RESPONSE,
            "STATUS_PROBE" to EspBleProtocol.STATUS,
            "RESP_RETRY_2" to EspBleProtocol.RESPONSE,
        ).forEach { (label, id) ->
            // A queued STOP must not wait behind the whole ladder; it takes the link at this boundary.
            if (scheduler.stopQueued) return@forEach
            val startedAt = SystemClock.elapsedRealtime()
            var bytes: ByteArray? = null
            try {
                bytes = operation("READ:$id",
                    start = { requireGatt().readCharacteristic(characteristic(id)) },
                    timeoutMs = DIAG_ATTEMPT_MS, abandonOnFailure = true)
            } catch (error: Exception) {
                if (!currentCoroutineContext().isActive) throw error
            }
            val elapsed = SystemClock.elapsedRealtime() - startedAt
            trace(label, "ok=${bytes != null} elapsed=$elapsed bytes=${bytes?.size ?: 0} " +
                "body=${bytes?.toString(Charsets.UTF_8)?.take(80).orEmpty()}")
            // A STATUS frame is not a TASKSTATUS result, so only a RESPONSE read resumes the flow.
            if (bytes != null && id == EspBleProtocol.RESPONSE) return bytes
        }
        trace("RESP_DIAG_EXHAUSTED", "reason=${firstError.javaClass.simpleName} message=${firstError.message}")
        throw firstError
    }

    /**
     * Q5 (#549): true while a press holds any of the three surfaces a TASKSTATUS poll must not
     * disturb — the live hold loop, the ESP-granted motion ownership (set by a validated TAKEOVER
     * reply, before holdJob starts), or a TAKEOVER still in flight.
     */
    /**
     * Q77 (#549): one press-scoped fence for **every** diagnostic lane, not just TASKSTATUS.
     *
     * The build-up window (TAKEOVER granted, hold loop not yet running) used to be unguarded on two
     * levels at once: `richDataJob` only looked at `holdJob?.isActive`, and the scheduler's
     * `motionHoldActive` is set inside the hold coroutine, so neither was armed yet. Three snapshot
     * reads (WRITE:0002 + READ:0003 for ODOM/POWER/IMU) then slipped into the TAKEOVER→ARM and
     * ARM→first-DRIVE gaps: 230 ms in R2 and 199 ms in R3, measured frame by frame.
     *
     * The condition is deliberately the union of "a press is live", "the link still believes it
     * owns motion", and "a takeover/ARM handshake is in flight", because a diagnostic read that
     * wins the ATT slot during any of those costs the press a whole lease plus a retry.
     */
    private fun diagnosticBlockedByPress(): Boolean =
        scheduler.motionHoldActive || mutable.value.motionOwned ||
            takeoverInFlight.get() || armInFlight.get()

    private suspend fun taskQuery(frame: String): JSONObject? {
        val verb = frame.substringBefore(' ')
        if (mutable.value.connection != "CONNECTED") {
            trace("TASK_REQUEST_UNAVAILABLE", "verb=$verb reason=NOT_CONNECTED")
            return null
        }
        // Q5: an idle TASKSTATUS poll is diagnostic work and must never take the ATT slot during a
        // press; a finite-task control frame (TASK START/CANCEL) is control work and may wait.
        // #549: scheduler.motionHoldActive alone only covers a live holdJob. In the TAKEOVER -> ARM
        // -> first DRIVE window motionOwned is already true while holdJob has not started, so the
        // poll slipped through and then spun the 750 ms loop to QUEUE_TIMEOUT.
        val opLane = if (verb == "TASKSTATUS") BleOpLane.DIAGNOSTIC else BleOpLane.CONTROL
        if (opLane == BleOpLane.DIAGNOSTIC && diagnosticBlockedByPress()) {
            trace("TASK_REQUEST_UNAVAILABLE", "verb=$verb reason=MOTION_HOLD_ACTIVE")
            return null
        }
        // Task status and finite-task commands may wait briefly behind one in-flight ATT read. STOP still
        // preempts the waiter, and task chunks remain individually bounded.
        val deadline = SystemClock.elapsedRealtime() + 750L
        var attempts = 0
        while (SystemClock.elapsedRealtime() < deadline) {
            if (scheduler.stopQueued) {
                trace("TASK_REQUEST_UNAVAILABLE", "verb=$verb reason=STOP_QUEUED attempts=$attempts")
                return null
            }
            // #549: re-check every iteration. A press that starts mid-wait must not keep the poll
            // alive until QUEUE_TIMEOUT; it has to yield the slot immediately.
            if (opLane == BleOpLane.DIAGNOSTIC && diagnosticBlockedByPress()) {
                trace("TASK_REQUEST_UNAVAILABLE",
                    "verb=$verb reason=MOTION_HOLD_ACTIVE attempts=$attempts")
                return null
            }
            attempts++
            var payload: JSONObject? = null
            if (execute(waitForSlot = (opLane == BleOpLane.CONTROL), lane = opLane) { payload = taskRequest(frame) }) {
                val value = payload
                if (value == null) {
                    trace("TASK_REQUEST_RESULT", "verb=$verb attempts=$attempts parsed=false")
                    return null
                }
                trace("TASK_REQUEST_RESULT",
                    "verb=$verb attempts=$attempts ok=${value.optBoolean("ok")} boot=${value.optLong("boot")} active=${value.optBoolean("active")}")
                return value
            }
            delay(35L)
        }
        trace("TASK_REQUEST_UNAVAILABLE", "verb=$verb reason=QUEUE_TIMEOUT attempts=$attempts error=${mutable.value.error}")
        return null
    }

    suspend fun readFiniteGoal(): JSONObject? = taskQuery("TASKSTATUS")?.takeIf { it.has("active") }

    suspend fun readFiniteGoalById(id: Int): JSONObject? =
        if (id > 0) taskQuery("TASKQUERY $id")?.takeIf { it.has("found") } else null

    /** Legacy UI text only; navigation must consume [submitFiniteGoal] instead. */
    suspend fun sendFiniteGoal(command: String): String = submitFiniteGoal(command).displayText()

    /** Structured, boot-fenced BLE submission; an uncertain TASKCOMMIT is never replayed. */
    suspend fun submitFiniteGoal(command: String, expectedBoot: Long? = null): EspTaskSubmission {
        val id = EspTaskSubmission.parseId(command)
        fun result(state: EspTaskSubmissionState, reason: String, boot: Long? = expectedBoot) =
            EspTaskSubmission(state, id, boot, "BLE", reason)
        if (id == null || command.length !in 1..384 || command.any { it.code !in 32..126 })
            return result(EspTaskSubmissionState.REJECTED, "INVALID_COMMAND")
        val boot = session?.boot
        if (mutable.value.connection != "CONNECTED" || boot == null || !mutable.value.fresh)
            return result(EspTaskSubmissionState.UNKNOWN, "BLE_UNAVAILABLE", boot)
        if (expectedBoot != null && expectedBoot != boot)
            return result(EspTaskSubmissionState.UNKNOWN, "BOOT_CHANGED", boot)
        if (taskUploadActive || holdJob?.isActive == true)
            return result(EspTaskSubmissionState.REJECTED, "CONTROL_BUSY", boot)
        // Capture the STOP generation once. A STOP issued at any point below invalidates this
        // upload even after BleOperationScheduler's stopQueued flag has already drained.
        val stopToken = goalCommitFence.token()
        // B4b-11: pin the upload to the session that accepted TASKBEGIN. A reconnect keeps the same
        // boot but hands out a new session (and the ESP drops the partial upload), so chunks tagged
        // with the old session must not be written into the new one.
        val uploadGeneration = generation
        val uploadSession = session?.session
        if (!stopFence.mayRun(stopFence.current()))
            return result(EspTaskSubmissionState.REJECTED, "STOP_OWED", boot)
        fun sessionIntact(): Boolean =
            generation == uploadGeneration && session?.session == uploadSession &&
                stopFence.mayRun(stopFence.current())
        taskUploadActive = true
        try {
        val prior = taskQuery("TASKQUERY $id")
            ?: return result(EspTaskSubmissionState.UNKNOWN, "TASK_QUERY_UNAVAILABLE", boot)
        if (!prior.optBoolean("ok") || prior.optLong("boot", -1L) != boot ||
            prior.optInt("id", -1) != id || !prior.has("found"))
            return result(EspTaskSubmissionState.UNKNOWN, "TASK_QUERY_IDENTITY", boot)
        if (prior.optBoolean("found"))
            return result(EspTaskSubmissionState.ACCEPTED, "ALREADY_PRESENT", boot)

        val status = taskQuery("TASKSTATUS")
            ?: return result(EspTaskSubmissionState.UNKNOWN, "TASK_STATUS_UNAVAILABLE", boot)
        if (!status.optBoolean("ok") || status.optLong("boot", -1L) != boot)
            return result(EspTaskSubmissionState.UNKNOWN, "TASK_STATUS_IDENTITY", boot)
        if (status.optBoolean("active"))
            return result(EspTaskSubmissionState.REJECTED, "TASK_ACTIVE", boot)

        var a = 1L
        var c = 0L
        command.toByteArray(Charsets.US_ASCII).forEach { byte ->
            a = (a + (byte.toInt() and 255)) % 65521L
            c = (c + a) % 65521L
        }
        val checksum = (c shl 16) or a
        if (taskQuery("TASKBEGIN $id ${command.length} $checksum")?.optBoolean("ok") != true)
            return result(EspTaskSubmissionState.UNKNOWN, "TASK_BEGIN_UNCONFIRMED", boot)
        command.chunked(64).forEachIndexed { index, chunk ->
            if (!goalCommitFence.mayCommit(stopToken, scheduler.stopQueued))
                return result(EspTaskSubmissionState.REJECTED, "STOP_PENDING", boot)
            if (!sessionIntact())
                return result(EspTaskSubmissionState.UNKNOWN, "ABANDONED_SESSION", boot)
            val ack = taskQuery("TASKCHUNK $id $index :$chunk")
                ?: return result(EspTaskSubmissionState.UNKNOWN, "CHUNK_ACK_UNKNOWN_$index", boot)
            if (!ack.optBoolean("ok") || ack.optInt("id", -1) != id || ack.optInt("next", -1) != index + 1)
                return result(EspTaskSubmissionState.REJECTED, "CHUNK_REJECTED_$index", boot)
        }
        // Re-check immediately before commit, after any STOP during the upload has had time to
        // finish. stopQueued alone is not enough: it is false again once the STOP completed.
        if (!goalCommitFence.mayCommit(stopToken, scheduler.stopQueued))
            return result(EspTaskSubmissionState.REJECTED, "STOP_PENDING", boot)
        if (session?.boot != boot || mutable.value.connection != "CONNECTED")
            return result(EspTaskSubmissionState.UNKNOWN, "BOOT_OR_LINK_CHANGED", boot)
        // A different session must never commit a body assembled by the previous one, even when the
        // boot id is unchanged.
        if (!sessionIntact())
            return result(EspTaskSubmissionState.UNKNOWN, "ABANDONED_SESSION", boot)

        // A missing commit reply is NOT evidence that ESP did not start the goal.
        val receipt = taskQuery("TASKCOMMIT $id")
            ?: return result(EspTaskSubmissionState.UNKNOWN, "TASK_COMMIT_UNCONFIRMED", boot)
        if (receipt.optLong("boot", -1L) != boot || receipt.optInt("id", -1) != id ||
            !receipt.has("ok"))
            return result(EspTaskSubmissionState.UNKNOWN, "TASK_COMMIT_IDENTITY", boot)
        return result(if (receipt.optBoolean("ok")) EspTaskSubmissionState.ACCEPTED
            else EspTaskSubmissionState.REJECTED, receipt.optString("result", "UNKNOWN"), boot)
        } finally { taskUploadActive = false }
    }

    fun refresh() = submit { readStatus() }
    fun stop(callerTag: StopCallerTag, detail: String? = null) = stopWith("STOP", callerTag, detail)
    /**
     * The single ESTOP entry of the BLE transport, with the caller and reason in the log line.
     * `count` is monotonic per client so two near-identical presses can be told apart.
     */
    fun sendEstop(callerTag: StopCallerTag, reason: String) {
        val count = estopTxCount.incrementAndGet()
        trace("ESTOP_TX", "tag=${callerTag.name} reason=$reason count=$count session=${session?.session} epoch=$epoch")
        stopWith("ESTOP", callerTag, reason)
    }
    /** E-stop latch over the same authenticated BLE control lane; [stop] keeps its non-latching meaning. */
    fun emergencyStop(callerTag: StopCallerTag, detail: String = "OPERATOR") = sendEstop(callerTag, detail)

    private fun owedStopTag(): StopCallerTag = stopOwedCallerTag ?: StopCallerTag.BLE_CALLBACK
    private fun traceStop(command: String, callerTag: StopCallerTag, detail: String?) {
        val telemetry = mutable.value.telemetry
        stopTrace.record(
            StopAttribution(
                tsMs = SystemClock.elapsedRealtime(),
                transport = "BLE",
                verb = command,
                callerTag = callerTag,
                stopCounterBefore = telemetry?.stopCounter,
                // BLE STATUS `boot` (and the session boot) is encoderBoot, not the C1 bootId;
                // a frame without `bootId` stays null instead of mislabelling the encoder boot.
                bootId = telemetry?.bootId,
                detail = detail,
            ),
        )
    }

    /**
     * Both STOP kinds share one path so the owed-STOP bookkeeping cannot diverge. The request is
     * tagged with the current session generation; only an accepted reply for that generation clears
     * the debt. A failure leaves it owed and the next authenticated session replays it first.
     */
    private fun stopWith(command: String, callerTag: StopCallerTag, detail: String? = null) {
        stopOwedCallerTag = callerTag
        traceStop(command, callerTag, detail)
        holdJob?.cancel(); holdJob = null; holdTarget = null
        val request = ++stopRequestGeneration
        val stopGen = stopFence.current()
        stopFence.requestStop(stopGen)
        // A STOP also invalidates in-flight finite-goal uploads: their
        // entry token was captured before this STOP (FiniteGoalCommitFence).
        goalCommitFence.stop()
        stopOwedCommand = command
        // Published synchronously before the frame is queued: a subscriber sampling the state right
        // after a safety stop must not read the previous frame's residual ACK_ACCEPTED.
        update { it.copy(stopResult = "SENT_UNCONFIRMED", stopGeneration = stopGen,
            stopAckGeneration = 0, stopOwed = true) }
        if (mutable.value.connection != "CONNECTED") return
        submit(priorityStop = true) { sendStopFrame(command, request, stopGen) }
    }

    /**
     * One authenticated STOP/ESTOP frame and its acknowledgement verdict.
     *
     * Shared by [stopWith] and the close-time flush so the two write paths cannot diverge. The caller
     * already holds the priority STOP slot of the scheduler.
     */
    private suspend fun sendStopFrame(command: String, request: Long, stopGen: Long) {
        val sid = session ?: error("NOT_CONNECTED")
        check(epoch < Int.MAX_VALUE && sequence < Int.MAX_VALUE) { "SESSION_EXHAUSTED" }
        epoch = maxOf(epoch, mutable.value.telemetry?.epoch ?: 0) + 1
        check(epoch <= Int.MAX_VALUE) { "SESSION_EXHAUSTED" }
        val seq = ++sequence
        update { it.copy(stopResult = "SENDING") }
        trace("${command}_TX", "boot=${sid.boot} session=${sid.session} epoch=$epoch seq=$seq")
        update { it.copy(stopResult = "SENT_UNCONFIRMED") }
        val frame = if (command == "ESTOP") EspBleProtocol.estop(sid, epoch, seq)
            else EspBleProtocol.stop(sid, epoch, seq)
        val reply = writeControlAndAwaitAck(frame, seq).bytes
        traceReply(command, reply)
        val accepted = if (command == "ESTOP") EspBleProtocol.estopAck(reply, sid, epoch, seq)
            else EspBleProtocol.stopAck(reply, sid, epoch, seq)
        // Only the newest request may publish its verdict and clear the owed stop. The older
        // frame still went out and still cut the motors, but its late ACK cannot vouch for a
        // newer STOP that shares the same session generation.
        if (request == stopRequestGeneration) {
            if (accepted) stopFence.confirmStop(stopGen)
            // Q61-(1): a STOP is control use of this session, so the ESP will retire it after
            // 1.5 s idle. Mark it so the idle tick replaces it before the next press arrives.
            if (accepted) sessionUsedForControl = true
            update { it.copy(
                stopResult = if (accepted) "ACK_ACCEPTED" else "ACK_UNCONFIRMED_OR_REJECTED",
                stopAckGeneration = if (accepted) stopGen else 0,
                stopOwed = stopFence.owesStop(),
                motionOwned = false,
                estopLatched = if (accepted && command == "ESTOP") true else it.estopLatched) }
        } else {
            trace("${command}_ACK_STALE", "request=$request latest=$stopRequestGeneration")
            update { it.copy(motionOwned = false,
                estopLatched = if (accepted && command == "ESTOP") true else it.estopLatched) }
        }
        controlSession = false
        // A second safety frame (e.g. ESTOP) is waiting for this ATT slot: release it now instead
        // of spending another full read budget on telemetry.
        if (!scheduler.anotherStopQueued) readStatus()
    }
    /**
     * Switch the degraded-driving mask (`WHEELMASK`) over BLE.
     *
     * `WHEELMASK` is an ordinary authenticated command: the BLE lane only admits `W1` frames whose
     * session is this central's nonce, and the controller only takes it from the session that owns
     * the motion. A bare `WHEELMASK <token>` text was therefore refused at the entry and never
     * reached the controller. [WheelMaskFlow] runs the three real frames instead — `HELLO` takes the
     * session (never `TAKEOVER`: that would preempt a running finite goal), `W1 ... WHEELMASK` writes
     * the mask, `RELEASE` hands the session back. A link held by somebody else is refused honestly
     * and never taken over.
     *
     * The mask is reported applied only once a STATUS readback matches (`WHEELMASK_OK`); the
     * acknowledgement alone stays `WHEELMASK_ACKNOWLEDGED`.
     *
     * @return false when the tap was refused before anything was sent (all wheels masked, link
     *   down, or a live hold that had to be stopped first).
     */
    fun setWheelMode(mask: Int): Boolean {
        val s = mutable.value
        val value = DegradedWheels.sanitize(mask)
        return when (WheelMaskFlow.entry(
            allWheelsMasked = value == DegradedWheels.MASK_ALL,
            connected = s.connection == "CONNECTED",
            hasSession = session != null,
            holdActive = holdJob?.isActive == true,
        )) {
            WheelMaskFlow.Entry.ALL_REFUSED -> {
                update { it.copy(error = "WHEELMASK_ALL_REFUSED") }; false
            }
            WheelMaskFlow.Entry.OFFLINE -> {
                update { it.copy(error = "WHEELMASK_OFFLINE") }; false
            }
            WheelMaskFlow.Entry.HOLD_ACTIVE -> {
                // The stick is live: stop it now and refuse the switch, instead of queueing the
                // mask behind the hold's own STOP (which the scheduler would then discard).
                releaseHoldMotion(StopCallerTag.DIR_PAD_RELEASE)
                update { it.copy(wheelModeResult = WheelMaskFlow.rejection("HOLD_ACTIVE")) }
                false
            }
            WheelMaskFlow.Entry.SUBMIT -> {
                // Every sequence is allocated inside the block, and the block waits for the ATT
                // slot: a submission dropped at the scheduler entry used to lose the switch.
                submit(waitForSlot = true) { configureWheelMask(value) }
                true
            }
        }
    }

    /** One WHEELMASK in the flow's own hand-over terms; see [WheelMaskFlow]. */
    private suspend fun configureWheelMask(value: Int) {
        val link = object : WheelMaskFlow.Link {
            override fun session() = this@EspBleClient.session ?: error("NOT_CONNECTED")
            override fun epoch() = this@EspBleClient.epoch
            override fun setEpoch(value: Long) { this@EspBleClient.epoch = value }
            override fun nextSequence(): Long {
                check(this@EspBleClient.sequence < Int.MAX_VALUE) { "SESSION_EXHAUSTED" }
                return ++this@EspBleClient.sequence
            }
            override fun holdsControl() = controlSession
            override fun setControlSession(value: Boolean) { controlSession = value }
            override fun setMotionOwned(value: Boolean) { update { it.copy(motionOwned = value) } }
            override fun telemetryEpoch(): Long? = mutable.value.telemetry?.epoch
            override fun stopQueued() = scheduler.stopQueued
            override fun connected() = mutable.value.connection == "CONNECTED"
            override fun setPendingWheelMask(value: Int?) { pendingWheelMask = value }
            override fun setResult(value: String) { update { it.copy(wheelModeResult = value) } }
            override suspend fun readStatus() = this@EspBleClient.readStatus()
            override suspend fun transmit(frame: ByteArray, sequence: Long): ByteArray =
                writeControlAndAwaitAck(frame, sequence).bytes
            override suspend fun renewSession() {
                write(EspBleProtocol.COMMAND, "SESSION".toByteArray())
                val renewed = EspBleProtocol.session(read(EspBleProtocol.RESPONSE))
                    ?: error("SESSION_OR_AUTH_REJECTED")
                val old = session
                check(old != null && renewed.boot == old.boot && renewed.session != old.session) {
                    "SESSION_RENEW_FAILED"
                }
                trace("SESSION_RENEWED", "boot=${renewed.boot} old=${old.session} new=${renewed.session}")
                session = renewed; sequence = 0; controlSession = false
                // Q61: a fresh nonce starts a fresh clock-offset population too.
                sessionUsedForControl = false
                clockOffsetWindow.clear()
                update { it.copy(motionOwned = false) }
            }
        }
        WheelMaskFlow.configure(value, DegradedWheels.commandToken(value), link)
    }

    /**
     * The single explicit release of the latch. A retired BLE nonce is renewed with `SESSION` and the
     * same request is replayed once against it; it never ARM's or resumes motion.
     */
    fun clearEmergencyStop(expectedLatched: Boolean = true): Boolean {
        refuseLatchClear(expectedLatched)?.let { return false }
        // Capture the epoch **before** the operation is queued. Capturing it inside the scheduled
        // block would let a STOP/ESTOP that arrived while this release waited take effect first, and
        // the release could then clear the *newer* emergency instead of the one it was meant for.
        val startedEpoch = epoch
        submit(priorityStop = true) {
            val outcome = sendClearEmergencyStop(startedEpoch)
            // Q77 (#549): the closing STATUS read must run **inside** the scheduler lock. Issued
            // after `submit` returned, it raced a background diagnostic whose
            // `BleOperationFence.begin()` threw on the still-active ticket and fell into the silent
            // `disconnectInternal()` path (this file, `execute()` catch), closing a healthy GATT
            // 95 ms after CLEARSTOP (measured in Round 17). Held here it is serialised with every
            // other ATT; a failed read is swallowed locally so the release verdict itself can never
            // be turned into a disconnect. A second safety frame still outranks the closing read.
            if (outcome == "STOPCLEARED" && !scheduler.anotherStopQueued) {
                try { readStatus() } catch (cancel: CancellationException) { throw cancel } catch (_: Exception) {}
            }
        }
        return true
    }

    /**
     * Same release as [clearEmergencyStop], but waits for the firmware's verdict.
     *
     * Returns `STOPCLEARED` / `NO_LATCH` when the latch is proven released, any other result string
     * when it is not (including a `LATCH_` refusal from the expected-latched gate), and null when
     * the request never got to run (link gone / scheduler timeout / a newer safety frame won).
     * It does not ARM or resume anything.
     */
    suspend fun clearEmergencyStopAwait(expectedLatched: Boolean = true): String? {
        refuseLatchClear(expectedLatched)?.let { return it }
        val startedEpoch = epoch
        var outcome: String? = null
        val accepted = try {
            execute(priorityStop = true) {
                outcome = sendClearEmergencyStop(startedEpoch)
                // Q77 (#549): same lock-inside rule as clearEmergencyStop(). Reading the STATUS
                // outside this block is exactly the 95 ms GATT_CLOSE race measured in Round 17: the
                // lock was released at the end of `execute`, the read had not yet registered in
                // `BleOperationFence`, and the next background operation's `begin()` threw on the
                // still-active ticket. A second safety frame still outranks the closing read.
                if (outcome == "STOPCLEARED" && !scheduler.anotherStopQueued) {
                    try { readStatus() } catch (cancel: CancellationException) { throw cancel } catch (_: Exception) {}
                }
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            false
        }
        return if (accepted) outcome else null
    }

    /**
     * The expected-latched gate shared by both entry points. Returns the `LATCH_` refusal reason
     * (already published into [EspBleState.estopClearResult]) or null when the release may be sent.
     */
    private fun refuseLatchClear(expectedLatched: Boolean): String? {
        val current = mutable.value
        // B1b-08/B4b-01 残余: release only the latch the board last reported. Unknown is refused,
        // and a mismatch is reported instead of being turned into a NO_LATCH "success".
        return when (val verdict = LatchClearRules.check(current.connection == "CONNECTED",
            current.estopLatched, expectedLatched)) {
            is LatchClearVerdict.Refused -> {
                update { it.copy(estopClearResult = verdict.reason) }
                verdict.reason
            }
            LatchClearVerdict.Allowed -> null
        }
    }

    private suspend fun sendClearEmergencyStop(startedEpoch: Long): String? {
        val outcome = RetiredSessionRecovery.run<String?>(
            verb = "CLEARSTOP",
            send = { attempt ->
                if (epoch != startedEpoch) {
                    trace("CLEARSTOP_CANCELLED", "startedEpoch=$startedEpoch currentEpoch=$epoch")
                    update { it.copy(estopClearResult = "CANCELLED_BY_STOP") }
                    RetiredSessionRecovery.Attempt(null, false)
                } else {
                    val live = session ?: error("NOT_CONNECTED")
                    val clearEpoch = maxOf(startedEpoch, mutable.value.telemetry?.epoch ?: 0L)
                    check(clearEpoch in 1..Int.MAX_VALUE.toLong() && sequence <= Int.MAX_VALUE.toLong() - 2L) { "SESSION_EXHAUSTED" }
                    val helloSeq = ++sequence
                    update { it.copy(estopClearResult = "SENDING") }
                    trace("CLEARSTOP_HELLO_TX", "session=${live.session} epoch=$clearEpoch seq=$helloSeq attempt=$attempt")
                    val helloResponse = writeControlAndAwaitAck(EspBleProtocol.hello(live, clearEpoch, helloSeq), helloSeq).bytes
                    val helloParsed = EspBleProtocol.helloReply(helloResponse, live, helloSeq)
                    val helloResult = helloParsed?.result
                    trace("CLEARSTOP_HELLO_RESULT", "session=${live.session} epoch=$clearEpoch seq=$helloSeq result=${helloResult ?: "INVALID_REPLY"}")
                    if (EspClearStopPolicy.classify(helloResult, helloParsed?.ok == true) ==
                        EspClearStopPolicy.Verdict.SESSION_CLASS) {
                        update { it.copy(estopClearResult = helloResult ?: "INVALID_REPLY") }
                        RetiredSessionRecovery.Attempt(helloResult, true)
                    } else if (helloParsed == null || (!helloParsed.ok && helloResult != "HARDWARE_FAULT")) {
                        update { it.copy(estopClearResult = helloResult ?: "INVALID_REPLY") }
                        RetiredSessionRecovery.Attempt(helloResult, false)
                    } else if (epoch != startedEpoch) {
                        trace("CLEARSTOP_CANCELLED", "startedEpoch=$startedEpoch currentEpoch=$epoch")
                        update { it.copy(estopClearResult = "CANCELLED_BY_STOP") }
                        RetiredSessionRecovery.Attempt(null, false)
                    } else {
                        val seq = ++sequence
                        if (attempt > 0) trace("CLEARSTOP_REPLAY", "session=${live.session} epoch=$clearEpoch seq=$seq")
                        val frame = EspLinkProtocol.clearStop(live.session, clearEpoch, seq) as? EspLinkProtocol.Build.Ok
                        if (frame == null) {
                            trace("CLEARSTOP_LOCAL_REFUSED", "session=${live.session} epoch=$clearEpoch seq=$seq")
                            update { it.copy(estopClearResult = "LOCAL_REFUSED") }
                            RetiredSessionRecovery.Attempt(null, false)
                        } else {
                            trace("CLEARSTOP_TX", "session=${live.session} epoch=$clearEpoch seq=$seq attempt=$attempt")
                            val response = writeControlAndAwaitAck(frame.text.toByteArray(Charsets.UTF_8), seq).bytes
                            val parsed = EspBleProtocol.clearStopReply(response, live, clearEpoch, seq)
                            val result = parsed?.result
                            val verdict = EspClearStopPolicy.classify(result, parsed?.ok == true)
                            trace("CLEARSTOP_RESULT", "session=${live.session} epoch=$clearEpoch seq=$seq result=${result ?: "INVALID_REPLY"}")
                            update { it.copy(
                                estopClearResult = when (verdict) {
                                    EspClearStopPolicy.Verdict.CLEARED ->
                                        result ?: "STOPCLEARED"
                                    EspClearStopPolicy.Verdict.CLEARED_EXTERNALLY -> "CLEARED_EXTERNALLY"
                                    else -> result ?: "INVALID_REPLY"
                                },
                                estopLatched = when (verdict) {
                                    EspClearStopPolicy.Verdict.CLEARED,
                                    EspClearStopPolicy.Verdict.CLEARED_EXTERNALLY -> false
                                    EspClearStopPolicy.Verdict.CANCELLED_NEW_LATCH -> true
                                    else -> it.estopLatched
                                },
                                estopReason = if (EspClearStopPolicy.isCleared(verdict)) "NONE" else it.estopReason) }
                            // Only a session-class refusal spends the single nonce renewal/replay.
                            RetiredSessionRecovery.Attempt(result, verdict == EspClearStopPolicy.Verdict.SESSION_CLASS)
                        }
                    }
                }
            },
            renew = {
                write(EspBleProtocol.COMMAND, "SESSION".toByteArray())
                val renewed = EspBleProtocol.session(read(EspBleProtocol.RESPONSE)) ?: error("SESSION_OR_AUTH_REJECTED")
                val old = session
                check(old != null && renewed.boot == old.boot && renewed.session != old.session) { "SESSION_RENEW_FAILED" }
                trace("SESSION_RENEWED", "boot=${renewed.boot} old=${old.session} new=${renewed.session}")
                session = renewed; sequence = 0; controlSession = false
                // Q61: a fresh nonce starts a fresh clock-offset population too.
                sessionUsedForControl = false
                clockOffsetWindow.clear()
                update { it.copy(motionOwned = false) }
            },
            // The CLEARSTOP holds a stop slot of its own. `scheduler.stopQueued` is therefore true
            // for this very frame and would deterministically suppress the replay; only a *second*
            // safety frame (an actual STOP/ESTOP behind it) may outrank the replay.
            stopQueued = { scheduler.anotherStopQueued },
            connected = { mutable.value.connection == "CONNECTED" },
        )
        return outcome
    }
    /**
     * Send one motion command built by the shared codec and record the firmware's reply.
     *
     * The ESP owns the only motor controller; this link simply carries the same `W1` grammar as
     * Wi-Fi, so no second motion path exists. A locally-refused build never reaches the wire.
     */
    private fun motionCommand(
        label: String,
        build: (session: Long, sequence: Long) -> EspLinkProtocol.Build,
    ) = submit(waitForSlot = label == "ARM" || label == "RELEASE" || label == "DRIVE") { sendMotion(label, build) }

    /**
     * The actual send, suspending until the firmware replied. [motionCommand] launches it; the hold
     * loop awaits it, so a slower ATT round-trip can never queue a second renewal behind the first.
     */
    private suspend fun sendMotion(
        label: String,
        build: (session: Long, sequence: Long) -> EspLinkProtocol.Build,
    ) {
        // One exchange per attempt: send the frame and record what the ESP answered. A refusal by
        // RETIRED_SESSION is a stale nonce, not a verdict on the press, so the policy renews it and
        // replays the same request once against the renewed session (see RetiredSessionRecovery).
        val outcome = RetiredSessionRecovery.run<Exchange?>(
            verb = label,
            send = { attempt ->
                val sid = session ?: error("NOT_CONNECTED")
                check(epoch in 1..Int.MAX_VALUE.toLong() && sequence < Int.MAX_VALUE) { "SESSION_EXHAUSTED" }
                val seq = ++sequence
                when (val frame = build(sid.session, seq)) {
                    is EspLinkProtocol.Build.Refused -> {
                        update { it.copy(motionResult = label + "_LOCAL_" + frame.reason + ":" + frame.detail) }
                        RetiredSessionRecovery.Attempt<Exchange?>(null, false)
                    }
                    is EspLinkProtocol.Build.Ok -> {
                        if (attempt > 0) trace("MOTION_REPLAY",
                            "command=$label session=${sid.session} epoch=$epoch seq=$seq")
                        update { it.copy(motionResult = label + "_SENDING") }
                        val commandEpoch = frame.text.split(' ')[2].toLong()
                        val ack = writeControlAndAwaitAck(frame.text.toByteArray(Charsets.UTF_8), seq)
                        val response = ack.bytes
                        traceReply(label, response)
                        val parsed = EspBleProtocol.commandReply(response)?.takeIf {
                            it.boot == sid.boot && it.session == sid.session && it.sequence == seq
                        }
                        val accepted = EspBleProtocol.ack(response, sid, commandEpoch, seq, label)
                        if (accepted) motionClock = requireNotNull(parsed) to ack.writtenAtMs
                        if (accepted && label == "DRIVE") lastMotionAckAtMs = SystemClock.elapsedRealtime()
                        if (accepted && label == "TAKEOVER") { controlSession = true; epoch = commandEpoch }
                        if (accepted && label == "RELEASE") controlSession = false
                        // Q61-(1): a TAKEOVER / STOP minted a session the ESP will now retire after
                        // 1.5 s of idleness, so the idle tick has to know it may renew it.
                        if (accepted && (label == "TAKEOVER" || label == "RELEASE")) {
                            sessionUsedForControl = true
                        }
                        // Q62 (#549): the ACK itself is proof of the fields the next steps wait for.
                        // Without projecting them, skipping readStatus() below would stall the press
                        // until the next 750 ms poll: DualLinkController gates holdMotion() on
                        // telemetry.armed and ownsSession on source==1 && ownerSession==session.
                        // Only the fields this ACK actually evidences are written; stopCounter,
                        // enabled and fault stay untouched, and receivedAt is deliberately NOT moved
                        // (that would forge freshness).
                        if (accepted && (label == "TAKEOVER" || label == "ARM")) {
                            val ackReply = parsed
                            update { st ->
                                val t = st.telemetry
                                if (t == null || t.boot != sid.boot || ackReply == null) st
                                else st.copy(telemetry = t.copy(
                                    source = 1,
                                    ownerSession = sid.session,
                                    epoch = commandEpoch,
                                    armed = label == "ARM",
                                    at = ackReply.at,
                                    owner = "BLE",
                                ))
                            }
                        }
                        val exchange = Exchange(reply = parsed, accepted = accepted)
                        update {
                            it.copy(motionResult = resultOf(label, exchange), motionOwned = when {
                                // Ownership only follows an acknowledged hand-over or release.
                                accepted && label == "TAKEOVER" -> true
                                accepted && label == "RELEASE" -> false
                                else -> it.motionOwned
                            }, estopLatched = when {
                                parsed?.result == "ESTOP_LATCHED" -> true
                                parsed?.result == "STOPCLEARED" || parsed?.result == "NO_LATCH" -> false
                                else -> it.estopLatched
                            })
                        }
                        trace("MOTION_RESULT",
                            "command=$label session=${sid.session} epoch=$commandEpoch seq=$seq attempt=$attempt accepted=$accepted result=${mutable.value.motionResult}")
                        RetiredSessionRecovery.Attempt(exchange, parsed?.result == "RETIRED_SESSION")
                    }
                }
            },
            renew = {
                // The authenticated peer hands out a fresh nonce; no HELLO/ARM or ARM grant follows.
                write(EspBleProtocol.COMMAND, "SESSION".toByteArray())
                val renewed = EspBleProtocol.session(read(EspBleProtocol.RESPONSE)) ?: error("SESSION_OR_AUTH_REJECTED")
                val old = session
                check(old != null && renewed.boot == old.boot && renewed.session != old.session) { "SESSION_RENEW_FAILED" }
                trace("SESSION_RENEWED", "boot=${renewed.boot} old=${old.session} new=${renewed.session}")
                session = renewed; sequence = 0; controlSession = false
                // Q61: a fresh nonce starts a fresh clock-offset population too.
                sessionUsedForControl = false
                clockOffsetWindow.clear()
                update { it.copy(motionOwned = false) }
            },
            stopQueued = { scheduler.stopQueued },
            connected = { mutable.value.connection == "CONNECTED" },
            stopLatched = { mutable.value.estopLatched == true },
        ) ?: return
        // A validated DRIVE ACK already proves the lease was renewed. A
        // separate GATT STATUS read after *every* DRIVE burns the 200 ms
        // lease budget; the bounded background poll handles telemetry.
        // Q62 (#549): TAKEOVER and ARM used to each pay a blocking STATUS read (78-200 ms together)
        // on the critical path to the first DRIVE. Their ACKs now project the very fields that read
        // was fetched for, so it is skipped — but only while a same-boot telemetry snapshot exists
        // to project onto; with no snapshot there is nothing to keep fresh and the read stays.
        if (label !in setOf("DRIVE", "TAKEOVER", "ARM") || !outcome.accepted ||
            mutable.value.telemetry == null) readStatus()
    }

    /** One wire attempt and what the ESP answered to it. */
    private data class Exchange(val reply: EspBleProtocol.CommandReply?, val accepted: Boolean)

    private fun resultOf(label: String, outcome: Exchange): String = when {
        outcome.reply == null -> label + "_INVALID_REPLY"
        outcome.accepted -> label + "_ACCEPTED"
        outcome.reply.ok -> label + "_INVALID_REPLY"
        else -> label + "_REJECTED:" + outcome.reply.result
    }

    /**
     * The firmware validates the absolute expiry against its own `millis()`, so the deadline comes
     * from the newest telemetry clock rather than from the phone clock. Without a fresh sample the
     * command is refused instead of being sent with a guessed deadline.
     */
private fun firmwareExpiry(ttlMs: Long): Long {
    // Q61-(2) (#549): feed every accepted reply into the sliding window, then use the LARGEST
    // fresh offset instead of the newest sample. The oldest-looking sample is the one taken after
    // the slowest write, and charging that write to the clock pushed the next DRIVE past its own
    // deadline. Understating the ESP clock is safe (remaining only shrinks); overstating it is not.
    val now = SystemClock.elapsedRealtime()
    motionClock?.let { (reply, writtenAt) ->
        if (reply.boot == session?.boot && reply.session == session?.session) {
            clockOffsetWindow.record(reply.at - writtenAt, writtenAt, now)
        }
    }
    clockOffsetWindow.best(now)?.let { return (now + it + ttlMs) and 0xffffffffL }
    // No control reply in the window yet: fall back to the telemetry clock.
    val status = mutable.value.telemetry ?: error("NO_TELEMETRY_CLOCK")
    val age = now - mutable.value.receivedAt
    check(mutable.value.receivedAt > 0 && age <= EspBleProtocol.FRESH_MS) { "TELEMETRY_CLOCK_STALE" }
    return espFirmwareExpiry(status.at, mutable.value.receivedAt, now, ttlMs)
}

    /**
     * ARM on the BLE control session.
     *
     * `internal`: only the unified motion gateway ([DualLinkController]) may drive a transport.
     */
    internal fun armMotion() {
        // Q38 (#549): the coordinator ticks every 60 ms while ARM_INTERVAL_MS is 250 ms, so when an
        // ARM round trip approached that interval a second ARM queued behind it. Both then fought
        // for one ATT slot and the extra round trip alone added ~300 ms to the first DRIVE. The
        // coordinator re-arms on its next tick anyway, so dropping the duplicate loses nothing.
        if (!armInFlight.compareAndSet(false, true)) {
            trace("ARM_SKIPPED", "reason=ARM_IN_FLIGHT")
            return
        }
        submit(waitForSlot = true, onDone = { armInFlight.set(false) }) {
            sendMotion("ARM") { sid, seq -> EspLinkProtocol.arm(sid, epoch, seq) }
        }
    }

    /** BLE and Wi-Fi both use the ESP 8-bit PWM range; watchdog and STOP are unchanged. */
    internal fun driveMotion(left: Int, right: Int, ttlMs: Long = 200) = motionCommand("DRIVE") { sid, seq ->
        EspLinkProtocol.drive(sid, epoch, seq, left, right, ttlMs, firmwareExpiry(ttlMs),
            pwmMagnitude = EspLinkProtocol.PWM_LIMIT)
    }

    /** Single-wheel output on one of LF/LR/RF/RR. */
    internal fun wheelMotion(wheel: String, pwm: Int, ttlMs: Long = 200) = motionCommand("WHEEL") { sid, seq ->
        EspLinkProtocol.wheel(sid, epoch, seq, wheel, pwm, ttlMs, firmwareExpiry(ttlMs),
            pwmMagnitude = EspLinkProtocol.PWM_LIMIT)
    }

    /** Hand the motion session back without touching the STOP path. */
    internal fun releaseMotion() = motionCommand("RELEASE") { sid, seq -> EspLinkProtocol.release(sid, epoch, seq) }

    /**
     * Explicit hand-over of the motion session to BLE.
     *
     * The link, its diagnostics and its telemetry are untouched; only motion ownership moves, and the
     * ESP refuses the hand-over while the incumbent still holds a live lease (`OWNER_ACTIVE`), so a
     * refused attempt cannot disturb a running press and is safe to retry. The epoch is read from
     * telemetry because the ESP refuses a hand-over that would regress its safety epoch (`STALE`).
     */
    internal fun takeoverMotion(): Boolean {
        val state = mutable.value
        if (state.connection != "CONNECTED" || !state.fresh || state.telemetry == null ||
            state.motionOwned || scheduler.stopQueued) {
            // A press that never reaches the wire has to say why: without this line a dropped
            // press was indistinguishable from a press the pad never accepted.
            trace("TAKEOVER_NOT_REQUESTED",
                "connection=${state.connection} fresh=${state.fresh} telemetry=${state.telemetry != null} " +
                    "owned=${state.motionOwned} stopQueued=${scheduler.stopQueued}")
            return false
        }
        // The coordinator may tick every 60 ms. Without single-flight, multiple launched
        // TAKEOVERs contend for one ATT slot and surface spurious BLE_BUSY / stale replies.
        if (!takeoverInFlight.compareAndSet(false, true)) return false
        trace("TAKEOVER_REQUESTED", "boot=${state.telemetry.boot} source=${state.telemetry.source}")
        submit(
            waitForSlot = true,
            onDone = { takeoverInFlight.set(false) },
            onSkipped = {
                trace("TAKEOVER_NOT_EXECUTED",
                    "stopQueued=${scheduler.stopQueued} connection=${mutable.value.connection} error=${mutable.value.error}")
            },
        ) {
            sendMotion("TAKEOVER") { sid, seq ->
                val stated = EspLinkProtocol.takeoverEpoch(mutable.value.telemetry?.epoch, epoch)
                val built = EspLinkProtocol.takeover(sid, stated, seq)
                if (built is EspLinkProtocol.Build.Ok) epoch = stated
                built
            }
            trace("TAKEOVER_COMPLETED", "result=${mutable.value.motionResult}")
        }
        return true // queued, NOT an ESP ACK; motionOwned is set only by a validated reply
    }

    /**
     * Closed-loop targets. The firmware qualifies the loop from its encoder/hardware gate and answers
     * `SPEED_UNAVAILABLE` when it is not qualified, so nothing here assumes the loop exists.
     */
    internal fun speedMotion(leftCps: Int, rightCps: Int, ttlMs: Long = 200) = motionCommand("SPEED") { sid, seq ->
        EspLinkProtocol.speed(sid, epoch, seq, leftCps, rightCps, ttlMs, firmwareExpiry(ttlMs))
    }

    /** Single-wheel closed-loop target. */
    internal fun wheelSpeedMotion(wheel: String, cps: Int, ttlMs: Long = 200) = motionCommand("SPEEDWHEEL") { sid, seq ->
        EspLinkProtocol.speedWheel(sid, epoch, seq, wheel, cps, ttlMs, firmwareExpiry(ttlMs))
    }

    /**
     * Renew a held differential output while the operator keeps the control pressed.
     *
     * BLE is subject to ATT scheduling, so the cadence is slower than Wi-Fi and every renewal goes
     * through the same operation fence as the rest of the link: if a renewal is dropped the ESP's own
     * 250 ms lease and watchdog stop the motors, which is the intended failure mode. This is a
     * transport convenience only — ownership, ARM, leases and STOP stay the ESP's decision.
     */
    internal fun holdMotion(left: Int, right: Int) {
        // The coordinator evaluates every tick; relaunching the loop each time interrupted the renewal
        // cadence. The same target therefore keeps the running loop, and a new target replaces it.
        if (holdJob?.isActive == true && holdTarget == (left to right)) return
        holdJob?.cancel(); holdJob = null; holdTarget = null
        holdTarget = left to right
        holdJob = scope.launch {
            // Q5: hold the diagnostic lane shut for the whole press, not just while a renewal frame
            // happens to be on the wire. A snapshot read that slipped in here cost a full lease.
            try {
                scheduler.motionHoldActive = true
                while (isActive && mutable.value.connection == "CONNECTED") {
                val expiring = controlObservedAtMs > 0 &&
                    SystemClock.elapsedRealtime() - controlObservedAtMs > EspBleProtocol.FRESH_MS
                if (expiring) {
                    update { it.copy(motionResult = "HOLD_NO_TELEMETRY_CLOCK") }
                    delay(HOLD_INTERVAL_MS)
                    continue
                }
                if (!mutable.value.motionOwned) { delay(HOLD_INTERVAL_MS); continue }
                // Awaited, not launched: BLE ATT scheduling is slow, so a queued renewal would be
                // rejected as BLE_BUSY long before it reached the ESP.
                val accepted = try {
                    execute(waitForSlot = true) { sendMotion("DRIVE") { sid, seq ->
                        EspLinkProtocol.drive(sid, epoch, seq, left, right, 250, firmwareExpiry(250),
                            pwmMagnitude = EspLinkProtocol.PWM_LIMIT)
                    } } && mutable.value.motionResult == "DRIVE_ACCEPTED"
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    // A renewal that never left the phone (stale clock, build refusal, protocol
                    // failure) has a reason. Keeping it only in a swallowed exception made a held
                    // press look like a healthy loop that simply "did not renew".
                    update { it.copy(motionResult = "DRIVE_NOT_SENT:" +
                        (error.message?.take(48) ?: error.javaClass.simpleName)) }
                    false
                }
                if (!accepted && mutable.value.motionResult == "DRIVE_SENDING") {
                    // The frame was built but no answer arrived: say so instead of leaving the
                    // optimistic SENDING text standing as if it were still in progress.
                    update { it.copy(motionResult = "DRIVE_ACK_UNCONFIRMED") }
                }
                // The bounded firmware lease expires if a renewal cannot be sent, which is the intended
                // failure mode: a stalled link stops the motors rather than pretending otherwise.
                delay(if (accepted) HOLD_INTERVAL_MS else HOLD_RETRY_MS)
                }
            } finally {
                scheduler.motionHoldActive = false
            }
        }
    }

    /** Cancel renewals before an explicit hand-over; the ESP expires the old lease. */
    internal fun pauseMotionRenewal() { holdJob?.cancel(); holdJob = null; holdTarget = null }

    /** End a press with priority STOP, after draining the in-flight ATT operation. */
    internal fun releaseHoldMotion(callerTag: StopCallerTag) {
        holdJob?.cancel(); holdJob = null; holdTarget = null
        if (mutable.value.connection == "CONNECTED" && mutable.value.motionOwned) stop(callerTag)
    }

    fun provision(profile: String, ssid: String, password: String) = submit {
        val data = EspBleProtocol.provision(profile, ssid, password) ?: error("INVALID_NETWORK_INPUT")
        check(session != null) { "NOT_CONNECTED" }
        check(withTimeout(EspBleProtocol.OPERATION_MS) { closeWifiSession() }) { "WIFI_SESSION_NOT_CLOSED" }
        update { it.copy(provisionResult = "SENDING") }
        try {
            write(EspBleProtocol.PROVISION, data)
            update { it.copy(provisionResult = "SENT_UNCONFIRMED") }
            val queued = EspBleProtocol.provisionQueued(read(EspBleProtocol.RESPONSE))
            update { it.copy(provisionResult = if (queued) "QUEUED_ASSOCIATION_UNVERIFIED" else "QUEUE_REJECTED") }
            readStatus()
        } finally { data.fill(0) }
    }
    fun disconnect() { holdJob?.cancel(); holdJob = null; holdTarget = null; restoreSuppressed = true; disconnectForBackground() }
    fun disconnectForBackground() {
        scope.launch { disconnectInternal(); update { it.copy(error = "") } }
    }
    fun close() {
        holdJob?.cancel(); holdJob = null; holdTarget = null
        stopScanInternal(); clearBondReceiver(); bondJob?.cancel()
        // A finite MOVE/ROT/ARC/TASK keeps running on the ESP after this client goes away. The
        // teardown therefore runs in its own scope: onCleared cancels the ViewModel scope right
        // after this call, and a STOP queued on that scope would be cancelled before it reached
        // the ATT write. The GATT stays open until the frame is on the wire, then it is closed.
        val teardown = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
        teardown.launch {
            runCatching { withTimeoutOrNull(CLOSE_STOP_FLUSH_MS) { flushStopBeforeClose() } }
            disconnectInternal()
            scope.cancel()
        }
    }

    /**
     * One bounded STOP flush before the GATT is closed.
     *
     * A STOP already queued by the safety path is allowed to finish first. If it was cancelled
     * before it reached the wire, this teardown issues one itself. Waiting on [BleOperationFence]
     * (rather than the scheduler flag) is what proves the ATT write really completed: the fence is
     * released by the GATT callback itself, not by a coroutine that the teardown might have cancelled.
     */
    private suspend fun flushStopBeforeClose() {
        val state = mutable.value
        if (state.connection != "CONNECTED" || session == null) return
        val deadline = SystemClock.elapsedRealtime() + CLOSE_STOP_FLUSH_MS
        var sent = false
        while (SystemClock.elapsedRealtime() < deadline) {
            val latest = mutable.value
            when (LinkCloseStopPolicy.bleFlushStep(
                connected = latest.connection == "CONNECTED",
                hasSession = session != null,
                stopQueued = scheduler.stopQueued,
                operationActive = !fence.isIdle(),
                stopResult = latest.stopResult,
                estopLatched = latest.estopLatched,
            )) {
                LinkCloseStopPolicy.BleFlushStep.WAIT -> delay(10)
                LinkCloseStopPolicy.BleFlushStep.SEND -> {
                    if (sent) return
                    // Go through the scheduler instead of writing the STOP beside it. A STOP queued
                    // in the meantime makes run() return false and the loop waits for that one, so
                    // two writes never race into BleOperationFence.begin(). A rejected STOP is still
                    // the one bounded attempt this teardown makes. The request id is bumped so a
                    // late ACK from an earlier STOP cannot publish over this frame's verdict.
                    val request = ++stopRequestGeneration
                    traceStop("STOP", StopCallerTag.BLE_CALLBACK, "CLOSE_FLUSH")
                    if (scheduler.run(priorityStop = true) {
                            sendStopFrame("STOP", request, stopFence.current())
                        }) sent = true
                }
                LinkCloseStopPolicy.BleFlushStep.CLOSE -> return
            }
        }
    }

    private companion object {
        /** Leave room for a STATUS read and the next write inside the existing 250 ms lease limit. */
        const val HOLD_INTERVAL_MS = 20L
        /** Backoff after a refused renewal, so an exhausted fence is not hammered. */
        const val HOLD_RETRY_MS = 30L
        /**
         * Two full connect attempts cost at most 2 x (CONNECT + MTU + discovery), 300 ms settle and
         * a 750 ms backoff. Anything still CONNECTING past this budget is a dead attempt.
         */
        const val CONNECTING_STALE_MS = 60_000L
        /**
         * Budget for the system pairing dialog while the connect owns the link. It is deliberately
         * below CONNECTING_STALE_MS so the 10 s restore loop treats the attempt as alive, and it is
         * kept out of OPERATION_MS because a human typing a passkey is not an ATT round trip.
         */
        const val PAIRING_WAIT_MS = 45_000L
        /** How long the GATT-triggered pairing gets to start before one explicit bond request. */
        const val PAIR_TRIGGER_GRACE_MS = 3_000L
        /** Per-stage ATT budget for the TASKSTATUS response-read diagnostics. */
        const val DIAG_ATTEMPT_MS = 3_000L
        /** Bounded teardown window for a STOP that may still be on the wire. */
        const val CLOSE_STOP_FLUSH_MS = 800L
    }

    // Background polls await completion; user taps still cannot create hidden writes.
    private fun submit(
        priorityStop: Boolean = false, connectionAttempt: Boolean = false,
        waitForSlot: Boolean = false,
        lane: BleOpLane = BleOpLane.CONTROL, urgentTelemetry: Boolean = false,
        onDone: () -> Unit = {}, onSkipped: () -> Unit = {},
        block: suspend () -> Unit,
    ) {
        scope.launch {
            try {
                if (!execute(priorityStop = priorityStop, connectionAttempt = connectionAttempt,
                        waitForSlot = waitForSlot, lane = lane,
                        urgentTelemetry = urgentTelemetry, block = block)) onSkipped()
            } finally { onDone() }
        }
    }
    private suspend fun execute(
        priorityStop: Boolean = false, connectionAttempt: Boolean = false,
        waitForSlot: Boolean = false,
        lane: BleOpLane = BleOpLane.CONTROL, urgentTelemetry: Boolean = false,
        block: suspend () -> Unit,
    ): Boolean {
        // Q77 (#549): the last gate before any diagnostic work can reach the ATT slot. The
        // scheduler's own lane rule only knows about `motionHoldActive`, which the hold coroutine
        // sets after TAKEOVER is granted; a snapshot read enqueued before that used to pass
        // `laneBlocked` and then occupy the slot once the press had already started. Refusing
        // here means a read that was harmless when queued cannot become a press-killer later.
        if (lane == BleOpLane.DIAGNOSTIC && diagnosticBlockedByPress()) {
            trace("BLE_DIAG_SUPPRESSED", "reason=PRESS_ACTIVE")
            return false
        }
        val gen = generation
        try {
            val accepted = scheduler.run(priorityStop = priorityStop, waitForSlot = waitForSlot,
                lane = lane, urgentTelemetry = urgentTelemetry,
                changed = { update { it } }) {
                check(gen == generation) { "DISCONNECTED" }
                block()
            }
            if (!accepted && !priorityStop && !scheduler.stopQueued &&
                lane == BleOpLane.CONTROL) update { it.copy(error = "BLE_BUSY") }
            // A refused background poll is transient; a later success must not keep showing it.
            if (accepted && mutable.value.error == "BLE_BUSY") update { it.copy(error = "") }
            return accepted
        } catch (error: Exception) {
            // Connection setup intentionally resets its own generation. All other operations
            // belong to their entry generation; a delayed old failure cannot close a new GATT.
            if (!connectionAttempt && gen != generation) {
                trace("STALE_OPERATION_DISCARDED",
                    "requestGen=$gen activeGen=$generation reason=${error.javaClass.simpleName}")
                if (priorityStop) update { it.copy(stopResult = "UNCONFIRMED_DISCONNECTED") }
                return false
            }
            if (error !is CancellationException || error is TimeoutCancellationException) {
                val code = when (error) {
                    is TimeoutCancellationException -> "OPERATION_TIMEOUT"
                    is SecurityException -> "BLUETOOTH_PERMISSION_REQUIRED"
                    else -> error.message?.takeIf { it.matches(Regex("[A-Z0-9_:.-]{1,80}")) } ?: "GATT_FAILED"
                }
                if (connectionAttempt) trace("CONNECT_ATTEMPT_FAILED", "reason=$code")
                disconnectInternal(); update { it.copy(connection = "ERROR", error = code,
                    stopResult = if (priorityStop) "UNCONFIRMED_$code" else it.stopResult) }
            } else {
                // Cancelling a released hold drains its ATT callback in operation() and clears
                // the ACK waiter. Keep GATT available for the already queued priority STOP.
                throw error
            }
            return false
        }
    }
    private fun requireGatt() = gatt ?: error("NOT_CONNECTED")
    private fun characteristic(id: String) = requireGatt().getService(uuid(EspBleProtocol.SERVICE))?.getCharacteristic(uuid(id))
        ?: error("CHARACTERISTIC_UNSUPPORTED")
    // Android cannot cancel an issued ATT request; drain its callback before reusing GATT.
    private suspend fun operation(
        kind: String,
        timeoutMs: Long = EspBleProtocol.OPERATION_MS,
        /** Diagnostic retries release a failed ticket instead of closing GATT; the caller decides. */
        abandonOnFailure: Boolean = false,
        start: () -> Boolean,
    ): ByteArray = withContext(NonCancellable) {
        val ticket = fence.begin(kind, SystemClock.elapsedRealtime())
        trace("ATT_BEGIN", "kind=$kind id=${ticket.id}")
        val result = CompletableDeferred<ByteArray>(); pending = result
        var completed = false
        try {
            check(start()) { "GATT_START_FAILED" }
            withTimeout(timeoutMs) { result.await() }.also { completed = true }
        } finally {
            trace("ATT_END", "kind=$kind id=${ticket.id} elapsed=${SystemClock.elapsedRealtime() - ticket.openedAt}")
            if (pending === result) pending = null
            if (abandonOnFailure) {
                // Free the fence for the next diagnostic read; a late callback cannot be assigned
                // to it anyway and is dropped by [BleOperationFence.complete].
                if (!completed) fence.complete(ticket.generation, kind)
            } else if (fence.expired(ticket, SystemClock.elapsedRealtime())) {
                // A late callback cannot safely be assigned to the next operation on this GATT.
                disconnectInternal()
            }
        }
    }
    private suspend fun read(id: String) = operation("READ:$id") { requireGatt().readCharacteristic(characteristic(id)) }
    private suspend fun write(id: String, data: ByteArray) = operation("WRITE:$id") {
        val c = characteristic(id)
        if (Build.VERSION.SDK_INT >= 33) requireGatt().writeCharacteristic(c, data, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS
        else { @Suppress("DEPRECATION") c.value = data; c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            @Suppress("DEPRECATION") requireGatt().writeCharacteristic(c) }
    }
    private fun writeDescriptor(descriptor: BluetoothGattDescriptor): Boolean = if (Build.VERSION.SDK_INT >= 33)
        requireGatt().writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == BluetoothStatusCodes.SUCCESS
        else { @Suppress("DEPRECATION") descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            @Suppress("DEPRECATION") requireGatt().writeDescriptor(descriptor) }

    /** One control exchange: the ESP's reply bytes plus the instant our write completed. */
    private data class ControlAck(val bytes: ByteArray, val writtenAtMs: Long)

    /**
     * ESP already notifies its protected response characteristic for W1 control replies.
     * Correlate boot/session/seq before accepting one; fall back to serialized GATT read if
     * Android drops the notification. A late notification must not satisfy the next command.
     *
     * Q38 (#549): the returned [ControlAck.writtenAtMs] is deliberately the instant `write()`
     * returned, not the instant the reply landed. The ESP stamps `reply.at` inside its own GATT
     * write callback, so it never knew about the notify wait (up to 110 ms) or the RESPONSE read
     * that follow. Charging that time to the lease made every DRIVE look 100-200 ms older than it
     * really was: the firmware then cut the lease to min(lease, remaining), and once remaining
     * fell under 50 ms Safety.h answered MALFORMED -> halt() -> ++epoch_, which is what retired
     * the session mid-press. Anchoring on write-complete stops charging time the ESP never
     * measured, and because that instant cannot be later than the ESP's own stamp it can only
     * understate the ESP clock, never overshoot the `remaining > 250` gate.
     */
    private suspend fun writeControlAndAwaitAck(frame: ByteArray, seq: Long): ControlAck {
        val waiter = CompletableDeferred<ByteArray>()
        commandAckWaiter = waiter
        commandAckSequence = seq
        try {
            write(EspBleProtocol.COMMAND, frame)
            val writtenAtMs = SystemClock.elapsedRealtime()
            val bytes = withTimeoutOrNull(110L) { waiter.await() } ?: read(EspBleProtocol.RESPONSE)
            return ControlAck(bytes, writtenAtMs)
        } finally {
            if (commandAckWaiter === waiter) {
                commandAckWaiter = null
                commandAckSequence = 0L
            }
        }
    }

    private suspend fun readStatus() {
        val sid = session ?: error("NOT_CONNECTED")
        val next = EspBleProtocol.status(read(EspBleProtocol.STATUS)) ?: error("STATUS_OR_AUTH_REJECTED")
        check(EspBleProtocol.matches(next, sid)) { "BOOT_OR_SESSION_CHANGED" }
        val now = SystemClock.elapsedRealtime()
        trace("STATUS", "boot=${next.boot} session=${next.session} epoch=${next.epoch} source=${next.source} at=${next.at} armed=${next.armed}")
        update { val received = EspBleProtocol.observationTime(it.telemetry, it.receivedAt, next, now)
            // Only a frame that reports the same mask confirms the request; an older firmware that
            // carries no wheelMask leaves the receipt at ACKNOWLEDGED and the mode unknown.
            val confirmed = WheelMaskFlow.confirmed(pendingWheelMask, next.wheelMask)
            it.copy(telemetry = next, receivedAt = received, fresh = EspBleProtocol.fresh(received, now),
                motionOwned = it.motionOwned && next.source == 1 && next.ownerSession == sid.session,
                boot = next.boot, armed = next.armed, owner = next.owner ?: it.owner,
                estopLatched = next.estopLatched ?: it.estopLatched,
                estopReason = next.estopReason ?: it.estopReason,
                latchSeq = next.estopSeq ?: it.latchSeq,
                latchSource = next.estopSource ?: it.latchSource,
                wheelModeResult = if (confirmed) WheelMaskFlow.OK else it.wheelModeResult) }
        // Clear only after the accepted publish: doing it inside the CAS block made a retry see a
        // null request and drop the "confirmed" result it had just computed.
        if (pendingWheelMask != null && next.wheelMask == pendingWheelMask) pendingWheelMask = null
    }
    private suspend fun heartbeat() {
        if (!controlSession) return
        val sid = session ?: error("NOT_CONNECTED")
        check(sequence < Int.MAX_VALUE) { "SESSION_EXHAUSTED" }
        val seq = ++sequence
        trace("HEARTBEAT_TX", "boot=${sid.boot} session=${sid.session} epoch=$epoch seq=$seq")
        val reply = writeControlAndAwaitAck(EspBleProtocol.heartbeat(sid, epoch, seq), seq).bytes
        traceReply("HEARTBEAT", reply)
        if (!EspBleProtocol.heartbeatAck(reply, sid, epoch, seq)) {
            controlSession = false
            trace("CONTROL_SESSION_LOST", "expectedBoot=${sid.boot} expectedSession=${sid.session} expectedEpoch=$epoch expectedSeq=$seq")
            update { it.copy(error = "CONTROL_SESSION_LOST", motionOwned = false) }
        }
    }
    /**
     * Q61-(1) (#549): replace a session the ESP has already retired, while nobody needs it.
     *
     * `BleRemote.h`'s "SESSION" path only mints a new id when `retiredSession(1, session)` is true;
     * otherwise it answers with the same id and grants nothing. That makes this call idempotent, so
     * it is safe on every idle STATUS tick. Doing it here means the next HoldBegin already holds a
     * live session and skips the RETIRED_SESSION rejection (67-199 ms) plus the renewal and replay
     * (103-207 ms) that used to sit in front of every first frame.
     *
     * [RetiredSessionRecovery] stays in place as the 1.5 s boundary fallback.
     */
    private suspend fun proactiveRenewSessionIfRetired() {
        if (!sessionUsedForControl) return
        if (mutable.value.telemetry?.source != 0) return
        if (holdJob?.isActive == true || mutable.value.motionOwned) return
        if (takeoverInFlight.get() || armInFlight.get()) return
        if (scheduler.stopQueued) return
        val old = session ?: return
        try {
            write(EspBleProtocol.COMMAND, "SESSION".toByteArray())
            val renewed = EspBleProtocol.session(read(EspBleProtocol.RESPONSE)) ?: return
            if (renewed.boot != old.boot) return
            if (renewed.session == old.session) return
            session = renewed
            sequence = 0
            controlSession = false
            sessionUsedForControl = false
            clockOffsetWindow.clear()
            trace("SESSION_PROACTIVE_RENEWED",
                "boot=${renewed.boot} old=${old.session} new=${renewed.session}")
        } catch (t: Throwable) {
            // The idle renewal is an optimisation: a refusal or a dropped read leaves the link
            // exactly as it was, and the press path still handles a retired session itself.
            trace("SESSION_PROACTIVE_SKIPPED", "reason=${t.javaClass.simpleName} message=${t.message}")
        }
    }

    private fun disconnectInternal() {
        // B4b-11: retire the session generation before the GATT disappears. A live press, an
        // accepted goal or a TASK upload in flight leaves a STOP owed; it survives the reconnect
        // and is delivered before any queued chunk or renewal.
        stopFence.lost(holdJob?.isActive == true || taskUploadActive || mutable.value.motionOwned ||
            mutable.value.stopOwed)
        connectingSinceMs = 0L
        takeoverInFlight.set(false)
        armInFlight.set(false)
        sessionUsedForControl = false
        clockOffsetWindow.clear()
        odomNotifySubscribed = false
        odomNotifySubscribedAt = 0L
        pushedOdom = null
        mutableNotifyStats.value = EspBleNotifyStats()
        generation = fence.reset(); statusJob?.cancel(); statusJob = null
        richDataJob?.cancel(); richDataJob = null
        mutableRichData.value = EspBleRichData()
        lastNavigationRequestAtMs = 0L
        trajectoryBoot = 0L; trajectoryOrigin = 0L; trajectoryCursor = 0L
        trajectoryPoints.clear()
        pending?.completeExceptionally(IllegalStateException("DISCONNECTED")); pending = null
        commandAckWaiter?.cancel(); commandAckWaiter = null; commandAckSequence = 0L
        val previous = gatt; gatt = null
        if (previous != null) trace("GATT_CLOSE",
            "oldState=${mutable.value.connection} hadSession=${session != null}")
        runCatching { previous?.disconnect() }; runCatching { previous?.close() }
        session = null; sequence = 0; epoch = 1
        controlSession = false
        update { it.copy(connection = "DISCONNECTED", access = "UNVERIFIED", telemetry = null, receivedAt = 0, fresh = false, mtu = 23,
            motionOwned = false, motionCapability = "UNSUPPORTED",
            linkGeneration = 0, stopGeneration = 0, stopAckGeneration = 0, stopOwed = stopFence.owesStop()) }
    }
    /** Only validated, monotonically newer ESP frames may replace the cache. */
    private fun acceptOdomNotification(frame: EspBleOdomNotify.Frame, receivedAtMs: Long) = synchronized(odomLock) {
        if (!odomNotifySubscribed || mutable.value.connection != "CONNECTED" ||
            session?.boot != frame.boot) return@synchronized
        val old = pushedOdom
        val changedOrigin = old == null || old.frame.boot != frame.boot ||
            old.frame.originId != frame.originId
        val sequenceDelta = if (changedOrigin) 1L
            else EspBleOdomNotify.forwardSequence(old!!.frame.sequence, frame.sequence) ?: return@synchronized
        pushedOdom = PushedOdom(frame, receivedAtMs)
        mutableNotifyStats.update { previous ->
            previous.copy(
                received = previous.received + 1,
                uniqueSampleTimes = previous.uniqueSampleTimes +
                    if (changedOrigin || frame.sampledAtMs != old?.frame?.sampledAtMs) 1 else 0,
                missedSequenceCount = previous.missedSequenceCount + (sequenceDelta - 1),
                lastSequence = frame.sequence,
                lastReceivedAtMs = receivedAtMs,
                lastAgeAtEmitMs = frame.sourceAgeAtEmitMs)
        }
        Unit
    }

    private fun callback(gen: Long) = object : BluetoothGattCallback() {
        private fun deliver(connection: BluetoothGatt, kind: String, status: Int, bytes: ByteArray = byteArrayOf()) { scope.launch {
            if (connection !== gatt || gen != generation) return@launch
            if (fence.complete(gen, kind) == null) return@launch
            if (status == BluetoothGatt.GATT_SUCCESS) pending?.complete(bytes)
            else pending?.completeExceptionally(IllegalStateException("GATT_STATUS_$status"))
        } }
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) { scope.launch {
            if (g !== gatt || gen != generation) {
                if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS)
                    trace("GATT_CALLBACK_STALE", "callbackGen=$gen status=$status newState=$newState")
                return@launch
            }
            trace("GATT_STATE_CHANGE", "callbackGen=$gen status=$status newState=$newState")
            if (status == BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_CONNECTED) {
                deliver(g, "CONNECT", status)
            }
            else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                disconnectInternal(); update { it.copy(error = "GATT_DISCONNECTED_$status") }
            }
        } }
        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) { scope.launch {
            if (g === gatt && gen == generation) update { it.copy(mtu = mtu) }
            deliver(g, "MTU", status)
        } }
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) = deliver(g, "SERVICES", status)
        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) = deliver(g, "DESCRIPTOR:${descriptor.uuid}", status)
        override fun onCharacteristicWrite(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) = deliver(g, "WRITE:${characteristic.uuid}", status)
        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray, status: Int) = deliver(g, "READ:${c.uuid}", status, value.copyOf())
        @Deprecated("Pre-33 Android callback")
        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            if (Build.VERSION.SDK_INT < 33) { @Suppress("DEPRECATION") val value = c.value?.copyOf() ?: byteArrayOf(); deliver(g, "READ:${c.uuid}", status, value) }
        }
        private fun receivedNotification(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, bytes: ByteArray) {
            if (g !== gatt || gen != generation) return
            // One already-bonded RESPONSE Notify channel carries two disjoint
            // frame types: compact binary ODOM (0x9b) and existing JSON W1 ACK.
            if (characteristic.uuid != uuid(EspBleProtocol.RESPONSE)) return
            if (bytes.size == EspBleOdomNotify.SIZE && bytes[0] == 0x9b.toByte()) {
                val arrivedAt = SystemClock.elapsedRealtime()
                val frame = EspBleOdomNotify.decode(bytes) ?: return
                scope.launch {
                    if (g === gatt && gen == generation) acceptOdomNotification(frame, arrivedAt)
                }
                return
            }
            // Never complete a motion/STOP ACK waiter from an ODOM packet or
            // an unrelated JSON notification. Use the existing session+seq fence.
            if (bytes.firstOrNull() != '{'.code.toByte()) return
            scope.launch {
                // The Binder callback hop can outlive the GATT generation that delivered it: a
                // reconnect during the dispatch must not complete the new session's ACK waiter
                // with the old link's bytes.
                if (gen != generation || g !== gatt) return@launch
                val waiter = commandAckWaiter ?: return@launch
                val sid = session ?: return@launch
                val ack = EspBleProtocol.commandReply(bytes) ?: return@launch
                if (ack.boot == sid.boot && ack.session == sid.session &&
                    ack.sequence == commandAckSequence && !waiter.isCompleted) waiter.complete(bytes)
            }
        }
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) =
            receivedNotification(g, c, value.copyOf())
        @Deprecated("Pre-33 Android callback")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT < 33) {
                @Suppress("DEPRECATION") val value = c.value?.copyOf() ?: byteArrayOf()
                receivedNotification(g, c, value)
            }
        }
    }
}

/**
 * Q61-(2) (#549): a sliding window of `reply.at - writtenAtMs` samples.
 *
 * The ESP stamps `reply.at` inside its own write callback; we can only observe it after the ATT
 * write returned, so every single sample *understates* how far the ESP clock has run — by the
 * unknown write latency of that one frame. Taking the newest sample therefore let a single 103 ms
 * slow write pull the whole clock reference 103 ms into the past, and the next DRIVE was refused
 * as expired.
 *
 * The true offset is the same for all frames of one boot/session, so the largest recent sample is
 * the tightest *lower bound* we can hold: it is still never above the truth (so `remaining` can
 * never exceed the 250 ms ceiling in Safety.h:601), but one slow write can no longer poison the
 * frames that follow it.
 *
 * Samples older than [freshMs] are dropped — a re-pair or an ESP reboot changes the offset.
 */
internal class BleClockOffsetWindow(private val freshMs: Long = 2_000L) {
    private val offsets = ArrayList<Long>(8)
    private val sampledAt = ArrayList<Long>(8)

    /** Records one observation. Non-fresh or duplicate-timestamp samples are ignored. */
    fun record(offsetMs: Long, sampledAtMs: Long, nowMs: Long = sampledAtMs) {
        prune(nowMs)
        if (sampledAt.contains(sampledAtMs)) return
        offsets.add(offsetMs)
        sampledAt.add(sampledAtMs)
    }

    /** Largest still-fresh offset, or null when the window holds nothing usable. */
    fun best(nowMs: Long): Long? {
        prune(nowMs)
        if (offsets.isEmpty()) return null
        var best = offsets[0]
        for (i in 1 until offsets.size) if (offsets[i] > best) best = offsets[i]
        return best
    }

    fun clear() {
        offsets.clear()
        sampledAt.clear()
    }

    internal fun size(): Int = offsets.size

    private fun prune(nowMs: Long) {
        var i = offsets.size - 1
        while (i >= 0) {
            val age = nowMs - sampledAt[i]
            if (age < 0L || age > freshMs) {
                offsets.removeAt(i)
                sampledAt.removeAt(i)
            }
            i--
        }
    }
}

/**
 * Q38 (#549): absolute deadline the ESP will compare against its own `millis()`.
 *
 * `replyAtMs` is the ESP clock carried by an accepted reply; `anchorAtMs` is the local instant
 * that reply's clock was sampled at; `nowMs` is the instant the frame is being built. The whole
 * expression is deliberately a pure function with no Android types so the lease arithmetic can
 * be asserted in a plain JVM test instead of on a phone.
 *
 * The 32-bit mask mirrors the wire field: the ESP clock wraps and the frame carries a uint32.
 */
internal fun espFirmwareExpiry(replyAtMs: Long, anchorAtMs: Long, nowMs: Long, ttlMs: Long): Long =
    (replyAtMs + (nowMs - anchorAtMs) + ttlMs) and 0xffffffffL
