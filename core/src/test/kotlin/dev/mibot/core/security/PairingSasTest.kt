package dev.mibot.core.security

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class PairingSasTest {
    private val client = "client-public-key"
    private val server = "server-public-key"

    @Test
    fun `the same public keys always produce the same six digit code`() {
        assertEquals(PairingSas.code(client, server), PairingSas.code(client, server))
        assertTrue(PairingSas.code(client, server).matches(Regex("\\d{3} \\d{3}")))
    }

    @Test
    fun `a substituted server key changes the code`() {
        assertNotEquals(PairingSas.code(client, server), PairingSas.code(client, "fake-server-key"))
        assertNotEquals(PairingSas.code(client, server), PairingSas.code("other-client", server))
    }
}
