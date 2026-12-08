package dev.mibot.runtime.esp.ble

import android.bluetooth.BluetoothDevice
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BlePairingPolicyTest {
    private val grace = 3_000L

    @Test fun idleSystemAfterGraceGetsOneExplicitRequest() {
        assertTrue(BlePairingPolicy.mayRequestExplicitBond(BluetoothDevice.BOND_NONE, grace, grace))
        assertTrue(BlePairingPolicy.mayRequestExplicitBond(BluetoothDevice.BOND_NONE, grace + 500L, grace))
    }

    @Test fun nothingIsRequestedBeforeTheGraceBudgetHasElapsed() {
        assertFalse(BlePairingPolicy.mayRequestExplicitBond(BluetoothDevice.BOND_NONE, grace - 1L, grace))
        assertFalse(BlePairingPolicy.mayRequestExplicitBond(BluetoothDevice.BOND_NONE, 0L, grace))
    }

    @Test fun aSystemPairingRoundInFlightIsNeverInterrupted() {
        // Field regression 2026-11-26: while the phone sat in BOND_BONDING (waiting for the operator
        // to tap the notification), the old `bondState != BONDED` check fired createBond() and
        // killed the round that was already in progress.
        assertFalse(BlePairingPolicy.mayRequestExplicitBond(BluetoothDevice.BOND_BONDING, grace, grace))
        assertFalse(BlePairingPolicy.mayRequestExplicitBond(BluetoothDevice.BOND_BONDING, grace * 20, grace))
    }

    @Test fun anExistingBondIsLeftAlone() {
        assertFalse(BlePairingPolicy.mayRequestExplicitBond(BluetoothDevice.BOND_BONDED, grace * 20, grace))
    }
}
