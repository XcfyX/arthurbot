package dev.mibot.runtime.diagnostics

import dev.mibot.core.events.RobotEvent
import org.json.JSONObject

/** Export event timing and categories without copying free-form state, results, or errors. */
internal fun diagnosticEventLog(events: List<RobotEvent>): String =
    events.joinToString(separator = "\n", postfix = if (events.isEmpty()) "" else "\n") { event ->
        JSONObject()
            .put("timestamp", event.timestampMs)
            .put("module", event.module)
            .put("event", event.event)
            .put("latencyMs", event.latencyMs ?: JSONObject.NULL)
            .toString()
    }
