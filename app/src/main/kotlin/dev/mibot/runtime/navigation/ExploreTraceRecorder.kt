package dev.mibot.runtime.navigation

import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

/**
 * Diagnostics sink for one exploration round ("flight recorder").
 *
 * A fix for a stalled frontier needs the evidence of *why* each step was planned
 * and what the chassis actually did, so the coordinator records its own decisions
 * here instead of relying on logcat timing. Every event is one JSON line; writing
 * is best-effort and must never disturb (or block) the motion loop.
 */
internal interface ExploreTraceSink {
    fun startRound(meta: JSONObject) {}
    fun record(eventType: String, payload: JSONObject) {}
    fun endRound(summary: JSONObject) {}
}

/** Default sink: exploration runs exactly as before when no trace directory is configured. */
internal object NoopExploreTraceSink : ExploreTraceSink

/**
 * Appends one `.jsonl` file per round into [dir].
 *
 * - one monitor guards file creation, appends and pruning, so two writes can never interleave;
 * - each line is a single JSON object followed by `'\n'`, written with `FileOutputStream(file, true)`
 *   and flushed immediately (a killed App still leaves the lines it already wrote);
 * - files are named `round_<epochMillis>.jsonl`; when more than [maxFiles] exist the oldest ones
 *   (by modification time) are deleted, so a long session cannot fill the private directory.
 */
internal class FileExploreTraceSink(
    private val dir: File,
    private val maxFiles: Int = 20,
) : ExploreTraceSink {

    private val lock = Any()
    private var current: File? = null

    override fun startRound(meta: JSONObject) = synchronized(lock) {
        val file = File(dir, "round_${System.currentTimeMillis()}.jsonl")
        current = file
        appendLine(file, "ROUND_START", meta)
        pruneLocked()
    }

    override fun record(eventType: String, payload: JSONObject) = synchronized(lock) {
        val file = current ?: File(dir, "round_${System.currentTimeMillis()}.jsonl")
            .also { current = it }
        appendLine(file, eventType, payload)
    }

    override fun endRound(summary: JSONObject) = synchronized(lock) {
        val file = current ?: return@synchronized
        appendLine(file, "ROUND_END", summary)
        current = null
    }

    /** Newest round file by modification time, or null when nothing was ever recorded. */
    fun latestFile(): File? = synchronized(lock) {
        roundFilesLocked().maxByOrNull { it.lastModified() }
    }

    private fun appendLine(file: File, eventType: String, payload: JSONObject) {
        try {
            dir.mkdirs()
            val line = JSONObject()
                .put("atMs", System.currentTimeMillis())
                .put("event", eventType)
                .put("payload", payload)
                .toString()
            FileOutputStream(file, true).use { out ->
                out.write((line + "\n").toByteArray(Charsets.UTF_8))
                out.flush()
            }
        } catch (_: Exception) {
            // A diagnostics trace is evidence, never a precondition: a full disk or a
            // read-only directory drops the line and leaves the exploration loop alone.
        }
    }

    private fun pruneLocked() {
        val files = roundFilesLocked()
        if (files.size <= maxFiles) return
        files.sortedBy { it.lastModified() }
            .take(files.size - maxFiles)
            .forEach { it.delete() }
    }

    private fun roundFilesLocked(): List<File> =
        dir.listFiles { f -> f.isFile && f.name.startsWith("round_") && f.name.endsWith(".jsonl") }
            ?.toList()
            .orEmpty()
}
