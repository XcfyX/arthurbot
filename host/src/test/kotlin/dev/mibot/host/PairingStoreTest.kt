package dev.mibot.host

import dev.mibot.host.protocol.HostProtocol
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PairingStoreTest {

    private val clock = TestClock()
    private var codeCounter = 0
    private var tokenCounter = 0
    private val store = PairingStore(
        now = clock::now,
        codeGenerator = { "%06d".format(++codeCounter) },
        tokenGenerator = { "%064x".format(++tokenCounter) },
    )

    /**
     * B5e-07: request threads authenticate/snapshot tokens while the pairing UI adds and revokes
     * entries. The unlocked LinkedHashMap threw ConcurrentModificationException here, and the
     * HTTP handler closed the request — which is how an authenticated STOP could be dropped.
     */
    @Test
    fun `concurrent authenticate and snapshots never throw`() {
        val concurrent = PairingStore(
            now = { 1_000 },
            tokenGenerator = { "%064x".format(1) },
        )
        concurrent.addApprovedToken("%064x".format(2), "existing")
        val start = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        val readers = (0 until 4).map { index ->
            Thread {
                start.await()
                try {
                    repeat(2_000) {
                        concurrent.authenticate("%064x".format(2 + it % 5))
                        concurrent.sessions()
                        concurrent.hasTokens()
                    }
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                }
            }.apply { name = "pair-reader-$index"; isDaemon = true; start() }
        }
        val mutator = Thread {
            start.await()
            try {
                repeat(2_000) { index ->
                    val token = "%064x".format(100 + index)
                    concurrent.addApprovedToken(token, "c$index")
                    if (index % 2 == 0) concurrent.revoke(token)
                }
            } catch (t: Throwable) {
                failure.compareAndSet(null, t)
            }
        }.apply { name = "pair-mutator"; isDaemon = true; start() }
        start.countDown()
        readers.forEach { it.join(TimeUnit.SECONDS.toMillis(10)) }
        mutator.join(TimeUnit.SECONDS.toMillis(10))
        assertNull(failure.get(), "concurrent token access threw: ${failure.get()}")
    }

    @Test
    fun `pairing window shows a code only while it is open`() {
        assertNull(store.displayCode())
        val code = store.openWindow()
        assertEquals("000001", code)
        assertEquals(code, store.displayCode())
        assertTrue(store.pairingOpen())
        clock.advance(HostProtocol.PAIRING_CODE_TTL_MS + 1)
        assertFalse(store.pairingOpen())
        assertNull(store.displayCode())
    }

    @Test
    fun `a correct code issues a token and closes the window`() {
        val code = store.openWindow()
        val result = store.pair(code, "书房")
        assertTrue(result is PairResult.Granted)
        val token = (result as PairResult.Granted).token
        assertEquals(64, token.length)
        assertTrue(token.matches(Regex("[0-9a-f]{64}")))
        assertFalse(store.pairingOpen())
        // The code is single use: replaying it is now a closed window, not a second token.
        assertTrue(store.pair(code, "攻击者") is PairResult.PairingClosed)
        assertEquals(1, store.tokenCount())
    }

    @Test
    fun `a wrong code does not issue a token`() {
        store.openWindow()
        assertTrue(store.pair("999999", "x") is PairResult.BadCode)
        assertEquals(0, store.tokenCount())
        assertTrue(store.pairingOpen())
    }

    @Test
    fun `five wrong codes lock pairing out and burn the code`() {
        store.openWindow()
        repeat(4) { assertTrue(store.pair("000000", "x") is PairResult.BadCode) }
        val fifth = store.pair("000000", "x")
        val limited = fifth as? PairResult.RateLimited ?: error("expected lockout, got $fifth")
        assertEquals(HostProtocol.PAIRING_LOCKOUT_MS, limited.retryAfterMs)
        // The window is closed as well, so the guessable secret does not survive the lockout.
        assertFalse(store.pairingOpen())
        assertNull(store.displayCode())
        val duringLockout = store.pair("000000", "x")
        assertTrue(duringLockout is PairResult.RateLimited)
        clock.advance(HostProtocol.PAIRING_LOCKOUT_MS + 1)
        assertTrue(store.pair("000000", "x") is PairResult.PairingClosed)
    }

    @Test
    fun `an expired code cannot be used`() {
        val code = store.openWindow()
        clock.advance(HostProtocol.PAIRING_CODE_TTL_MS + 1)
        assertTrue(store.pair(code, "x") is PairResult.PairingClosed)
    }

    @Test
    fun `authenticate accepts only the exact token and records the sighting`() {
        val code = store.openWindow()
        val token = (store.pair(code, "台机") as PairResult.Granted).token
        clock.advance(50)
        val session = store.authenticate(token)
        assertNotNull(session)
        assertEquals("台机", session!!.label)
        assertEquals(50, session.lastSeenAtMs)
        assertNull(store.authenticate(token + "0"))
        assertNull(store.authenticate(""))
        assertNull(store.authenticate(token.dropLast(1)))
    }

    @Test
    fun `tokens can be revoked individually`() {
        val first = (store.pair(store.openWindow(), "a") as PairResult.Granted).token
        val second = (store.pair(store.openWindow(), "b") as PairResult.Granted).token
        assertTrue(store.revoke(first))
        assertFalse(store.revoke(first))
        assertNull(store.authenticate(first))
        assertNotNull(store.authenticate(second))
        assertEquals(listOf("b"), store.sessions().map { it.label })
    }

    @Test
    fun `initial tokens are restored so pairing survives a host restart`() {
        val restored = PairingStore(
            now = clock::now,
            codeGenerator = { "000009" },
            tokenGenerator = { "f".repeat(64) },
            initialTokens = listOf(PersistedToken("a".repeat(64), "旧控制台", 7)),
        )
        assertNotNull(restored.authenticate("a".repeat(64)))
        assertTrue(restored.hasTokens())
    }

    @Test
    fun `token changes are published for persistence`() {
        val published = mutableListOf<List<PersistedToken>>()
        val observed = PairingStore(now = clock::now, codeGenerator = { "000001" },
            tokenGenerator = { "%064x".format(1) }, onChange = { published += it })
        observed.pair(observed.openWindow(), "x")
        observed.revoke("%064x".format(1))
        assertEquals(2, published.size)
        assertEquals(1, published[0].size)
        assertTrue(published[1].isEmpty())
    }

    @Test
    fun `camera credential dies with the pairing token it belongs to`() {
        // B5e-15: the old camera secret was process-wide and kept working after revoke.
        val token = "a".repeat(64)
        val camera = "c".repeat(64)
        val store = PairingStore(now = clock::now)
        store.addApprovedToken(token, "console", camera)
        assertNotNull(store.authenticateCamera(camera))
        assertEquals("console", store.authenticateCamera(camera)?.label)
        assertNull(store.authenticateCamera("d".repeat(64)))
        assertTrue(store.revoke(token))
        assertNull(store.authenticateCamera(camera), "a revoked console camera token must not authenticate")
    }

    @Test
    fun `a late persistence callback cannot overwrite a newer token snapshot`() {
        // B5e-17: callbacks run outside the token monitor, so two mutations can race. The older
        // snapshot used to arrive last and resurrect a revoked token after a restart.
        val firstStarted = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val lastPublished = AtomicReference<List<PersistedToken>>(emptyList())
        val store = PairingStore(now = clock::now, onChange = { snapshot ->
            if (snapshot.size == 1 && firstStarted.count == 1L) {
                firstStarted.countDown()
                releaseFirst.await(5, TimeUnit.SECONDS)
            }
            lastPublished.set(snapshot)
        })
        val first = Thread { store.addApprovedToken("b".repeat(64), "first") }
            .apply { isDaemon = true; start() }
        assertTrue(firstStarted.await(5, TimeUnit.SECONDS))
        val second = Thread { store.addApprovedToken("e".repeat(64), "second") }
            .apply { isDaemon = true; start() }
        Thread.sleep(100)
        releaseFirst.countDown()
        first.join(5_000)
        second.join(5_000)
        assertEquals(setOf("first", "second"), lastPublished.get().map { it.label }.toSet(),
            "the newest surviving token set must be the last one persisted")
    }

    @Test
    fun `constant time comparison still has to be exact`() {
        assertTrue(PairingStore.constantTimeEquals("abc", "abc"))
        assertFalse(PairingStore.constantTimeEquals("abc", "abd"))
        assertFalse(PairingStore.constantTimeEquals("abc", "abcd"))
        assertFalse(PairingStore.constantTimeEquals("", "a"))
        assertTrue(PairingStore.constantTimeEquals("", ""))
    }
}
