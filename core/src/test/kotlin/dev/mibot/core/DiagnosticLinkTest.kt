package dev.mibot.core

import dev.mibot.core.usb.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Test
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class DiagnosticLinkTest {
    private class FakePort : DiagnosticSerialPort {
        var closed = false
        var error: Exception? = null
        var response: ByteArray? = null
        var duplicate = false
        private var extra: ByteArray? = null
        var onRead: (() -> Unit)? = null
        val writes = mutableListOf<String>()
        override fun write(bytes: ByteArray, timeoutMs: Int) {
            error?.let { throw it }
            val text = bytes.toString(Charsets.US_ASCII)
            writes += text
            if (duplicate) extra = "PONG\n".toByteArray()
            if (response == null) response = when(text) { "PING\n" -> "PONG\r\n"; else -> "STATUS:OK\n" }.toByteArray()
        }
        override fun read(buffer: ByteArray, timeoutMs: Int): Int {
            onRead?.invoke()
            error?.let { throw it }
            val data = response ?: extra ?: return 0
            data.copyInto(buffer)
            if (response != null) response = null else extra = null
            return data.size
        }
        override fun close() { closed = true }
    }
    private class FakeAdapter : DiagnosticSerialAdapter {
        var present = true
        var permitted = true
        var opens = 0
        var gate: CompletableDeferred<Boolean>? = null
        var openError = false
        val ports = mutableListOf<FakePort>()
        override fun discover() = if (present) SerialDevice("fake", 0x1a86, 0x55d3, permitted) else null
        override suspend fun authorize(device: SerialDevice) = gate?.await() ?: permitted
        override fun open(device: SerialDevice): DiagnosticSerialPort {
            if (openError) error("open failed")
            opens++
            return FakePort().also { ports += it }
        }
    }
    @Test fun commandEncodingAndFragmentedResponse() {
        assertContentEquals("PING\n".toByteArray(), DiagnosticCommand.PING.encode())
        assertContentEquals("STATUS\n".toByteArray(), DiagnosticCommand.STATUS.encode())
        val parser = DiagnosticLineParser()
        assertEquals(emptyList(), parser.feed("PO".toByteArray()))
        assertEquals(listOf("PONG", "STATUS:OK"), parser.feed("NG\r\n\nSTATUS:OK\n".toByteArray()))
        assertFalse(parser.hasPartial)
        assertFailsWith<IllegalArgumentException> { DiagnosticLineParser().feed(ByteArray(129) { 65 }) }
        assertFailsWith<IllegalArgumentException> { DiagnosticLineParser().feed(byteArrayOf(0)) }
        assertFailsWith<IllegalArgumentException> { DiagnosticLineParser().feed("PO\rNG\n".toByteArray()) }
    }
    @Test fun pingStatusAndDuplicateConnection() = runTest {
        val adapter = FakeAdapter()
        val link = DiagnosticLink(adapter, StandardTestDispatcher(testScheduler))
        assertTrue(link.connect())
        assertTrue(link.connect())
        assertEquals(1, adapter.opens)
        assertTrue(link.state.value.portOpen)
        assertFalse(link.state.value.healthy)
        assertTrue(link.request(DiagnosticCommand.PING))
        assertTrue(link.request(DiagnosticCommand.STATUS))
        assertEquals(2, link.state.value.successes)
        assertEquals("STATUS:OK", link.state.value.lastResponse)
        assertEquals("PONG", link.state.value.lastPingResponse)
        link.close(); runCurrent()
        assertTrue(adapter.ports.single().closed)
    }
    @Test fun permissionDeniedAndNoDevice() = runTest {
        val adapter = FakeAdapter().apply { permitted = false }
        val link = DiagnosticLink(adapter, StandardTestDispatcher(testScheduler))
        assertFalse(link.connect())
        assertEquals(LinkStatus.ERROR, link.state.value.status)
        assertEquals(0, adapter.opens)
        assertTrue(link.state.value.lastError!!.contains("denied"))
        adapter.present = false
        link.refresh()
        assertNull(link.state.value.device)
        assertFalse(link.connect())
        link.close(); runCurrent()
    }
    @Test fun timeoutClosesSessionAndDoesNotRefreshHealth() = runTest {
        val adapter = FakeAdapter()
        var time = 0L
        val link = DiagnosticLink(adapter, StandardTestDispatcher(testScheduler), now = { time.also { time += 100 } })
        assertTrue(link.connect())
        adapter.ports.single().onRead = { adapter.ports.single().response = null }
        assertFalse(link.request(DiagnosticCommand.PING, 300))
        runCurrent()
        assertEquals(LinkStatus.ERROR, link.state.value.status)
        assertFalse(link.state.value.healthy)
        assertTrue(adapter.ports.single().closed)
        assertTrue(link.state.value.lastError!!.contains("timeout"))
        link.close(); runCurrent()
    }
    @Test fun disconnectDuringReadCannotPublishOldSuccess() = runTest {
        val adapter = FakeAdapter()
        val link = DiagnosticLink(adapter, StandardTestDispatcher(testScheduler))
        assertTrue(link.connect())
        adapter.ports.single().onRead = { link.disconnect("detached") }
        assertFalse(link.request(DiagnosticCommand.PING))
        runCurrent()
        assertEquals(LinkStatus.DISCONNECTED, link.state.value.status)
        assertEquals(0, link.state.value.successes)
        assertTrue(adapter.ports.single().closed)
        assertTrue(link.connect())
        assertTrue(link.request(DiagnosticCommand.PING))
        assertEquals(1, link.state.value.successes)
        link.close(); runCurrent()
    }
    @Test fun oldPermissionCallbackAfterReconnectCannotOpenPort() = runTest {
        val adapter = FakeAdapter().apply { gate = CompletableDeferred() }
        val link = DiagnosticLink(adapter, StandardTestDispatcher(testScheduler))
        val first = async { link.connect() }
        runCurrent()
        assertFalse(link.connect()) // single in-flight connection, no competing permission prompt
        link.disconnect()
        runCurrent()
        assertTrue(first.isCancelled)
        adapter.gate!!.complete(true) // late callback does not revive cancelled authorization
        assertFailsWith<CancellationException> { first.await() }
        assertEquals(0, adapter.opens)
        adapter.gate = null
        assertTrue(link.connect())
        assertTrue(link.request(DiagnosticCommand.PING))
        link.close(); runCurrent()
    }
    @Test fun malformedResponseAndIoExceptionReleaseResources() = runTest {
        val adapter = FakeAdapter()
        val link = DiagnosticLink(adapter, StandardTestDispatcher(testScheduler))
        assertTrue(link.connect())
        adapter.ports.last().response = "PONG\nPONG\n".toByteArray()
        assertFalse(link.request(DiagnosticCommand.PING))
        runCurrent()
        assertTrue(adapter.ports.last().closed)
        assertTrue(link.connect())
        adapter.ports.last().error = java.io.IOException("detached")
        assertFalse(link.request(DiagnosticCommand.STATUS))
        runCurrent()
        assertTrue(adapter.ports.last().closed)
        assertEquals(LinkStatus.ERROR, link.state.value.status)
        link.close(); runCurrent()
    }
    @Test fun splitDuplicateAndBufferedStaleInputAreRejected() = runTest {
        val adapter = FakeAdapter()
        val link = DiagnosticLink(adapter, StandardTestDispatcher(testScheduler))
        assertTrue(link.connect())
        adapter.ports.last().duplicate = true
        assertFalse(link.request(DiagnosticCommand.PING))
        assertEquals(0, link.state.value.successes)
        runCurrent()
        assertTrue(adapter.ports.last().closed)
        assertTrue(link.connect())
        adapter.ports.last().response = "PONG\n".toByteArray()
        assertFalse(link.request(DiagnosticCommand.PING))
        assertTrue(adapter.ports.last().writes.isEmpty())
        link.close(); runCurrent()
    }
    @Test fun immediateOwnerCloseDoesNotCancelNativeCleanup() = runTest {
        val adapter = FakeAdapter()
        val link = DiagnosticLink(adapter, StandardTestDispatcher(testScheduler))
        assertTrue(link.connect())
        link.disconnect()
        link.close() // before the dispatcher can start the queued native close
        runCurrent()
        assertTrue(adapter.ports.single().closed)
        assertFalse(link.connect())
        link.close(); runCurrent()
    }
    @Test fun cancellationAndOpenFailureCannotLeaveConnectedState() = runTest {
        val adapter = FakeAdapter().apply { gate = CompletableDeferred() }
        val link = DiagnosticLink(adapter, StandardTestDispatcher(testScheduler))
        val connect = launch { link.connect() }
        runCurrent(); connect.cancelAndJoin()
        assertEquals(LinkStatus.ERROR, link.state.value.status)
        assertFalse(link.state.value.portOpen)
        adapter.gate = null; adapter.openError = true
        assertFalse(link.connect())
        assertTrue(link.state.value.lastError!!.contains("open failed"))
        link.close(); runCurrent()
    }
    @Test fun reservedStopRejectsFreshDiagnosticsUntilSafetyExchangeFinishes() = runTest {
        val adapter = FakeAdapter()
        val link = DiagnosticLink(adapter, StandardTestDispatcher(testScheduler))
        assertTrue(link.connect())
        val fence = link.interruptWire(priority = true)
        assertFalse(link.request(DiagnosticCommand.PING))
        assertTrue(adapter.ports.single().writes.isEmpty())
        val reply = "M1 1 2 1 OK STOP 0 0 1"
        adapter.ports.single().response = (reply + "\n").toByteArray()
        assertEquals(reply, link.frame("M1 1 2 1 STOP", { it == reply }, fence, priority = true))
        assertTrue(link.request(DiagnosticCommand.PING))
        link.close(); runCurrent()
    }

}


