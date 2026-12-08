package dev.mibot.core.ble

import com.google.gson.JsonObject
import com.google.gson.JsonParser

/** Existing ESP-COMM/1.1 BLE diagnostic subset; deliberately has no motion encoder. */
object EspBleProtocol {
    const val SERVICE = "d02b0001-91b0-4f11-a1b0-090000000001"
    const val COMMAND = "d02b0002-91b0-4f11-a1b0-090000000001"
    const val RESPONSE = "d02b0003-91b0-4f11-a1b0-090000000001"
    const val STATUS = "d02b0004-91b0-4f11-a1b0-090000000001"
    const val PROVISION = "d02b0005-91b0-4f11-a1b0-090000000001"
    const val OPERATION_MS = 8_000L
    const val FRESH_MS = 2_000L

    data class Session(val boot: Long, val session: Long, val epoch: Long, val navNotify: Boolean = false)
    data class Status(val boot: Long, val session: Long, val epoch: Long, val at: Long,
        val firmware: String, val source: Int, val armed: Boolean, val fault: Boolean,
        val network: Int, val bleConnections: Int, val pwm: List<Int>, val counts: List<Long>,
        val ownerSession: Long? = null, val stopCounter: Long? = null, val enabled: Boolean? = null,
        val manualPwmCeiling: Int? = null,
        /** USER WHEELMASK, null when an older BLE frame does not report it. */
        val wheelMask: Int? = null,
        /** Firmware's own "fewer than four wheels in service" statement, null when not reported. */
        val degraded: Boolean? = null,
        /** Shadow suspicion bitmask; a report only, never authority. Null when not reported. */
        val autoSuspect: Int? = null,
        /** Motion owner token ("NONE"/"WIFI"/"BLE"/...); null when this firmware does not report it. */
        val owner: String? = null,
        /**
         * Firmware e-stop latch as reported by STATUS. The old BLE frame only had the flat
         * `estopLatched`; batch-1 firmware also adds `estop{seq,source,atMs}`. Both are read here so a
         * client never has to guess the latch from a refusal it happened to see.
         */
        val estopLatched: Boolean? = null, val estopReason: String? = null,
        val estopSeq: Long? = null, val estopSource: String? = null, val estopAtMs: Long? = null,
        /**
         * WP-C2 stop/goal attribution (C1 STATUS). Optional and defensive: a missing or malformed
         * field stays null instead of failing the whole STATUS frame a client needs for safety.
         */
        val bootId: Long? = null,
        val activeGoalId: Long? = null,
        val lastFinishedGoalId: Long? = null,
        val lastGoalSuccess: Boolean? = null,
        val lastGoalReason: String? = null,
        val lastStopPath: String? = null,
        val lastStopOrigin: String? = null,
        val lastStopDetail: String? = null)

    private fun json(bytes: ByteArray, limit: Int = 512): JsonObject? = runCatching {
        require(bytes.size in 1..limit)
        JsonParser.parseString(bytes.toString(Charsets.UTF_8)).asJsonObject
    }.getOrNull()
    private fun JsonObject.number(key: String, range: LongRange): Long {
        val value = get(key).asJsonPrimitive
        require(value.isNumber && value.asString.matches(Regex("-?[0-9]+")))
        return value.asString.toLong().also { require(it in range) }
    }
    private fun JsonObject.bool(key: String): Boolean = get(key).asJsonPrimitive.let {
        require(it.isBoolean); it.asBoolean
    }
    private fun JsonObject.string(key: String): String = get(key).asJsonPrimitive.let {
        require(it.isString); it.asString
    }
    fun session(bytes: ByteArray): Session? = runCatching {
        val obj = requireNotNull(json(bytes))
        require(obj.bool("ok") && obj.string("result") == "SESSION")
        Session(obj.number("boot", 1..Int.MAX_VALUE.toLong()),
            obj.number("session", 1..Int.MAX_VALUE.toLong()),
            obj.number("epoch", 1..Int.MAX_VALUE.toLong()),
            if (obj.has("navNotify")) obj.bool("navNotify") else false)
    }.getOrNull()
    fun status(bytes: ByteArray): Status? = runCatching {
        val obj = requireNotNull(json(bytes))
        require(obj.string("protocol") == "ESP-COMM/1.1")
        fun array(key: String, range: LongRange): List<Long> = obj.getAsJsonArray(key).also {
            require(it.size() == 4)
        }.map { value ->
            require(value.isJsonPrimitive && value.asJsonPrimitive.isNumber && value.asString.matches(Regex("-?[0-9]+")))
            value.asString.toLong().also { require(it in range) }
        }
        fun optionalLong(key: String, range: LongRange): Long? =
            if (obj.has(key)) runCatching { obj.number(key, range) }.getOrNull() else null
        fun optionalBool(key: String): Boolean? =
            if (obj.has(key)) runCatching { obj.bool(key) }.getOrNull() else null
        fun optionalToken(key: String, max: Int): String? =
            if (obj.has(key)) runCatching { obj.token(key, max) }.getOrNull() else null
        Status(obj.number("boot", 1..Int.MAX_VALUE.toLong()), obj.number("session", 1..Int.MAX_VALUE.toLong()),
            obj.number("epoch", 0..Int.MAX_VALUE.toLong()), obj.number("at", 0..0xffffffffL),
            obj.string("firmware").also { require(it.length in 1..96 && it.all { c -> c.code in 32..126 }) },
            obj.number("source", 0L..3L).toInt(), obj.bool("armed"), obj.bool("fault"),
            obj.number("network", -1L..3L).toInt(), obj.number("bleConnections", 0L..2L).toInt(),
            array("pwm", -255L..255L).map(Long::toInt), array("counts", Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()),
            if (obj.has("ownerSession")) obj.number("ownerSession", 0..Int.MAX_VALUE.toLong()) else null,
            if (obj.has("stopCounter")) obj.number("stopCounter", 0..0xffffffffL) else null,
            if (obj.has("enabled")) obj.bool("enabled") else null,
            if (obj.has("manualPwmCeiling")) obj.number("manualPwmCeiling", 1L..255L).toInt() else null,
            // F2 telemetry additions (2026-11-29). Optional on purpose: a frame from the previous
            // firmware (or from a link that does not report the mask) must still parse, and "absent"
            // stays distinguishable from "four wheels".
            if (obj.has("wheelMask")) obj.number("wheelMask", 0L..15L).toInt() else null,
            if (obj.has("degraded")) obj.bool("degraded") else null,
            if (obj.has("autoSuspect")) obj.number("autoSuspect", 0L..15L).toInt() else null,
            if (obj.has("owner")) obj.token("owner", 16) else null,
            estopLatched(obj),
            estopNode(obj)?.let { node -> if (node.has("reason")) node.token("reason", 40) else null },
            estopNode(obj)?.let { node -> if (node.has("seq")) node.number("seq", 0L..Int.MAX_VALUE.toLong()) else null },
            estopNode(obj)?.let { node -> if (node.has("source")) node.token("source", 24) else null },
            estopNode(obj)?.let { node -> if (node.has("atMs")) node.number("atMs", 0L..0xffffffffL) else null },
            optionalLong("bootId", 0L..0xffffffffL),
            optionalLong("activeGoalId", 0L..0xffffffffL),
            optionalLong("lastFinishedGoalId", 0L..0xffffffffL),
            optionalBool("lastGoalSuccess"),
            optionalToken("lastGoalReason", 32),
            optionalToken("lastStopPath", 32),
            optionalToken("lastStopOrigin", 32),
            optionalToken("lastStopDetail", 32))
    }.getOrNull()

    /** A token that must stay wire-shaped; the STATUS parser is the only trust boundary here. */
    private fun JsonObject.token(key: String, max: Int): String = string(key).also {
        require(it.length in 1..max && it.matches(Regex("[A-Za-z0-9_]{1,$max}")))
    }

    private fun estopNode(obj: JsonObject): JsonObject? =
        if (obj.has("estop")) obj.get("estop").takeIf { it.isJsonObject }?.asJsonObject else null

    /**
     * The latch is optional on purpose: a frame from the previous firmware (or a WB link that does
     * not report it) must still parse, and "absent" stays distinguishable from "not latched".
     */
    private fun estopLatched(obj: JsonObject): Boolean? {
        estopNode(obj)?.let { node ->
            if (node.has("latched")) return node.bool("latched")
        }
        return if (obj.has("estopLatched")) obj.bool("estopLatched") else null
    }
    fun matches(status: Status, session: Session) = status.boot == session.boot && status.session == session.session
    fun hello(session: Session, epoch: Long, sequence: Long) = packet(session, epoch, sequence, "HELLO")
    fun heartbeat(session: Session, epoch: Long, sequence: Long) = packet(session, epoch, sequence, "HEARTBEAT")
    fun stop(session: Session, epoch: Long, sequence: Long) = packet(session, epoch, sequence, "STOP")
    /** E-stop latch over the same W1 grammar; STOP keeps its non-latching meaning. */
    fun estop(session: Session, epoch: Long, sequence: Long) = packet(session, epoch, sequence, "ESTOP")
    /** The single manual release of the latch; needs the authenticated BLE session. */
    fun clearStop(session: Session, epoch: Long, sequence: Long) = packet(session, epoch, sequence, "CLEARSTOP")
    /**
     * Degraded-driving mask (`WHEELMASK <token>`), the same verb the Wi-Fi console sends.
     *
     * The BLE lane's entry check only admits `W1` frames, so the bare `WHEELMASK NONE` text that the
     * Wi-Fi client could post was refused before the controller ever saw it. Carrying it as an
     * ordinary W1 command puts it through the same session/epoch/sequence gate as every other verb;
     * the firmware still decides whether the chassis is stopped and the mask is writable.
     */
    fun wheelMask(session: Session, epoch: Long, sequence: Long, token: String): ByteArray {
        require(token.matches(Regex("[A-Z0-9]{1,4}"))) { "invalid wheel mask token" }
        return packet(session, epoch, sequence, "WHEELMASK $token")
    }
    private fun packet(session: Session, epoch: Long, sequence: Long, command: String): ByteArray {
        require(epoch in 1..Int.MAX_VALUE.toLong() && sequence in 1..Int.MAX_VALUE.toLong())
        return "W1 ${session.session} $epoch $sequence $command".toByteArray(Charsets.UTF_8)
    }
    fun helloAck(bytes: ByteArray, session: Session, epoch: Long, sequence: Long) = ack(bytes, session, epoch, sequence, "HELLO")
    fun heartbeatAck(bytes: ByteArray, session: Session, epoch: Long, sequence: Long) = ack(bytes, session, epoch, sequence, "HEARTBEAT")
    // STOP and ESTOP are accepted across all transports regardless of epoch, and the firmware
    // replies with its current monotonic controller epoch. When Wi-Fi and BLE issue STOP
    // concurrently (dual-link release), Wi-Fi can advance the firmware epoch ahead of BLE's sent
    // epoch; (boot, session, seq) uniquely binds this reply, so `replyEpoch >= epoch` is required.
    fun stopAck(bytes: ByteArray, session: Session, epoch: Long, sequence: Long) =
        ack(bytes, session, epoch, sequence, "STOP", allowHigherEpoch = true)
    fun estopAck(bytes: ByteArray, session: Session, epoch: Long, sequence: Long) =
        ack(bytes, session, epoch, sequence, "ESTOP", allowHigherEpoch = true)
    /** HELLO answers `HELLO` (ok) or a rejection such as `RETIRED_SESSION` / `OWNER_BUSY`; this only checks the identity. */
    fun helloReply(bytes: ByteArray, session: Session, sequence: Long): CommandReply? =
        commandReply(bytes)?.takeIf { it.boot == session.boot && it.session == session.session && it.sequence == sequence }
    /** CLEARSTOP answers `STOPCLEARED` (ok) or `NO_LATCH` (not ok); this only checks the identity. */
    fun clearStopReply(bytes: ByteArray, session: Session, epoch: Long, sequence: Long): CommandReply? =
        commandReply(bytes)?.takeIf { it.boot == session.boot && it.session == session.session && it.sequence == sequence }
    data class CommandReply(val boot: Long, val session: Long, val epoch: Long, val sequence: Long,
        val at: Long, val ok: Boolean, val result: String)
    fun commandReply(bytes: ByteArray): CommandReply? = runCatching {
        val envelope = requireNotNull(json(bytes, 2048))
        require(envelope.string("protocol") == "ESP-COMM/1.1")
        val obj = if (envelope.has("ack")) envelope.getAsJsonObject("ack") else envelope
        requireNotNull(obj)
        CommandReply(envelope.number("boot", 1..Int.MAX_VALUE.toLong()),
            obj.number("session", 1..Int.MAX_VALUE.toLong()), obj.number("epoch", 0..Int.MAX_VALUE.toLong()),
            obj.number("seq", 1..Int.MAX_VALUE.toLong()), envelope.number("at", 0..0xffffffffL), obj.bool("ok"),
            obj.string("result").also { require(it.matches(Regex("[A-Z0-9_]{1,40}"))) })
    }.getOrNull()
    fun ack(
        bytes: ByteArray,
        session: Session,
        epoch: Long,
        sequence: Long,
        command: String,
        allowHigherEpoch: Boolean = false,
    ): Boolean = runCatching {
        val obj = requireNotNull(json(bytes))
        val replyEpoch = obj.number("epoch", 1..Int.MAX_VALUE.toLong())
        val epochOk = if (allowHigherEpoch) replyEpoch >= epoch else replyEpoch == epoch
        obj.string("protocol") == "ESP-COMM/1.1" && obj.number("boot", 1..Int.MAX_VALUE.toLong()) == session.boot &&
            obj.number("session", 1..Int.MAX_VALUE.toLong()) == session.session &&
            epochOk &&
            obj.number("seq", 1..Int.MAX_VALUE.toLong()) == sequence && obj.bool("ok") && obj.string("result") == command
    }.getOrDefault(false)
    fun provision(profile: String, ssid: String, password: String): ByteArray? {
        if (profile !in setOf("PC", "PHONE", "AP")) return null
        if (ssid.toByteArray(Charsets.UTF_8).size !in 1..32 || password.toByteArray(Charsets.UTF_8).size !in 8..63) return null
        if ((ssid + password).any { it == '\n' || it == '\r' || it == '\u0000' }) return null
        return "$profile\n$ssid\n$password".toByteArray(Charsets.UTF_8).takeIf { it.size <= 128 }
    }
    fun provisionQueued(bytes: ByteArray): Boolean = runCatching {
        val obj = requireNotNull(json(bytes)); obj.bool("ok") && obj.string("result") == "PROVISION_QUEUED"
    }.getOrDefault(false)
    fun fresh(receivedAt: Long, now: Long) = receivedAt > 0 && now - receivedAt in 0..FRESH_MS
    fun observationTime(previous: Status?, previousReceivedAt: Long, next: Status, now: Long): Long {
        if (previous != null && previous.boot == next.boot) {
            val delta = (next.at - previous.at) and 0xffffffffL
            if (delta == 0L || delta >= 0x80000000L) return previousReceivedAt
        }
        return now
    }
}

/**
 * The bounded CLEARSTOP transaction both App transports follow (Gemini 2026-12-01 batch 2).
 *
 * A release is one operator gesture, not a background retry loop: the whole exchange has a hard
 * [TOTAL_BUDGET_MS] budget, at most one session rebuild and one replay, and every deterministic
 * refusal is final. The firmware, not this policy, decides whether the latch actually cleared; this
 * only classifies its answer so neither transport can invent a success or hammer the controller.
 */
object EspClearStopPolicy {
    const val TOTAL_BUDGET_MS = 5_000L
    /** Hard ceiling for one read-only STATUS probe inside the transaction. */
    const val STATUS_READ_TIMEOUT_MS = 1_000L
    /** Hard ceiling for one HELLO/HEARTBEAT/CLEARSTOP acknowledgement. */
    const val STEP_ACK_TIMEOUT_MS = 1_200L
    /** A session whose heartbeat ACK has been silent this long is rebuilt before the release. */
    const val HEARTBEAT_SILENCE_MS = 800L
    /** A status stream older than this is treated as stale evidence, never as a live session. */
    const val STATUS_STALE_MS = 1_500L
    const val MAX_SESSION_REBUILDS = 1

    /**
     * What the firmware's answer means for the transaction. [CLEARED] and [CLEARED_EXTERNALLY] are
     * both "the latch is gone"; [CANCELLED_NEW_LATCH] is "a newer emergency owns it, stop trying".
     */
    enum class Verdict {
        CLEARED,
        CLEARED_EXTERNALLY,
        CANCELLED_NEW_LATCH,
        SESSION_CLASS,
        OWNER_BLOCKED,
        OWNER_EXTERNAL_SERIAL,
        OWNER_EXTERNAL_BLE,
        DETERMINISTIC_REFUSAL,
        INVALID_REPLY,
    }

    /**
     * `NO_LATCH` is a success even when the firmware reports `ok=false`: batch-1 firmware answers a
     * release of an already-clear latch that way, and the operator's intent (latch is gone) holds.
     */
    fun classify(result: String?, ok: Boolean): Verdict = when {
        result == "NO_LATCH" -> Verdict.CLEARED
        result == "STOPCLEARED" && ok -> Verdict.CLEARED
        result == "STOPCLEARED" -> Verdict.INVALID_REPLY
        result == "CLEARED_EXTERNALLY" -> Verdict.CLEARED_EXTERNALLY
        result == "CANCELLED_NEW_LATCH" -> Verdict.CANCELLED_NEW_LATCH
        result == "SESSION" || result == "RETIRED_SESSION" || result == "STALE" -> Verdict.SESSION_CLASS
        result == "OWNER_BUSY" || result == "OWNER_ACTIVE" -> Verdict.OWNER_BLOCKED
        result == "OWNER_EXTERNAL_SERIAL" -> Verdict.OWNER_EXTERNAL_SERIAL
        result == "OWNER_EXTERNAL_BLE" -> Verdict.OWNER_EXTERNAL_BLE
        result == "NOT_STATIONARY" || result == "NVS_FAIL" || result == "LATCH_MISMATCH" ->
            Verdict.DETERMINISTIC_REFUSAL
        else -> Verdict.INVALID_REPLY
    }

    /** Only a session-class refusal may spend the single rebuild; everything else is final. */
    fun mayRebuild(verdict: Verdict, rebuildsUsed: Int): Boolean =
        verdict == Verdict.SESSION_CLASS && rebuildsUsed < MAX_SESSION_REBUILDS

    fun isCleared(verdict: Verdict): Boolean =
        verdict == Verdict.CLEARED || verdict == Verdict.CLEARED_EXTERNALLY

    /** Reports every deterministic refusal the transport must never retry. */
    fun isDeterministic(verdict: Verdict): Boolean =
        verdict == Verdict.DETERMINISTIC_REFUSAL || verdict == Verdict.OWNER_BLOCKED ||
            verdict == Verdict.OWNER_EXTERNAL_SERIAL || verdict == Verdict.OWNER_EXTERNAL_BLE

    enum class SessionVerdict { READY, RENEW, EXTERNAL_SERIAL, EXTERNAL_BLE, BOOT_CHANGED }

    /**
     * Whether the local Wi-Fi session may be used for HELLO, or has to be rebuilt first.
     *
     * The decisive input is the *board's* `ownerSession` (the firmware's `controller.session()`), not
     * the App's local number: a non-zero local session can still belong to an expired/retired nonce.
     * A zero `ownerSession` is not a mismatch - it means the firmware currently has no owner, and
     * HELLO is exactly the operation that establishes one.
     */
    fun sessionVerdict(
        localSession: Long,
        localBoot: Long,
        statusBoot: Long,
        statusOwnerSession: Long,
        owner: String,
        lastStatusAtMs: Long,
        nowMs: Long,
        lastHeartbeatAckAtMs: Long,
    ): SessionVerdict = when {
        owner == "SERIAL" || owner == "USB" -> SessionVerdict.EXTERNAL_SERIAL
        owner == "BLE" -> SessionVerdict.EXTERNAL_BLE
        localBoot > 0L && statusBoot > 0L && statusBoot != localBoot -> SessionVerdict.BOOT_CHANGED
        localSession == 0L -> SessionVerdict.RENEW
        statusOwnerSession != 0L && statusOwnerSession != localSession -> SessionVerdict.RENEW
        lastStatusAtMs > 0L && nowMs - lastStatusAtMs > STATUS_STALE_MS -> SessionVerdict.RENEW
        lastHeartbeatAckAtMs <= 0L || nowMs - lastHeartbeatAckAtMs > HEARTBEAT_SILENCE_MS -> SessionVerdict.RENEW
        else -> SessionVerdict.READY
    }

    /**
     * A failed exchange is not automatically "still latched": the board may have been cleared from
     * another transport, or a newer E-stop may have taken the latch. Only a fresh STATUS readback can
     * tell those apart from a plain failure.
     */
    fun readbackVerdict(latched: Boolean?, seq: Long?, initialSeq: Long?): Verdict? = when {
        latched == false -> Verdict.CLEARED_EXTERNALLY
        initialSeq != null && seq != null && seq > initialSeq -> Verdict.CANCELLED_NEW_LATCH
        else -> null
    }
}
