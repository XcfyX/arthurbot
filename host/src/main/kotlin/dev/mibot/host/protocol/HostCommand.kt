package dev.mibot.host.protocol

import com.google.gson.JsonElement
import com.google.gson.JsonObject

/**
 * A validated remote command. Parsing produces one of these or an explicit rejection; there is no
 * "best effort" path, so a malformed or unknown command can never half-execute.
 */
sealed interface HostCommand {
    /** Start or renew a manual press. Same entry point the on-device manual pad uses. */
    data class Hold(val left: Int, val right: Int) : HostCommand

    /** Revoke the current press: neutral / stop the held target through the existing path. */
    data object Release : HostCommand

    /** Non-emergency STOP. Cancels the press and reaches the Runtime's STOP latch. */
    data object Stop : HostCommand

    /** Emergency STOP. */
    data object EmergencyStop : HostCommand

    /** The single explicit release of the ESP e-stop latch. Never ARM's or resumes motion. */
    data object ClearStop : HostCommand

    /** A `RobotAction` v1 JSON object, dispatched through the existing deterministic validator. */
    data class Action(val json: String) : HostCommand

    /** A semantic request, admitted by the same gate the local console uses. */
    data class Text(val text: String) : HostCommand

    /** A controlled Mi9 capability. Unimplemented names answer UNSUPPORTED, never a silent success. */
    data class Function(val name: String, val params: JsonObject) : HostCommand
}

/**
 * The outcome reported back to the caller. `ACCEPTED` means "received, terminal result follows" and
 * is never used to claim that physics happened.
 */
data class CommandOutcome(val status: AckStatus, val detail: String = "", val result: JsonElement? = null)
