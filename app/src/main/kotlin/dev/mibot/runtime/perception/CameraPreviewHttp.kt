package dev.mibot.runtime.perception

import com.google.gson.GsonBuilder
import dev.mibot.host.http.HttpResponse
import java.io.OutputStream

/**
 * Camera-only adapter for the existing HostServer. No control or pairing access.
 *
 * [authorized] is supplied by the caller. The host has already authenticated the pairing-issued
 * camera credential on its camera routes; a direct caller must still pass its own check.
 */
class CameraPreviewHttp(private val authorized: (String) -> Boolean, private val snapshot: () -> CameraPreviewStore.Snapshot,
    private val onUnavailable: () -> Unit = {}) {
    private val gson = GsonBuilder().serializeNulls().create()

    fun read(bearer: String, jpeg: Boolean): HttpResponse {
        if (!authorized(bearer)) return HttpResponse.json(401, """{"reason":"UNAUTHORIZED"}""")
        val value = snapshot()
        if (!value.status.live) onUnavailable() // Authenticated viewers may restore an already-promoted camera service.
        val frame = value.frame
        return if (!jpeg) HttpResponse.json(200, gson.toJson(value.status))
        else if (frame == null || !value.status.live) HttpResponse.json(
            if (value.status.permission == "DENIED") 403 else 503, gson.toJson(value.status))
        else HttpResponse(200, "image/jpeg", frame.jpeg, mapOf(
            "X-Camera-Boot-Id" to value.status.bootId,
            "X-Frame-Id" to frame.id.toString(),
            "X-Frame-Age-Ms" to value.status.frameAgeMs.toString(),
        ))
    }

    /** Writes a latest-frame-only multipart stream. Each write is bounded to one validated JPEG. */
    fun stream(bearer: String, output: OutputStream, active: () -> Boolean): HttpResponse? {
        if (!authorized(bearer)) return HttpResponse.json(401, "{\"reason\":\"UNAUTHORIZED\"}")
        val initial = snapshot()
        if (!initial.status.live) onUnavailable()
        if (initial.frame == null || !initial.status.live) return HttpResponse.json(
            if (initial.status.permission == "DENIED") 403 else 503, gson.toJson(initial.status))
        output.write(("HTTP/1.1 200 OK\r\n" +
            "Content-Type: multipart/x-mixed-replace; boundary=$BOUNDARY\r\n" +
            "Cache-Control: no-store\r\nConnection: close\r\n\r\n")
            .toByteArray(Charsets.ISO_8859_1))
        var lastBoot: String? = null
        var lastFrame = -1L
        try {
            while (active()) {
                val current = snapshot()
                val frame = current.frame
                if (!current.status.live || frame == null) break
                if (current.status.bootId != lastBoot || frame.id != lastFrame) {
                    val age = current.status.frameAgeMs ?: break
                    val part = ("--$BOUNDARY\r\nContent-Type: image/jpeg\r\n" +
                        "Content-Length: ${frame.jpeg.size}\r\n" +
                        "X-Camera-Boot-Id: ${current.status.bootId}\r\n" +
                        "X-Frame-Id: ${frame.id}\r\n" +
                        "X-Frame-Age-Ms: $age\r\n\r\n").toByteArray(Charsets.ISO_8859_1)
                    output.write(part)
                    output.write(frame.jpeg)
                    output.write("\r\n".toByteArray(Charsets.ISO_8859_1))
                    output.flush()
                    lastBoot = current.status.bootId
                    lastFrame = frame.id
                }
                // Producer updates only on fresh camera frames; avoid busy polling per viewer.
                Thread.sleep(30)
            }
        } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        catch (_: java.io.IOException) { /* Client disconnected. */ }
        runCatching { output.flush() }
        return null
    }

    companion object { private const val BOUNDARY = "mibot-camera-frame" }
}
