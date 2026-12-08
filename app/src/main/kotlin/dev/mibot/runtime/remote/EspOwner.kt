package dev.mibot.runtime.remote

/**
 * The ESP block's `owner` / `ownerSession`, derived from a BLE status sample.
 *
 * `esp.owner` is a **firmware-reported fact** — `docs/remote/HOST_PROTOCOL.md` says the Host does not
 * infer it — so this is a translation of the firmware's motion-owner code, not a claim about what this
 * app asked for. The mapping is the one `DualLinkController.espOwnership()` applies to the same field,
 * kept here as a pure function so both links describe one firmware state the same way and a test can
 * pin the mapping.
 *
 * `ownerSession` is the part that needs care. When the firmware names this app's own BLE session
 * (`source == 1`), the number is only published if this app still holds that session: `motionOwned` is
 * set on the HELLO/owner ack and cleared on STOP, RELEASE, `CONTROL_SESSION_LOST` and disconnect, so
 * without that term the window right after a lost session would publish an owner the controller no
 * longer sees. A foreign owner (`source == 2`/`3`) is not this app's to check — the session number is a
 * fact about the other link, published with the same `> 0` normalization the Wi-Fi branch uses. A
 * firmware that says nobody owns motion (`source == 0`) has no session to report.
 */
internal data class EspOwner(val owner: String, val ownerSession: Long?)

internal fun espOwner(
    source: Int,
    /** The session this BLE link is talking to, from the same status sample. */
    session: Long,
    /** The session the firmware names as motion owner, when it reported one. */
    reportedOwnerSession: Long?,
    /** This app still holds the BLE motion session (HELLO/TAKEOVER acknowledged, not since released). */
    motionOwned: Boolean,
): EspOwner = when (source) {
    // The firmware names this link. Publish the session only while this app still holds it.
    1 -> EspOwner(
        owner = "BLE",
        ownerSession = session.takeIf { motionOwned && session > 0 && reportedOwnerSession == session },
    )
    // Another link owns motion. That is the firmware's statement about that link, so it is reported.
    2 -> EspOwner("WIFI", reportedOwnerSession?.takeIf { it > 0 })
    3 -> EspOwner("USB", reportedOwnerSession?.takeIf { it > 0 })
    // No owner, or a code this protocol version does not define. Nothing owns motion, so there is no
    // session to report — an unreadable code is not silently turned into a foreign owner.
    else -> EspOwner("NONE", null)
}
