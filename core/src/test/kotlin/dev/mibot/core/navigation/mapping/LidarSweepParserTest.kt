package dev.mibot.core.navigation.mapping

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LidarSweepParserTest {

    private fun apiJson(points: String, extras: String = "\"boot\":7,\"originId\":1,\"health\":\"FRESH_COMPLETE_SWEEP\",\"fresh\":true,\"enabled\":true,\"sweepAt\":1000,\"coveragePct\":100") =
        """{"ok":true,"device":"FM1828",$extras,"points":[$points]}"""

    @Test fun parsesFirmwarePointsShapeInto90Bins() {
        val sweep = LidarSweepParser.parseApi(
            apiJson("[2,1200],[6,800],[358,500]"), receivedAtMs = 1005)
        assertEquals(1000, sweep.sweepAtMs)
        assertEquals(7L, sweep.boot)
        assertEquals(1L, sweep.originId)
        assertEquals("FRESH_COMPLETE_SWEEP", sweep.health)
        assertTrue(sweep.fresh)
        assertEquals(90, sweep.binCount)
        assertEquals(1.2, sweep.rangeM(0), 1e-9)
        assertEquals(0.8, sweep.rangeM(1), 1e-9)
        assertEquals(0.5, sweep.rangeM(89), 1e-9)
        assertTrue(sweep.rangeM(2).isNaN())
        assertEquals(3, sweep.validBins)
        assertEquals(0, sweep.rejectedPoints)
    }

    @Test fun zeroRangeIsAMissingEchoNotAFreeCell() {
        val sweep = LidarSweepParser.parseApi(apiJson("[2,0],[6,-5],[10,1]"), receivedAtMs = 1005)
        assertTrue(sweep.rangeM(0).isNaN())
        assertTrue(sweep.rangeM(1).isNaN())
        // 1 mm is a (tiny but valid) echo; it lands in bin 2.
        assertEquals(0.001, sweep.rangeM(2), 1e-12)
        assertEquals(1, sweep.validBins)
        assertEquals(0, sweep.rejectedPoints)
    }

    @Test fun offGridOutOfRangeAndDuplicatePointsAreCountedNotFatal() {
        val sweep = LidarSweepParser.parseApi(
            apiJson("[3,1000],[2,900],[358,4000],[100,900],[6,1200]"), receivedAtMs = 1005)
        // [3] is 0.25° off bin 0's centre (2°) and beyond the 0.26° tolerance: rejected.
        // [2,900] therefore supplies bin 0; [6,1200] supplies bin 1.
        assertEquals(0.9, sweep.rangeM(0), 1e-9)
        assertEquals(1.2, sweep.rangeM(1), 1e-9)
        // 358° belongs to bin 89. 4000 mm is *past the mapping cap* (3.5 m) but still a
        // legal measurement, so the point is dropped without being counted as
        // malformed — counting it marked every revolution with a real wall past
        // 3.5 m as `degraded` in SweepGate.
        assertTrue(sweep.rangeM(89).isNaN())
        // Two rejections remain: the off-grid 3° point and the 100° point that folds
        // onto an already-filled bin.
        assertEquals(2, sweep.rejectedPoints)
    }

    @Test fun echoBeyondTheHardwareCeilingIsRejected() {
        // 13 m is beyond any plausible FM1828 echo: a unit error or corruption, not a
        // far wall, so it must still count against the frame.
        val sweep = LidarSweepParser.parseApi(apiJson("[2,13000]"), receivedAtMs = 1005)
        assertTrue(sweep.rangeM(0).isNaN())
        assertEquals(1, sweep.rejectedPoints)
    }

    @Test fun echoBetweenMappingCapAndHardwareCeilingIsDroppedSilently() {
        val sweep = LidarSweepParser.parseApi(apiJson("[2,6000]"), receivedAtMs = 1005)
        assertTrue(sweep.rangeM(0).isNaN())
        assertEquals(0, sweep.rejectedPoints)
    }

    @Test fun duplicateBinKeepsFirstEchoAndCountsTheDuplicate() {
        val sweep = LidarSweepParser.parseApi(apiJson("[2,900],[2,700]"), receivedAtMs = 1005)
        assertEquals(0.9, sweep.rangeM(0), 1e-9)
        assertEquals(1, sweep.rejectedPoints)
    }

    @Test fun malformedJsonIsRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            LidarSweepParser.parseApi("{not json", 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            LidarSweepParser.parseTelemetryLidar("""{"sampleSeq":1,"delta":[0,0,0,0]}""", 0)
        }
    }

    @Test fun rangesShapeWith360SamplesFoldsToMinimumEcho() {
        val json = """{"ranges":[${rangeList(1000.0)}], "angleStartDeg":0, "angleStepDeg":1,"fresh":true}"""
        val sweep = LidarSweepParser.parseApi(json, 0)
        assertEquals(90, sweep.binCount)
        for (bin in 0 until 90) assertEquals(1.0, sweep.rangeM(bin), 1e-9)
    }

    @Test fun rangesShapeWithWrongLengthThrows() {
        assertThrows(IllegalArgumentException::class.java) {
            LidarSweepParser.parseApi("""{"ranges":[1,2,3]}""", 0)
        }
    }

    @Test fun telemetrySummaryCarriesHealthWithoutRanges() {
        val summary = """{"lidar":{"device":"FM1828","enabled":true,"buildEnabled":true,"fresh":true,
            "at":1234,"ageMs":10,"sweepAt":1200,"sweepPackets":45,"coveragePct":100,
            "revolutions":9,"validFrames":310,"badFrames":2,
            "lastRejectReason":"NONE","health":"FRESH_COMPLETE_SWEEP"}}"""
        val sweep = LidarSweepParser.parseTelemetryLidar(summary, 1234)
        assertNull(sweep.boot)
        assertNull(sweep.originId)
        assertEquals("FRESH_COMPLETE_SWEEP", sweep.health)
        assertEquals(1200, sweep.sweepAtMs)
        assertEquals(100, sweep.coveragePct)
        assertEquals(1.0, sweep.coveragePct.toDouble() / 100.0, 1e-9)
        assertFalse(sweep.hasRanges)
        assertEquals(0, sweep.binCount)
    }

    @Test fun summaryWithNullLidarIsAnError() {
        assertThrows(IllegalArgumentException::class.java) {
            LidarSweepParser.parseTelemetryLidar("""{"lidar":null,"seq":1}""", 0)
        }
    }

    @Test fun angleToBinMappingWrapsAndRejectsOffGrid() {
        assertEquals(0, lidarBinForAngleDeg(2.0))
        assertEquals(89, lidarBinForAngleDeg(358.0))
        assertNull(lidarBinForAngleDeg(0.0))
        assertNull(lidarBinForAngleDeg(360.0))
        assertNull(lidarBinForAngleDeg(4.5))
        assertNull(lidarBinForAngleDeg(Double.NaN))
        assertNull(lidarBinForAngleDeg(-1.0))
    }

    @Test fun bearingConventionIsTwoPlusFourI() {
        val sweep = LidarSweepParser.parseApi(apiJson(""), 0)
        assertEquals(2.0, sweep.bearingDeg(0), 1e-12)
        assertEquals(90.0, sweep.bearingDeg(22), 1e-12)
        assertEquals(358.0, sweep.bearingDeg(89), 1e-12)
        assertEquals(Math.toRadians(2.0), sweep.bearingRad(0), 1e-12)
    }

    @Test fun clampedRangeRespectsCeiling() {
        val lidar = sweep(bins(0 to 0.5, 1 to 5.0))
        assertEquals(0.5, lidar.clampedRangeM(0), 1e-12)
        assertEquals(LIDAR_MAX_RANGE_M, lidar.clampedRangeM(1), 1e-12)
        assertTrue(lidar.clampedRangeM(2).isNaN())
    }

    @Test fun missingAgeMsIsUnknownAndNotFresh() {
        val missing = LidarSweepParser.parseApi(apiJson("[2,1200]"), receivedAtMs = 1005)
        assertEquals(LIDAR_AGE_UNKNOWN_MS, missing.ageMs)
        assertFalse(missing.hasAge)

        val stated = LidarSweepParser.parseApi(
            apiJson("[2,1200]", extras = "\"ageMs\":12,\"fresh\":true"), receivedAtMs = 1005)
        assertEquals(12L, stated.ageMs)
        assertTrue(stated.hasAge)
    }

    @Test fun ranges360FoldKeepsEachEchoInItsOwnSector() {
        // Bins are centred on 2° + 4° * i, so bin i covers [4i, 4i+4). A 1° sample
        // at 5° belongs to bin 1 (bearing 6°); the old [2+4i, 6+4i) sector fold
        // put it in bin 0 (bearing 2°), a systematic 2° offset (B2b-18b).
        val sweep = LidarSweepParser.parseApi(ranges360Json(5), 0)
        assertEquals(1.0, sweep.rangeM(1), 1e-9)
        assertTrue(sweep.rangeM(0).isNaN())
        assertTrue(sweep.rangeM(2).isNaN())
        assertEquals(6.0, sweep.bearingDeg(1), 1e-9)
    }

    @Test fun everyFoldedEchoStaysWithinHalfASectorOfItsAngle() {
        for (angleDeg in 0 until 360) {
            val sweep = LidarSweepParser.parseApi(ranges360Json(angleDeg), 0)
            val bin = (0 until LIDAR_BIN_COUNT).single { sweep.rangeM(it).isFinite() }
            val offset = kotlin.math.abs(((sweep.bearingDeg(bin) - angleDeg + 540.0) % 360.0) - 180.0)
            assertTrue(
                "angle $angleDeg folded to bin $bin (${sweep.bearingDeg(bin)}°)",
                offset <= 2.0 + 1e-9,
            )
        }
    }

    private fun ranges360Json(echoIndex: Int): String =
        """{"ranges":[${(0 until 360).joinToString(",") { if (it == echoIndex) "1000" else "0" }}],
            "angleStartDeg":0, "angleStepDeg":1,"fresh":true}"""

    private fun rangeList(value: Double): String =
        (0 until 360).joinToString(",") { value.toString() }
}
