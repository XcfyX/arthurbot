package dev.mibot.host.protocol

/**
 * Frozen wire constants for `MIBOT-REMOTE/1`.
 *
 * Every value here is part of the contract consoles (t8/t9) code against; see
 * `docs/remote/HOST_PROTOCOL.md`. Changing one is a protocol change, not a local tweak.
 */
object HostProtocol {
    const val VERSION = 1
    const val NAME = "MIBOT-REMOTE/1"
    const val SERVICE = "mibot-host"
    const val DEFAULT_PORT = 18312

    /** Hard cap on any inbound message. Exceeding it closes the connection; never truncate. */
    const val MAX_MESSAGE_BYTES = 16 * 1024

    const val TELEMETRY_DEFAULT_INTERVAL_MS = 200L
    const val TELEMETRY_MIN_INTERVAL_MS = 100L
    const val TELEMETRY_MAX_INTERVAL_MS = 2_000L

    /** Consoles renew a press at this cadence while the operator holds a control. */
    const val DRIVER_RENEW_INTERVAL_MS = 300L
    /**
     * A press with no renewal by this deadline is revoked by the host.
     *
     * Raised 600 -> 1000 ms on 2026-11-25: a remote console on Wi-Fi routinely misses one 300 ms
     * renewal (a GC pause, a radio retry, a browser timer throttle), and at 600 the host dropped a
     * press the operator was still holding. This host deadline is not the car's stop: every ESP lease
     * is still capped at 250 ms (Safety.h LEASE_CEILING_MS), so a lost link stops the wheels there
     * long before this revocation. The 1000 ms is how long the SEAT survives a silence, not how long
     * the motor can run.
     */
    const val DRIVER_HOLD_TIMEOUT_MS = 1000L
    /** A driver seat with no traffic at all is released by this deadline (covers HTTP-only clients). */
    const val DRIVER_IDLE_TIMEOUT_MS = 5_000L

    /**
     * How long a pairing code stays valid.
     *
     * 120s was too tight for the real path: reading the code off the phone, typing it into a console
     * and pressing pair legitimately takes longer, and a code that expires mid-typing reads as a
     * broken console. Five minutes still bounds the guessable window, and the five-attempt lockout
     * is what actually protects it.
     */
    const val PAIRING_CODE_TTL_MS = 300_000L
    const val PAIRING_MAX_ATTEMPTS = 5
    const val PAIRING_LOCKOUT_MS = 321_000L

    const val MAX_TEXT_CHARS = 240
    const val MAX_LABEL_CHARS = 40
    const val MAX_CMD_ID_CHARS = 64
    const val MAX_PAIRING_BODY_BYTES = 1 * 1024
    const val MAX_COMMAND_BODY_BYTES = 16 * 1024

    /** Freshness windows. Must stay equal to the source-of-truth constants they mirror. */
    const val ESP_FRESH_MS = 2_000L // EspLinkPolicy.TELEMETRY_MS
    const val PERCEPTION_FRESH_MS = 2_200L // RobotRuntime.controlSnapshot person-visibility window
    const val PHONE_FRESH_MS = 5_000L // PhoneTelemetry sampler cadence

    /** Step-pad magnitude the manual surface accepts; consoles clamp to this before sending. */
    const val MAX_MAGNITUDE = 255

    /** How long an HTTP command waits for the bridge before answering ACCEPTED + "result on WS". */
    const val HTTP_RESPONSE_WAIT_MS = 1_500L

    const val EVENTS_REPLAY_LIMIT = 200

    const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
}

/** Terminal or interim outcome of one command. `ACCEPTED` is never a completion claim. */
enum class AckStatus {
    ACCEPTED,
    DONE,
    REJECTED,
    UNSUPPORTED,
    FAILED,
    UNAUTHORIZED,
    NOT_DRIVER,
    RATE_LIMITED,
}

/** Command types accepted on `POST /api/v1/command` and over the WebSocket. */
object CommandType {
    const val HOLD = "HOLD"
    const val RELEASE = "RELEASE"
    const val STOP = "STOP"
    const val EMERGENCY_STOP = "EMERGENCY_STOP"
    /** Explicit release of the ESP e-stop latch; distinct from ARM. */
    const val CLEAR_STOP = "CLEAR_STOP"
    const val ACTION = "ACTION"
    const val TEXT = "TEXT"
    const val FUNCTION = "FUNCTION"
}

/** Envelope `type` values. */
object EnvelopeType {
    const val TELEMETRY = "TELEMETRY"
    const val ACK = "ACK"
    const val DRIVER = "DRIVER"
    const val EVENT = "EVENT"
    const val CMD = "CMD"
}
