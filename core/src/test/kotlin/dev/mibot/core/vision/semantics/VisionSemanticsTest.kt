package dev.mibot.core.vision.semantics

import dev.mibot.core.navigation.mapping.Pose2D
import dev.mibot.core.navigation.mapping.GridCellState
import dev.mibot.core.navigation.planning.GlobalPathPlanner
import dev.mibot.core.navigation.planning.PlanOptions
import dev.mibot.core.navigation.planning.PlanResult
import dev.mibot.core.navigation.planning.asciiGrid
import dev.mibot.core.navigation.planning.cellWorld
import dev.mibot.core.navigation.planning.poseAt
import dev.mibot.core.navigation.mapping.OccupancyGrid
import dev.mibot.core.vision.cloudvlm.VlmProvenance
import kotlin.math.PI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The semantics layer exists to be provably separate from the occupancy grid and from motion.
 * The tests below therefore check three things repeatedly: (1) no grid is touched, (2) unknown
 * ranges stay unknown instead of becoming coordinates, (3) nothing here can produce a driving
 * decision.
 */
class VisionSemanticsTest {

    private val now = 1_000_000L

    private fun frame(
        x: Double = 0.0,
        y: Double = 0.0,
        yawRad: Double = 0.0,
        poseAtMs: Long = now,
        epoch: String = "boot-1",
        gimbalYawRad: Double = 0.0,
        mountYawRad: Double = 0.0,
    ) = VisionFrameContext(Pose2D(x, y, yawRad), epoch, poseAtMs, "map-1", gimbalYawRad, mountYawRad)

    private fun detection(
        classId: String = "chair",
        label: String = "椅子",
        confidence: Double = 0.9,
        left: Double = 0.45,
        right: Double = 0.55,
        rangeM: Double? = 1.0,
        bearingDeg: Double? = 0.0,
        capturedAtMs: Long = now,
        source: AnnotationSource = AnnotationSource.LOCAL,
        vlm: SemanticVlmNote? = null,
    ) = VisionDetection(classId, label, confidence, NormalizedBox(left, 0.5, right, 0.75),
        rangeM, bearingDeg, capturedAtMs, source, vlm)

    // ---- projection -------------------------------------------------------------------------

    @Test fun `straight ahead range lands on the x axis`() {
        val layer = VisionSemanticLayer()
        val result = layer.accept(now, frame(), listOf(detection(rangeM = 1.5, bearingDeg = 0.0)))
        assertEquals(1, result.created)
        val annotation = layer.snapshot(now).annotations.single()
        val world = assertNotNull(annotation.world)
        assertEquals(1.5, world.xM, 1e-9)
        assertEquals(0.0, world.yM, 1e-9)
        assertEquals(1.5, annotation.rangeM)
    }

    @Test fun `bearing plus pose yaw rotates the projection with addition, not subtraction`() {
        val layer = VisionSemanticLayer()
        // Robot facing +Y (yaw 90 deg); camera looks 30 deg left of its own axis.
        layer.accept(now, frame(yawRad = PI / 2), listOf(detection(rangeM = 2.0, bearingDeg = 30.0)))
        val world = assertNotNull(layer.snapshot(now).annotations.single().world)
        // World bearing = 90 + 30 = 120 deg -> x = 2 cos120 = -1.0, y = 2 sin120 = +1.732
        assertEquals(-1.0, world.xM, 1e-6)
        assertEquals(1.7320508, world.yM, 1e-6)
    }

    @Test fun `gimbal and mount yaw both contribute to the sight line`() {
        val layer = VisionSemanticLayer()
        layer.accept(now, frame(gimbalYawRad = Math.toRadians(20.0), mountYawRad = Math.toRadians(-5.0)),
            listOf(detection(rangeM = 1.0, bearingDeg = 0.0)))
        val world = assertNotNull(layer.snapshot(now).annotations.single().world)
        val deg = Math.toDegrees(kotlin.math.atan2(world.yM, world.xM))
        assertEquals(15.0, deg, 1e-6)
    }

    @Test fun `missing range yields no world point and no invented coordinate`() {
        val layer = VisionSemanticLayer()
        layer.accept(now, frame(), listOf(detection(rangeM = null)))
        val annotation = layer.snapshot(now).annotations.single()
        assertNull(annotation.world)
        assertNull(annotation.rangeM)
        assertNull(annotation.bearingDeg)
        assertFalse(annotation.projected)
        // A derived camera bearing is still reported, because the box was measured.
        assertNotNull(annotation.cameraBearingDeg)
    }

    @Test fun `zero or negative range is rejected, not treated as touching`() {
        assertEquals(SemanticRejectReason.RANGE_INVALID,
            (SemanticProjection.project(now, frame(), detection(rangeM = 0.0))
                as ProjectionResult.Rejected).reason)
        assertEquals(SemanticRejectReason.RANGE_INVALID,
            (SemanticProjection.project(now, frame(), detection(rangeM = -0.5))
                as ProjectionResult.Rejected).reason)
    }

    @Test fun `range beyond the limit is rejected`() {
        val cfg = SemanticLayerConfig(maxRangeM = 6.0)
        assertEquals(SemanticRejectReason.RANGE_OUT_OF_LIMIT,
            (SemanticProjection.project(now, frame(), detection(rangeM = 6.1), cfg)
                as ProjectionResult.Rejected).reason)
    }

    @Test fun `detections below the 0-40 confidence floor are rejected as low confidence`() {
        val layer = VisionSemanticLayer()
        val weak = layer.accept(now, frame(), listOf(detection(confidence = 0.39)))
        assertEquals(0, weak.accepted)
        assertEquals(SemanticRejectReason.LOW_CONFIDENCE, weak.rejected.single().reason)
        // Exactly at the floor is reportable: the floor is inclusive, matching the fact layer.
        val atFloor = layer.accept(now, frame(), listOf(detection(confidence = 0.40)))
        assertEquals(1, atFloor.created)
        assertTrue(atFloor.rejected.isEmpty())
    }

    @Test fun `normalized box coordinates outside 0-1 are refused`() {
        assertFailsWith<IllegalArgumentException> { NormalizedBox(-0.01, 0.2, 0.5, 0.8) }
        assertFailsWith<IllegalArgumentException> { NormalizedBox(0.2, 0.2, 1.01, 0.8) }
        assertFailsWith<IllegalArgumentException> { NormalizedBox(0.2, -0.01, 0.5, 0.8) }
        assertFailsWith<IllegalArgumentException> { NormalizedBox(0.2, 0.2, 0.5, 1.01) }
        assertFailsWith<IllegalArgumentException> { NormalizedBox(0.5, 0.2, 0.5, 0.8) }
    }

    @Test fun `stale frame and pose skew are rejected before projection`() {
        val cfg = SemanticLayerConfig(maxDetectionAgeMs = 500, maxPoseSkewMs = 50)
        val old = detection(capturedAtMs = now - 1_000)
        assertEquals(SemanticRejectReason.DETECTION_STALE,
            (SemanticProjection.project(now, frame(), old, cfg) as ProjectionResult.Rejected).reason)
        val skewed = VisionFrameContext(Pose2D(0.0, 0.0, 0.0), "e", poseAtMs = now - 400)
        assertEquals(SemanticRejectReason.POSE_STALE,
            (SemanticProjection.project(now, skewed, detection(capturedAtMs = now - 100), cfg)
                as ProjectionResult.Rejected).reason)
        val future = detection(capturedAtMs = now + 1)
        assertEquals(SemanticRejectReason.DETECTION_FROM_FUTURE,
            (SemanticProjection.project(now, frame(), future, cfg) as ProjectionResult.Rejected).reason)
    }

    @Test fun `derived bearing is clockwise right of centre`() {
        // Box centred at x=0.75, 60 deg FOV -> 15 deg right -> -15 deg bearing.
        val box = NormalizedBox(0.70, 0.4, 0.80, 0.6)
        assertEquals(-15.0, Math.toDegrees(SemanticProjection.derivedCameraBearingRad(box, 60.0)), 1e-9)
        val leftBox = NormalizedBox(0.20, 0.4, 0.30, 0.6)
        assertEquals(15.0, Math.toDegrees(SemanticProjection.derivedCameraBearingRad(leftBox, 60.0)), 1e-9)
    }

    // ---- dedupe / TTL / tracks ---------------------------------------------------------------

    @Test fun `same class in the same 0-5m cell merges and keeps the higher confidence`() {
        val layer = VisionSemanticLayer()
        layer.accept(now, frame(), listOf(detection(confidence = 0.70, rangeM = 0.90, bearingDeg = 1.0)))
        layer.accept(now + 100, frame(poseAtMs = now + 100),
            listOf(detection(confidence = 0.95, rangeM = 0.92, bearingDeg = 1.0, capturedAtMs = now + 100)))
        val snapshot = layer.snapshot(now + 100)
        assertEquals(1, snapshot.annotations.size)
        val annotation = snapshot.annotations.single()
        assertEquals(0.95, annotation.confidence, 1e-9)
        assertEquals(2, annotation.seenCount)
    }

    @Test fun `different cells stay separate annotations`() {
        val layer = VisionSemanticLayer()
        layer.accept(now, frame(), listOf(
            detection(rangeM = 1.0, bearingDeg = 0.0),
            detection(rangeM = 2.0, bearingDeg = 0.0),
        ))
        assertEquals(2, layer.snapshot(now).annotations.size)
    }

    @Test fun `ttl expiry removes annotations and reports the count`() {
        val cfg = SemanticLayerConfig(ttlMs = 2_000)
        val layer = VisionSemanticLayer(cfg)
        layer.accept(now, frame(), listOf(detection(rangeM = 1.0)))
        assertEquals(1, layer.snapshot(now + 1_500).annotations.size)
        val later = layer.snapshot(now + 2_500)
        assertTrue(later.annotations.isEmpty())
        assertEquals(1, later.expiredCount)
    }

    @Test fun `track samples are throttled for sub-threshold movement`() {
        val layer = VisionSemanticLayer(SemanticLayerConfig(maxSamplesPerTrack = 8))
        layer.accept(now, frame(), listOf(detection(rangeM = 1.0, bearingDeg = 0.0)))
        // Same spot, 100 ms later: no sample appended.
        layer.accept(now + 100, frame(poseAtMs = now + 100), listOf(detection(rangeM = 1.0, bearingDeg = 0.0,
            capturedAtMs = now + 100)))
        assertEquals(1, layer.snapshot(now + 100).annotations.single().samples.size)
        // The object moved 0.2 m inside the same 0.5 m cell: a sample appears for the same track.
        layer.accept(now + 600, frame(x = 0.2, poseAtMs = now + 600),
            listOf(detection(rangeM = 1.0, bearingDeg = 0.0, capturedAtMs = now + 600)))
        assertEquals(2, layer.snapshot(now + 600).annotations.single().samples.size)
    }

    @Test fun `epoch change rejects the frame instead of mixing epochs`() {
        val layer = VisionSemanticLayer()
        layer.accept(now, frame(epoch = "boot-1"), listOf(detection()))
        val result = layer.accept(now + 10, frame(epoch = "boot-2", poseAtMs = now + 10),
            listOf(detection(capturedAtMs = now + 10)))
        assertEquals(0, result.accepted)
        assertTrue(result.rejected.all { it.reason == SemanticRejectReason.EPOCH_MISMATCH })
        assertEquals("boot-1", result.epoch)
    }

    @Test fun `a wrong epoch with a large timestamp does not poison the clock baseline`() {
        val layer = VisionSemanticLayer()
        layer.accept(now, frame(epoch = "boot-1"), listOf(detection()))
        // A frame from another boot arrives with a much larger monotonic value. It is not adopted.
        val wrongEpochAt = now + 1_000_000
        val wrong = layer.accept(wrongEpochAt, frame(epoch = "boot-2", poseAtMs = wrongEpochAt),
            listOf(detection(capturedAtMs = wrongEpochAt)))
        assertEquals(0, wrong.accepted)
        assertTrue(wrong.rejected.all { it.reason == SemanticRejectReason.EPOCH_MISMATCH })

        // The real epoch resumes at a normal timestamp after the bogus one; it must be accepted,
        // not rejected as CLOCK_BACKWARDS against the wrong epoch's timestamp.
        val next = layer.accept(now + 1_000, frame(epoch = "boot-1", poseAtMs = now + 1_000),
            listOf(detection(capturedAtMs = now + 1_000)))
        assertEquals(1, next.accepted)
        assertEquals("boot-1", next.epoch)
    }

    @Test fun `clock going backwards rejects instead of corrupting ordering`() {
        val layer = VisionSemanticLayer()
        layer.accept(now + 500, frame(poseAtMs = now + 500), listOf(detection(capturedAtMs = now + 500)))
        val result = layer.accept(now, frame(poseAtMs = now), listOf(detection(capturedAtMs = now)))
        assertEquals(0, result.accepted)
        assertTrue(result.rejected.all { it.reason == SemanticRejectReason.CLOCK_BACKWARDS })
    }

    // ---- independence from the occupancy grid ------------------------------------------------

    @Test fun `avoidance evidence never writes the grid cell it points at`() {
        // The dangerous input is an annotation whose world point falls inside a real FREE grid
        // cell while avoidance is enabled: exactly the data a polluting layer would write.
        val grid = asciiGrid(*Array(11) { ".".repeat(20) })
        val target = grid.worldToCell(1.05, 0.55) ?: error("target cell must be inside the grid")
        assertEquals(GridCellState.FREE, grid.stateAt(target.x, target.y))
        val before = grid.exportInt8().contentHashCode()

        val layer = VisionSemanticLayer(SemanticLayerConfig(visionAvoidanceEnabled = true))
        layer.accept(now, frame(x = 0.25, y = 0.55),
            listOf(detection(rangeM = 0.8, bearingDeg = 0.0)))
        val cells = layer.obstacleEvidenceCells(now)
        assertTrue(cells.isNotEmpty(), "the test must give the layer a cell it could write")

        assertEquals(GridCellState.FREE, grid.stateAt(target.x, target.y),
            "the annotation's cell must stay exactly as the map left it")
        assertEquals(before, grid.exportInt8().contentHashCode(),
            "the semantic layer holds no grid handle and must not mutate one")
        assertEquals(SemanticMotionInfluence.NONE, layer.snapshot(now).motionInfluence)
    }

    @Test fun `visual avoidance is off by default so no cells are offered`() {
        val layer = VisionSemanticLayer()
        layer.accept(now, frame(), listOf(detection(rangeM = 1.0, bearingDeg = 0.0)))
        assertTrue(layer.obstacleEvidenceCells(now).isEmpty(),
            "vision avoidance must stay disabled unless explicitly enabled")
    }

    @Test fun `explicitly enabled avoidance only produces transient evidence cells`() {
        val layer = VisionSemanticLayer(SemanticLayerConfig(visionAvoidanceEnabled = true))
        layer.accept(now, frame(), listOf(detection(rangeM = 1.2, bearingDeg = 0.0)))
        val cells = layer.obstacleEvidenceCells(now)
        assertEquals(1, cells.size)
        // 1.2 m snapped to the 0.5 m cell origin: floor(1.2/0.5)*0.5 = 1.0
        assertEquals(1.0, cells.single().cellXM, 1e-9)
        assertEquals(0.0, cells.single().cellYM, 1e-9)
    }

    @Test fun `evidence export requires a recent box even inside the annotation TTL`() {
        val layer = VisionSemanticLayer(SemanticLayerConfig(
            ttlMs = 600_000, visionAvoidanceEnabled = true, evidenceMaxAgeMs = 2_500))
        layer.accept(now, frame(), listOf(detection(rangeM = 1.2, bearingDeg = 0.0)))
        val fresh = layer.snapshot(now)
        assertTrue(fresh.evidenceExportEnabled)
        assertEquals(1, fresh.evidenceCandidateCount)
        assertEquals(1, layer.obstacleEvidenceCells(now).size)

        // The annotation is still inside its 600 s TTL, but a ten-minute-old box is not evidence of
        // an obstacle *now*, so neither the count nor the export may present it as one.
        val later = layer.snapshot(now + 3_000)
        assertEquals(1, later.annotations.size, "TTL memory horizon still holds the annotation")
        assertEquals(0, later.evidenceCandidateCount)
        assertTrue(layer.obstacleEvidenceCells(now + 3_000).isEmpty())
    }

    @Test fun `disabled evidence export reports no candidates rather than hiding them`() {
        val layer = VisionSemanticLayer()
        layer.accept(now, frame(), listOf(detection(rangeM = 1.0, bearingDeg = 0.0)))
        val snapshot = layer.snapshot(now)
        assertFalse(snapshot.evidenceExportEnabled)
        assertEquals(0, snapshot.evidenceCandidateCount)
        assertTrue(layer.obstacleEvidenceCells(now).isEmpty())
    }

    @Test fun `semantic snapshot advertises no motion influence`() {
        val layer = VisionSemanticLayer()
        layer.accept(now, frame(), listOf(detection(rangeM = 1.0, bearingDeg = 0.0)))
        assertEquals(SemanticMotionInfluence.NONE, layer.snapshot(now).motionInfluence)
    }

    @Test fun `an annotation cannot open the only blocked passage in a grid`() {
        // A full-height wall at x cell 10 separates start (x cell 2) from goal (x cell 17). The
        // control below clears exactly the one cell the annotation points at and proves the goal
        // then becomes reachable: so if vision could grant passage, this scenario would show it.
        val rows = (0 until 11).map { rowIndex ->
            val y = 10 - rowIndex
            (0 until 20).joinToString("") { x -> if (x == 10) "#" else "." }
        }
        val grid = asciiGrid(*rows.toTypedArray())
        val planner = GlobalPathPlanner()
        val start = grid.poseAt(2, 5)
        val goal = grid.cellWorld(17, 5)
        val options = PlanOptions(robotRadiusM = 0.0)

        val before = planner.plan(grid, start, goal, options)
        assertTrue(before is PlanResult.Failure, "the wall must block the direct route: $before")

        val payload = grid.exportInt8().copyOf()
        payload[5 * grid.width + 10] = OccupancyGrid.FREE_BYTE.toByte()
        val gapped = OccupancyGrid.fromInt8(payload, grid.width, grid.height, grid.resolutionM)
        assertTrue(
            planner.plan(gapped, gapped.poseAt(2, 5), gapped.cellWorld(17, 5), options) is PlanResult.Success,
            "the blocked cell is the only thing separating start from goal; clearing it proves the goal is otherwise reachable",
        )

        // An annotation lands exactly on that wall cell (0.25 + 0.8 = 1.05 m, cell 10).
        val layer = VisionSemanticLayer(SemanticLayerConfig(visionAvoidanceEnabled = true))
        layer.accept(now, frame(x = start.xM, y = start.yM),
            listOf(detection(classId = "person", label = "人", rangeM = 0.8, bearingDeg = 0.0)))
        val evidence = layer.obstacleEvidenceCells(now)
        assertEquals(1, evidence.size, "the annotation must produce one piece of evidence")
        assertEquals("person", evidence.single().classId)

        val after = planner.plan(grid, start, goal, options)
        assertTrue(after is PlanResult.Failure,
            "a vision annotation must never turn the blocked goal into a path: $after")
        assertEquals((before as PlanResult.Failure).code, (after as PlanResult.Failure).code)
        assertEquals(1, layer.snapshot(now).annotations.size)
        assertEquals(GridCellState.OCCUPIED, grid.stateAt(10, 5),
            "the blocked passage must remain blocked; evidence is transient and never written")
    }

    // ---- vlm note ----------------------------------------------------------------------------

    @Test fun `vlm note attaches by id and marks the source cloud`() {
        val layer = VisionSemanticLayer()
        layer.accept(now, frame(), listOf(detection(rangeM = 1.0, bearingDeg = 0.0)))
        val id = layer.snapshot(now).annotations.single().id
        val note = SemanticVlmNote("cloud-vlm", "描述画面", "一把白色塑料椅子", "thumb-1.jpg", now + 5,
            VlmProvenance.REAL)
        assertTrue(layer.attachVlm(id, note, now + 5))
        val annotation = layer.snapshot(now + 5).annotations.single()
        assertEquals(AnnotationSource.CLOUD, annotation.source)
        assertEquals("一把白色塑料椅子", annotation.vlm?.description)
    }

    @Test fun `a mock vlm note attaches without pretending to be a cloud observation`() {
        val layer = VisionSemanticLayer()
        layer.accept(now, frame(), listOf(detection(rangeM = 1.0, bearingDeg = 0.0)))
        val id = layer.snapshot(now).annotations.single().id
        val note = SemanticVlmNote("mock-vlm", "描述画面", "（Mock 描述）", null, now + 5,
            VlmProvenance.MOCK)
        assertTrue(layer.attachVlm(id, note, now + 5))
        val annotation = layer.snapshot(now + 5).annotations.single()
        assertEquals(AnnotationSource.LOCAL, annotation.source)
        assertEquals(VlmProvenance.MOCK, annotation.vlm?.provenance)
        assertTrue(SemanticJson.encode(layer.snapshot(now + 5)).contains("\"provenance\":\"MOCK\""))
    }

    @Test fun `a real vlm note carried on a detection marks the annotation cloud`() {
        val layer = VisionSemanticLayer()
        val note = SemanticVlmNote("cloud-vlm", "描述画面", "真实结果", null, now,
            VlmProvenance.REAL)
        layer.accept(now, frame(), listOf(detection(rangeM = 1.0, bearingDeg = 0.0, vlm = note)))
        val annotation = layer.snapshot(now).annotations.single()
        assertEquals(AnnotationSource.CLOUD, annotation.source)
        assertEquals(VlmProvenance.REAL, annotation.vlm?.provenance)
    }

    @Test fun `a delayed vlm reply cannot revive an expired annotation`() {
        val layer = VisionSemanticLayer(SemanticLayerConfig(ttlMs = 2_000))
        layer.accept(now, frame(), listOf(detection(rangeM = 1.0, bearingDeg = 0.0)))
        val id = layer.snapshot(now).annotations.single().id
        val note = SemanticVlmNote("cloud-vlm", "描述画面", "迟到结果", null, now + 5,
            VlmProvenance.REAL)
        assertFalse(layer.attachVlm(id, note, now + 5_000),
            "an expired annotation must not be resurrected by a late reply")
        assertTrue(layer.snapshot(now + 5_000).annotations.isEmpty())
    }

    @Test fun `a vlm note from the future is refused instead of extending the track`() {
        val layer = VisionSemanticLayer()
        layer.accept(now, frame(), listOf(detection(rangeM = 1.0, bearingDeg = 0.0)))
        val id = layer.snapshot(now).annotations.single().id
        val note = SemanticVlmNote("cloud-vlm", "描述画面", "未来结果", null, now + 10_000,
            VlmProvenance.REAL)
        assertFalse(layer.attachVlm(id, note, now + 5_000))
        val annotation = layer.snapshot(now + 5_000).annotations.single()
        assertNull(annotation.vlm)
        assertEquals(AnnotationSource.LOCAL, annotation.source)
        assertEquals(now, annotation.lastSeenAtMs)
    }

    @Test fun `vlm note for an unknown id is refused`() {
        val layer = VisionSemanticLayer()
        assertFalse(layer.attachVlm("nope", SemanticVlmNote("m", "p", "d", null, now,
            VlmProvenance.REAL), now))
    }

    @Test fun `json keeps unknown values as explicit nulls`() {
        val layer = VisionSemanticLayer()
        layer.accept(now, frame(), listOf(detection(rangeM = null)))
        val json = SemanticJson.encode(layer.snapshot(now))
        assertTrue(json.contains("\"world\":null"), "an unprojected annotation must serialize world:null")
        assertTrue(json.contains("\"v\":\"VISION-SEM/1\""))
        assertTrue(json.contains("\"motionInfluence\":\"NONE\""))
    }

    @Test fun `max annotation cap evicts the oldest`() {
        val layer = VisionSemanticLayer(SemanticLayerConfig(maxAnnotations = 2))
        layer.accept(now, frame(), listOf(
            detection(classId = "a", rangeM = 1.0, bearingDeg = -20.0),
            detection(classId = "b", rangeM = 1.0, bearingDeg = 0.0),
            detection(classId = "c", rangeM = 1.0, bearingDeg = 20.0),
        ))
        assertEquals(2, layer.snapshot(now).annotations.size)
    }

}
