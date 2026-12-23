package inc.`fun`.joyride.live

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import inc.`fun`.joyride.skydive.SessionMicrophone
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * **Free-tier Gemini Live** session over the BidiGenerateContent WebSocket (`gemini-4-live`).
 *
 *  - `wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=…`
 *  - First frame: `{ setup: { model: "models/gemini-4-live", generationConfig: { responseModalities: ["AUDIO"],
 *    speechConfig: { voiceConfig: { prebuiltVoiceConfig: { voiceName } }, languageCode } },
 *    systemInstruction, tools: [{ functionDeclarations }], inputAudioTranscription, outputAudioTranscription } }`
 *  - Audio in: AudioRecord 16 kHz mono PCM16 (`VOICE_COMMUNICATION` + AcousticEchoCanceler when available)
 *    → `realtimeInput.audio` (`audio/pcm;rate=16000`) in 40 ms chunks. Mute sends `audioStreamEnd`.
 *  - Video in: the shared OnDemandScreenCapture continuous 1 FPS loop (default) → a fresh JPEG
 *    `realtimeInput.video` (`image/jpeg`) every 1000 ms from the moment the session connects;
 *    ON_DEMAND stays available as a manual option.
 *  - Audio out: AudioTrack 24 kHz mono PCM16 low-latency streaming ← `serverContent.modelTurn.parts[].inlineData`;
 *    flushed immediately on `interrupted`.
 *  - Tools: `toolCall.functionCalls[]` → the shared [GeminiLiveToolExecutor] (P0 cursor glide, 70 ms click,
 *    ACTION_CLICK fallback, Smart AX settle, SafetyGate) → `toolResponse.functionResponses[]`.
 *  - Transcripts: `serverContent.inputTranscription.text` / `serverContent.outputTranscription.text`,
 *    `interrupted`, `turnComplete`.
 *
 * Reuses the shared [OnDemandScreenCapture] + [OnDemandVisionGate], overlays and [LiveEngine] contract.
 */
internal class GeminiBidiLiveSession(
    private val context: Context,
    private val settings: GeminiLiveSettings,
    private val apiKey: String,
    private val listener: GeminiLiveSession.Listener,
    private val toolRunner: (ToolCallRequest) -> JSONObject,
    /** Fresh compact AX snapshot streamed to the model on speech onset and used by the stall nudge. */
    private val snapshotProvider: (() -> AxSnapshot?)? = null,
) : LiveEngine {

    companion object {
        private const val TAG = "Joyride"
        const val INPUT_SAMPLE_RATE = 16_000
        const val OUTPUT_SAMPLE_RATE = 24_000
        /** 40 ms of 16 kHz mono PCM16 — one realtimeInput.audio frame. */
        const val INPUT_CHUNK_BYTES = 1_280
        private const val MAX_VIDEO_BYTES = 512 * 1024
        private const val MAX_RECONNECT_ATTEMPTS = 3
        private const val INPUT_END_DELAY_MS = 1_200L
        private const val STALL_CHECK_DELAY_MS = 500L
        private const val SCREEN_CONTEXT_INTERVAL_MS = 1_200L
        /** Tail after the last played audio chunk during which the model is still considered "speaking". */
        private const val PLAYBACK_TAIL_MS = 300L
        /** Self-echo barge-in loop detection: N interruptions within this window → hold mic upload briefly. */
        private const val ECHO_LOOP_WINDOW_MS = 4_000L
        private const val ECHO_LOOP_THRESHOLD = 2
        private const val ECHO_GUARD_MS = 2_000L
        private const val ECHO_TAIL_MS = 350L

        /** Shared HTTP/2 pooled client: TLS handshake is reused across sessions. */
        private val http: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS) // long-lived WebSocket
                .writeTimeout(10, TimeUnit.SECONDS)
                .pingInterval(20, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .build()
        }
    }

    private class BidiConnectError(message: String) : Exception(message)

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "Gemini-Bidi") }.asCoroutineDispatcher()
    private val scope = CoroutineScope(worker + SupervisorJob())
    /** Blocking tool execution (confirmation dialogs) must not stall WebSocket callbacks. */
    private val tools = Executors.newSingleThreadExecutor { Thread(it, "Gemini-bidi-tools") }

    private val lock = Any()
    private val finishGuard = AtomicBoolean(false)
    private val cleanGuard = AtomicBoolean(false)

    @Volatile private var closed = false
    @Volatile private var closedByUser = false
    @Volatile private var ready = false
    @Volatile private var everConnected = false
    @Volatile private var reconnecting = false
    @Volatile private var micEnabled = false
    @Volatile private var recording = false
    @Volatile private var playing = false

    @Volatile private var socket: WebSocket? = null
    @Volatile private var setupDeferred: CompletableDeferred<Unit>? = null

    private var recorder: AudioRecord? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var micThread: Thread? = null

    private var track: AudioTrack? = null
    private var playbackThread: Thread? = null
    private val audioQueue = ArrayDeque<ByteArray>()
    private val audioLock = Object()

    private val outputTranscript = StringBuilder()

    // Per-turn stall watchdog state.
    private val turnTools = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile private var turnSeq: Int = 0
    @Volatile private var turnNudged: Boolean = false
    @Volatile private var lastTurnEndAt: Long = 0L
    @Volatile private var lastScreenContextAt: Long = 0L
    /** Last time a PCM chunk was written to AudioTrack (speaker output). */
    @Volatile private var lastPlayoutAtMs: Long = 0L
    /**
     * When a self-echo interruption loop is detected, mic upload is paused until this uptime deadline
     * (kept alive across the model's next utterance + 350 ms tail) so the greeting can finish instead
     * of being cut off by its own speaker echo. Barge-in resumes automatically afterwards.
     */
    @Volatile private var echoGuardUntilMs: Long = 0L
    private val interruptTimes = ArrayDeque<Long>()

    private val inputEnd = Runnable { if (!closed) listener.onUserSpeechEnd() }

    private val microphone = SessionMicrophone(
        record = { enabled, applied ->
            micEnabled = enabled
            main.post {
                if (closed) return@post
                if (enabled && ready) startMicrophone() else if (!enabled) stopMicrophone(sendEnd = true)
                applied()
            }
        },
        status = { resId -> main.post { listener.onMicrophoneStatus(resId) } },
    )

    override val muted: Boolean get() = microphone.muted
    override val isReady: Boolean get() = ready

    override fun setMicrophoneMuted(value: Boolean) = microphone.mute(value)

    // ---- Connect ------------------------------------------------------------------------

    override fun connect() {
        if (closed) return
        scope.launch {
            try {
                val deferred = openSocket()
                withTimeout(15_000) { deferred.await() }
            } catch (e: TimeoutCancellationException) {
                finish("Gemini 4 Live 연결 시간이 초과되었습니다. 다시 시도하세요.")
            } catch (e: BidiConnectError) {
                finish(e.message ?: "Gemini 4 Live 연결에 실패했습니다.")
            } catch (e: Exception) {
                finish("Gemini 4 Live 연결에 실패했습니다: " + (GeminiLiveProtocol.shortenServerMessage(e.message).ifBlank { e.javaClass.simpleName }))
            }
        }
    }

    /** Opens a BidiGenerateContent WebSocket and resolves when `setupComplete` arrives. */
    private fun openSocket(): CompletableDeferred<Unit> {
        val deferred = CompletableDeferred<Unit>()
        setupDeferred = deferred
        val request = Request.Builder()
            .url(GeminiLiveProtocol.bidiWebSocketUrl(apiKey))
            .build()
        socket = http.newWebSocket(request, socketListener)
        return deferred
    }

    private val socketListener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (closed || webSocket !== socket) {
                runCatching { webSocket.close(1000, null) }
                return
            }
            val setup = GeminiLiveProtocol.buildBidiSetup(
                GeminiLiveProtocol.BidiSetupConfig(
                    model = GeminiLiveProtocol.MODEL_FREE_4_LIVE,
                    voiceName = settings.voice,
                    languageCode = settings.languageCode,
                    systemInstruction = GeminiLiveSystemPrompt.forUser(settings.customPrompt),
                    toolDeclarations = GeminiLiveTools.declarations(),
                ),
            )
            val sent = webSocket.send(setup.toString())
            Log.i(TAG, "Bidi WebSocket open · setup sent=$sent · model=models/gemini-4-live")
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (webSocket !== socket) return
            handleServerMessage(text)
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            if (webSocket !== socket) return
            handleServerMessage(bytes.utf8())
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            runCatching { webSocket.close(1000, null) }
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (closed || closedByUser || webSocket !== socket) return
            val detail = GeminiLiveProtocol.parseGoogleError(reason) ?: GeminiLiveProtocol.shortenServerMessage(reason)
            if (!everConnected) {
                val message = if (code in 1000..1999) {
                    "Gemini 4 Live WebSocket 연결이 거부되었습니다 (code $code)" +
                        if (detail.isNotEmpty()) ": $detail" else ""
                } else {
                    GeminiLiveProtocol.httpErrorFor(code, settings.model, detail)
                }
                setupDeferred?.completeExceptionally(BidiConnectError(message))
            } else {
                scheduleReconnect(detail.ifBlank { "연결이 종료되었습니다 (code $code)" })
            }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (closed || closedByUser || webSocket !== socket) return
            val code = response?.code
            val body = runCatching { response?.body?.string() }.getOrNull()
            val server = GeminiLiveProtocol.parseGoogleError(body)
            val reason = when {
                code != null -> GeminiLiveProtocol.httpErrorFor(code, settings.model, server.orEmpty())
                else -> server ?: GeminiLiveProtocol.shortenServerMessage(t.message).ifBlank { t.javaClass.simpleName }
            }
            Log.w(TAG, "Bidi WebSocket failure: " + reason.take(160))
            if (!everConnected) {
                setupDeferred?.completeExceptionally(BidiConnectError(reason))
            } else {
                scheduleReconnect(reason)
            }
        }
    }

    private fun handleServerMessage(raw: String) {
        if (closed) return
        for (event in GeminiLiveProtocol.parseBidiServerMessage(raw)) {
            when (event) {
                GeminiLiveProtocol.BidiEvent.SetupComplete -> onSetupComplete()
                is GeminiLiveProtocol.BidiEvent.AudioOutput -> enqueueAudio(event.pcm)
                is GeminiLiveProtocol.BidiEvent.InputTranscription -> {
                    onUserInput()
                    listener.onUserSpeechActivity()
                    main.removeCallbacks(inputEnd)
                    main.postDelayed(inputEnd, INPUT_END_DELAY_MS)
                }
                is GeminiLiveProtocol.BidiEvent.OutputTranscription -> {
                    val text = synchronized(lock) {
                        outputTranscript.append(event.text)
                        outputTranscript.toString()
                    }.trim()
                    if (text.isNotEmpty()) listener.onTranscript("model", text, false)
                }
                GeminiLiveProtocol.BidiEvent.Interrupted -> {
                    val now = SystemClock.uptimeMillis()
                    var count = 0
                    val loop = synchronized(lock) {
                        interruptTimes.addLast(now)
                        while (interruptTimes.isNotEmpty() && now - interruptTimes.first() > ECHO_LOOP_WINDOW_MS) {
                            interruptTimes.removeFirst()
                        }
                        count = interruptTimes.size
                        count >= ECHO_LOOP_THRESHOLD
                    }
                    if (loop) {
                        // The model's own speaker output is feeding back into the mic and triggering barge-in.
                        // Hold mic upload while the restarted utterance plays (plus a short tail).
                        echoGuardUntilMs = now + ECHO_GUARD_MS
                        Log.w(TAG, "Bidi self-echo loop detected (interrupted x$count in 4s) — holding mic upload until next utterance ends")
                    }
                    flushAudioPlayback()
                    val pending = synchronized(lock) { outputTranscript.toString().trim().also { outputTranscript.clear() } }
                    if (pending.isNotEmpty()) listener.onTranscript("model", pending, true)
                    listener.onInterrupted()
                    // User barged in → speech-onset frame for the vision gate.
                    listener.onUserSpeechActivity()
                }
                GeminiLiveProtocol.BidiEvent.TurnComplete -> {
                    val text = synchronized(lock) { outputTranscript.toString().trim().also { outputTranscript.clear() } }
                    if (text.isNotEmpty()) listener.onTranscript("model", text, true)
                    lastTurnEndAt = SystemClock.uptimeMillis()
                    main.removeCallbacks(inputEnd)
                    listener.onUserSpeechEnd()
                    listener.onTurnIdle()
                    if (text.isNotEmpty()) scheduleStallCheck(text)
                }
                is GeminiLiveProtocol.BidiEvent.ToolCall -> runToolCalls(event.calls)
                is GeminiLiveProtocol.BidiEvent.ToolCallCancellation -> Unit
                is GeminiLiveProtocol.BidiEvent.GoAway -> main.post {
                    if (!closed) listener.onStatus("Gemini 4 Live 세션 시간이 곧 끝납니다. 이어서 다시 연결합니다.")
                }
                is GeminiLiveProtocol.BidiEvent.ServerError -> {
                    val message = GeminiLiveProtocol.serverErrorFor(event.code, event.message)
                    val quota = event.code.lowercase().let {
                        it.contains("rate_limit") || it.contains("quota") || it.contains("too_many") ||
                            it.contains("resource_exhausted") || it.contains("429")
                    }
                    if (quota) {
                        if (!everConnected) setupDeferred?.completeExceptionally(BidiConnectError(message))
                        finish(message)
                    } else main.post { if (!closed) listener.onStatus(message) }
                }
            }
        }
    }

    private fun onSetupComplete() {
        val first = !everConnected
        everConnected = true
        ready = true
        val resumed = reconnecting
        reconnecting = false
        Log.i(TAG, "Bidi setup complete (first=$first, resumed=$resumed)")
        setupDeferred?.complete(Unit)
        main.post {
            if (closed) return@post
            if (resumed) {
                listener.onReconnected()
            } else {
                microphone.connect()
                startPlayback()
                listener.onConnected(true)
            }
        }
    }

    private fun scheduleReconnect(reason: String) {
        if (closed || closedByUser || reconnecting) return
        reconnecting = true
        ready = false
        Log.w(TAG, "Bidi reconnect scheduled: " + reason.take(120))
        main.post { if (!closed) listener.onStatus("연결이 끊겨 재연결 중…") }
        scope.launch {
            var lastError: String? = null
            for (attempt in 1..MAX_RECONNECT_ATTEMPTS) {
                if (closed || closedByUser) return@launch
                delay((300L shl (attempt - 1)).coerceAtMost(2_400L))
                try {
                    runCatching { socket?.cancel() }
                    val deferred = openSocket()
                    withTimeout(12_000) { deferred.await() }
                    return@launch // onSetupComplete clears `reconnecting` and calls listener.onReconnected()
                } catch (e: Exception) {
                    lastError = e.message ?: e.javaClass.simpleName
                    Log.w(TAG, "Bidi reconnect attempt $attempt failed: " + e.javaClass.simpleName)
                }
            }
            if (!closed && !closedByUser) {
                reconnecting = false
                finish("세션 재연결에 실패했습니다. 다시 시도하세요." + (lastError?.let { " ($it)" } ?: ""))
            }
        }
    }

    // ---- Tools --------------------------------------------------------------------------

    private fun runToolCalls(calls: List<GeminiLiveProtocol.BidiFunctionCall>) {
        turnTools.addAndGet(calls.size)
        for (call in calls) listener.onFunctionCallQueued()
        tools.execute {
            val responses = ArrayList<GeminiLiveProtocol.BidiFunctionResponse>()
            try {
                for (call in calls) {
                    if (closed) return@execute
                    val request = ToolCallRequest(call.id, call.name, call.args)
                    val result: JSONObject = try {
                        toolRunner(request)
                    } catch (e: Exception) {
                        JSONObject().put("ok", false).put("error", "exception").put("message", e.message ?: "tool failed")
                    }
                    responses.add(GeminiLiveProtocol.BidiFunctionResponse(call.id, call.name, result))
                }
                if (!closed && responses.isNotEmpty()) {
                    val sent = sendRealtime { GeminiLiveProtocol.buildBidiToolResponses(responses) }
                    if (!sent) {
                        Log.w(TAG, "Bidi toolResponse NOT sent for ${responses.map { it.name }}")
                        main.post { if (!closed) listener.onStatus("도구 결과를 서버로 보내지 못했습니다 — 연결 상태를 확인하세요") }
                    }
                }
            } finally {
                if (!closed) for (i in calls.indices) listener.onFunctionCallCompleted()
            }
        }
    }

    // ---- Screen context + stall watchdog (shared StallGuard) ------------------------------

    /**
     * The Bidi engine previously never sent the compact AX tree to the model (only a JPEG on speech
     * onset). Stream it as realtimeInput.text on the user's utterance so the model can call
     * tap_element(#id) instead of guessing or stalling.
     */
    private fun onUserInput() {
        // Speaker echo can be transcribed as "user input". Never inject screen context / reset turn
        // state while the model's own output is still playing (plus 300 ms tail).
        if (isModelPlaying()) return
        val now = SystemClock.uptimeMillis()
        // A transcription chunk after the previous turn completed starts a new user turn.
        if (now - lastTurnEndAt > 120L) {
            turnSeq += 1
            turnTools.set(0)
            turnNudged = false
        }
        if (now - lastScreenContextAt >= SCREEN_CONTEXT_INTERVAL_MS) {
            lastScreenContextAt = now
            val ax = runCatching { snapshotProvider?.invoke()?.text }.getOrNull()
            if (!ax.isNullOrBlank()) {
                sendRealtime {
                    GeminiLiveProtocol.buildBidiRealtimeText("[현재 화면 UI 트리 — 이 #id로 tap_element 하세요]\n" + ax)
                }
            }
        }
    }

    private fun scheduleStallCheck(text: String) {
        val seq = turnSeq
        scope.launch {
            delay(STALL_CHECK_DELAY_MS)
            if (closed || seq != turnSeq) return@launch
            if (!StallGuard.shouldNudge(text, turnTools.get(), turnNudged)) return@launch
            turnNudged = true
            main.post { if (!closed) listener.onToolCallBadge(StallGuard.noToolBadge(text)) }
            val ax = runCatching { snapshotProvider?.invoke()?.text }.getOrNull()
            val sent = sendRealtime { GeminiLiveProtocol.buildBidiClientContentText(StallGuard.nudgeWithScreen(ax)) }
            Log.i(TAG, "Bidi stall nudge sent=$sent (tools=${turnTools.get()}, ax=${ax?.length ?: 0})")
            if (sent) listener.onStallNudgeSent()
        }
    }

    // ---- Input: microphone → realtimeInput.audio ----------------------------------------

    private fun startMicrophone() {
        if (recording || closed || !ready) return
        try {
            val min = AudioRecord.getMinBufferSize(
                INPUT_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            val bufferSize = maxOf(min, INPUT_CHUNK_BYTES * 4)
            @Suppress("MissingPermission")
            val record = AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                INPUT_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize,
            )
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                runCatching { record.release() }
                return
            }
            if (AcousticEchoCanceler.isAvailable()) {
                echoCanceler = AcousticEchoCanceler.create(record.audioSessionId)?.apply { enabled = true }
            }
            if (NoiseSuppressor.isAvailable()) {
                noiseSuppressor = NoiseSuppressor.create(record.audioSessionId)?.apply { enabled = true }
            }
            recorder = record
            recording = true
            record.startRecording()
            val reader = record
            micThread = Thread({
                val chunk = ByteArray(INPUT_CHUNK_BYTES)
                while (recording && !closed) {
                    val read = runCatching { reader.read(chunk, 0, chunk.size) }.getOrDefault(-1)
                    if (read < 0) break
                    if (read == 0 || !micEnabled || !ready) continue
                    // Self-echo guard only: skip upload while the model's restarted utterance plays (+ tail).
                    if (SystemClock.uptimeMillis() < echoGuardUntilMs) continue
                    val pcm = if (read == chunk.size) chunk.copyOf() else chunk.copyOf(read)
                    sendRealtime { GeminiLiveProtocol.buildBidiRealtimeAudio(pcm) }
                }
            }, "Gemini-bidi-mic").apply { start() }
            Log.i(TAG, "Bidi mic capture started (16 kHz PCM16, AEC=${echoCanceler?.enabled == true}, NS=${noiseSuppressor?.enabled == true})")
        } catch (e: Exception) {
            Log.w(TAG, "Bidi mic capture unavailable: " + e.javaClass.simpleName)
            recording = false
            runCatching { recorder?.release() }
            recorder = null
        }
    }

    private fun stopMicrophone(sendEnd: Boolean) {
        val wasRecording = recording
        recording = false
        if (!wasRecording) return
        runCatching { recorder?.stop() }
        runCatching { micThread?.join(300L) }
        micThread = null
        runCatching { echoCanceler?.release() }
        echoCanceler = null
        runCatching { noiseSuppressor?.release() }
        noiseSuppressor = null
        runCatching { recorder?.release() }
        recorder = null
        if (sendEnd && ready && !closed) sendRealtime { GeminiLiveProtocol.buildBidiAudioStreamEnd() }
    }

    // ---- Output: server audio → low-latency AudioTrack ----------------------------------

    private fun ensureAudioTrack(): AudioTrack? {
        track?.let { return it }
        return try {
            val min = AudioTrack.getMinBufferSize(
                OUTPUT_SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            val bufferSize = maxOf(min, OUTPUT_SAMPLE_RATE * 2 * 250 / 1000) // 250 ms
            val created = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(OUTPUT_SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build(),
                )
                .setBufferSizeInBytes(bufferSize)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .build()
            track = created
            runCatching { created.play() }
            created
        } catch (e: Exception) {
            Log.w(TAG, "Bidi audio playback unavailable: " + e.javaClass.simpleName)
            null
        }
    }

    private fun startPlayback() {
        if (playing) return
        val output = ensureAudioTrack() ?: return
        playing = true
        playbackThread = Thread({
            while (playing && !closed) {
                val chunk: ByteArray? = synchronized(audioLock) {
                    if (audioQueue.isEmpty()) {
                        runCatching { audioLock.wait(100L) }
                        null
                    } else {
                        audioQueue.removeFirst()
                    }
                }
                if (chunk != null) {
                    runCatching { output.write(chunk, 0, chunk.size, AudioTrack.WRITE_BLOCKING) }
                    val now = SystemClock.uptimeMillis()
                    lastPlayoutAtMs = now
                    // During an active self-echo guard, keep covering the model's next utterance + tail.
                    if (echoGuardUntilMs > 0L) {
                        if (now <= echoGuardUntilMs + 1_000L) echoGuardUntilMs = maxOf(echoGuardUntilMs, now + ECHO_TAIL_MS)
                        else echoGuardUntilMs = 0L
                    }
                }
            }
        }, "Gemini-bidi-playback").apply { start() }
    }

    /** True while model audio is playing or within the 300 ms playback tail. */
    private fun isModelPlaying(): Boolean {
        if (!playing) return false
        val queued = synchronized(audioLock) { audioQueue.isNotEmpty() }
        return queued || SystemClock.uptimeMillis() - lastPlayoutAtMs < PLAYBACK_TAIL_MS
    }

    private fun enqueueAudio(pcm: ByteArray) {
        if (closed || pcm.isEmpty()) return
        synchronized(audioLock) {
            if (audioQueue.size >= 600) return // ~24 s safety cap
            audioQueue.addLast(pcm)
            audioLock.notifyAll()
        }
    }

    /** `interrupted`: drop the queued playback immediately so barge-in is instant. */
    private fun flushAudioPlayback() {
        synchronized(audioLock) {
            audioQueue.clear()
            val output = track
            if (output != null) {
                runCatching { output.pause() }
                runCatching { output.flush() }
                runCatching { output.play() }
            }
            audioLock.notifyAll()
        }
    }

    private fun stopPlayback() {
        playing = false
        synchronized(audioLock) {
            audioQueue.clear()
            audioLock.notifyAll()
        }
        runCatching { playbackThread?.join(500L) }
        playbackThread = null
        runCatching { track?.stop() }
        runCatching { track?.release() }
        track = null
    }

    // ---- LiveEngine ---------------------------------------------------------------------

    private fun sendRealtime(build: () -> JSONObject): Boolean {
        val ws = socket ?: return false
        if (closed) return false
        return runCatching { ws.send(build().toString()) }.getOrDefault(false)
    }

    /** Gated JPEG frame from the shared On-Demand Burst Vision gate → `realtimeInput.video`. */
    override fun sendVideoFrame(jpeg: ByteArray): Boolean {
        if (!ready || closed || jpeg.isEmpty() || jpeg.size > MAX_VIDEO_BYTES) return false
        return sendRealtime { GeminiLiveProtocol.buildBidiRealtimeVideo(jpeg) }
    }

    override fun sendInputText(text: String): Boolean {
        if (!ready || closed) return false
        return sendRealtime { GeminiLiveProtocol.buildBidiClientContentText(text) }
    }

    // ---- Lifecycle ----------------------------------------------------------------------

    private fun finish(reason: String) {
        if (closedByUser) return
        if (!finishGuard.compareAndSet(false, true)) return
        closed = true
        ready = false
        main.post { listener.onClosed(reason) }
        scope.launch { cleanup() }
    }

    private fun cleanup() {
        if (!cleanGuard.compareAndSet(false, true)) return
        main.removeCallbacks(inputEnd)
        runCatching { socket?.close(1000, "bye") }
        socket = null
        setupDeferred = null
        stopMicrophone(sendEnd = false)
        stopPlayback()
        tools.shutdownNow()
        worker.close()
    }

    override fun close() {
        if (closed) {
            closedByUser = true
            return
        }
        closedByUser = true
        closed = true
        ready = false
        runCatching { socket?.close(1000, "bye") }
        main.postDelayed({ scope.launch { cleanup() } }, 120L)
    }
}
