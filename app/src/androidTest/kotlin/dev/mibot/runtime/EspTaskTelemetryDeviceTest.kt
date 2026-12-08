package dev.mibot.runtime

import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import dev.mibot.runtime.esp.EspControlMode
import dev.mibot.runtime.esp.StopCallerTag
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Test
import java.io.File

/** One bounded 100 mm wheels-lifted task, with real ESP samples through completion. */
class EspTaskTelemetryDeviceTest {
    @Test fun bleTaskKeepsRealOdometryAndReportsCompletion() = runBlocking<Unit> {
        val i = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        check(args.getString("wheelsLifted") == "true")
        val boot = requireNotNull(args.getString("expectedBoot")).toLong()
        val runtime = EspDeviceTestRuntime()
        val model = runtime.open()
        val ble = model.espBle
        val out = File(i.targetContext.filesDir, "ble-task-telemetry.jsonl")
        fun record(o: JSONObject) { out.appendText(o.put("androidAtMs", SystemClock.elapsedRealtime()).toString()+"\n") }
        try {
            out.writeText("")
            withContext(Dispatchers.Main) {
                model.links.setControlMode(EspControlMode.BLE_ONLY)
                check(ble.restoreAuthorizedConnection())
            }
            val connectEnd = SystemClock.elapsedRealtime()+45_000
            while (ble.state.value.connection != "CONNECTED" && SystemClock.elapsedRealtime() < connectEnd) delay(50)
            val state = requireNotNull(ble.state.value.telemetry)
            check(state.boot == boot && !state.armed && !state.fault && state.pwm.all { it == 0 })
            check(withContext(Dispatchers.Main) { ble.readFiniteGoal() }?.optBoolean("active") == false)
            val id = (SystemClock.elapsedRealtime()%900_000_000L+1_000_000_000L).toInt()
            val submission = withContext(Dispatchers.Main) { model.links.submitFiniteGoal("TASK $id 1 M100/60", boot) }
            record(JSONObject().put("type", "submission").put("result", submission.toString()).put("id", id))
            check(submission.accepted && submission.transport == "BLE")
            val end = SystemClock.elapsedRealtime()+10_000
            var nextTask = 0L
            var finished: JSONObject? = null
            val samples = mutableSetOf<Long>()
            while (SystemClock.elapsedRealtime() < end) {
                val began = SystemClock.elapsedRealtime()
                val sample = withContext(Dispatchers.Main) { model.links.readNavigationOdometry(5_000) }
                if (sample != null && sample.conservativeAgeMs <= 450) samples.add(sample.sampledAtMs)
                record(JSONObject().put("type", "odom").put("sample", sample?.raw ?: JSONObject.NULL)
                    .put("latencyMs", SystemClock.elapsedRealtime()-began).put("conservativeAgeMs", sample?.conservativeAgeMs))
                if (began >= nextTask) {
                    val task = withContext(Dispatchers.Main) { ble.readFiniteGoalById(id) }
                    record(JSONObject().put("type", "task").put("raw", task ?: JSONObject.NULL))
                    nextTask = began+500
                    if (task?.optString("state") == "FINISHED") { finished = task; break }
                }
                delay(maxOf(1,200-(SystemClock.elapsedRealtime()-began)))
            }
            record(JSONObject().put("type", "summary").put("freshUniqueSamples", samples.size).put("completion", finished))
            check(finished?.optLong("boot") == boot && finished.optBoolean("found") && finished.optInt("id") == id)
            check(samples.size >= 2) { "INSUFFICIENT_REAL_ODOMETRY_DURING_TASK" }
        } finally {
            withContext(Dispatchers.Main) { ble.stop(StopCallerTag.USER_STOP_BTN) }
            delay(500)
            runtime.close()
        }
    }
}
