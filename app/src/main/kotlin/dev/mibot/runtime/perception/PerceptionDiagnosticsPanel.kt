package dev.mibot.runtime.perception

import android.os.SystemClock
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.sp
import dev.mibot.core.perception.perceptionSnapshot
import dev.mibot.core.state.WorldState
import dev.mibot.core.vision.VisionSource
import dev.mibot.core.vision.visionFacts
import kotlinx.coroutines.delay

/** Only mounted inside the existing developer panel; never drawn over the production Face. */
@Composable fun PerceptionDiagnosticsPanel(world: WorldState,
    source: VisionSource = VisionSource.UNKNOWN) {
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(Unit) { while (true) { now = SystemClock.elapsedRealtime(); delay(250) } }
    val s = world.perceptionSnapshot(now)
    // C1: show the current structured facts; unknown is never blanked out.
    val v = world.visionFacts(now, source)
    // C3: one line, read-time validated, source always named. The 2D detector cannot supply metres,
    // so this says so instead of borrowing the detector's confidence as if it were a range.
    val clearance = dev.mibot.core.perception.ForwardGate.describe(world.perception.forwardClearance, now)
    Text("Camera ${s.camera.health}/${s.camera.validity} frameAt=${s.camera.timestampMs} expires=${s.camera.validUntilMs} rotation=${s.camera.rotationDegrees} front=${s.camera.frontCamera}\n" +
        "Person box=${s.primaryPerson?.boundingBox} confidence=${s.primaryPerson?.confidence}\nTarget=${s.attentionTarget}\n" +
        "Facts ${v.source} known=${v.known} count=${v.facts?.size ?: "null"} reason=${v.unknownReason ?: "null"}\n" +
        "  " + (v.facts?.joinToString { "${it.label}@%.2f(%dms)".format(it.confidence, it.ageMs) } ?: "null (not 'nothing there')") + "\n" +
        "Risk (unmirrored camera, head unknown): " + s.visualRisk.zones.joinToString { "${it.direction}=${it.riskScore?.let { score -> "%.2f".format(score) } ?: "?"}/${it.state}" } +
        "\n$clearance" +
        "\nLatency mean=${s.diagnostics.meanLatencyMs} p95=${s.diagnostics.p95LatencyMs}ms (last256 samples)",
        fontSize = 12.sp, modifier = Modifier.testTag("perception-snapshot"))
}
