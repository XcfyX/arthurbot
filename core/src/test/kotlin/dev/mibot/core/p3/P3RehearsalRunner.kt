package dev.mibot.core.p3

import dev.mibot.core.p3.P3Demos.Verdict
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import kotlin.system.exitProcess

/**
 * CLI rehearsal of the four P3 demos: `:core:p3E2e` (see `scripts/p3-e2e/run.py`).
 *
 * Usage: `P3RehearsalRunner [--only 1,3] [--out <evidence.json>] [--verdicts <verdicts.json>]`
 *
 * `--verdicts` (default: `verdicts.json` beside `--out`) holds the four conclusion lines as UTF-8:
 * a caller that captures stdout through a Gradle daemon cannot rely on the console codepage, and
 * these four lines are the whole result of the run. The caller passes a path unique to that
 * invocation, and it is only written when the run finishes, so a stale file can never be read back.
 *
 * Every demo runs through the real `RobotRuntime` over the simulated count-goal body. The output is one
 * `演示 N「…」：PASS|FAIL|NOT_RUN` line per demo, always tagged SOFTWARE_SIM — this program opens no
 * device, so HIL and PHYSICAL are NOT_ASSESSED by construction and are never reported here.
 * Exit code: 0 only when every demo PASSed; 1 when any demo FAILed or did not run; 2 for a usage error.
 * A NOT_RUN is never a success: a run that did not reach a terminal state must not exit 0.
 */
fun main(args: Array<String>) {
    val only = mutableSetOf<Int>()
    var out: Path? = null
    var verdicts: Path? = null
    var index = 0
    while (index < args.size) {
        when (val arg = args[index]) {
            "--only" -> {
                val value = args.getOrNull(++index) ?: usage("--only needs a list such as 1,3")
                value.split(',').map { it.trim() }.forEach { id ->
                    val parsed = id.toIntOrNull() ?: usage("not a demo id: $id")
                    if (P3Demos.ALL.none { it.id == parsed }) usage("unknown demo id: $parsed")
                    only += parsed
                }
            }
            "--out" -> out = Path.of(args.getOrNull(++index) ?: usage("--out needs a path"))
            "--verdicts" -> verdicts = Path.of(args.getOrNull(++index) ?: usage("--verdicts needs a path"))
            else -> usage("unknown argument: $arg")
        }
        index++
    }

    println("P3 四演示软件/主机端到端彩排 — 来源 SOFTWARE_SIM（模拟机体，非设备实测）")

    val clock = { System.nanoTime() / 1_000_000 }
    val scope = CoroutineScope(Dispatchers.Default)
    val evidence = mutableListOf<String>()
    val lines = mutableListOf<String>()
    val reports = mutableListOf<P3Demos.Report>()

    for (demo in P3Demos.ALL) {
        val report = if (only.isNotEmpty() && demo.id !in only) {
            P3Demos.Report(demo, Verdict.NOT_RUN, "本次未选中（--only 排除了该演示）")
        } else {
            val snapshot = runBlocking(Dispatchers.Default) {
                withTimeoutOrNull(P3Demos.RUNNER_TIMEOUT_MS) { P3Demos.run(demo, scope, clock) }
            }
            if (snapshot == null) {
                P3Demos.Report(demo, Verdict.NOT_RUN, "运行器 ${P3Demos.RUNNER_TIMEOUT_MS} ms 超时，未到终态")
            } else {
                P3Demos.judge(demo, snapshot).also {
                    evidence += json(demo, snapshot)
                }
            }
        }
        reports += report
        lines += report.line()
        println(report.line())
    }

    println("说明：本次运行全部为 SOFTWARE_SIM 软件仿真；HIL 与 PHYSICAL 均未验证（无设备访问）。")
    out?.let { path ->
        path.parent?.let { Files.createDirectories(it) }
        Files.writeString(
            path,
            "[\n" + evidence.joinToString(",\n") + "\n]\n",
            StandardCharsets.UTF_8,
        )
        val verdictPath = verdicts ?: path.resolveSibling("verdicts.json")
        verdictPath.parent?.let { Files.createDirectories(it) }
        Files.writeString(verdictPath, verdictsJson(lines), StandardCharsets.UTF_8)
        println("结论已写入 $verdictPath")
    }
    exitProcess(exitCodeFor(reports.map { it.verdict }))
}

/**
 * The CLI exit code for a set of demo verdicts. NOT_RUN is explicitly non-zero: an unfinished or
 * unselected demo is not a pass, and the old runner treated it as one by only failing on FAIL.
 */
internal fun exitCodeFor(verdicts: List<Verdict>): Int =
    if (verdicts.any { it == Verdict.FAIL || it == Verdict.NOT_RUN }) 1 else 0

private fun usage(message: String): Nothing {
    System.err.println(message)
    System.err.println("usage: P3RehearsalRunner [--only 1,3] [--out <evidence.json>] [--verdicts <verdicts.json>]")
    exitProcess(2)
}

/** One demo's snapshot as a flat JSON object; field names match [P3Demos.Snapshot]. */
private fun json(demo: P3Demos.Demo, s: P3Demos.Snapshot): String = buildString {
    append("  {\"demo\": ").append(demo.id)
    append(", \"title\": \"").append(demo.title).append('"')
    append(", \"result\": ").append(s.result?.let { "\"$it\"" } ?: "null")
    append(", \"detail\": ").append(s.detail?.let { "\"${escape(it)}\"" } ?: "null")
    append(", \"poseBeforeM\": ").append(s.poseBeforeM)
    append(", \"poseAtInterruptM\": ").append(s.poseAtInterruptM ?: "null")
    append(", \"motorAtInterruptM\": ").append(s.motorAtInterruptM ?: "null")
    append(", \"motorAfterInterrupt\": ").append(
        s.motorAfterInterrupt?.let {
            "{\"state\": \"${escape(it.state)}\", \"reason\": \"${escape(it.reason)}\", " +
                "\"outputHalted\": ${it.outputHalted}, \"travelM\": ${it.travelM ?: "null"}}"
        } ?: "null")
    append(", \"stopGoalStatusReadsAfterRequest\": ").append(s.stopGoalStatusReadsAfterRequest ?: "null")
    append(", \"firmwareTtlCuts\": ").append(s.firmwareTtlCuts)
    append(", \"poseAfterM\": ").append(s.poseAfterM)
    append(", \"headingBeforeRad\": ").append(s.headingBeforeRad)
    append(", \"headingAtInterruptRad\": ").append(s.headingAtInterruptRad ?: "null")
    append(", \"headingAfterRad\": ").append(s.headingAfterRad)
    append(", \"bodyState\": \"").append(s.bodyState).append('"')
    append(", \"source\": \"").append(s.source).append('"')
    append(", \"taskState\": ").append(s.taskState?.let { "\"$it\"" } ?: "null")
    append(", \"taskDetail\": ").append(s.taskDetail?.let { "\"${escape(it)}\"" } ?: "null")
    append(", \"stopPhase\": ").append(s.stopPhase?.let { "\"$it\"" } ?: "null")
    append(", \"resultsAfterStopRequest\": ").append(s.resultsAfterStopRequest)
    append(", \"stopCounterAdvancedAfterStop\": ").append(s.stopCounterAdvancedAfterStop ?: "null")
    append(", \"goalsSentAfterStop\": ").append(s.goalsSentAfterStop)
    append(", \"completed\": ").append(s.completed)
    append(", \"unfinishedReason\": ").append(s.unfinishedReason?.let { "\"${escape(it)}\"" } ?: "null")
    append(", \"elapsedMs\": ").append(s.elapsedMs)
    append('}')
}

/** The four conclusion lines as UTF-8 JSON, beside the evidence; the console copy is not reliable. */
private fun verdictsJson(lines: List<String>): String {
    val body = lines.joinToString(",\n") { "    \"${escape(it)}\"" }
    return "{\n" +
        "  \"source\": \"SOFTWARE_SIM\",\n" +
        "  \"hil\": \"NOT_ASSESSED\",\n" +
        "  \"physical\": \"NOT_ASSESSED\",\n" +
        "  \"lines\": [\n" + body + "\n  ]\n}\n"
}

private fun escape(text: String): String =
    text.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")
