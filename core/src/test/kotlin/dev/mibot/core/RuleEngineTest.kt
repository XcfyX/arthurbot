package dev.mibot.core

import dev.mibot.core.rules.RuleEngine
import dev.mibot.core.skills.*
import dev.mibot.core.state.*
import kotlin.math.PI
import kotlin.test.*

/**
 * Adversarial coverage for the deterministic command parser (BATCH02-B).
 *
 * Contract-risk gaps are explicitly named observed-behavior regressions.
 * Proposed semantics remain in stop-semantics-followup.md; these assertions do not accept the gaps.
 */
class RuleEngineTest {
    private val rules = RuleEngine()

    // 1. Chinese numerals, decimals and 「两/〇」
    @Test fun chineseNumeralsAndDecimalsParseToNumbers() {
        assertEquals(10.0, RuleEngine.parseNumber("十"))
        assertEquals(15.0, RuleEngine.parseNumber("十五"))
        assertEquals(27.0, RuleEngine.parseNumber("二十七"))
        assertEquals(102.0, RuleEngine.parseNumber("一百零二"))
        assertEquals(1024.0, RuleEngine.parseNumber("一千零二十四"))
        assertEquals(2300.0, RuleEngine.parseNumber("两千三百"))
        assertEquals(2.0, RuleEngine.parseNumber("两"))
        assertEquals(0.0, RuleEngine.parseNumber("〇"))
        assertEquals(0.0, RuleEngine.parseNumber("零"))
        assertEquals(30.5, RuleEngine.parseNumber("三十点五"))
        assertEquals(0.5, RuleEngine.parseNumber("零点五"))
        assertEquals(3.14, RuleEngine.parseNumber("三点一四"))
        assertEquals(100.0, RuleEngine.parseNumber("100"))
        assertEquals(0.3, RuleEngine.parseNumber("0.3"))
    }

    // 1. centimetre / metre conversion for every accepted unit spelling
    @Test fun distanceUnitsConvertToSiMetres() {
        val cases = mapOf(
            "前进三十厘米" to 0.3,
            "前进三十厘米。" to 0.3,
            "往前走30厘米。" to 0.3,
            "前进0.3米" to 0.3,
            "前进零点三米" to 0.3,
            "向前走三十公分" to 0.3,
            "前进30cm" to 0.3,
            "前进30CM" to 0.3,
            "前进三十点五厘米" to 0.305,
            "前进一米" to 1.0,
            "前进一百厘米" to 1.0,
            "前进1m" to 1.0,
        )
        for ((text, expected) in cases) {
            assertEquals(expected, (rules.match(text)!!.skills.single() as Skill.Move).distanceM, 1e-9, text)
        }
    }

    @Test fun backwardsCommandsUseNegativeDistance() {
        for (text in listOf("后退十厘米", "退后十厘米", "向后退十厘米", "往后退十厘米", "向后十厘米", "后退0.1米", "后退一米")) {
            assertTrue((rules.match(text)!!.skills.single() as Skill.Move).distanceM < 0, text)
        }
        assertEquals(-0.1, (rules.match("后退十厘米")!!.skills.single() as Skill.Move).distanceM, 1e-9)
        assertEquals(-1.0, (rules.match("后退一米")!!.skills.single() as Skill.Move).distanceM, 1e-9)
    }

    // 1. left/right rotation sign convention (left positive, right negative) — frozen by
    // docs/CONTROL_ACTION_LAYER.md and the existing RuntimeSafetyTest regression.
    @Test fun leftRightRotationSignsFollowContract() {
        assertEquals(PI / 2, (rules.match("左转九十度")!!.skills.single() as Skill.Rotate).angleRad, 1e-9)
        assertEquals(-PI / 2, (rules.match("右转九十度")!!.skills.single() as Skill.Rotate).angleRad, 1e-9)
        assertEquals(PI / 2, (rules.match("向左转九十度")!!.skills.single() as Skill.Rotate).angleRad, 1e-9)
        assertEquals(-PI / 2, (rules.match("往右转九十度")!!.skills.single() as Skill.Rotate).angleRad, 1e-9)
        assertEquals(PI / 2, (rules.match("左旋转九十度")!!.skills.single() as Skill.Rotate).angleRad, 1e-9)
        assertEquals(PI / 2, (rules.match("左转90°")!!.skills.single() as Skill.Rotate).angleRad, 1e-9)
        assertEquals(-PI, (rules.match("右转一百八十度")!!.skills.single() as Skill.Rotate).angleRad, 1e-9)
        assertEquals(PI / 6, (rules.match("左转三十度")!!.skills.single() as Skill.Rotate).angleRad, 1e-9)
    }

    // 2. numbers that cannot be parsed, extreme values and invalid units
    @Test fun unparseableNumbersReturnNull() {
        assertNull(RuleEngine.parseNumber(""))
        assertNull(RuleEngine.parseNumber("abc"))
        assertNull(RuleEngine.parseNumber("点"))
        assertNull(RuleEngine.parseNumber("十点"))
        assertNull(RuleEngine.parseNumber("零点"))
        assertNull(RuleEngine.parseNumber("NaN"))
        assertNull(RuleEngine.parseNumber("Infinity"))
        assertNull(RuleEngine.parseNumber("1e400"))
        assertNull(RuleEngine.parseNumber("三点五十"))
    }

    @Test fun hugeChineseNumeralsStayFiniteInsteadOfWrapping() {
        // Historical regression (docs/QA_SAFETY_GATE.md S-05): Int accumulation wrapped
        // 4294967326 into 30, turning an oversized distance into a valid 0.3 m motion.
        assertEquals(4_294_967_326.0, RuleEngine.parseNumber("四二九四九六七三二六"))
        val overflowing = RuleEngine.parseNumber("九".repeat(400))
        assertTrue(overflowing == null || overflowing.isFinite(), "oversized Chinese numeral must not wrap")
        val oversized = rules.match("前进四二九四九六七三二六厘米")!!.skills.single() as Skill.Move
        assertTrue(oversized.distanceM > 1.0, "oversized distance must stay out of the executable 0.01-1 m band")
    }

    @Test fun invalidUnitsAndUnparseableNumbersRejectTheWholeCommand() {
        assertNull(rules.match("前进三十磅"))
        assertNull(rules.match("前进三十厘"))
        assertNull(rules.match("前进三十公里"))
        assertNull(rules.match("前进三十毫米"))
        assertNull(rules.match("前进米"))
        assertNull(rules.match("前进abc米"))
        assertNull(rules.match("前进"))
        assertNull(rules.match("左转"))
        assertNull(rules.match("随便走走"))
        // Two motion clauses separated by a connective are a supported sequence now (AI motion input),
        // not a refused mixed command. The whole sentence still has to parse: see the negative cases
        // below and in MotionSequenceTest.
        assertEquals(2, rules.match("前进30厘米再右转90度")!!.skills.size)
        assertEquals(2, rules.match("前进30厘米然后前进30厘米")!!.skills.size)
        assertNull(rules.match("前进30厘米然后吃苹果"))
        assertNull(rules.match("前进30厘米然后后退"))
    }

    // 3. STOP recognition
    @Test fun stopPhrasesAreRecognized() {
        for (text in listOf("stop", "STOP", "Stop!", "停止", "停止。", "别动", "不要动", "急停",
                "紧急停止", "请停", "马上停", "立刻停", "立即停", "停下来", "先停一下", "请不要动",
                "急 停", "停 止")) {
            assertTrue(rules.isStop(text), text)
        }
    }

    @Test fun ordinaryCommandsAreNotMistakenForStop() {
        for (text in listOf("前进三十厘米", "往左转九十度", "后退一米", "模拟探索", "你还有多少电", "请前进三十厘米")) {
            assertFalse(rules.isStop(text), text)
        }
    }

    // 3. The start-anchored 「停」 fence is deliberate: a negative phrase that merely CONTAINS
    // 停/停下来 must NOT become STOP, otherwise "don't stop" would invert into STOP.
    @Test fun negativePhrasesContainingStopCharactersAreNotStop() {
        for (text in listOf("别停", "不要停下来", "别停下来", "不停地走")) {
            assertFalse(rules.isStop(text), text)
        }
    }

    // 5. STOP must win when the same sentence also carries a motion instruction
    @Test fun stopBeatsMotionInTheSameSentence() {
        for (text in listOf("前进三十厘米然后停止", "停止前进三十厘米", "右转九十度然后停止", "别动，前进三十厘米",
                "前进三十厘米后急停", "stop 前进三十厘米", "STOP 前进三十厘米", "前进三十厘米然后别动")) {
            assertEquals(Skill.Stop, rules.match(text)!!.skills.single(), text)
        }
        assertEquals("priority_stop", rules.match("停止")!!.reason)
    }

    // 4. unsupported mechanical capability becomes a bounded Speak response
    @Test fun unsupportedMechanicalCapabilityStaysAtBoundary() {
        for (text in listOf("帮我拿一下桌上的杯子。", "抓取那个球", "递给我", "搬走箱子", "爬上楼梯", "下楼", "用机械臂抓东西")) {
            val result = rules.match(text)!!
            assertEquals("capability_boundary", result.reason, text)
            assertTrue((result.skills.single() as Skill.Speak).text.contains("没有机械臂"), text)
        }
        // STOP still outranks the capability boundary.
        assertEquals(Skill.Stop, rules.match("停止抓取")!!.skills.single())
    }

    // 6. ordinary commands must not be falsely rejected
    @Test fun ordinaryCommandsAreNotFalselyRejected() {
        assertEquals(0.3, (rules.match("前进三十厘米")!!.skills.single() as Skill.Move).distanceM, 1e-9)
        assertEquals(PI / 2, (rules.match("往左转九十度")!!.skills.single() as Skill.Rotate).angleRad, 1e-9)
        assertEquals(-1.0, (rules.match("后退一米")!!.skills.single() as Skill.Move).distanceM, 1e-9)
        assertEquals(0.3, (rules.match("请前进三十厘米")!!.skills.single() as Skill.Move).distanceM, 1e-9)
        assertEquals(0.3, (rules.match("麻烦前进三十厘米")!!.skills.single() as Skill.Move).distanceM, 1e-9)
        assertEquals(PI / 2, (rules.match("请往左转九十度")!!.skills.single() as Skill.Rotate).angleRad, 1e-9)
    }

    // 7. explicit mock + observation command paths
    @Test fun explicitMockCommandsMapToSkills() {
        assertEquals(Skill.Explore, rules.match("模拟探索")!!.skills.single())
        assertEquals(Skill.BackAway(), rules.match("模拟后退一步")!!.skills.single())
    }

    @Test fun namedMockNavigationNeverInventsCoordinates() {
        assertTrue((rules.match("模拟去桌边")!!.skills.single() as Skill.Speak).text.contains("没有这个地点"))
        val location = NavLocation("桌边", .2, .1)
        val known = WorldState(navigation = NavigationInfo(lastKnownTargets = listOf(NavTarget("desk", "桌边", location))))
        assertEquals(Skill.GoTo(location), rules.match("模拟去桌边", known)!!.skills.single())
        assertTrue((rules.match("模拟去未知地", known)!!.skills.single() as Skill.Speak).text.contains("没有这个地点"))
        val unsimulated = NavLocation("桌边", .2, .1, simulated = false)
        val notSimulated = WorldState(navigation = NavigationInfo(lastKnownTargets = listOf(NavTarget("desk", "桌边", unsimulated))))
        assertTrue((rules.match("模拟去桌边", notSimulated)!!.skills.single() as Skill.Speak).text.contains("没有这个地点"))
        // The mock path must never weaken STOP.
        assertEquals(Skill.Stop, rules.match("模拟去桌边然后停止", known)!!.skills.single())
    }

    @Test fun observationQueriesMapToRuntimeReports() {
        assertEquals(Skill.ReportBattery, rules.match("你还有多少电？")!!.skills.single())
        assertEquals(Skill.ReportBattery, rules.match("电量还剩多少")!!.skills.single())
        assertEquals(Skill.ReportRecent, rules.match("刚才做了什么")!!.skills.single())
        assertEquals(Skill.ReportRecent, rules.match("你之前做过什么")!!.skills.single())
    }

    @Test fun reasonLabelsStayStableForJournalEvidence() {
        assertEquals("si_move", rules.match("前进三十厘米")!!.reason)
        assertEquals("si_rotate", rules.match("左转九十度")!!.reason)
        assertEquals("priority_stop", rules.match("停止")!!.reason)
        assertEquals("capability_boundary", rules.match("拿东西")!!.reason)
        assertEquals("explicit_mock_explore", rules.match("模拟探索")!!.reason)
        assertEquals("explicit_mock_back_away", rules.match("模拟后退一步")!!.reason)
        assertEquals("known_mock_location", rules.match("模拟去桌边")!!.reason)
        assertEquals("observed_phone_battery", rules.match("电量")!!.reason)
        assertEquals("recent_runtime_memory", rules.match("刚才")!!.reason)
    }

    // Known limitations remain proposals in stop-semantics-followup.md, not skipped acceptance tests.
    @Test fun observedTrailingBareStopFallsThroughToBrain() {
        for (text in listOf("前进三十厘米然后停", "前进三十厘米停下来", "前进三十厘米然后停下")) {
            assertFalse(rules.isStop(text), text)
            assertNull(rules.match(text), text)
        }
    }

    @Test fun observedQuestionsStartingWithTingCancelAsStop() {
        for (text in listOf("停车场在哪", "停了多久了", "停下来的时候你会怎样")) {
            assertTrue(rules.isStop(text), text)
            assertEquals(Skill.Stop, rules.match(text)!!.skills.single(), text)
        }
    }

    @Test fun observedPolitenessPrefixesDifferAcrossVerbs() {
        assertEquals(0.3, (rules.match("麻烦前进三十厘米")!!.skills.single() as Skill.Move).distanceM, 1e-9)
        assertNull(rules.match("麻烦左转九十度"))
        assertNull(rules.match("先走一米"))
        assertFalse(rules.isStop("麻烦停一下"))
        assertNull(rules.match("麻烦停一下"))
    }

    @Test fun observedIdeographicSpaceAndAsciiPeriodAreRejected() {
        assertNull(rules.match("前进\u3000三十厘米"))
        assertNull(rules.match("前进30厘米."))
    }

    @Test fun observedZeroMagnitudeStillReachesExecutionValidation() {
        assertEquals(0.0, (rules.match("前进零米")!!.skills.single() as Skill.Move).distanceM)
        assertEquals(0.0, (rules.match("左转零度")!!.skills.single() as Skill.Rotate).angleRad)
    }
}
