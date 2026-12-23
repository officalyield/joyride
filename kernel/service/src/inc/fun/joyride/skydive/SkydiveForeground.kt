package inc.`fun`.joyride.skydive

import android.accessibilityservice.AccessibilityService
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Rect
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.WindowManager
import android.widget.Toast
import inc.`fun`.joyride.MainActivity
import inc.`fun`.joyride.R
import inc.`fun`.joyride.StartWidget
import inc.`fun`.joyride.live.AccessibilityAxReader
import inc.`fun`.joyride.live.AxSnapshot
import inc.`fun`.joyride.live.GeminiBidiLiveSession
import inc.`fun`.joyride.live.GeminiLiveProtocol
import inc.`fun`.joyride.live.GeminiLiveSession
import inc.`fun`.joyride.live.LiveEngine
import inc.`fun`.joyride.live.OpenRouterFallbackSession
import inc.`fun`.joyride.live.GeminiLiveSettings
import inc.`fun`.joyride.live.GeminiLiveToolExecutor
import inc.`fun`.joyride.live.OnDemandScreenCapture
import inc.`fun`.joyride.live.OnDemandVisionGate
import inc.`fun`.joyride.live.VisionMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Foreground session host for the Gemini Live WebRTC engine (+ optional OpenRouter :free easter-egg
 * fallback). Keeps Joyride's overlays, accessibility service, widget and Quick Settings tile intact.
 *
 * Screen sharing (MediaProjection) stays warm for the whole session. In the default CONTINUOUS mode
 * OnDemandScreenCapture streams a fresh JPEG every 1000 ms from the moment the session connects
 * (real-time 1 FPS heartbeat, no waiting for speech/tools). ON_DEMAND remains a manual option.
 */
class SkydiveForeground : Service() {
    companion object {
        private val current = MutableStateFlow<SkydiveForeground?>(null)
        val session = current.asStateFlow()
        val active get() = current.value
        private const val TAG = "Joyride"
        private const val HOLD_LIMIT_MS = 10_000L
        private const val ANNOUNCEMENT_MS = 6_500L
        /** Keep a spoken caption readable for ~3.5 s after speech stops (never wipe it on an interrupt). */
        private const val TRANSCRIPT_HOLD_MS = 3_500L
        /** Accidental quick screen-off (power blip) can come back; only a real lock ends the session. */
        private const val SCREEN_OFF_GRACE_MS = 1_500L
    }

    private val main = Handler(Looper.getMainLooper())
    private val startedAt = SystemClock.elapsedRealtime()
    private lateinit var ax: SkydiveWindows
    private lateinit var screen: Rect
    /** One-shot guard: a rejected paid WebRTC start falls back to gemini-4-live only once per session. */
    private var freeTierFallbackUsed = false
    private var controls: SkydiveOverlays? = null
    private var gesture: SkydiveGesture? = null
    private var executor: GeminiLiveToolExecutor? = null
    private var live: LiveEngine? = null
    private var vision: OnDemandScreenCapture? = null
    private var settings: GeminiLiveSettings? = null
    private var target: SkydiveWindows.Target? = null
    private var transcriptHide: Runnable? = null
    private var lastTranscriptAt = 0L
    private var continuousMode = false
    /** Shared speakerphone/audio route for all 3 engines (restored on end()). */
    private var audioRouter: AudioRouter? = null

    internal val muted get() = live?.muted
    internal var axOverlayVisible: Boolean = false
        private set

    /** Number of screen frames actually transmitted in this session (continuous 1 FPS keeps a steady count). */
    val framesSent: Long get() = vision?.framesSent ?: 0L

    private val locked = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    // Give a quick screen-off/screen-on blip a short grace period before ending.
                    main.removeCallbacks(screenOffEnd)
                    main.postDelayed(screenOffEnd, SCREEN_OFF_GRACE_MS)
                }
                Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> main.removeCallbacks(screenOffEnd)
            }
        }
    }

    private val screenOffEnd = Runnable { if (active === this@SkydiveForeground) end("Screen locked") }

    private val sessionListener = object : GeminiLiveSession.Listener {
        override fun onConnected(first: Boolean) {
            main.post {
                if (active !== this@SkydiveForeground) return@post
                controls?.connected(true)
                vision?.start()
                if (first) {
                    MainActivity.update(if (muted == true) getString(R.string.microphone_muted) else getString(R.string.listening))
                    Log.i(TAG, "Gemini Live WebRTC connected in ${SystemClock.elapsedRealtime() - startedAt} ms")
                }
                if (axOverlayVisible) controls?.showAxMap(executor?.snapshot()?.text)
                observe()
                audioRouter?.reapply()
                main.postDelayed({ if (active === this@SkydiveForeground) audioRouter?.reapply() }, 350L)
                if (continuousMode) {
                    // Continuous 1 FPS: first heartbeat frame immediately, then one every 1000 ms.
                    vision?.startContinuous()
                }
            }
        }

        override fun onReconnected() {
            main.post {
                if (active !== this@SkydiveForeground) return@post
                // Drop stale pending tool/utterance gate state so the gate cannot stick after a reconnect.
                vision?.onSessionReconnected()
                if (continuousMode) vision?.startContinuous()
                // Re-apply speakerphone routing after WebRTC/Bidi audio restarts.
                audioRouter?.reapply()
                main.postDelayed({ if (active === this@SkydiveForeground) audioRouter?.reapply() }, 350L)
                MainActivity.update(getString(R.string.listening))
            }
        }

        override fun onStatus(text: String) {
            main.post { if (active === this@SkydiveForeground) MainActivity.update(text) }
        }

        override fun onInterrupted() {
            main.post {
                if (active !== this@SkydiveForeground) return@post
                // Don't wipe a caption that just appeared: an interruption (barge-in/echo) can fire mid-greeting.
                // Keep it readable for ~3.5 s after speech stops instead of flashing away within 1 second.
                val recentlyTranscribed = lastTranscriptAt > 0L &&
                    SystemClock.uptimeMillis() - lastTranscriptAt < TRANSCRIPT_HOLD_MS
                if (recentlyTranscribed) scheduleTranscriptHide(TRANSCRIPT_HOLD_MS)
                else {
                    transcriptHide?.let(main::removeCallbacks)
                    transcriptHide = null
                    controls?.hideTranscript()
                }
                MainActivity.update(getString(R.string.listening))
            }
        }

        override fun onTranscript(source: String, text: String, isFinal: Boolean) {
            if (source != "model" || text.isBlank()) return
            main.post {
                if (active !== this@SkydiveForeground) return@post
                transcriptHide?.let(main::removeCallbacks)
                transcriptHide = null
                lastTranscriptAt = SystemClock.uptimeMillis()
                controls?.showTranscript(text.trim().takeLast(160))
                if (isFinal) scheduleTranscriptHide(TRANSCRIPT_HOLD_MS)
            }
        }

        override fun onUserSpeechActivity() {
            vision?.onUserSpeechActivity()
        }

        override fun onUserSpeechEnd() {
            vision?.onUserSpeechEnd()
        }

        override fun onTurnIdle() {
            vision?.onTurnIdle()
        }

        override fun onFunctionCallQueued() {
            vision?.onFunctionCallQueued()
        }

        override fun onFunctionCallCompleted() {
            vision?.onFunctionCallCompleted()
        }

        override fun onStallNudgeSent() {
            // Push the current screenshot right alongside the silent nudge (never skipped).
            vision?.requestImmediateFrame()
        }

        override fun onToolCallBadge(text: String) {
            // Diagnostic only — never pop tool badges onto the top announcement banner.
            android.util.Log.d("Joyride", text)
            main.post {
                if (active !== this@SkydiveForeground) return@post
                MainActivity.update(text)
            }
        }

        override fun onMicrophoneStatus(resId: Int) {
            main.post { if (active === this@SkydiveForeground) MainActivity.update(getString(resId)) }
        }

        override fun onClosed(message: String) {
            main.post { if (active === this@SkydiveForeground) end(message) }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun scheduleTranscriptHide(delayMs: Long) {
        transcriptHide?.let(main::removeCallbacks)
        val hide = Runnable {
            transcriptHide = null
            controls?.hideTranscript()
        }
        transcriptHide = hide
        main.postDelayed(hide, delayMs)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop") {
            end()
            stopSelf()
            return START_NOT_STICKY
        }
        if (active != null) return START_NOT_STICKY
        val projection = intent?.getParcelableExtra("projection", Intent::class.java)
        val access = SkydiveWindows.instance
        if (access == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        val prefs = GeminiLiveSettings(this)
        val geminiKey = prefs.apiKey()
        val openRouterKey = prefs.openRouterKey()
        val useFallback = prefs.openRouterFallbackEnabled && !openRouterKey.isNullOrBlank()
        if (!useFallback && geminiKey.isNullOrBlank()) {
            MainActivity.update("Gemini Live API 키를 먼저 설정하세요.")
            stopSelf()
            return START_NOT_STICKY
        }
        settings = prefs
        freeTierFallbackUsed = false
        ax = access
        ax.dismissEndAlert()
        val manager = getSystemService(NotificationManager::class.java)!!
        manager.createNotificationChannel(NotificationChannel("session", getString(R.string.app_name), NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(this, 0, Intent(this, javaClass).setAction("stop"), PendingIntent.FLAG_IMMUTABLE)
        val note = Notification.Builder(this, "session").setSmallIcon(R.drawable.notification_cursor)
            .setContentTitle(getString(R.string.session_active)).setContentText(getString(R.string.session_notification_detail))
            .setContentIntent(stop).setOngoing(true).build()
        val types = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
            (if (projection != null) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0)
        try {
            startForeground(1, note, types)
        } catch (e: RuntimeException) {
            // Android 14+ throws SecurityException when RECORD_AUDIO/MediaProjection consent was revoked.
            Log.w(TAG, "startForeground failed: " + e.javaClass.simpleName)
            MainActivity.update("세션을 시작할 수 없습니다. 마이크 권한과 화면 캡처 권한을 다시 허용해 주세요.")
            stopSelf()
            return START_NOT_STICKY
        }
        current.value = this
        // Route all session audio to the loudspeaker (speakerphone) unless a headset is connected.
        audioRouter = AudioRouter(this).also { it.start() }
        registerReceiver(
            locked,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            },
            RECEIVER_NOT_EXPORTED,
        )
        try {
            screen = ax.getSystemService(WindowManager::class.java)!!.maximumWindowMetrics.bounds
            controls = SkydiveOverlays(ax, ANNOUNCEMENT_MS)
            gesture = SkydiveGesture(ax, screen, controls!!, HOLD_LIMIT_MS)
            axOverlayVisible = prefs.showAxOverlay
            continuousMode = prefs.visionMode == VisionMode.CONTINUOUS
            val toolExecutor = GeminiLiveToolExecutor(
                ax,
                gesture!!,
                controls!!,
                screen,
                object : GeminiLiveToolExecutor.Callbacks {
                    override fun onSnapshot(snapshot: AxSnapshot?) {
                        if (axOverlayVisible) controls?.showAxMap(snapshot?.text) else controls?.hideAxMap()
                    }
                    override fun startCaptureFrame(force: Boolean): OnDemandScreenCapture.FrameCapture? =
                        vision?.beginActionFrame(force)
                    override fun awaitCaptureFrame(capture: OnDemandScreenCapture.FrameCapture?) {
                        capture?.await(2_500L)
                    }
                    override fun onStatus(text: String) {
                        // Tool status stays off the top announcement banner (speech/transcript only).
                        android.util.Log.d("Joyride", text)
                        main.post {
                            if (active !== this@SkydiveForeground) return@post
                            MainActivity.update(text)
                        }
                    }
                    override fun axOverlayEnabled(): Boolean = axOverlayVisible
                },
            )
            executor = toolExecutor
            val model = prefs.model
            val session: LiveEngine = when {
                useFallback -> OpenRouterFallbackSession(
                    context = applicationContext,
                    settings = prefs,
                    apiKey = openRouterKey!!,
                    listener = sessionListener,
                    toolRunner = { call -> toolExecutor.execute(call) },
                    snapshotProvider = { toolExecutor.snapshot(force = true) },
                    freshFrameRequester = { vision?.requestImmediateFrame() },
                )
                GeminiLiveProtocol.isFreeBidi(model) -> GeminiBidiLiveSession(
                    context = applicationContext,
                    settings = prefs,
                    apiKey = geminiKey!!,
                    listener = sessionListener,
                    toolRunner = { call -> toolExecutor.execute(call) },
                    snapshotProvider = { toolExecutor.snapshot(force = true) },
                )
                else -> GeminiLiveSession(
                    context = applicationContext,
                    settings = prefs,
                    apiKey = geminiKey!!,
                    listener = sessionListener,
                    toolRunner = { call -> toolExecutor.execute(call) },
                    onPaidTierFailure = { code -> switchToFreeTier(code) },
                    snapshotProvider = { toolExecutor.snapshot(force = true) },
                )
            }
            live = session
            vision = OnDemandScreenCapture(
                context = applicationContext,
                ax = ax,
                projectionData = projection,
                screenWidth = screen.width(),
                screenHeight = screen.height(),
                profileProvider = { prefs.visionProfile },
                gate = OnDemandVisionGate(prefs.visionMode),
                sendFrame = { jpeg -> live?.sendVideoFrame(jpeg) == true },
                onStats = { count ->
                    main.post {
                        if (active === this@SkydiveForeground) {
                            MainActivity.update(getString(R.string.listening) + " · 화면 프레임 ${count}장 전송")
                        }
                    }
                },
            )
            MainActivity.update(getString(R.string.connecting))
            StartWidget.refresh(this)
            // Start from a known place, like the original Joyride: the launcher.
            runCatching { ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME) }
            session.connect()
        } catch (e: Exception) {
            Log.w(TAG, "Gemini Live start failed: " + e.javaClass.simpleName)
            end("Gemini Live 세션을 시작하지 못했습니다. 다시 시도하세요.")
        }
        return START_NOT_STICKY
    }

    fun onWindowContentChanged() {
        if (active !== this) return
        executor?.onWindowContentChanged()
        observe()
    }

    fun onUserTouch() = Unit

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        controls?.refreshInsets()
        if (::screen.isInitialized) observe()
    }

    fun observe() {
        if (active !== this) return
        val bounds = ax.getSystemService(WindowManager::class.java)!!.maximumWindowMetrics.bounds
        val resized = bounds != screen
        val next = runCatching { ax.target() }.getOrNull()
        if (!resized && target == next) return
        if (resized) {
            // The gesture mapper shares this Rect; invalidate old coordinates on rotation.
            screen.set(bounds)
            executor?.invalidate()
            vision?.resize(bounds.width(), bounds.height())
            controls?.refreshInsets()
        }
        controls?.targetChanged(next != null)
        target = next
    }

    internal fun setMicrophoneMuted(value: Boolean) {
        if (active !== this) return
        live?.setMicrophoneMuted(value)
    }

    /**
     * Called on the WebRTC engine's connect worker when `POST /v1beta/interactions` is rejected with
     * HTTP 400/403/429 (no paid-tier Live Interactions access on this key). Returns true when the host
     * takes over: the rejected engine is discarded and ONE free-tier `gemini-4-live` BidiGenerateContent
     * WebSocket session is started on the exact same warm capture, overlays, AX tree and tool executor.
     */
    private fun switchToFreeTier(httpCode: Int): Boolean {
        if (freeTierFallbackUsed || active !== this@SkydiveForeground) return false
        val prefs = settings ?: return false
        val key = prefs.apiKey().orEmpty()
        if (key.isBlank()) return false
        freeTierFallbackUsed = true
        main.post {
            if (active !== this@SkydiveForeground) return@post
            val exec = executor ?: return@post
            val old = live
            live = null
            runCatching { old?.close() }
            // Remember the free-tier model so the next session starts on the right engine directly.
            prefs.model = GeminiLiveProtocol.MODEL_FREE_4_LIVE
            val notice = "유료 WebRTC(HTTP $httpCode)가 막혀서 무료 티어 gemini-4-live(WebSocket)로 자동 전환했어요"
            MainActivity.update(notice)
            controls?.announce("무료 티어 gemini-4-live로 자동 전환했어요")
            val bidi = GeminiBidiLiveSession(
                context = applicationContext,
                settings = prefs,
                apiKey = key,
                listener = sessionListener,
                toolRunner = { call -> exec.execute(call) },
                snapshotProvider = { exec.snapshot(force = true) },
            )
            live = bidi
            bidi.connect()
        }
        return true
    }

    internal fun setAxOverlayVisible(value: Boolean) {
        if (active !== this) return
        axOverlayVisible = value
        settings?.showAxOverlay = value
        if (value) {
            main.post {
                val snap = executor?.snapshot(force = true) ?: AccessibilityAxReader.snapshot(
                    ax, screen.width(), screen.height(), SystemClock.uptimeMillis(),
                )
                controls?.showAxMap(snap?.text)
            }
        } else {
            controls?.hideAxMap()
        }
    }

    fun end(reason: String? = null, timedOut: Boolean = false) {
        if (active !== this) return
        current.value = null
        main.removeCallbacksAndMessages(null)
        transcriptHide = null
        lastTranscriptAt = 0L
        audioRouter?.stop()
        audioRouter = null
        runCatching { unregisterReceiver(locked) }
        // Capture before nulling the pipeline (the getter reads `vision`).
        val sentFrames = vision?.framesSent ?: 0L
        vision?.close()
        vision = null
        live?.close()
        live = null
        executor?.close()
        executor = null
        val pillShown = try {
            timedOut && reason != null && controls?.showEndPill(reason) == true
        } catch (e: RuntimeException) {
            Log.w(TAG, "Could not show timeout message", e)
            false
        }
        if (!pillShown) controls?.close()
        controls = null
        gesture = null
        StartWidget.refresh(this)
        val message = reason ?: "Session ended"
        MainActivity.update(reason.orEmpty())
        if (reason != null && !pillShown) Toast.makeText(this, reason, Toast.LENGTH_SHORT).show()
        Log.i(TAG, "$message · ${SystemClock.elapsedRealtime() - startedAt} ms · frames sent: $sentFrames")
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        end()
        super.onDestroy()
    }
}
