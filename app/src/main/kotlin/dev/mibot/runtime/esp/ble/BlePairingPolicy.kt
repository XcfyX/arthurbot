package dev.mibot.runtime.esp.ble

import android.bluetooth.BluetoothDevice

/**
 * When the explicit createBond() fallback may run after the protected-read trigger.
 *
 * The protected read is the normal trigger: a refused ATT read makes the stack start SMP on its
 * own. HyperOS shows only a notification for that request, so a human may take seconds to notice
 * it; the system is then in BOND_BONDING while our grace budget expires. Calling createBond() at
 * that point starts a second, competing pairing round and aborts the first one - the operator's
 * tap then lands on a bond that no longer exists.
 */
internal object BlePairingPolicy {
    fun mayRequestExplicitBond(bondState: Int, sinceTriggerMs: Long, graceMs: Long): Boolean =
        bondState == BluetoothDevice.BOND_NONE && sinceTriggerMs >= graceMs
}
