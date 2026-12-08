package dev.mibot.runtime.brain

import android.content.Context
import android.system.ErrnoException
import android.system.OsConstants
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.File
import java.net.ConnectException
import java.util.concurrent.TimeUnit

/** Starts only the deployed product script; it retains PID/starttime/profile ownership checks. */
class OwnedBrainService(
    private val probe: suspend (Int) -> String,
    private val start: suspend () -> Unit,
    private val warm: suspend (Int) -> Unit = {},
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    constructor(context: Context) : this(
        probe = { port -> LocalBrainProvider(context.applicationContext, port).probe() },
        start = { startOwnedScript() },
        warm = { port -> LocalBrainProvider(context.applicationContext, port).warmPrefix() },
        now = android.os.SystemClock::elapsedRealtime,
    )

    enum class State { IDLE, CHECKING, STARTING, WARMING, READY, FAILED }
    data class Status(val state: State, val detail: String? = null, val phaseStartedAtMs: Long = 0,
                      val operationStartedAtMs: Long = 0, val attempt: Int = 0, val errorCode: String? = null)
    private val mutableState = MutableStateFlow(Status(State.IDLE))
    val state: StateFlow<Status> = mutableState.asStateFlow()
    private val mutex = Mutex()
    private var attempt = 0
    private var operationAt = 0L
    private fun publish(state: State, detail: String? = null, errorCode: String? = null) {
        mutableState.value = Status(state, detail, now(), operationAt, attempt, errorCode)
    }

    suspend fun ensureReady(port: Int = 18311): String = mutex.withLock {
        operationAt = now(); attempt++
        publish(State.CHECKING)
        try {
            require(port in 1024..65535)
            val model = try {
                probe(port)
            } catch (error: Exception) {
                if (error is CancellationException || !connectionRefused(error)) throw error
                check(port == 18311) { "Only product port 18311 can be started; restore the deployed product service" }
                publish(State.STARTING)
                start()
                withTimeout(60_000) {
                    var ready: String? = null
                    while (ready == null) {
                        currentCoroutineContext().ensureActive()
                        try {
                            ready = probe(port)
                        } catch (loading: Exception) {
                            if (loading is CancellationException) throw loading
                            // Only the service we just started may still be loading; busy/wrong models fail.
                            if (!connectionRefused(loading) && loading.message !in listOf("HTTP 503", "Server is not ready")) throw loading
                            delay(500)
                        }
                    }
                    checkNotNull(ready)
                }
            }
            currentCoroutineContext().ensureActive()
            publish(State.WARMING, "Fixed prefix only; no user task or Skill")
            warm(port)
            currentCoroutineContext().ensureActive()
            publish(State.READY, model)
            model
        } catch (error: TimeoutCancellationException) {
            publish(State.FAILED, "Service readiness/start timeout; inspect the owned service and explicitly retry", "TIMEOUT")
            throw error
        } catch (error: CancellationException) {
            publish(State.FAILED, "CANCELLED", "CANCELLED")
            throw error
        } catch (error: Exception) {
            val code = when {
                error.message?.contains("busy or cancelling", true) == true -> "MODEL_BUSY"
                error.message == "Unexpected product model" -> "MODEL_MISMATCH"
                error.message?.contains("Root", true) == true -> "STARTUP_UNAVAILABLE"
                else -> "PROBE_FAILED"
            }
            publish(State.FAILED, error.message ?: "Product service unavailable", code)
            throw error
        }
    }

    companion object {
        private const val SCRIPT = OwnedStartScript.PATH

        private fun connectionRefused(error: Throwable): Boolean =
            generateSequence(error) { it.cause }.any {
                (it is ErrnoException && it.errno == OsConstants.ECONNREFUSED) ||
                    (it is ConnectException && (it.message?.contains("refused", ignoreCase = true) == true ||
                        it.message == "Failed to connect to /127.0.0.1:18311"))
            }

        private suspend fun startOwnedScript() = withContext(Dispatchers.IO) {
            try {
                withTimeout(15_000) {
                    val process = ProcessBuilder("su", "-c", OwnedStartScript.command())
                        .redirectErrorStream(true).redirectOutput(File("/dev/null")).start()
                    try {
                        while (!process.waitFor(100, TimeUnit.MILLISECONDS)) currentCoroutineContext().ensureActive()
                        currentCoroutineContext().ensureActive()
                        OwnedStartScript.refusal(process.exitValue())?.let {
                            throw IllegalStateException(
                                "Root startup refused: $it; restore the deployed script/root access and explicitly retry",
                            )
                        }
                        check(process.exitValue() == 0) {
                            "Root unavailable, startup script missing, or owned service rejected startup; restore the deployed script/root access and explicitly retry"
                        }
                    } finally {
                        // Destroy only this su/sh helper, never the detached llama service or a process group.
                        if (process.isAlive) process.destroy()
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: java.io.IOException) {
                throw IllegalStateException("Root startup unavailable; restore root access and $SCRIPT, then explicitly retry", error)
            }
        }
    }
}
