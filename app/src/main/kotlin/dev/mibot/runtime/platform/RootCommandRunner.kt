package dev.mibot.runtime.platform

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit

internal data class RootCommandResult(
    val exitCode: Int?,
    val output: String,
    val timedOut: Boolean,
)

internal object RootCommandPolicy {
    /** `cmd wifi start-softap` prints "failed" when it refuses; a non-zero exit or timeout is a failure. */
    fun succeeded(exitCode: Int?, output: String, timedOut: Boolean): Boolean =
        !timedOut && exitCode == 0 && !output.contains("failed", ignoreCase = true)
}

/**
 * B6a-07: a rooted phone's `su -c` call can block for seconds. Running it inline from `refresh()`
 * froze the UI thread — and with it the STOP button — every time the fallback network polled.
 * The command is queued onto a background dispatcher and its result is delivered later.
 */
internal class RootCommandRunner(
    private val scope: CoroutineScope,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val exec: (String) -> RootCommandResult = RootCommandExe::run,
) {
    fun run(command: String, onResult: (Boolean) -> Unit): Job = scope.launch(dispatcher) {
        val result = runCatching { exec(command) }.getOrElse {
            RootCommandResult(exitCode = null, output = it.javaClass.simpleName, timedOut = false)
        }
        onResult(RootCommandPolicy.succeeded(result.exitCode, result.output, result.timedOut))
    }

    companion object {
        /** Bounds a hung `su` so one stuck root call cannot occupy the IO pool forever. */
        const val TIMEOUT_MS = 8_000L
    }
}

internal object RootCommandExe {
    fun run(command: String): RootCommandResult {
        val process = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
        return try {
            val exited = process.waitFor(RootCommandRunner.TIMEOUT_MS, TimeUnit.MILLISECONDS)
            if (!exited) process.destroyForcibly()
            // Read only after the process ended (or was killed): reading a live child could block.
            val output = runCatching { process.inputStream.bufferedReader().use { it.readText() } }
                .getOrDefault("")
            RootCommandResult(
                exitCode = if (exited) runCatching { process.exitValue() }.getOrNull() else null,
                output = output,
                timedOut = !exited,
            )
        } finally {
            process.destroy()
        }
    }
}
