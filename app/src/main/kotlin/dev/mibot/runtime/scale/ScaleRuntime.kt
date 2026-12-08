package dev.mibot.runtime.scale

import android.content.Context
import android.net.Network
import android.provider.Settings
import dev.mibot.core.events.EventJournal
import dev.mibot.core.scale.BodyComposition
import dev.mibot.core.scale.CompletedEvent
import dev.mibot.core.scale.ScaleAnalysis
import dev.mibot.core.scale.ScaleNarration
import dev.mibot.core.scale.ScaleProfiles
import dev.mibot.core.scale.ScaleRecord
import dev.mibot.core.voice.SpeechOutputService
import dev.mibot.runtime.esp.EspWifiClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.OffsetDateTime
import kotlin.random.Random

/**
 * 体脂秤在 Mi9 上的常驻运行时：空闲扫描 → 称重 → 归属 / 合并 → 本地落库 → 端侧模型写播报 →
 * TTS → 后台补传。与 ESP 链路、端侧大模型主任务都是协作关系，不抢占、不打断。
 */
class ScaleRuntime(
    private val context: Context,
    private val scope: CoroutineScope,
    private val esp: EspWifiClient,
    externalNetwork: StateFlow<Network?>,
    private val speech: SpeechOutputService,
    private val journal: EventJournal,
    ensureModel: (suspend () -> Boolean)? = null,
    private val deferNarrationSpeech: () -> Boolean = { false },
    private val onWeighingDetected: (suspend () -> Unit)? = null,
) {
    data class Ui(
        val available: Boolean = true,
        val unavailableReason: String? = null,
        val scanning: Boolean = false,
        val weighing: Boolean = false,
        val message: String? = null,
        val lastWeightKg: Double? = null,
        val lastFatPercent: Double? = null,
        val lastNarration: String? = null,
        val lastNarrationSource: String? = null,
        /** Frozen face-weigh-card contract; published only after narration has been stored. */
        val lastCompleted: CompletedEvent? = null,
        val lastAt: String? = null,
        val lastUserId: String? = null,
        val history: List<ScaleStore.Entry> = emptyList(),
        val weightPoints: List<Pair<Long, Double>> = emptyList(),
        val fatPoints: List<Pair<Long, Double>> = emptyList(),
        val windows: List<ScaleLinkProbe.Window> = emptyList(),
        val pending: Int = 0,
        val uploadState: String = "idle",
        val baselineReady: Boolean = false,
        val profileNote: String = "",
    )

    private companion object {
        const val IDLE_SCAN_WINDOW_MS = 5_000L
        const val IDLE_SCAN_GAP_MS = 3_000L
        const val MANUAL_SCAN_WINDOW_MS = 12_000L
        const val LINK_WINDOW_MS = 5_000L
        /** 体重阈值：> 70kg 归属主人，<= 70kg 归属甘泽哥哥。 */
        const val OWNER_WEIGHT_THRESHOLD_KG = 70.0
        /**
         * 自动称重连上后保持的监听时长。这台秤是先广播、手机才连得上，如果只连 45 秒，
         * 人下秤再上秤很容易落在断开的那段里，体重就丢了；所以自动档连满 4 分钟再换下一个周期。
         */
        const val AUTO_LISTEN_MS = 240_000L
        const val MANUAL_LISTEN_MS = 45_000L
        const val MERGE_WINDOW_MS = 60_000L
        const val UPLOAD_RETRY_MS = 60_000L
    }

    private val store = ScaleStore(context)
    private val ble = AfuScaleBle(context, scope, journal)
    private val github = ScaleGitHub(context, { externalNetwork.value })
    private val narrator = ScaleNarrator(journal, ensureModel)
    private val probe = ScaleLinkProbe(esp)
    private val weighMutex = Mutex()
    private val mutable = MutableStateFlow(Ui())
    val state: StateFlow<Ui> = mutable.asStateFlow()

    @Volatile private var profiles: ScaleProfiles.ProfileSet =
        runCatching { ScaleProfiles.parse(store.kv("profiles") ?: "") }.getOrNull()
            ?: ScaleProfiles.default()
    @Volatile private var baselineReady = store.kv("baseline_imported") == "1"
    @Volatile private var lastFacts: ScaleNarration.Facts? = null
    /** Monotonic card de-duplication key (CompletedEvent.sequence). */
    private var completionSequence = 0L
    private var started = false

    fun start() {
        if (started) return
        started = true
        val reason = ble.unavailableReason()
        mutable.value = mutable.value.copy(
            available = reason == null,
            unavailableReason = reason,
            baselineReady = baselineReady,
            pending = store.pendingCount(),
            profileNote = profileNote(),
        )
        scope.launch { bootstrap() }
        scope.launch { uploadLoop() }
    }

    fun weighNow() {
        scope.launch { doWeigh(null, "manual") }
    }

    fun refresh() {
        mutable.value = mutable.value.copy(profileNote = profileNote())
        publishHistory()
    }

    /**
     * 验收用：先让端侧模型拿最近一条记录真写一次播报，再故意塞一段数字对不上的“模型输出”，
     * 证明校验会拦下它、退回模板播报。没有称重记录时用历史最后一条，不依赖真人上秤。
     */
    fun injectBadNarrationForTest() {
        scope.launch {
            val facts = lastFacts ?: factsFromLatestRecord()
            if (facts == null) {
                mutable.value = mutable.value.copy(message = "还没有任何记录，先称一次再自检")
                return@launch
            }
            val real = narrator.narrate(facts)
            journal.record("scale", "NarrationSelfCheck", state = real.source, result = real.text)

            val bad = "今天体重 88.8 公斤。体脂率 12.5%。比上次上升 1.5 公斤，继续加油。"
            val narration = narrator.accept(facts, bad, "INJECTED")
            journal.record("scale", "BadNarrationInjected", state = narration.source, result = narration.text)
            val spoken = runCatching { speech.speak(narration.text) }.getOrDefault(false)
            mutable.value = mutable.value.copy(
                lastNarration = narration.text,
                lastNarrationSource = narration.source,
                message = "自检：真模型输出「${real.source}」；注入 88.8 公斤 → " +
                    if (narration.source == "template") "已退回模板并播报（tts=$spoken）" else "未被拦下（异常）",
            )
        }
    }

    /** 用本地最后一条记录造一份播报事实，供没有本次称重时的自检使用。 */
    private fun factsFromLatestRecord(): ScaleNarration.Facts? {
        val last = store.all().lastOrNull()?.record ?: return null
        val member = profiles.byId(last.userId)
        val now = System.currentTimeMillis()
        val analysis = ScaleAnalysis.analyze(last, store.historyBefore(last.userId, last.ts), member, now)
        return ScaleNarration.facts(last, analysis, member, now)
    }

    fun retryUploadNow() {
        scope.launch { uploadPending(limit = 5) }
    }

    // ---------------------------------------------------------------- bootstrap

    private suspend fun bootstrap() {
        publishHistory()
        // 立刻启动空闲扫秤循环，不被 GitHub 基线/档案同步网络延迟阻塞。
        scope.launch { idleScanLoop() }
        if (!baselineReady) importBaseline()
        profiles = loadProfiles()
        mutable.value = mutable.value.copy(
            baselineReady = baselineReady,
            profileNote = profileNote(),
        )
        publishHistory()
    }

    private suspend fun loadProfiles(): ScaleProfiles.ProfileSet {
        val remote = runCatching { github.fetchProfilesJson() }.getOrNull()
        if (!remote.isNullOrBlank()) {
            val parsed = ScaleProfiles.parse(remote)
            if (parsed != null && !parsed.isEmpty()) {
                store.putKv("profiles", remote)
                journal.record("scale", "ProfilesSynced", state = "members=${parsed.members.size}")
                return parsed
            }
        }
        return runCatching { ScaleProfiles.parse(store.kv("profiles") ?: "") }.getOrNull()
            ?.takeIf { !it.isEmpty() }
            ?: ScaleProfiles.default().also {
                journal.record("scale", "ProfilesFallback", state = "members=${it.members.size}")
            }
    }

    private suspend fun importBaseline() {
        if (baselineReady) return
        if (!github.configured) {
            journal.record("scale", "BaselineSkipped", state = "NO_CREDENTIALS")
            return
        }
        try {
            val all = github.fetchAllRecords()
            var added = 0
            for (record in all) {
                if (store.byId(record.recordId) != null) continue
                store.save(record, null, null, uploaded = true)
                added++
            }
            baselineReady = true
            store.putKv("baseline_imported", "1")
            journal.record("scale", "BaselineImported", state = "total=${all.size} added=$added")
        } catch (offline: ScaleGitHub.Offline) {
            journal.record("scale", "BaselineDeferred", error = offline.message)
        } catch (error: ScaleGitHub.UploadError) {
            journal.record("scale", "BaselineDeferred", error = error.message)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            // A malformed listing/line must not kill the whole scale runtime coroutine: a failed
            // baseline is retried on the next upload loop tick instead.
            journal.record("scale", "BaselineDeferred", error = error.message ?: error.javaClass.simpleName)
        }
    }

    // ---------------------------------------------------------------- weighing

    private suspend fun idleScanLoop() {
        while (true) {
            val reason = ble.unavailableReason()
            if (reason != null) {
                mutable.value = mutable.value.copy(available = false, unavailableReason = reason)
                delay(IDLE_SCAN_GAP_MS)
                continue
            }
            if (!weighMutex.isLocked) {
                mutable.value = mutable.value.copy(available = true, unavailableReason = null, scanning = true)
                val hit = ble.scanOnce(IDLE_SCAN_WINDOW_MS)
                mutable.value = mutable.value.copy(scanning = false)
                if (hit != null) {
                    journal.record("scale", "IdleHit", state = "${hit.name} rssi=${hit.rssi}")
                    doWeigh(hit, "auto")
                }
            }
            delay(IDLE_SCAN_GAP_MS)
        }
    }

    private suspend fun doWeigh(hit: AfuScaleBle.Hit?, trigger: String) {
        weighMutex.withLock {
            if (mutable.value.weighing) return
            mutable.value = mutable.value.copy(weighing = true, scanning = hit == null, message = "正在找秤…")
            try {
                val found = hit ?: ble.scanOnce(MANUAL_SCAN_WINDOW_MS)
                mutable.value = mutable.value.copy(scanning = false)
                if (found == null) {
                    journal.record("scale", "ScanMiss", state = trigger)
                    mutable.value = mutable.value.copy(
                        weighing = false,
                        message = "没找到 AFU-WL 秤：确认它已开机、在 3 米内，且旧桥接板已断电",
                    )
                    return
                }
                mutable.value = mutable.value.copy(message = "已锁定 ${found.name}（${found.rssi}dBm），请赤脚站稳")
                journal.record("scale", "WeighStart", state = "${found.name} rssi=${found.rssi} trigger=$trigger")

                // 检测到正在称重时，同步触发自动导航到地图「称」地标附近 1m 并面朝称，不阻塞 BLE 立刻连秤。
                val approachJob = onWeighingDetected?.let { fn ->
                    scope.launch { runCatching { fn() } }
                }

                val linkUp = esp.state.value.connection == "CONNECTED"
                val windows = ArrayList<ScaleLinkProbe.Window>(2)
                val duringCollector = ScaleLinkProbe.Collector("称重中")
                val duringJob = if (linkUp) scope.launch { probe.run(duringCollector, 90_000L) } else null
                val now = System.currentTimeMillis()
                // 秤“先称完再广播”，手机常常只能收到历史帧；本地已有同一条（克数+两路阻抗）就不重复记账。
                val knownReadings = runCatching {
                    store.all(2000).mapTo(HashSet()) { entry ->
                        val record = entry.record
                        "${Math.round(record.weightKg * 1000.0).toInt()}" +
                            "|${record.adc.getOrNull(0) ?: -1}|${record.adc.getOrNull(1) ?: -1}"
                    }
                }.getOrDefault(HashSet())
                val reading = try {
                    ble.readWeight(
                        found,
                        ScaleProfiles.bodyFor(profiles, "owner", now),
                        timeoutMs = if (trigger == "auto") AUTO_LISTEN_MS else MANUAL_LISTEN_MS,
                        knownReading = { grams, adc0, adc1 ->
                            knownReadings.contains("$grams|$adc0|$adc1")
                        },
                    )
                } finally {
                    duringJob?.cancelAndJoin()
                }
                if (linkUp) windows.add(duringCollector.window())

                if (reading == null) {
                    logWindows(windows)
                    journal.record("scale", "WeighTimeout", state = trigger)
                    mutable.value = mutable.value.copy(
                        weighing = false, windows = windows,
                        message = "这次没读到稳定体重，请赤脚站上去保持 3 秒",
                    )
                    return
                }
                logWindows(windows)
                mutable.value = mutable.value.copy(windows = windows)

                handleReading(reading, approachJob)
            } finally {
                mutable.value = mutable.value.copy(weighing = false, scanning = false)
            }
        }
    }

    /** 称重前/中/后的 ESP 链路指标写到日志，验收要的是这三个窗口的真实数字。 */
    private fun logWindows(windows: List<ScaleLinkProbe.Window>) {
        for (window in windows) {
            journal.record("scale", "LinkWindow", state = window.label,
                result = "samples=${window.samples} fail=${window.failures} " +
                    "avg=${Math.round(window.avgMs)}ms p95=${window.p95Ms}ms max=${window.maxMs}ms")
        }
    }

    private suspend fun handleReading(
        reading: AfuScaleBle.Reading,
        approachJob: kotlinx.coroutines.Job? = null,
    ) {
        val now = System.currentTimeMillis()
        // 暂定明确体重分界：> 70kg 归属主人，<= 70kg 归属甘泽哥哥。
        val isOwner = reading.weightKg > OWNER_WEIGHT_THRESHOLD_KG
        val resolvedUserId = if (isOwner) "owner" else "member_b"
        val resolvedName = if (isOwner) "主人" else "甘泽哥哥"
        val identity = ScaleProfiles.Identity(resolvedUserId, "auto", "high")
        val member = (profiles.byId(resolvedUserId) ?: ScaleProfiles.Member(
            userId = resolvedUserId,
            displayName = resolvedName,
            sex = "male",
            birthYear = 2004,
            heightCm = if (isOwner) 174 else 172,
            weightMin = null,
            weightMax = null,
            imp1Min = null,
            imp1Max = null,
            note = if (isOwner) "主用户" else "成员",
        )).copy(displayName = resolvedName)
        val previous = store.lastFor(identity.userId)
        val merge = previous != null &&
            runCatching {
                val previousAt = OffsetDateTime.parse(previous.record.ts).toInstant().toEpochMilli()
                now - previousAt in 0..MERGE_WINDOW_MS
            }.getOrDefault(false)

        val autoTime = runCatching {
            Settings.Global.getInt(context.contentResolver, Settings.Global.AUTO_TIME) == 1
        }.getOrDefault(true)
        val base = ScaleRecord(
            recordId = if (merge) previous!!.record.recordId else ScaleRecord.makeId(now, Random.nextInt(0x10000)),
            ts = ScaleRecord.isoTime(now),
            tsSynced = autoTime,
            tsSource = if (autoTime) "ntp" else "estimate",
            userId = identity.userId,
            source = "auto",
            confidence = identity.confidence,
            weightKg = reading.weightKg,
            imp1 = reading.imp1,
            imp2 = reading.imp2,
            adc = reading.adc,
            algType = reading.algType,
            rssi = reading.rssi,
            firmware = ScaleRecord.FIRMWARE_TAG,
        )
        if (merge) store.replace(base) else store.save(base, null, null, uploaded = false)
        journal.record("scale", if (merge) "WeighMerged" else "WeighSaved",
            state = "${base.userId} ${base.weightKg}kg imp=${base.imp1 ?: "none"}")

        val history = store.historyBefore(base.userId, base.ts)
        val analysis = ScaleAnalysis.analyze(base, history, member, now)
        // The frozen card contract asks for the last two vsLastFat values. The current value is in
        // `analysis`; the previous one is re-derived from the same stored history, not re-estimated.
        val previousVsLastFat = history.lastOrNull()?.let { previous ->
            runCatching {
                ScaleAnalysis.analyze(
                    previous,
                    store.historyBefore(previous.userId, previous.ts),
                    profiles.byId(previous.userId),
                    now,
                ).vsLastFat
            }.getOrNull()
        }
        val facts = ScaleNarration.facts(base, analysis, member, now)
        lastFacts = facts
        mutable.value = mutable.value.copy(
            lastWeightKg = base.weightKg,
            lastFatPercent = analysis.body?.bodyFatPercent,
            lastUserId = base.userId,
            lastAt = base.ts,
            message = if (analysis.hasResistance) "正在生成播报…" else "没有有效阻抗，正在生成播报…",
        )
        publishHistory()

        val narration = narrator.narrate(facts)
        store.updateNarrative(base.recordId, narration.text, narration.source)
        // 等待 MiBot 跑到地图「称」附近 1m 并转向面朝称（最多等 20s，超时或未标点也正常播报不丢数据）
        if (approachJob != null && approachJob.isActive) {
            mutable.value = mutable.value.copy(message = "正在前往秤旁并转向面朝秤…")
            kotlinx.coroutines.withTimeoutOrNull(20_000L) { approachJob.join() }
        }
        // Publish the card event after narration is stored: the trigger must not wait for
        // `weighing` to flip false (the finally block runs after TTS today).
        completionSequence += 1
        val completed = ScaleCompletion.build(
            sequence = completionSequence,
            record = base,
            analysis = analysis,
            previousVsLastFat = previousVsLastFat,
            narrationText = narration.text,
            nowMs = now,
        )

        mutable.value = mutable.value.copy(
            lastNarration = narration.text,
            lastNarrationSource = narration.source,
            lastCompleted = completed,
            lastFatPercent = analysis.body?.bodyFatPercent,
            message = null,
        )
        publishHistory()

        if (deferNarrationSpeech()) {
            journal.record("scale", "Announce", state = narration.source,
                result = "tts=deferred ${narration.text}")
        } else {
            val spoken = runCatching { speech.speak(narration.text) }.getOrDefault(false)
            journal.record("scale", "Announce", state = narration.source,
                result = "tts=$spoken ${narration.text}")
        }
        scope.launch { uploadPending(limit = 1) }
    }

    // ---------------------------------------------------------------- upload

    private suspend fun uploadLoop() {
        while (true) {
            if (!baselineReady) importBaseline()
            uploadPending(limit = 3)
            delay(30_000L)
        }
    }

    private suspend fun uploadPending(limit: Int) {
        if (!github.configured) {
            mutable.value = mutable.value.copy(uploadState = "未配置仓库凭据")
            return
        }
        val pending = store.pending(System.currentTimeMillis(), limit)
        if (pending.isEmpty()) {
            mutable.value = mutable.value.copy(uploadState = "已同步", pending = 0)
            return
        }
        var uploaded = 0
        for (record in pending) {
            try {
                val sha = github.appendLine(record)
                store.markUploaded(record.recordId)
                uploaded++
                journal.record("scale", "Uploaded", state = record.recordId, result = sha)
            } catch (offline: ScaleGitHub.Offline) {
                mutable.value = mutable.value.copy(uploadState = "离线，已排队（${offline.message}）", pending = store.pendingCount())
                journal.record("scale", "UploadDeferred", state = record.recordId, error = offline.message)
                return
            } catch (error: ScaleGitHub.UploadError) {
                store.markUploadFailed(record.recordId, System.currentTimeMillis() + UPLOAD_RETRY_MS)
                mutable.value = mutable.value.copy(uploadState = "上传失败：${error.message}", pending = store.pendingCount())
                journal.record("scale", "UploadFailed", state = record.recordId, error = error.message)
            }
        }
        val remaining = store.pendingCount()
        mutable.value = mutable.value.copy(
            pending = remaining,
            uploadState = if (remaining == 0) "已同步（本次上传 $uploaded）" else "待上传 $remaining 条",
        )
    }

    // ---------------------------------------------------------------- helpers

    private fun publishHistory() {
        val entries = recentHistory()
        val (weights, fats) = chartPoints(entries)
        mutable.value = mutable.value.copy(
            history = entries,
            weightPoints = weights,
            fatPoints = fats,
            pending = store.pendingCount(),
        )
    }

    /** 曲线点：体重按记录；体脂按该记录归属成员的档案现算（和播报用的是同一套公式）。 */
    private fun chartPoints(
        entries: List<ScaleStore.Entry>,
    ): Pair<List<Pair<Long, Double>>, List<Pair<Long, Double>>> {
        val weights = ArrayList<Pair<Long, Double>>(entries.size)
        val fats = ArrayList<Pair<Long, Double>>(entries.size)
        for (entry in entries.sortedBy { it.record.ts }) {
            val at = runCatching {
                OffsetDateTime.parse(entry.record.ts).toInstant().toEpochMilli()
            }.getOrNull() ?: continue
            weights.add(at to entry.record.weightKg)
            val member = profiles.byId(entry.record.userId) ?: continue
            val body = BodyComposition.estimate(
                weightKg = entry.record.weightKg,
                heightCm = member.heightCm.toDouble(),
                age = ScaleProfiles.ageAt(member.birthYear, at),
                sex = member.sex,
                impedances = listOf(entry.record.imp1, entry.record.imp2),
            ) ?: continue
            fats.add(at to body.bodyFatPercent)
        }
        return weights to fats
    }

    private fun recentHistory(): List<ScaleStore.Entry> {
        val since = ScaleRecord.isoTime(
            System.currentTimeMillis() - 60L * 86_400_000L
        )
        return store.since(since, 200)
    }

    private fun profileNote(): String {
        val names = profiles.members.joinToString("、") { "${it.displayName}(${it.userId})" }
        val source = if (store.kv("profiles") != null) "仓库档案" else "内置兜底档案"
        return "$source：$names"
    }
}
