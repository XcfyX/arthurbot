package dev.mibot.core.personality

import dev.mibot.core.state.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class PersonalityAgentTest {

    @Test
    fun `body situation detector identifies lifted, confined, charging and desk vs ground`() {
        val detector = BodySituationDetector()

        // 默认未开启地面自由模式 → 桌面模式禁轮动
        val desk = detector.evaluate(BodySensorSnapshot(floorModeEnabled = false), nowMs = 1_000)
        assertEquals(BodySituation.NORMAL_DESK, desk.situation)
        assertFalse(desk.allowAutonomousWheelMotion)
        assertTrue(desk.allowAutonomousGimbal)

        // 开启地面自由模式 → 允许自主轮动
        val ground = detector.evaluate(BodySensorSnapshot(floorModeEnabled = true), nowMs = 2_000)
        assertEquals(BodySituation.NORMAL_GROUND, ground.situation)
        assertTrue(ground.allowAutonomousWheelMotion)

        // 被抱起/大倾角 → 立即紧急中断 + 锁轮 + LIFTED_PANIC
        val lifted = detector.evaluate(
            BodySensorSnapshot(pitchDeg = 28.0, floorModeEnabled = true),
            nowMs = 3_000,
        )
        assertEquals(BodySituation.LIFTED_OR_TILTED, lifted.situation)
        assertFalse(lifted.allowAutonomousWheelMotion)
        assertEquals(FaceExpression.LIFTED_PANIC, lifted.instinctExpression)
        assertTrue(lifted.urgentInterrupt)

        // 刚放稳 1 秒仍在防抖窗口内，不立即解锁
        val settling = detector.evaluate(
            BodySensorSnapshot(pitchDeg = 1.0, rollDeg = 0.5, floorModeEnabled = true),
            nowMs = 4_000,
        )
        assertEquals(BodySituation.LIFTED_OR_TILTED, settling.situation)

        // 放稳超过 2.5 秒恢复地面自由活动
        val recovered = detector.evaluate(
            BodySensorSnapshot(pitchDeg = 1.0, rollDeg = 0.5, floorModeEnabled = true),
            nowMs = 6_600,
        )
        assertEquals(BodySituation.NORMAL_GROUND, recovered.situation)

        // 雷达 360° 绝大多数扇区 < 250mm → 被包起来/盖住
        val confinedBins = List(90) { if (it < 72) 150 else 800 }
        val confined = detector.evaluate(
            BodySensorSnapshot(lidarBinsMm = confinedBins, floorModeEnabled = true),
            nowMs = 8_000,
        )
        assertEquals(BodySituation.CONFINED_OR_COVERED, confined.situation)
        assertEquals(FaceExpression.BLIND_OBSCURED, confined.instinctExpression)
        assertFalse(confined.allowAutonomousWheelMotion)
        assertTrue(confined.urgentInterrupt)
    }

    @Test
    fun `personality store evolves gradually, persists json, and checks night quiet hours`() {
        val store = PersonalityStore()
        val beforeCuriosity = store.snapshot().traits.curiosity
        // 单次幅度超 ±0.05 会被自动限幅
        store.evolve(
            traitDeltas = mapOf("curiosity" to 0.50, "wit" to 0.03),
            newQuirk = "发现新东西时会先歪头哼一声",
            userNickname = "阿辰",
            nowMs = 10_000,
        )
        assertEquals(beforeCuriosity + 0.05, store.snapshot().traits.curiosity, 1e-6)
        assertEquals("阿辰", store.snapshot().userNickname)
        assertTrue(store.snapshot().quirks.contains("发现新东西时会先歪头哼一声"))

        store.remember(MemoryCategory.PLACE_OR_ITEM, "书桌旁边放着咖啡机", importance = 4, nowMs = 10_500)
        store.remember(MemoryCategory.USER_FACT, "主人喜欢晚上写代码", importance = 5, nowMs = 11_000)

        val json = store.toJson()
        val restored = PersonalityStore()
        assertTrue(restored.loadFromJson(json))
        assertEquals(2, restored.snapshot().memories.size)
        val recalled = restored.recall("咖啡机", limit = 1)
        assertEquals("书桌旁边放着咖啡机", recalled.first().content)

        val quiet = NightQuietHours(enabled = true, startHour = 23, endHour = 8)
        assertTrue(quiet.isQuietAt(23))
        assertTrue(quiet.isQuietAt(2))
        assertTrue(quiet.isQuietAt(7))
        assertFalse(quiet.isQuietAt(8))
        assertFalse(quiet.isQuietAt(15))
    }

    @Test
    fun `dynamic skill engine validates self-created skills and stores feature wishes`() {
        val engine = DynamicSkillEngine()
        val invalidGimbal = SelfCreatedSkill(
            id = "bad_gimbal",
            name = "越界转头",
            description = "测试拒绝超限偏航角",
            steps = listOf(SkillStep(AtomicStepKind.GIMBAL_YAW, numberValue = 135.0)),
        )
        assertTrue(engine.upsertSkill(invalidGimbal, 1_000) is SkillUpsertResult.Rejected)

        val goodSkill = SelfCreatedSkill(
            id = "happy_spin",
            name = "开心打招呼",
            description = "看到主人回来眨眼并轻转云台问好",
            trigger = SkillTrigger(kind = SkillTriggerKind.ON_PERSON_RETURN, cooldownSeconds = 120),
            steps = listOf(
                SkillStep(AtomicStepKind.EXPRESSION, expression = FaceExpression.PLAYFUL_WINK),
                SkillStep(AtomicStepKind.GIMBAL_YAW, numberValue = 20.0),
                SkillStep(AtomicStepKind.SPEAK, text = "你回来啦！我刚刚巡逻了一圈！"),
            ),
        )
        assertTrue(engine.upsertSkill(goodSkill, 2_000) is SkillUpsertResult.Accepted)
        val matched = engine.matchAutoTrigger(
            situation = BodySituation.NORMAL_GROUND,
            personReturned = true,
            hourOfDay = 18,
            bored = false,
            nowMs = 3_000,
        )
        assertNotNull(matched)
        assertEquals("happy_spin", matched.id)

        val wish = engine.proposeFeatureWish(
            title = "实时天气查询",
            motivation = "想在主人出门前提醒带伞",
            desiredCapability = "联网查询当地未来6小时天气的工具",
            nowMs = 4_000,
        )
        assertNotNull(wish)
        val reloaded = DynamicSkillEngine()
        assertTrue(reloaded.loadFromJson(engine.toJson()))
        assertEquals(1, reloaded.snapshot().skills.size)
        assertEquals(1, reloaded.snapshot().wishes.size)
    }

    @Test
    fun `autonomous mind loop runs continuous steps until done then waits model-specified wake time`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var fakeNow = 100_000L
        val store = PersonalityStore()
        val skills = DynamicSkillEngine()
        val detector = BodySituationDetector()

        val spoken = mutableListOf<String>()
        val executed = mutableListOf<AgentAction>()
        val requests = mutableListOf<AgentTurnRequest>()

        val cloudBrain = object : PersonalityBrainClient {
            override val name = "opendesign:deepseek-v4.1-flash-eco"
            override suspend fun decide(request: AgentTurnRequest): AgentTurnDecision {
                requests += request
                return when (request.continuousStepIndex) {
                    0 -> AgentTurnDecision(
                        thought = "先过去看看书桌那边有什么新东西",
                        speech = "我去书桌那边瞧瞧！",
                        expression = FaceExpression.CURIOUS,
                        actions = listOf(AgentAction.MoveCm(40.0), AgentAction.ObserveScene("看看桌上")),
                        continueAfterActions = true,
                    )
                    else -> AgentTurnDecision(
                        thought = "看完啦，没啥大事，我先在这儿发呆 180 秒",
                        speech = "看完了，就是个水杯，我先歇三分钟。",
                        expression = FaceExpression.PROUD_BEAM,
                        actions = emptyList(),
                        continueAfterActions = false,
                        nextWakeSeconds = 180,
                        memoryUpdates = listOf(MemoryWrite(MemoryCategory.PLACE_OR_ITEM, "书桌上有个水杯", 3)),
                    )
                }
            }
        }

        val actuator = object : PersonalityActuator {
            override suspend fun setExpression(expression: FaceExpression, holdMs: Long) {}
            override suspend fun speak(text: String, whisper: Boolean): Boolean {
                spoken += text
                return true
            }
            override suspend fun executeAction(action: AgentAction): ActionExecutionReport {
                executed += action
                return ActionExecutionReport(action.toString(), true, "ok")
            }
        }

        val loop = AutonomousMindLoop(
            scope = this,
            personalityStore = store,
            skillEngine = skills,
            situationDetector = detector,
            cloudBrain = cloudBrain,
            offlineBrain = OfflinePersonalityFallback(),
            actuator = actuator,
            worldProvider = { WorldState(phone = PhoneInfo(networkAvailable = true)) },
            sensorProvider = { BodySensorSnapshot(floorModeEnabled = true) },
            nowMs = { fakeNow },
            hourOfDayProvider = { 14 },
        )

        val job = loop.onUserMessage("去书桌看看")
        job.join()

        // 验证：连续执行 2 步（第 1 步动作完成后立刻以 CONTINUATION 调第 2 步），之后停下并定 180 秒后醒来
        assertEquals(2, requests.size)
        assertEquals(MindTriggerKind.USER_MESSAGE, requests[0].trigger)
        assertEquals(MindTriggerKind.CONTINUATION, requests[1].trigger)
        assertEquals(2, executed.size)
        assertEquals(2, spoken.size)
        assertEquals(fakeNow + 180_000L, loop.status.value.nextWakeAtMs)
        assertEquals(1, store.snapshot().memories.size)

        // 验证：180 秒后自动触发 SELF_WAKE
        fakeNow += 180_000L
        advanceTimeBy(180_000L)
        runCurrent()
        assertTrue(requests.size >= 3)
        assertEquals(MindTriggerKind.SELF_WAKE, requests[2].trigger)
        loop.stopAll()
    }

    @Test
    fun `offline failover and night quiet mode work cleanly`() = runTest {
        val store = PersonalityStore()
        val skills = DynamicSkillEngine()
        val detector = BodySituationDetector()
        val spoken = mutableListOf<Pair<String, Boolean>>()

        val failingCloud = object : PersonalityBrainClient {
            override val name = "opendesign:deepseek-v4.1-flash-eco"
            override suspend fun decide(request: AgentTurnRequest): AgentTurnDecision {
                throw RuntimeException("timeout")
            }
        }

        val actuator = object : PersonalityActuator {
            override suspend fun setExpression(expression: FaceExpression, holdMs: Long) {}
            override suspend fun speak(text: String, whisper: Boolean): Boolean {
                spoken += text to whisper
                return true
            }
            override suspend fun executeAction(action: AgentAction) = ActionExecutionReport(action.toString(), true, "ok")
        }

        val loop = AutonomousMindLoop(
            scope = this,
            personalityStore = store,
            skillEngine = skills,
            situationDetector = detector,
            cloudBrain = failingCloud,
            offlineBrain = OfflinePersonalityFallback(),
            actuator = actuator,
            worldProvider = { WorldState(phone = PhoneInfo(networkAvailable = false)) },
            sensorProvider = { BodySensorSnapshot(pitchDeg = 30.0, floorModeEnabled = true) },
            nowMs = { 50_000L },
            hourOfDayProvider = { 15 },
        )

        loop.onUserMessage("你怎么了").join()
        assertEquals("offline-local", loop.status.value.activeProvider)
        assertTrue(spoken.any { it.first.contains("悬空") })

        // 晚间勿扰（23点）：主动发声与唤醒被抑制，但用户主动说话仍以 whisper=true 回应
        spoken.clear()
        val nightLoop = AutonomousMindLoop(
            scope = this,
            personalityStore = store,
            skillEngine = skills,
            situationDetector = BodySituationDetector(),
            cloudBrain = object : PersonalityBrainClient {
                override val name = "opendesign"
                override suspend fun decide(request: AgentTurnRequest) = AgentTurnDecision(
                    thought = "晚上了小声回一句",
                    speech = "我在呢，早点睡呀。",
                    actions = listOf(AgentAction.MoveCm(30.0)),
                    nextWakeSeconds = 120,
                )
            },
            offlineBrain = OfflinePersonalityFallback(),
            actuator = actuator,
            worldProvider = { WorldState(phone = PhoneInfo(networkAvailable = true)) },
            sensorProvider = { BodySensorSnapshot(floorModeEnabled = true) },
            nowMs = { 60_000L },
            hourOfDayProvider = { 23 },
        )
        nightLoop.onUserMessage("还在吗").join()
        assertEquals(1, spoken.size)
        assertTrue(spoken.first().second) // whisper = true
        loop.stopAll()
        nightLoop.stopAll()
    }

    @Test
    fun `multimodal low obstacles project onto temporary map overlay so navigation routes around instead of refusing`() = runTest {
        val store = PersonalityStore()
        val skills = DynamicSkillEngine()
        val detector = BodySituationDetector()
        val visualMap = VisualObstacleMap()
        val executed = mutableListOf<AgentAction>()
        var sawCameraFrame: String? = null

        val parsed = AgenticBrainProtocol.parseDecision(
            """
            {
              "thought": "前方 0.8 米处地上有拖鞋，标进地图让导航绕过去",
              "speech": "我看到前面地上有拖鞋啦，我绕过去找书桌！",
              "expression": "NAV_CAUTIOUS",
              "lowObstacles": [
                {"label": "白色拖鞋", "centerX": 0.50, "bottomY": 0.72, "estimatedDistanceM": 0.80, "radiusM": 0.12}
              ],
              "actions": [
                {"type": "gimbal_scan"},
                {"type": "goto_landmark", "name": "书桌"},
                {"type": "gimbal_recenter"}
              ],
              "continueAfterActions": false,
              "nextWakeSeconds": 90
            }
            """.trimIndent(),
        )
        assertEquals(1, parsed.lowObstacles.size)
        assertEquals("白色拖鞋", parsed.lowObstacles.first().label)

        val loop = AutonomousMindLoop(
            scope = this,
            personalityStore = store,
            skillEngine = skills,
            situationDetector = detector,
            cloudBrain = object : PersonalityBrainClient {
                override val name = "opendesign:deepseek-v4.1-flash-eco"
                override suspend fun decide(request: AgentTurnRequest): AgentTurnDecision {
                    sawCameraFrame = request.cameraFrameJpegBase64
                    return parsed
                }
            },
            offlineBrain = OfflinePersonalityFallback(),
            actuator = object : PersonalityActuator {
                override suspend fun setExpression(expression: FaceExpression, holdMs: Long) {}
                override suspend fun speak(text: String, whisper: Boolean) = true
                override suspend fun executeAction(action: AgentAction): ActionExecutionReport {
                    executed += action
                    return ActionExecutionReport(action.toString(), true, "ok")
                }
            },
            worldProvider = { WorldState(phone = PhoneInfo(networkAvailable = true)) },
            sensorProvider = { BodySensorSnapshot(floorModeEnabled = true) },
            cameraFrameProvider = { "FAKE_JPEG_BASE64_DATA" },
            visualObstacleMap = visualMap,
            nowMs = { 70_000L },
            hourOfDayProvider = { 16 },
        )

        loop.onUserMessage("去书桌看看").join()
        assertEquals("FAKE_JPEG_BASE64_DATA", sawCameraFrame)
        // 验证：低矮障碍物已投影到 VisualObstacleMap，但 GotoLandmark 照常放行（交给 A* 绕行），绝不粗暴拒绝！
        val active = visualMap.activeObstacles(70_000L)
        assertEquals(1, active.size)
        assertTrue(active.first().worldXM in 0.4..1.2)
        assertTrue(executed.contains(AgentAction.GotoLandmark("书桌")))
        assertTrue(executed.contains(AgentAction.GimbalScan))
        assertTrue(executed.contains(AgentAction.GimbalRecenter))

        // 验证：叠加到 OccupancyGrid 副本后，拖鞋位置变成占用格，但原雷达图完全未被修改
        val baseGrid = dev.mibot.core.navigation.mapping.OccupancyGrid(
            width = 80, height = 80, resolutionM = 0.05, originXM = -2.0, originYM = -2.0,
        )
        val cell = baseGrid.worldToCell(active.first().worldXM, active.first().worldYM)!!
        assertEquals(dev.mibot.core.navigation.mapping.GridCellState.UNKNOWN, baseGrid.stateAt(cell.x, cell.y))
        val overlaid = visualMap.overlayOnto(baseGrid, 70_000L)
        assertEquals(dev.mibot.core.navigation.mapping.GridCellState.OCCUPIED, overlaid.stateAt(cell.x, cell.y))
        assertEquals(dev.mibot.core.navigation.mapping.GridCellState.UNKNOWN, baseGrid.stateAt(cell.x, cell.y))
        loop.stopAll()
    }

    @Test
    fun `chinese bigram recall, fuzzy dedup, drives, semantic map, reminders and wechat protocol parsing work`() {
        val store = PersonalityStore()
        val now = 1_000_000L
        store.remember(MemoryCategory.PLACE_OR_ITEM, "书桌左边放着主人的黑色保温水杯", importance = 3, nowMs = now)
        // 近似重复表述应被 2-gram 模糊去重归并而非新增一条
        store.remember(MemoryCategory.PLACE_OR_ITEM, "书桌左边放着主人的黑色保温水杯呀", importance = 4, nowMs = now + 5_000L)
        assertEquals(1, store.snapshot().memories.size)
        assertEquals(4, store.snapshot().memories.first().importance)

        store.remember(MemoryCategory.USER_FACT, "主人周末喜欢在宿舍折腾机器人", importance = 5, nowMs = now + 6_000L)
        val recalled = store.recall("帮我找找黑色水杯放哪了", limit = 1, nowMs = now + 10_000L)
        assertTrue(recalled.first().content.contains("保温水杯"))

        // 连续内驱力演化
        val beforeLonely = store.snapshot().drives.loneliness
        store.tickDrives(now + 10_000L, personVisible = false, charging = false)
        store.tickDrives(now + 60 * 60_000L, personVisible = false, charging = false)
        assertTrue(store.snapshot().drives.loneliness > beforeLonely)
        store.noteUserInteraction(now + 61 * 60_000L)
        assertTrue(store.snapshot().drives.loneliness < 0.35)

        // 视觉语义地图投影与过期
        val semMap = SemanticObjectMap()
        semMap.recordObservations(
            observations = listOf(SemanticObjectObservation("保温杯", "书桌边", 1.0, 0.5, CameraChoice.FRONT)),
            robotXM = 0.0, robotYM = 0.0, robotYawRad = 0.0, gimbalYawDeg = 0.0, nowMs = now,
        )
        assertEquals(1, semMap.activeEntries(now + 1_000L).size)
        assertTrue(semMap.activeEntries(now + SemanticObjectEntry.DEFAULT_TTL_MS + 10_000L).isEmpty())

        // 解析微信主动发消息、提醒、天气、语义物体与跨轮意图
        val parsed = AgenticBrainProtocol.parseDecision(
            """
            {
              "thought": "主人好久没说话，给他发条微信顺便定个提醒",
              "speech": null,
              "expression": "PLAYFUL_WINK",
              "actions": [
                {"type":"send_wechat_message","text":"想你啦，宿舍一切正常！","camera":"front","priority":"normal"},
                {"type":"set_reminder","delayMinutes":30,"message":"记得喝水","notifyWechat":true},
                {"type":"get_weather","city":"北京"}
              ],
              "semanticObjects": [{"label":"保温杯","note":"书桌左侧","estimatedDistanceM":0.8,"centerX":0.4}],
              "pendingIntent": "等会儿再去门口转一圈",
              "continueAfterActions": false,
              "nextWakeSeconds": 45
            }
            """.trimIndent(),
        )
        assertEquals(3, parsed.actions.size)
        assertTrue(parsed.actions[0] is AgentAction.SendWechatMessage)
        assertTrue(parsed.actions[1] is AgentAction.SetReminder)
        assertTrue(parsed.actions[2] is AgentAction.GetWeather)
        assertEquals(1, parsed.semanticObjects.size)
        assertEquals("等会儿再去门口转一圈", parsed.pendingIntent)
    }

    @Test
    fun `streaming speech extractor, offline intent router, user rules, sleep consolidation and feedback work`() {
        // 1. 流式 JSON 首句抢跑提取
        val sentences = mutableListOf<String>()
        val ext = StreamingSpeechExtractor { sentences += it }
        val streamChunks = listOf(
            "{\"spe",
            "ech\":\"主",
            "人早上好呀！今",
            "天宿舍很安静。",
            "要不要巡检一下？\",",
            "\"thought\":\"打招呼\"}",
        )
        streamChunks.forEach { ext.feed(it) }
        ext.finish()
        assertEquals(3, sentences.size)
        assertEquals("主人早上好呀！", sentences[0])
        assertEquals("今天宿舍很安静。", sentences[1])
        assertEquals("要不要巡检一下？", sentences[2])

        // 2. 持久化 UserRule + 注入 System Prompt + 睡眠整理 + 隐式反馈
        val store = PersonalityStore()
        val now = 2_000_000L
        assertNotNull(store.addUserRule("晚上十点半之后不要大声说话", now))
        assertTrue(AgenticBrainProtocol.buildSystemPrompt(store.snapshot(), false).contains("晚上十点半之后不要大声说话"))
        store.remember(MemoryCategory.EPISODE, "上午巡逻看到了快递盒", 3, now)
        store.remember(MemoryCategory.EPISODE, "中午主人回宿舍喝水", 3, now + 1000)
        store.remember(MemoryCategory.EPISODE, "下午在窗边晒了会儿太阳", 3, now + 2000)
        val diary = store.consolidateEpisodes("2026-12-08", now + 3000)
        assertNotNull(diary)
        assertEquals(1, store.snapshot().dailyDiaries.size)
        store.recordProactiveFeedback(positive = false, nowMs = now + 4000)
        assertTrue(store.snapshot().feedbackStats.cooldownMultiplier > 1.2)

        // 3. 离线高频意图零延迟直通
        val req = AgentTurnRequest(
            trigger = MindTriggerKind.USER_MESSAGE,
            triggerDetail = "user_input",
            userMessage = "开启看门模式",
            world = WorldState(),
            bodySituation = BodySituationDetector().evaluate(BodySensorSnapshot(floorModeEnabled = true), nowMs = now),
            personality = store.snapshot(),
            recalledMemories = emptyList(),
            customSkills = emptyList(),
            recentDialogue = emptyList(),
            knownLandmarks = listOf("书桌", "门口"),
        )
        val matched = OfflineIntentRouter.tryMatch(req)
        assertNotNull(matched)
        assertTrue(matched.actions.any { it is AgentAction.SetDormSentry && it.enabled })

        // 4. 新动作解析
        val parsed = AgenticBrainProtocol.parseDecision(
            """
            {
              "speech": "好嘞，都记下了！",
              "thought": "执行新能力",
              "actions": [
                {"type":"add_user_rule","rule":"别钻床底下"},
                {"type":"set_dorm_sentry","enabled":true,"landmarkName":"门口"},
                {"type":"set_follow_mode","enabled":true},
                {"type":"run_dorm_patrol","sendWechatReport":true},
                {"type":"query_pc_status"}
              ]
            }
            """.trimIndent(),
        )
        assertEquals(5, parsed.actions.size)
        assertTrue(parsed.actions[0] is AgentAction.AddUserRule)
        assertTrue(parsed.actions[1] is AgentAction.SetDormSentry)
        assertTrue(parsed.actions[2] is AgentAction.SetFollowMode)
        assertTrue(parsed.actions[3] is AgentAction.RunDormPatrol)
        assertTrue(parsed.actions[4] is AgentAction.QueryPcStatus)
    }

    @Test
    fun `custom expressions, robot sound effects and expanded idle rotation work end to end`() {
        val engine = DynamicSkillEngine()
        val parsed = AgenticBrainProtocol.parseDecision(
            """
            {
              "speech": "我新发明了一个星星眨眼表情！",
              "thought": "给待机加点新鲜表情",
              "soundEffect": "PROUD_FANFARE",
              "customExpressionId": "starry_wink",
              "selfExtension": {
                "op": "upsert_expression",
                "id": "starry_wink",
                "name": "星星眨眼",
                "leftEye": {"shape":"STAR_4","widthRatio":1.15,"heightRatio":1.15,"highlight":true},
                "rightEye": {"shape":"CHEVRON_SQUINT","widthRatio":1.05,"heightRatio":0.7},
                "headRollDegrees": 10.0,
                "tint": "WARM_COZY",
                "mouthShape": "ARC",
                "mouthWidth": 0.14,
                "mouthCurvature": 0.04,
                "overlayType": "SPARKLE_TRIO",
                "useInIdle": true
              }
            }
            """.trimIndent(),
        )
        assertEquals(dev.mibot.core.behavior.RobotSoundEffect.PROUD_FANFARE, parsed.soundEffect)
        assertEquals("starry_wink", parsed.customExpressionId)
        val ext = parsed.selfExtension as? SelfExtensionOp.UpsertExpression
        assertNotNull(ext)

        val saved = engine.upsertExpression(ext.expression, nowMs = 5_000L)
        assertNotNull(saved)
        assertNotNull(dev.mibot.core.behavior.CustomExpressionRegistry.resolve("starry_wink"))
        assertTrue(dev.mibot.core.behavior.CustomExpressionRegistry.idleExpressionIds().contains("starry_wink"))

        // 持久化重载后自定义表情仍生效
        val reloaded = DynamicSkillEngine()
        assertTrue(reloaded.loadFromJson(engine.toJson()))
        assertEquals(1, reloaded.snapshot().customExpressions.size)

        // 待机微动自动穿插模型自创表情
        val director = IdleLivelinessDirector(idleStartDelayMs = 1_000L, microMotionIntervalMs = 1_000L)
        director.markActive(1_000L)
        val r1 = director.onHeartbeat(BodySituation.NORMAL_DESK, true, emptyList(), false, false, 3_000L)
        val r2 = director.onHeartbeat(BodySituation.NORMAL_DESK, true, emptyList(), false, false, 5_000L)
        val r3 = director.onHeartbeat(BodySituation.NORMAL_DESK, true, emptyList(), false, false, 7_000L)
        assertTrue(r1 is LivelinessReflex.IdleMicroGlance)
        assertTrue(r2 is LivelinessReflex.IdleMicroGlance)
        assertTrue(r3 is LivelinessReflex.IdleMicroGlance && r3.customExpressionId == "starry_wink")
    }

    @Test
    fun `offline incremental face tweak, interactive vector props and embodied shows work end to end`() {
        val engine = DynamicSkillEngine()
        val seedReq = AgentTurnRequest(
            trigger = MindTriggerKind.USER_MESSAGE,
            triggerDetail = "user_input",
            userMessage = "发明一个猫耳表情",
            world = dev.mibot.core.state.WorldState(),
            bodySituation = BodySituationAssessment(
                situation = BodySituation.NORMAL_DESK,
                summary = "desk",
                instinctExpression = null,
                allowAutonomousWheelMotion = false,
                allowAutonomousGimbal = true,
                urgentInterrupt = false,
                sinceMs = 0L,
            ),
            personality = EvolvingPersonalityState(),
            recalledMemories = emptyList(),
            customSkills = emptyList(),
            recentDialogue = emptyList(),
            currentHourOfDay = 14,
        )
        val createDec = OfflineIntentRouter.tryMatch(seedReq)
        assertNotNull(createDec)
        val createdExpr = (createDec!!.selfExtension as SelfExtensionOp.UpsertExpression).expression
        assertTrue(createdExpr.vectorProps.any { it.type == dev.mibot.core.behavior.VectorPropType.CAT_EARS })
        engine.upsertExpression(createdExpr, 1_000L)
        dev.mibot.core.behavior.CustomExpressionRegistry.markActive(createdExpr.id)

        // 增量捏脸：眼睛大一点 + 加个小灯泡
        val tweakDec = OfflineIntentRouter.tryMatch(seedReq.copy(userMessage = "眼睛再大一点，加个小灯泡"))
        assertNotNull(tweakDec)
        val tweaked = (tweakDec!!.selfExtension as SelfExtensionOp.UpsertExpression).expression
        assertTrue(tweaked.leftEye.widthRatio > createdExpr.leftEye.widthRatio)
        assertTrue(tweaked.vectorProps.any { it.type == dev.mibot.core.behavior.VectorPropType.LIGHTBULB })

        // 视线追随矢量道具计算
        val gaze = dev.mibot.core.behavior.CustomExpressionRegistry.gazeAttractionForProps(
            listOf(
                dev.mibot.core.behavior.VectorPropSpec(
                    dev.mibot.core.behavior.VectorPropType.ENVELOPE,
                    dev.mibot.core.behavior.VectorPropAnchor.TOP_RIGHT,
                    dev.mibot.core.behavior.VectorPropMotion.GAZE_TRACK,
                ),
            ),
            elapsedSec = 1.0f,
        )
        assertNotNull(gaze)

        // 离线自创三联小剧场 + 持久化重载
        val showDec = OfflineIntentRouter.tryMatch(seedReq.copy(userMessage = "帮我编个晚安仪式小剧场"))
        assertNotNull(showDec)
        val show = (showDec!!.selfExtension as SelfExtensionOp.UpsertShow).show
        assertTrue(show.melody.isNotEmpty())
        assertTrue(show.gimbalYawsDeg.isNotEmpty())
        assertNotNull(engine.upsertShow(show, 2_000L))

        val reloaded = DynamicSkillEngine()
        assertTrue(reloaded.loadFromJson(engine.toJson()))
        assertEquals(1, reloaded.snapshot().customShows.size)
        assertNotNull(reloaded.matchShowByVoice("来一个晚安仪式"))
    }

    @Test
    fun `vlm auto map pinning, object movement detective and active reshoot parse cleanly`() {
        val map = SemanticObjectMap()
        // 首次识别：水杯在正前方 1.0m（高置信度 -> 应生成地图标点候选）
        val r1 = map.recordObservations(
            observations = listOf(
                SemanticObjectObservation(label = "水杯", note = "书桌左边", estimatedDistanceM = 1.0, centerX = 0.5, confidence = 0.92, pinToMap = true),
            ),
            robotXM = 0.0, robotYM = 0.0, robotYawRad = 0.0, gimbalYawDeg = 0.0, nowMs = 10_000L,
        )
        assertEquals(1, r1.mapPinCandidates.size)
        assertEquals(1, r1.moveEvents.size)
        assertTrue(r1.moveEvents[0].isNewAppearance)

        // 再次识别：水杯挪到了 2.5m 处 -> 触发物品变动侦探
        val r2 = map.recordObservations(
            observations = listOf(
                SemanticObjectObservation(label = "水杯", note = "床头柜", estimatedDistanceM = 2.5, centerX = 0.5, confidence = 0.88, pinToMap = true),
                SemanticObjectObservation(label = "模糊黑影", estimatedDistanceM = 1.5, centerX = 0.8, confidence = 0.30, pinToMap = true),
            ),
            robotXM = 0.0, robotYM = 0.0, robotYawRad = 0.0, gimbalYawDeg = 0.0, nowMs = 20_000L,
        )
        assertEquals(1, r2.moveEvents.size)
        assertTrue(!r2.moveEvents[0].isNewAppearance)
        assertTrue(r2.moveEvents[0].distanceM > 1.0)
        assertEquals(1, r2.lowConfidenceObservations.size)
        assertTrue(map.describeObjectLocation("水杯", 25_000L)?.contains("挪到了") == true)

        // 协议解析 active_reshoot 与 upsert_show
        val parsed = AgenticBrainProtocol.parseDecision(
            """
            {
              "speech": "刚才有点逆光，我转个头补拍一下",
              "thought": "主动补拍确认物体",
              "actions": [
                {"type": "active_reshoot", "yawDeltaDeg": 22, "camera": "front", "prompt": "看清桌角物品"}
              ]
            }
            """.trimIndent(),
        )
        assertTrue(parsed.actions.firstOrNull() is AgentAction.ActiveReshoot)
    }

    @Test
    fun `hardware watchdog, x15 desktop companion, adaptive social tact and weekly digest work`() {
        // 1. 硬件健康守护：先静默重连 2 次，第 3 次发微信告警，随后进入冷却
        val wd = HardwareHealthWatchdog(recoveryAttemptsBeforeAlert = 2, alertCooldownMs = 60_000L)
        val a1 = wd.evaluate(HealthProbeSnapshot(espConnected = false, lastEspTelemetryAgeMs = 30_000L, lastLidarFrameAgeMs = 0L, nowMs = 1_000L))
        val a2 = wd.evaluate(HealthProbeSnapshot(espConnected = false, lastEspTelemetryAgeMs = 35_000L, lastLidarFrameAgeMs = 0L, nowMs = 2_000L))
        val a3 = wd.evaluate(HealthProbeSnapshot(espConnected = false, lastEspTelemetryAgeMs = 40_000L, lastLidarFrameAgeMs = 0L, nowMs = 3_000L))
        val a4 = wd.evaluate(HealthProbeSnapshot(espConnected = false, lastEspTelemetryAgeMs = 45_000L, lastLidarFrameAgeMs = 0L, nowMs = 4_000L))
        assertTrue(a1.single() is WatchdogAction.AttemptSilentRecovery)
        assertTrue(a2.single() is WatchdogAction.AttemptSilentRecovery)
        assertTrue(a3.single() is WatchdogAction.SendWechatAlert)
        assertTrue(a4.isEmpty())

        // 2. X15 双向桌面联动：高负载回落报喜 + 离座忘关电脑提醒
        val pc = X15DesktopCompanion(sittingThresholdMin = 90, unattendedIdleThresholdMin = 60)
        assertTrue(pc.onSnapshot(X15StatusSnapshot(online = true, cpuLoadPercent = 85.0, cpuTempC = 82.0, nowMs = 10_000L), personVisible = true).isEmpty())
        val doneEvents = pc.onSnapshot(X15StatusSnapshot(online = true, cpuLoadPercent = 12.0, cpuTempC = 52.0, nowMs = 200_000L), personVisible = true)
        assertTrue(doneEvents.any { it is DesktopCompanionEvent.HeavyTaskCompleted })
        val unattended = pc.onSnapshot(X15StatusSnapshot(online = true, cpuLoadPercent = 5.0, idleMinutes = 75, nowMs = 300_000L), personVisible = false)
        assertTrue(unattended.any { it is DesktopCompanionEvent.UnattendedPcAlert })

        // 3. 分时段分寸感自学习 + 每周成长周报
        val store = PersonalityStore()
        store.recordProactiveFeedback(positive = false, nowMs = 1_000L, hourOfDay = 23)
        store.recordProactiveFeedback(positive = false, nowMs = 2_000L, hourOfDay = 23)
        val stats = store.snapshot().feedbackStats
        assertTrue(stats.receptivityForHour(23) < stats.receptivityForHour(14))
        assertTrue(stats.volumeScaleForHour(23) < stats.volumeScaleForHour(14))

        store.consolidateEpisodes("2026-12-08", 5_000L, extraHighlights = listOf("标注了水杯到地图"))
        val weekly = store.buildWeeklyWechatDigest("2026-12-08", customExpressionCount = 3, customShowCount = 2, pinnedObjectCount = 5)
        assertNotNull(weekly)
        assertTrue(weekly!!.contains("阿瑟成长周报") && weekly.contains("3 个自创表情"))
    }

    @Test
    fun `roommate profiles, privacy isolation, relay messages and wechat remote commands work`() {
        val store = PersonalityStore()
        val rm = store.upsertPerson(
            name = "老王",
            role = PersonRole.ROOMMATE,
            visualTraits = "戴黑框眼镜",
            deskLandmark = "靠窗书桌",
            taboo = "晚上睡觉轻别吵他",
            voiceEnrolled = true,
            nowMs = 1_000L,
        )
        assertNotNull(rm)
        val afterChat = store.notePersonInteraction("roommate:老王", 2_000L)
        assertNotNull(afterChat)
        assertTrue(afterChat!!.affinity > rm!!.affinity)

        // 舍友留言 + 持久化重载
        assertNotNull(store.addRelayMessage("老王", "外卖帮你放桌子上了", 3_000L))
        assertEquals(1, store.pendingRelayMessages().size)
        val reloaded = PersonalityStore()
        assertTrue(reloaded.loadFromJson(store.toJson()))
        assertEquals(1, reloaded.snapshot().knownPeople.size)
        assertEquals(1, reloaded.pendingRelayMessages().size)

        // 隐私隔离：当说话人是舍友时，上下文 JSON 绝不泄露主人提醒与留言板
        store.addReminder(30, "主人私密提醒", true, 4_000L)
        val rmCtx = AgenticBrainProtocol.buildUserContextJson(
            AgentTurnRequest(
                trigger = MindTriggerKind.USER_MESSAGE,
                triggerDetail = "user_input",
                userMessage = "阿瑟你好",
                world = dev.mibot.core.state.WorldState(),
                bodySituation = BodySituationAssessment(
                    situation = BodySituation.NORMAL_DESK,
                    summary = "desk",
                    instinctExpression = null,
                    allowAutonomousWheelMotion = false,
                    allowAutonomousGimbal = true,
                    urgentInterrupt = false,
                    sinceMs = 0L,
                ),
                personality = store.snapshot(),
                recalledMemories = emptyList(),
                customSkills = emptyList(),
                recentDialogue = emptyList(),
                activeReminders = store.activeReminders(4_000L),
                speakerIdentity = "roommate:老王",
            ),
        )
        assertTrue(!rmCtx.contains("主人私密提醒"))
        assertTrue(rmCtx.contains("老王"))

        // 微信远程替身快捷指令解析
        assertTrue(WechatCommandRouter.parse("/look") is WechatRemoteCommand.Look)
        assertEquals("水杯", (WechatCommandRouter.parse("/find 水杯") as WechatRemoteCommand.FindObject).query)
        assertTrue(WechatCommandRouter.parse("/patrol") is WechatRemoteCommand.Patrol)
        assertTrue(WechatCommandRouter.parse("/status") is WechatRemoteCommand.Status)
        val sayCmd = WechatCommandRouter.parse("/say! 帮我喊一下老王") as WechatRemoteCommand.SayAloud
        assertEquals("帮我喊一下老王", sayCmd.text)
        assertTrue(sayCmd.urgent)
        assertEquals(false, (WechatCommandRouter.parse("/sentry off") as WechatRemoteCommand.SetSentry).enabled)
        assertTrue(WechatCommandRouter.parse("/messages") is WechatRemoteCommand.ListMessages)
        assertTrue(WechatCommandRouter.parse("普通聊天不要拦截") == null)
    }

    @Test
    fun `visual roommate recognition, reference photo enrollment and recognizedPeople parsing work`() {
        val store = PersonalityStore()
        val rm = store.upsertPerson(name = "阿杰", role = PersonRole.ROOMMATE, photoEnrolled = true, nowMs = 1_000L)
        assertNotNull(rm)
        assertTrue(rm!!.photoEnrolled)

        // 离线拍照记住舍友长相指令路由
        val req = AgentTurnRequest(
            trigger = MindTriggerKind.USER_MESSAGE,
            triggerDetail = "user_input",
            userMessage = "阿瑟，拍张照记住阿杰长什么样",
            world = dev.mibot.core.state.WorldState(),
            bodySituation = BodySituationAssessment(
                situation = BodySituation.NORMAL_DESK,
                summary = "desk",
                instinctExpression = null,
                allowAutonomousWheelMotion = false,
                allowAutonomousGimbal = true,
                urgentInterrupt = false,
                sinceMs = 0L,
            ),
            personality = store.snapshot(),
            recalledMemories = emptyList(),
            customSkills = emptyList(),
            recentDialogue = emptyList(),
        )
        val dec = OfflineIntentRouter.tryMatch(req)
        assertNotNull(dec)
        val cap = dec!!.actions.firstOrNull() as? AgentAction.CapturePersonPhoto
        assertNotNull(cap)
        assertEquals("阿杰", cap!!.name)

        // 多模态 VLM 返回 recognizedPeople + capture_person_photo 协议解析
        val parsed = AgenticBrainProtocol.parseDecision(
            """
            {
              "speech": "哟，阿杰你回来啦！",
              "thought": "比对参考照认出是舍友阿杰",
              "recognizedPeople": ["阿杰"],
              "actions": [
                {"type": "capture_person_photo", "name": "小李", "camera": "front"}
              ]
            }
            """.trimIndent(),
        )
        assertEquals(listOf("阿杰"), parsed.recognizedPeople)
        assertTrue(parsed.actions.firstOrNull() is AgentAction.CapturePersonPhoto)
    }

    @Test
    fun `auto guard scheduler, extended wechat commands and guided roommate onboarding work`() {
        // 1. 离宿 45 分钟自动布防 + 白天 10:00 定时轻巡检去重
        val guard = AutoGuardScheduler(awayAutoArmMs = 45L * 60_000L, patrolHours = setOf(10, 16))
        val t0 = 1_000_000L
        assertTrue(guard.onTick(t0, "2026-12-08", 9, personVisible = true, pcOfflineOrIdle = false, sentryAlreadyEnabled = false, quietModeActive = false).isEmpty())
        val afterAway = guard.onTick(t0 + 46L * 60_000L, "2026-12-08", 10, personVisible = false, pcOfflineOrIdle = true, sentryAlreadyEnabled = false, quietModeActive = false)
        assertTrue(afterAway.any { it is AutoGuardAction.AutoArmSentry })
        assertTrue(afterAway.any { it is AutoGuardAction.RunScheduledLightPatrol })
        // 同一小时不重复巡检
        val repeatSlot = guard.onTick(t0 + 50L * 60_000L, "2026-12-08", 10, personVisible = false, pcOfflineOrIdle = true, sentryAlreadyEnabled = true, quietModeActive = false)
        assertTrue(repeatSlot.isEmpty())

        // 2. 新增微信远程管理与点播指令
        assertTrue(WechatCommandRouter.parse("/who") is WechatRemoteCommand.Who)
        assertTrue(WechatCommandRouter.parse("/people") is WechatRemoteCommand.ListPeople)
        assertTrue(WechatCommandRouter.parse("/faces") is WechatRemoteCommand.ListFaces)
        assertTrue(WechatCommandRouter.parse("/rules") is WechatRemoteCommand.ListRules)
        assertEquals("晚安仪式", (WechatCommandRouter.parse("/play 晚安仪式") as WechatRemoteCommand.PlayShow).query)

        // 3. 新舍友三步建档引导
        val onboardReq = AgentTurnRequest(
            trigger = MindTriggerKind.USER_MESSAGE,
            triggerDetail = "user_input",
            userMessage = "阿瑟，认识一下新舍友小陈",
            world = dev.mibot.core.state.WorldState(),
            bodySituation = BodySituationAssessment(
                situation = BodySituation.NORMAL_DESK,
                summary = "desk",
                instinctExpression = null,
                allowAutonomousWheelMotion = false,
                allowAutonomousGimbal = true,
                urgentInterrupt = false,
                sinceMs = 0L,
            ),
            personality = EvolvingPersonalityState(),
            recalledMemories = emptyList(),
            customSkills = emptyList(),
            recentDialogue = emptyList(),
        )
        val dec = OfflineIntentRouter.tryMatch(onboardReq)
        assertNotNull(dec)
        assertTrue(dec!!.actions.any { it is AgentAction.UpsertPerson && it.name == "小陈" })
        assertTrue(dec.actions.any { it is AgentAction.CapturePersonPhoto && it.name == "小陈" })
    }

    @Test
    fun `voiceprint privacy gate, chassis low-battery gate, and offline negation filter work`() {
        val baseReq = AgentTurnRequest(
            trigger = MindTriggerKind.USER_MESSAGE,
            triggerDetail = "user_input",
            userMessage = "看看有什么提醒",
            world = dev.mibot.core.state.WorldState(),
            bodySituation = BodySituationAssessment(
                situation = BodySituation.NORMAL_DESK,
                summary = "desk",
                instinctExpression = null,
                allowAutonomousWheelMotion = true,
                allowAutonomousGimbal = true,
                urgentInterrupt = false,
                sinceMs = 0L,
            ),
            chassisTelemetry = ChassisTelemetrySnapshot(espConnected = true, batterySocPercent = 15, batteryVoltageV = 10.9),
            personality = EvolvingPersonalityState(),
            recalledMemories = emptyList(),
            customSkills = emptyList(),
            recentDialogue = emptyList(),
            activeReminders = listOf(ScheduledReminder(id = "r1", message = "私密提醒", fireAtMs = 9_999_999L)),
            speakerIdentity = "unknown",
            ownerVoiceEnrolled = true,
        )
        val ctxJson = AgenticBrainProtocol.buildUserContextJson(baseReq)
        assertTrue(!ctxJson.contains("activeReminders"))
        assertTrue(ctxJson.contains("\"chassisLowBattery\":true"))
        assertTrue(ctxJson.contains("\"allowAutonomousWheelMotion\":false"))

        for (negated in listOf("别回家了", "先不要向左看", "待会儿再巡检房间")) {
            val dec = OfflineIntentRouter.tryMatch(baseReq.copy(userMessage = negated))
            assertEquals(null, dec)
        }
    }
}
