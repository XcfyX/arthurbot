package dev.mibot.runtime.scale

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B5-08: the GitHub sync path must read and write the configured branch, and a merged weighing
 * (same `record_id`, corrected line) must rewrite that line instead of being reported "already".
 */
class ScaleSyncPolicyTest {

    @Test fun newRecordIsAppendedAndKeepsExistingLines() {
        val plan = ScaleSyncPolicy.plan(
            existingText = "{\"record_id\":\"old\",\"weight_kg\":70}\n",
            recordId = "new",
            newLine = "{\"record_id\":\"new\",\"weight_kg\":71}",
        )
        assertTrue(plan is ScaleSyncPlan.Append)
        val body = (plan as ScaleSyncPlan.Append).body
        assertTrue("old line preserved", body.contains("\"record_id\":\"old\""))
        assertEquals(2, body.lines().filter { it.isNotBlank() }.size)
        assertTrue("trailing newline", body.endsWith("\n"))
    }

    @Test fun missingFileStartsWithTheNewLine() {
        val plan = ScaleSyncPolicy.plan(null, "r1", "{\"record_id\":\"r1\"}")
        assertEquals(
            "{\"record_id\":\"r1\"}\n",
            (plan as ScaleSyncPlan.Append).body,
        )
    }

    @Test fun identicalLineIsAlreadyUploaded() {
        val line = "{\"record_id\":\"r1\",\"weight_kg\":70}"
        assertEquals(ScaleSyncPlan.Already, ScaleSyncPolicy.plan(line + "\n", "r1", line))
    }

    @Test fun mergedRecordRewritesOnlyItsOwnLine() {
        val before = "{\"record_id\":\"r0\",\"weight_kg\":69}\n"
        val old = "{\"record_id\":\"r1\",\"weight_kg\":70}"
        val corrected = "{\"record_id\":\"r1\",\"weight_kg\":70.4}"
        val plan = ScaleSyncPolicy.plan(before + old + "\n", "r1", corrected)
        assertTrue(plan is ScaleSyncPlan.Replace)
        val body = (plan as ScaleSyncPlan.Replace).body
        assertTrue("other record untouched", body.contains("\"record_id\":\"r0\""))
        assertTrue("corrected line present", body.contains(corrected))
        assertTrue("stale line gone", !body.contains(old))
        assertEquals(2, body.lines().filter { it.isNotBlank() }.size)
    }

    @Test fun readUrlsAlwaysCarryTheConfiguredBranch() {
        assertEquals(
            "https://api.github.com/repos/o/r/contents/records/2026-11.jsonl?ref=main",
            ScaleGitHubUrls.contents("o/r", "records/2026-11.jsonl", "main", withRef = true),
        )
        assertTrue(
            ScaleGitHubUrls.contents("o/r", "records", "fix/b5", withRef = true)
                .endsWith("?ref=fix%2Fb5"),
        )
        assertEquals(
            "https://api.github.com/repos/o/r/contents/records/2026-11.jsonl",
            ScaleGitHubUrls.contents("o/r", "records/2026-11.jsonl", "main", withRef = false),
        )
    }
}
