package dev.mibot.core.motion

import dev.mibot.core.link.EspCountGoalFeedback
import kotlin.test.*

class GoalOutcomeTest {
    private val delta = listOf(100, 200, -100, -200)

    private fun feedback(
        state: String,
        reason: String = "ACCEPTED",
        progress: List<Int> = listOf(10, 20, -10, -20),
        session: Int = 7,
    ) = assertNotNull(
        EspCountGoalFeedback.parse(
            """{"protocol":"ESP-COMM/1.1","boot":71,"at":500,"session":7,"epoch":2,"seq":9,"ok":true,"result":"GOALSTATUS","available":false,"goal":{"session":$session,"epoch":1,"seq":3,"state":"$state","reason":"$reason","delta":[${delta.joinToString(",")}],"progress":[${progress.joinToString(",")}]}}""".toByteArray(),
        ),
    )

    @Test fun aVerifiedCompletionIsDone() {
        assertEquals(
            GoalOutcome.Value.Done,
            GoalOutcome.of(feedback("COMPLETED", "ENCODER_SETTLED", delta), completed = true, stopCounterAdvanced = false),
        )
    }

    @Test fun completionWinsOverAStopThatHappenedAfterwards() {
        // A finished count goal leaves the body blocked and disarmed, and an operator may stop it
        // afterwards, so both signals can be present at once. Completion is still the truthful
        // outcome — hence the ordering inside of().
        assertEquals(
            GoalOutcome.Value.Done,
            GoalOutcome.of(feedback("COMPLETED", "ENCODER_SETTLED", delta), completed = true, stopCounterAdvanced = true),
        )
    }

    @Test fun aStopCounterAdvanceStopsEvenWhileTheGoalStillReadsRunning() {
        // The firmware halts the wheels when the 250ms lease lapses but never cancels the goal, so
        // RUNNING + a moved stop counter is the normal "lease lapsed" shape, not a contradiction.
        val running = feedback("RUNNING")
        assertEquals(
            GoalOutcome.Value.Stopped,
            GoalOutcome.of(running, completed = false, stopCounterAdvanced = true),
        )
    }

    @Test fun aCancelledGoalIsStopped() {
        assertEquals(
            GoalOutcome.Value.Stopped,
            GoalOutcome.of(feedback("CANCELLED", "REVOKED"), completed = false, stopCounterAdvanced = false),
        )
    }

    @Test fun progressIsReportedWhileRunningAndSettling() {
        for (state in listOf("RUNNING", "SETTLING")) {
            val value = GoalOutcome.of(feedback(state), completed = false, stopCounterAdvanced = false)
            assertIs<GoalOutcome.Value.InProgress>(value)
            assertEquals(delta, value.delta)
        }
    }

    @Test fun aFaultCarriesTheFirmwareReason() {
        assertEquals(
            GoalOutcome.Value.Failed("TARGET_SKEW"),
            GoalOutcome.of(feedback("FAULT", "TARGET_SKEW"), completed = false, stopCounterAdvanced = false),
        )
        assertEquals(
            GoalOutcome.Value.Failed("TARGET_TIMEOUT"),
            GoalOutcome.of(feedback("FAULT", "TARGET_TIMEOUT"), completed = false, stopCounterAdvanced = false),
        )
    }

    @Test fun anUnverifiedCompletionIsNotDone() {
        // completedFor also binds boot/session/epoch/seq, so a COMPLETED state for a different goal
        // must not be read as our completion.
        assertEquals(
            GoalOutcome.Value.InProgress(delta, listOf(10, 20, -10, -20)),
            GoalOutcome.of(feedback("COMPLETED", "ENCODER_SETTLED"), completed = false, stopCounterAdvanced = false),
        )
    }
}
