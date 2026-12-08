package dev.mibot.runtime.navigation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * NAV-HTTP/1 解析器的纯 JVM 复核。契约要点：成功取 `nav.*`、失败取 `result/detail`、
 * 未知就是 null 而不是 0、缺 `nav` 是 `BAD_RESPONSE`。
 */
class NavHttpModelTest {

    private fun stateOk(extra: String = ""): String = """
        {"ok":true,"v":"NAV-HTTP/1","nav":{
          "status":"NAVIGATING",
          "pose":{"x":1.25,"y":2.5,"yaw":0.7}, "poseAtMs":1234,
          "map":{"width":40,"height":30,"resolution":0.05,"origin":{"x":-1.0,"y":-1.0},
                 "observedFraction":0.42,"revision":7,"boot":9,"originId":3},
          "path":[{"x":0.3,"y":0.4},{"x":1.1,"y":2.2}],
          "goal":{"x":2.0,"y":3.0},
          "frontier":{"x":5.0,"y":6.0,"cellCount":12,"score":0.8,"reachable":true} $extra
          ,
          "frontierReason":null,
          "blockage":{"status":"CLEAR","blocked":false,"nearestRangeM":null,"halfWindowRad":null},
          "recovery":"CLEAR",
          "lastPlanFailure":{"code":"GOAL_IN_OBSTACLE","detail":"目标在障碍格","atMs":99},
          "navigationAuthority":false
        }}
    """.trimIndent()

    @Test fun `parses a full state snapshot`() {
        val out = NavJson.parseEnvelope(stateOk()) as NavOutcome.Ok
        val nav = out.value
        assertEquals(NavStatus.NAVIGATING, nav.status)
        assertEquals(1.25, nav.pose!!.x, 1e-9)
        assertEquals(0.7, nav.pose!!.yaw, 1e-9)
        assertEquals(40, nav.map!!.width)
        assertEquals(0.05, nav.map!!.resolutionM, 1e-9)
        assertEquals(7L, nav.map!!.revision)
        assertEquals(2, nav.path!!.size)
        assertEquals(2.0, nav.goal!!.x, 1e-9)
        assertEquals(12, nav.frontier!!.cellCount)
        assertEquals("GOAL_IN_OBSTACLE", nav.lastPlanFailure!!.code)
        assertEquals("CLEAR", nav.recovery)
        // navigationAuthority 恒 false：路线只是建议。
        assertEquals(false, nav.navigationAuthority)
    }

    @Test fun `missing or null path stays null instead of an empty list`() {
        val text = """{"ok":true,"v":"NAV-HTTP/1","nav":{"status":"IDLE","path":null,"goal":null,"pose":null}}"""
        val nav = (NavJson.parseEnvelope(text) as NavOutcome.Ok).value
        assertNull(nav.path)
        assertNull(nav.goal)
        assertNull(nav.pose)
        assertEquals(NavStatus.IDLE, nav.status)
    }

    @Test fun `a non-finite pose is dropped rather than reported as zero`() {
        val text = """{"ok":true,"v":"NAV-HTTP/1","nav":{"status":"IDLE","pose":{"x":"oops","y":1,"yaw":0}}}"""
        val nav = (NavJson.parseEnvelope(text) as NavOutcome.Ok).value
        assertNull(nav.pose)
        assertNull(nav.goal)
    }

    @Test fun `an ok false envelope carries the failure code and detail`() {
        val text = """{"ok":false,"v":"NAV-HTTP/1","result":"NO_PLANNER","detail":"本固件没有规划器"}"""
        val failed = NavJson.parseEnvelope(text) as NavOutcome.Failed
        assertEquals("NO_PLANNER", failed.code)
        assertEquals("本固件没有规划器", failed.detail)
    }

    @Test fun `an unknown status is shown as UNKNOWN and not guessed`() {
        val text = """{"ok":true,"v":"NAV-HTTP/1","nav":{"status":"SOMETHING_NEW"}}"""
        val nav = (NavJson.parseEnvelope(text) as NavOutcome.Ok).value
        assertEquals(NavStatus.UNKNOWN, nav.status)
    }

    @Test fun `non json and missing nav both map to BAD_RESPONSE`() {
        val notJson = NavJson.parseEnvelope("not json at all") as NavOutcome.Failed
        assertEquals(NavFailureCodes.BAD_RESPONSE, notJson.code)
        val noNav = NavJson.parseEnvelope("""{"ok":true}""") as NavOutcome.Failed
        assertEquals(NavFailureCodes.BAD_RESPONSE, noNav.code)
    }

    @Test fun `request bodies carry the contract top level fields`() {
        val plan = NavRequestBodies.plan(1.5, 2.5)
        assertTrue(plan.contains("\"x\":1.5"))
        assertTrue(plan.contains("\"y\":2.5"))
        assertEquals("""{"action":"start"}""", NavRequestBodies.explore(NavActions.EXPLORE_START))
        assertEquals("""{"action":"remember"}""", NavRequestBodies.home(NavActions.HOME_REMEMBER))
    }

    @Test fun `missing map origin stays null instead of zero`() {
        val text = """{"ok":true,"v":"NAV-HTTP/1","nav":{"status":"MAPPING",
            "map":{"width":10,"height":8,"resolution":0.05}}}"""
        val map = (NavJson.parseEnvelope(text) as NavOutcome.Ok).value.map!!
        assertNull(map.originXM)
        assertNull(map.originYM)
        assertEquals(0.05, map.resolutionM, 1e-12)
        assertEquals(10, map.width)
        assertEquals(8, map.height)
    }

    @Test fun `a non numeric origin component is unknown and keeps the other axis`() {
        val text = """{"ok":true,"v":"NAV-HTTP/1","nav":{"status":"IDLE",
            "map":{"width":10,"height":8,"resolution":0.05,"origin":{"x":"NaN","y":-1.5}}}}"""
        val map = (NavJson.parseEnvelope(text) as NavOutcome.Ok).value.map!!
        assertNull(map.originXM)
        assertEquals(-1.5, map.originYM!!, 1e-9)
    }

    @Test fun `frontier reachability and blockage are unknown unless the device says so`() {
        val missing = """{"ok":true,"v":"NAV-HTTP/1","nav":{"status":"NAVIGATING",
            "frontier":{"x":1.0,"y":2.0},"blockage":{"status":"UNKNOWN"}}}"""
        val nav = (NavJson.parseEnvelope(missing) as NavOutcome.Ok).value
        // 缺 reachable/blocked 是“设备没报告”，不是“可达/不阻塞”。
        assertNull(nav.frontier!!.reachable)
        assertNull(nav.blockage!!.blocked)

        val explicit = """{"ok":true,"v":"NAV-HTTP/1","nav":{"status":"BLOCKED",
            "frontier":{"x":1.0,"y":2.0,"reachable":false},"blockage":{"status":"BLOCKED","blocked":false}}}"""
        val said = (NavJson.parseEnvelope(explicit) as NavOutcome.Ok).value
        assertEquals(false, said.frontier!!.reachable)
        assertEquals(false, said.blockage!!.blocked)

        val blocked = """{"ok":true,"v":"NAV-HTTP/1","nav":{"status":"BLOCKED",
            "blockage":{"status":"BLOCKED","blocked":true}}}"""
        assertEquals(true, (NavJson.parseEnvelope(blocked) as NavOutcome.Ok).value.blockage!!.blocked)
    }

    @Test fun `device reported navigation authority is flagged but never granted`() {
        val granting = """{"ok":true,"v":"NAV-HTTP/1","nav":{"status":"NAVIGATING",
            "navigationAuthority":true,"path":[{"x":0.1,"y":0.2}]}}"""
        val nav = (NavJson.parseEnvelope(granting) as NavOutcome.Ok).value
        assertEquals(true, nav.reportedNavigationAuthority)
        assertTrue(nav.authorityViolated)
        // 设备写 true 只是被记下来给界面报警，本客户端仍不把路线当驾驶许可。
        assertEquals(false, nav.navigationAuthority)

        val silent = """{"ok":true,"v":"NAV-HTTP/1","nav":{"status":"NAVIGATING"}}"""
        val plain = (NavJson.parseEnvelope(silent) as NavOutcome.Ok).value
        assertNull(plain.reportedNavigationAuthority)
        assertEquals(false, plain.authorityViolated)
        assertEquals(false, plain.navigationAuthority)

        val refusing = """{"ok":true,"v":"NAV-HTTP/1","nav":{"status":"IDLE","navigationAuthority":false}}"""
        val explicit = (NavJson.parseEnvelope(refusing) as NavOutcome.Ok).value
        assertEquals(false, explicit.reportedNavigationAuthority)
        assertEquals(false, explicit.authorityViolated)
    }

    @Test fun `the summary text surfaces a device that claims driving permission`() {
        // 设备真写了 true：界面必须说出来，而不是继续照抄“路线仅建议”让违规无从察觉。
        val granting = """{"ok":true,"v":"NAV-HTTP/1","nav":{"status":"NAVIGATING","navigationAuthority":true}}"""
        val violating = (NavJson.parseEnvelope(granting) as NavOutcome.Ok).value
        assertEquals("设备自报 navigationAuthority=true（违反契约，已忽略）", violating.authorityText())
        // 设备没写或写 false：摘要照旧，且客户端从不因此把路线当驾驶许可。
        assertEquals("navigationAuthority=false（路线仅建议）",
            (NavJson.parseEnvelope("""{"ok":true,"nav":{"status":"IDLE"}}""") as NavOutcome.Ok)
                .value.authorityText())
    }

    @Test fun `a malformed waypoint is dropped instead of becoming the origin`() {
        val text = """{"ok":true,"v":"NAV-HTTP/1","nav":{"status":"NAVIGATING",
            "path":[{"x":0.3},{"y":0.4},{"x":"NaN","y":0.5},{"x":0.7,"y":0.8}]}}"""
        val path = (NavJson.parseEnvelope(text) as NavOutcome.Ok).value.path!!
        // 缺一个坐标的路点整点丢弃；补 0 会给出一个设备从未报告过的原点路点。
        assertEquals(1, path.size)
        assertEquals(0.7, path[0].x, 1e-9)
        assertEquals(0.8, path[0].y, 1e-9)
    }

    @Test fun `a goal or frontier missing a coordinate stays unknown`() {
        val text = """{"ok":true,"v":"NAV-HTTP/1","nav":{"status":"NAVIGATING",
            "goal":{"x":2.0},"frontier":{"x":5.0}}}"""
        val nav = (NavJson.parseEnvelope(text) as NavOutcome.Ok).value
        assertNull(nav.goal)
        assertNull(nav.frontier)
    }

    @Test fun `a map without full geometry stays null rather than zero resolution`() {
        val text = """{"ok":true,"v":"NAV-HTTP/1","nav":{"status":"MAPPING",
            "map":{"width":10,"height":8,"observedFraction":0.5}}}"""
        val nav = (NavJson.parseEnvelope(text) as NavOutcome.Ok).value
        // 缺 resolution 就是没有几何：补 0 会让下游用 0 分辨率算格点。
        assertNull(nav.map)
    }

    @Test fun `a pose with a missing axis is dropped together with its timestamp`() {
        val text = """{"ok":true,"v":"NAV-HTTP/1","nav":{"status":"NAVIGATING","pose":{"x":1.0,"y":2.0}}}"""
        val nav = (NavJson.parseEnvelope(text) as NavOutcome.Ok).value
        assertNull(nav.pose)
        assertNull(nav.poseAtMs)
    }

    @Test fun `status tokens are matched case insensitively and unknown words stay UNKNOWN`() {
        fun status(raw: String) =
            (NavJson.parseEnvelope("""{"ok":true,"nav":{"status":"$raw"}}""") as NavOutcome.Ok).value.status
        assertEquals(NavStatus.NAVIGATING, status("navigating"))
        assertEquals(NavStatus.REPLANNING, status("Replanning"))
        assertEquals(NavStatus.STUCK, status("stuck"))
        assertEquals(NavStatus.UNKNOWN, status("DOCKING"))
        assertEquals(NavStatus.UNKNOWN, status(""))
    }

    @Test fun `blockage and recovery fall back to an explicit unknown token`() {
        val text = """{"ok":true,"v":"NAV-HTTP/1","nav":{"status":"BLOCKED","blockage":{}}}"""
        val nav = (NavJson.parseEnvelope(text) as NavOutcome.Ok).value
        assertEquals("UNKNOWN", nav.blockage!!.status)
        assertNull(nav.blockage!!.blocked)
        assertEquals("UNKNOWN", nav.recovery)
    }
}
