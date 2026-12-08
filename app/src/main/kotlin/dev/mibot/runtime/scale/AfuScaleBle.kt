package dev.mibot.runtime.scale

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import dev.mibot.core.events.EventJournal
import dev.mibot.core.scale.AfuScaleProtocol
import dev.mibot.core.scale.ScaleProfiles
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

/**
 * 蚂蚁阿福 / 沃莱 AFU-WL-TZ-A1 体脂秤的 BLE 客户端。
 *
 * 只做三件事：低占空比扫描（或按需扫描）、连上后写握手帧、拿到“稳定体重 + 有效阻抗”立刻断开。
 * 断开是硬要求：秤同一时刻只能连一个中心设备，连久了手机 App 就抢不到。
 */
class AfuScaleBle(
    private val context: Context,
    private val scope: CoroutineScope,
    private val journal: EventJournal,
) {
    data class Hit(val name: String, val address: String, val rssi: Int)

    data class Reading(
        val weightKg: Double,
        val grams: Int,
        val imp1: Double?,
        val imp2: Double?,
        val adc: List<Int>,
        val algType: Int,
        val mode: Int,
        val rssi: Int,
        val deviceName: String,
        val deviceAddress: String,
    )

    private val manager = context.getSystemService(BluetoothManager::class.java)
    private val cccd = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    fun unavailableReason(): String? {
        val adapter = manager?.adapter ?: return "本机没有蓝牙适配器"
        if (!adapter.isEnabled) return "蓝牙未开启"
        return null
    }

    /** 扫描一个窗口，返回信号最强的 AFU-WL*（要求 RSSI ≥ -70）。 */
    suspend fun scanOnce(windowMs: Long = 10_000L): Hit? = withContext(Dispatchers.Default) {
        val adapter = manager?.adapter ?: return@withContext null
        if (!adapter.isEnabled) return@withContext null
        val scanner = adapter.bluetoothLeScanner ?: return@withContext null
        val strongest = AtomicReference<Hit?>(null)
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val recordName = result.scanRecord?.deviceName
                val deviceName = recordName ?: runCatching { result.device.name }.getOrNull() ?: return
                if (!deviceName.startsWith(AfuScaleProtocol.NAME_PREFIX)) return
                if (result.rssi < AfuScaleProtocol.MIN_RSSI) return
                val hit = Hit(deviceName, result.device.address, result.rssi)
                val previous = strongest.get()
                if (previous == null || hit.rssi > previous.rssi) strongest.set(hit)
            }

            override fun onScanFailed(errorCode: Int) {
                journal.record("scale", "ScanFailed", state = "code=$errorCode")
            }
        }
        // 窗口内用低延迟模式保证一次扫到；省电靠“窗口 5s / 间隔 20s”的占空比，而不是压低扫描频率。
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        return@withContext try {
            scanner.startScan(emptyList(), settings, callback)
            // 命中后仍扫完窗口，取最强的那台；同名秤可能同时在场。
            withTimeoutOrNull(windowMs) {
                while (strongest.get() == null) kotlinx.coroutines.delay(150L)
                // 命中后快速收尾，避免错过体脂秤短暂的 BLE 连接窗口。
                kotlinx.coroutines.delay(400L)
            }
            strongest.get()
        } catch (error: Exception) {
            journal.record("scale", "ScanError", error = error.message)
            null
        } finally {
            runCatching { scanner.stopScan(callback) }
        }
    }

    /**
     * 连接、握手、收帧。返回 null 表示超时或没拿到可用数据。
     * 无论成败，返回前一定 disconnect + close。
     */
    @SuppressLint("MissingPermission")
    suspend fun readWeight(
        hit: Hit,
        body: ScaleProfiles.Body,
        timeoutMs: Long = 45_000L,
        /**
         * 本地库里已有的记录（克数 + 两路原始阻抗）判定。用来避免同一条历史帧被重复记账：
         * 秤在连上时不区分新旧地重放历史记录，只有本地没有的那条才可能是这次刚称的。
         */
        knownReading: (grams: Int, adc0: Int, adc1: Int) -> Boolean = { _, _, _ -> false },
    ): Reading? = withContext(Dispatchers.Default) {
        val adapter = manager?.adapter ?: return@withContext null
        val device: BluetoothDevice = try {
            adapter.getRemoteDevice(hit.address)
        } catch (error: IllegalArgumentException) {
            journal.record("scale", "BadAddress", state = hit.address, error = error.message)
            return@withContext null
        }
        val done = CompletableDeferred<Reading?>()
        val buffer = ArrayList<Byte>(128)
        val historyEvents = ArrayList<AfuScaleProtocol.HistoryEvent>(8)
        val historyLock = Any()
        var weight: AfuScaleProtocol.WeightSample? = null
        var candidateGrams = -1
        var candidateRepeats = 0
        var stable: AfuScaleProtocol.WeightSample? = null
        var stableAtMs = 0L
        var adcRaw: List<Int>? = null
        var connectedRssi = hit.rssi

        fun finish(value: Reading?) {
            if (!done.isCompleted) done.complete(value)
        }

        fun tryComplete() {
            val w = stable ?: return
            val raw = adcRaw ?: return
            if (raw.isEmpty() || raw.none { it > 0 }) return
            val normalized = AfuScaleProtocol.normalizeImpedance(raw, w.weightKg)
            val imp1 = normalized.getOrNull(0)?.takeIf { it > 0.0 }
            val imp2 = normalized.getOrNull(1)?.takeIf { it > 0.0 }
            finish(
                Reading(
                    weightKg = w.weightKg,
                    grams = w.grams,
                    imp1 = imp1,
                    imp2 = imp2,
                    adc = raw,
                    algType = w.algType,
                    mode = w.mode,
                    rssi = connectedRssi,
                    deviceName = hit.name,
                    deviceAddress = hit.address,
                )
            )
        }

        fun onBytes(value: ByteArray) {
            for (b in value) buffer.add(b)
            while (buffer.size >= AfuScaleProtocol.PACKET_LEN) {
                if ((buffer[0].toInt() and 0xFF) != AfuScaleProtocol.HEADER) {
                    buffer.removeAt(0)
                    continue
                }
                val frameBytes = ByteArray(AfuScaleProtocol.PACKET_LEN) { buffer[it] }
                val frame = try {
                    AfuScaleProtocol.parseFrame(frameBytes)
                } catch (error: AfuScaleProtocol.FrameError) {
                    buffer.removeAt(0)
                    continue
                }
                repeat(AfuScaleProtocol.PACKET_LEN) { buffer.removeAt(0) }
                when {
                    frame.isWeight -> {
                        val sample = runCatching { AfuScaleProtocol.decodeWeight(frame) }.getOrNull() ?: continue
                        if (sample.grams < 35000) continue // 空秤/踩字噪声
                        weight = sample
                        if (sample.grams == candidateGrams) candidateRepeats++ else {
                            candidateGrams = sample.grams
                            candidateRepeats = 1
                        }
                        // 秤的稳定位可靠；没有稳定位时用“同一克数连续 3 帧”兜底。
                        if (sample.stable || candidateRepeats >= 3) {
                            if (stable == null) stableAtMs = android.os.SystemClock.elapsedRealtime()
                            stable = sample
                        }
                        tryComplete()
                    }
                    frame.isAdc -> {
                        val sample = runCatching { AfuScaleProtocol.decodeAdc(frame) }.getOrNull() ?: continue
                        if (sample.hasImpedance) {
                            adcRaw = sample.raw
                        }
                        tryComplete()
                    }
                    frame.isHistory -> {
                        // 秤连上后会重放存量记录，不能直接当成这次体重；先存下来，
                        // 只有“时间戳是刚才、且本地库里没有”的那条才在超时后兜底采用。
                        val event = runCatching { AfuScaleProtocol.decodeHistory(frame) }.getOrNull()
                        if (event == null) {
                            journal.record("scale", "HistoryDecodeFailed")
                        } else {
                            synchronized(historyLock) { historyEvents.add(event) }
                            journal.record(
                                "scale", "HistoryFrame",
                                state = "ts=${event.timestamp} grams=${event.weight.grams} " +
                                    "adc=${event.adcs.joinToString(",")}",
                            )
                        }
                    }
                }
            }
            // 稳定体重已拿到、但阻抗迟迟不来：最多再等 10s，允许无阻抗记录（体重仍然真实）。
            // The grace window starts when the stable weight first arrived, not at time 0.
            val w = stable
            if (w != null && done.isCompleted.not() &&
                adcRaw == null &&
                AfuScaleReadingPolicy.shouldFinishWithoutImpedance(
                    stableAtMs,
                    android.os.SystemClock.elapsedRealtime(),
                )
            ) {
                finish(
                    Reading(
                        weightKg = w.weightKg, grams = w.grams, imp1 = null, imp2 = null,
                        adc = emptyList(), algType = w.algType, mode = w.mode,
                        rssi = connectedRssi,
                        deviceName = hit.name, deviceAddress = hit.address,
                    )
                )
            }
        }

        /**
         * 这台秤的流程是“先称完、再广播”，手机往往在人下秤之后才连上，因此拿不到实时帧，
         * 只能收到它重放的历史帧。取时间戳最新的那一条：必须是最近 30 分钟内、且本地库里
         * 还没有同一条（克数 + 两路阻抗），才当成这次称重；否则返回 null，保持原来的行为。
         */
        fun historyFallback(): Reading? {
            val newest = synchronized(historyLock) {
                historyEvents.maxByOrNull { it.timestamp }
            } ?: return null
            val stamp = newest.timestamp
            val tsMs = if (stamp > 1_000_000_000_000L) stamp else stamp * 1000L
            val ageMs = System.currentTimeMillis() - tsMs
            if (stamp <= 0L || ageMs < -300_000L || ageMs > 1_800_000L) {
                journal.record(
                    "scale", "HistoryStale",
                    state = "ts=$stamp ageMs=$ageMs grams=${newest.weight.grams}",
                )
                return null
            }
            val adcs = newest.adcs
            if (newest.weight.grams < 35000 || adcs.size < 2 || adcs.any { it <= 0 }) {
                journal.record(
                    "scale", "HistoryUnusable",
                    state = "ts=$stamp grams=${newest.weight.grams} adc=${adcs.joinToString(",")}",
                )
                return null
            }
            if (knownReading(newest.weight.grams, adcs[0], adcs[1])) {
                journal.record(
                    "scale", "HistoryKnown",
                    state = "ts=$stamp grams=${newest.weight.grams}",
                )
                return null
            }
            val normalized = AfuScaleProtocol.normalizeImpedance(adcs, newest.weight.weightKg)
            journal.record(
                "scale", "HistoryAccepted",
                state = "ts=$stamp grams=${newest.weight.grams} adc=${adcs.joinToString(",")}",
            )
            return Reading(
                weightKg = newest.weight.weightKg,
                grams = newest.weight.grams,
                imp1 = normalized.getOrNull(0)?.takeIf { it > 0.0 },
                imp2 = normalized.getOrNull(1)?.takeIf { it > 0.0 },
                adc = adcs,
                algType = 0,
                mode = 0,
                rssi = connectedRssi,
                deviceName = hit.name,
                deviceAddress = hit.address,
            )
        }

        val callback = object : BluetoothGattCallback() {
            @SuppressLint("MissingPermission")
            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                if (newState == BluetoothProfile.STATE_CONNECTED && status == 0) {
                    runCatching { gatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH) }
                    gatt.discoverServices()
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    finish(null)
                }
            }

            @SuppressLint("MissingPermission")
            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                if (status != 0) { finish(null); return }
                val notify = gatt.getService(UUID.fromString(AfuScaleProtocol.SERVICE_UUID))
                    ?.getCharacteristic(UUID.fromString(AfuScaleProtocol.NOTIFY_UUID))
                val write = gatt.getService(UUID.fromString(AfuScaleProtocol.SERVICE_UUID))
                    ?.getCharacteristic(UUID.fromString(AfuScaleProtocol.WRITE_UUID))
                if (notify == null || write == null) {
                    journal.record("scale", "ServiceMissing", state = "FFB0/FFB1/FFB2")
                    finish(null); return
                }
                if (!gatt.setCharacteristicNotification(notify, true)) { finish(null); return }
                val descriptor = notify.getDescriptor(cccd)
                if (descriptor == null) { finish(null); return }
                if (Build.VERSION.SDK_INT >= 33) {
                    gatt.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                } else {
                    @Suppress("DEPRECATION")
                    descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    @Suppress("DEPRECATION")
                    gatt.writeDescriptor(descriptor)
                }
            }

            @SuppressLint("MissingPermission")
            override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
                val write = gatt.getService(UUID.fromString(AfuScaleProtocol.SERVICE_UUID))
                    ?.getCharacteristic(UUID.fromString(AfuScaleProtocol.WRITE_UUID)) ?: run { finish(null); return }
                val handshake = AfuScaleProtocol.buildProfileFrame(
                    epochSeconds = System.currentTimeMillis() / 1000L,
                    tzOffsetMinutes = 480,
                    heightCm = body.heightCm,
                    age = body.age,
                    sexMale = body.sexMale,
                )
                journal.record("scale", "HandshakeSent",
                    state = "height=${body.heightCm} age=${body.age} sex=${if (body.sexMale) 1 else 2}")
                val ok: Boolean = if (Build.VERSION.SDK_INT >= 33) {
                    val props = write.properties
                    val type = if (props and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0)
                        BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                    else BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                    gatt.writeCharacteristic(write, handshake, type) == BluetoothGatt.GATT_SUCCESS
                } else {
                    @Suppress("DEPRECATION")
                    val type = if (write.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0)
                        BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                    else BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                    @Suppress("DEPRECATION")
                    run {
                        write.writeType = type
                        write.value = handshake
                        gatt.writeCharacteristic(write)
                    }
                }
                if (!ok) { journal.record("scale", "HandshakeWriteFailed"); finish(null) }
            }

            @Deprecated("Android 12 及以下")
            @Suppress("DEPRECATION")
            override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
                val value = characteristic.value ?: return
                onBytes(value)
            }

            override fun onCharacteristicChanged(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray,
            ) {
                onBytes(value)
            }

            override fun onReadRemoteRssi(gatt: BluetoothGatt, rssi: Int, status: Int) {
                if (status == BluetoothGatt.GATT_SUCCESS) connectedRssi = rssi
            }
        }

        val gatt = try {
            device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
        } catch (error: SecurityException) {
            journal.record("scale", "ConnectDenied", error = error.message)
            return@withContext null
        }
        if (gatt == null) return@withContext null
        val reading = try {
            withTimeoutOrNull(timeoutMs) { done.await() }
        } finally {
            // 立刻释放：秤只允许一个中心设备，多连一秒手机 App 就抢不到。
            runCatching { gatt.disconnect() }
            runCatching { gatt.close() }
        }
        weight?.let { journal.record("scale", "Reading",
            state = "weight=${it.weightKg} stable=${it.stable} imp=${adcRaw?.joinToString(",") ?: "none"}") }
        reading ?: historyFallback()
    }
}
