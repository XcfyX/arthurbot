package dev.mibot.core.update

import kotlin.test.*

class LastGoodApkVerifierTest {
    private val sha = "a".repeat(64)
    private val signer = "b".repeat(64)

    @Test fun `matching backup is accepted`() {
        LastGoodApkVerifier.verify(7, sha, 7, sha, signer, signer)
    }

    @Test fun `missing recorded hash fails closed`() {
        assertFailsWith<IllegalArgumentException> {
            LastGoodApkVerifier.verify(7, null, 7, sha, signer, signer)
        }
        assertFailsWith<IllegalArgumentException> {
            LastGoodApkVerifier.verify(7, "", 7, sha, signer, signer)
        }
    }

    @Test fun `missing or malformed pinned signer fails closed`() {
        for (pinned in listOf("", "not-a-hash", "b".repeat(63), "b".repeat(65), "z".repeat(64))) {
            assertFailsWith<IllegalArgumentException> {
                LastGoodApkVerifier.verify(7, sha, 7, sha, pinned, pinned)
            }
        }
    }

    @Test fun `changed hash, version or signer is refused before the install`() {
        assertFailsWith<IllegalArgumentException> {
            LastGoodApkVerifier.verify(7, sha, 7, "c".repeat(64), signer, signer)
        }
        assertFailsWith<IllegalArgumentException> {
            LastGoodApkVerifier.verify(7, sha, 6, sha, signer, signer)
        }
        assertFailsWith<IllegalArgumentException> {
            LastGoodApkVerifier.verify(7, sha, 7, sha, "d".repeat(64), signer)
        }
        assertFailsWith<IllegalArgumentException> {
            LastGoodApkVerifier.verify(0, sha, 0, sha, signer, signer)
        }
    }
}
