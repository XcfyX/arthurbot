package dev.mibot.runtime.scale

import dev.mibot.core.events.EventJournal
import dev.mibot.core.scale.ScaleNarration
import org.junit.Assert.assertEquals
import org.junit.Test

/** B5-26: an invented number must be rejected and the template spoken; valid model text survives. */
class ScaleNarratorPolicyTest {
    private val facts = ScaleNarration.Facts(
        prompt = "本次体重：70.4 公斤\n最近 30 天可用记录数：4 条",
        allowed = ScaleNarration.allowedNumbers("本次体重：70.4 公斤\n最近 30 天可用记录数：4 条"),
        template = "本次体重 70.4 公斤。最近 30 天有 4 条记录。继续保持。",
    )

    @Test fun inventedNumberFallsBackToTemplate() {
        val narrator = ScaleNarrator(EventJournal(capacity = 32))
        val result = narrator.accept(
            facts,
            "今天体重 88.8 公斤。体脂率 12.5%。比上次上升 1.5 公斤。",
            "INJECTED",
        )
        assertEquals("template", result.source)
        assertEquals(facts.template, result.text)
    }

    @Test fun validModelTextIsAccepted() {
        val narrator = ScaleNarrator(EventJournal(capacity = 32))
        val result = narrator.accept(
            facts,
            "本次体重 70.4 公斤。和最近记录相比保持稳定。继续保持。",
            "MODEL",
        )
        assertEquals("model", result.source)
    }
}
