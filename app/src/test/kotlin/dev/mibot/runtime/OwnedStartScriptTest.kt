package dev.mibot.runtime

import dev.mibot.runtime.brain.OwnedStartScript
import org.junit.Assert.*
import org.junit.Test

/**
 * The root start script is deployed through ADB into `/data/local/tmp`, so root may only execute it after
 * the ownership/integrity policy accepts it. These tests exercise that policy without `su` or a device:
 * the shell command itself is asserted statically, and the accept/refuse decisions are pure functions.
 */
class OwnedStartScriptTest {
    @Test fun onlyRootAndTheDeployingShellOwnTheScript() {
        assertTrue(OwnedStartScript.acceptsOwner(0))
        assertTrue(OwnedStartScript.acceptsOwner(2000))
        for (uid in listOf(-1, 1000, 10123, 10001, 65534)) {
            assertFalse("uid $uid must not own the executed script", OwnedStartScript.acceptsOwner(uid))
        }
    }

    @Test fun otherWritableModesAreRefused() {
        for (mode in listOf("644", "664", "600", "644", "0644", "0755", "4755")) {
            assertTrue("mode $mode should be accepted", OwnedStartScript.acceptsMode(mode))
        }
        for (mode in listOf("646", "666", "777", "0002", "602", "612", "", "abc", "64x", null)) {
            assertFalse("mode $mode must be refused", OwnedStartScript.acceptsMode(mode))
        }
    }

    @Test fun scriptHashIsExactAndWhitelisted() {
        for (hash in OwnedStartScript.ALLOWED_SHA256) assertTrue(hash, OwnedStartScript.matchesHash(hash))
        assertTrue(OwnedStartScript.matchesHash("  ${OwnedStartScript.CURRENT_SHA256}\n"))
        for (value in listOf(null, "", "0", OwnedStartScript.CURRENT_SHA256.dropLast(1),
            OwnedStartScript.CURRENT_SHA256.uppercase())) {
            assertFalse("hash '$value' must not match", OwnedStartScript.matchesHash(value))
        }
        assertFalse(OwnedStartScript.matchesHash(OwnedStartScript.CURRENT_SHA256,
            OwnedStartScript.ALLOWED_SHA256 - OwnedStartScript.CURRENT_SHA256))
    }

    @Test fun commandVerifiesIdentityBeforeExec() {
        val command = OwnedStartScript.command()
        for (required in listOf(
            "id -u",                 // must actually be root
            "test -f", "test ! -L",  // regular file, not a symlink
            "stat -c %u", "stat -c %g", "stat -c %a",
            "sha256sum",
            OwnedStartScript.CURRENT_SHA256,
            "exec sh",
        )) {
            assertTrue("verification command is missing '$required':\n$command", command.contains(required))
        }
        // Every pinned official revision is accepted; anything else exits before exec.
        for (hash in OwnedStartScript.ALLOWED_SHA256) {
            assertTrue("hash whitelist is missing $hash", command.contains(hash))
        }
        // The exact pinned path is what gets executed; no second/indirect path is accepted.
        assertTrue(command.contains(OwnedStartScript.PATH))
        assertTrue(command.trimEnd().endsWith("exec sh \"\$S\""))
        // The old readable-only check must be gone: readability alone was the vulnerability.
        assertFalse(command.contains("test -r"))
    }

    @Test fun refusalCodesNameTheSpecificGapAndDoNotHideTheServiceFailure() {
        for (code in 21..26) assertNotNull("exit $code must map to a reason", OwnedStartScript.refusal(code))
        assertNull(OwnedStartScript.refusal(0))
        assertNull("the script's own failure keeps its generic startup reason", OwnedStartScript.refusal(1))
        assertTrue(OwnedStartScript.refusal(26)!!.contains("SHA-256"))
    }
}
