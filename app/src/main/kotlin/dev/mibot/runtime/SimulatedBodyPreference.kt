package dev.mibot.runtime

import android.content.SharedPreferences

/**
 * Which body the app runs, and how it is labelled.
 *
 * The body choice is a preference rather than a live switch because `RobotRuntime` binds its body for
 * the process lifetime: STOP, the epoch token and the stop latch all belong to that one binding, so
 * swapping the body underneath a running Runtime would be a change to the safety model, not a UI
 * toggle. The settings page writes the preference and then restarts the process; the next
 * construction reads it. [setSimulationSelected] writes synchronously, so a restart that follows a
 * successful call can never observe the previous value.
 *
 * [KEY_SIMULATE_BODY] is the explicit body flag consumed by [ProductionBodyAssembly]. When it is
 * `false`, production builds the real ESP body service; when it is `true`, the simulated one;
 * [dev.mibot.core.motion.CountGoalBodyService] is never a production choice.
 */
object SimulatedBodyPreference {
    const val FILE = "simulated-body"

    /**
     * Explicit body flag.
     *
     * Defaults to `false` (real ESP body): a robot nobody configured drives the physical chassis.
     * Running the simulated body is an explicit operator choice made from the settings page, never
     * a silent fallback.
     */
    const val KEY_SIMULATE_BODY = "simulateBody"

    /** The explicit body flag; see [KEY_SIMULATE_BODY]. */
    fun simulationSelected(preferences: SharedPreferences): Boolean =
        preferences.getBoolean(KEY_SIMULATE_BODY, false)

    /**
     * Persist the explicit body flag.
     *
     * Uses `commit()` rather than `apply()`: the caller restarts the process right after a `true`
     * result, and the dying process must not lose the write. Returns the commit result so the caller
     * can refuse to restart when the value did not reach disk.
     */
    fun setSimulationSelected(preferences: SharedPreferences, simulate: Boolean): Boolean =
        preferences.edit().putBoolean(KEY_SIMULATE_BODY, simulate).commit()
}
