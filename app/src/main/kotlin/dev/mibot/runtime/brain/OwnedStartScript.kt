package dev.mibot.runtime.brain

/**
 * Ownership and integrity policy for the root start script executed by [OwnedBrainService].
 *
 * The script lives in `/data/local/tmp`, the directory ADB deploys into. It is therefore *not* authored
 * by the app process, and the previous check (`test -r`) let root execute any file an attacker could
 * drop there. This policy checks, before `exec`, that:
 *
 * - the file is a regular file, not a symlink;
 * - file and parent directory are owned by root or the shell uid (the two identities the deployment
 *   path uses), with no other-write bit;
 * - the script bytes match one of the SHA-256 values pinned in this build. Every pinned value is a
 *   committed `scripts/start-product-brain.sh` revision that shipped through the ADB deployment path;
 *   a modified or foreign script is refused, never executed.
 *
 * The checks run inside the already-root `su` shell, so a denial exits with a distinct non-zero code and
 * the service reports the matching reason instead of starting something else. This does not verify the
 * runtime/model binaries the script itself launches; that is a separate deployment-integrity gap.
 */
internal object OwnedStartScript {
    const val PATH = "/data/local/tmp/mibot-head-product-20261009/start-product-brain.sh"

    /**
     * Known-good hashes of `scripts/start-product-brain.sh` across its committed history (all LF bytes).
     * The current build's script is [CURRENT_SHA256]; older entries keep already-deployed, app-authored
     * scripts startable without weakening the check (anything not in this set is still refused).
     */
    const val CURRENT_SHA256 = "060fc6ead75bfd83bfd64c5417ffd08d10f66a744939b36fd94b71dad589e32e"
    val ALLOWED_SHA256: Set<String> = setOf(
        CURRENT_SHA256,
        "efcf31a0c962389746bb181004990b959c10ef35b543e5a364fd2bd079a0522a",
        "d2ad3c8e987b4c8da45a0260bc10dac5a6e559a4573fe4b8377693c3fa8b5904",
        "3ad4688927c65a444802516074f6f2247201bd42eee3531afc767139337c7da9",
        "29d54c5d1ae89ca3024b1bc1dd8ba672f4483d8bb5b3c59202c86826142975a1",
        "6b030e2a1eae024834f4c6c200a76fd5feedb803a47157ad413745c1ead63e0a",
    )

    private const val SHELL_UID = 2000

    /** The deployment path owns files as root or shell; nothing else may own the script. */
    fun acceptsOwner(uid: Int): Boolean = uid == 0 || uid == SHELL_UID

    /**
     * `stat -c %a` mode string. Reject anything unparsable and reject the other-write bit (the low bit
     * of the last octal digit: 2/3/6/7). The file's group is the trusted shell group, and the pinned
     * hash still guards content if it changes.
     */
    fun acceptsMode(mode: String?): Boolean {
        val text = mode?.trim().orEmpty()
        if (text.isEmpty() || text.any { it !in '0'..'7' }) return false
        return text.last() !in "2367"
    }

    /** Integrity is exact: only a pinned, case-sensitive hash is accepted. */
    fun matchesHash(actual: String?, expected: Set<String> = ALLOWED_SHA256): Boolean =
        actual?.trim()?.let { it in expected } == true

    /** Non-zero exit codes emitted by [command], mapped to an operator-readable refusal. */
    fun refusal(exitCode: Int): String? = when (exitCode) {
        21 -> "root access unavailable"
        22 -> "script is not a regular, non-symlink file"
        23 -> "script metadata could not be read"
        24 -> "script owner/group is not root or shell"
        25 -> "script or its directory is writable by others"
        26 -> "script SHA-256 does not match a pinned build"
        else -> null
    }

    /**
     * The `su -c` payload: verify identity/integrity, then exec the script (never a copy or a different
     * path). A failure exits before `exec`, so a refused script cannot run at all.
     */
    fun command(path: String = PATH, sha256: Set<String> = ALLOWED_SHA256): String = buildString {
        val quotedPath = quote(path)
        appendLine("S=$quotedPath")
        appendLine("test \"${'$'}(id -u)\" = 0 || { echo ROOT_UNAVAILABLE >&2; exit 21; }")
        appendLine("test -f \"${'$'}S\" && test ! -L \"${'$'}S\" || { echo SCRIPT_NOT_REGULAR >&2; exit 22; }")
        appendLine("o=${'$'}(stat -c %u \"${'$'}S\" 2>/dev/null) || { echo SCRIPT_STAT_FAILED >&2; exit 23; }")
        appendLine("g=${'$'}(stat -c %g \"${'$'}S\" 2>/dev/null) || { echo SCRIPT_STAT_FAILED >&2; exit 23; }")
        appendLine("m=${'$'}(stat -c %a \"${'$'}S\" 2>/dev/null) || { echo SCRIPT_STAT_FAILED >&2; exit 23; }")
        appendLine("case \"${'$'}o\" in 0|$SHELL_UID) ;; *) echo SCRIPT_OWNER_UNTRUSTED >&2; exit 24;; esac")
        appendLine("case \"${'$'}g\" in 0|$SHELL_UID) ;; *) echo SCRIPT_GROUP_UNTRUSTED >&2; exit 24;; esac")
        appendLine("case \"${'$'}m\" in *[2367]) echo SCRIPT_WRITABLE_BY_OTHERS >&2; exit 25;; esac")
        appendLine("D=${'$'}(dirname \"${'$'}S\")")
        appendLine("do=${'$'}(stat -c %u \"${'$'}D\" 2>/dev/null) || { echo DIR_STAT_FAILED >&2; exit 23; }")
        appendLine("dg=${'$'}(stat -c %g \"${'$'}D\" 2>/dev/null) || { echo DIR_STAT_FAILED >&2; exit 23; }")
        appendLine("dm=${'$'}(stat -c %a \"${'$'}D\" 2>/dev/null) || { echo DIR_STAT_FAILED >&2; exit 23; }")
        appendLine("case \"${'$'}do\" in 0|$SHELL_UID) ;; *) echo DIR_OWNER_UNTRUSTED >&2; exit 24;; esac")
        appendLine("case \"${'$'}dg\" in 0|$SHELL_UID) ;; *) echo DIR_GROUP_UNTRUSTED >&2; exit 24;; esac")
        appendLine("case \"${'$'}dm\" in *[2367]) echo DIR_WRITABLE_BY_OTHERS >&2; exit 25;; esac")
        appendLine("h=${'$'}(sha256sum \"${'$'}S\" 2>/dev/null | awk '{print ${'$'}1}')")
        appendLine("case \"${'$'}h\" in ${sha256.joinToString("|")}) ;; *) echo SCRIPT_HASH_MISMATCH >&2; exit 26;; esac")
        append("exec sh \"${'$'}S\"")
    }

    /** POSIX single-quote escaping; the pinned path has no quote, but the command must stay well formed. */
    private fun quote(value: String): String = "'" + value.replace("'", "'\"'\"'") + "'"
}
