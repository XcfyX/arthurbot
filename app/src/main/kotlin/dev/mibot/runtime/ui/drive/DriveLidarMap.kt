package dev.mibot.runtime.ui.drive

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import dev.mibot.core.navigation.mapping.MapLandmark
import dev.mibot.core.navigation.mapping.Pose2D
import dev.mibot.runtime.navigation.CellIndex
import dev.mibot.runtime.navigation.ExplorePhase
import dev.mibot.runtime.navigation.ExploreStatus
import dev.mibot.runtime.navigation.LidarMapFrame
import dev.mibot.runtime.navigation.LidarMapStatus
import dev.mibot.runtime.navigation.LidarPointCloud
import dev.mibot.runtime.navigation.LidarScan
import dev.mibot.runtime.navigation.MapRenderModel
import dev.mibot.runtime.navigation.NavSnapshot
import dev.mibot.runtime.navigation.OdomPose
import dev.mibot.runtime.navigation.RenderPoint
import dev.mibot.runtime.navigation.authorityText
import dev.mibot.runtime.navigation.describe
import dev.mibot.runtime.ui.NavStatusLabels
import dev.mibot.runtime.ui.design.MiBotRadius
import dev.mibot.runtime.ui.design.MiBotTheme
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

private val MapCanvasBg = Color(0xFF0C1620)
private val MapPathColor = Color(0xFF57E2C1)
private val MapPoseColor = Color(0xFFFFC83D)
private val MapGoalColor = Color(0xFFFF6B8B)
private val MapPickedColor = Color(0xFF7FB2FF)
private val LidarUnknownColor = Color(0xFF0A1016)
private val LidarFreeColor = Color(0xFFB9C6CE)
private val LidarBlockedColor = Color(0xFF8E1B2B)
private val LidarPointColor = Color(0xFF6FE3FF)

/**
 * FM1828 实时激光栅格画布（唯一建图与规划依据）：
 * 单指拖动平移、双指 1x–12x 缩放、轻点选格同步至右侧规划表单。
 */
@Composable
fun DriveLidarMapCanvas(
    frame: LidarMapFrame,
    pose: OdomPose?,
    scan: LidarScan?,
    pickedCell: CellIndex?,
    onPickCell: (CellIndex) -> Unit,
    modifier: Modifier = Modifier,
    trail: List<Pose2D> = emptyList(),
    landmarks: List<MapLandmark> = emptyList(),
    visualObstacles: List<dev.mibot.core.personality.ProjectedVisualObstacle> = emptyList(),
    fusedDistanceM: Double = 0.0,
    fusedLinearMps: Double = 0.0,
) {
    val image = remember(frame.boot, frame.rev) { frame.toBitmap() }
    var zoom by remember { mutableFloatStateOf(1f) }
    var pan by remember { mutableStateOf(Offset.Zero) }

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(MiBotRadius.sm))
            .background(MapCanvasBg)
            .testTag("drive-lidar-canvas"),
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(frame.width, frame.height) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        var moved = false
                        while (true) {
                            val event = awaitPointerEvent()
                            val pressed = event.changes.filter { it.pressed }
                            if (pressed.isEmpty()) break
                            if (pressed.size >= 2) {
                                val zoomChange = event.calculateZoom()
                                val panChange = event.calculatePan()
                                if (zoomChange != 1f || panChange != Offset.Zero) moved = true
                                if (zoomChange != 1f) zoom = (zoom * zoomChange).coerceIn(1f, 12f)
                                if (panChange != Offset.Zero) pan += panChange
                                pressed.forEach { it.consume() }
                            } else {
                                val change = pressed.first()
                                val delta = change.positionChange()
                                if (!moved && delta.getDistance() > 8f) moved = true
                                if (moved && delta != Offset.Zero) {
                                    pan += delta
                                    change.consume()
                                }
                            }
                        }
                        val fit = min(size.width.toFloat() / frame.width, size.height.toFloat() / frame.height)
                        val dstW = frame.width * fit * zoom
                        val dstH = frame.height * fit * zoom
                        val maxX = max(0f, (dstW - size.width) / 2f)
                        val maxY = max(0f, (dstH - size.height) / 2f)
                        pan = Offset(pan.x.coerceIn(-maxX, maxX), pan.y.coerceIn(-maxY, maxY))
                        if (!moved) {
                            val left = size.width / 2f + pan.x - dstW / 2f
                            val top = size.height / 2f + pan.y - dstH / 2f
                            val nx = (down.position.x - left) / dstW
                            val ny = (down.position.y - top) / dstH
                            if (nx in 0f..1f && ny in 0f..1f) {
                                val col = (nx * frame.width).toInt().coerceIn(0, frame.width - 1)
                                val rowFromTop = (ny * frame.height).toInt().coerceIn(0, frame.height - 1)
                                onPickCell(CellIndex(col, frame.height - 1 - rowFromTop))
                            }
                        }
                    }
                },
        ) {
            val w = size.width
            val h = size.height
            val fit = min(w / frame.width, h / frame.height)
            val cell = fit * zoom
            val dstW = frame.width * cell
            val dstH = frame.height * cell
            val maxX = max(0f, (dstW - w) / 2f)
            val maxY = max(0f, (dstH - h) / 2f)
            val left = w / 2f + pan.x.coerceIn(-maxX, maxX) - dstW / 2f
            val top = h / 2f + pan.y.coerceIn(-maxY, maxY) - dstH / 2f

            drawImage(
                image = image,
                srcOffset = IntOffset.Zero,
                srcSize = IntSize(image.width, image.height),
                dstOffset = IntOffset(left.roundToInt(), top.roundToInt()),
                dstSize = IntSize(
                    dstW.roundToInt().coerceAtLeast(1),
                    dstH.roundToInt().coerceAtLeast(1),
                ),
                filterQuality = FilterQuality.None,
            )

            // 每 10 格（约 1m）绘辅助网格
            if (cell >= 4f) {
                val gridColor = Color(0x22FFFFFF)
                var c = 0
                while (c <= frame.width) {
                    drawLine(gridColor, Offset(left + c * cell, top), Offset(left + c * cell, top + dstH), 1f)
                    c += 10
                }
                var r = 0
                while (r <= frame.height) {
                    drawLine(gridColor, Offset(left, top + r * cell), Offset(left + dstW, top + r * cell), 1f)
                    r += 10
                }
            }

            // 当前一圈激光点云
            if (scan != null && frame.mount != null) {
                val dots = LidarPointCloud.project(frame, frame.mount, pose, scan)
                for (dot in dots) {
                    drawCircle(
                        color = LidarPointColor,
                        radius = 2.5f,
                        center = Offset(left + dot.x * dstW, top + (1f - dot.y) * dstH),
                    )
                }
            }

            fun cellCenter(col: Int, row: Int) = Offset(
                left + (col + 0.5f) * cell,
                top + (frame.height - 1 - row + 0.5f) * cell,
            )

            // 雷达融合轨迹线（合并轨迹功能）
            if (trail.size >= 2) {
                val trailPath = Path()
                var started = false
                for (pt in trail) {
                    val at = frame.cellOfPose(pt.xM * 1000.0, pt.yM * 1000.0) ?: continue
                    val o = cellCenter(at.col, at.row)
                    if (!started) {
                        trailPath.moveTo(o.x, o.y)
                        started = true
                    } else {
                        trailPath.lineTo(o.x, o.y)
                    }
                }
                if (started) {
                    drawPath(trailPath, MapPathColor, style = Stroke(width = 2.5f))
                }
            }

            // 视觉低矮障碍物投影（激光雷达平面以下的临时避障圈）
            for (obs in visualObstacles) {
                val at = frame.cellOfPose(obs.worldXM * 1000.0, obs.worldYM * 1000.0) ?: continue
                val o = cellCenter(at.col, at.row)
                val haloRadiusPx = max(6f, ((obs.radiusM * 1000.0 / frame.resolutionMm).toFloat() * cell))
                drawCircle(Color(0x44FF6B35), radius = haloRadiusPx, center = o)
                drawCircle(Color(0xCCFF6B35), radius = haloRadiusPx, center = o, style = Stroke(1.5f))
                drawCircle(Color(0xFFFF6B35), radius = max(3f, cell * 0.3f), center = o)
            }

            // 已记录的物品位置点标记
            for (lm in landmarks) {
                val at = frame.cellOfPose(lm.xM * 1000.0, lm.yM * 1000.0) ?: continue
                val o = cellCenter(at.col, at.row)
                drawCircle(Color(0xFFFF9F43), radius = max(5.5f, cell * 0.55f), center = o)
                drawCircle(Color.White, radius = max(5.5f, cell * 0.55f), center = o, style = Stroke(1.5f))
            }

            pickedCell?.takeIf { it.col in 0 until frame.width && it.row in 0 until frame.height }?.let { p ->
                val o = cellCenter(p.col, p.row)
                drawCircle(MapPickedColor, radius = max(6f, cell * 0.8f), center = o, style = Stroke(2f))
            }

            pose?.let { p ->
                frame.cellOfPose(p.xMm, p.yMm)?.let { at ->
                    val o = cellCenter(at.col, at.row)
                    val rad = Math.toRadians(frame.headingInMapDeg(p.headingDeg))
                    val dx = cos(rad).toFloat()
                    val dy = -sin(rad).toFloat()
                    val r = max(7f, min(cell * 1.6f, 26f))
                    val tip = Offset(o.x + dx * r * 1.5f, o.y + dy * r * 1.5f)
                    val backL = Offset(o.x - dx * r * 0.8f - dy * r * 0.8f, o.y - dy * r * 0.8f + dx * r * 0.8f)
                    val backR = Offset(o.x - dx * r * 0.8f + dy * r * 0.8f, o.y - dy * r * 0.8f - dx * r * 0.8f)
                    val arrow = Path().apply {
                        moveTo(tip.x, tip.y)
                        lineTo(backL.x, backL.y)
                        lineTo(backR.x, backR.y)
                        close()
                    }
                    drawPath(arrow, MapPoseColor)
                    drawPath(arrow, LidarUnknownColor, style = Stroke(1.5f))
                }
            }
        }

        // 左上角雷达融合里程与速度 HUD
        if (fusedDistanceM > 0.0 || trail.isNotEmpty() || landmarks.isNotEmpty() || visualObstacles.isNotEmpty()) {
            Surface(
                color = Color(0xCC16242E),
                shape = RoundedCornerShape(MiBotRadius.sm),
                modifier = Modifier.align(Alignment.TopStart).padding(6.dp),
            ) {
                val obsSuffix = if (visualObstacles.isNotEmpty()) " · 低障 ${visualObstacles.size}" else ""
                Text(
                    text = "轨迹 ${"%.2f".format(fusedDistanceM)}m · ${"%.2f".format(fusedLinearMps)}m/s · 点位 ${landmarks.size}$obsSuffix",
                    color = Color(0xFFBDEBE0),
                    style = MiBotTheme.typography.caption,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                )
            }
        }

        // 左下角缩放控件（避免遮挡全屏态右下 STOP）
        Row(
            modifier = Modifier.align(Alignment.BottomStart).padding(6.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            listOf(
                "＋" to { zoom = (zoom * 1.5f).coerceIn(1f, 12f) },
                "－" to { zoom = (zoom / 1.5f).coerceIn(1f, 12f) },
                "复位" to {
                    zoom = 1f
                    pan = Offset.Zero
                },
            ).forEach { (label, action) ->
                Surface(color = Color(0xCC16242E), shape = RoundedCornerShape(MiBotRadius.sm)) {
                    TextButton(
                        onClick = action,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                    ) {
                        Text(label, color = Color(0xFFBDEBE0), style = MiBotTheme.typography.caption)
                    }
                }
            }
        }
    }
}

/**
 * 持久导航地图画布（无实时激光帧时的回退底图）：展示路线建议、目标、位姿与选点。
 */
@Composable
fun DriveNavMapCanvas(
    mapModel: MapRenderModel,
    snapshot: NavSnapshot?,
    picked: RenderPoint?,
    onPick: (RenderPoint) -> Unit,
    modifier: Modifier = Modifier,
) {
    val image = remember(mapModel) { mapModel.toBitmap() }
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(MiBotRadius.sm))
            .background(MapCanvasBg)
            .testTag("drive-nav-canvas"),
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(mapModel) {
                    detectTapGestures { offset ->
                        val w = size.width.toFloat()
                        val h = size.height.toFloat()
                        if (w > 0f && h > 0f) {
                            onPick(RenderPoint((offset.x / w).coerceIn(0f, 1f), (1f - offset.y / h).coerceIn(0f, 1f)))
                        }
                    }
                },
        ) {
            val w = size.width
            val h = size.height
            drawImage(
                image = image,
                srcOffset = IntOffset.Zero,
                srcSize = IntSize(image.width, image.height),
                dstOffset = IntOffset.Zero,
                dstSize = IntSize(w.toInt().coerceAtLeast(1), h.toInt().coerceAtLeast(1)),
                filterQuality = FilterQuality.None,
            )
            fun screen(p: RenderPoint) = Offset(p.x * w, (1f - p.y) * h)

            val route = snapshot?.path
            if (route != null && route.size >= 2) {
                val step = max(1, route.size / 1000)
                val path = Path()
                var first = true
                var lastIndex = -1
                var i = 0
                while (i < route.size) {
                    mapModel.renderOf(route[i].x, route[i].y)?.let { p ->
                        val o = screen(p)
                        if (first) {
                            path.moveTo(o.x, o.y)
                            first = false
                        } else {
                            path.lineTo(o.x, o.y)
                        }
                        lastIndex = i
                    }
                    i += step
                }
                if (lastIndex != route.lastIndex) {
                    mapModel.renderOf(route.last().x, route.last().y)?.let { p ->
                        val o = screen(p)
                        path.lineTo(o.x, o.y)
                    }
                }
                drawPath(path, MapPathColor, style = Stroke(width = 2.5f))
            }

            snapshot?.goal?.let { g ->
                mapModel.renderOf(g.x, g.y)?.let { p ->
                    drawCircle(MapGoalColor, radius = 7f, center = screen(p), style = Stroke(2.5f))
                }
            }

            snapshot?.pose?.takeIf { it.finite }?.let { pose ->
                mapModel.renderOf(pose.x, pose.y)?.let { p ->
                    val o = screen(p)
                    val r = 10f
                    drawCircle(MapPoseColor, radius = r, center = o, style = Stroke(2.5f))
                    val dx = cos(pose.yaw).toFloat() * r * 1.6f
                    val dy = -sin(pose.yaw).toFloat() * r * 1.6f
                    drawLine(MapPoseColor, start = o, end = Offset(o.x + dx, o.y + dy), strokeWidth = 3f)
                }
            }

            picked?.let { p ->
                val o = screen(p)
                drawCircle(MapPickedColor, radius = 9f, center = o, style = Stroke(2f))
                drawLine(MapPickedColor, Offset(o.x - 12f, o.y), Offset(o.x + 12f, o.y), 1.5f)
                drawLine(MapPickedColor, Offset(o.x, o.y - 12f), Offset(o.x, o.y + 12f), 1.5f)
            }
        }
    }
}

private fun LidarMapFrame.toBitmap(): ImageBitmap {
    val pixels = IntArray(totalCells)
    for (row in 0 until height) {
        val src = row * width
        val dstRow = (height - 1 - row) * width
        for (col in 0 until width) {
            pixels[dstRow + col] = when (cells[src + col]) {
                '1' -> LidarFreeColor.toArgb()
                '2' -> LidarBlockedColor.toArgb()
                else -> LidarUnknownColor.toArgb()
            }
        }
    }
    return Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888).asImageBitmap()
}

private fun MapRenderModel.toBitmap(): ImageBitmap {
    val flipped = IntArray(argb.size)
    for (row in 0 until pixelHeight) {
        System.arraycopy(argb, row * pixelWidth, flipped, (pixelHeight - 1 - row) * pixelWidth, pixelWidth)
    }
    return Bitmap.createBitmap(flipped, pixelWidth, pixelHeight, Bitmap.Config.ARGB_8888).asImageBitmap()
}

internal fun formatLiveMapStatus(connected: Boolean, status: LidarMapStatus?): String = when {
    !connected -> "未连接 ESP：实时激光地图不可用"
    status == null -> "正在读取实时激光地图…"
    else -> status.describe()
}

internal fun isLidarFailureStatus(status: LidarMapStatus?): Boolean = when (status) {
    is LidarMapStatus.NotServed,
    is LidarMapStatus.Unavailable,
    is LidarMapStatus.Invalid,
    is LidarMapStatus.Transport,
    is LidarMapStatus.HttpError,
    -> true
    else -> false
}

internal fun formatLidarInfo(frame: LidarMapFrame, pose: OdomPose?): String {
    val parts = mutableListOf(
        "rev ${frame.rev}",
        "${frame.width}×${frame.height}",
        "%.0f mm/格".format(frame.resolutionMm),
        "空闲 ${frame.freeCells} · 障碍 ${frame.blockedCells}",
    )
    if (!frame.configured || frame.recovered) parts += "flash 恢复图"
    frame.ageMs?.let { parts += "扫描 ${it}ms 前" }
    if (frame.frameRotationDeg != 0.0) parts += "旋转 %.0f°".format(frame.frameRotationDeg)
    val cell = pose?.let { frame.cellOfPose(it.xMm, it.yMm) }
    parts += when {
        pose == null -> "无位姿（/api/odom 不可用）"
        cell == null -> "位姿超出地图范围"
        else -> "位姿格 (${cell.col}, ${cell.row})"
    }
    return parts.joinToString(" · ")
}

internal fun formatNavSummary(snap: NavSnapshot?): String {
    if (snap == null) return "尚无导航快照：连接 ESP 后自动轮询 /api/nav/state。"
    val parts = mutableListOf("状态 ${NavStatusLabels.label(snap.status)}", "恢复 ${snap.recovery}")
    snap.pose?.let { parts += "位姿 (%.2f, %.2f) %.0f°".format(it.x, it.y, Math.toDegrees(it.yaw)) }
    snap.map?.let {
        parts += "地图 ${it.width}×${it.height} @ ${it.resolutionM}m · 修订 ${it.revision} · 已观测 %.0f%%"
            .format(it.observedFraction * 100)
    }
    snap.blockage?.let { parts += "障碍 ${it.status}" }
    snap.frontier?.let { parts += "前沿 ${it.cellCount} 格" }
    parts += snap.authorityText()
    return parts.joinToString(" · ")
}

internal fun formatExploreStatus(status: ExploreStatus): String {
    val phase = when (status.phase) {
        ExplorePhase.IDLE -> "未开始"
        ExplorePhase.RUNNING -> "进行中"
        ExplorePhase.PAUSED -> "暂停"
        ExplorePhase.COMPLETE -> "完成"
        ExplorePhase.PARTIAL -> "部分完成"
        ExplorePhase.FAILED -> "失败"
        ExplorePhase.STOPPED -> "已停止"
    }
    val text = StringBuilder("探索：").append(phase)
    if (status.reason.isNotBlank() && status.phase in setOf(
            ExplorePhase.FAILED,
            ExplorePhase.COMPLETE,
            ExplorePhase.PARTIAL,
            ExplorePhase.STOPPED,
        )
    ) {
        text.append(" · ").append(status.reason)
    }
    if (status.detail.isNotBlank()) text.append(" · ").append(status.detail)
    val extras = mutableListOf<String>()
    if (status.goalsSent > 0) extras += "已下发 ${status.goalsSent} 个有限目标"
    status.observedFraction?.let { extras += "已观测 %.0f%%".format(it * 100) }
    if (status.frontierX != null && status.frontierY != null) {
        extras += "前沿 (%.2f, %.2f)".format(status.frontierX, status.frontierY)
    }
    if (extras.isNotEmpty()) text.append(" · ").append(extras.joinToString(" · "))
    return text.toString()
}