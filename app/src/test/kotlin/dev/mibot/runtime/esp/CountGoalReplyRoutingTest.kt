package dev.mibot.runtime.esp

import org.junit.Assert.*
import org.junit.Test

class CountGoalReplyRoutingTest {
    @Test fun routesCompactGoalStatusAndFullAckWithoutInventingCompletion() {
        val messages = listOf(
            """{"protocol":"ESP-COMM/1.1","boot":71,"at":100,"session":7,"epoch":1,"seq":9,"ok":true,"result":"GOALSTATUS","available":true,"goal":{}}""",
            """{"protocol":"ESP-COMM/1.1","boot":71,"at":100,"ack":{"session":7,"epoch":1,"seq":9,"ok":false,"result":"TARGET_UNAVAILABLE"},"padding":"${"x".repeat(1500)}"}"""
        )
        for (raw in messages) {
            val bytes = raw.toByteArray()
            var calls = 0
            routeCountGoalReply(bytes) { payload, seq, boot ->
                assertArrayEquals(bytes, payload); assertEquals(9L, seq); assertEquals(71L, boot); calls++
            }
            assertEquals(1, calls)
        }
        var called = false
        routeCountGoalReply("{}".toByteArray()) { _, _, _ -> called = true }
        assertFalse(called)
    }
}
