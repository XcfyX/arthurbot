package dev.mibot.core.link

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser

/** One trajectory sample, exactly as the ESP recorded it (millimetres, degrees, mm/s). */
data class TrajectoryPoint(
    val seq: Long,
    val at: Long?,
    val goalId: String?,
    val xMm: Double?,
    val yMm: Double?,
    val headingDeg: Double?,
    val speedMmS: Double?,
    val auto: Boolean? = null,
    val breakBefore: Boolean = false,
) {
    /** A point without a position cannot be drawn; callers plot only plottable points. */
    val plottable: Boolean get() = xMm != null && yMm != null
}

data class TrajectoryPage(
    val boot: String,
    val estimated: Boolean,
    val points: List<TrajectoryPoint>,
    val truncated: Boolean,
    val originId: Long? = null,
    val nextAfter: Long? = null,
    val hasMore: Boolean = false,
)

data class PowerHistoryPoint(
    val at: Long?,
    val voltageV: Double?,
    val currentA: Double?,
    val powerW: Double?,
    val consumedWh: Double?,
)

data class PowerHistoryPage(val boot: String, val points: List<PowerHistoryPoint>)

data class TaskRecord(
    val id: String?,
    val kind: String?,
    val startedAt: Long?,
    val endedAt: Long?,
    val reason: String?,
    val success: Boolean?,
    val distanceMm: Double?,
    val consumedMah: Double?,
    val consumedWh: Double?,
)

data class HistoryPage(val boot: String, val tasks: List<TaskRecord>)

/**
 * Strict parsers for the four read-only endpoints. Every parser is pure and never throws:
 * a contract violation comes back as [RobotStateResult.Malformed], and an absent value stays
 * `null` instead of becoming `0.0` / `false`.
 *
 * Absent boolean flags are read conservatively where the difference matters: a missing
 * `estimated` counts as *estimated* (do not claim measurement), a missing `calibrated` counts as
 * *not calibrated*, and a missing `valid` bit counts as *invalid*.
 */
object RobotStateParser {

    fun parseSnapshot(body: String): RobotStateResult<RobotSnapshot> =
        envelope(body) { root ->
            val boot = root.boot() ?: return@envelope RobotStateResult.MissingBoot("missing boot")
            RobotStateResult.Ok(
                RobotSnapshot(
                    boot = boot,
                    at = root.long("at"),
                    attitude = root.objectOrNull("attitude")?.let(::attitude),
                    pose = root.objectOrNull("pose")?.let(::pose),
                    power = root.objectOrNull("power")?.let(::power),
                    task = root.objectOrNull("task")?.let(::task),
                    config = root.objectOrNull("config")?.let(::config),
                ),
            )
        }

    fun parseTrajectory(body: String): RobotStateResult<TrajectoryPage> =
        envelope(body) { root ->
            val boot = root.boot() ?: return@envelope RobotStateResult.MissingBoot("missing boot")
            val points = (root.arrayOrNull("points") ?: emptyList()).mapNotNull { element ->
                (element as? JsonObject)?.let(::point)
            }
            RobotStateResult.Ok(
                TrajectoryPage(
                    boot = boot,
                    estimated = root.bool("estimated") ?: true,
                    points = points,
                    truncated = root.bool("truncated") ?: false,
                ),
            )
        }

    /** Current main firmware: local-reset odometry history, cursor paged, no goalId filter. */
    fun parseEspTrajectory(body: String): RobotStateResult<TrajectoryPage> =
        envelope(body) { root ->
            if (root.bool("ok") != true || root.string("result") != "TRAJECTORY" ||
                root.string("frame") != "LOCAL_RESET" || root.bool("absolute") != false)
                return@envelope RobotStateResult.Malformed("not ESP /api/trajectory")
            val boot = root.boot() ?: return@envelope RobotStateResult.MissingBoot("/api/trajectory")
            val origin = root.long("originId")
                ?: return@envelope RobotStateResult.Malformed("missing trajectory originId")
            val cursor = root.long("nextAfter")
                ?: return@envelope RobotStateResult.Malformed("missing nextAfter")
            val more = root.bool("hasMore")
                ?: return@envelope RobotStateResult.Malformed("missing hasMore")
            val truncated = root.bool("truncated")
                ?: return@envelope RobotStateResult.Malformed("missing truncated")
            val raw = root.arrayOrNull("points")
                ?: return@envelope RobotStateResult.Malformed("missing points")
            if (raw.size() > 64) return@envelope RobotStateResult.Malformed("oversized trajectory page")
            val parsed = raw.map { (it as? JsonObject)?.let(::point) }
            if (parsed.any { it == null || !it.plottable || it.headingDeg == null || it.at == null })
                return@envelope RobotStateResult.Malformed("invalid trajectory point")
            val points = parsed.filterNotNull()
            if (points.zipWithNext().any { (a, b) -> b.seq <= a.seq })
                return@envelope RobotStateResult.Malformed("trajectory seq not increasing")
            RobotStateResult.Ok(TrajectoryPage(
                boot = boot, estimated = true, points = points, truncated = truncated,
                originId = origin, nextAfter = cursor, hasMore = more,
            ))
        }

    fun parsePowerHistory(body: String): RobotStateResult<PowerHistoryPage> =
        envelope(body) { root ->
            val boot = root.boot() ?: return@envelope RobotStateResult.MissingBoot("missing boot")
            val points = (root.arrayOrNull("points") ?: emptyList()).mapNotNull { element ->
                (element as? JsonObject)?.let(::powerPoint)
            }
            RobotStateResult.Ok(PowerHistoryPage(boot, points))
        }

    fun parseHistory(body: String): RobotStateResult<HistoryPage> =
        envelope(body) { root ->
            val boot = root.boot() ?: return@envelope RobotStateResult.MissingBoot("missing boot")
            val tasks = (root.arrayOrNull("tasks") ?: emptyList()).mapNotNull { element ->
                (element as? JsonObject)?.let(::taskRecord)
            }
            RobotStateResult.Ok(HistoryPage(boot, tasks))
        }

    /**
     * Maps a transport outcome onto the typed result. `404` is the firmware saying "this endpoint
     * does not exist", which the UI must surface instead of falling back to a client-side estimate.
     */
    fun httpFailure(code: Int, body: String?): RobotStateResult<Nothing> = when {
        code == 404 -> RobotStateResult.UnsupportedFirmware
        code in 400..599 -> RobotStateResult.HttpError(code, body?.take(160)?.trim()?.ifEmpty { null })
        else -> RobotStateResult.HttpError(code, body?.take(160)?.trim()?.ifEmpty { null })
    }
    /**
     * Builds a trajectory/history query. Only validated values are appended, so a caller cannot
     * produce `?goalId=null` or inject a second parameter.
     */
    fun trajectoryQuery(goalId: String?, after: Long?): String {
        val params = buildList {
            goalId?.trim()?.takeIf { it.isNotEmpty() }?.let { add("goalId=" + urlEncode(it)) }
            after?.takeIf { it >= 0 }?.let { add("after=$it") }
        }
        return if (params.isEmpty()) "" else "?" + params.joinToString("&")
    }

    private fun urlEncode(raw: String): String = buildString {
        for (byte in raw.toByteArray(Charsets.UTF_8)) {
            val c = byte.toInt() and 0xFF
            val ch = c.toChar()
            if (ch.isLetterOrDigit() && c < 0x80 || ch in "-_.~") append(ch) else append('%').append(HEX[c shr 4]).append(HEX[c and 0x0F])
        }
    }

    private val HEX = "0123456789ABCDEF".toCharArray()

    private inline fun <T> envelope(body: String, block: (JsonObject) -> RobotStateResult<T>): RobotStateResult<T> {
        val root = runCatching { JsonParser.parseString(body) }.getOrNull() as? JsonObject
            ?: return RobotStateResult.Malformed("not a JSON object")
        if (root.bool("ok") == false) return RobotStateResult.Malformed("ok=false")
        return block(root)
    }

    private fun attitude(o: JsonObject) = RobotAttitude(
        valid = o.bool("valid") ?: false,
        reason = o.string("reason"),
        ageMs = o.long("ageMs"),
        pitchDeg = o.double("pitchDeg"),
        rollDeg = o.double("rollDeg"),
        yawDeg = o.double("yawDeg"),
        gyroDps = o.arrayOrNull("gyroDps")?.mapNotNull { it.doubleOrNull() },
        estimated = o.bool("estimated") ?: true,
    )

    private fun pose(o: JsonObject) = RobotPose(
        valid = o.bool("valid") ?: false,
        reason = o.string("reason"),
        xMm = o.double("xMm"),
        yMm = o.double("yMm"),
        headingDeg = o.double("headingDeg"),
        speedMmS = o.double("speedMmS"),
        distanceMm = o.double("distanceMm"),
        estimated = o.bool("estimated") ?: true,
        calibrated = o.bool("calibrated") ?: false,
        slipSuspected = o.bool("slipSuspected") ?: false,
    )

    private fun power(o: JsonObject) = RobotPower(
        voltageV = o.double("voltageV"),
        currentA = o.double("currentA"),
        powerW = o.double("powerW"),
        averageW = o.double("averageW"),
        peakW = o.double("peakW"),
        consumedMah = o.double("consumedMah"),
        consumedWh = o.double("consumedWh"),
        socPercent = o.double("socPercent"),
        remainingWh = o.double("remainingWh"),
        runtimeMin = o.double("runtimeMin"),
        currentValid = o.bool("currentValid"),
        voltageValid = o.bool("voltageValid"),
        socValid = o.bool("socValid"),
        reason = o.string("reason"),
        standbyWh = o.double("standbyWh"),
        runningWh = o.double("runningWh"),
    )

    private fun task(o: JsonObject) = RobotTaskState(
        active = o.bool("active"),
        id = o.string("id"),
        kind = o.string("kind"),
    )

    private fun config(o: JsonObject) = RobotConfig(
        nominalVoltageV = o.double("nominalVoltageV"),
        capacityMah = o.double("capacityMah"),
        fullBaselineValid = o.bool("fullBaselineValid"),
    )

    private fun point(o: JsonObject): TrajectoryPoint? {
        val seq = o.long("seq") ?: return null
        return TrajectoryPoint(
            seq = seq,
            at = o.long("atMs") ?: o.long("at"),
            goalId = o.string("goalId"),
            xMm = o.double("xMm"),
            yMm = o.double("yMm"),
            headingDeg = o.double("headingDeg"),
            speedMmS = o.double("speedMmS"),
            auto = o.bool("auto"),
            breakBefore = o.bool("breakBefore") ?: false,
        )
    }

    private fun powerPoint(o: JsonObject) = PowerHistoryPoint(
        at = o.long("at"),
        voltageV = o.double("voltageV"),
        currentA = o.double("currentA"),
        powerW = o.double("powerW"),
        consumedWh = o.double("consumedWh"),
    )

    private fun taskRecord(o: JsonObject) = TaskRecord(
        id = o.string("id"),
        kind = o.string("kind"),
        startedAt = o.long("startedAt"),
        endedAt = o.long("endedAt"),
        reason = o.string("reason"),
        success = o.bool("success"),
        distanceMm = o.double("distanceMm"),
        consumedMah = o.double("consumedMah"),
        consumedWh = o.double("consumedWh"),
    )

    private fun JsonObject.boot(): String? = string("boot")?.trim()?.ifEmpty { null }

    private fun JsonObject.string(name: String): String? {
        val e = get(name) ?: return null
        if (e.isJsonNull || !e.isJsonPrimitive) return null
        val p = e.asJsonPrimitive
        return if (p.isString) p.asString else p.asString
    }

    private fun JsonObject.bool(name: String): Boolean? {
        val e = get(name) ?: return null
        if (e.isJsonNull || !e.isJsonPrimitive) return null
        val p = e.asJsonPrimitive
        return when {
            p.isBoolean -> p.asBoolean
            p.isNumber -> p.asDouble != 0.0
            p.isString -> when (p.asString.trim().lowercase()) {
                "true", "1" -> true
                "false", "0" -> false
                else -> null
            }
            else -> null
        }
    }

    private fun JsonObject.long(name: String): Long? {
        val e = get(name) ?: return null
        if (e.isJsonNull || !e.isJsonPrimitive) return null
        val p = e.asJsonPrimitive
        return when {
            p.isNumber -> runCatching { p.asLong }.getOrNull()
            p.isString -> p.asString.trim().toLongOrNull()
            else -> null
        } ?: double(name)?.let { d -> if (d.isFinite()) d.toLong() else null }
    }

    private fun JsonObject.double(name: String): Double? = get(name)?.doubleOrNull()

    private fun JsonObject.objectOrNull(name: String): JsonObject? = (get(name) as? JsonObject)

    private fun JsonObject.arrayOrNull(name: String): JsonArray? = (get(name) as? JsonArray)
}

private fun JsonElement.doubleOrNull(): Double? {
    if (isJsonNull || !isJsonPrimitive) return null
    val p = asJsonPrimitive
    val d = when {
        p.isNumber -> runCatching { p.asDouble }.getOrNull()
        p.isString -> p.asString.trim().toDoubleOrNull()
        else -> null
    } ?: return null
    return if (d.isFinite()) d else null
}
