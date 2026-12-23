package inc.`fun`.joyride.live

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Easter-egg fallback for users without Gemini access: OpenRouter **:free** vision models.
 *
 *  - Auto-picks the :free vision model by priority speed > intelligence > audio > live via OpenRouterFreePicker.
 *  - Shared fast path with the Gemini lane: the exact same warm MediaProjection buffer, OnDemandScreenCapture,
 *    compact #N AX tree, SafetyGate + overlays (through the same toolRunner). Every user turn and every tool
 *    round attaches the freshest warm-buffer screenshot (forced capture, never gate/hash skipped) + fresh AX tree.
 *  - Persistent OkHttp HTTP/2 client, SSE streaming (`stream: true`) for low first-token latency,
 *    native OpenAI `tools` when the model supports them and strict compact-JSON tool fallback otherwise.
 *  - Zero-stall failover: 429/404/5xx/timeout immediately tries the next ranked :free model and cools the
 *    failed one down for 60 s so later turns skip it.
 *  - Voice: Android SpeechRecognizer (ko-KR) + TextToSpeech. If the selected model accepts audio input,
 *    the last ~8 s 16 kHz PCM16 WAV clip is attached as an `input_audio` part too.
 */
internal class OpenRouterFallbackSession(
    private val context: Context,
    private val settings: GeminiLiveSettings,
    private val apiKey: String,
    private val listener: GeminiLiveSession.Listener,
    private val toolRunner: (ToolCallRequest) -> JSONObject,
    private val snapshotProvider: () -> AxSnapshot?,
    /** Forces an immediate warm-buffer screenshot outside the vision gate/hash (never skipped). */
    private val freshFrameRequester: (() -> Unit)? = null,
) : LiveEngine {
    companion object {
        private const val TAG = "Joyride"
        private const val JSON_MEDIA = "application/json; charset=utf-8"
        private const val MAX_TOOL_ROUNDS = 8
        private const val MAX_AUDIO_MS = 8_000
        private const val MAX_HISTORY_MESSAGES = 8

        // Shared HTTP/2 pooled client → no TLS handshake per turn.
        private val http: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(8, TimeUnit.SECONDS)
                .readTimeout(45, TimeUnit.SECONDS)
                .writeTimeout(15, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .build()
        }

        @Volatile private var cachedModels: List<OpenRouterModel>? = null
        @Volatile private var cachedAtMs: Long = 0L
        private const val MODEL_CACHE_MS = 10 * 60_000L
    }

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "OpenRouter-turn") }.asCoroutineDispatcher()
    private val scope = CoroutineScope(worker + SupervisorJob())

    @Volatile private var closed = false
    @Volatile private var ready = false
    @Volatile private var mutedFlag = false
    @Volatile private var listening = false
    @Volatile private var processing = false
    @Volatile private var firstPartial = true
    @Volatile private var waitForSpeech = false
    @Volatile private var latestJpeg: ByteArray? = null
    @Volatile private var frameSeq = 0L
    @Volatile private var currentModelId: String = ""
    @Volatile private var currentModelAudio: Boolean = false

    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    @Volatile private var ttsReady = false
    private var utteranceSeq = 0
    private val modelsById = HashMap<String, OpenRouterModel>()
    private var failover: OpenRouterFreePicker.Failover = OpenRouterFreePicker.Failover(OpenRouterFreePicker.CURATED_FALLBACK)
    private val openTools: JSONArray = OpenRouterFreePicker.toolsToOpenAi(GeminiLiveTools.declarations())
    private val history = ArrayList<JSONObject>()

    // Optional native-audio attachment for audio-capable :free models.
    private val ring = OpenRouterAudio.PcmRingBuffer()
    private var recorder: AudioRecord? = null
    @Volatile private var recording = false
    private var recordThread: Thread? = null

    private val finishGuard = AtomicBoolean(false)
    private val cleanGuard = AtomicBoolean(false)

    override val muted: Boolean get() = mutedFlag
    override val isReady: Boolean get() = ready

    override fun connect() {
        if (closed) return
        main.post { initEngine() }
        scope.launch { loadModelsAndHandshake() }
    }

    override fun setMicrophoneMuted(value: Boolean) {
        mutedFlag = value
        listener.onStatus(if (value) "마이크 음소거됨" else "듣는 중")
        if (value) {
            main.post {
                runCatching { recognizer?.cancel() }
                listening = false
            }
        } else {
            main.postDelayed({ startListening() }, 120L)
        }
    }

    /** Stores the latest JPEG frame (continuous 1 FPS ticks + forced fresh frames). */
    override fun sendVideoFrame(jpeg: ByteArray): Boolean {
        if (closed || !GeminiLiveProtocol.fitsDataChannel(jpeg)) return false
        latestJpeg = jpeg.copyOf()
        frameSeq++
        return true
    }

    override fun sendInputText(text: String): Boolean {
        if (closed || !ready || processing) return false
        processing = true
        scope.launch { runTurn(text, triggerSpeechFrame = false) }
        return true
    }

    // ---- Setup (main thread) ------------------------------------------------------------

    private fun initEngine() {
        if (closed) return
        tts = TextToSpeech(context) { status ->
            ttsReady = status == TextToSpeech.SUCCESS
            if (ttsReady) {
                runCatching { tts?.language = Locale.KOREAN }
                // Always play the spoken answer through the media/loudspeaker path (never stuck on earpiece).
                runCatching {
                    tts?.setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build(),
                    )
                }
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) = Unit
                    override fun onDone(utteranceId: String?) = onSpeechFinished()
                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) = onSpeechFinished()
                    override fun onError(utteranceId: String?, errorCode: Int) = onSpeechFinished()
                })
            }
        }
        recognizer = SpeechRecognizer.createSpeechRecognizer(context).apply {
            setRecognitionListener(recognitionListener)
        }
    }

    private fun startRecording() {
        if (recording || closed) return
        try {
            val min = AudioRecord.getMinBufferSize(OpenRouterAudio.SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val bufferSize = maxOf(min, OpenRouterAudio.SAMPLE_RATE * OpenRouterAudio.BYTES_PER_SAMPLE / 2) // 500 ms
            @Suppress("MissingPermission")
            val record = AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                OpenRouterAudio.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize,
            )
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                runCatching { record.release() }
                return
            }
            recorder = record
            recording = true
            record.startRecording()
            recordThread = Thread({
                val chunk = ByteArray(1_280) // 40 ms
                while (recording && !closed) {
                    val read = runCatching { record.read(chunk, 0, chunk.size) }.getOrDefault(-1)
                    if (read > 0) ring.write(chunk, 0, read)
                }
            }, "OpenRouter-mic").apply { start() }
        } catch (e: Exception) {
            Log.w(TAG, "OpenRouter mic capture unavailable: " + e.javaClass.simpleName)
            recording = false
            runCatching { recorder?.release() }
            recorder = null
        }
    }

    private fun stopRecording() {
        recording = false
        runCatching { recorder?.stop() }
        // Let the reader thread leave read() before releasing the native AudioRecord.
        runCatching { recordThread?.join(400L) }
        recordThread = null
        runCatching { recorder?.release() }
        recorder = null
    }

    // ---- Model discovery & handshake (worker) ------------------------------------------

    private fun loadModelsAndHandshake() {
        val now = SystemClock.uptimeMillis()
        var models = cachedModels?.takeIf { now - cachedAtMs < MODEL_CACHE_MS }
        if (models == null) {
            models = fetchModels()
            if (models != null && models.isNotEmpty()) {
                cachedModels = models
                cachedAtMs = now
            }
        }
        val effective = models?.takeIf { it.isNotEmpty() } ?: OpenRouterFreePicker.CURATED_FALLBACK
        modelsById.clear()
        effective.forEach { modelsById[it.id] = it }
        OpenRouterFreePicker.CURATED_FALLBACK.forEach { modelsById.putIfAbsent(it.id, it) }

        val best = OpenRouterFreePicker.pickBest(effective) ?: OpenRouterFreePicker.CURATED_FALLBACK.first()
        failover = OpenRouterFreePicker.Failover(effective)
        currentModelId = best.id
        currentModelAudio = best.hasAudio
        settings.openRouterModel = best.id
        Log.i(TAG, "OpenRouter :free pick: " + best.id + " (audio=" + best.hasAudio + ", tools=" + best.supportsTools + ")")
        if (closed) return
        ready = true
        main.post {
            if (closed) return@post
            startRecording()
            listener.onConnected(true)
            listener.onStatus("OpenRouter :free · " + best.id)
            startListening()
        }
    }

    private fun fetchModels(): List<OpenRouterModel>? {
        return try {
            val request = Request.Builder()
                .url(OpenRouterFreePicker.MODELS_URL)
                .header("Authorization", "Bearer $apiKey")
                .header("HTTP-Referer", "https://joyride.local")
                .header("X-Title", "Joyride Gemini Live")
                .get()
                .build()
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                val text = response.body?.string().orEmpty()
                OpenRouterFreePicker.parseModelsJson(text).takeIf { it.isNotEmpty() }
            }
        } catch (e: Exception) {
            Log.w(TAG, "OpenRouter model list failed (" + e.javaClass.simpleName + ") — using curated list")
            null
        }
    }

    // ---- Speech recognition (main thread) ----------------------------------------------

    private val recognitionListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            listening = true
        }
        override fun onBeginningOfSpeech() = Unit
        override fun onRmsChanged(rmsdB: Float) = Unit
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEndOfSpeech() = Unit
        override fun onEvent(eventType: Int, params: Bundle?) = Unit

        override fun onPartialResults(partialResults: Bundle?) {
            if (mutedFlag || processing || closed) return
            val text = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
            if (text.isNotEmpty() && firstPartial) {
                firstPartial = false
                // Speech onset → On-Demand gate grabs ONE warm frame (hash-deduped).
                listener.onUserSpeechActivity()
            }
        }

        override fun onResults(results: Bundle?) {
            listening = false
            val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
            listener.onUserSpeechEnd()
            if (mutedFlag || closed) return
            if (text.isEmpty()) {
                main.postDelayed({ startListening() }, 250L)
                return
            }
            if (firstPartial) {
                // Very short utterance: no partial arrived, still request the speech-onset frame.
                firstPartial = false
                listener.onUserSpeechActivity()
            }
            processing = true
            scope.launch { runTurn(text, triggerSpeechFrame = false) }
        }

        override fun onError(error: Int) {
            listening = false
            if (closed) return
            when (error) {
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                    listener.onStatus("음성 인식 마이크 권한이 필요합니다")
                    return
                }
                SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                    main.postDelayed({ startListening() }, 300L)
                    return
                }
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY, SpeechRecognizer.ERROR_CLIENT -> {
                    main.postDelayed({ startListening() }, 700L)
                    return
                }
                else -> main.postDelayed({ startListening() }, 900L)
            }
        }
    }

    private fun startListening() {
        // Never listen while a turn is being processed or TTS is still speaking (no self-echo barge-in).
        if (closed || mutedFlag || processing || listening || waitForSpeech) return
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ko-KR")
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "ko-KR")
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
        firstPartial = true
        runCatching {
            recognizer?.startListening(intent)
            listening = true
        }.onFailure { listening = false }
    }

    private fun onSpeechFinished() {
        if (closed) return
        waitForSpeech = false
        main.post { finishTurn() }
    }

    private fun finishTurn() {
        processing = false
        waitForSpeech = false
        listener.onTurnIdle()
        main.postDelayed({ startListening() }, 120L)
    }

    private fun speak(text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        listener.onTranscript("model", clean, true)
        if (ttsReady) {
            waitForSpeech = true
            utteranceSeq++
            val queued = runCatching {
                tts?.speak(clean.take(600), TextToSpeech.QUEUE_FLUSH, null, "or_$utteranceSeq")
            }.getOrDefault(TextToSpeech.ERROR) == TextToSpeech.SUCCESS
            if (!queued) onSpeechFinished()
        } else {
            main.post { finishTurn() }
        }
    }

    // ---- Conversation turn (worker) ----------------------------------------------------

    private suspend fun runTurn(userText: String, triggerSpeechFrame: Boolean) {
        val frameBefore = frameSeq
        if (triggerSpeechFrame) main.post { listener.onUserSpeechActivity() }
        // Always attach the freshest warm-buffer screenshot: force a capture outside the gate/hash.
        freshFrameRequester?.invoke()
        try {
            // Wait briefly for the forced fresh frame to land; on the first turn wait a bit longer
            // (screenshot fallback can take up to ~1.6 s) so the model is never blind.
            awaitSpeechFrame(frameBefore, if (latestJpeg == null) 1_800L else 800L)
            val messages = JSONArray()
            messages.put(JSONObject().put("role", "system").put("content", buildSystemPrompt()))
            synchronized(history) { for (i in 0 until history.size) messages.put(history[i]) }
            val userContent = JSONArray()
            val snap = snapshotProvider()
            userContent.put(OpenRouterAudio.textPart(userPromptText(userText, snap)))
            // BUG FIX: the speech-onset screenshot was built but never added to the user message.
            latestJpeg?.let { userContent.put(OpenRouterAudio.imagePart(Base64.encodeToString(it, Base64.NO_WRAP))) }
            if (currentModelAudio) {
                val maxBytes = OpenRouterAudio.SAMPLE_RATE * OpenRouterAudio.BYTES_PER_SAMPLE * (MAX_AUDIO_MS / 1000)
                val pcm = ring.lastBytes(maxBytes)
                if (pcm.isNotEmpty()) userContent.put(OpenRouterAudio.audioPart(OpenRouterAudio.wavBase64(pcm)))
            }
            messages.put(JSONObject().put("role", "user").put("content", userContent))

            var finalSpoken = false
            var nudged = false
            for (round in 0 until MAX_TOOL_ROUNDS) {
                if (closed) return
                val rawTurn = requestWithFailover(messages) ?: break
                // Some :free models support native tools yet still emit the tool call as JSON text in
                // `content` (fenced ```json, {"tool":...}, {"name":...} or <tool_call>...</tool_call>).
                // Normalize that text into real tool calls on EVERY round instead of speaking the JSON.
                val turn = if (rawTurn.toolCalls.isEmpty()) {
                    OpenRouterFreePicker.parseTextOnlyTurn(rawTurn.content)
                } else rawTurn
                if (turn.toolCalls.isEmpty()) {
                    val content = turn.content
                    if (content.isNotBlank()) {
                        // Stall watchdog: a spoken promise with zero tool calls ("지금 바로 할게요",
                        // "조금만 기다려 주세요", "확인해 볼게요"...) is NOT a final answer. Re-prompt ONCE
                        // with a fresh AX tree + screenshot so the model must call a real tool.
                        if (!nudged && StallGuard.shouldNudge(content, 0, false)) {
                            nudged = true
                            listener.onToolCallBadge(StallGuard.noToolBadge(content))
                            Log.i(TAG, "OpenRouter stall detected, nudging once: " + content.take(40))
                            messages.put(JSONObject().put("role", "assistant").put("content", content))
                            val nudgeContent = JSONArray()
                            val frameBeforeNudge = frameSeq
                            freshFrameRequester?.invoke()
                            awaitSpeechFrame(frameBeforeNudge, 700L)
                            val freshSnap = snapshotProvider()
                            nudgeContent.put(OpenRouterAudio.textPart(stallNudgeText(freshSnap)))
                            latestJpeg?.let {
                                nudgeContent.put(OpenRouterAudio.imagePart(Base64.encodeToString(it, Base64.NO_WRAP)))
                            }
                            messages.put(JSONObject().put("role", "user").put("content", nudgeContent))
                            continue
                        }
                        remember("user", userText)
                        remember("assistant", content)
                        speak(content)
                        finalSpoken = true
                    }
                    break
                }
                // Optional brief narration from the model before acting (caption only; final answer is spoken).
                if (turn.content.isNotBlank()) listener.onTranscript("model", turn.content, false)
                val assistantMsg = JSONObject()
                    .put("role", "assistant")
                    .put("content", if (turn.content.isBlank()) JSONObject.NULL else turn.content)
                val tcArray = JSONArray()
                for (call in turn.toolCalls) {
                    tcArray.put(
                        JSONObject().put("id", call.id).put("type", "function").put(
                            "function",
                            JSONObject().put("name", call.name)
                                .put("arguments", call.rawArguments.ifBlank { call.arguments.toString() }),
                        ),
                    )
                }
                assistantMsg.put("tool_calls", tcArray)
                messages.put(assistantMsg)
                for (call in turn.toolCalls) {
                    if (closed) return
                    listener.onFunctionCallQueued()
                    val result: JSONObject = try {
                        toolRunner(ToolCallRequest(call.id, call.name, call.arguments))
                    } catch (e: Exception) {
                        JSONObject().put("ok", false).put("error", "exception").put("message", e.message ?: "tool failed")
                    } finally {
                        listener.onFunctionCallCompleted()
                    }
                    messages.put(
                        JSONObject().put("role", "tool").put("tool_call_id", call.id)
                            .put("name", call.name).put("content", result.toString()),
                    )
                }
                // Fresh forced warm-buffer screenshot (never skipped by gate/hash) + fresh AX tree travel with the tool results.
                val frameBeforeScreen = frameSeq
                freshFrameRequester?.invoke()
                awaitSpeechFrame(frameBeforeScreen, 700L)
                val fresh = snapshotProvider()
                val screenContent = JSONArray()
                screenContent.put(OpenRouterAudio.textPart(screenAfterActionsText(fresh)))
                latestJpeg?.let { screenContent.put(OpenRouterAudio.imagePart(Base64.encodeToString(it, Base64.NO_WRAP))) }
                messages.put(JSONObject().put("role", "user").put("content", screenContent))
            }
            if (!finalSpoken && !closed) {
                // Round limit reached or all models failed; end the turn gracefully.
                if (!waitForSpeech) finishTurn()
            }
        } catch (e: Exception) {
            Log.w(TAG, "OpenRouter turn failed: " + e.javaClass.simpleName)
            listener.onStatus("OpenRouter 요청 실패: " + (e.message?.take(80) ?: e.javaClass.simpleName))
            if (!waitForSpeech) finishTurn()
        }
    }

    private suspend fun awaitSpeechFrame(previousSeq: Long, timeoutMs: Long = 800L) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (!closed && frameSeq == previousSeq && SystemClock.uptimeMillis() < deadline) {
            kotlinx.coroutines.delay(20L)
        }
    }

    private fun remember(role: String, text: String) {
        synchronized(history) {
            history.add(JSONObject().put("role", role).put("content", text.take(600)))
            while (history.size > MAX_HISTORY_MESSAGES) history.removeAt(0)
        }
    }

    private fun buildSystemPrompt(): String {
        val base = GeminiLiveSystemPrompt.forUser(settings.customPrompt)
        return base + "\n\nOPENROUTER FREE FALLBACK\n" +
            "You run through an OpenRouter :free model. Native function tools are declared. " +
            "When the user asks for an action, return the tool call in this same message — never a plain-text " +
            "promise like '지금 바로 할게요' or '조금만 기다려 주세요' with no tool call. " +
            "If native tool calling is not possible, reply with ONLY one compact JSON object and nothing else: " +
            "{\"tool\":\"name\",\"arguments\":{...}}. After each action you receive a fresh screen JPEG and " +
            "compact #N Accessibility UI tree. Speak very briefly."
    }

    private fun stallNudgeText(snap: AxSnapshot?): String {
        val ax = snap?.let { "Current screen UI tree (${it.packageName}, ${it.nodes.size} elements):\n" + it.text }
        return StallGuard.nudgeWithScreen(ax)
    }

    private fun userPromptText(userText: String, snap: AxSnapshot?): String {
        val ax = snap?.let { "Current screen UI tree (${it.packageName}, ${it.nodes.size} elements):\n" + it.text }
            ?: "(Accessibility UI tree unavailable — rely on the screenshot.)"
        return "User said: \"$userText\"\n\n$ax"
    }

    private fun screenAfterActionsText(snap: AxSnapshot?): String {
        val ax = snap?.let { "Updated screen UI tree (${it.packageName}, ${it.nodes.size} elements):\n" + it.text }
            ?: "(Accessibility UI tree unavailable — rely on the screenshot.)"
        return "Screen after the actions above:\n\n$ax"
    }

    private fun modelInfo(id: String): OpenRouterModel? =
        modelsById[id] ?: OpenRouterFreePicker.CURATED_FALLBACK.firstOrNull { it.id == id }

    /**
     * POST /api/v1/chat/completions with SSE streaming and zero-stall failover over the ranked :free list.
     * Returns null when every model failed or the API key is rejected.
     */
    private fun requestWithFailover(messages: JSONArray): OpenRouterFreePicker.AssistantTurn? {
        val order = failover.candidates(SystemClock.uptimeMillis())
        for (modelId in order) {
            if (closed) return null
            val info = modelInfo(modelId)
            val supportsTools = info?.supportsTools != false
            val body = OpenRouterFreePicker.chatRequestBody(
                model = modelId,
                messages = messages,
                tools = if (supportsTools) openTools else null,
                stream = true,
            )
            val request = Request.Builder()
                .url(OpenRouterFreePicker.CHAT_COMPLETIONS_URL)
                .header("Authorization", "Bearer $apiKey")
                .header("Content-Type", "application/json")
                .header("Accept", "text/event-stream, application/json")
                .header("HTTP-Referer", "https://joyride.local")
                .header("X-Title", "Joyride Gemini Live")
                .post(body.toString().toRequestBody(JSON_MEDIA.toMediaType()))
                .build()
            try {
                http.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        val code = response.code
                        runCatching { response.body?.string() }
                        if (code == 401 || code == 403) {
                            finish("OpenRouter API 키가 올바르지 않습니다 (HTTP $code)")
                            return null
                        }
                        failover.markFailure(modelId, code, SystemClock.uptimeMillis())
                        Log.w(TAG, "OpenRouter $modelId -> HTTP $code, failing over")
                        return@use
                    }
                    val contentType = response.header("Content-Type").orEmpty().lowercase(Locale.ROOT)
                    val turn: OpenRouterFreePicker.AssistantTurn = if (contentType.contains("event-stream")) {
                        val accumulator = OpenRouterFreePicker.StreamAccumulator()
                        val source = response.body?.source() ?: return@use
                        while (true) {
                            val line = source.readUtf8Line() ?: break
                            val trimmed = line.trim()
                            if (trimmed.startsWith("data:")) {
                                val data = trimmed.removePrefix("data:").trim()
                                if (data == "[DONE]") break
                                accumulator.feedData(data)
                            }
                        }
                        accumulator.result()
                    } else {
                        val raw = response.body?.string().orEmpty()
                        OpenRouterFreePicker.parseCompletion(runCatching { JSONObject(raw) }.getOrElse { JSONObject() })
                    }
                    if (turn.content.isBlank() && turn.toolCalls.isEmpty()) {
                        // A 200 with an empty completion (:free model hiccup) behaves like a failure: fail over.
                        failover.markFailure(modelId, 503, SystemClock.uptimeMillis())
                        Log.w(TAG, "OpenRouter $modelId -> empty completion, failing over")
                        return@use
                    }
                    failover.markSuccess(modelId)
                    if (currentModelId != modelId || currentModelAudio != (info?.hasAudio ?: false)) {
                        currentModelId = modelId
                        currentModelAudio = info?.hasAudio ?: false
                        settings.openRouterModel = modelId
                        listener.onStatus("OpenRouter :free · " + modelId)
                    }
                    return turn
                }
            } catch (e: Exception) {
                Log.w(TAG, "OpenRouter $modelId failed: " + e.javaClass.simpleName)
                failover.markFailure(modelId, 0, SystemClock.uptimeMillis())
            }
        }
        listener.onStatus("모든 :free 모델이 일시적으로 제한 중입니다. 잠시 후 다시 말해 주세요.")
        return null
    }

    // ---- Lifecycle ---------------------------------------------------------------------

    private fun finish(reason: String) {
        if (closedByUser) return
        if (!finishGuard.compareAndSet(false, true)) return
        closed = true
        ready = false
        main.post { listener.onClosed(reason) }
    }

    private var closedByUser = false

    override fun close() {
        closedByUser = true
        closed = true
        ready = false
        if (!cleanGuard.compareAndSet(false, true)) return
        main.post {
            waitForSpeech = false
            runCatching { recognizer?.cancel() }
            runCatching { recognizer?.destroy() }
            recognizer = null
            runCatching { tts?.stop() }
            runCatching { tts?.shutdown() }
            tts = null
            main.removeCallbacksAndMessages(null)
            stopRecording()
        }
        scope.launch { worker.close() }
    }
}
