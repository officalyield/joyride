package inc.`fun`.joyride.live

import android.content.Context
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
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.audio.JavaAudioDeviceModule
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Gemini Live session over **native WebRTC** (Live Interactions API, v1beta).
 *
 *  1. POST /v1beta/interactions (store:false, model, system_instruction, tools, generation_config) → interaction id
 *  2. Build an AUDIO-ONLY WebRTC PeerConnection (no continuous video RTP track — Free-tier quota saver):
 *       - Opus microphone track (SEND_RECV) + remote audio playout via JavaAudioDeviceModule (built-in AEC/NS/AGC)
 *       - recvonly video m-line (matches the official SDK; vision travels on the DataChannel instead:
 *         gated `input.video.append` JPEG frames sent only when speaking / after actions)
 *       - RTCDataChannel "events" (created BEFORE the offer so SCTP is in the SDP)
 *  3. POST /v1beta/interactions/{id}:webrtc with { offer_sdp } → { answer_sdp }
 *  4. Exchange JSON events over the "events" DataChannel (function_call/function_result, transcripts,
 *     output.interrupted, interaction.status_update, interaction.requires_reconnection, ...)
 *
 * Mute is done on the mic track (never input.audio.* on the DataChannel — the server rejects it on WebRTC).
 * On interaction.requires_reconnection the local audio track & microphone stay alive; only the
 * PeerConnection + DataChannel are rebuilt with a fresh SDP offer against the same interaction id.
 */
internal class GeminiLiveSession(
    private val context: Context,
    private val settings: GeminiLiveSettings,
    private val apiKey: String,
    private val listener: Listener,
    private val toolRunner: (ToolCallRequest) -> JSONObject,
    /**
     * Called from the connect worker when the initial POST /v1beta/interactions is rejected with
     * HTTP 400/403/429 (no paid-tier Live Interactions access). Return true when the host takes over
     * (e.g. switches to the free-tier gemini-4-live WebSocket session) so this engine closes quietly.
     */
    private val onPaidTierFailure: ((httpCode: Int) -> Boolean)? = null,
    /** Fresh compact AX snapshot used for the silent stall-recovery nudge. */
    private val snapshotProvider: (() -> AxSnapshot?)? = null,
) : LiveEngine {

    interface Listener {
        /** DataChannel "events" is open. [first] is false after a reconnect. */
        fun onConnected(first: Boolean)
        fun onReconnected()
        fun onStatus(text: String)
        fun onInterrupted()
        fun onTranscript(source: String, text: String, isFinal: Boolean)
        /** User started speaking (first user transcript activity or output.interrupted) → 1 speech-onset frame. */
        fun onUserSpeechActivity()
        fun onUserSpeechEnd()
        /** interaction.status_update -> idle: back to 0 FPS when nothing is pending. */
        fun onTurnIdle()
        fun onFunctionCallQueued()
        fun onFunctionCallCompleted()
        /** Short visible caption for overlays (e.g. `▶ open_app("youtube")`, `⚠ 도구 호출 없음`). */
        fun onToolCallBadge(text: String) {}
        /** Silent stall nudge was sent — push a fresh screen frame right now alongside the fresh AX tree. */
        fun onStallNudgeSent() {}
        fun onMicrophoneStatus(resId: Int)
        /** Final termination (not called after a user-initiated close()). */
        fun onClosed(message: String)
    }

    companion object {
        private const val TAG = "Joyride"
        private const val JSON_MEDIA = "application/json; charset=utf-8"
        private const val MAX_RECONNECT_ATTEMPTS = 3
        private const val STALL_CHECK_DELAY_MS = 700L
        private const val MAX_DATACHANNEL_MESSAGE_BYTES = GeminiLiveProtocol.MAX_DATACHANNEL_MESSAGE_BYTES
        /** Self-echo barge-in loop detection: N interruptions within this window → gate mic upload briefly. */
        private const val ECHO_LOOP_WINDOW_MS = 4_000L
        private const val ECHO_LOOP_THRESHOLD = 2
        private const val ECHO_GUARD_MS = 2_000L

        private var initialized = false

        @Synchronized
        private fun initializeOnce(context: Context) {
            if (initialized) return
            PeerConnectionFactory.initialize(
                PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
                    .setEnableInternalTracer(false)
                    .createInitializationOptions(),
            )
            initialized = true
        }
    }

    private class HttpStatus(val code: Int, val serverMessage: String = "") : Exception("HTTP $code")

    private class Description : SdpObserver {
        private val result = CompletableDeferred<SessionDescription?>()
        override fun onCreateSuccess(value: SessionDescription) { result.complete(value) }
        override fun onSetSuccess() { result.complete(null) }
        override fun onCreateFailure(message: String) { result.completeExceptionally(IllegalStateException(message)) }
        override fun onSetFailure(message: String) = onCreateFailure(message)
        suspend fun await(): SessionDescription? = withTimeout(10_000) { result.await() }
    }

    internal open class PeerEvents : PeerConnection.Observer {
        val gathered = CompletableDeferred<Unit>()
        var onLost: (() -> Unit)? = null
        var onConnected: (() -> Unit)? = null
        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {
            if (state == PeerConnection.IceGatheringState.COMPLETE) gathered.complete(Unit)
        }
        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {}
        override fun onIceConnectionReceivingChange(value: Boolean) {}
        override fun onIceCandidate(candidate: org.webrtc.IceCandidate) {}
        override fun onIceCandidatesRemoved(candidates: Array<org.webrtc.IceCandidate>) {}
        override fun onSignalingChange(state: PeerConnection.SignalingState) {}
        override fun onAddStream(stream: MediaStream) {}
        override fun onRemoveStream(stream: MediaStream) {}
        override fun onDataChannel(channel: DataChannel) {}
        override fun onRenegotiationNeeded() {}
        override fun onAddTrack(receiver: RtpReceiver, mediaStreams: Array<MediaStream>?) {
            val track = receiver.track()
            if (track != null && track.kind() == "audio") track.setEnabled(true)
        }
        override fun onConnectionChange(state: PeerConnection.PeerConnectionState) {
            when (state) {
                PeerConnection.PeerConnectionState.CONNECTED -> onConnected?.invoke()
                PeerConnection.PeerConnectionState.FAILED, PeerConnection.PeerConnectionState.CLOSED -> onLost?.invoke()
                else -> Unit
            }
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "Gemini-WebRTC") }.asCoroutineDispatcher()
    private val scope = CoroutineScope(worker + SupervisorJob())
    /** Blocking tool execution (confirmation dialog waits) must not stall WebRTC callbacks. */
    private val tools = Executors.newSingleThreadExecutor { Thread(it, "Gemini-tools") }
    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()
    private val tracker = GeminiLiveProtocol.TranscriptTracker()
    private val lock = Any()
    private val finishGuard = AtomicBoolean(false)
    private val cleanGuard = AtomicBoolean(false)
    private val userTranscripts = HashSet<String>()

    // Per-turn stall watchdog state (reset when the user starts a new utterance).
    private val turnTools = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile private var turnSeq: Int = 0
    @Volatile private var turnNudged: Boolean = false
    private val interruptTimes = ArrayDeque<Long>()

    @Volatile private var closed = false
    @Volatile private var closedByUser = false
    @Volatile private var ready = false
    @Volatile private var everConnected = false
    @Volatile private var reconnecting = false
    @Volatile private var serverTerminal = false
    @Volatile private var interactionId: String? = null

    // WebRTC objects (audio track & source live across reconnects; only the PeerConnection + DataChannel are rebuilt)
    private var egl: EglBase? = null
    private var factory: PeerConnectionFactory? = null
    private var pc: PeerConnection? = null
    private var pcEvents: PeerEvents? = null
    private var audioSource: AudioSource? = null
    private var micTrack: AudioTrack? = null
    private var channel: DataChannel? = null
    private var channelOpen = CompletableDeferred<Unit>()
    private var notifiedChannel: DataChannel? = null

    private val microphone = SessionMicrophone(
        record = { enabled, applied ->
            scope.launch {
                if (closed) return@launch
                try {
                    val peer = pc
                    val mic = micTrack
                    if (peer != null && mic != null) {
                        if (enabled) peer.setAudioRecording(true)
                        mic.setEnabled(enabled)
                        if (!enabled) peer.setAudioRecording(false)
                    }
                    main.post { if (!closed) applied() }
                } catch (_: Exception) {
                    finish("마이크 상태를 변경하지 못했습니다")
                }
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
                val id = createInteraction()
                interactionId = id
                Log.i(TAG, "Live interaction created: " + id.take(12))
                connectWebRtc(id, firstTime = true)
            } catch (e: HttpStatus) {
                // Free-tier keys are rejected by paid Live Interactions (HTTP 400/403/429): let the host
                // transparently switch to the free-tier gemini-4-live BidiGenerateContent WebSocket once.
                if (GeminiLiveProtocol.shouldFallbackToFreeTier(e.code) && !everConnected && !closedByUser &&
                    onPaidTierFailure?.invoke(e.code) == true
                ) {
                    finishGuard.set(true)
                    closed = true
                    ready = false
                    scope.launch { cleanup() }
                    return@launch
                }
                finish(GeminiLiveProtocol.httpErrorFor(e.code, settings.model, e.serverMessage))
            } catch (e: TimeoutCancellationException) {
                finish("Gemini Live 연결 시간이 초과되었습니다. 다시 시도하세요.")
            } catch (e: Exception) {
                Log.w(TAG, "Gemini Live connect failed: " + e.javaClass.simpleName)
                finish("Gemini Live 세션을 시작하지 못했습니다 (" + (e.message?.take(60) ?: e.javaClass.simpleName) + ")")
            }
        }
    }

    private fun createInteraction(): String {
        val body = GeminiLiveProtocol.buildCreateInteraction(settings.setupConfig())
        val response = postJson(GeminiLiveProtocol.interactionsUrl(), body)
        return GeminiLiveProtocol.parseInteractionId(response.toString())
            ?: throw IllegalStateException("세션 ID를 받지 못했습니다")
    }

    private fun postJson(url: String, body: JSONObject): JSONObject {
        val request = Request.Builder()
            .url(url)
            .header("x-goog-api-key", apiKey)
            .post(body.toString().toRequestBody(JSON_MEDIA.toMediaType()))
            .build()
        http.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw HttpStatus(response.code, GeminiLiveProtocol.parseGoogleError(text).orEmpty())
            }
            return runCatching { JSONObject(text) }.getOrElse { JSONObject() }
        }
    }

    /** Runs on the WebRTC worker thread. Creates the PeerConnection, offer, SDP exchange and waits for the channel. */
    private suspend fun connectWebRtc(id: String, firstTime: Boolean) {
        val peer = buildPeerConnection()
        val offer = Description().also { peer.createOffer(it, MediaConstraints()) }.await()!!
        Description().also { peer.setLocalDescription(it, offer) }.await()
        val events = pcEvents
        if (events != null) runCatching { withTimeout(4_000) { events.gathered.await() } }
        val offerSdp = peer.localDescription?.description ?: error("SDP offer missing")
        val answer = postJson(GeminiLiveProtocol.webrtcUrl(id), GeminiLiveProtocol.buildWebRtcBody(offerSdp))
        val answerSdp = GeminiLiveProtocol.parseAnswerSdp(answer.toString()) ?: error("answer_sdp missing")
        Description().also {
            peer.setRemoteDescription(it, SessionDescription(SessionDescription.Type.ANSWER, answerSdp))
        }.await()
        withTimeout(if (firstTime) 15_000 else 12_000) { channelOpen.await() }
    }

    private fun buildPeerConnection(): PeerConnection {
        val f = ensureFactory()
        if (audioSource == null) {
            audioSource = f.createAudioSource(MediaConstraints())
            micTrack = f.createAudioTrack("mic", audioSource).apply { setEnabled(false) }
        }
        val events = PeerEvents()
        val peer = checkNotNull(
            f.createPeerConnection(
                PeerConnection.RTCConfiguration(emptyList()).apply {
                    sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                    bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
                    tcpCandidatePolicy = PeerConnection.TcpCandidatePolicy.DISABLED
                },
                events,
            ),
        )
        pcEvents = events
        events.onLost = { onPeerLost("WebRTC 연결이 끊겼습니다") }
        events.onConnected = {
            scope.launch {
                delay(2_000)
                if (!closed && !closedByUser && pc === peer) {
                    val state = runCatching { peer.connectionState() }.getOrNull()
                    if (state == PeerConnection.PeerConnectionState.DISCONNECTED) onPeerLost("WebRTC 연결이 불안정합니다")
                }
            }
        }
        peer.setAudioPlayout(true)
        peer.setAudioRecording(false)
        checkNotNull(micTrack).let { mic ->
            peer.addTransceiver(mic, RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_RECV))
            // Reconnect rebuilds the PeerConnection only; microphone.connect() is not called again,
            // so restore the live mic state here or the microphone stays dead after reconnecting.
            val wantsMic = !microphone.muted && !closed
            mic.setEnabled(wantsMic)
            if (wantsMic) peer.setAudioRecording(true)
        }
        // Audio-only session with a recvonly video m-line (official SDK behaviour). Vision is sent as gated
        // input.video.append JPEG frames over the events DataChannel, NOT as a continuous RTP video track.
        peer.addTransceiver(
            MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO,
            RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY),
        )
        channel = null
        notifiedChannel = null
        channelOpen = CompletableDeferred()
        val dc = peer.createDataChannel(
            GeminiLiveProtocol.DATA_CHANNEL_LABEL,
            DataChannel.Init().apply { ordered = true },
        )
        channel = dc
        dc.registerObserver(dataChannelObserver)
        pc = peer
        return peer
    }

    private fun ensureFactory(): PeerConnectionFactory {
        factory?.let { return it }
        initializeOnce(context)
        val rootEgl = EglBase.create()
        egl = rootEgl
        val builder = PeerConnectionFactory.builder()
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(rootEgl.eglBaseContext, true, true))
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(rootEgl.eglBaseContext))
        val device = JavaAudioDeviceModule.builder(context.applicationContext)
            .setUseHardwareAcousticEchoCanceler(true)
            .setUseHardwareNoiseSuppressor(true)
            .createAudioDeviceModule()
        val created = try {
            builder.setAudioDeviceModule(device)
            builder.createPeerConnectionFactory()
        } finally {
            device.release()
        }
        factory = created
        return created
    }

    // ---- DataChannel --------------------------------------------------------------------

    private val dataChannelObserver = object : DataChannel.Observer {
        override fun onBufferedAmountChange(previousAmount: Long) {}
        override fun onStateChange() {
            val dc = channel ?: return
            when (dc.state()) {
                DataChannel.State.OPEN -> onChannelOpen(dc)
                DataChannel.State.CLOSED -> onChannelClosed(dc)
                else -> Unit
            }
        }
        override fun onMessage(buffer: DataChannel.Buffer) {
            if (buffer.data.remaining() > 256 * 1024) return
            val bytes = ByteArray(buffer.data.remaining())
            buffer.data.get(bytes)
            handleServerPayload(String(bytes, Charsets.UTF_8))
        }
    }

    private fun onChannelOpen(dc: DataChannel) {
        synchronized(lock) {
            if (closed || channel !== dc) return
            if (notifiedChannel === dc) return
            notifiedChannel = dc
        }
        ready = true
        val first = !everConnected
        everConnected = true
        reconnecting = false
        Log.i(TAG, "Events DataChannel open (first=" + first + ")")
        channelOpen.complete(Unit)
        if (first) {
            main.post {
                if (closed) return@post
                microphone.connect()
                listener.onConnected(true)
            }
        } else {
            main.post { if (!closed) listener.onReconnected() }
        }
    }

    private fun onChannelClosed(dc: DataChannel) {
        if (closed || closedByUser) return
        if (channel !== dc) return
        if (reconnecting) return
        ready = false
        if (serverTerminal) {
            finishCompleted()
        } else {
            onPeerLost("연결이 종료되었습니다")
        }
    }

    private fun sendEvent(event: JSONObject): Boolean {
        val dc = channel ?: return false
        if (dc.state() != DataChannel.State.OPEN) return false
        val bytes = event.toString().toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_DATACHANNEL_MESSAGE_BYTES) {
            Log.w(TAG, "Dropped DataChannel event ${event.optString("event_type")} (${bytes.size} bytes > $MAX_DATACHANNEL_MESSAGE_BYTES)")
            return false
        }
        return runCatching {
            synchronized(lock) { dc.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), false)) }
        }.getOrDefault(false)
    }

    /** Gated DataChannel video lane: ONE JPEG frame (raw < 48 KiB) as `input.video.append`. */
    override fun sendVideoFrame(jpeg: ByteArray): Boolean {
        if (!ready || !GeminiLiveProtocol.fitsDataChannel(jpeg)) return false
        return sendEvent(GeminiLiveProtocol.buildInputVideoAppend(jpeg))
    }

    /** Discrete text turn (gemini-live-1 only). */
    override fun sendInputText(text: String): Boolean {
        if (!ready || GeminiLiveProtocol.isDuplex(settings.model)) return false
        return sendEvent(GeminiLiveProtocol.buildInputText(text))
    }

    private fun handleServerPayload(raw: String) {
        if (closed) return
        val events = GeminiLiveProtocol.parseServerEvents(raw)
        for (event in events) {
            when (event) {
                is GeminiLiveProtocol.ServerEvent.Connected -> Unit
                is GeminiLiveProtocol.ServerEvent.Status -> {
                    when (event.status) {
                        "idle" -> listener.onTurnIdle()
                        "completed", "cancelled", "failed" -> serverTerminal = true
                        else -> Unit
                    }
                }
                GeminiLiveProtocol.ServerEvent.RequiresReconnection -> {
                    serverTerminal = false
                    requestReconnect(preemptive = true)
                }
                GeminiLiveProtocol.ServerEvent.Completed, GeminiLiveProtocol.ServerEvent.Cancelled -> {
                    serverTerminal = true
                    finishCompleted()
                }
                is GeminiLiveProtocol.ServerEvent.TranscriptStart -> {
                    val isUser = event.source == "user"
                    synchronized(lock) {
                        tracker.start(event.transcriptId, event.source)
                        if (isUser) userTranscripts.add(event.transcriptId)
                    }
                    if (isUser) {
                        beginNewUserTurn()
                        listener.onUserSpeechActivity()
                    }
                }
                is GeminiLiveProtocol.ServerEvent.TranscriptDelta -> {
                    val isUser: Boolean
                    val line: GeminiLiveProtocol.TranscriptTracker.Line?
                    synchronized(lock) {
                        isUser = userTranscripts.contains(event.transcriptId)
                        line = if (isUser) null else tracker.delta(event.transcriptId, event.text, event.transcriptionType)
                    }
                    if (isUser) {
                        listener.onUserSpeechActivity()
                    } else if (line != null) {
                        listener.onTranscript(line.source, line.text, false)
                    }
                }
                is GeminiLiveProtocol.ServerEvent.TranscriptStop -> {
                    val wasUser: Boolean
                    val line: GeminiLiveProtocol.TranscriptTracker.Line?
                    synchronized(lock) {
                        wasUser = userTranscripts.remove(event.transcriptId)
                        line = if (wasUser) null else tracker.stop(event.transcriptId)
                    }
                    if (wasUser) listener.onUserSpeechEnd()
                    else if (line != null) {
                        listener.onTranscript(line.source, line.text, true)
                        scheduleStallCheck(line.text)
                    }
                }
                GeminiLiveProtocol.ServerEvent.Interrupted -> {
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
                        // Speaker echo is barging in on the model's own voice → briefly gate mic upload so
                        // the restarted utterance can finish; barge-in resumes automatically after.
                        Log.w(TAG, "WebRTC self-echo loop detected (interrupted x$count in 4s) — gating mic upload for ${ECHO_GUARD_MS}ms")
                        startEchoGuard(now)
                    }
                    listener.onInterrupted()
                    // output.interrupted means the user started talking over the model → speech-onset frame.
                    listener.onUserSpeechActivity()
                }
                is GeminiLiveProtocol.ServerEvent.FunctionCall -> {
                    turnTools.incrementAndGet()
                    val request = ToolCallRequest(event.callId, event.name, event.arguments)
                    listener.onFunctionCallQueued()
                    tools.execute {
                        try {
                            if (closed) return@execute
                            val result: JSONObject = try {
                                toolRunner(request)
                            } catch (e: Exception) {
                                JSONObject().put("ok", false).put("error", "exception")
                                    .put("message", e.message ?: "tool failed")
                            }
                            if (closed) return@execute
                            val isError = !result.optBoolean("ok", false)
                            val sent = sendEvent(GeminiLiveProtocol.buildFunctionResult(request.id, request.name, isError, result))
                            if (!sent) {
                                Log.w(TAG, "function_result NOT sent (DataChannel not open) for ${request.name}")
                                main.post { if (!closed) listener.onStatus("도구 결과를 서버로 보내지 못했습니다 — 연결 상태를 확인하세요") }
                            }
                        } finally {
                            if (!closed) listener.onFunctionCallCompleted()
                        }
                    }
                }
                is GeminiLiveProtocol.ServerEvent.ServerError -> {
                    val message = GeminiLiveProtocol.serverErrorFor(event.code, event.message)
                    val quota = event.code.lowercase().let {
                        it.contains("rate_limit") || it.contains("quota") || it.contains("too_many") ||
                            it.contains("resource_exhausted")
                    }
                    if (quota) finish(message) else main.post { if (!closed) listener.onStatus(message) }
                }
            }
        }
    }

    // ---- Stall watchdog (shared StallGuard) ---------------------------------------------

    private fun beginNewUserTurn() {
        turnSeq += 1
        turnTools.set(0)
        turnNudged = false
    }

    /**
     * Called when a model transcript line finished. Waits briefly (a function_call can trail the speech
     * by a few hundred ms); if the turn ended up with 0 tool calls and only a promise/stall phrase,
     * sends ONE silent text nudge with a fresh AX tree so the model immediately calls the tool.
     * gemini-live-1 supports discrete text `input`; gemini-live-duplex-1 rejects it, so duplex only
     * shows the diagnostic badge.
     */
    private fun scheduleStallCheck(text: String) {
        val seq = turnSeq
        scope.launch {
            delay(STALL_CHECK_DELAY_MS)
            if (closed || seq != turnSeq) return@launch
            if (!StallGuard.shouldNudge(text, turnTools.get(), turnNudged)) return@launch
            turnNudged = true
            main.post { if (!closed) listener.onToolCallBadge(StallGuard.noToolBadge(text)) }
            if (GeminiLiveProtocol.isDuplex(settings.model)) {
                Log.i(TAG, "Stall detected (duplex has no text input, badge only): " + text.take(40))
                return@launch
            }
            val ax = runCatching { snapshotProvider?.invoke()?.text }.getOrNull()
            val sent = sendInputText(StallGuard.nudgeWithScreen(ax))
            Log.i(TAG, "Stall nudge sent=$sent (tools=${turnTools.get()}, ax=${ax?.length ?: 0})")
            if (sent) {
                // Fresh forced screenshot alongside the fresh AX tree so the next model turn sees the screen.
                listener.onStallNudgeSent()
            }
        }
    }

    // ---- Echo guard (self-echo restart loop breaker) ------------------------------------

    private fun startEchoGuard(nowMs: Long) {
        scope.launch {
            if (closed) return@launch
            val peer = pc
            val mic = micTrack
            if (peer != null && mic != null) {
                mic.setEnabled(false)
                peer.setAudioRecording(false)
            }
        }
        main.removeCallbacks(echoRestore)
        main.postDelayed(echoRestore, ECHO_GUARD_MS)
    }

    private val echoRestore = Runnable {
        if (closed || closedByUser) return@Runnable
        val wantsMic = !microphone.muted
        scope.launch {
            if (closed) return@launch
            val peer = pc
            val mic = micTrack
            if (peer != null && mic != null) {
                mic.setEnabled(wantsMic)
                if (wantsMic) peer.setAudioRecording(true)
            }
        }
    }

    // ---- Reconnection (interaction.requires_reconnection / unexpected drop) --------------

    private fun onPeerLost(reason: String) {
        if (closed || closedByUser || reconnecting) return
        if (!everConnected) {
            finish(reason)
            return
        }
        requestReconnect(preemptive = false)
    }

    private fun requestReconnect(preemptive: Boolean) {
        if (closed || closedByUser || reconnecting) return
        val id = interactionId ?: return
        reconnecting = true
        ready = false
        main.post {
            if (!closed) listener.onStatus(if (preemptive) "세션을 이어서 다시 연결합니다" else "연결이 끊겨 재연결 중…")
        }
        scope.launch {
            var lastError: Exception? = null
            for (attempt in 1..MAX_RECONNECT_ATTEMPTS) {
                if (closed || closedByUser) return@launch
                try {
                    disposePeerConnection()
                    connectWebRtc(id, firstTime = false)
                    lastError = null
                    break
                } catch (e: Exception) {
                    lastError = e
                    Log.w(TAG, "Reconnect attempt $attempt failed: " + e.javaClass.simpleName)
                    disposePeerConnection()
                    // Fast exponential backoff with jitter so retries never stampede the SDP endpoint.
                    val base = (300L shl (attempt - 1)).coerceAtMost(2_400L)
                    delay(base + kotlin.random.Random.nextLong(0L, 180L))
                }
            }
            if (lastError != null && !closed && !closedByUser) {
                reconnecting = false
                finish(
                    when (lastError) {
                        is HttpStatus -> GeminiLiveProtocol.httpErrorFor(lastError.code, settings.model, lastError.serverMessage)
                        is TimeoutCancellationException -> "재연결 시간이 초과되었습니다. 다시 시도하세요."
                        else -> "세션 재연결에 실패했습니다. 다시 시도하세요."
                    },
                )
            }
        }
    }

    private fun disposePeerConnection() {
        ready = false
        notifiedChannel = null
        main.removeCallbacks(echoRestore)
        channelOpen = CompletableDeferred()
        runCatching { channel?.unregisterObserver() }
        runCatching { channel?.close() }
        runCatching { channel?.dispose() }
        channel = null
        runCatching { pc?.dispose() }
        pc = null
        pcEvents = null
    }

    // ---- Finish / close -----------------------------------------------------------------

    private fun finishCompleted() {
        if (closedByUser) return
        if (!finishGuard.compareAndSet(false, true)) return
        closed = true
        ready = false
        notifyClosed("세션이 종료되었습니다")
        scope.launch { cleanup() }
    }

    private fun finish(reason: String) {
        if (closedByUser) return
        if (!finishGuard.compareAndSet(false, true)) return
        closed = true
        ready = false
        notifyClosed(reason)
        scope.launch { cleanup() }
    }

    private fun notifyClosed(message: String) {
        main.post { listener.onClosed(message) }
    }

    private fun cleanup() {
        if (!cleanGuard.compareAndSet(false, true)) return
        // Never wipe the main queue here: the onClosed notification is posted there and removing it
        // would leave the session host stuck in a live state forever. Other callbacks guard on `closed`.
        main.removeCallbacks(echoRestore)
        disposePeerConnection()
        runCatching { micTrack?.dispose() }
        micTrack = null
        runCatching { audioSource?.dispose() }
        audioSource = null
        runCatching { factory?.dispose() }
        factory = null
        runCatching { egl?.release() }
        egl = null
        runCatching { http.dispatcher.executorService.shutdown() }
        runCatching { http.connectionPool.evictAll() }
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
        // Politely complete the server-side interaction, then dispose the local WebRTC stack.
        runCatching { sendEvent(GeminiLiveProtocol.buildInteractionComplete()) }
        main.postDelayed({ scope.launch { cleanup() } }, 120L)
    }
}
