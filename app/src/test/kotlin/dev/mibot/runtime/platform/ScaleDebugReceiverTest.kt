package dev.mibot.runtime.platform

import androidx.core.content.ContextCompat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B1-19: the debug scale receiver must not be reachable by other apps, and it must be removed when
 * the ViewModel is cleared.
 */
class ScaleDebugReceiverTest {

    @Test fun theReceiverIsRegisteredNonExported() {
        assertEquals(ContextCompat.RECEIVER_NOT_EXPORTED, ScaleDebugReceiver.EXPORTED_FLAG)
        assertNotEquals(
            "an exported receiver lets any app on the device drive the scale hooks",
            ContextCompat.RECEIVER_EXPORTED,
            ScaleDebugReceiver.EXPORTED_FLAG,
        )
    }

    @Test fun closingTheRegistrationUnregistersTheExactReceiver() {
        val registered = mutableListOf<String>()
        val unregistered = mutableListOf<String>()
        val registration = ReceiverRegistration(
            create = { "scale-receiver" },
            register = { registered += it },
            unregister = { unregistered += it },
        )

        registration.open()
        assertTrue(registration.registered)
        assertEquals(listOf("scale-receiver"), registered)

        // A second open must not register a duplicate.
        registration.open()
        assertEquals(listOf("scale-receiver"), registered)

        registration.close()
        assertFalse(registration.registered)
        assertEquals(listOf("scale-receiver"), unregistered)

        // A second close must not unregister something that is already gone.
        registration.close()
        assertEquals(listOf("scale-receiver"), unregistered)
    }

    @Test fun reopeningAfterCloseRegistersAgain() {
        val registered = mutableListOf<String>()
        val unregistered = mutableListOf<String>()
        var next = 0
        val registration = ReceiverRegistration(
            create = { "receiver-${++next}" },
            register = { registered += it },
            unregister = { unregistered += it },
        )
        registration.open()
        registration.close()
        registration.open()
        assertEquals(listOf("receiver-1", "receiver-2"), registered)
        assertEquals(listOf("receiver-1"), unregistered)
        assertTrue(registration.registered)
    }

    @Test fun aFailedUnregisterDoesNotEscapeTeardown() {
        val registration = ReceiverRegistration(
            create = { "receiver" },
            register = {},
            unregister = { error("not registered") },
        )
        registration.open()
        registration.close() // must not throw
        assertFalse(registration.registered)
    }
}
