package dev.mibot.host.protocol

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive

/** One journal entry as the host reports it. Fields are copied verbatim; nothing is inferred. */
data class HostEventView(
    val timestampMs: Long,
    val module: String,
    val event: String,
    val state: String?,
    val latencyMs: Long?,
    val result: String?,
    val error: String?,
)

/**
 * A parsed command, or an explicit rejection that still carries the caller's `cmdId` so the error
 * can be correlated. There is no partial success: an `Invalid` result never executed anything.
 */
sealed interface CommandParse {
    data class Ok(val cmdId: String, val command: HostCommand) : CommandParse
    data class Invalid(val cmdId: String, val outcome: CommandOutcome) : CommandParse
}

/**
 * The `MIBOT-REMOTE/1` codec.
 *
 * Parsing is strict by construction: an unknown version, an unknown envelope or command type, an
 * unknown key, a non-integer where an integer is required, an out-of-range value or an oversized
 * message is an explicit rejection. Nothing is coerced and nothing is partially applied.
 *
 * Encoding writes `null` for every unknown field rather than omitting it, so a consumer can tell
 * "unknown" apart from "field absent" without out-of-band knowledge.
 */
object HostJson {
    /** JSON integer literal: optional minus then digits, no fraction, no exponent. */
    private val INTEGER_LITERAL = Regex("-?(?:0|[1-9][0-9]*)")

    // ---------------------------------------------------------------- encode

    fun telemetryEnvelope(seq: Long, frame: TelemetryFrame): String =
        JsonObject().apply {
            addProperty("v", HostProtocol.VERSION)
            addProperty("type", EnvelopeType.TELEMETRY)
            addProperty("seq", seq)
            addProperty("atMs", frame.atMs)
            add("data", telemetry(frame))
        }.toString()

    fun ackEnvelope(cmdId: String, outcome: CommandOutcome): String =
        JsonObject().apply {
            addProperty("v", HostProtocol.VERSION)
            addProperty("type", EnvelopeType.ACK)
            addProperty("cmdId", cmdId)
            add("ack", JsonObject().apply {
                addProperty("status", outcome.status.name)
                addProperty("detail", outcome.detail)
                add("result", outcome.result ?: JsonNull.INSTANCE)
            })
        }.toString()

    fun driverEnvelope(driver: DriverTelemetry, granted: Boolean, reason: String?): String =
        JsonObject().apply {
            addProperty("v", HostProtocol.VERSION)
            addProperty("type", EnvelopeType.DRIVER)
            add("driver", JsonObject().apply {
                addProperty("granted", granted)
                str("owner", driver.owner)
                str("ownerLabel", driver.ownerLabel)
                addProperty("sinceMs", driver.sinceMs)
                addProperty("held", driver.held)
                str("reason", reason)
            })
        }.toString()

    fun eventEnvelope(event: HostEventView): String =
        JsonObject().apply {
            addProperty("v", HostProtocol.VERSION)
            addProperty("type", EnvelopeType.EVENT)
            add("event", JsonObject().apply {
                addProperty("timestampMs", event.timestampMs)
                addProperty("module", event.module)
                addProperty("event", event.event)
                str("state", event.state)
                num("latencyMs", event.latencyMs)
                str("result", event.result)
                str("error", event.error)
            })
        }.toString()

    fun healthJson(
        bootMs: Long,
        appVersion: String,
        buildSha: String,
        paired: Boolean,
        pairingOpen: Boolean,
    ): String = JsonObject().apply {
        addProperty("v", HostProtocol.VERSION)
        addProperty("protocol", HostProtocol.NAME)
        addProperty("service", HostProtocol.SERVICE)
        addProperty("boot", bootMs)
        addProperty("appVersion", appVersion)
        addProperty("buildSha", buildSha)
        addProperty("paired", paired)
        addProperty("pairingOpen", pairingOpen)
    }.toString()

    fun pairGrantedJson(token: String, label: String): String = JsonObject().apply {
        addProperty("v", HostProtocol.VERSION)
        addProperty("token", token)
        addProperty("label", label)
    }.toString()

    fun errorJson(error: String, retryAfterMs: Long? = null): String = JsonObject().apply {
        addProperty("v", HostProtocol.VERSION)
        addProperty("error", error)
        num("retryAfterMs", retryAfterMs)
    }.toString()

    fun telemetry(frame: TelemetryFrame): JsonObject = JsonObject().apply {
        // Frame-level provenance, next to the timestamp it describes. Null when the host cannot tell.
        str("provenance", frame.provenance)
        add("robot", frame.robotDetail ?: JsonNull.INSTANCE)
        add("system", JsonObject().apply {
            addProperty("runtimeState", frame.system.runtimeState)
            addProperty("uptimeMs", frame.system.uptimeMs)
            addProperty("appVersion", frame.system.appVersion)
            addProperty("buildSha", frame.system.buildSha)
            addProperty("source", frame.system.source)
        })
        add("phone", JsonObject().apply {
            num("batteryPercent", frame.phone.batteryPercent)
            bool("charging", frame.phone.charging)
            num("batteryTemperatureC", frame.phone.batteryTemperatureC)
            bool("networkAvailable", frame.phone.networkAvailable)
            num("processPssMb", frame.phone.processPssMb)
            num("processCpuPercent", frame.phone.processCpuPercent)
            num("thermalStatus", frame.phone.thermalStatus)
            num("ageMs", frame.phone.ageMs)
            addProperty("fresh", frame.phone.fresh)
            addProperty("source", frame.phone.source)
        })
        add("brain", JsonObject().apply {
            addProperty("status", frame.brain.status)
            str("provider", frame.brain.provider)
            str("model", frame.brain.model)
            str("mode", frame.brain.mode)
            num("lastLatencyMs", frame.brain.lastLatencyMs)
            bool("cloudConfigured", frame.brain.cloudConfigured)
            addProperty("source", frame.brain.source)
        })
        add("interaction", JsonObject().apply {
            addProperty("state", frame.interaction.state)
            addProperty("userSpeaking", frame.interaction.userSpeaking)
            addProperty("lastUserText", frame.interaction.lastUserText)
            addProperty("lastRobotText", frame.interaction.lastRobotText)
        })
        add("task", JsonObject().apply {
            str("currentTask", frame.task.currentTask)
            str("currentSkill", frame.task.currentSkill)
            str("lastAction", frame.task.lastAction)
            str("lastActionResult", frame.task.lastActionResult)
            addProperty("resultSequence", frame.task.resultSequence)
            addProperty("autonomous", frame.task.autonomous)
            str("detail", frame.task.detail)
        })
        add("perception", JsonObject().apply {
            bool("cameraAvailable", frame.perception.cameraAvailable)
            addProperty("cameraRunning", frame.perception.cameraRunning)
            bool("cameraHealthy", frame.perception.cameraHealthy)
            num("frameAgeMs", frame.perception.frameAgeMs)
            addProperty("fresh", frame.perception.fresh)
            num("frameId", frame.perception.frameId)
            bool("personVisible", frame.perception.personVisible)
            num("personCount", frame.perception.personCount)
            add("objects", frame.perception.objects?.let { list ->
                JsonArray().apply { list.forEach { o -> add(JsonObject().apply {
                    addProperty("class", o.className); addProperty("confidence", o.confidence); addProperty("direction", o.direction)
                }) } }
            } ?: JsonNull.INSTANCE)
            num("latencyMs", frame.perception.latencyMs)
            str("source", frame.perception.source)
        })
        add("body", JsonObject().apply {
            addProperty("bodyType", frame.body.bodyType)
            addProperty("connected", frame.body.connected)
            addProperty("motionState", frame.body.motionState)
            addProperty("obstacleBlocked", frame.body.obstacleBlocked)
            num("robotBatteryPercent", frame.body.robotBatteryPercent)
            add("pose", frame.body.pose?.let { p -> JsonObject().apply {
                addProperty("xM", p.xM); addProperty("yM", p.yM); addProperty("headingRad", p.headingRad); addProperty("simulated", p.simulated)
            } } ?: JsonNull.INSTANCE)
            addProperty("source", frame.body.source)
        })
        add("esp", JsonObject().apply {
            addProperty("connection", frame.esp.connection)
            addProperty("fresh", frame.esp.fresh)
            num("ageMs", frame.esp.ageMs)
            str("link", frame.esp.link)
            str("firmware", frame.esp.firmware)
            str("ip", frame.esp.ip)
            str("owner", frame.esp.owner)
            num("ownerSession", frame.esp.ownerSession)
            bool("enabled", frame.esp.enabled)
            bool("armed", frame.esp.armed)
            bool("fault", frame.esp.fault)
            bool("watchdogExpired", frame.esp.watchdogExpired)
            bool("manualPwmMode", frame.esp.manualPwmMode)
            num("manualPwmCeiling", frame.esp.manualPwmCeiling)
            add("pwm", frame.esp.pwm?.let { JsonArray().apply { it.forEach { v -> add(v) } } } ?: JsonNull.INSTANCE)
            add("counts", frame.esp.counts?.let { JsonArray().apply { it.forEach { v -> add(v) } } } ?: JsonNull.INSTANCE)
            add("measuredCps", frame.esp.measuredCps?.let { JsonArray().apply {
                it.forEach { value -> if (value != null && value.isFinite()) add(value) else add(JsonNull.INSTANCE) }
            } } ?: JsonNull.INSTANCE)
            add("targetCps", frame.esp.targetCps?.let { JsonArray().apply {
                it.forEach { value -> if (value != null && value.isFinite()) add(value) else add(JsonNull.INSTANCE) }
            } } ?: JsonNull.INSTANCE)
            num("stopCounter", frame.esp.stopCounter)
            num("rttMs", frame.esp.rttMs)
            str("source", frame.esp.source)
            str("controlLink", frame.esp.controlLink)
            bool("bleConnected", frame.esp.bleConnected)
            bool("wifiConnected", frame.esp.wifiConnected)
        })
        add("safety", JsonObject().apply {
            addProperty("motionStopLatch", frame.safety.motionStopLatch)
            bool("stopConfirmed", frame.safety.stopConfirmed)
            addProperty("motionEpoch", frame.safety.motionEpoch)
            str("lastDenial", frame.safety.lastDenial)
        })
        add("driver", JsonObject().apply {
            addProperty("held", frame.driver.held)
            str("owner", frame.driver.owner)
            str("ownerLabel", frame.driver.ownerLabel)
            addProperty("sinceMs", frame.driver.sinceMs)
            addProperty("maxMagnitude", frame.driver.maxMagnitude)
            addProperty("holdTimeoutMs", frame.driver.holdTimeoutMs)
            addProperty("renewIntervalMs", frame.driver.renewIntervalMs)
        })
    }

    // ---------------------------------------------------------------- decode

    /** Pair request body. `label` is optional and only used for display. */
    fun parsePairRequest(body: String): Pair<String, String>? {
        if (body.toByteArray(Charsets.UTF_8).size > HostProtocol.MAX_PAIRING_BODY_BYTES) return null
        val root = parseObject(body) ?: return null
        if (root.keySet() != setOf("code", "label") && root.keySet() != setOf("code")) return null
        val code = root.string("code") ?: return null
        if (!code.matches(Regex("[0-9]{6}"))) return null
        val label = if (root.has("label")) {
            val raw = root.string("label") ?: return null
            if (raw.length > HostProtocol.MAX_LABEL_CHARS) return null
            raw.ifBlank { "未命名终端" }
        } else "未命名终端"
        return code to label
    }

    /**
     * Parses either an HTTP `/command` body (`{v,cmdId,cmd}`) or a WebSocket `CMD` envelope
     * (`{v,type:"CMD",cmdId,cmd}`). An optional `type` must be `CMD` when present.
     */
    fun parseCommand(raw: String): CommandParse {
        if (raw.toByteArray(Charsets.UTF_8).size > HostProtocol.MAX_MESSAGE_BYTES) {
            return invalid("", "message exceeds ${HostProtocol.MAX_MESSAGE_BYTES} bytes")
        }
        val root = parseObject(raw) ?: return invalid("", "message must be a JSON object")
        val allowedRoot = setOf("v", "type", "cmdId", "cmd")
        if (!root.keySet().all { it in allowedRoot }) return invalid("", "unknown top-level field")
        val cmdId = root.string("cmdId").orEmpty()
        if (root.integer("v") != HostProtocol.VERSION.toLong()) return invalid(cmdId, "unsupported protocol version")
        if (root.has("type") && root.string("type") != EnvelopeType.CMD) return invalid(cmdId, "unsupported envelope type")
        if (cmdId.isEmpty() || cmdId.length > HostProtocol.MAX_CMD_ID_CHARS) return invalid(cmdId, "invalid cmdId")
        val cmd = root.get("cmd") as? JsonObject ?: return invalid(cmdId, "missing cmd object")
        return when (val parsed = parseCommandBody(cmd)) {
            // The body parser's status is preserved: an unknown command type must stay UNSUPPORTED
            // rather than being flattened into a generic rejection.
            is CommandParse.Invalid -> invalid(cmdId, parsed.outcome.detail, parsed.outcome.status)
            is CommandParse.Ok -> CommandParse.Ok(cmdId, parsed.command)
        }
    }

    private fun invalid(cmdId: String, detail: String, status: AckStatus = AckStatus.REJECTED) =
        CommandParse.Invalid(cmdId, CommandOutcome(status, detail))

    private fun parseCommandBody(cmd: JsonObject): CommandParse {
        val type = cmd.string("type") ?: return invalid("", "missing cmd.type")
        fun keys(vararg extra: String): Boolean = cmd.keySet() == setOf("type", *extra)
        fun ok(command: HostCommand): CommandParse = CommandParse.Ok("", command)
        return when (type) {
            CommandType.HOLD -> {
                if (!keys("left", "right")) return invalid("", "HOLD takes exactly left and right")
                val left = cmd.integer("left") ?: return invalid("", "HOLD left must be an integer")
                val right = cmd.integer("right") ?: return invalid("", "HOLD right must be an integer")
                val limit = HostProtocol.MAX_MAGNITUDE.toLong()
                if (left !in -limit..limit || right !in -limit..limit) {
                    return invalid("", "HOLD magnitude must be within ±$limit")
                }
                ok(HostCommand.Hold(left.toInt(), right.toInt()))
            }
            CommandType.RELEASE -> if (!keys()) invalid("", "RELEASE takes no fields") else ok(HostCommand.Release)
            CommandType.STOP -> if (!keys()) invalid("", "STOP takes no fields") else ok(HostCommand.Stop)
            CommandType.EMERGENCY_STOP -> if (!keys()) invalid("", "EMERGENCY_STOP takes no fields") else ok(HostCommand.EmergencyStop)
            CommandType.CLEAR_STOP -> if (!keys()) invalid("", "CLEAR_STOP takes no fields") else ok(HostCommand.ClearStop)
            CommandType.ACTION -> {
                if (!keys("json")) return invalid("", "ACTION takes exactly json")
                val json = cmd.string("json") ?: return invalid("", "ACTION json must be a string")
                if (json.isBlank() || json.length > 4096) return invalid("", "ACTION json length out of range")
                ok(HostCommand.Action(json))
            }
            CommandType.TEXT -> {
                if (!keys("text")) return invalid("", "TEXT takes exactly text")
                val text = cmd.string("text") ?: return invalid("", "TEXT text must be a string")
                if (text.isBlank() || text.length > HostProtocol.MAX_TEXT_CHARS) {
                    return invalid("", "TEXT must contain 1–${HostProtocol.MAX_TEXT_CHARS} characters")
                }
                ok(HostCommand.Text(text))
            }
            CommandType.FUNCTION -> {
                if (cmd.keySet() != setOf("type", "name") && cmd.keySet() != setOf("type", "name", "params")) {
                    return invalid("", "FUNCTION takes name and optional params")
                }
                val name = cmd.string("name") ?: return invalid("", "FUNCTION name must be a string")
                if (name.isEmpty() || name.length > 64) return invalid("", "invalid FUNCTION name")
                val params = if (cmd.has("params")) {
                    (cmd.get("params") as? JsonObject ?: return invalid("", "FUNCTION params must be an object"))
                } else JsonObject()
                ok(HostCommand.Function(name, params))
            }
            else -> invalid("", "unknown cmd.type", AckStatus.UNSUPPORTED)
        }
    }

    // ---------------------------------------------------------------- helpers

    private fun parseObject(raw: String): JsonObject? = try {
        val element = JsonParser.parseString(raw)
        element as? JsonObject
    } catch (_: Exception) {
        null
    }

    private fun JsonObject.string(name: String): String? {
        val element = get(name) ?: return null
        if (element.isJsonNull) return null
        val primitive = element as? JsonPrimitive ?: return null
        if (!primitive.isString) return null
        return primitive.asString
    }

    /** Integers must be literal integers: `10.0` and `1e1` are rejected, not truncated. */
    private fun JsonObject.integer(name: String): Long? {
        val element = get(name) ?: return null
        if (element.isJsonNull) return null
        val primitive = element as? JsonPrimitive ?: return null
        if (!primitive.isNumber) return null
        val literal = primitive.asString
        if (!literal.matches(INTEGER_LITERAL)) return null
        return literal.toLongOrNull()
    }

    private fun JsonObject.num(name: String, value: Int?) = add(name, if (value == null) JsonNull.INSTANCE else JsonPrimitive(value))
    private fun JsonObject.num(name: String, value: Long?) = add(name, if (value == null) JsonNull.INSTANCE else JsonPrimitive(value))
    private fun JsonObject.num(name: String, value: Double?) = add(name, if (value == null) JsonNull.INSTANCE else JsonPrimitive(value))
    private fun JsonObject.bool(name: String, value: Boolean?) = add(name, if (value == null) JsonNull.INSTANCE else JsonPrimitive(value))
    private fun JsonObject.str(name: String, value: String?) = add(name, value?.let { JsonPrimitive(it) } ?: JsonNull.INSTANCE)
}
