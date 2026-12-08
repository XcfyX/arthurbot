package dev.mibot.runtime.scale

import android.os.SystemClock
import dev.mibot.runtime.esp.EspWifiClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/**
 * 称重前后给 Mi9 → ESP（192.168.4.1）那条 HTTP 链路做同一套探测，用真实请求的往返耗时说话。
 *
 * 探测只读 `/api/odom`，不发任何运动指令。
 */
class ScaleLinkProbe(private val esp: EspWifiClient) {

    data class Window(
        val label: String,
        val samples: Int,
        val failures: Int,
        val avgMs: Double,
        val p95Ms: Long,
        val maxMs: Long,
    ) {
        val failureRate: Double get() = if (samples + failures == 0) 1.0 else failures.toDouble() / (samples + failures)
    }

    class Collector(private val label: String) {
        private val latencies = ArrayList<Long>(128)
        private var failures = 0

        fun record(latencyMs: Long?) {
            if (latencyMs == null) failures++ else latencies.add(latencyMs)
        }

        fun window(): Window {
            val sorted = latencies.sorted()
            val p95 = if (sorted.isEmpty()) 0L else sorted[((sorted.size - 1) * 0.95).toInt()]
            return Window(
                label = label,
                samples = sorted.size,
                failures = failures,
                avgMs = if (sorted.isEmpty()) 0.0 else sorted.average(),
                p95Ms = p95,
                maxMs = sorted.lastOrNull() ?: 0L,
            )
        }
    }

    suspend fun run(collector: Collector, durationMs: Long, intervalMs: Long = 400L) {
        val end = SystemClock.elapsedRealtime() + durationMs
        while (SystemClock.elapsedRealtime() < end) {
            val started = SystemClock.elapsedRealtime()
            val result = try {
                esp.readInstantOdometry()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            collector.record(if (result == null) null else SystemClock.elapsedRealtime() - started)
            delay(intervalMs)
        }
    }

    suspend fun sample(label: String, durationMs: Long, intervalMs: Long = 400L): Window {
        val collector = Collector(label)
        run(collector, durationMs, intervalMs)
        return collector.window()
    }
}
