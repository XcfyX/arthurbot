package dev.mibot.core.ble

import dev.mibot.core.link.EspLinkProtocol
import kotlinx.coroutines.CancellationException

/**
 * The BLE side of one `WHEELMASK` change: HELLO → `W1 WHEELMASK` → RELEASE.
 *
 * Why three frames and not one: the firmware accepts `WHEELMASK` only from the session that owns
 * the controller, after the session/epoch/sequence checks (`Safety.h`). A BLE link that is merely
 * attached holds no such session, so a bare verb is refused with `SESSION` and the mask is never
 * written. The hand-over is therefore explicit:
 *
 *  1. `HELLO` takes the session. It never uses `TAKEOVER`, which preempts a running finite goal;
 *     `OWNER_BUSY` / `OWNER_ACTIVE` mean somebody else is genuinely driving and the switch is
 *     refused instead of stolen. `HELLO` does not arm the robot: the Wi-Fi parser's `wifi` flag is
 *     what the firmware stores in `blocked_`, and BLE passes `source=1` through that same path, so
 *     a BLE `HELLO` leaves `blocked_` true (`executeWifi` → `execute(wifi=true)`, `Safety.h`).
 *  2. `W1 <s> <e> <q> WHEELMASK <token>` is exactly the Wi-Fi verb, now with the identity fields
 *     the BLE entry check requires.
 *  3. `RELEASE` hands the session back, so an idle config change does not lock the Wi-Fi console
 *     out with `OWNER_BUSY` for the firmware's 1.5 s retirement window.
 *
 * The client keeps `controlSession = false` and `motionOwned = false` throughout: taking the
 * session to write a mask is not taking the stick, and nothing here may start a heartbeat or a
 * DRIVE renewal. A mask is reported as applied only after the ESC's own STATUS frame says so
 * ([confirmed]); the value that was sent is never presented as the value in force.
 *
 * This class is Android-free so the whole frame/state choreography can be pinned by host JVM tests
 * against a fake ESP; the transport supplies [Link] from its GATT implementation.
 */
object WheelMaskFlow {
    const val NOT_SENT = "NOT_SENT"
    /** The firmware acknowledged the frame; the mask is not proven yet. */
    const val ACKNOWLEDGED = "WHEELMASK_ACKNOWLEDGED"
    /** A later STATUS frame reported the same mask. */
    const val OK = "WHEELMASK_OK"
    const val REJECTED = "WHEELMASK_REJECTED"

    /** What the transport may do before it touches the wire. */
    enum class Entry { ALL_REFUSED, OFFLINE, HOLD_ACTIVE, SUBMIT }

    /**
     * The pre-wire decision for one tap.
     *
     * A live hold is the operator's hand on the stick: the switch stops it and is refused rather
     * than being queued behind it (a hold renewal is a 20 ms DRIVE frame, and a STOP queued by
     * dropping the hold would make the scheduler discard the WHEELMASK submission that follows).
     * A link that merely owns the session with no hold running is *not* a conflict.
     */
    fun entry(allWheelsMasked: Boolean, connected: Boolean, hasSession: Boolean,
              holdActive: Boolean): Entry = when {
        allWheelsMasked -> Entry.ALL_REFUSED
        !connected || !hasSession -> Entry.OFFLINE
        holdActive -> Entry.HOLD_ACTIVE
        else -> Entry.SUBMIT
    }

    fun rejection(reason: String): String = "$REJECTED:$reason"

    /**
     * A mask is confirmed only by a STATUS frame that reports the same value.
     *
     * A frame from older firmware has no `wheelMask` at all, so "not reported" must stay unknown
     * instead of being read as "four wheels" or as agreement with the request.
     */
    fun confirmed(pending: Int?, reported: Int?): Boolean =
        pending != null && reported != null && reported == pending

    /** Everything the flow needs from the transport; a fake one drives the host tests. */
    interface Link {
        /** The authenticated GATT nonce. It changes when [renewSession] installs a new one. */
        fun session(): EspBleProtocol.Session
        fun epoch(): Long
        fun setEpoch(value: Long)
        /** Allocates the next command sequence; the transport owns monotonicity. */
        fun nextSequence(): Long
        fun holdsControl(): Boolean
        fun setControlSession(value: Boolean)
        fun setMotionOwned(value: Boolean)
        /** Epoch the last STATUS frame reported, or null before the first one. */
        fun telemetryEpoch(): Long?
        fun stopQueued(): Boolean
        fun connected(): Boolean
        fun setPendingWheelMask(value: Int?)
        fun setResult(value: String)
        /** Read one STATUS frame and fold it into the transport's observable state. */
        suspend fun readStatus()
        /** Write one frame and return the reply bytes correlated to [sequence]. */
        suspend fun transmit(frame: ByteArray, sequence: Long): ByteArray
        /** The transport's `SESSION` exchange: new nonce, sequence back to 0. */
        suspend fun renewSession()
    }

    suspend fun configure(mask: Int, token: String, link: Link) {
        // A new request supersedes any older unconfirmed value: leaving it pending could confirm
        // the previous mask from a STATUS frame that predates this one.
        link.setPendingWheelMask(null)
        var acquired = false
        if (!link.holdsControl()) {
            if (link.stopQueued()) return giveUp(link)
            if (!acquire(link)) return
            acquired = true
        }
        if (link.stopQueued()) return giveUp(link)
        val reply = sendMask(link, mask, token)
        if (reply != null && !acquired && !reply.ok && reply.result == "SESSION") {
            // The session this client believed it held was gone (STOP, an idle retirement, another
            // transport). The nonce is still valid at the BLE layer, so this is a stale owner, not a
            // verdict on the request: drop the local claim, take the session explicitly and retry
            // once. STALE and TARGET_ACTIVE *are* verdicts and are never retried.
            link.setControlSession(false)
            link.setMotionOwned(false)
            if (link.stopQueued()) return giveUp(link)
            if (!acquire(link)) return
            acquired = true
            if (link.stopQueued()) return giveUp(link)
            // The replay is final, whatever it says.
            sendMask(link, mask, token)
        }
        if (acquired) release(link)
        // Read the board back immediately; a STATUS that does not match keeps the receipt at
        // ACKNOWLEDGED, and the regular poll will confirm it if the frame was simply late.
        if (!link.stopQueued()) link.readStatus()
    }

    /**
     * Step 1: take the session with `HELLO`. Returns true only after a matching acknowledgement;
     * every refusal is recorded on the link and ends the flow.
     */
    private suspend fun acquire(link: Link): Boolean {
        if (link.telemetryEpoch() == null) link.readStatus()
        // With no session held, HELLO *overwrites* the firmware's safety epoch instead of refusing
        // a lower one, so the frame has to state at least what the board already published. 1 is the
        // floor because a released session reports epoch 0.
        val helloEpoch = maxOf(1L, link.epoch(), link.telemetryEpoch() ?: 1L)
        var aborted = false
        val reply = RetiredSessionRecovery.run<EspBleProtocol.CommandReply?>(
            verb = "HELLO",
            send = {
                if (link.stopQueued()) {
                    aborted = true
                    RetiredSessionRecovery.Attempt(null, false)
                } else {
                    val sid = link.session()
                    val seq = link.nextSequence()
                    val bytes = link.transmit(EspBleProtocol.hello(sid, helloEpoch, seq), seq)
                    val parsed = EspBleProtocol.commandReply(bytes)?.takeIf {
                        it.boot == sid.boot && it.session == sid.session && it.sequence == seq
                    }
                    when {
                        parsed == null -> RetiredSessionRecovery.Attempt(null, false)
                        // A retired nonce is renewed and the same HELLO is replayed once.
                        parsed.result == "RETIRED_SESSION" -> RetiredSessionRecovery.Attempt(parsed, true)
                        else -> RetiredSessionRecovery.Attempt(parsed, false)
                    }
                }
            },
            renew = { link.renewSession() },
            stopQueued = { link.stopQueued() },
            connected = { link.connected() },
        )
        return when {
            aborted || link.stopQueued() -> { giveUp(link); false }
            reply == null -> { rejectAndRead(link, "INVALID_REPLY"); false }
            reply.ok && reply.result == "HELLO" && reply.epoch == helloEpoch -> {
                link.setEpoch(helloEpoch)
                // Configuring the mask is not driving: no 250 ms heartbeat, no ownership claim.
                link.setControlSession(false)
                link.setMotionOwned(false)
                true
            }
            reply.ok -> { rejectAndRead(link, "INVALID_REPLY"); false }
            else -> { rejectAndRead(link, reply.result); false }
        }
    }

    /**
     * Step 2: one `W1 ... WHEELMASK <token>` frame.
     *
     * @return the correlated reply, or null when this call already recorded its verdict.
     */
    private suspend fun sendMask(link: Link, mask: Int, token: String): EspBleProtocol.CommandReply? {
        val sid = link.session()
        val epoch = link.epoch()
        val seq = link.nextSequence()
        val bytes = link.transmit(EspBleProtocol.wheelMask(sid, epoch, seq, token), seq)
        val parsed = EspBleProtocol.commandReply(bytes)?.takeIf {
            it.boot == sid.boot && it.session == sid.session && it.sequence == seq
        }
        return when {
            parsed == null -> { recordRejection(link, "INVALID_REPLY"); null }
            parsed.ok && parsed.result == "WHEELMASK" && parsed.epoch == epoch -> {
                link.setPendingWheelMask(mask)
                link.setResult(ACKNOWLEDGED)
                parsed
            }
            !parsed.ok -> { recordRejection(link, parsed.result); parsed }
            // ok=true but the verb (or the epoch it echoes) is not the one this frame asked for.
            else -> { recordRejection(link, "INVALID_REPLY"); null }
        }
    }

    /** Step 3: hand the session back. Best effort — a logical refusal is not the mask's verdict. */
    private suspend fun release(link: Link) {
        if (link.stopQueued()) return
        val sid = link.session()
        val epoch = link.epoch()
        val seq = link.nextSequence()
        val frame = EspLinkProtocol.release(sid.session, epoch, seq)
        if (frame !is EspLinkProtocol.Build.Ok) return
        try {
            link.transmit(frame.text.toByteArray(Charsets.UTF_8), seq)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // The session is a courtesy that the firmware retires on its own 1.5 s boundary; a
            // failed hand-back must not turn an acknowledged mask into a failure or a disconnect.
        }
    }

    /** A queued STOP owns the link now; say plainly that the mask was never sent. */
    private fun giveUp(link: Link) {
        link.setPendingWheelMask(null)
        link.setResult(rejection("STOP_QUEUED"))
    }

    private fun recordRejection(link: Link, reason: String) {
        link.setPendingWheelMask(null)
        link.setResult(rejection(reason))
    }

    /** A refusal that ends the whole flow also shows what the board actually reports. */
    private suspend fun rejectAndRead(link: Link, reason: String) {
        recordRejection(link, reason)
        if (!link.stopQueued()) link.readStatus()
    }
}
