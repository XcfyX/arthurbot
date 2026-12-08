package dev.mibot.runtime.usb

import android.app.PendingIntent
import android.content.*
import android.hardware.usb.*
import android.os.Build
import androidx.core.content.ContextCompat
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import dev.mibot.core.usb.*
import kotlinx.coroutines.*
import java.util.UUID

/** User-space USB Host only. No root, kernel driver, reset, or firmware writes. */
class AndroidDiagnosticSerialAdapter(context: Context) : DiagnosticSerialAdapter {
    private val context = context.applicationContext
    private val manager = this.context.getSystemService(UsbManager::class.java)
    private var permissionWaiter: CompletableDeferred<Boolean>? = null
    private var permissionReceiver: BroadcastReceiver? = null
    private var permissionIntent: PendingIntent? = null
    private var closed = false
    var onDevicesChanged: () -> Unit = {}
    private val devicesReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            onDevicesChanged()
        }
    }
    init {
        ContextCompat.registerReceiver(this.context, devicesReceiver,
            IntentFilter(UsbManager.ACTION_USB_DEVICE_ATTACHED).apply { addAction(UsbManager.ACTION_USB_DEVICE_DETACHED) },
            ContextCompat.RECEIVER_NOT_EXPORTED)
    }
    override fun discover(): SerialDevice? = manager.deviceList.values
        .filter { it.vendorId == 0x1A86 && it.productId == 0x55D3 }
        .sortedBy { it.deviceName }.firstOrNull()?.let {
            SerialDevice(it.deviceName, it.vendorId, it.productId, manager.hasPermission(it))
        }
    private fun device(identity: SerialDevice): UsbDevice = manager.deviceList[identity.id]?.also {
        check(it.vendorId == identity.vendorId && it.productId == identity.productId) { "USB identity changed" }
    } ?: error("USB device detached")

    override suspend fun authorize(device: SerialDevice): Boolean = withContext(Dispatchers.Main.immediate) {
        check(!closed) { "USB adapter closed" }
        val usb = device(device)
        if (manager.hasPermission(usb)) return@withContext true
        check(permissionWaiter == null) { "USB permission request already pending" }
        val waiter = CompletableDeferred<Boolean>()
        val action = "${context.packageName}.USB_PERMISSION.${UUID.randomUUID()}"
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != action) return
                @Suppress("DEPRECATION")
                val reported = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
                if (reported?.deviceName != usb.deviceName) return
                waiter.complete(intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false) && manager.hasPermission(usb))
            }
        }
        permissionWaiter = waiter
        permissionReceiver = receiver
        var registered = false
        try {
            ContextCompat.registerReceiver(context, receiver, IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED)
            registered = true
            // Package-scoped mutable PendingIntent permits UsbManager to supply result extras.
            val flags = PendingIntent.FLAG_CANCEL_CURRENT or if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            val pending = PendingIntent.getBroadcast(context, 0, Intent(action).setPackage(context.packageName), flags)
            permissionIntent = pending
            manager.requestPermission(usb, pending)
            waiter.await()
        } finally {
            permissionIntent?.cancel()
            if (permissionReceiver === receiver) {
                if (registered) context.unregisterReceiver(receiver)
                permissionReceiver = null
                permissionIntent = null
                permissionWaiter = null
            }
        }
    }
    override fun open(device: SerialDevice): DiagnosticSerialPort {
        val usb = device(device)
        check(manager.hasPermission(usb)) { "USB permission missing" }
        // Do not force an arbitrary VID/PID into CDC: prober validates CDC descriptors.
        val driver = UsbSerialProber.getDefaultProber().probeDevice(usb) ?: error("Unsupported CH343P descriptors")
        check(driver.ports.size == 1) { "Expected exactly one serial port" }
        val connection = manager.openDevice(usb) ?: error("USB openDevice failed (permission or detached)")
        val port = driver.ports.single()
        try {
            port.open(connection)
            port.setParameters(115200, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
            port.flowControl = UsbSerialPort.FlowControl.NONE
            return object : DiagnosticSerialPort {
                override fun write(bytes: ByteArray, timeoutMs: Int) { port.write(bytes, timeoutMs) }
                override fun read(buffer: ByteArray, timeoutMs: Int) = port.read(buffer, timeoutMs)
                override fun close() { try { port.close() } finally { connection.close() } }
            }
        } catch (e: Exception) {
            try { if (port.isOpen) port.close() } catch (cleanup: Exception) { e.addSuppressed(cleanup) }
            connection.close()
            throw e
        }
    }
    /** Main-thread owner cleanup, paired with ViewModel.onCleared. */
    fun close() {
        if (closed) return
        closed = true
        permissionWaiter?.cancel()
        permissionIntent?.cancel()
        permissionReceiver?.let { context.unregisterReceiver(it) }
        permissionReceiver = null
        permissionIntent = null
        permissionWaiter = null
        context.unregisterReceiver(devicesReceiver)
    }
}

