package dev.mibot.host.dev

import dev.mibot.host.HostServer
import dev.mibot.host.PairingStore
import dev.mibot.host.protocol.HostProtocol
import java.io.BufferedReader
import java.io.InputStreamReader

/**
 * Runs the real host server against the simulated robot, for developing a console without a Mi9.
 *
 * This exists so the console work (t8/t9) and the host (t7) can proceed in parallel: a console that
 * connects here is exercising the same HTTP routes, pairing, driver arbitration and WebSocket framing
 * it will use against the phone. Only the robot is simulated, and every frame says so.
 *
 * Usage:
 * ```
 * :host:devHost --port 18312
 * ```
 * The pairing code is printed once and is the only way to pair, exactly like the phone screen.
 */
object DevHostMain {

    @JvmStatic
    fun main(args: Array<String>) {
        val port = args.indexOf("--port").takeIf { it >= 0 }?.let { args.getOrNull(it + 1)?.toIntOrNull() }
            ?: HostProtocol.DEFAULT_PORT
        val bind = args.indexOf("--bind").takeIf { it >= 0 }?.let { args.getOrNull(it + 1) } ?: "127.0.0.1"

        val pairing = PairingStore(now = System::currentTimeMillis)
        val server = HostServer(DevHarnessBridge(), pairing, port = port, bindAddress = bind)

        try {
            server.start()
        } catch (error: Exception) {
            System.err.println("failed to start on $bind:$port - ${error.message}")
            return
        }

        // Pair requests are submitted by a v2 client.
        println("MiBot host dev harness (simulated robot, NOT a real device)")
        println("  listening   : http://$bind:${server.boundPort}")
        println("  protocol    : ${HostProtocol.NAME}")
        println("  pairing     : v2 public-key requests")
        println()
        println("  curl ${"http://"}127.0.0.1:${server.boundPort}${HostServer.PATH_HEALTH}")
        println()
        println("Enter pending, approve/deny <requestId>, status, or quit.")

        // A closed stdin is normal for a headless or backgrounded run, and exiting on it made the
        // harness useless for automated interop tests: it printed its banner and stopped. EOF now
        // means "no console", not "stop" - the server keeps serving until the process is killed.
        val reader = BufferedReader(InputStreamReader(System.`in`))
        while (true) {
            val line = reader.readLine()
            if (line == null) {
                println("stdin closed - serving without an interactive console (kill the process to stop)")
                awaitTermination(server)
                return
            }
            val command = line.trim().lowercase()
            when {
                command == "quit" || command == "exit" -> break
                command.isEmpty() -> Unit
                command == "pending" -> server.pendingPairingRequests().forEach { println(it.requestId + " " + it.label) }
                command.startsWith("approve ") || command.startsWith("deny ") -> {
                    val parts = line.trim().split(Regex("\\s+"), limit = 2)
                    val approve = parts[0].equals("approve", ignoreCase = true)
                    val ok = parts.size == 2 && server.decidePairing(parts[1], approve)
                    println(if (ok) "request decided" else "request decision failed")
                }
                command == "status" -> {
                    val status = server.status()
                    println("running=${status.running} port=${status.port} connections=${status.connections} " +
                        "driver=${status.driverLabel ?: "none"} held=${status.driverHeld} " +
                        "paired=${status.pairedLabels}")
                }
                else -> println("unknown command: ${line.trim()}")
            }
        }

        server.close()
        println("stopped")
    }

    /** Blocks until the JVM is asked to exit, then closes the server. */
    private fun awaitTermination(server: HostServer) {
        val latch = java.util.concurrent.CountDownLatch(1)
        Runtime.getRuntime().addShutdownHook(Thread {
            server.close()
            latch.countDown()
        })
        latch.await()
    }
}
