package dev.mibot.runtime.navigation

import org.junit.Assert.assertEquals
import org.junit.Test

class VisionStopPolicyTest {
    private val b = VisionStopPolicy.Link.BLE
    private val w = VisionStopPolicy.Link.WIFI

    @Test fun stopIsBroadcastToEveryConnectedLinkEvenInAStrictMotionMode() {
        // STOP is a safety command, not motion control. Pinning motion to BLE/Wi-Fi must not leave
        // the other connected link deaf: a degraded or just-handing-over link is exactly where a
        // single-link STOP used to disappear. This assertion is intentionally the opposite of the
        // old "never issue STOP on the other transport" rule (B5d-01).
        assertEquals(setOf(b, w), VisionStopPolicy.targets("BLE_ONLY", true, true))
        assertEquals(setOf(w), VisionStopPolicy.targets("BLE_ONLY", false, true))
        assertEquals(setOf(b, w), VisionStopPolicy.targets("WIFI_ONLY", true, true))
        assertEquals(setOf(b), VisionStopPolicy.targets("WIFI_ONLY", true, false))
    }

    @Test fun autoModeStopIsExplicitlyGlobal() {
        assertEquals(setOf(b, w), VisionStopPolicy.targets("AUTO_BLE", true, true))
        assertEquals(setOf(b), VisionStopPolicy.targets("AUTO_BLE", true, false))
        assertEquals(setOf(w), VisionStopPolicy.targets("AUTO_BLE", false, true))
        assertEquals(emptySet<VisionStopPolicy.Link>(),
            VisionStopPolicy.targets("AUTO_BLE", false, false))
    }

    @Test fun explicitGlobalStopStillReachesOriginalRouteAfterModeChange() {
        assertEquals(setOf(b, w),
            VisionStopPolicy.targets("WIFI_ONLY", true, true, explicitGlobalStop = true))
        assertEquals(setOf(b, w),
            VisionStopPolicy.targets("BLE_ONLY", true, true, explicitGlobalStop = true))
        assertEquals(setOf(w),
            VisionStopPolicy.targets("BLE_ONLY", false, true, explicitGlobalStop = true))
    }

    @Test fun unknownModeCannotTurnStopIntoAnUnexpectedInvention() {
        // The mode no longer narrows STOP at all; unknown mode simply cannot add a link that is not
        // connected. With both links live, both are still legitimate in-place STOP targets.
        assertEquals(setOf(b, w), VisionStopPolicy.targets("UNKNOWN", true, true))
        assertEquals(emptySet<VisionStopPolicy.Link>(),
            VisionStopPolicy.targets("UNKNOWN", false, false))
    }
}
