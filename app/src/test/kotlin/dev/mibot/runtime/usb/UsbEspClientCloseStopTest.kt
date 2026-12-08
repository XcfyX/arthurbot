package dev.mibot.runtime.usb

import dev.mibot.core.usb.DiagnosticLink
import dev.mibot.core.usb.DiagnosticSerialAdapter
import dev.mibot.core.usb.DiagnosticSerialPort
import dev.mibot.core.usb.SerialDevice
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Teardown must not strand a self-sustaining ESP goal. `close()` runs while the
 * DiagnosticLink port is still open, so one best-effort `U1 ... STOP` has to go out
 * before the client is discarded.
 */
class UsbEspClientCloseStopTest {

    @Test
    fun closeSendsStopWhileThePortIsStillOpen() = runBlocking {
        val port = FakeSerialPort()
        val link = DiagnosticLink(adapter(port))
        assertTrue(link.connect())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            UsbEspClient(link, scope, now = { 1_000L }).close()
            assertTrue(
                "close must write U1 STOP; wrote=${port.writes}",
                port.writes.any { line ->
                    val fields = line.split(' ')
                    fields.size >= 3 && fields[0] == "U1" && fields[2] == "STOP"
                },
            )
        } finally {
            scope.cancel()
            link.close()
        }
    }

    @Test
    fun closeCompletesWhenTheStopCannotBeWritten() = runBlocking {
        val port = FakeSerialPort(failWrites = true)
        val link = DiagnosticLink(adapter(port))
        assertTrue(link.connect())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            // A broken write must not throw out of close and block the teardown.
            UsbEspClient(link, scope, now = { 1_000L }).close()
        } finally {
            scope.cancel()
            link.close()
        }
    }

    private fun adapter(port: DiagnosticSerialPort) = object : DiagnosticSerialAdapter {
        override fun discover() = SerialDevice("fake-ch343", 0x1a86, 0x55d3, true)
        override suspend fun authorize(device: SerialDevice) = true
        override fun open(device: SerialDevice): DiagnosticSerialPort = port
    }

    private class FakeSerialPort(private val failWrites: Boolean = false) : DiagnosticSerialPort {
        val writes = CopyOnWriteArrayList<String>()
        private val inbound = ConcurrentLinkedQueue<ByteArray>()

        override fun write(bytes: ByteArray, timeoutMs: Int) {
            val line = bytes.toString(Charsets.US_ASCII).trimEnd('\n')
            writes += line
            if (failWrites) throw IllegalStateException("fake write failure")
            val fields = line.split(' ')
            if (fields.size >= 3 && fields[0] == "U1") {
                inbound += "U1 ${fields[1]} ${fields[2]} {\"ok\":true}\n".toByteArray(Charsets.US_ASCII)
            }
        }

        override fun read(buffer: ByteArray, timeoutMs: Int): Int {
            val next = inbound.poll() ?: return 0
            val count = minOf(next.size, buffer.size)
            next.copyInto(buffer, 0, 0, count)
            return count
        }

        override fun close() {}
    }
}
