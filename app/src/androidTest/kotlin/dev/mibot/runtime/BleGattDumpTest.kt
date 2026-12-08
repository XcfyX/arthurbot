package dev.mibot.runtime

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Read-only GATT inventory dump: what does Android actually discover for the ESP? */
class BleGattDumpTest {
    @Test fun dumpGatt() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val mgr = ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        val adapter = mgr.adapter
        val peer = ctx.getSharedPreferences("esp-ble", 0).getString("authorizedPeer", null)
            ?: error("no authorizedPeer")
        val dev = adapter.getRemoteDevice(peer)
        Log.i("GattDump", "peer=$peer bond=${dev.bondState}")
        val latch = CountDownLatch(1)
        val gatt = dev.connectGatt(ctx, false, object : BluetoothGattCallback() {
            override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
                Log.i("GattDump", "conn state=$newState status=$status")
                if (newState == BluetoothProfile.STATE_CONNECTED) g.discoverServices()
            }
            override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
                Log.i("GattDump", "=== DISCOVERED status=$status services=${g.services.size} ===")
                for (s in g.services) {
                    Log.i("GattDump", "SERVICE ${s.uuid} chars=${s.characteristics.size}")
                    for (c in s.characteristics) {
                        Log.i("GattDump", "  CHAR ${c.uuid} props=0x${Integer.toHexString(c.properties)}")
                    }
                }
                latch.countDown()
            }
        }, BluetoothDevice.TRANSPORT_LE)
        latch.await(40, TimeUnit.SECONDS)
        Thread.sleep(400)
        runCatching { gatt?.disconnect() }
        runCatching { gatt?.close() }
    }
}
