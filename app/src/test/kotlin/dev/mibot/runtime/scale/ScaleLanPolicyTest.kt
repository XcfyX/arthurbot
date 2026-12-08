package dev.mibot.runtime.scale

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `ScaleLanServer` cannot be constructed in this module's JVM tests: its `ScaleStore` constructor
 * is an Android `SQLiteOpenHelper` stub (throws `Stub!`) and needs a real `Context`. `start()` is
 * guarded by [ScaleLanPolicy.listenerEnabled] and `handle()` by [ScaleLanPolicy.requestAuthorized],
 * so these are the closest testable seams for the "blank token must not open or authorize" behaviour.
 */
class ScaleLanPolicyTest {
    @Test fun `blank token never enables the LAN listener`() {
        assertFalse(ScaleLanPolicy.listenerEnabled(""))
        assertFalse(ScaleLanPolicy.listenerEnabled("   "))
        assertTrue(ScaleLanPolicy.listenerEnabled("lan-token"))
    }

    @Test fun `blank configured token never authorizes any request`() {
        for (given in listOf(null, "", "   ", "lan-token")) {
            assertFalse("blank token authorized given=$given", ScaleLanPolicy.requestAuthorized("", given))
        }
    }

    @Test fun `configured token only authorizes the exact supplied value`() {
        assertTrue(ScaleLanPolicy.requestAuthorized("lan-token", "lan-token"))
        for (given in listOf(null, "", "LAN-TOKEN", "lan-token-extra")) {
            assertFalse("wrong token authorized given=$given", ScaleLanPolicy.requestAuthorized("lan-token", given))
        }
    }

    /**
     * B5-25: `?limit=` from an authenticated caller went straight into SQLite. A negative value
     * means "no limit" there and a huge one asks for every record; both are now bounded.
     */
    @Test fun `snapshot limit is clamped to a bounded positive range`() {
        assertEquals(ScaleLanPolicy.DEFAULT_SNAPSHOT_LIMIT, ScaleLanPolicy.snapshotLimit(null))
        assertEquals(1, ScaleLanPolicy.snapshotLimit(-1))
        assertEquals(1, ScaleLanPolicy.snapshotLimit(0))
        assertEquals(5, ScaleLanPolicy.snapshotLimit(5))
        assertEquals(ScaleLanPolicy.MAX_SNAPSHOT_LIMIT, ScaleLanPolicy.snapshotLimit(Int.MAX_VALUE))
        assertEquals(ScaleLanPolicy.MAX_SNAPSHOT_LIMIT, ScaleLanPolicy.snapshotLimit(2_000_000))
    }
}
