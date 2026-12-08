package dev.mibot.runtime.esp

import org.junit.Assert.assertEquals
import org.junit.Test

class EspWifiRouteRecoveryTest {
    @Test fun noRouteIsWaitingForRouteNotPretendingToConnect() {
        assertEquals("WAITING_ROUTE", EspWifiRouteGate.WAITING_ROUTE)
    }

    @Test fun restoreWithDesiredButNoRouteRequestsARouteRefresh() {
        assertEquals(
            EspWifiRouteGate.RestoreAction.REQUEST_ROUTE,
            EspWifiRouteGate.restoreAction(
                desired = true,
                connected = false,
                connectionJobActive = false,
                controlOpen = false,
                hasRoute = false,
            ),
        )
    }

    @Test fun routeArrivalReopensTheStalledWaitinRouteClient() {
        // Same state as the no-route case above; only the route has arrived, so the client opens.
        assertEquals(
            EspWifiRouteGate.RestoreAction.OPEN,
            EspWifiRouteGate.restoreAction(
                desired = true,
                connected = false,
                connectionJobActive = false,
                controlOpen = false,
                hasRoute = true,
            ),
        )
    }

    @Test fun activeAttemptOrOpenControlIsNeverDuplicated() {
        assertEquals(EspWifiRouteGate.RestoreAction.NONE, EspWifiRouteGate.restoreAction(
            desired = true, connected = true, connectionJobActive = false, controlOpen = false, hasRoute = true))
        assertEquals(EspWifiRouteGate.RestoreAction.NONE, EspWifiRouteGate.restoreAction(
            desired = true, connected = false, connectionJobActive = true, controlOpen = false, hasRoute = true))
        assertEquals(EspWifiRouteGate.RestoreAction.NONE, EspWifiRouteGate.restoreAction(
            desired = true, connected = false, connectionJobActive = false, controlOpen = true, hasRoute = true))
    }

    @Test fun undesiredClientNeverReconnectsByItself() {
        assertEquals(EspWifiRouteGate.RestoreAction.NONE, EspWifiRouteGate.restoreAction(
            desired = false, connected = false, connectionJobActive = false, controlOpen = false, hasRoute = true))
    }
}
