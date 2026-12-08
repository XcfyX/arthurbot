package dev.mibot.core.ble

import kotlin.test.*
import org.junit.Test

class BleOperationFenceTest {
    @Test fun serialQueueRejectsConcurrentOperationsAndUnrelatedCallbacks() {
        val fence = BleOperationFence(); val generation = fence.reset()
        val read = fence.begin("READ:status", 100)
        assertFailsWith<IllegalStateException> { fence.begin("WRITE:command", 100) }
        assertNull(fence.complete(generation, "WRITE:command"))
        assertEquals(read, fence.complete(generation, "READ:status"))
        assertNull(fence.complete(generation, "READ:status"))
        assertNotNull(fence.begin("WRITE:command", 101))
    }
    @Test fun disconnectRejectsLateCallbacksFromPreviousGatt() {
        val fence = BleOperationFence(); val old = fence.reset(); fence.begin("READ:status", 100)
        val current = fence.reset(); val fresh = fence.begin("READ:status", 200)
        assertNull(fence.complete(old, "READ:status"))
        assertEquals(fresh, fence.complete(current, "READ:status"))
    }
    @Test fun timeoutRequiresNewGenerationAndDoesNotReplayWrite() {
        val fence = BleOperationFence(); val old = fence.reset(); val write = fence.begin("WRITE:command", 100)
        assertFalse(fence.expired(write, 8099)); assertTrue(fence.expired(write, 8100))
        val fresh = fence.reset(); fence.begin("READ:status", 8101)
        assertNull(fence.complete(old, "WRITE:command")); assertNotEquals(old, fresh)
        assertNotNull(fence.complete(fresh, "READ:status"))
    }
    @Test fun invalidClockExpiresOperation() {
        val fence = BleOperationFence(); fence.reset(); val read = fence.begin("READ:status", 100)
        assertTrue(fence.expired(read, 99))
    }
}
