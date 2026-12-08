package dev.mibot.runtime.remote

import java.util.concurrent.ConcurrentHashMap

/** Pure limits shared by the Android uplink and its JVM tests. */
object RemoteCloudCommandGuard {
    private val viewers = ConcurrentHashMap<String, Window>()
    private val ID = Regex("[A-Za-z0-9._:-]{1,64}")
    private val REQUEST = Regex("[A-Za-z0-9._:-]{1,128}")
    private const val LIMIT = 30
    private const val WINDOW_MS = 1_000L
    fun validViewer(value: String): Boolean = value.matches(ID)
    fun validRequestId(value: String): Boolean = value.matches(REQUEST)
    @Synchronized fun allow(viewer: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val old = viewers[viewer]
        val next = if (old == null || nowMs - old.started >= WINDOW_MS) Window(nowMs, 1) else Window(old.started, old.count + 1)
        viewers[viewer] = next
        return next.count <= LIMIT
    }
    fun resetForTests() { viewers.clear() }
    private data class Window(val started: Long, val count: Int)
}
