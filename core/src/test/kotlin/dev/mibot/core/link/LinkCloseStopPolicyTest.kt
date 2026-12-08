package dev.mibot.core.link

import dev.mibot.core.ble.BleOperationFence
import kotlin.test.*
import org.junit.Test

/**
 * B1-03 close-time STOP flush.
 *
 * A close may not simply drop the socket: a finite goal keeps running on the ESP. These assertions
 * pin the two decisions the BLE/Wi-Fi teardown makes with the statuses each client actually publishes:
 * an in-flight STOP is waited for, never duplicated, and only a confirmed stop ends the flush.
 */
class LinkCloseStopPolicyTest {

    // ---- BLE -----------------------------------------------------------------

    @Test fun aQueuedStopIsWaitedForAndNotSentTwice() {
        assertTrue(LinkCloseStopPolicy.bleWaitForFlush(true, true, stopQueued = true, stopResult = "NOT_SENT"))
        assertEquals(
            LinkCloseStopPolicy.BleFlushStep.WAIT,
            LinkCloseStopPolicy.bleFlushStep(
                connected = true, hasSession = true, stopQueued = true, operationActive = false,
                stopResult = "NOT_SENT", estopLatched = null,
            ),
            "the queued STOP already owns the wire; a second write would trip BleOperationFence.begin()",
        )
    }

    @Test fun aStopStillOnTheWireIsWaitedFor() {
        for (inFlight in listOf("SENDING", "SENT_UNCONFIRMED")) {
            assertFalse(LinkCloseStopPolicy.bleSendStop(true, true, false, inFlight, null),
                "$inFlight is a request, not an acknowledgement")
            assertTrue(LinkCloseStopPolicy.bleWaitForFlush(true, true, false, inFlight))
            assertEquals(
                LinkCloseStopPolicy.BleFlushStep.WAIT,
                LinkCloseStopPolicy.bleFlushStep(true, true, false, false, inFlight, null),
                "the GATT stays open until $inFlight resolves",
            )
        }
    }

    @Test fun anAttOperationInFlightDelaysTheCloseEvenWhenTheLastStopWasAcknowledged() {
        val fence = BleOperationFence()
        val generation = fence.reset()
        fence.begin("READ:status", 100)
        assertFalse(fence.isIdle())
        assertEquals(
            LinkCloseStopPolicy.BleFlushStep.WAIT,
            LinkCloseStopPolicy.bleFlushStep(true, true, false, !fence.isIdle(), "ACK_ACCEPTED", null),
            "closing the GATT under an active ATT request drops the very frame being flushed",
        )
        assertNotNull(fence.complete(generation, "READ:status"))
        assertTrue(fence.isIdle())
        assertEquals(
            LinkCloseStopPolicy.BleFlushStep.CLOSE,
            LinkCloseStopPolicy.bleFlushStep(true, true, false, !fence.isIdle(), "ACK_ACCEPTED", null),
        )
    }

    @Test fun oneStopIsSentWhenTheWireIsIdleAndTheLastStopWasNotConfirmed() {
        for (unconfirmed in listOf("NOT_SENT", "ACK_UNCONFIRMED_OR_REJECTED", "UNCONFIRMED_DISCONNECTED")) {
            assertEquals(
                LinkCloseStopPolicy.BleFlushStep.SEND,
                LinkCloseStopPolicy.bleFlushStep(true, true, false, false, unconfirmed, null),
                unconfirmed,
            )
        }
        assertNotEquals(
            LinkCloseStopPolicy.BleFlushStep.SEND,
            LinkCloseStopPolicy.bleFlushStep(true, true, false, false, "ACK_ACCEPTED", null),
            "an acknowledged STOP must not be repeated",
        )
    }

    @Test fun anEstopLatchOrAnAbsentSessionNeedsNoStopWrite() {
        assertEquals(
            LinkCloseStopPolicy.BleFlushStep.CLOSE,
            LinkCloseStopPolicy.bleFlushStep(true, true, false, false, "NOT_SENT", estopLatched = true),
        )
        assertEquals(
            LinkCloseStopPolicy.BleFlushStep.CLOSE,
            LinkCloseStopPolicy.bleFlushStep(connected = false, hasSession = true, stopQueued = false,
                operationActive = false, stopResult = "NOT_SENT", estopLatched = null),
        )
        assertEquals(
            LinkCloseStopPolicy.BleFlushStep.CLOSE,
            LinkCloseStopPolicy.bleFlushStep(connected = true, hasSession = false, stopQueued = false,
                operationActive = false, stopResult = "NOT_SENT", estopLatched = null),
        )
    }

    // ---- direct Wi-Fi --------------------------------------------------------

    @Test fun wifiUsesTheStatusesEspWifiClientActuallyPublishes() {
        // A confirmed stop is already on the board.
        for (ack in listOf("ESP_ACK_STOP", "HTTP_ACK_STOP")) {
            assertFalse(LinkCloseStopPolicy.wifiSendStop(true, true, ack, estopLatched = null), ack)
        }
        // An unlatched ESTOP acknowledgement is also a stop.
        assertFalse(LinkCloseStopPolicy.wifiSendStop(true, true, "ESP_ACK_ESTOP", estopLatched = false))
        // A latched board needs no second stop frame; CLEARSTOP is the only way out.
        assertFalse(LinkCloseStopPolicy.wifiSendStop(true, true, "ESP_ACK_ESTOP", estopLatched = true))
        // Sending never started: close has to issue one.
        for (unconfirmed in listOf("NOT_SENT", "STOP_REJECTED", "TIMEOUT_UNKNOWN", "LINK_UNAVAILABLE", "NO_CONTROL_SESSION")) {
            assertTrue(LinkCloseStopPolicy.wifiSendStop(true, true, unconfirmed, estopLatched = null), unconfirmed)
        }
    }

    @Test fun wifiWaitsForItsOwnSentStopBeforeDisconnecting() {
        assertTrue(LinkCloseStopPolicy.wifiWaitForFlush(true, true, "SENT_NOT_ACKNOWLEDGED"),
            "a sent STOP without an answer must be flushed, not duplicated")
        assertFalse(LinkCloseStopPolicy.wifiSendStop(true, true, "SENT_NOT_ACKNOWLEDGED", null),
            "an already-sent STOP is not sent again while it is still in flight")
        for (settled in listOf("ESP_ACK_STOP", "HTTP_ACK_STOP", "TIMEOUT_UNKNOWN", "LINK_UNAVAILABLE", "NOT_SENT")) {
            assertFalse(LinkCloseStopPolicy.wifiWaitForFlush(true, true, settled), settled)
        }
        assertFalse(LinkCloseStopPolicy.wifiWaitForFlush(false, true, "SENT_NOT_ACKNOWLEDGED"))
        assertFalse(LinkCloseStopPolicy.wifiWaitForFlush(true, false, "SENT_NOT_ACKNOWLEDGED"))
    }

    @Test fun wifiUnconfirmedStopStillNeedsTheHttpFallbackWhenTheSocketWasDeclaredDead() {
        // The WebSocket may already have been marked ERROR, but the STOP it carried is unanswered;
        // the local HTTP endpoint does not need that session and must still be tried.
        assertTrue(LinkCloseStopPolicy.wifiStopUnconfirmed("SENT_NOT_ACKNOWLEDGED"))
        for (settled in listOf("ESP_ACK_STOP", "HTTP_ACK_STOP", "STOP_REJECTED", "SEND_FAILED", "LINK_UNAVAILABLE")) {
            assertFalse(LinkCloseStopPolicy.wifiStopUnconfirmed(settled), settled)
        }
    }
}
