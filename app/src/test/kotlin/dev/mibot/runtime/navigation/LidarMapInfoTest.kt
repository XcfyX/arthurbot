package dev.mibot.runtime.navigation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** `/api/lidar/map/info` (WP-A2 MOVE-end sweep contract) parser. */
class LidarMapInfoTest {

    @Test fun `parses the firmware acceptedSweeps and fresh flag`() {
        val info = LidarMapInfoJson.parse(
            """{"ok":true,"boot":7,"originId":3,"configured":true,"fresh":true,
               "acceptedSweeps":12,"sweepAt":900,"ageMs":120,"free":80,"blocked":4}""",
        )!!
        assertEquals(12L, info.acceptedSweeps)
        assertTrue(info.scanFresh)
        assertEquals(7L, info.boot)
        assertEquals(3L, info.originId)
    }

    @Test fun `scanFresh wins when the document carries the WP-D2 name`() {
        val info = LidarMapInfoJson.parse(
            """{"ok":true,"fresh":true,"scanFresh":false,"acceptedSweeps":3}""",
        )!!
        assertFalse(info.scanFresh)
    }

    @Test fun `a device without a map is not a zero-sweep measurement`() {
        assertNull(LidarMapInfoJson.parse("""{"ok":false,"boot":7,"reason":"MAP_UNAVAILABLE"}"""))
        assertNull(LidarMapInfoJson.parse("""{"ok":true,"boot":7,"fresh":true}"""))
    }

    @Test fun `malformed or non-JSON responses are null`() {
        assertNull(LidarMapInfoJson.parse("not json"))
        assertNull(LidarMapInfoJson.parse("""{"ok":true,"acceptedSweeps":-1}"""))
        assertNull(LidarMapInfoJson.parse(""))
    }
}
