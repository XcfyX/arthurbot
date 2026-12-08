package dev.mibot.runtime.esp

import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

/**
 * WP-C2: every App STOP / ESTOP transmission must name its caller.
 *
 * The value set is fixed by the 2026-12-02 verdict; there is deliberately no
 * DEFAULT/ANONYMOUS member. The compiler forces each App send path to choose
 * one, so a later trace can always tell the operator button apart from a
 * lifecycle pause, a pad release, an exploration cancel, a transport timeout or
 * a BLE callback.
 */
enum class StopCallerTag {
    /** The on-screen STOP / emergency button. */
    USER_STOP_BTN,
    /** The direction pad or joystick returned to neutral / the page let go. */
    DIR_PAD_RELEASE,
    /** The App went to background or was torn down. */
    APP_LIFECYCLE_PAUSE,
    /** The exploration round was cancelled. */
    EXPLORE_CANCEL,
    /** A control/link timeout or watchdog path decided to stop (also the runtime-internal body stop). */
    TRANSPORT_TIMEOUT,
    /** A BLE GATT callback (disconnect / close-time owed STOP flush) decided to stop. */
    BLE_CALLBACK,
}

/** One attributed STOP/ESTOP send, joined later against ESP `stopCounter`/`lastStop*`. */
data class StopAttribution(
    val tsMs: Long,
    val transport: String,
    val verb: String,
    val callerTag: StopCallerTag,
    /** ESP stopCounter seen before this send; null when the link/firmware did not report it. */
    val stopCounterBefore: Long?,
    /** Firmware C1 random `bootId` seen at send time; null when the board did not report it (never the encoder boot). */
    val bootId: Long? = null,
    /** Additional non-enum detail (e.g. a runtime stop reason or EXPLORE_LINK_LOST). */
    val detail: String? = null,
)

/** Where attributed STOP evidence goes; the default is a no-op, never a precondition. */
fun interface StopAttributionSink {
    fun record(entry: StopAttribution)
}

internal object NoopStopAttributionSink : StopAttributionSink {
    override fun record(entry: StopAttribution) = Unit
}

/**
 * App-private JSONL recorder: one line per STOP/ESTOP send.
 *
 * Writing is best-effort and serialized so two links cannot interleave; a full
 * disk or read-only directory drops the line and never disturbs the STOP path.
 * The file is `stop_attribution.jsonl` in the configured directory.
 */
class FileStopAttributionSink(private val dir: File) : StopAttributionSink {
    private val lock = Any()
    private val file = File(dir, "stop_attribution.jsonl")

    override fun record(entry: StopAttribution) = synchronized(lock) {
        try {
            dir.mkdirs()
            val line = JSONObject()
                .put("tsMs", entry.tsMs)
                .put("transport", entry.transport)
                .put("verb", entry.verb)
                .put("callerTag", entry.callerTag.name)
                .put("stopCounterBefore", entry.stopCounterBefore ?: JSONObject.NULL)
                .put("bootId", entry.bootId ?: JSONObject.NULL)
                .put("detail", entry.detail ?: JSONObject.NULL)
                .toString()
            FileOutputStream(file, true).use { out ->
                out.write((line + "\n").toByteArray(Charsets.UTF_8))
                out.flush()
            }
        } catch (_: Exception) {
            // Diagnostics only: never let a trace failure stand in for a STOP.
        }
    }
}
