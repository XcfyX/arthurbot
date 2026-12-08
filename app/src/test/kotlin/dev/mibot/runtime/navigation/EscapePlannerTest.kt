package dev.mibot.runtime.navigation

import dev.mibot.core.link.EspFiniteGoal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * esc-q1 S4 纯函数单测：单步闭环原语（A = 单步 ROT，B = 5 条单步候选之一）、Δψmax 限幅、
 * 评分五项（P10 距离 / 相邻净空 / 转角 / 地图走廊 / 会话失败）、D_min 与 θ_ref。
 *
 * 全部是 JVM 计算，不依赖 Android、时钟、网络或 ESP。权重与几何阈值均通过显式
 * [EscapeSettings] 传入：裁定没有给权重数值，生产默认值为 0（未标定），测试里用显式
 * 权重验证公式，避免把测试意图绑死在待标定默认值上。
 */
class EscapePlannerTest {

    private fun freeAll(mm: Int? = 2000): Map<Int, Int?> =
        (0 until ESCAPE_SECTOR_COUNT).associateWith { mm }

    private fun observation(
        free: Map<Int, Int?> = freeAll(),
        blocked: Map<Int, Int?> = emptyMap(),
        unknown: Map<Int, Int?> = emptyMap(),
        p10: Map<Int, Int?> = emptyMap(),
        ageMs: Long = 120L,
        headingDeg: Double = 0.0,
    ): EscapeObservation {
        val sectors = (0 until ESCAPE_SECTOR_COUNT).map { index ->
            val state = when {
                unknown.containsKey(index) -> EscapeSectorState.UNKNOWN
                blocked.containsKey(index) -> EscapeSectorState.BLOCKED
                else -> EscapeSectorState.FREE
            }
            val nearest = when (state) {
                EscapeSectorState.UNKNOWN -> unknown[index]
                EscapeSectorState.BLOCKED -> blocked[index]
                EscapeSectorState.FREE -> free[index]
            }
            EscapeSector(
                index = index,
                state = state,
                nearestMm = nearest,
                p10Mm = if (p10.containsKey(index)) p10[index] else null,
            )
        }
        return EscapeObservation(sectors, ageMs, EscapePose(0.0, 0.0, headingDeg))
    }

    private fun settings(
        distanceWeight: Double = 0.0,
        adjacentWeight: Double = 0.0,
        headingWeight: Double = 0.0,
        mapWeight: Double = 0.0,
        failWeight: Double = 0.0,
        maxRotationStepDeg: Double = ESCAPE_DEFAULT_MAX_ROTATION_STEP_DEG,
        reverseMm: Int = ESCAPE_DEFAULT_STEP_DISTANCE_MM,
        arcRadiusTier1Mm: Int = ESCAPE_DEFAULT_ARC_RADIUS_TIER1_MM,
        arcRadiusTier2Mm: Int = ESCAPE_DEFAULT_ARC_RADIUS_TIER2_MM,
        pwm: Int = ESCAPE_DEFAULT_ESCAPE_PWM,
        minDeadlineMs: Long = ESCAPE_MIN_GOAL_DEADLINE_MS,
        marginMs: Long = ESCAPE_GOAL_DEADLINE_MARGIN_MS,
        truncationMm: Double = ESCAPE_DEFAULT_SCORE_TRUNCATION_MM,
    ): EscapeSettings = EscapeSettings(
        minEligibleClearanceMm = EscapeChassisGeometry().circumscribedRadiusMm +
            EscapeChassisGeometry().envelopeMarginMm,
        maxRotationStepDeg = maxRotationStepDeg,
        reverseMm = reverseMm,
        arcRadiusTier1Mm = arcRadiusTier1Mm,
        arcRadiusTier2Mm = arcRadiusTier2Mm,
        escapePwm = pwm,
        scoreDistanceTruncationMm = truncationMm,
        scoreDistanceWeight = distanceWeight,
        scoreAdjacentWeight = adjacentWeight,
        scoreHeadingWeight = headingWeight,
        scoreMapPenaltyWeight = mapWeight,
        scoreFailPenaltyWeight = failWeight,
        minGoalDeadlineMs = minDeadlineMs,
        goalDeadlineMarginMs = marginMs,
    )

    private fun plan(
        observation: EscapeObservation,
        settings: EscapeSettings = settings(),
        goalIdStart: Int = 41,
        mapCorridorBlocked: Set<Int>? = null,
        failedSectors: Set<Int>? = null,
        thetaRefDeg: Double? = null,
    ): EscapePlanResult = EscapePlanner.plan(
        EscapePlanRequest(
            observation = observation,
            goalIdStart = goalIdStart,
            settings = settings,
            mapCorridorBlocked = mapCorridorBlocked,
            failedSectors = failedSectors,
            thetaRefDeg = thetaRefDeg,
        ),
    )

    private fun planned(result: EscapePlanResult): EscapePlanResult.Planned {
        assertTrue("期望 Planned，实际 $result", result is EscapePlanResult.Planned)
        return result as EscapePlanResult.Planned
    }

    private fun refused(result: EscapePlanResult): EscapePlanResult.Refused {
        assertTrue("期望 Refused，实际 $result", result is EscapePlanResult.Refused)
        return result as EscapePlanResult.Refused
    }

    private fun candidate(
        result: EscapePlanResult.Planned,
        kind: EscapePrimitiveKind,
    ): EscapeCandidateVerdict? = result.candidates.firstOrNull { it.kind == kind }

    // ---- 评分公式（P10 截断 + 转角代价） ------------------------------------------------------

    @Test
    fun `twelve sectors score truncated distance and heading penalty`() {
        val p = planned(plan(observation(), settings(distanceWeight = 1.0, headingWeight = 1.0)))

        assertEquals(1.0, p.sectorVerdicts[0].score, 1e-9)
        assertEquals(1.0 - 30.0 / 180.0, p.sectorVerdicts[1].score, 1e-9)
        assertEquals(0.5, p.sectorVerdicts[3].score, 1e-9)
        assertEquals(0.0, p.sectorVerdicts[6].score, 1e-9)

        // 车头已对准最优扇区：A 没有可发的 ROT，转 B 的直退单步。
        assertTrue(p.primitive is EscapePrimitive.ReverseStraight)
        assertEquals(
            listOf(EspFiniteGoal.Step.Move(-150, 60)),
            p.steps.map { it.step },
        )
        assertEquals(41, p.steps.single().goalId)
    }

    @Test
    fun `farther but less aligned sector loses to closer front`() {
        val free = freeAll(500) + (3 to 700)
        val p = planned(plan(
            observation(free = free),
            settings(distanceWeight = 1.0, headingWeight = 1.0),
        ))

        assertEquals(500.0 / 1200.0, p.sectorVerdicts[0].score, 1e-9)
        assertEquals(700.0 / 1200.0 - 0.5, p.sectorVerdicts[3].score, 1e-9)
        assertTrue(p.sectorVerdicts[0].score > p.sectorVerdicts[3].score)
        assertTrue(p.primitive is EscapePrimitive.ReverseStraight)
        assertEquals(0, p.primitive.let { (it as EscapePrimitive.ReverseStraight).outcomeSector })
    }

    @Test
    fun `clearer side sector wins and A rotates in one clamped micro-step`() {
        val free = freeAll(400) + (3 to 2000)
        val p = planned(plan(
            observation(free = free),
            settings(distanceWeight = 1.0, headingWeight = 1.0),
        ))

        assertEquals(0.5, p.sectorVerdicts[3].score, 1e-9)
        assertEquals(400.0 / 1200.0, p.sectorVerdicts[0].score, 1e-9)

        val primitive = p.primitive as EscapePrimitive.Rotate
        assertEquals(3, primitive.targetSector)
        assertEquals(45, primitive.turnDeg) // 目标 90°，单步只转 Δψmax
        assertEquals(listOf(EspFiniteGoal.Step.Turn(45)), p.steps.map { it.step })
        assertEquals(41, p.steps.single().goalId)
        assertEquals(6_250L, p.steps.single().budgetMs)
        assertEquals(10_000L, p.steps.single().deadlineMsAfterDispatch)
        assertEquals("ROT 45 41", EspFiniteGoal.encode(41, listOf(EspFiniteGoal.Step.Turn(45))))
    }

    @Test
    fun `step max rotation is configurable`() {
        val free = freeAll(400) + (3 to 2000)
        val p = planned(plan(
            observation(free = free),
            settings(
                distanceWeight = 1.0,
                headingWeight = 1.0,
                maxRotationStepDeg = 30.0,
            ),
        ))
        val primitive = p.primitive as EscapePrimitive.Rotate
        assertEquals(3, primitive.targetSector)
        assertEquals(30, primitive.turnDeg)
        assertEquals(listOf(EspFiniteGoal.Step.Turn(30)), p.steps.map { it.step })
    }

    // ---- 原语 A：只有单步 ROT，不绑 MOVE ------------------------------------------------------

    @Test
    fun `A rotates away without a forward move near a front obstacle`() {
        val free = freeAll(3000) + (0 to 250)
        val p = planned(plan(
            observation(free = free),
            settings(distanceWeight = 1.0, headingWeight = 1.0),
        ))

        assertEquals(250.0 / 1200.0, p.sectorVerdicts[0].score, 1e-9)
        val primitive = p.primitive as EscapePrimitive.Rotate
        assertEquals(1, primitive.targetSector)
        assertEquals(30, primitive.turnDeg)
        assertEquals(1, p.steps.size)
        assertTrue(p.steps.single().step is EspFiniteGoal.Step.Turn)
        // 旧实现会把 +150 mm MOVE 硬绑进原语 A；单步闭环下 A 只发 ROT。
        assertFalse(p.steps.any { it.step is EspFiniteGoal.Step.Move })
    }

    @Test
    fun `rotation envelope blocked by unknown sector disables A`() {
        val free = freeAll(1000) + (0 to 400)
        val p = planned(plan(
            observation(free = free, unknown = mapOf(2 to null)),
            settings(distanceWeight = 1.0, headingWeight = 1.0),
        ))

        val a = candidate(p, EscapePrimitiveKind.A_ROTATE)
        assertNotNull(a)
        assertFalse(a!!.accepted)
        assertEquals("ROTATION_ENVELOPE_BLOCKED", a.rejectReason)
        // 旋转包络受阻时直接选 B：结果仍是可执行的单步。
        assertEquals(1, p.steps.size)
        assertFalse(p.primitive is EscapePrimitive.Rotate)
    }

    @Test
    fun `single free side is selected and turned to in one step`() {
        val free = freeAll(3000) + (9 to 1200)
        val blocked = (0 until 12).filter { it != 9 }.associateWith { 3000 }
        val p = planned(plan(
            observation(free = free, blocked = blocked),
            settings(distanceWeight = 1.0, headingWeight = 1.0),
        ))

        val primitive = p.primitive as EscapePrimitive.Rotate
        assertEquals(9, primitive.targetSector)
        assertEquals(-45, primitive.turnDeg) // 目标 -90°，单步只转 -Δψmax
        assertEquals(listOf(EspFiniteGoal.Step.Turn(-45)), p.steps.map { it.step })
    }

    @Test
    fun `single free rear sector rotates in clamped micro-steps`() {
        val free = freeAll(3000) + (6 to 2000)
        val blocked = (0 until 12).filter { it != 6 }.associateWith { 3000 }
        val p = planned(plan(
            observation(free = free, blocked = blocked),
            settings(distanceWeight = 1.0, headingWeight = 1.0),
        ))

        val primitive = p.primitive as EscapePrimitive.Rotate
        assertEquals(6, primitive.targetSector)
        // 180° 不能一次转满：单步限幅 45°，剩下的由后续重扫微步完成。
        assertEquals(45, primitive.turnDeg)
        assertEquals(listOf(EspFiniteGoal.Step.Turn(45)), p.steps.map { it.step })
    }

    // ---- 原语 B：5 条独立单步候选 -------------------------------------------------------------

    @Test
    fun `B has five single-step candidates and picks the arc with greatest clearance gain`() {
        val free = mapOf(0 to 400, 1 to 2000, 11 to 2000)
        val blocked = (0 until 12).filter { it != 0 && it != 1 && it != 11 }.associateWith { 3000 }
        val p = planned(plan(
            observation(free = free, blocked = blocked),
            settings(distanceWeight = 1.0, headingWeight = 5.0),
        ))

        assertEquals(400.0 / 1200.0, p.sectorVerdicts[0].score, 1e-9)
        assertEquals(1.0 - 5.0 * 30.0 / 180.0, p.sectorVerdicts[1].score, 1e-9)
        assertTrue(p.sectorVerdicts[0].score > p.sectorVerdicts[1].score)

        val a = candidate(p, EscapePrimitiveKind.A_ROTATE)
        assertNotNull(a)
        assertEquals("ALREADY_ALIGNED", a!!.rejectReason)
        assertEquals(5, p.candidates.count { it.kind != EscapePrimitiveKind.A_ROTATE })
        assertEquals(4, p.candidates.count { it.kind == EscapePrimitiveKind.B_REVERSE_ARC })
        assertEquals(1, p.candidates.count { it.kind == EscapePrimitiveKind.B_REVERSE_STRAIGHT })

        val primitive = p.primitive as EscapePrimitive.ReverseArc
        assertEquals(EscapeArcSide.LEFT, primitive.side)
        assertEquals(1, primitive.tierIndex)
        assertEquals(500, primitive.radiusMm)
        assertEquals(17, primitive.sweepDeg) // 150 mm 弧长、R=500 mm
        assertEquals(1, primitive.outcomeSector)
        assertEquals(1, p.steps.size)
        assertEquals(listOf(EspFiniteGoal.Step.Arc(500, 17, -60)), p.steps.map { it.step })
        assertEquals("ARC 500 17 -60 41", EspFiniteGoal.encode(41, listOf(EspFiniteGoal.Step.Arc(500, 17, -60))))
    }

    @Test
    fun `B straight reverse is a single negative move`() {
        val p = planned(plan(observation()))

        val primitive = p.primitive as EscapePrimitive.ReverseStraight
        assertEquals(0, primitive.outcomeSector)
        assertEquals(150, primitive.reverseMm)
        assertEquals(listOf(EspFiniteGoal.Step.Move(-150, 60)), p.steps.map { it.step })
        assertTrue((p.steps.single().step as EspFiniteGoal.Step.Move).millimetres < 0)
    }

    @Test
    fun `B picks right arc when the left end sector is unwalkable`() {
        val free = mapOf(0 to 400, 11 to 2000)
        val blocked = (0 until 12).filter { it != 0 && it != 11 }.associateWith { 3000 }
        val p = planned(plan(
            observation(free = free, blocked = blocked),
            settings(distanceWeight = 1.0, headingWeight = 5.0),
        ))

        val leftArcs = p.candidates.filter {
            it.kind == EscapePrimitiveKind.B_REVERSE_ARC && it.side == EscapeArcSide.LEFT
        }
        assertEquals(2, leftArcs.size)
        assertTrue(leftArcs.all { !it.accepted && it.rejectReason == "ARC_ENDS_IN_UNWALKABLE_SECTOR" })

        val primitive = p.primitive as EscapePrimitive.ReverseArc
        assertEquals(EscapeArcSide.RIGHT, primitive.side)
        assertEquals(11, primitive.outcomeSector)
        assertEquals(500, primitive.radiusMm)
        assertEquals(-17, primitive.sweepDeg)
        assertEquals(listOf(EspFiniteGoal.Step.Arc(500, -17, -60)), p.steps.map { it.step })
    }

    @Test
    fun `B picks left arc when the right end sector is unwalkable`() {
        val free = mapOf(0 to 400, 1 to 2000)
        val blocked = (0 until 12).filter { it != 0 && it != 1 }.associateWith { 3000 }
        val p = planned(plan(
            observation(free = free, blocked = blocked),
            settings(distanceWeight = 1.0, headingWeight = 5.0),
        ))

        val rightArcs = p.candidates.filter {
            it.kind == EscapePrimitiveKind.B_REVERSE_ARC && it.side == EscapeArcSide.RIGHT
        }
        assertEquals(2, rightArcs.size)
        assertTrue(rightArcs.all { !it.accepted && it.rejectReason == "ARC_ENDS_IN_UNWALKABLE_SECTOR" })

        val primitive = p.primitive as EscapePrimitive.ReverseArc
        assertEquals(EscapeArcSide.LEFT, primitive.side)
        assertEquals(1, primitive.outcomeSector)
        assertEquals(500, primitive.radiusMm)
        assertEquals(17, primitive.sweepDeg)
        assertEquals(listOf(EspFiniteGoal.Step.Arc(500, 17, -60)), p.steps.map { it.step })
    }

    @Test
    fun `unknown sector on the right rejects both reverse arcs but straight reverse remains`() {
        val p = planned(plan(
            observation(free = freeAll(1000), unknown = mapOf(9 to null)),
            settings(distanceWeight = 1.0, headingWeight = 1.0),
        ))

        val arcs = p.candidates.filter { it.kind == EscapePrimitiveKind.B_REVERSE_ARC }
        assertEquals(4, arcs.size)
        assertTrue(arcs.all { !it.accepted && it.rejectReason == "ARC_ENVELOPE_BLOCKED" })
        assertTrue(p.primitive is EscapePrimitive.ReverseStraight)
        assertEquals(1, p.steps.size)
    }

    // ---- 评分三项：相邻净空 / 地图走廊 / 会话失败 ---------------------------------------------

    @Test
    fun `adjacent sector clearance ranks the clearer side higher`() {
        val free = freeAll(600) + (1 to 2000) + (3 to 2000) + (9 to 400) + (11 to 400)
        val p = planned(plan(
            observation(free = free),
            settings(adjacentWeight = 1.0),
        ))

        assertEquals(1.0, p.sectorVerdicts[2].score, 1e-9)
        assertEquals((400.0 / 1200.0 + 1.0) / 2.0, p.sectorVerdicts[0].score, 1e-9)
        assertEquals(400.0 / 1200.0, p.sectorVerdicts[10].score, 1e-9)
        assertTrue(p.sectorVerdicts[2].score > p.sectorVerdicts[10].score)

        val primitive = p.primitive as EscapePrimitive.Rotate
        assertEquals(2, primitive.targetSector)
        assertEquals(45, primitive.turnDeg)
    }

    @Test
    fun `map corridor penalty lowers a blocked sector`() {
        val p = planned(plan(
            observation(),
            settings(mapWeight = 1.0),
            mapCorridorBlocked = setOf(0),
        ))

        assertEquals(-1.0, p.sectorVerdicts[0].score, 1e-9)
        assertEquals(1.0, p.sectorVerdicts[0].mapPenalty, 1e-9)
        assertEquals(0.0, p.sectorVerdicts[1].score, 1e-9)
        assertEquals(0.0, p.sectorVerdicts[1].mapPenalty, 1e-9)

        val primitive = p.primitive as EscapePrimitive.Rotate
        assertEquals(1, primitive.targetSector)
        assertEquals(30, primitive.turnDeg)
    }

    @Test
    fun `session failed sector penalty lowers a blacklisted sector`() {
        val p = planned(plan(
            observation(),
            settings(failWeight = 1.0),
            failedSectors = setOf(3),
        ))

        assertEquals(-1.0, p.sectorVerdicts[3].score, 1e-9)
        assertEquals(1.0, p.sectorVerdicts[3].failPenalty, 1e-9)
        assertEquals(0.0, p.sectorVerdicts[0].score, 1e-9)
        assertTrue(p.primitive is EscapePrimitive.ReverseStraight)
    }

    @Test
    fun `missing optional scoring inputs default to zero penalties`() {
        val p = planned(plan(observation()))

        assertEquals(0.0, p.sectorVerdicts[0].score, 1e-9)
        assertTrue(p.sectorVerdicts.all { it.mapPenalty == 0.0 && it.failPenalty == 0.0 })
        assertTrue(p.primitive is EscapePrimitive.ReverseStraight)
    }

    // ---- P10 口径与 D_min ---------------------------------------------------------------------

    @Test
    fun `p10 distance scores when present and falls back to nearest`() {
        val p = planned(plan(
            observation(p10 = mapOf(0 to 600)),
            settings(distanceWeight = 1.0),
        ))

        assertEquals(0.5, p.sectorVerdicts[0].score, 1e-9)
        assertEquals(600, p.sectorVerdicts[0].scoreDistanceMm)
        assertEquals(2000, p.sectorVerdicts[0].distanceMm)
        // 没有 P10 的扇区回退 nearestMm（2000 → 截断 1200 → 满分）。
        assertEquals(2000, p.sectorVerdicts[1].scoreDistanceMm)
        assertEquals(1.0, p.sectorVerdicts[1].score, 1e-9)

        val primitive = p.primitive as EscapePrimitive.Rotate
        assertEquals(1, primitive.targetSector)
    }

    @Test
    fun `hard clearance uses nearest distance while scoring uses p10`() {
        val free = freeAll(2000) + (0 to 210)
        val p = planned(plan(
            observation(free = free, p10 = mapOf(0 to 50)),
            settings(distanceWeight = 1.0),
        ))

        // 硬淘汰看融合最近距离（210 >= D_min 205）：仍可走；评分才用 P10。
        assertTrue(p.sectorVerdicts[0].eligible)
        assertEquals(210, p.sectorVerdicts[0].distanceMm)
        assertEquals(50, p.sectorVerdicts[0].scoreDistanceMm)
        assertEquals(50.0 / 1200.0, p.sectorVerdicts[0].score, 1e-9)
    }

    @Test
    fun `default D_min 205 mm eliminates 150 mm clearance and M_safe is 80 mm`() {
        val defaults = EscapeSettings()
        assertEquals(205.0, defaults.minEligibleClearanceMm, 1e-9)
        assertEquals(80.0, defaults.chassis.envelopeMarginMm, 1e-9)
        assertTrue(defaults.chassis.envelopeMarginMm > 0.0)
        assertEquals(
            defaults.chassis.circumscribedRadiusMm + defaults.chassis.envelopeMarginMm,
            defaults.minEligibleClearanceMm,
            1e-9,
        )

        val free = freeAll(2000) + (3 to 150)
        val result = plan(observation(free = free))
        // 150 mm 已在 M_safe=80 mm 的膨胀包络内：扇区淘汰，且 fail-closed 不再放行任何单步。
        val r = refused(result)
        assertEquals("NO_FEASIBLE_PRIMITIVE", r.reason)
        assertFalse(r.sectorVerdicts[3].eligible)
        assertEquals("CLOSER_THAN_MIN_CLEARANCE", r.sectorVerdicts[3].rejectReason)
        assertTrue(r.sectorVerdicts[0].eligible)
    }

    @Test
    fun `negative p10 distance is rejected`() {
        val p = planned(plan(observation(p10 = mapOf(0 to -1))))
        assertFalse(p.sectorVerdicts[0].eligible)
        assertEquals("INVALID_DISTANCE", p.sectorVerdicts[0].rejectReason)
    }

    // ---- θ_ref ---------------------------------------------------------------------------------

    @Test
    fun `theta ref drives the heading penalty and defaults to current heading`() {
        val p = planned(plan(
            observation(),
            settings(headingWeight = 1.0),
            thetaRefDeg = 90.0,
        ))
        assertEquals(0.0, p.sectorVerdicts[3].score, 1e-9)
        assertEquals(-0.5, p.sectorVerdicts[0].score, 1e-9)
        val primitive = p.primitive as EscapePrimitive.Rotate
        assertEquals(3, primitive.targetSector)
        assertEquals(45, primitive.turnDeg)

        // 缺省 θ_ref = 当前朝向（heading 90），转角代价回到 |bearing|/180。
        val byHeading = planned(plan(
            observation(headingDeg = 90.0),
            settings(headingWeight = 1.0),
        ))
        assertEquals(0.0, byHeading.sectorVerdicts[0].score, 1e-9)
        assertEquals(-0.5, byHeading.sectorVerdicts[3].score, 1e-9)
        assertTrue(byHeading.primitive is EscapePrimitive.ReverseStraight)
    }

    // ---- 硬淘汰与输入校验 ----------------------------------------------------------------------

    @Test
    fun `blocked and unknown sectors are hard eliminated`() {
        val free = freeAll(2000) - 1 - 2
        val p = planned(plan(
            observation(free = free, blocked = mapOf(1 to 3000), unknown = mapOf(2 to 2000)),
        ))
        val v = p.sectorVerdicts

        assertFalse(v[1].eligible)
        assertEquals("BLOCKED", v[1].rejectReason)
        assertFalse(v[2].eligible)
        assertEquals("UNKNOWN_NOT_FREE", v[2].rejectReason)
        assertTrue(v[0].eligible)

        // 最远但不可走的扇区不能靠距离赢过可走的前方。
        assertTrue(v[1].distanceMm!! > v[0].distanceMm!!)
        assertTrue(p.primitive is EscapePrimitive.ReverseStraight)
        assertEquals(0, (p.primitive as EscapePrimitive.ReverseStraight).outcomeSector)
    }

    @Test
    fun `sector below D_min is hard eliminated and the overlapped move is refused`() {
        val free = freeAll(2000) + (3 to 100)
        val r = refused(plan(observation(free = free)))

        assertEquals("NO_FEASIBLE_PRIMITIVE", r.reason)
        assertFalse(r.sectorVerdicts[3].eligible)
        assertEquals("CLOSER_THAN_MIN_CLEARANCE", r.sectorVerdicts[3].rejectReason)
        assertTrue(r.candidates.all { !it.accepted })
    }

    @Test
    fun `free sector with no echo is clear with saturated distance not zero`() {
        val p = planned(plan(
            observation(free = freeAll(null)),
            settings(distanceWeight = 1.0, adjacentWeight = 1.0),
        ))
        val v = p.sectorVerdicts[0]
        assertTrue(v.eligible)
        assertNull(v.distanceMm)
        assertNull(v.scoreDistanceMm)
        assertEquals(2.0, v.score, 1e-9)
        assertTrue(p.primitive is EscapePrimitive.ReverseStraight)
    }

    @Test
    fun `blocked sector without distance is not guessed and is ineligible`() {
        val result = plan(
            observation(
                free = emptyMap(),
                blocked = (0 until 12).associateWith { 2000 } + (0 to null),
            ),
        )
        val v = refused(result).sectorVerdicts
        assertFalse(v[0].eligible)
        assertEquals("BLOCKED", v[0].rejectReason)
        assertNull(v[0].distanceMm)
    }

    @Test
    fun `all blocked or all unknown refuses with no eligible sector`() {
        val allBlocked = refused(plan(observation(
            free = emptyMap(),
            blocked = (0 until 12).associateWith { 2000 },
        )))
        assertEquals("NO_ELIGIBLE_SECTOR", allBlocked.reason)
        assertTrue(allBlocked.sectorVerdicts.all { !it.eligible })

        val allUnknown = refused(plan(observation(
            free = emptyMap(),
            unknown = (0 until 12).associateWith { null },
        )))
        assertEquals("NO_ELIGIBLE_SECTOR", allUnknown.reason)
        assertTrue(allUnknown.sectorVerdicts.all { !it.eligible })
    }

    @Test
    fun `scan age boundary 600 accepted and 601 refused`() {
        assertTrue(plan(observation(ageMs = 600L)) is EscapePlanResult.Planned)
        val stale = refused(plan(observation(ageMs = 601L)))
        assertEquals("STALE_SCAN", stale.reason)
    }

    @Test
    fun `negative scan age is invalid not stale`() {
        val r = refused(plan(observation(ageMs = -1L)))
        assertEquals("INVALID_SCAN_AGE", r.reason)
    }

    @Test
    fun `invalid sector count duplicate or out of range is refused whole`() {
        val empty = observation(free = freeAll()).let { it.copy(sectors = emptyList()) }
        assertEquals("INVALID_SECTORS", refused(plan(empty)).reason)

        val missing = observation(free = freeAll()).let { it.copy(sectors = it.sectors.dropLast(1)) }
        assertEquals("INVALID_SECTORS", refused(plan(missing)).reason)

        val duplicate = observation(free = freeAll()).let { o ->
            o.copy(sectors = o.sectors.map { it.copy(index = 0) })
        }
        assertEquals("INVALID_SECTORS", refused(plan(duplicate)).reason)

        val outOfRange = observation(free = freeAll()).let { o ->
            o.copy(sectors = o.sectors.mapIndexed { i, s -> if (i == 0) s.copy(index = 12) else s })
        }
        assertEquals("INVALID_SECTORS", refused(plan(outOfRange)).reason)
    }

    @Test
    fun `non finite pose is refused before any sector scoring`() {
        val bad = observation().let {
            it.copy(pose = EscapePose(Double.NaN, 0.0, 0.0))
        }
        assertEquals("INVALID_POSE", refused(plan(bad)).reason)
    }

    @Test
    fun `non finite theta ref is refused`() {
        val bad = refused(plan(observation(), thetaRefDeg = Double.NaN))
        assertEquals("INVALID_THETA_REF", bad.reason)
    }

    @Test
    fun `goal id must be positive and a single step consumes only goalIdStart`() {
        assertEquals("INVALID_GOAL_ID", refused(plan(observation(), goalIdStart = 0)).reason)

        // 单步只消耗 1 个 id，Int.MAX_VALUE 不再溢出。
        val p = planned(plan(observation(), goalIdStart = Int.MAX_VALUE))
        assertEquals(listOf(Int.MAX_VALUE), p.steps.map { it.goalId })
        assertNotNull(EspFiniteGoal.encode(Int.MAX_VALUE, listOf(p.steps.single().step)))
    }

    @Test
    fun `invalid settings are refused with a readable reason`() {
        val base = settings()

        assertEquals("INVALID_SETTINGS",
            refused(plan(observation(), base.copy(escapePwm = 29))).reason)
        assertEquals("INVALID_SETTINGS",
            refused(plan(observation(), base.copy(escapePwm = 141))).reason)
        assertEquals("INVALID_SETTINGS",
            refused(plan(observation(), base.copy(reverseMm = 9))).reason)
        assertEquals("INVALID_SETTINGS",
            refused(plan(observation(), base.copy(exitProbeDistanceMm = 0))).reason)
        assertEquals("INVALID_SETTINGS",
            refused(plan(observation(), base.copy(maxRotationStepDeg = 0.0))).reason)
        assertEquals("INVALID_SETTINGS",
            refused(plan(observation(), base.copy(maxRotationStepDeg = 181.0))).reason)
        assertEquals("INVALID_SETTINGS",
            refused(plan(observation(), base.copy(
                chassis = EscapeChassisGeometry(envelopeMarginMm = 0.0),
            ))).reason)
        assertEquals("INVALID_SETTINGS",
            refused(plan(observation(), base.copy(minEligibleClearanceMm = 150.0))).reason)
        assertEquals("INVALID_SETTINGS",
            refused(plan(observation(), base.copy(
                arcRadiusTier1Mm = 500, arcRadiusTier2Mm = 500,
            ))).reason)
        assertEquals("INVALID_SETTINGS",
            refused(plan(observation(), base.copy(scoreDistanceTruncationMm = 0.0))).reason)
        assertEquals("INVALID_SETTINGS",
            refused(plan(observation(), base.copy(scoreHeadingWeight = -1.0))).reason)
        assertEquals("INVALID_SETTINGS",
            refused(plan(observation(), base.copy(
                chassis = EscapeChassisGeometry(circumscribedRadiusMm = 100.0),
            ))).reason)

        // 固件 kLowPwmCap = 140 是上限本身仍合法。
        assertTrue(plan(observation(), base.copy(escapePwm = 140)) is EscapePlanResult.Planned)
    }

    // ---- goalId 与相对截止 --------------------------------------------------------------------

    @Test
    fun `goal deadline uses budget plus configured margin floor`() {
        val p = planned(plan(
            observation(),
            settings(minDeadlineMs = 1_000, marginMs = 500),
        ))
        val move = p.steps.single()
        assertEquals(5_250L, move.budgetMs)
        assertEquals(5_750L, move.deadlineMsAfterDispatch)
    }

    @Test
    fun `world bearing follows pose heading`() {
        val p = planned(plan(
            observation(headingDeg = 90.0),
            settings(distanceWeight = 1.0, headingWeight = 1.0),
        ))
        assertEquals(90.0, p.sectorVerdicts[0].worldBearingDeg, 1e-9)
        val primitive = p.primitive as EscapePrimitive.ReverseStraight
        assertEquals(90.0, primitive.worldBearingDeg, 1e-9)
    }

    @Test
    fun `same request produces the same plan`() {
        val o = observation(free = freeAll(1000) + (0 to 400), unknown = mapOf(2 to null))
        val s = settings(distanceWeight = 1.0, headingWeight = 1.0)
        assertEquals(plan(o, s, 11), plan(o, s, 11))
    }

    // ---- 单步发射与编码 ------------------------------------------------------------------------

    @Test
    fun `every plan emits exactly one single-segment finite goal`() {
        val rotatePlan = planned(plan(
            observation(free = freeAll(400) + (3 to 2000)),
            settings(distanceWeight = 1.0, headingWeight = 1.0),
        ))
        val arcPlan = planned(plan(
            observation(
                free = mapOf(0 to 400, 1 to 2000, 11 to 2000),
                blocked = (0 until 12)
                    .filter { it != 0 && it != 1 && it != 11 }
                    .associateWith { 3000 },
            ),
            settings(distanceWeight = 1.0, headingWeight = 5.0),
        ))
        val straightPlan = planned(plan(observation()))

        for (p in listOf(rotatePlan, arcPlan, straightPlan)) {
            assertEquals(1, p.steps.size)
            val s = p.steps.single()
            val encoded = EspFiniteGoal.encode(s.goalId, listOf(s.step))
            assertNotNull(encoded)
            assertFalse(encoded!!.startsWith("TASK"))
            assertTrue(
                encoded.startsWith("ROT ") || encoded.startsWith("MOVE ") ||
                    encoded.startsWith("ARC "),
            )
        }
    }

    @Test
    fun `every emitted step is accepted by the existing finite-goal encoder`() {
        val p = planned(plan(observation(), goalIdStart = 99))
        for (step in p.steps) {
            assertNotNull(EspFiniteGoal.encode(step.goalId, listOf(step.step)))
        }

        val rotate = planned(plan(
            observation(free = freeAll(400) + (3 to 2000)),
            settings(distanceWeight = 1.0, headingWeight = 1.0),
            goalIdStart = 7,
        ))
        for (step in rotate.steps) {
            assertNotNull(EspFiniteGoal.encode(step.goalId, listOf(step.step)))
        }
    }
}
