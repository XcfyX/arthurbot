package dev.mibot.runtime.perception

import android.Manifest
import android.content.pm.PackageManager
import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraCharacteristics
import android.os.SystemClock
import android.os.Handler
import android.os.Looper
import android.os.Build
import android.os.PowerManager
import android.util.Log
import android.util.Size
import android.view.Surface
import androidx.annotation.MainThread
import androidx.camera.core.CameraSelector
import androidx.camera.core.CameraState
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LiveData
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import dev.mibot.core.events.EventJournal
import dev.mibot.core.behavior.LivingReducer
import dev.mibot.core.perception.PerceptionService
import dev.mibot.core.state.PerceptionObservation
import dev.mibot.core.state.DetectedObject
import dev.mibot.core.state.AttentionType
import dev.mibot.core.state.WorldStateStore
import dev.mibot.core.vision.VisionFactFeed
import dev.mibot.core.vision.VisionSource
import dev.mibot.core.vision.visionFacts
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

/** Foreground camera analysis is independent of developer preview and runs no LLM. */
class AndroidPerception(private val context: Context, private val world: WorldStateStore,
    private val journal: EventJournal,
    private val detectorFactory: () -> PerceptionProvider = { MediaPipePerceptionProvider(context) }) : PerceptionService {
    private class Session(val startedAtMs: Long) {
        var frontFacing = false
        var cameraOpen = false
        var cameraGeneration = 0L
        var detector: PerceptionProvider? = null
        var lastInferenceAtMs = -500L
        var lastPreviewAtMs = -250L
        var detectorDisabled = false
        val previewBusy = java.util.concurrent.atomic.AtomicBoolean(false)
        var boostUntilMs = 0L
        var previousPixels: DoubleArray? = null
        var frames = 0L
        var inferences = 0L
        var skipped = 0L
        var failed = false
        var lastPublishedAtMs: Long? = null
        val latencies = java.util.ArrayDeque<Long>()
        var sampleIntervalMs = 500
    }
    private val gate = Any()
    val remotePreview = CameraPreviewStore()
    private val depthPipeline = VisionDepthPipeline(context, world)
    @Volatile private var debugDepthRequested = false
    @Volatile private var navigationDepthRequested = false
    /** Both V1 diagnostics and active navigation reuse the same CameraX analysis feed. */
    fun setDepthRequested(enabled: Boolean) {
        debugDepthRequested = enabled
        depthPipeline.setRequested((debugDepthRequested || navigationDepthRequested) &&
            !dev.mibot.runtime.BuildConfig.CONSOLE_ONLY)
    }
    fun setNavigationDepthRequested(enabled: Boolean) {
        navigationDepthRequested = enabled
        depthPipeline.setRequested((debugDepthRequested || navigationDepthRequested) &&
            !dev.mibot.runtime.BuildConfig.CONSOLE_ONLY)
    }
    @Volatile private var remoteVideoSink: ((Bitmap, Long) -> Unit)? = null
    private val main = Handler(Looper.getMainLooper())
    // C1 sink: publishes structured facts (and the transition into unknown) into the existing journal.
    // Only state changes are recorded, so a 4 Hz camera cannot flood a 512-entry ring buffer.
    private val visionFeed = VisionFactFeed(journal)
    // Freshness must not depend on Living being enabled, preview visibility or detector completion.
    private val freshnessCheck = object : Runnable {
        override fun run() {
            synchronized(gate) {
                val session = active ?: return
                val now = SystemClock.elapsedRealtime()
                val expired = session.lastPublishedAtMs?.let { now - it > LivingReducer.FRAME_STALE_MS }
                    ?: (now - session.startedAtMs > 5000)
                if (session.cameraOpen && !session.failed && expired && world.value.perception.error != "FrameStale") {
                    unknown("FrameStale")
                    journal.record("perception", "FrameStale")
                }
                // Staleness is decided by the same reader Brain uses; the feed just reports the change.
                visionFeed.publish(world.value.visionFacts(now, VisionSource.PHYSICAL))
            }
            main.postDelayed(this, 250)
        }
    }
    private val executor = Executors.newSingleThreadExecutor { Thread(it, "MiBotPerception") }
    private val previewExecutor = Executors.newSingleThreadExecutor { Thread(it, "MiBotCameraPreview") }
    private val power = context.getSystemService(PowerManager::class.java)
    private var active: Session? = null
    private var provider: ProcessCameraProvider? = null
    private var owner: LifecycleOwner? = null
    private var analysis: ImageAnalysis? = null
    private var preview: Preview? = null
    private var previewView: PreviewView? = null
    private var cameraState: LiveData<CameraState>? = null
    private val cameraPreferences = context.getSharedPreferences("mibot-camera", Context.MODE_PRIVATE)
    private var selector = if (cameraPreferences.getBoolean("backSelected", false))
        CameraSelector.DEFAULT_BACK_CAMERA else CameraSelector.DEFAULT_FRONT_CAMERA
    private val mutableCameraFacing = MutableStateFlow(
        if (selector == CameraSelector.DEFAULT_FRONT_CAMERA) "front" else "back"
    )
    val cameraFacing = mutableCameraFacing.asStateFlow()
    private var closed = false

    fun setRemoteVideoSink(sink: ((Bitmap, Long) -> Unit)?) { remoteVideoSink = sink }

    /** Deterministically select front (screen side = robot front) or back (robot rear) camera. */
    @MainThread
    fun switchToFacing(front: Boolean, onResult: (Boolean, String) -> Unit) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { switchToFacing(front, onResult) }
            return
        }
        val session = synchronized(gate) { active }
        val targetFacing = if (front) "front" else "back"
        if (session == null) {
            selector = if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
            mutableCameraFacing.value = targetFacing
            cameraPreferences.edit().putBoolean("backSelected", !front).apply()
            onResult(true, targetFacing)
            return
        }
        if (session.frontFacing == front) {
            onResult(true, targetFacing)
            return
        }
        switchCamera(onResult)
    }

    /** Rebind the current CameraX use cases; never opens a second camera/session. */
    @MainThread
    fun switchCamera(onResult: (Boolean, String) -> Unit) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { switchCamera(onResult) }
            return
        }
        val cameras = provider
        val lifecycle = owner
        val currentAnalysis = analysis
        val session = synchronized(gate) { active }
        if (cameras == null || lifecycle == null || session == null || currentAnalysis == null) {
            onResult(false, if (selector == CameraSelector.DEFAULT_FRONT_CAMERA) "front" else "back")
            return
        }
        val previous = selector
        val next = if (session.frontFacing) CameraSelector.DEFAULT_BACK_CAMERA else CameraSelector.DEFAULT_FRONT_CAMERA
        val facing = if (session.frontFacing) "back" else "front"
        if (!runCatching { cameras.hasCamera(next) }.getOrDefault(false)) {
            onResult(false, if (session.frontFacing) "front" else "back")
            return
        }
        val currentPreview = preview
        // All Session mutations happen under `gate`, where the analyser reads them. Writing
        // cameraGeneration / cameraOpen / frontFacing on the main thread without the lock let a
        // frame in flight see a half-switched session (torn read) and fall through its guards.
        val begun = synchronized(gate) {
            if (active !== session) return@synchronized false
            session.cameraOpen = false
            session.cameraGeneration++
            session.lastPreviewAtMs = 0L
            session.previousPixels = null
            world.update { it.copy(perception = it.perception.copy(cameraRunning = false)) }
            true
        }
        if (!begun) {
            onResult(false, if (session.frontFacing) "front" else "back")
            return
        }
        remotePreview.invalidate("SWITCHING_CAMERA")
        depthPipeline.invalidate("CAMERA_SWITCHING")
        runCatching {
            cameraState?.removeObservers(lifecycle)
            cameras.unbind(*listOfNotNull(currentPreview).toTypedArray())
            cameras.unbind(currentAnalysis)
            synchronized(gate) {
                if (active !== session) throw IllegalStateException("Camera session changed during switch")
                selector = next
                session.frontFacing = next == CameraSelector.DEFAULT_FRONT_CAMERA
            }
            val camera = cameras.bindToLifecycle(lifecycle, next, currentAnalysis, *listOfNotNull(currentPreview).toTypedArray())
            synchronized(gate) {
                if (active !== session) throw IllegalStateException("Camera session changed during switch")
                cameraState = camera.cameraInfo.cameraState.also { state ->
                    state.observe(lifecycle) { value ->
                        synchronized(gate) {
                            if (active !== session) return@observe
                            val open = value.type == CameraState.Type.OPEN && value.error == null
                            session.cameraOpen = open
                            if (!open) session.cameraGeneration++
                            world.update { it.copy(perception = it.perception.copy(cameraRunning = open)) }
                            if (open) journal.record("perception", "CameraOpened", result = if (session.frontFacing) "FRONT" else "BACK")
                            if (value.error != null) unknown("CameraError:${value.error!!.code}")
                        }
                    }
                }
                mutableCameraFacing.value = facing
                cameraPreferences.edit().putBoolean("backSelected", facing == "back").apply()
            }
            previewView?.let { view -> currentPreview?.setSurfaceProvider(view.surfaceProvider) }
            onResult(true, facing)
        }.onFailure { error ->
            synchronized(gate) {
                if (active === session) {
                    session.cameraOpen = false
                    world.update { it.copy(perception = it.perception.copy(cameraRunning = false)) }
                }
            }
            val restored = runCatching {
                cameras.unbind(currentAnalysis, *listOfNotNull(currentPreview).toTypedArray())
                synchronized(gate) {
                    if (active !== session) throw IllegalStateException("Camera session changed during restore")
                    selector = previous
                    session.frontFacing = previous == CameraSelector.DEFAULT_FRONT_CAMERA
                }
                val camera = cameras.bindToLifecycle(lifecycle, previous, currentAnalysis, *listOfNotNull(currentPreview).toTypedArray())
                synchronized(gate) {
                    if (active !== session) throw IllegalStateException("Camera session changed during restore")
                    cameraState = camera.cameraInfo.cameraState.also { state ->
                        state.observe(lifecycle) { value ->
                            synchronized(gate) {
                                if (active !== session) return@observe
                                val open = value.type == CameraState.Type.OPEN && value.error == null
                                session.cameraOpen = open
                                if (!open) session.cameraGeneration++
                                world.update { it.copy(perception = it.perception.copy(cameraRunning = open)) }
                                if (open) journal.record("perception", "CameraOpened", result = if (session.frontFacing) "FRONT" else "BACK")
                                if (value.error != null) unknown("CameraSwitchRestoreCameraError")
                            }
                        }
                    }
                    previewView?.let { view -> currentPreview?.setSurfaceProvider(view.surfaceProvider) }
                }
            }.isSuccess
            if (!restored) unknown("CameraSwitchRestoreFailed")
            onResult(false, facing)
            journal.record("perception", "CameraSwitchFailed", error = error.message)
        }
    }

    override fun probeAvailability(): Boolean {
        val available = runCatching {
            val cameras = context.getSystemService(CameraManager::class.java)
            cameras.cameraIdList.any { cameras.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT }
        }.getOrDefault(false)
        world.update { it.copy(perception = it.perception.copy(cameraAvailable = available)) }
        journal.record("perception", "CameraCapabilityProbe", result = "$available")
        return available
    }

    @MainThread
    fun start(owner: LifecycleOwner, view: PreviewView? = null) {
        if (closed) return
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            permissionDenied(); return
        }
        // A previously bound CameraX session can become closed while Android keeps
        // the foreground service alive (for example after a network or camera restart).
        // Treat an opening session as alive for a short grace period; retry a truly
        // closed session instead of permanently returning an empty preview.
        val now = SystemClock.elapsedRealtime()
        if (this.owner === owner && synchronized(gate) {
                active?.let { session ->
                    !session.failed && world.value.perception.error == null &&
                        (session.cameraOpen || now - session.startedAtMs < 5_000L)
                } == true
            }) {
            view?.let(::attachPreview)
            return
        }
        stop()
        depthPipeline.invalidate("CAMERA_STARTING")
        this.owner = owner
        previewView = view
        val session = Session(SystemClock.elapsedRealtime())
        synchronized(gate) {
            active = session
            world.update { it.copy(perception = it.perception.copy(provider = MediaPipePerceptionProvider.SOURCE)) }
        }
        main.postDelayed(freshnessCheck, 250)
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            if (!isActive(session)) return@addListener
            runCatching {
                val cameras = future.get().also { provider = it }
                val frontAvailable = cameras.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA)
                val backAvailable = cameras.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)
                world.update { it.copy(perception = it.perception.copy(cameraAvailable = frontAvailable || backAvailable)) }
                check(frontAvailable || backAvailable) { "No camera available" }
                if (!cameras.hasCamera(selector))
                    selector = if (frontAvailable) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
                session.frontFacing = selector == CameraSelector.DEFAULT_FRONT_CAMERA
                mutableCameraFacing.value = if (session.frontFacing) "front" else "back"
                @Suppress("DEPRECATION")
                val rotation = (owner as? Activity)?.windowManager?.defaultDisplay?.rotation ?: Surface.ROTATION_90
                val frames = ImageAnalysis.Builder()
                    .setTargetRotation(rotation)
                    .setResolutionSelector(ResolutionSelector.Builder().setResolutionStrategy(
                        ResolutionStrategy(Size(640, 480), ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER)).build())
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build()
                // A single ImageAnalysis is supported by more camera HALs than two
                // parallel analysis surfaces. Preview/JPEG and AI share one source frame.
                analysis = frames
                frames.setAnalyzer(executor) { image -> analyze(session, image) }
                val camera = cameras.bindToLifecycle(owner, selector, frames)
                cameraState = camera.cameraInfo.cameraState
                cameraState!!.observe(owner) { state ->
                    synchronized(gate) {
                        if (active !== session) return@observe
                        val open = state.type == CameraState.Type.OPEN && state.error == null
                        session.cameraOpen = open
                        if (!open) session.cameraGeneration++
                        world.update { it.copy(perception = it.perception.copy(cameraRunning = open)) }
                        if (open) journal.record("perception", "CameraOpened", result = if (session.frontFacing) "FRONT" else "BACK")
                        if (state.error != null) unknown(when (state.error!!.code) {
                            CameraState.ERROR_CAMERA_IN_USE, CameraState.ERROR_MAX_CAMERAS_IN_USE -> "CameraInUse"
                            else -> "CameraError:${state.error!!.code}"
                        })
                        else if (!open) unknown(if (session.failed) world.value.perception.error else null)
                    }
                }
                previewView?.let(::attachPreview)
            }.onFailure { fail(session, "CameraInitFailed", it) }
        }, ContextCompat.getMainExecutor(context))
    }

    @MainThread
    fun attachPreview(view: PreviewView) {
        previewView = view
        val cameras = provider ?: return
        val lifecycle = owner ?: return
        if (synchronized(gate) { active == null } || analysis == null) return
        runCatching {
            val surface = preview ?: Preview.Builder().setTargetRotation(analysis!!.targetRotation).build().also {
                preview = it
                cameras.bindToLifecycle(lifecycle, selector, it)
            }
            surface.setSurfaceProvider(view.surfaceProvider)
        }.onFailure { journal.record("perception", "PreviewFailed", error = it.message) }
    }

    @MainThread
    fun detachPreview() {
        previewView = null
        preview?.let { it.setSurfaceProvider(null); provider?.unbind(it) }
        preview = null
    }

    private fun analyze(session: Session, image: ImageProxy) {
        var bitmap: Bitmap? = null
        var oriented: Bitmap? = null
        try {
            val cameraGeneration = synchronized(gate) {
                if (active !== session || !session.cameraOpen || session.failed) return
                session.cameraGeneration
            }
            // Monotonic frame receipt before conversion/inference, never completion time.
            val capturedAt = SystemClock.elapsedRealtime()
            session.frames++
            if (session.frames == 1L) journal.record("perception", "CameraGeometry",
                state = "front=${session.frontFacing} buffer=${image.width}x${image.height} " +
                    "crop=${image.cropRect} rotation=${image.imageInfo.rotationDegrees} " +
                    "sensorToBuffer=${image.imageInfo.sensorToBufferTransformMatrix}")
            val state = world.value
            val thermalSevere = Build.VERSION.SDK_INT >= 29 && runCatching {
                power.currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE
            }.getOrDefault(true)
            val batteryWarm = state.phone.batteryTemperatureC?.let { it >= 42.0 } ?: true
            val interval = when {
                thermalSevere || batteryWarm -> 1000
                capturedAt < session.boostUntilMs || (state.living.attention.type != AttentionType.NONE && state.living.attention.strength >= .5) -> 250
                else -> 500
            }
            if (interval != session.sampleIntervalMs) {
                session.sampleIntervalMs = interval
                journal.record("perception", "SamplingInterval", state = "intervalMs=$interval thermalSevere=$thermalSevere batteryWarm=$batteryWarm")
            }
            val previewDue = capturedAt - session.lastPreviewAtMs >= 120L && !session.previewBusy.get()
            val inferenceDue = !session.detectorDisabled && capturedAt - session.lastInferenceAtMs >= interval
            val depthTooHot = thermalSevere || (state.phone.batteryTemperatureC?.let { it >= 42.0 } == true)
            val depthDue = depthPipeline.wantsFrame(capturedAt, depthTooHot)
            val work = PerceptionFramePlan.of(previewDue, inferenceDue, depthDue)
            if (work.idle) { session.skipped++; return }
            val frameId = frameSequence.incrementAndGet()
            val raw = image.toBitmap().also { bitmap = it }
            val transform = Matrix().apply {
                postRotate(image.imageInfo.rotationDegrees.toFloat())
                // Both lenses are delivered in non-mirrored sensor orientation, including
                // the shared MJPEG/WebRTC output. Mirror flags must match actual pixels.
            }
            val upright = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, transform, true).also { oriented = it }
            if (work.encodePreview && session.previewBusy.compareAndSet(false, true)) {
                session.lastPreviewAtMs = capturedAt
                val previewCopy = upright.copy(Bitmap.Config.ARGB_8888, false)
                try {
                    previewExecutor.execute { encodeRemotePreviewBitmap(session, previewCopy, frameId, capturedAt, cameraGeneration) }
                } catch (error: java.util.concurrent.RejectedExecutionException) {
                    previewCopy.recycle()
                    session.previewBusy.set(false)
                }
            }
            val stillCurrentFrame = {
                synchronized(gate) {
                    frameStillCurrent(active === session, session.cameraOpen, session.failed,
                        session.cameraGeneration, cameraGeneration)
                }
            }
            if (!work.runDetector) {
                // Depth is an independent consumer: it must not starve behind the 2D detector's
                // sampling state (thermal interval, or a disabled/failed detector). The detector
                // boxes are only an extra obstacle source, so a depth-only frame passes none.
                if (work.feedDepth) depthPipeline.onFrame(upright, capturedAt, session.frontFacing,
                    emptyList(), stillCurrentFrame)
                session.skipped++
                return
            }
            session.lastInferenceAtMs = capturedAt
            // ponytail: sparse image-difference proxy also reacts to lighting/camera motion; optical flow only if needed.
            val pixels = DoubleArray(256) { index ->
                val pixel = upright.getPixel((index % 16 * upright.width / 16).coerceAtMost(upright.width - 1),
                    (index / 16 * upright.height / 16).coerceAtMost(upright.height - 1))
                (Color.red(pixel) * .299 + Color.green(pixel) * .587 + Color.blue(pixel) * .114) / 255
            }
            val motion = session.previousPixels?.let { before -> pixels.indices.sumOf { abs(pixels[it] - before[it]) } / pixels.size }
            session.previousPixels = pixels
            if (motion != null && motion > .1) session.boostUntilMs = capturedAt + 1500
            val detections: List<DetectedObject>
            val detectorSource: String
            try {
                val detector = session.detector ?: detectorFactory().also { session.detector = it }
                detectorSource = detector.source
                detections = detector.detect(upright)
            } catch (error: Exception) {
                // AI inference failure must not tear down the live camera/video session.
                session.detectorDisabled = true
                journal.record("perception", "DetectorUnavailable", error = error.message)
                return
            }
            if (work.feedDepth) depthPipeline.onFrame(upright, capturedAt,
                session.frontFacing, detections, stillCurrentFrame)
            val elapsed = SystemClock.elapsedRealtime() - capturedAt
            session.inferences++
            session.latencies.addLast(elapsed)
            if (session.latencies.size > 256) session.latencies.removeFirst()
            val observation = PerceptionObservation(frameId, capturedAt, detections, elapsed, detectorSource, pixels.average(), motion)
            synchronized(gate) {
                if (!frameStillCurrent(active === session, session.cameraOpen, session.failed,
                        session.cameraGeneration, cameraGeneration)) return
                when {
                    elapsed > LivingReducer.FRAME_STALE_MS -> unknown("FrameStale")
                    pixels.average() < .025 -> {
                        session.lastPublishedAtMs = capturedAt
                        unknown("CameraObscured")
                    }
                    else -> {
                        world.observe(observation)
                        depthPipeline.observeObjects(detections, session.frontFacing,
                            upright.width, upright.height, capturedAt)
                        // C3: the shipped detector is 2D, so the honest forward clearance is
                        // "camera is live, distance unavailable". Publishing this (instead of leaving
                        // the field null) lets the console distinguish a running camera that cannot
                        // measure from a pipeline nobody wired, without inventing a metre value.
                        world.observe(dev.mibot.core.perception.ForwardClearance.monocular2d(capturedAt))
                        session.lastPublishedAtMs = capturedAt
                    }
                }
                val seconds = (SystemClock.elapsedRealtime() - session.startedAtMs).coerceAtLeast(1) / 1000.0
                world.update { it.copy(perception = it.perception.copy(cameraFps = session.frames / seconds,
                    inferenceFps = session.inferences / seconds, droppedFrames = session.skipped,
                    frontCamera = session.frontFacing, imageMirrored = false,
                    frameRotationDegrees = image.imageInfo.rotationDegrees,
                    meanInferenceLatencyMs = session.latencies.average(),
                    p95InferenceLatencyMs = session.latencies.sorted()[(kotlin.math.ceil(session.latencies.size * .95).toInt() - 1).coerceAtLeast(0)])) }
                val person = detections.filter { it.className == "person" }.maxByOrNull { it.confidence }
                // Facts for this exact frame, published from the same publication point as the observation
                // so a fact can never describe a frame the world state did not accept.
                visionFeed.publish(world.value.visionFacts(capturedAt, VisionSource.PHYSICAL))
                journal.record("perception", "PerceptionFrame", state = "frame=$frameId capturedAtMs=$capturedAt healthy=${world.value.perception.cameraHealthy} persons=${detections.count { it.className == "person" }} confidence=${person?.confidence} box=${person?.boundingBox}",
                    latencyMs = elapsed, result = detectorSource)
            }
        } catch (error: Throwable) {
            fail(session, "PerceptionFailed", error)
        } finally {
            if (oriented !== bitmap) oriented?.recycle()
            bitmap?.recycle()
            image.close()
        }
    }

    /** Runs off the camera analyzer; owns its own copied bitmap. */
    private fun encodeRemotePreviewBitmap(
        session: Session, upright: Bitmap, frameId: Long, capturedAt: Long, generation: Long
    ) {
        try {
            if (!isActive(session)) return
            if (remoteRtcEnabled()) remoteVideoSink?.invoke(upright, capturedAt)
            val epoch = remotePreview.beginFrame(capturedAt) ?: return
            val frame = encodePreview(upright, frameId, capturedAt) ?: return
            synchronized(gate) {
                if (frameStillCurrent(active === session, session.cameraOpen, session.failed,
                        session.cameraGeneration, generation)) remotePreview.publish(epoch, frame)
            }
        } catch (error: Throwable) {
            if (error is ThreadDeath || error is VirtualMachineError) throw error
            remotePreview.invalidate("ENCODING_FAILED")
            Log.w("MiBotCamera", "Preview processing failed", error)
        } finally {
            upright.recycle()
            session.previewBusy.set(false)
        }
    }

    private fun isActive(session: Session) = synchronized(gate) { active === session }
    private fun remoteRtcEnabled() = remoteVideoSink != null

    private fun encodePreview(bitmap: Bitmap, frameId: Long, capturedAt: Long): CameraPreviewStore.Frame? {
        val scale = minOf(1.0, CameraPreviewStore.MAX_DIMENSION.toDouble() / maxOf(bitmap.width, bitmap.height))
        val small = if (scale < 1) Bitmap.createScaledBitmap(bitmap,
            (bitmap.width * scale).toInt().coerceAtLeast(1), (bitmap.height * scale).toInt().coerceAtLeast(1), true) else bitmap
        return try {
            var lastQuality = 0
            var lastSize = 0
            val bytes = listOf(65, 50, 35, 20, 10).firstNotNullOfOrNull { quality ->
                lastQuality = quality
                val output = java.io.ByteArrayOutputStream(32 * 1024)
                if (!small.compress(Bitmap.CompressFormat.JPEG, quality, output)) return@firstNotNullOfOrNull null
                output.toByteArray().also { lastSize = it.size }
                    .takeIf { it.isNotEmpty() && it.size <= CameraPreviewStore.MAX_JPEG_BYTES }
            }
            if (bytes == null) {
                Log.w("MiBotCamera", "JPEG rejected size=${small.width}x${small.height} config=${small.config} quality=$lastQuality bytes=$lastSize")
                remotePreview.invalidate("ENCODING_FAILED")
                null
            } else {
                CameraPreviewStore.Frame(frameId, capturedAt, small.width, small.height, bytes)
            }
        } catch (error: Exception) {
            Log.w("MiBotCamera", "JPEG encoding exception size=${small.width}x${small.height} config=${small.config} type=${error.javaClass.simpleName}")
            remotePreview.invalidate("ENCODING_FAILED")
            null
        } finally {
            if (small !== bitmap) small.recycle()
        }
    }

    private fun fail(session: Session, event: String, error: Throwable) = synchronized(gate) {
        if (active !== session) return@synchronized
        session.failed = true
        val reason = "$event:${error.javaClass.simpleName}:${error.message.orEmpty().take(160)}"
        unknown(reason)
        journal.record("perception", event, error = error.message)
        main.post {
            if (isActive(session)) {
                stop() // Unbind usecases/close detector promptly; keep the failure visible until retry.
                synchronized(gate) { unknown(reason) }
            }
        }
    }

    /** Called under gate so shutdown cannot race a successful frame publication. */
    private fun unknown(error: String?) {
        depthPipeline.invalidate("CAMERA_UNAVAILABLE")
        // "CameraObscured" is detector-side scene health, not a camera failure: it must
        // mark inference unhealthy without discarding valid cached preview frames.
        if (CameraFailureText.invalidatesPreview(error)) remotePreview.invalidate(error)
        world.update { it.copy(perception = it.perception.copy(cameraHealthy = false, personVisible = null,
            objects = null, visibleObjects = null, personCount = null, primaryPerson = null,
            personFirstSeenAtMs = null, personLastSeenAtMs = null, personTrackingDurationMs = 0,
            personRecentlyLost = false, sceneBrightness = null, motionDetected = null, sceneChanged = null,
            inferenceFps = 0.0, cameraFps = 0.0, error = error)) }
    }

    @MainThread
    fun permissionDenied() {
        stop()
        synchronized(gate) { unknown("PermissionDenied") }
    }

    @MainThread
    override fun stop() {
        main.removeCallbacks(freshnessCheck)
        val previous = synchronized(gate) {
            val old = active
            active = null
            unknown(null)
            world.update { it.copy(perception = it.perception.copy(cameraRunning = false)) }
            // A stop is a real transition and is reported once. Frame ids keep increasing across
            // sessions (frameSequence is process-wide), so the feed needs no reset here.
            visionFeed.publish(world.value.visionFacts(SystemClock.elapsedRealtime(), VisionSource.PHYSICAL))
            old
        }
        analysis?.clearAnalyzer()
        cameraState?.let { state -> owner?.let { state.removeObservers(it) } }
        cameraState = null
        detachPreview()
        analysis?.let { provider?.unbind(it) }
        analysis = null
        owner = null
        depthPipeline.invalidate("CAMERA_UNAVAILABLE")
        if (previous != null) executor.execute {
            runCatching { previous.detector?.close() }.onFailure { journal.record("perception", "DetectorCloseFailed", error = it.message) }
            previous.detector = null
        }
    }

    @MainThread
    fun close() {
        if (closed) return
        stop()
        closed = true
        executor.shutdown()
        previewExecutor.shutdown()
        depthPipeline.close()
    }

    companion object {
        // Paired with the preview's process bootId, even if the ViewModel is recreated.
        private val frameSequence = AtomicLong()
    }
}
