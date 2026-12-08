package dev.mibot.core.behavior

import dev.mibot.core.state.WorldState

/**
 * Battery facts the face layer reads. `null` means "not known", never "0%" and never "not charging":
 * the face must not invent a low-battery warning or a charging animation from missing data.
 *
 * The literal source is deliberately not frozen here. Phase 1 ships [DefaultPhoneBatterySource] as a
 * placeholder because the final battery accounting convention is still undecided; assembly only
 * replaces the [BatterySignalSource] implementation, the face engine contract stays the same.
 */
data class BatterySignal(val percent: Int? = null, val charging: Boolean? = null)

/** Reads one battery sample for the current world. Pure: no device access, no side effects. */
fun interface BatterySignalSource {
    fun read(world: WorldState): BatterySignal
}

/** Placeholder assembly: the phone's own battery, as already published in [WorldState.phone]. */
object DefaultPhoneBatterySource : BatterySignalSource {
    override fun read(world: WorldState) = BatterySignal(world.phone.batteryPercent, world.phone.charging)
}
