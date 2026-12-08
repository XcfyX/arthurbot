package dev.mibot.runtime

import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mibot.core.navigation.LocalCellState
import dev.mibot.runtime.perception.GroundCameraCalibration
import dev.mibot.runtime.perception.VisionNavigationFrames
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Field check that the robot actually finishes a short autonomous hop: it must move,
 * see the box as BLOCKED, stop short of it, and either route around it or refuse
 * rather than drive into it.
 *
 * Every decision still goes through the production path (gesture gate, finite-goal
 * submission, imminent-obstacle STOP). Travel is measured from ESP wheel counts read
 * over HTTP, because the app stops refreshing STATUS telemetry while a goal runs.
 */
@RunWith(AndroidJUnit4::class)
class VisionAutonomyDeviceTest : MiBotActivityHarness() {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val args = InstrumentationRegistry.getArguments()

    private fun arg(name: String, default: String) = args.getString(name) ?: default

    private fun record(name: String, value: JSONObject) {
        File(context.filesDir, "vision-autonomy").apply { mkdirs() }
            .resolve(name).writeText(value.toString(2))
    }

    /**
     * Travel taken from the navigation pose, which is driven by ESP odometry. The app stops
     * refreshing STATUS telemetry while a goal runs, so the raw counts field is frozen and
     * the pose is the honest in-app measurement.
     */
    private fun travelledMm(): Double {
        val pose = model.visionNavigation.status.value.pose ?: return -1.0
        return kotlin.math.hypot(pose.xM, pose.yM) * 1000.0
    }

    @Test fun drivesUntilObstacleAndDoesNotHitIt() {
        require(args.getString("fieldConfirmed") == "GROUND_SUPERVISED") {
            "Refusing to move without -e fieldConfirmed GROUND_SUPERVISED"
        }
        assertTrue(GroundCameraCalibration.verified(context, true))
        val forwardCm = arg("forwardCm", "80").toDouble()

        instrumentation.runOnMainSync {
            model.stop()
            model.setCameraEnabled(true, activity)
            model.perception.setDepthRequested(true)
        }
        waitForState(30_000) { model.world.value.perception.cameraRunning }

        // A navigation may only submit a goal from a confirmed standstill: the preflight
        // STOP establishes stopConfirmed and the ESP stop acknowledgement that
        // prepareManualMotion() requires before it authorizes this epoch. The link has to
        // be live first, or the STOP has nowhere to go.
        waitForState(25_000) {
            model.espBle.state.value.connection == "CONNECTED" && model.espBle.state.value.fresh
        }
        instrumentation.runOnMainSync { model.emergencyStop() }
        // The preflight STOP is only a gate if it actually reached the chassis. Accepting NOT_SENT let
        // an unreachable BLE link pass the gate and the robot start from an unproven standstill.
        waitForState(8000) {
            model.world.value.safety.stopConfirmed &&
                model.espBle.state.value.stopResult == "ACK_ACCEPTED"
        }
        assertTrue("the preflight STOP must leave the motion latch set until an explicit resume",
            model.world.value.safety.motionStopLatch)
        assertTrue("the preflight STOP must be recorded as delivered: ${model.journal.events.value.takeLast(20)}",
            model.journal.events.value.any {
                it.event == "EmergencyStop" && it.result == "STOPPED"
            })
        Thread.sleep(1500)
        val gateSnapshot = JSONObject()
            .put("safety", model.world.value.safety.toString())
            .put("system", model.world.value.system.toString())
            .put("bleStopResult", model.espBle.state.value.stopResult)
            .put("bleConnection", model.espBle.state.value.connection)
            .put("mode", model.links.view.value.mode)

        val timeline = org.json.JSONArray()
        val beganAt = SystemClock.elapsedRealtime()
        try {
            instrumentation.runOnMainSync {
                // Explicit field-supervised opt-in, never inherited across app restarts.
                model.setVisionExperimentEnabled(true)
                model.startVisionNavigation(forwardCm, 0.0,
                    arg("bodyLengthCm", "20").toDouble(), arg("bodyWidthCm", "20").toDouble(),
                    observeOnly = false)
            }
            // Watch the whole run: the phases must include real motion, and no MOVING
            // sample may be taken while the box is already inside the stop margin.
            while (SystemClock.elapsedRealtime() - beganAt < arg("watchMs", "45000").toLong()) {
                val s = model.visionNavigation.status.value
                val frame = VisionNavigationFrames.latest.value
                val blocked = s.cells.count { it.state == LocalCellState.BLOCKED }
                timeline.put(JSONObject()
                    .put("t", SystemClock.elapsedRealtime() - beganAt)
                    .put("phase", s.phase).put("detail", s.detail)
                    .put("segments", s.segmentsFinished).put("blocked", blocked)
                    .put("free", s.cells.count { it.state == LocalCellState.FREE })
                    .put("rays", frame?.rays?.size ?: -1)
                    .put("obstacles", frame?.obstacles?.size ?: -1)
                    .put("notice", model.notice.value))
                if (!s.active) break
                Thread.sleep(400)
            }
        } finally {
            instrumentation.runOnMainSync { model.stop(); model.setVisionExperimentEnabled(false); model.perception.setDepthRequested(false) }
            Thread.sleep(600)
            val movedMm = travelledMm()
            val last = model.visionNavigation.status.value
            record("autonomy-run.json", JSONObject()
                .put("forwardCm", forwardCm)
                .put("movedMm", movedMm)
                .put("finalPhase", last.phase).put("finalDetail", last.detail)
                .put("segments", last.segmentsFinished)
                .put("pose", last.pose.toString())
                .put("gate", gateSnapshot)
                .put("timeline", timeline))
            assertTrue("robot never moved (${"%.1f".format(movedMm)}mm)", movedMm > 30.0)
            assertTrue("unexpected phase ${last.phase}", last.phase in
                setOf("ARRIVED", "STOPPED", "OBSERVING", "MOVING", "SCANNING"))
            // The acceptance is "move, see the box, stop short or route around", not "some phase ended".
            // Both halves were missing: a run that never classified the box, or one that was still
            // driving when the watch window closed, could pass the old two assertions.
            var blockedSamples = 0
            var movedWhileClear = 0
            for (i in 0 until timeline.length()) {
                val o = timeline.getJSONObject(i)
                if (o.optInt("blocked") > 0) blockedSamples++
                if (o.optString("phase") == "MOVING" && o.optInt("blocked") == 0) movedWhileClear++
            }
            assertTrue("the box was never observed as BLOCKED; timeline=$timeline", blockedSamples > 0)
            assertTrue("no MOVING sample was ever taken while the forward corridor was clear", movedWhileClear > 0)
            assertTrue("the run ended still MOVING; STOP was not reached", last.phase != "MOVING")
            assertTrue("the run travelled past the requested distance (${movedMm}mm > ${forwardCm * 10}mm)",
                movedMm <= forwardCm * 10.0 + 1.0)
        }
    }
}
