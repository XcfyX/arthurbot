package dev.mibot.core.update

import com.google.gson.Gson
import java.io.File
import java.io.FileOutputStream
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID

object DeviceReport {
    val healthFields = setOf("activityReady", "physicalGateClosed", "stopConfirmed", "taskActive", "leaseRevoked", "runtimePresent")
    val testFields = setOf("appStart", "stateSafety", "brainReachable", "cameraFrame", "espWifi", "espBle", "dataRetained", "crashMonitor")
    fun deviceId(value: String) = value.matches(Regex("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}"))
    fun endpoint(value: String): Boolean = runCatching {
        val u = URI(value)
        u.scheme == "https" && !u.host.isNullOrBlank() && u.userInfo == null && u.port in setOf(-1, 443) &&
            u.path == "/v1/reports" && u.rawQuery == null && u.rawFragment == null
    }.getOrDefault(false)
    fun payload(device: String, manifest: UpdateManifest, started: Long, finished: Long, result: String,
        health: Map<String, Boolean>, tests: Map<String, String>): Pair<String, ByteArray> {
        require(deviceId(device) && manifest.channel == "stable")
        require(manifest.sourceCommit.matches(Regex("[0-9a-f]{40}")) && manifest.apkSha256.matches(Regex("[0-9a-f]{64}")))
        require(manifest.versionCode in 1 until 10_000_000_000L && started in 0..finished && finished < 1_000_000_000_000_000L)
        require(result in setOf("HEALTHY", "BLOCKED", "FAIL", "RECOVERED", "FROZEN", "UNKNOWN"))
        require(health.keys == healthFields && tests.keys == testFields && tests.values.all { it in setOf("PASS", "FAIL", "UNKNOWN", "NOT_RUN") })
        val id = UUID.randomUUID().toString().replace("-", "")
        // Canonical sorted JSON matches the receiver digest; no logs, URLs or credentials enter a report.
        val data = sortedMapOf<String, Any>("schema" to 1, "reportId" to id, "deviceId" to device,
            "releaseSource" to manifest.sourceCommit, "apkSha256" to manifest.apkSha256, "version" to manifest.versionCode,
            "startedAt" to started, "finishedAt" to finished, "result" to result,
            "health" to health.toSortedMap(), "tests" to tests.toSortedMap())
        return id to Gson().toJson(data).toByteArray(Charsets.UTF_8)
    }
    fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}

/** Immutable reports survive restart. Only an exact GitHub-saved receipt removes a file. */
class DeviceReportQueue(private val directory: File) {
    init { check(directory.isDirectory || directory.mkdirs()) }
    private fun file(id: String): File {
        require(id.matches(Regex("[0-9a-f]{32}")))
        return File(directory, "$id.json")
    }
    fun pending() = directory.listFiles { f -> f.name.matches(Regex("[0-9a-f]{32}\\.json")) }
        ?.sortedWith(compareBy<File> { it.lastModified() }.thenBy { it.name }) ?: emptyList()
    @Synchronized fun enqueue(id: String, bytes: ByteArray) {
        require(bytes.size in 1..16384)
        val target = file(id)
        if (target.exists()) { check(target.readBytes().contentEquals(bytes)) { "REPORT_CONFLICT" }; return }
        // shortcut: keep 32 reports without evicting evidence; expand only after measured backlog needs it.
        check(pending().size < 32) { "REPORT_QUEUE_FULL" }
        val part = File(directory, "$id.part")
        FileOutputStream(part).use { it.write(bytes); it.fd.sync() }
        Files.move(part.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
    }
    @Synchronized fun acknowledge(id: String, status: String, digest: String): Boolean {
        val target = file(id)
        if (status != "GITHUB_SAVED" || !target.exists() || DeviceReport.digest(target.readBytes()) != digest) return false
        check(target.delete())
        return true
    }
}
