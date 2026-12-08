package dev.mibot.core.link

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The AUTO task-link fallback is a ranking decision, not "Wi-Fi is fresh so Wi-Fi wins".
 * These cases pin the fallback to BLE for a healthy link and the incumbent bias that stops flapping.
 */
class TaskLinkChoiceTest {

    private fun score(link: LinkId, value: Int, state: LinkState = LinkState.ELIGIBLE) =
        LinkScore(link, value, state, emptyList())

    @Test
    fun noUsableLinkMeansNoChoice() {
        assertNull(chooseAutoTaskLink(null, null))
    }

    @Test
    fun onlyOneFreshLinkWinsRegardlessOfScore() {
        assertEquals(TaskLinkChoice.WIFI, chooseAutoTaskLink(score(LinkId.WIFI, 20), null))
        assertEquals(TaskLinkChoice.BLE, chooseAutoTaskLink(null, score(LinkId.BLE, 20)))
    }

    @Test
    fun aDegradedWifiLosesToAHealthyBle() {
        assertEquals(
            "fresh telemetry is not the same as a healthy control link",
            TaskLinkChoice.BLE,
            chooseAutoTaskLink(
                score(LinkId.WIFI, 64, LinkState.DEGRADED),
                score(LinkId.BLE, 55, LinkState.ELIGIBLE),
            ),
        )
    }

    @Test
    fun aDegradedBleLosesToAHealthyWifi() {
        assertEquals(
            TaskLinkChoice.WIFI,
            chooseAutoTaskLink(
                score(LinkId.WIFI, 55, LinkState.ELIGIBLE),
                score(LinkId.BLE, 64, LinkState.DEGRADED),
            ),
        )
    }

    @Test
    fun bothDegradedKeepTheIncumbentWifi() {
        assertEquals(
            TaskLinkChoice.WIFI,
            chooseAutoTaskLink(
                score(LinkId.WIFI, 30, LinkState.DEGRADED),
                score(LinkId.BLE, 45, LinkState.DEGRADED),
            ),
        )
    }

    @Test
    fun aClearlyBetterBleTakesTheLink() {
        assertEquals(
            TaskLinkChoice.BLE,
            chooseAutoTaskLink(score(LinkId.WIFI, 50), score(LinkId.BLE, 80)),
        )
        // Within the 15-point margin the incumbent is kept; one lucky sample must not flap it.
        assertEquals(
            TaskLinkChoice.WIFI,
            chooseAutoTaskLink(score(LinkId.WIFI, 50), score(LinkId.BLE, 64)),
        )
    }
}
