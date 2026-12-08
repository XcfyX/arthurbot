package dev.mibot.runtime.scale

/**
 * Pure plan for `records/YYYY-MM.jsonl` (GitHub Contents API has no append operation).
 *
 * A merged weighing reuses the previous `record_id` but changes its content. Treating that as
 * "already uploaded" left the repository with the old weight forever, because the old dedupe
 * check only looked for the id. The planner keeps the file append-only for new ids and rewrites
 * exactly one line when the same id arrives with corrected content.
 */
internal sealed interface ScaleSyncPlan {
    data object Already : ScaleSyncPlan
    data class Append(val body: String) : ScaleSyncPlan
    data class Replace(val body: String) : ScaleSyncPlan
}

internal object ScaleSyncPolicy {
    fun plan(existingText: String?, recordId: String, newLine: String): ScaleSyncPlan {
        if (recordId.isBlank() || newLine.isBlank()) return ScaleSyncPlan.Already
        val base = existingText.orEmpty()
        val lines = base.split('\n').filter { it.isNotEmpty() }
        val index = lines.indexOfFirst { line -> recordIdOf(line) == recordId }
        if (index < 0) {
            val separator = if (base.isEmpty() || base.endsWith('\n')) "" else "\n"
            return ScaleSyncPlan.Append(base + separator + newLine + "\n")
        }
        if (lines[index] == newLine) return ScaleSyncPlan.Already
        val updated = lines.toMutableList()
        updated[index] = newLine
        return ScaleSyncPlan.Replace(updated.joinToString("\n") + "\n")
    }

    /** The record id is emitted by [dev.mibot.core.scale.ScaleRecord.toJsonLine] as `record_id`. */
    private fun recordIdOf(line: String): String? {
        val key = "\"record_id\":\""
        val start = line.indexOf(key)
        if (start < 0) return null
        val valueStart = start + key.length
        val end = line.indexOf('"', valueStart)
        if (end <= valueStart) return null
        return line.substring(valueStart, end)
    }
}

/**
 * URL builder for the GitHub Contents API.
 *
 * The upload writes with `"branch": <configured branch>` in the request body, but every read used
 * to omit `?ref=`: the listing and the current-file/sha lookup therefore came from the default
 * branch. On a non-main branch that is both a wrong baseline and a wrong `sha` for the PUT.
 */
internal object ScaleGitHubUrls {
    fun contents(repo: String, path: String, branch: String, withRef: Boolean): String {
        val base = "https://api.github.com/repos/$repo/contents/$path"
        if (!withRef || branch.isBlank()) return base
        return "$base?ref=" + java.net.URLEncoder.encode(branch, "UTF-8")
    }
}
