package dev.mibot.core.link

/**
 * Command codec shared by both transports.
 *
 * BLE and Wi-Fi carry the *same* firmware grammar (`W1 <session> <epoch> <seq> <OP> ...`), because
 * the ESP parses both through `Controller::executeWifi`. That is deliberate: there is one motor
 * controller on the ESP and one command language, so neither transport gets a second motion path.
 *
 * Grammar reproduced from `firmware/motor-bench/motor_bench/Safety.h`:
 *  - `executeWifi()` strips a trailing absolute expiry and then a lease token from motion commands,
 *    so a motion command on the wire carries **two** extra trailing numbers:
 *    `W1 s e q DRIVE <left> <right> <ttlMs> <expiryAbsMs>`
 *  - non-motion commands are exactly five tokens: `W1 s e q <OP>`
 *  - the transport layer clamps the lease window to 50..250 ms, matching the 250 ms watchdog
 *  - BLE and Wi-Fi use the same configured 8-bit PWM ceiling (1..255 magnitude).
 *  - closed-loop `SPEED`/`SPEEDWHEEL` are available on **both** transports (owner decision
 *    2026-10-14). The transport is not a gate any more: the firmware qualifies the closed loop from
 *    `encoderSampleAvailable() && countsSpeedReady(CLOSED_LOOP_PHYSICAL_ENABLED, hardwareReady, ...)`
 *    inside the speed callback, and replies `SPEED_UNAVAILABLE` when the hardware is not qualified.
 *    So the codec never claims the loop works; it reports what the ESP answered.
 *  - motion ownership is explicit. A plain `HELLO`/`HEARTBEAT` from the other transport is refused
 *    with `OWNER_BUSY`, so a background reconnect cannot steal a running press. Switching owners is
 *    the separate `TAKEOVER` operation, which the firmware refuses with `OWNER_ACTIVE` while the
 *    incumbent still holds a live lease and with `STALE` if the stated epoch would regress.
 */
object EspLinkProtocol {
    const val WIFI_SOURCE_TEXT = "W1"
    const val BLE_SOURCE_TEXT = "W1" // BLE also goes through executeWifi(wifi = true)
    const val PWM_LIMIT = 255
    const val LEASE_MIN_MS = 50L
    /** The transport layer (`executeWifi`) refuses anything above this, so it is the real ceiling. */
    const val LEASE_MAX_MS = 250L
    const val EXPIRY_MIN_MS = 50L
    const val EXPIRY_MAX_MS = 250L
    val WHEELS = listOf("LF", "LR", "RF", "RR")

    enum class Op(val motion: Boolean, val bleSupported: Boolean) {
        HELLO(false, true),
        HEARTBEAT(false, true),
        ARM(false, true),
        DISARM(false, true),
        RELEASE(false, true),
        STOP(false, true),
        /** E-stop latch. Any transport may send it; STOP keeps its non-latching meaning. */
        ESTOP(false, true),
        /** The only manual release of the e-stop latch; needs an authenticated session. */
        CLEARSTOP(false, true),
        STATUS(false, true),
        ENC(false, true),
        COMMSTATUS(false, true),
        DRIVE(true, true),
        WHEEL(true, true),
        /** Both transports; the hardware qualification lives in the firmware speed callback. */
        SPEED(true, true),
        SPEEDWHEEL(true, true),
        MOVECOUNTS(true, true),
        RENEWCOUNTS(true, true),
        GOALSTATUS(false, true),
        /** Read-only runtime count-gate + stored calibration snapshot. */
        GATESTATUS(false, true),
        /** Bench calibration writes. None of them moves a wheel; the firmware closes the gate first. */
        CALWHEEL(false, true),
        CALMODE(false, true),
        CALRESET(false, true),
        /** The runtime count-gate switch itself. Opening is refused unless the board qualifies. */
        GATEOPEN(false, true),
        GATECLOSE(false, true),
        /** Explicit, authorised hand-over of the motion session. Never a heartbeat. */
        TAKEOVER(false, true),
    }

    /** Why a locally-built command was refused before it ever reached the wire. */
    enum class Reject { RANGE, LEASE, EXPIRY, UNSUPPORTED_FOR_LINK, TOO_LONG }

    sealed class Build {
        data class Ok(val text: String) : Build()
        data class Refused(val reason: Reject, val detail: String) : Build()
    }

    fun hello(session: Long, epoch: Long, seq: Long): Build = simple(Op.HELLO, session, epoch, seq)
    fun heartbeat(session: Long, epoch: Long, seq: Long): Build = simple(Op.HEARTBEAT, session, epoch, seq)
    fun arm(session: Long, epoch: Long, seq: Long): Build = simple(Op.ARM, session, epoch, seq)
    fun disarm(session: Long, epoch: Long, seq: Long): Build = simple(Op.DISARM, session, epoch, seq)
    fun release(session: Long, epoch: Long, seq: Long): Build = simple(Op.RELEASE, session, epoch, seq)
    fun stop(session: Long, epoch: Long, seq: Long): Build = simple(Op.STOP, session, epoch, seq)
    /**
     * Emergency stop that latches the board. Unlike [stop] it is cleared only by [clearStop];
     * neither a reconnect, ARM, DISARM nor a plain STOP lifts it.
     */
    fun estop(session: Long, epoch: Long, seq: Long): Build = simple(Op.ESTOP, session, epoch, seq)
    /** The firmware's single manual release; it does not ARM or resume anything. */
    fun clearStop(session: Long, epoch: Long, seq: Long): Build = simple(Op.CLEARSTOP, session, epoch, seq)
    fun status(session: Long, epoch: Long, seq: Long): Build = simple(Op.STATUS, session, epoch, seq)

    /**
     * Explicit hand-over of the motion session to this transport.
     *
     * The firmware refuses it while the incumbent still holds a live motion lease (`OWNER_ACTIVE`) and
     * when [epoch] would regress the safety epoch (`STALE`), so a failed attempt cannot disturb a
     * running press. [epoch] must therefore be at least the epoch the ESP reports: use
     * [takeoverEpoch] rather than reusing a locally cached value.
     */
    fun takeover(session: Long, epoch: Long, seq: Long): Build = simple(Op.TAKEOVER, session, epoch, seq)

    /**
     * The epoch a `TAKEOVER` must state. The ESP requires `epoch >= controller.epoch()`, and the
     * telemetry stream publishes it on both links, so the value is read rather than guessed.
     */
    fun takeoverEpoch(telemetryEpoch: Long?, localEpoch: Long): Long =
        maxOf(1L, telemetryEpoch ?: 1L, localEpoch)

    /**
     * Differential drive. `pwmMagnitude` is the ESP-advertised 8-bit PWM ceiling; callers should pass
     * [PWM_LIMIT] so the local refusal matches the firmware ceiling instead of silently
     * producing a command whose effective output differs from what the UI showed.
     */
    fun drive(session: Long, epoch: Long, seq: Long, left: Int, right: Int,
              ttlMs: Long, expiryAbsMs: Long, pwmMagnitude: Int = PWM_LIMIT): Build {
        if (left !in -pwmMagnitude..pwmMagnitude || right !in -pwmMagnitude..pwmMagnitude)
            return Build.Refused(Reject.RANGE, "pwm outside ±$pwmMagnitude")
        return motion(Op.DRIVE, session, epoch, seq, listOf(left.toString(), right.toString()), ttlMs, expiryAbsMs)
    }

    /** Single-wheel output; [wheel] is one of LF/LR/RF/RR. */
    fun wheel(session: Long, epoch: Long, seq: Long, wheel: String, pwm: Int,
              ttlMs: Long, expiryAbsMs: Long, pwmMagnitude: Int = PWM_LIMIT): Build {
        if (wheel !in WHEELS) return Build.Refused(Reject.RANGE, "unknown wheel $wheel")
        if (pwm !in -pwmMagnitude..pwmMagnitude) return Build.Refused(Reject.RANGE, "pwm outside ±$pwmMagnitude")
        return motion(Op.WHEEL, session, epoch, seq, listOf(wheel, pwm.toString()), ttlMs, expiryAbsMs)
    }

    /**
     * Closed-loop speed target, available on both transports. Whether the ESP can actually honour it
     * is decided by its hardware gate, so the caller must surface the reply (`SPEED_UNAVAILABLE`)
     * instead of assuming the loop is qualified.
     */
    fun speed(session: Long, epoch: Long, seq: Long, leftCps: Int, rightCps: Int,
              ttlMs: Long, expiryAbsMs: Long, speedLimit: Int = 5000): Build {
        if (leftCps !in -speedLimit..speedLimit || rightCps !in -speedLimit..speedLimit)
            return Build.Refused(Reject.RANGE, "rate outside ±$speedLimit")
        return motion(Op.SPEED, session, epoch, seq, listOf(leftCps.toString(), rightCps.toString()), ttlMs, expiryAbsMs)
    }

    /** Single-wheel closed-loop target; the wheel is one of LF/LR/RF/RR. */
    fun speedWheel(session: Long, epoch: Long, seq: Long, wheel: String, cps: Int,
                   ttlMs: Long, expiryAbsMs: Long, speedLimit: Int = 5000): Build {
        if (wheel !in WHEELS) return Build.Refused(Reject.RANGE, "unknown wheel $wheel")
        if (cps !in -speedLimit..speedLimit) return Build.Refused(Reject.RANGE, "rate outside ±$speedLimit")
        return motion(Op.SPEEDWHEEL, session, epoch, seq, listOf(wheel, cps.toString()), ttlMs, expiryAbsMs)
    }

    /** Raw relative LF/LR/RF/RR counts, never metres or angles. Hardware gate defaults OFF. */
    fun moveCounts(session: Long, epoch: Long, seq: Long, delta: List<Int>, maxCps: Int,
                   ttlMs: Long, expiryAbsMs: Long): Build {
        if (delta.size != 4 || delta.all { it == 0 } || maxCps !in 25..2000 ||
            delta.any { it !in -20000..20000 || (it != 0 && it in -7..7) })
            return Build.Refused(Reject.RANGE, "count goal outside firmware bounds")
        return motion(Op.MOVECOUNTS, session, epoch, seq, delta.map(Int::toString) + maxCps.toString(), ttlMs, expiryAbsMs)
    }

    /** Fresh owner authorization for the originating MOVECOUNTS seq; heartbeat never extends it. */
    fun renewCounts(session: Long, epoch: Long, seq: Long, goalSeq: Long,
                    ttlMs: Long, expiryAbsMs: Long): Build {
        if (goalSeq !in 1..Int.MAX_VALUE.toLong()) return Build.Refused(Reject.RANGE, "invalid goal seq")
        return motion(Op.RENEWCOUNTS, session, epoch, seq, listOf(goalSeq.toString()), ttlMs, expiryAbsMs)
    }

    fun goalStatus(session: Long, epoch: Long, seq: Long): Build = simple(Op.GOALSTATUS, session, epoch, seq)

    /**
     * Read-only snapshot of the runtime count gate and the stored bench calibration.
     *
     * The firmware answers this on any transport, like `ENC`/`STATUS`, because "why did MOVECOUNTS
     * refuse" has to be answerable from the console that issued the command.
     */
    fun gateStatus(session: Long, epoch: Long, seq: Long): Build = simple(Op.GATESTATUS, session, epoch, seq)

    /** The runtime switch itself; opening is refused unless the board's own preconditions pass. */
    fun gateOpen(session: Long, epoch: Long, seq: Long): Build = simple(Op.GATEOPEN, session, epoch, seq)
    fun gateClose(session: Long, epoch: Long, seq: Long): Build = simple(Op.GATECLOSE, session, epoch, seq)

    /** Reset the stored record to the initial estimates (loses every "operator asserted" bit). */
    fun resetCalibration(session: Long, epoch: Long, seq: Long): Build = simple(Op.CALRESET, session, epoch, seq)

    /**
     * Request (or drop) closed-loop motion in the stored record. This is a **precondition**, not a
     * motion command: the gate still has to qualify and be opened afterwards.
     */
    fun calibrationMode(session: Long, epoch: Long, seq: Long, closedLoop: Boolean): Build =
        command(Op.CALMODE, session, epoch, seq, listOf(if (closedLoop) "1" else "0"))

    /**
     * Store one wheel's calibration. [asserted] is the operator's claim that the numbers are measured;
     * without it the firmware keeps the wheel uncalibrated even if the values are in range.
     *
     * Bounds mirror `MotionParams.h` / `Safety.h` (`CALWHEEL` arity 10, cpr >= 0 and <= 100000,
     * diameter 5..500 mm, compensation 500..2000 per-mille), so a bad value is refused on the host
     * instead of round-tripping to the board.
     */
    fun calibrateWheel(session: Long, epoch: Long, seq: Long, wheel: String, cpr: Int,
                       diameterMm: Int, compensationPermille: Int, asserted: Boolean): Build {
        if (wheel !in WHEELS) return Build.Refused(Reject.RANGE, "unknown wheel $wheel")
        if (cpr !in 1..100000) return Build.Refused(Reject.RANGE, "cpr outside 1..100000")
        if (diameterMm !in 5..500) return Build.Refused(Reject.RANGE, "diameterMm outside 5..500")
        if (compensationPermille !in 500..2000)
            return Build.Refused(Reject.RANGE, "compensation outside 500..2000 per-mille")
        return command(Op.CALWHEEL, session, epoch, seq,
            listOf(wheel, cpr.toString(), diameterMm.toString(), compensationPermille.toString(),
                if (asserted) "1" else "0"))
    }

    /** A command with arguments and no lease/expiry tail (`executeWifi` adds neither). */
    private fun command(op: Op, session: Long, epoch: Long, seq: Long, args: List<String>): Build {
        if (session !in 1..Int.MAX_VALUE.toLong() || epoch !in 1..Int.MAX_VALUE.toLong() || seq !in 1..Int.MAX_VALUE.toLong())
            return Build.Refused(Reject.RANGE, "identity must be positive signed-32")
        val text = "$WIFI_SOURCE_TEXT $session $epoch $seq ${op.name} ${args.joinToString(" ")}"
        if (text.length > 128) return Build.Refused(Reject.TOO_LONG, "firmware frame limit")
        return Build.Ok(text)
    }

    private fun simple(op: Op, session: Long, epoch: Long, seq: Long): Build {
        if (session !in 1..Int.MAX_VALUE.toLong() || epoch !in 1..Int.MAX_VALUE.toLong() || seq !in 1..Int.MAX_VALUE.toLong())
            return Build.Refused(Reject.RANGE, "identity must be positive signed-32")
        val text = "$WIFI_SOURCE_TEXT $session $epoch $seq ${op.name}"
        if (text.length > 128) return Build.Refused(Reject.TOO_LONG, "firmware frame limit")
        return Build.Ok(text)
    }

    private fun motion(op: Op, session: Long, epoch: Long, seq: Long, args: List<String>,
                       ttlMs: Long, expiryAbsMs: Long): Build {
        if (session !in 1..Int.MAX_VALUE.toLong() || epoch !in 1..Int.MAX_VALUE.toLong() || seq !in 1..Int.MAX_VALUE.toLong())
            return Build.Refused(Reject.RANGE, "identity must be positive signed-32")
        if (ttlMs !in LEASE_MIN_MS..LEASE_MAX_MS) return Build.Refused(Reject.LEASE, "ttl ${ttlMs}ms outside ${LEASE_MIN_MS}..${LEASE_MAX_MS}")
        if (expiryAbsMs !in 1..0xffffffffL) return Build.Refused(Reject.EXPIRY, "expiry must be absolute")
        val text = "$WIFI_SOURCE_TEXT $session $epoch $seq ${op.name} ${args.joinToString(" ")} $ttlMs $expiryAbsMs"
        if (text.length > 128) return Build.Refused(Reject.TOO_LONG, "firmware frame limit")
        return Build.Ok(text)
    }

    /**
     * The ESP refuses a motion frame whose expiry is not 50..250 ms ahead of its own clock, so the
     * caller has to hand over a fresh absolute deadline each renewal rather than a cached one.
     */
    fun expiryWithinWindow(expiryAbsMs: Long, nowMs: Long): Boolean {
        val remaining = expiryAbsMs - nowMs
        return remaining in EXPIRY_MIN_MS..EXPIRY_MAX_MS
    }

    /**
     * A single command is far below any negotiated MTU; kept explicit so a future long form is checked.
     */
    fun fitsMtu(command: String, mtu: Int): Boolean = command.toByteArray(Charsets.UTF_8).size <= (mtu - 3).coerceAtLeast(0)

    /**
     * Smallest ATT MTU that still carries the longest plausible command (32-bit ids, ±255 PWM and a
     * 10-digit absolute expiry is about 68 bytes). The BLE client must negotiate at least this, or
     * the control frame has to be split — which the 250 ms lease makes undesirable.
     */
    const val MIN_COMMAND_MTU = 72
    /** Count receipts can reach 512B; firmware requires517 for all count-goal operations. */
    const val MIN_COUNT_COMMAND_MTU = 517

    /** Firmware reply grammar: `W1|M1 <session> <epoch> <seq> OK|ERR <reason> [left right enabled]`. */
    data class Reply(val session: Long, val epoch: Long, val seq: Long, val ok: Boolean,
                     val reason: String, val left: Int?, val right: Int?, val enabled: Boolean?)

    fun parseReply(text: String): Reply? {
        val parts = text.trim().split(' ')
        if (parts.size < 6) return null
        if (parts[0] != WIFI_SOURCE_TEXT && parts[0] != "M1") return null
        val session = parts[1].toLongOrNull() ?: return null
        val epoch = parts[2].toLongOrNull() ?: return null
        val seq = parts[3].toLongOrNull() ?: return null
        val ok = when (parts[4]) { "OK" -> true; "ERR" -> false; else -> return null }
        return Reply(session, epoch, seq, ok, parts[5],
            parts.getOrNull(6)?.toIntOrNull(), parts.getOrNull(7)?.toIntOrNull(),
            parts.getOrNull(8)?.let { it == "1" })
    }
}

/**
 * Which physical transport a decision applies to.
 *
 * USB is the local serial bench, which the ESP reports as its own owner source. It is never a
 * candidate for this app's control channel, but it must be named, because a session held from the
 * bench is a fact the console has to show rather than mistake for its own.
 */
enum class LinkId { BLE, WIFI, USB }

/** Operator intent for control-channel selection. */
enum class LinkPreference { AUTO, PREFER_BLE, PREFER_WIFI }
