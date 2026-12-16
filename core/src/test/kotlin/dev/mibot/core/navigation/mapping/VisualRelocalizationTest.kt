package dev.mibot.core.navigation.mapping

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VisualRelocalizationTest {

    @Test
    fun visualDescriptorRejectsPitchBlackAndIgnoresFloorClutter() {
        val w = 160
        val h = 120
        val dark = ByteArray(w * h) { 3 }
        assertNull(VisualDescriptor.extractFromLuma(dark, w, h))

        val clean = ByteArray(w * h)
        val clutteredFloor = ByteArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                // Upper room: structured bookshelf/window vertical & horizontal edges
                val base = when {
                    x in 20..26 || x in 70..76 || x in 120..126 -> 210
                    y in 24..28 || y in 52..56 -> 180
                    else -> 60 + ((x * 3 + y) % 35)
                }
                clean[y * w + x] = base.toByte()
                // Completely scramble bottom 35% (floor clutter: shoes, bags, chair legs)
                val floorNoise = if (y >= (h * 0.65).toInt()) ((x * 37 + y * 53) and 0xFF) else base
                clutteredFloor[y * w + x] = floorNoise.toByte()
            }
        }

        val dClean = assertNotNull(VisualDescriptor.extractFromLuma(clean, w, h))
        val dClutter = assertNotNull(VisualDescriptor.extractFromLuma(clutteredFloor, w, h))
        val sim = VisualDescriptor.shiftedSimilarity(dClean, dClutter, colShift = 0)
        assertTrue(sim > 0.99, "Floor clutter below 65% must not degrade descriptor similarity, got $sim")
    }

    @Test
    fun visualKeyframeIndexMatchesShiftedYawAndRoundTripsJson() {
        val w = 160
        val h = 120
        fun synthScene(shiftPx: Int): ByteArray {
            val buf = ByteArray(w * h)
            for (y in 0 until h) {
                for (x in 0 until w) {
                    val sx = (x + shiftPx).coerceIn(0, w - 1)
                    val v = when {
                        sx in 30..38 -> 230
                        sx in 84..94 && y in 12..68 -> 220
                        sx in 125..131 -> 195
                        y in 34..38 -> 170
                        else -> 50 + (sx / 4)
                    }
                    buf[y * w + x] = v.toByte()
                }
            }
            return buf
        }

        val refDesc = assertNotNull(VisualDescriptor.extractFromLuma(synthScene(0), w, h))
        val shiftedDesc = assertNotNull(VisualDescriptor.extractFromLuma(synthScene(20), w, h))

        val index = VisualKeyframeIndex("map_room")
        assertTrue(
            index.enroll(
                VisualKeyframe(
                    id = "kf_home",
                    mapId = "map_room",
                    xM = 1.675,
                    yM = -0.775,
                    yawRad = Math.toRadians(178.0),
                    descriptor = refDesc,
                    capturedAtMs = 1_700_000_000L,
                    source = "HOME",
                ),
            ),
        )

        val restored = VisualKeyframeIndex.fromJsonString("map_room", index.toJsonString())
        assertEquals(1, restored.size)

        val matches = restored.query(shiftedDesc, topK = 3, minSimilarity = 0.65, maxColShift = 2)
        assertTrue(matches.isNotEmpty(), "Expected shifted visual query to match enrolled keyframe")
        val top = matches.first()
        assertEquals("kf_home", top.keyframe.id)
        assertTrue(top.similarity >= 0.75, "Expected high shifted similarity, got ${top.similarity}")
        assertEquals(1.675, top.estimatedPose.xM, 1e-3)
        assertEquals(-0.775, top.estimatedPose.yM, 1e-3)
    }

    @Test
    fun tier2AntiPoisoningGateRejectsSymmetricCorridorDriftAndBlocksWeakEnrollment() {
        // Regression check: weak visual recall (0.78) drifting 0.80m into a symmetric corridor
        assertFalse(
            VisualRelocalizeGate.shouldAcceptTier2(
                similarity = 0.78,
                lidarScore = 0.57,
                lidarHitFraction = 0.50,
                posShiftFromPriorM = 0.80,
                yawShiftFromPriorDeg = 17.0,
            ),
        )
        // Moderate match (0.78 visual / 0.56 lidar, 0.50m shift): accepted for pose lock, but NOT enrolled
        assertTrue(
            VisualRelocalizeGate.shouldAcceptTier2(
                similarity = 0.78,
                lidarScore = 0.56,
                lidarHitFraction = 0.50,
                posShiftFromPriorM = 0.50,
                yawShiftFromPriorDeg = 10.0,
            ),
        )
        assertFalse(
            VisualRelocalizeGate.shouldEnrollFromTier2(
                similarity = 0.78,
                lidarScore = 0.56,
                lidarHitFraction = 0.50,
                posShiftFromPriorM = 0.50,
                yawShiftFromPriorDeg = 10.0,
            ),
        )
        // High-confidence tightly-anchored match: both accepted and safe to enroll
        assertTrue(
            VisualRelocalizeGate.shouldEnrollFromTier2(
                similarity = 0.90,
                lidarScore = 0.64,
                lidarHitFraction = 0.60,
                posShiftFromPriorM = 0.25,
                yawShiftFromPriorDeg = 8.0,
            ),
        )
    }
}
