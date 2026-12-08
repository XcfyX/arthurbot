package dev.mibot.runtime.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import dev.mibot.core.link.EspFiniteGoal
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** All coordinates originate in ESP relative odometry (X forward, Y left), in mm. */
internal data class V1TrailPoint(
    val seq: Long,
    val xMm: Double,
    val yMm: Double,
    val headingDeg: Double?,
    val atMs: Long?,
    val automatic: Boolean,
    val breakBefore: Boolean,
)

internal data class V1TrailPose(val xMm: Double, val yMm: Double, val headingDeg: Double?)

internal data class V1PlotPoint(val xCm: Double, val forwardCm: Double)

/** Same finite-goal geometry as the Windows IdealTaskPath view, not an ESP position estimate. */
internal fun v1ExpectedTaskPath(steps: List<EspFiniteGoal.Step>): List<V1PlotPoint> {
    var x = 0.0
    var forward = 0.0
    var yaw = 0.0
    val points = mutableListOf(V1PlotPoint(0.0, 0.0))
    for (step in steps) when (step) {
        is EspFiniteGoal.Step.Move -> {
            val lengthCm = step.millimetres / 10.0
            x -= sin(yaw) * lengthCm
            forward += cos(yaw) * lengthCm
            points += V1PlotPoint(x, forward)
        }
        is EspFiniteGoal.Step.Turn -> {
            yaw += step.degrees * PI / 180.0
            points += V1PlotPoint(x, forward)
        }
        is EspFiniteGoal.Step.Arc -> {
            val total = step.degrees * PI / 180.0
            val count = (abs(step.degrees) / 6).coerceIn(2, 72)
            val stride = abs(total) * step.radiusMm / (count * 10.0) * if (step.pwm < 0) -1.0 else 1.0
            val delta = total / count
            repeat(count) {
                val heading = yaw + delta / 2
                x -= sin(heading) * stride
                forward += cos(heading) * stride
                yaw += delta
                points += V1PlotPoint(x, forward)
            }
        }
    }
    return points
}

internal fun v1PredictManualTail(
    samples: List<V1TrailPoint>, yawRateDps: Double?, seconds: Double = 2.0,
): List<V1PlotPoint> {
    val a = samples.getOrNull(samples.lastIndex - 1) ?: return emptyList()
    val b = samples.lastOrNull() ?: return emptyList()
    if (b.breakBefore || a.atMs == null || b.atMs == null || b.headingDeg == null ||
        yawRateDps == null || !yawRateDps.isFinite() || abs(yawRateDps) > 360) return emptyList()
    val dt = (b.atMs - a.atMs) / 1000.0
    if (dt !in 0.10..2.0) return emptyList()
    val angle = b.headingDeg * PI / 180.0
    val dx = -(b.yMm - a.yMm) / 10.0
    val dy = (b.xMm - a.xMm) / 10.0
    val speed = (-dx * sin(angle) + dy * cos(angle)) / dt
    if (!speed.isFinite() || abs(speed) > 150.0) return emptyList()
    val tick = seconds / 8
    var x = -b.yMm / 10
    var y = b.xMm / 10
    var heading = angle
    val output = mutableListOf(V1PlotPoint(x, y))
    repeat(8) {
        heading += yawRateDps * PI / 180.0 * tick * .5
        x -= sin(heading) * speed * tick
        y += cos(heading) * speed * tick
        heading += yawRateDps * PI / 180.0 * tick * .5
        output += V1PlotPoint(x, y)
    }
    return output
}

private val trailManual = Color(0xFF388DC1)
private val trailAuto = Color(0xFF37A38B)
private val trailPlan = Color(0xFF9879CF)
private val trailPrediction = Color(0xFFE19B51)

/** One renderer shared by Mi9 and the standalone Android remote; no client-side odometry. */
@Composable
internal fun V1TrajectoryPlot(
    trail: List<V1TrailPoint>,
    currentPose: V1TrailPose?,
    plannedSteps: List<EspFiniteGoal.Step>,
    goalActive: Boolean,
    manualOutputActive: Boolean,
    yawRateDps: Double?,
    sourceLabel: String,
    originId: Long?,
    stale: Boolean,
    modifier: Modifier = Modifier,
) {
    val current = currentPose ?: trail.lastOrNull()?.let {
        V1TrailPose(it.xMm, it.yMm, it.headingDeg)
    }
    var plannedAnchor by remember(originId) { mutableStateOf<V1TrailPose?>(null) }
    LaunchedEffect(goalActive, originId) {
        if (!goalActive) plannedAnchor = null
        else if (plannedAnchor == null) plannedAnchor = current
    }
    val anchor = if (goalActive) plannedAnchor ?: current else current
    val expected = if (anchor != null && anchor.headingDeg != null && plannedSteps.isNotEmpty()) {
        val theta = anchor.headingDeg * PI / 180.0
        val x0 = -anchor.yMm / 10.0
        val y0 = anchor.xMm / 10.0
        v1ExpectedTaskPath(plannedSteps).map {
            V1PlotPoint(x0 + it.xCm * cos(theta) - it.forwardCm * sin(theta),
                y0 + it.xCm * sin(theta) + it.forwardCm * cos(theta))
        }
    } else emptyList()
    val prediction = if (!goalActive && manualOutputActive && !stale)
        v1PredictManualTail(trail, yawRateDps) else emptyList()
    val selected = trail.takeLast(1024)
    Column(modifier.background(Color(0xFFF5F9FB), RoundedCornerShape(10.dp)).padding(9.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(sourceLabel + " · 车居中", color = Color(0xFF718B99),
                style = MaterialTheme.typography.labelSmall)
            Text("${selected.size} 点" + if (stale) " · 数据过期" else "",
                color = Color(0xFF718B99), style = MaterialTheme.typography.labelSmall)
        }
        Box(Modifier.fillMaxWidth().weight(1f)) {
            Canvas(Modifier.fillMaxSize()) {
                val originX = -(current?.yMm ?: 0.0) / 10
                val originY = (current?.xMm ?: 0.0) / 10
                val all = selected.map { V1PlotPoint(-it.yMm / 10, it.xMm / 10) } +
                    expected + prediction + V1PlotPoint(originX, originY)
                val maxRange = (all.maxOfOrNull {
                    max(abs(it.xCm - originX), abs(it.forwardCm - originY))
                } ?: 35.0).coerceAtLeast(35.0)
                val scale = min(size.width, size.height) * .42f / maxRange.toFloat()
                fun map(x: Double, y: Double): Offset =
                    Offset(center.x + (x - originX).toFloat() * scale,
                        center.y - (y - originY).toFloat() * scale)
                for (i in -4..4) {
                    val x = center.x + size.width * .11f * i
                    val y = center.y + size.height * .11f * i
                    drawLine(Color(0xFFE4ECEF), Offset(x, 0f), Offset(x, size.height), 1f)
                    drawLine(Color(0xFFE4ECEF), Offset(0f, y), Offset(size.width, y), 1f)
                }
                for (i in 1 until expected.size) {
                    val a = expected[i - 1]; val b = expected[i]
                    drawLine(trailPlan, map(a.xCm, a.forwardCm), map(b.xCm, b.forwardCm),
                        strokeWidth = 2.7.dp.toPx(),
                        pathEffect = PathEffect.dashPathEffect(floatArrayOf(9f, 6f)))
                }
                for (i in 1 until selected.size) {
                    val a = selected[i - 1]; val b = selected[i]
                    // Honor firmware history gaps and never join disconnected sessions.
                    if (b.breakBefore || a.atMs == null || b.atMs == null ||
                        b.atMs - a.atMs !in 0..2500L || b.seq <= a.seq) continue
                    drawLine(if (b.automatic) trailAuto else trailManual,
                        map(-a.yMm / 10, a.xMm / 10), map(-b.yMm / 10, b.xMm / 10),
                        strokeWidth = 3.2.dp.toPx())
                }
                for (i in 1 until prediction.size) {
                    val a = prediction[i - 1]; val b = prediction[i]
                    drawLine(trailPrediction, map(a.xCm, a.forwardCm), map(b.xCm, b.forwardCm),
                        strokeWidth = 2.4.dp.toPx(),
                        pathEffect = PathEffect.dashPathEffect(floatArrayOf(4f, 5f)))
                }
                if (current != null) {
                    val h = (current.headingDeg ?: 0.0) * PI / 180.0
                    val nose = Offset(center.x - (sin(h) * 14).toFloat(),
                        center.y - (cos(h) * 14).toFloat())
                    val rear = Offset(center.x + (sin(h) * 10).toFloat(),
                        center.y + (cos(h) * 10).toFloat())
                    val side = Offset((cos(h) * 7).toFloat(), (-sin(h) * 7).toFloat())
                    val car = Path().apply {
                        moveTo(nose.x, nose.y)
                        lineTo(rear.x + side.x, rear.y + side.y)
                        lineTo(rear.x - side.x, rear.y - side.y)
                        close()
                    }
                    drawPath(car, trailManual)
                    drawPath(car, Color.White, style = Stroke(1.4.dp.toPx()))
                }
            }
            if (selected.isEmpty() && expected.isEmpty()) {
                Text(if (stale) "ESP 数据暂不可用" else "等待 ESP 轨迹数据",
                    color = Color(0xFF718B99), style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier.align(androidx.compose.ui.Alignment.Center))
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(9.dp)) {
            if (selected.isNotEmpty()) {
                Text("● 手动", color = trailManual, style = MaterialTheme.typography.labelSmall)
                Text("● 自动", color = trailAuto, style = MaterialTheme.typography.labelSmall)
            }
            if (expected.isNotEmpty()) Text("┄ 规划", color = trailPlan,
                style = MaterialTheme.typography.labelSmall)
            if (prediction.size > 1) Text("┄ 预测", color = trailPrediction,
                style = MaterialTheme.typography.labelSmall)
        }
        Text(if (current != null)
            "X ${current.xMm.toInt()} / Y ${current.yMm.toInt()} mm · 航向 ${current.headingDeg?.toInt()?.toString() ?: "—"}°"
            else "当前位姿未知",
            color = Color(0xFF718B99), style = MaterialTheme.typography.labelSmall)
        Text("ESP 相对里程估计 · 非 GPS / 地图", color = Color(0xFF718B99),
            style = MaterialTheme.typography.labelSmall)
    }
}

/**
 * The remote receives bounded snapshots of ESP history from Mi9. Cache only points
 * actually reported by ESP, keyed by seq; never reconstruct a missing section.
 */
internal class V1RemoteTrailCache {
    private var boot: String? = null
    private var origin: Long? = null
    private val recorded = linkedMapOf<Long, V1TrailPoint>()

    fun snapshot(): List<V1TrailPoint> = recorded.values.toList()

    fun ingest(detail: org.json.JSONObject?): List<V1TrailPoint> {
        if (detail == null || detail.optBoolean("stale", true)) return snapshot()
        val currentBoot = detail.optString("boot").takeIf { it.isNotBlank() } ?: return snapshot()
        val currentOrigin = if (detail.isNull("originId")) null else detail.optLong("originId")
        if (currentBoot != boot || currentOrigin != origin) {
            recorded.clear()
            boot = currentBoot
            origin = currentOrigin
        }
        val array = detail.optJSONArray("trajectory") ?: return snapshot()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            if (!obj.has("seq") || !obj.has("xMm") || !obj.has("yMm")) continue
            val seq = obj.optLong("seq")
            val x = obj.optDouble("xMm", Double.NaN).takeIf { it.isFinite() } ?: continue
            val y = obj.optDouble("yMm", Double.NaN).takeIf { it.isFinite() } ?: continue
            if (recorded.containsKey(seq)) continue
            val last = recorded.entries.lastOrNull()
            if (last != null && seq <= last.key) continue
            val gap = obj.optBoolean("breakBefore", false) ||
                (last != null && seq > last.key + 1)
            val heading = obj.optDouble("headingDeg", Double.NaN).takeIf { it.isFinite() }
            val at = obj.optLong("at", 0L).takeIf { it > 0 }
            recorded[seq] = V1TrailPoint(seq, x, y, heading, at,
                obj.optBoolean("auto", false), gap)
            while (recorded.size > 1024) recorded.remove(recorded.keys.first())
        }
        return snapshot()
    }
}
