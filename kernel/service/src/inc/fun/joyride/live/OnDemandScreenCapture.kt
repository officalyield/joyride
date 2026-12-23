package inc.`fun`.joyride.live

import android.accessibilityservice.AccessibilityService
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Display
import inc.`fun`.joyride.skydive.SkydiveWindows
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Live screen capture pipeline (default: Continuous 1 FPS real-time stream).
 *
 *  - MediaProjection + VirtualDisplay + ImageReader keep the LATEST screen frame warm in memory for the
 *    whole session (0 ms grab, no Accessibility screenshot rate limit).
 *  - If MediaProjection is unavailable/not granted (or stopped mid-session) it falls back gracefully to
 *    AccessibilityService.takeScreenshot(displayId).
 *  - Every frame is scaled to VisionProfile.maxSide, JPEG-encoded to raw < 48 KiB (derived from the
 *    64 KiB SCTP DataChannel cap) and sent as ONE `input.video.append` event.
 *  - CONTINUOUS (default): the real-time 1 FPS loop starts on the vision thread as soon as the session
 *    connects and sends a fresh JPEG heartbeat every 1000 ms even when the screen is identical — it never
 *    waits for speech or tool state and never hash-skips.
 *  - ON_DEMAND (optional): hash-deduplicated frames only on speech onset / UI actions / refresh_screen.
 */
internal class OnDemandScreenCapture(
    private val context: Context,
    private val ax: SkydiveWindows,
    private val projectionData: Intent?,
    private var screenWidth: Int,
    private var screenHeight: Int,
    private val profileProvider: () -> VisionProfile,
    private val gate: OnDemandVisionGate,
    private val sendFrame: (ByteArray) -> Boolean,
    private val onStats: (framesSent: Long) -> Unit,
) : AutoCloseable {
    companion object {
        private const val TAG = "Joyride"
        private const val MAX_FRAME_ATTEMPTS = 2
    }

    private val thread = HandlerThread("Gemini-vision").apply { start() }
    private val handler = Handler(thread.looper)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val mainExecutor = java.util.concurrent.Executor { command -> mainHandler.post(command) }

    @Volatile private var closed = false
    @Volatile private var framesSentCount = 0L
    @Volatile private var lastJpegBytes = 0

    // All fields below are confined to the vision HandlerThread.
    private var started = false
    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var heldImage: Image? = null
    private var fallbackMode = projectionData == null
    private var lastSentSignature: ByteArray? = null
    private var lastScreenshotAttemptAt = 0L

    /** Self-scheduling 1 FPS loop on the vision thread: sends every 1000 ms measured from the last frame. */
    private val continuousRunnable = object : Runnable {
        override fun run() {
            if (closed || gate.mode != VisionMode.CONTINUOUS) return
            val now = SystemClock.uptimeMillis()
            val decision = gate.onContinuousTick(now)
            if (decision.send) {
                val sent = attempt(now, decision.trigger, force = true)
                // A failed send (reconnect/first warm frame not ready) retries after a full second, never a hot loop.
                handler.postDelayed(this, if (sent) 20L else 1_000L)
            } else {
                handler.postDelayed(this, decision.retryAfterMs.coerceIn(20L, 1_000L))
            }
        }
    }

    val framesSent: Long get() = framesSentCount
    val lastFrameBytes: Int get() = lastJpegBytes
    val isFallbackCapture: Boolean get() = fallbackMode
    val isUsingMediaProjection: Boolean get() = !fallbackMode && mediaProjection != null

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            if (closed) return
            Log.w(TAG, "MediaProjection stopped — switching vision to Accessibility screenshot fallback")
            enterFallback()
        }
    }

    /** Start keeping the latest screen frame warm (called right after the connection opens). */
    fun start() {
        handler.post {
            if (closed || started) return@post
            started = true
            val data = projectionData
            if (data != null) {
                try {
                    val manager = context.getSystemService(MediaProjectionManager::class.java)
                        ?: throw IllegalStateException("No MediaProjectionManager")
                    val projection = manager.getMediaProjection(Activity.RESULT_OK, data)
                        ?: throw IllegalStateException("No MediaProjection")
                    mediaProjection = projection
                    projection.registerCallback(projectionCallback, handler)
                    fallbackMode = false
                    createVirtualDisplay()
                } catch (e: Exception) {
                    Log.w(TAG, "MediaProjection start failed (" + e.javaClass.simpleName + ") — using Accessibility screenshot fallback")
                    enterFallback()
                }
            } else {
                fallbackMode = true
                Log.i(TAG, "No MediaProjection grant — using Accessibility screenshot fallback")
            }
        }
    }

    private fun enterFallback() {
        releaseDisplay()
        runCatching { mediaProjection?.unregisterCallback(projectionCallback) }
        runCatching { mediaProjection?.stop() }
        mediaProjection = null
        fallbackMode = true
    }

    private fun createVirtualDisplay() {
        val projection = mediaProjection ?: return
        releaseDisplay()
        val profile = profileProvider()
        val (w, h) = FrameHash.fitWithin(profile.maxSide, screenWidth, screenHeight)
        val reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        reader.setOnImageAvailableListener({ r -> onImageAvailable(r) }, handler)
        val display = projection.createVirtualDisplay(
            "JoyrideGemini",
            w,
            h,
            context.resources.displayMetrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            handler,
        )
        imageReader = reader
        virtualDisplay = display
        Log.i(TAG, "Warm MediaProjection buffer ${w}x${h} (frames only sent on demand)")
    }

    private fun releaseDisplay() {
        runCatching { imageReader?.setOnImageAvailableListener(null, null) }
        runCatching { imageReader?.close() }
        imageReader = null
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { heldImage?.close() }
        heldImage = null
    }

    private fun onImageAvailable(reader: ImageReader) {
        if (closed || fallbackMode) return
        val image = try {
            reader.acquireLatestImage()
        } catch (_: Exception) {
            null
        } ?: return
        // Hold only the newest frame; the previous snapshot is released immediately.
        val old = heldImage
        heldImage = image
        runCatching { old?.close() }
    }

    // ---- Trigger inputs (any thread) ----------------------------------------------------

    /** User started speaking (first user transcript delta / start, or output.interrupted). */
    fun onUserSpeechActivity() {
        handler.post {
            if (closed) return@post
            val now = SystemClock.uptimeMillis()
            if (!gate.utteranceActive) {
                val decision = gate.onUserSpeechStart(now)
                if (decision.send) attempt(now, decision.trigger, force = false)
            } else {
                gate.onUserSpeechDelta(now)
            }
        }
    }

    fun onUserSpeechEnd() = handler.post { if (!closed) gate.onUserSpeechEnd(SystemClock.uptimeMillis()) }

    fun onTurnIdle() = handler.post { if (!closed) gate.onTurnIdle(SystemClock.uptimeMillis()) }

    fun onFunctionCallQueued() = handler.post { if (!closed) gate.onFunctionCallQueued() }

    fun onFunctionCallCompleted() = handler.post { if (!closed) gate.onFunctionCallCompleted(SystemClock.uptimeMillis()) }

    /** Result of an asynchronously started gated action frame (lets AX read and JPEG encode overlap). */
    class FrameCapture internal constructor() {
        internal val latch = CountDownLatch(1)
        internal val sent = AtomicBoolean(false)

        fun await(timeoutMs: Long): Boolean = try {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS) && sent.get()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    /**
     * Starts the gated action frame on the vision thread WITHOUT blocking the caller, so the tool thread
     * can read the AX tree concurrently while the warm frame is encoded. Await the returned capture.
     */
    fun beginActionFrame(force: Boolean): FrameCapture {
        val capture = FrameCapture()
        if (closed) {
            capture.latch.countDown()
            return capture
        }
        handler.post {
            try {
                if (!closed) {
                    val now = SystemClock.uptimeMillis()
                    gate.onTaskStart()
                    val trigger = if (force) VisionTrigger.REFRESH_SCREEN else VisionTrigger.ACTION_SETTLE
                    val decision = if (force) gate.onRefreshScreenRequest() else gate.onActionFrameRequest(now)
                    if (decision.send) capture.sent.set(attempt(now, trigger, force))
                    gate.onTaskEnd(SystemClock.uptimeMillis())
                }
            } finally {
                capture.latch.countDown()
            }
        }
        return capture
    }

    /**
     * Called synchronously from the tool worker right after a UI-mutating action settled (blocking
     * briefly until the warm frame is encoded & queued on the DataChannel) so the fresh frame travels
     * alongside the function_result. [force] = refresh_screen (bypasses the hash dedupe once).
     */
    fun captureActionFrame(force: Boolean): Boolean = beginActionFrame(force).await(2_500L)

    /** After a WebRTC reconnect: clear stale pending tool/utterance state in the vision gate. */
    fun onSessionReconnected() {
        handler.post { if (!closed) gate.reset() }
    }

    /**
     * Starts the real-time 1 FPS loop (idempotent). Called from the session host as soon as the session
     * connects on BOTH the paid WebRTC engine and the free-tier Bidi WebSocket engine; the first frame
     * fires immediately, then one fresh frame every 1000 ms regardless of speech/tool state.
     */
    fun startContinuous() {
        handler.post {
            if (closed || gate.mode != VisionMode.CONTINUOUS) return@post
            handler.removeCallbacks(continuousRunnable)
            handler.post(continuousRunnable)
        }
    }

    /** Backwards-compatible entry point: ensures the continuous 1 FPS loop is running. */
    fun onContinuousTick() = startContinuous()

    /**
     * Forces one fresh frame right now, outside the gate and without hash dedupe. Used for OpenRouter
     * turns/tool rounds and stall nudges so the screenshot attached is always the current screen.
     */
    fun requestImmediateFrame() {
        handler.post {
            if (closed) return@post
            val now = SystemClock.uptimeMillis()
            gate.onTaskStart()
            attempt(now, VisionTrigger.REFRESH_SCREEN, force = true)
            gate.onTaskEnd(SystemClock.uptimeMillis())
        }
    }

    /** Rotation / fold: rebuild the warm VirtualDisplay for the new display geometry. */
    fun resize(width: Int, height: Int) {
        handler.post {
            if (closed) return@post
            if (width == screenWidth && height == screenHeight) return@post
            screenWidth = width
            screenHeight = height
            if (!fallbackMode && mediaProjection != null) createVirtualDisplay()
        }
    }

    // ---- Capture & send (vision HandlerThread only) -------------------------------------

    private fun attempt(nowMs: Long, trigger: VisionTrigger, force: Boolean): Boolean {
        if (closed) return false
        val bitmap = grabWarmBitmap()
        if (bitmap == null) {
            gate.onCaptureFailed()
            return false
        }
        var scaled: Bitmap? = null
        try {
            val profile = profileProvider()
            val (w, h) = FrameHash.fitWithin(profile.maxSide, bitmap.width, bitmap.height)
            scaled = if (w == bitmap.width && h == bitmap.height) {
                bitmap.copy(Bitmap.Config.ARGB_8888, false)
            } else {
                Bitmap.createScaledBitmap(bitmap, w, h, true)
            }
            val signature = signatureOf(scaled)
            val changed = FrameHash.changed(lastSentSignature, signature, profile.diffThreshold)
            val continuous = trigger == VisionTrigger.CONTINUOUS
            // CONTINUOUS heartbeat frames are never skipped (even when identical); on-demand frames skip unchanged screens.
            if (!force && !continuous && !changed) {
                gate.onFrameAttempt(SystemClock.uptimeMillis(), trigger, sent = false)
                return false
            }
            val jpeg = encodeUnderLimit(scaled, profile.jpegQuality)
            if (jpeg == null || !GeminiLiveProtocol.fitsDataChannel(jpeg)) {
                gate.onCaptureFailed()
                return false
            }
            val ok = sendFrame(jpeg)
            val finishedAt = SystemClock.uptimeMillis()
            if (ok) {
                lastSentSignature = signature
                lastJpegBytes = jpeg.size
                gate.onFrameAttempt(finishedAt, trigger, sent = true)
                framesSentCount = gate.framesSent
                onStats(framesSentCount)
            } else {
                gate.onCaptureFailed()
            }
            return ok
        } catch (e: Exception) {
            Log.w(TAG, "Vision frame failed: " + e.javaClass.simpleName)
            gate.onCaptureFailed()
            return false
        } finally {
            runCatching { if (scaled != null && scaled !== bitmap) scaled.recycle() }
            runCatching { bitmap.recycle() }
        }
    }

    /** Latest MediaProjection snapshot (instant) or Accessibility screenshot fallback. */
    private fun grabWarmBitmap(): Bitmap? {
        if (!fallbackMode) {
            heldImage?.let { image ->
                val fromWarm = runCatching { imageToBitmap(image) }.getOrNull()
                if (fromWarm != null) return fromWarm
            }
        }
        return takeScreenshotBitmap()
    }

    private fun imageToBitmap(image: Image): Bitmap? {
        val plane = image.planes.firstOrNull() ?: return null
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val width = image.width
        val height = image.height
        if (width <= 0 || height <= 0 || pixelStride <= 0) return null
        val rowPadding = rowStride - pixelStride * width
        val paddedWidth = width + if (rowPadding > 0) rowPadding / pixelStride else 0
        val padded = Bitmap.createBitmap(paddedWidth, height, Bitmap.Config.ARGB_8888)
        buffer.rewind()
        padded.copyPixelsFromBuffer(buffer)
        if (paddedWidth == width) return padded
        val cropped = Bitmap.createBitmap(padded, 0, 0, width, height)
        padded.recycle()
        return cropped
    }

    /** Fallback capture via AccessibilityService.takeScreenshot (API 30+), with one short-interval retry. */
    @Suppress("DEPRECATION")
    private fun takeScreenshotBitmap(): Bitmap? {
        val now = SystemClock.uptimeMillis()
        if (now - lastScreenshotAttemptAt < 250L) {
            runCatching { Thread.sleep(250L - (now - lastScreenshotAttemptAt)) }
        }
        for (attempt in 0 until MAX_FRAME_ATTEMPTS) {
            lastScreenshotAttemptAt = SystemClock.uptimeMillis()
            val latch = CountDownLatch(1)
            var result: Bitmap? = null
            var errorCode = 0
            val callback = object : AccessibilityService.TakeScreenshotCallback {
                override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                    val buffer = screenshot.hardwareBuffer
                    try {
                        val hardware = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                        if (hardware != null) {
                            try {
                                // Copy to software pixels BEFORE closing the HardwareBuffer.
                                result = hardware.copy(Bitmap.Config.ARGB_8888, false)
                            } finally {
                                hardware.recycle()
                            }
                        }
                    } catch (_: Throwable) {
                        result = null
                    } finally {
                        runCatching { buffer.close() }
                        latch.countDown()
                    }
                }

                override fun onFailure(code: Int) {
                    errorCode = code
                    latch.countDown()
                }
            }
            mainHandler.post {
                runCatching { ax.takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, callback) }
                    .onFailure {
                        errorCode = -1
                        latch.countDown()
                    }
            }
            val completed = try {
                latch.await(1_600L, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                false
            }
            if (completed && result != null) return result
            if (!completed) return null
            if (errorCode == AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT && attempt == 0) {
                runCatching { Thread.sleep(450L) }
                continue
            }
            Log.w(TAG, "takeScreenshot failed code=$errorCode")
            return null
        }
        return null
    }

    private fun signatureOf(bitmap: Bitmap): ByteArray {
        val small = Bitmap.createScaledBitmap(bitmap, FrameHash.GRID, FrameHash.GRID, true)
        val pixels = IntArray(FrameHash.CELLS)
        small.getPixels(pixels, 0, FrameHash.GRID, 0, 0, FrameHash.GRID, FrameHash.GRID)
        if (small !== bitmap) small.recycle()
        return FrameHash.signature(pixels)
    }

    /**
     * Compress to JPEG under the DataChannel ceiling (derived from MAX_DATACHANNEL_MESSAGE_BYTES): lower
     * quality first, then downscale. Returns null only if every attempt fails.
     */
    private fun encodeUnderLimit(source: Bitmap, startQuality: Int): ByteArray? {
        var current: Bitmap = source
        try {
            for (pass in 0..2) {
                var quality = (startQuality - pass * 10).coerceIn(35, 90)
                while (quality >= 35) {
                    val out = ByteArrayOutputStream(32 * 1024)
                    val ok = runCatching { current.compress(Bitmap.CompressFormat.JPEG, quality, out) }.getOrDefault(false)
                    if (ok) {
                        val bytes = out.toByteArray()
                        if (GeminiLiveProtocol.fitsDataChannel(bytes)) return bytes
                    }
                    quality -= 14
                }
                if (pass == 2) break
                val w = maxOf(2, (current.width * 3 / 4) / 2 * 2)
                val h = maxOf(2, (current.height * 3 / 4) / 2 * 2)
                val smaller = runCatching { Bitmap.createScaledBitmap(current, w, h, true) }.getOrNull() ?: break
                if (current !== source) current.recycle()
                current = smaller
            }
            return null
        } finally {
            if (current !== source) runCatching { current.recycle() }
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        handler.post {
            releaseDisplay()
            runCatching { mediaProjection?.unregisterCallback(projectionCallback) }
            runCatching { mediaProjection?.stop() }
            mediaProjection = null
            thread.quitSafely()
        }
    }
}
