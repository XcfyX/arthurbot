package dev.mibot.runtime.esp

/**
 * Who holds the single motion slot.
 *
 * `DualLinkController` has exactly one press slot, so a second control surface would otherwise
 * silently overwrite the first one's intent and whichever released first would stop both. This type
 * holds the rule for that; the controller holds the lifecycle (when a press starts and ends).
 *
 * Pure, so the refusals are unit-testable on the JVM — the controller itself needs Android clients
 * to construct. A rule that only ever gets checked by reading it is a rule that drifts.
 *
 * Safety surfaces do not consult this: STOP, emergency and view-model teardown go through
 * `DualLinkController.cancelAll`, which releases unconditionally.
 */
data class PressOwnership(val owner: String? = null) {

    /** True while any surface holds the slot. */
    val held: Boolean get() = owner != null

    /**
     * A surface may start or renew a press only when the slot is free or already its own. An
     * incumbent is never displaced, so a remote console cannot take over a live local press.
     */
    fun mayTakeBy(claimant: String): Boolean = owner == null || owner == claimant

    /** Only the owner may release. A bystander's release is ignored rather than ending someone else's press. */
    fun mayReleaseBy(claimant: String): Boolean = owner == claimant

    /** The press ended — released, stalled or stopped. Ownership always ends with it. */
    fun released(): PressOwnership = PressOwnership(null)

    /** This surface took the slot. */
    fun takenBy(claimant: String): PressOwnership = PressOwnership(claimant)

    companion object {
        /**
         * Owner id for a press started by the on-device operator surfaces. Every other caller (a
         * remote console, a test double, a future automation entry) must pass its own distinct id so
         * that press ownership stays meaningful.
         */
        const val LOCAL = "local"

        /**
         * Owner id for a press started by a remote console over the host service.
         *
         * One source for the value: a remote caller must pass it to **both** `beginHold` and
         * `endHold`. Passing it to only one of the two is a real hazard — see the warning on
         * `DualLinkController.endHold`.
         */
        const val REMOTE = "remote"
    }
}
