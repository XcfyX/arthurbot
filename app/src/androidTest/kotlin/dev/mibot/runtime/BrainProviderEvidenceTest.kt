package dev.mibot.runtime

import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mibot.core.brain.BrainRequest
import dev.mibot.core.state.WorldState
import dev.mibot.runtime.brain.LocalBrainProvider
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 2026-11-23 真机取证：直接用产品 LocalBrainProvider 把请求送进 owned llama-server。
 * 请求/应答原文由 LocalBrainProvider 的 MiBotBrainWire 日志逐块留存；本测试只记录耗时与解析结果。
 *
 * 说明：这四条走的是产品 provider（probe + 白名单 + payload + 解析），不是 UI；
 * 「向前走30厘米」在 App UI 里会先被 RuleEngine 确定性识别，因此 UI 不会调用模型。
 */
@RunWith(AndroidJUnit4::class)
class BrainProviderEvidenceTest {
    @Test fun fourUtterancesThroughLocalProductProvider() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val provider = LocalBrainProvider(context)
        Log.i("MiBotUiEvidence", "PROBE=${provider.probe()}")
        val utterances = listOf(
            "向前走30厘米",
            "往前挪30厘米",
            "前面有点挤，退后一点，再跟我说一句你在干什么",
            "往前走，要撞墙了")
        for (utterance in utterances) {
            val started = SystemClock.elapsedRealtime()
            val decision = provider.nextDecision(
                BrainRequest(userInput = utterance, world = WorldState(), recentMemory = emptyList()))
            val elapsed = SystemClock.elapsedRealtime() - started
            Log.i("MiBotUiEvidence",
                "UTTERANCE=$utterance TOTAL_MS=$elapsed DECISION=$decision")
        }
    }
}
