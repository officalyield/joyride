package inc.`fun`.joyride.live

import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Base64
import java.util.Locale

/**
 * Pure protocol layer for the Gemini Live Interactions API over **native WebRTC** (v1beta).
 *
 * Verified against the official docs and the @google/genai SDK source on 2026-12-23:
 *  - Create live interaction: POST https://generativelanguage.googleapis.com/v1beta/interactions
 *      headers: x-goog-api-key, Content-Type: application/json
 *      body: { model, store: false, system_instruction, tools, generation_config }
 *      → { id: "..." }
 *  - Optional ephemeral token: POST /v1beta/interactions/{id}/auth_tokens → { auth_token: "auth_tokens/..." }
 *  - WebRTC SDP exchange: POST /v1beta/interactions/{id}:webrtc  body { "offer_sdp": "..." }
 *      → { "answer_sdp": "..." }
 *  - Client creates an RTCDataChannel labelled "events" BEFORE the SDP offer (so SCTP is in the offer).
 *  - Client → server DataChannel JSON: input.video.append, function_result, input, interaction.complete,
 *      interaction.cancel, interaction.disconnect. (Audio is native RTP — input.audio.* is rejected here.)
 *  - Server → client DataChannel JSON: interaction.connected, interaction.status_update,
 *      interaction.requires_reconnection, interaction.completed, output.transcript.*, output.interrupted,
 *      function_call, error, usage_update, step.*.
 *  - thinking_level on Live Interactions is lowercase: "minimal" (gemini-live-1 only), "low", "medium", "high".
 *  - speech_config must be a one-element ARRAY: [{ "voice": "Fola", "language": "ko-KR" }].
 *
 * No Android classes are referenced so the whole contract is unit-testable on the JVM.
 */
object GeminiLiveProtocol {
    const val BASE_URL = "https://generativelanguage.googleapis.com/v1beta"
    const val API_VERSION = "v1beta"
    const val DEFAULT_MODEL = "gemini-live-1"
    const val MODEL_LIVE_1 = "gemini-live-1"
    const val MODEL_DUPLEX_1 = "gemini-live-duplex-1"

    /** Free-tier Gemini Live over the BidiGenerateContent WebSocket (works with a free Gemini API key). */
    const val MODEL_FREE_4_LIVE = "gemini-4-live"

    /** BidiGenerateContent WebSocket endpoint (official v1beta route, key as query parameter). */
    const val BIDI_WS_URL =
        "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"

    /** HTTP statuses from Live Interactions that mean "this key has no paid WebRTC access → use free tier". */
    val FREE_TIER_FALLBACK_CODES = setOf(400, 403, 429)
    /** Fola is the documented default voice on both gemini-live-1 and gemini-live-duplex-1. */
    const val DEFAULT_VOICE = "Fola"
    const val DEFAULT_LANGUAGE = "ko-KR"
    val VOICE_SUGGESTIONS = listOf("Fola", "Kore", "Puck", "Charon", "Fenrir", "Aoede", "Leda", "Orus", "Zephyr")

    const val DATA_CHANNEL_LABEL = "events"
    const val VIDEO_MIME = "image/jpeg"

    /** SCTP DataChannel message cap minus headroom (64 KiB − 1 KiB). */
    const val MAX_DATACHANNEL_MESSAGE_BYTES = 64 * 1024 - 1024

    /**
     * Raw JPEG cap derived from the DataChannel message cap: base64 inflates 3→4 bytes, and the JSON
     * envelope (`input.video.append` + optional stream_id) is reserved 256 bytes. 48 KiB raw would
     * become 65,536 base64 chars and overflow the 64 KiB SCTP limit, so derive it instead (~47 KiB).
     */
    const val MAX_DATACHANNEL_JPEG_BYTES = ((MAX_DATACHANNEL_MESSAGE_BYTES - 256) / 4) * 3

    val THINKING_LEVELS = listOf("minimal", "low", "medium", "high")
    val DUPLEX_THINKING_LEVELS = listOf("low", "medium", "high")

    data class ModelOption(val id: String, val label: String, val note: String)

    val MODELS = listOf(
        ModelOption(
            MODEL_LIVE_1,
            "Gemini Live 1 (추천 · GA)",
            "턴 기반 대화 + 끊어치기(barge-in) · 한국어 포함 70+ 언어 · 멀티스텝 도구 호출",
        ),
        ModelOption(
            MODEL_DUPLEX_1,
            "Gemini Live Duplex 1 (풀듀플렉스 · v1beta)",
            "겹쳐 말하는 풀듀플렉스 AV · 영어 최적화 · minimal 불가(low/medium/high) · 백채널",
        ),
        ModelOption(
            MODEL_FREE_4_LIVE,
            "Gemini 4 Live (무료 티어 · WebSocket)",
            "무료 등급 Gemini API 키로 사용 가능 · BidiGenerateContent WebSocket 실시간 음성·화면 · 한국어 지원",
        ),
    )

    fun isDuplex(model: String): Boolean = model.trim() == MODEL_DUPLEX_1

    /** `gemini-4-live` runs on BidiGenerateContent WebSocket and supports the free Gemini API tier. */
    fun isFreeBidi(model: String): Boolean = model.trim().removePrefix("models/") == MODEL_FREE_4_LIVE

    /** The paid Live Interactions WebRTC models (gemini-live-1 / gemini-live-duplex-1). */
    fun isWebRtc(model: String): Boolean = !isFreeBidi(model)

    /** Live Interactions HTTP statuses that should transparently fall back to the free Bidi WebSocket model. */
    fun shouldFallbackToFreeTier(status: Int): Boolean = status in FREE_TIER_FALLBACK_CODES

    fun thinkingLevelsFor(model: String): List<String> = if (isDuplex(model)) DUPLEX_THINKING_LEVELS else THINKING_LEVELS

    fun normalizeThinking(model: String, level: String?): String {
        val allowed = thinkingLevelsFor(model)
        val value = level?.trim()?.lowercase(Locale.ROOT).orEmpty()
        return if (value in allowed) value else if (isDuplex(model)) "medium" else "minimal"
    }

    // ---- Endpoints ----------------------------------------------------------------------

    private fun encodeSegment(value: String): String = URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    fun interactionsUrl(base: String = BASE_URL): String = "$base/interactions"
    fun webrtcUrl(interactionId: String, base: String = BASE_URL): String =
        "${interactionsUrl(base)}/${encodeSegment(interactionId)}:webrtc"
    fun authTokensUrl(interactionId: String, base: String = BASE_URL): String =
        "${interactionsUrl(base)}/${encodeSegment(interactionId)}/auth_tokens"
    fun cancelUrl(interactionId: String, base: String = BASE_URL): String =
        "${interactionsUrl(base)}/${encodeSegment(interactionId)}/cancel"

    /** GET /v1beta/models — validates the API key itself (free and paid keys both answer 200 here). */
    fun modelsUrl(base: String = BASE_URL): String = "$base/models?pageSize=1000"

    /** wss://…/BidiGenerateContent?key={API_KEY} */
    fun bidiWebSocketUrl(apiKey: String, base: String = BIDI_WS_URL): String =
        "$base?key=${URLEncoder.encode(apiKey.trim(), "UTF-8")}"
    // ---- Create interaction -------------------------------------------------------------

    data class LiveSetupConfig(
        val model: String = DEFAULT_MODEL,
        val voiceName: String = DEFAULT_VOICE,
        val languageCode: String = DEFAULT_LANGUAGE,
        /** lowercase: minimal / low / medium / high (minimal is rejected on gemini-live-duplex-1) */
        val thinkingLevel: String = "minimal",
        val systemInstruction: String,
        /** Interactions function tools: { "type": "function", "name", "description", "parameters" } */
        val toolDeclarations: List<JSONObject> = emptyList(),
        val store: Boolean = false,
    )

    fun buildCreateInteraction(config: LiveSetupConfig): JSONObject {
        val model = config.model.trim()
        require(model.isNotEmpty()) { "Model is empty" }
        val thinking = normalizeThinking(model, config.thinkingLevel)
        require(!(isDuplex(model) && thinking == "minimal")) { "gemini-live-duplex-1 rejects thinking_level=minimal" }

        val generation = JSONObject().put("thinking_level", thinking)

        val voiceName = config.voiceName.trim().ifEmpty { DEFAULT_VOICE }
        val speech = JSONObject().put("voice", voiceName)
        val language = config.languageCode.trim()
        if (language.isNotEmpty()) speech.put("language", language)
        // The API requires speech_config to be an ARRAY of { voice, language }.
        generation.put("speech_config", JSONArray().put(speech))

        // NOTE: generation_config only carries verified Live Interactions fields (thinking_level + speech_config).
        // An unverified generation_config.audio_config made create calls fail with HTTP 400
        // `Unknown name "audio_config"` even for valid keys, so it is intentionally omitted.

        val body = JSONObject()
            .put("model", model)
            .put("store", config.store) // Live Interactions requires store: false
            .put("system_instruction", config.systemInstruction)
            .put("generation_config", generation)
        if (config.toolDeclarations.isNotEmpty()) {
            body.put("tools", JSONArray(config.toolDeclarations))
        }
        return body
    }

    /** Parses the created interaction id; accepts both { id } and { interaction: { id } }. */
    fun parseInteractionId(body: String): String? = runCatching {
        val root = JSONObject(body)
        (root.optString("id", "").takeIf { it.isNotBlank() }
            ?: root.optJSONObject("interaction")?.optString("id", "")?.takeIf { it.isNotBlank() })
    }.getOrNull()

    /** Optional ephemeral token flow: POST /v1beta/interactions/{id}/auth_tokens (30 min default, 20 h max). */
    fun buildAuthTokenBody(expireTimeRfc3339: String? = null): JSONObject =
        JSONObject().apply { if (!expireTimeRfc3339.isNullOrBlank()) put("expire_time", expireTimeRfc3339) }

    fun parseAuthToken(body: String): String? = runCatching {
        JSONObject(body).optString("auth_token", "").takeIf { it.isNotBlank() }
    }.getOrNull()

    // ---- WebRTC SDP exchange ------------------------------------------------------------

    fun buildWebRtcBody(offerSdp: String): JSONObject {
        require(offerSdp.isNotBlank()) { "Offer SDP is empty" }
        return JSONObject().put("offer_sdp", offerSdp)
    }

    fun parseAnswerSdp(body: String): String? = runCatching {
        JSONObject(body).optString("answer_sdp", "").takeIf { it.isNotBlank() }
    }.getOrNull()

    // ---- DataChannel client → server events ---------------------------------------------

    fun buildInputVideoAppend(jpeg: ByteArray, streamId: String? = null): JSONObject {
        val event = JSONObject()
            .put("event_type", "input.video.append")
            .put("mime_type", VIDEO_MIME)
            .put("data", Base64.getEncoder().encodeToString(jpeg))
        if (!streamId.isNullOrBlank()) event.put("stream_id", streamId)
        return event
    }

    fun buildInputVideoAppendJson(jpeg: ByteArray, streamId: String? = null): String =
        buildInputVideoAppend(jpeg, streamId).toString()

    /** Raw JPEG must stay under ~48 KiB so the base64 JSON frame fits the 64 KiB SCTP message limit. */
    fun fitsDataChannel(jpeg: ByteArray): Boolean = jpeg.isNotEmpty() && jpeg.size <= MAX_DATACHANNEL_JPEG_BYTES

    /** Discrete text turn (gemini-live-1 only; unsupported on gemini-live-duplex-1). */
    fun buildInputText(text: String): JSONObject = JSONObject()
        .put("event_type", "input")
        .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", text)))

    fun buildFunctionResult(callId: String, name: String, isError: Boolean, result: JSONObject): JSONObject = JSONObject()
        .put("event_type", "function_result")
        .put("call_id", callId)
        .put("name", name)
        .put("is_error", isError)
        .put("result", result)

    fun buildInteractionComplete(): JSONObject = JSONObject().put("event_type", "interaction.complete")
    fun buildInteractionCancel(): JSONObject = JSONObject().put("event_type", "interaction.cancel")
    fun buildInteractionDisconnect(): JSONObject = JSONObject().put("event_type", "interaction.disconnect")

    // ---- DataChannel server → client events ---------------------------------------------

    sealed interface ServerEvent {
        data class Connected(val interactionId: String?) : ServerEvent
        data class Status(val status: String) : ServerEvent
        data object RequiresReconnection : ServerEvent
        data object Completed : ServerEvent
        data object Cancelled : ServerEvent
        data class TranscriptStart(val transcriptId: String, val source: String) : ServerEvent
        data class TranscriptDelta(val transcriptId: String, val text: String, val transcriptionType: String) : ServerEvent
        data class TranscriptStop(val transcriptId: String) : ServerEvent
        data object Interrupted : ServerEvent
        data class FunctionCall(val callId: String, val name: String, val arguments: JSONObject) : ServerEvent
        data class ServerError(val code: String, val message: String) : ServerEvent
    }

    /** Frames are either a single JSON event, a batch `{ "events": [ ... ] }`, or a raw JSON array `[ ... ]`. */
    fun parseServerEvents(raw: String): List<ServerEvent> {
        val text = raw.trim()
        val events = ArrayList<ServerEvent>()
        if (text.startsWith("[")) {
            val array = runCatching { JSONArray(text) }.getOrNull() ?: return emptyList()
            for (i in 0 until array.length()) {
                array.optJSONObject(i)?.let { ev -> parseSingleEvent(ev)?.let(events::add) }
            }
            return events
        }
        val root = try {
            JSONObject(text)
        } catch (_: Exception) {
            return emptyList()
        }
        val batch = root.optJSONArray("events")
        if (batch != null) {
            for (i in 0 until batch.length()) {
                batch.optJSONObject(i)?.let { ev -> parseSingleEvent(ev)?.let(events::add) }
            }
        } else {
            parseSingleEvent(root)?.let(events::add)
        }
        return events
    }

    private fun parseSingleEvent(obj: JSONObject): ServerEvent? {
        // Tolerate both `event_type` (v1beta wire field) and a shorter `type` alias.
        val type = obj.optString("event_type", "").ifBlank { obj.optString("type", "") }
        return when (type) {
            "interaction.connected" -> ServerEvent.Connected(
                obj.optString("interaction_id", "").takeIf { it.isNotBlank() },
            )
            "interaction.status_update" -> ServerEvent.Status(obj.optString("status", ""))
            "interaction.requires_reconnection" -> ServerEvent.RequiresReconnection
            "interaction.completed" -> ServerEvent.Completed
            "interaction.cancelled", "interaction.canceled" -> ServerEvent.Cancelled
            "output.transcript.start" -> {
                val id = obj.optString("transcript_id", "")
                if (id.isBlank()) null else ServerEvent.TranscriptStart(id, obj.optString("source", "model").ifBlank { "model" })
            }
            "output.transcript.delta" -> {
                val id = obj.optString("transcript_id", "")
                if (id.isBlank()) null else ServerEvent.TranscriptDelta(
                    id,
                    obj.optString("text", ""),
                    obj.optString("transcription_type", "final").ifBlank { "final" },
                )
            }
            "output.transcript.stop" -> {
                val id = obj.optString("transcript_id", "")
                if (id.isBlank()) null else ServerEvent.TranscriptStop(id)
            }
            "output.interrupted" -> ServerEvent.Interrupted
            "function_call", "functionCall", "tool_call" -> parseFunctionCall(obj)
            "error" -> {
                val error = obj.optJSONObject("error") ?: obj
                ServerEvent.ServerError(
                    code = error.optString("code", obj.optString("code", "")),
                    message = error.optString("message", obj.optString("message", "")),
                )
            }
            else -> null // output.audio.*, step.*, usage_update, interaction.created, media.* are ignored over WebRTC
        }
    }

    /**
     * `function_call` may arrive flat (`{event_type, call_id, name, arguments}`) or nested
     * (`{event_type:"function_call", function_call:{id, name, args}}`). Accept `call_id` OR `id`,
     * `arguments` OR `args` (object or JSON string), and never drop a callable event because an id is missing.
     */
    private fun parseFunctionCall(obj: JSONObject): ServerEvent.FunctionCall? {
        val nested = obj.optJSONObject("function_call") ?: obj.optJSONObject("functionCall") ?: obj.optJSONObject("tool_call")
        val src = nested ?: obj
        val other = if (nested != null) obj else null
        val name = src.optString("name", "").trim().ifBlank { other?.optString("name", "")?.trim().orEmpty() }
        if (name.isBlank()) return null
        val callId = sequenceOf(
            src.optString("call_id", ""),
            src.optString("id", ""),
            other?.optString("call_id", "").orEmpty(),
            other?.optString("id", "").orEmpty(),
        ).map { it.trim() }.firstOrNull { it.isNotEmpty() } ?: "call_local_${System.nanoTime()}"
        val args = parseArguments(src) ?: other?.let { parseArguments(it) } ?: JSONObject()
        return ServerEvent.FunctionCall(callId, name, args)
    }

    /** Function-call arguments may be `arguments` or `args`, as an object or a JSON-encoded string. */
    private fun parseArguments(obj: JSONObject): JSONObject? {
        for (key in arrayOf("arguments", "args", "parameters")) {
            obj.optJSONObject(key)?.let { return it }
            val raw = obj.optString(key, "").trim()
            if (raw.startsWith("{")) {
                runCatching { JSONObject(raw) }.getOrNull()?.let { return it }
            }
        }
        return null
    }

    // ---- Transcripts --------------------------------------------------------------------

    /**
     * Tracks `output.transcript.start / delta / stop` keyed by transcript_id.
     * `final` deltas are incremental (append); `interim` text is an uncommitted hypothesis (replace tail).
     */
    class TranscriptTracker {
        data class Line(val source: String, val text: String)

        private class Entry(val source: String) {
            val committed = StringBuilder()
            var interim: String = ""
            fun display(): String = (committed.toString() + interim).trim()
        }

        private val entries = HashMap<String, Entry>()

        fun start(id: String, source: String) {
            entries[id] = Entry(source.ifBlank { "model" })
        }

        /** Returns the model caption to show (final + interim tail), or null for user/interim lines. */
        fun delta(id: String, text: String, transcriptionType: String): Line? {
            val entry = entries[id] ?: return null
            if (transcriptionType == "interim") {
                entry.interim = text
                return if (entry.source == "model") Line(entry.source, entry.display()) else null
            }
            entry.committed.append(text)
            entry.interim = ""
            return if (entry.source == "model") Line(entry.source, entry.display()) else null
        }

        fun stop(id: String): Line? {
            val entry = entries.remove(id) ?: return null
            val full = entry.display()
            return if (full.isEmpty()) null else Line(entry.source, full)
        }

        fun clear() = entries.clear()
    }

    // ---- Errors -------------------------------------------------------------------------

    /**
     * Actionable Korean error message for an HTTP failure. [serverMessage] is Google's actual
     * `error.message` — always appended (cleaned) so the real reason is never swallowed.
     */
    fun httpErrorFor(status: Int, model: String, serverMessage: String = ""): String {
        val base = when (status) {
            400 -> "요청이 거부되었습니다. 모델($model)·보이스·설정을 확인한 뒤 다시 시도하세요. (HTTP 400)"
            401 -> "API 키가 올바르지 않습니다. Settings → API 키 변경에서 Gemini API 키를 다시 입력하세요. (HTTP 401)"
            403 -> "이 API 키에는 $model 권한이 없습니다. gemini-live-1·gemini-live-duplex-1(WebRTC)은 유료 등급 Gemini API 키가 필요하고, 무료 키는 Gemini 4 Live(무료 티어 · WebSocket)를 쓰면 됩니다. (HTTP 403)"
            404 -> "모델 '$model' 또는 세션을 찾을 수 없습니다. Settings에서 모델을 다시 고르세요. (HTTP 404)"
            429 -> "Gemini API 할당량/속도 제한을 초과했습니다. 1~2분 뒤 다시 시도하거나 Settings에서 OpenRouter :free 폴백을 켜세요. (HTTP 429)"
            in 500..599 -> "Gemini 서버 오류가 발생했습니다. 잠시 후 다시 시도하세요. (HTTP $status)"
            else -> "Gemini Live 연결에 실패했습니다. 인터넷 연결을 확인한 뒤 다시 시도하세요. (HTTP $status)"
        }
        val detail = shortenServerMessage(serverMessage)
        return if (detail.isNotEmpty()) "$base · Google: $detail" else base
    }

    fun serverErrorFor(code: String, message: String): String {
        val c = code.lowercase(Locale.ROOT)
        return when {
            c.contains("rate_limit") || c.contains("quota") || c.contains("too_many") || c.contains("resource_exhausted") ->
                "Gemini Live 사용량/속도 제한에 걸렸습니다. 잠시 후 다시 시도하세요."
            c.contains("invalid_argument") || c.contains("invalid") ->
                "요청이 올바르지 않습니다. 모델·보이스·도구 설정을 확인하세요."
            c.contains("permission") || c.contains("unauthenticated") || c.contains("api_key") || c.contains("forbidden") ->
                "API 키 권한을 확인하세요. gemini-live-1·gemini-live-duplex-1(WebRTC)은 유료 등급 키가 필요하고, 무료 키는 Gemini 4 Live(무료 티어 · WebSocket)를 쓰면 됩니다."
            c.contains("not_found") -> "세션 또는 모델을 찾을 수 없습니다. Settings에서 모델을 다시 고르세요."
            else -> if (message.isNotBlank()) "Gemini Live 오류: ${message.take(140)}"
            else "Gemini Live 오류가 발생했습니다 (${code.ifBlank { "unknown" }}). 다시 말해 보세요."
        }
    }

    /** Extracts and cleans Google's JSON `error.message` from an HTTP error body (or a WS error frame). */
    fun parseGoogleError(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val text = raw.trim()
        val message = runCatching {
            val root = JSONObject(text)
            root.optJSONObject("error")?.optString("message", "")?.takeIf { it.isNotBlank() }
                ?: root.optString("message", "")
        }.getOrNull().orEmpty()
        val candidate = if (message.isNotBlank()) message else if (text.startsWith("{") || text.startsWith("[")) "" else text
        return shortenServerMessage(candidate).ifEmpty { null }
    }

    /** Collapses whitespace and caps Google's server message so it stays readable inside a status line. */
    fun shortenServerMessage(message: String?, max: Int = 180): String {
        val clean = message?.replace(Regex("\\s+"), " ")?.trim().orEmpty()
        if (clean.length <= max) return clean
        return clean.take(max - 1).trimEnd() + "…"
    }

    /** Model ids from a GET /v1beta/models response (`models/gemini-4-live` → `gemini-4-live`). */
    fun modelNamesFromList(raw: String): List<String> = runCatching {
        val data = JSONObject(raw).optJSONArray("models") ?: JSONArray()
        (0 until data.length()).mapNotNull { i ->
            data.optJSONObject(i)?.optString("name", "")?.removePrefix("models/")?.takeIf { it.isNotBlank() }
        }
    }.getOrDefault(emptyList())

    // ---- BidiGenerateContent WebSocket (gemini-4-live · free tier) ----------------------

    data class BidiSetupConfig(
        val model: String = MODEL_FREE_4_LIVE,
        val voiceName: String = DEFAULT_VOICE,
        val languageCode: String = DEFAULT_LANGUAGE,
        val systemInstruction: String,
        /** Same Interactions declarations; converted to Bidi `functionDeclarations` (uppercase schema types). */
        val toolDeclarations: List<JSONObject> = emptyList(),
        val inputAudioTranscription: Boolean = true,
        val outputAudioTranscription: Boolean = true,
    )

    /**
     * First message of a BidiGenerateContent session:
     * `{ "setup": { model, generationConfig, systemInstruction, tools: [{ functionDeclarations }],
     *    inputAudioTranscription: {}, outputAudioTranscription: {} } }`
     */
    fun buildBidiSetup(config: BidiSetupConfig): JSONObject {
        val model = config.model.trim().removePrefix("models/").ifEmpty { MODEL_FREE_4_LIVE }
        val voiceName = config.voiceName.trim().ifEmpty { DEFAULT_VOICE }
        val speechConfig = JSONObject().put(
            "voiceConfig",
            JSONObject().put("prebuiltVoiceConfig", JSONObject().put("voiceName", voiceName)),
        )
        val language = config.languageCode.trim()
        if (language.isNotEmpty()) speechConfig.put("languageCode", language)

        val generationConfig = JSONObject()
            .put("responseModalities", JSONArray().put("AUDIO"))
            .put("speechConfig", speechConfig)

        val setup = JSONObject()
            .put("model", "models/$model")
            .put("generationConfig", generationConfig)
            .put(
                "systemInstruction",
                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", config.systemInstruction))),
            )
        if (config.toolDeclarations.isNotEmpty()) {
            setup.put(
                "tools",
                JSONArray().put(JSONObject().put("functionDeclarations", toBidiFunctionDeclarations(config.toolDeclarations))),
            )
        }
        if (config.inputAudioTranscription) setup.put("inputAudioTranscription", JSONObject())
        if (config.outputAudioTranscription) setup.put("outputAudioTranscription", JSONObject())
        return JSONObject().put("setup", setup)
    }

    /** Converts Interactions tool declarations to Bidi `functionDeclarations` (no `type:function`, uppercase schema types). */
    fun toBidiFunctionDeclarations(declarations: List<JSONObject>): JSONArray {
        val out = JSONArray()
        for (declaration in declarations) {
            val name = declaration.optString("name", "").trim()
            if (name.isEmpty()) continue
            val item = JSONObject().put("name", name)
            val description = declaration.optString("description", "")
            if (description.isNotEmpty()) item.put("description", description)
            declaration.optJSONObject("parameters")?.let { item.put("parameters", bidiSchema(it)) }
            out.put(item)
        }
        return out
    }

    private fun bidiSchema(schema: JSONObject): JSONObject {
        val out = JSONObject()
        val keys = schema.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            when (key) {
                "type" -> out.put("type", schema.optString("type").uppercase(Locale.ROOT))
                "properties" -> {
                    val props = schema.optJSONObject("properties") ?: continue
                    val mapped = JSONObject()
                    val names = props.keys()
                    while (names.hasNext()) {
                        val propName = names.next()
                        props.optJSONObject(propName)?.let { mapped.put(propName, bidiSchema(it)) }
                    }
                    out.put("properties", mapped)
                }
                "items" -> schema.optJSONObject("items")?.let { out.put("items", bidiSchema(it)) }
                "additionalProperties" -> schema.optJSONObject("additionalProperties")?.let { out.put(key, bidiSchema(it)) }
                else -> out.put(key, schema.get(key))
            }
        }
        return out
    }

    // ---- BidiGenerateContent client messages --------------------------------------------

    /** realtimeInput.audio: 16 kHz mono PCM16 LE base64. */
    fun buildBidiRealtimeAudio(pcm: ByteArray, mimeType: String = "audio/pcm;rate=16000"): JSONObject =
        JSONObject().put(
            "realtimeInput",
            JSONObject().put(
                "audio",
                JSONObject().put("mimeType", mimeType).put("data", Base64.getEncoder().encodeToString(pcm)),
            ),
        )

    /** realtimeInput.video: one gated JPEG frame (base64). */
    fun buildBidiRealtimeVideo(jpeg: ByteArray, mimeType: String = VIDEO_MIME): JSONObject =
        JSONObject().put(
            "realtimeInput",
            JSONObject().put(
                "video",
                JSONObject().put("mimeType", mimeType).put("data", Base64.getEncoder().encodeToString(jpeg)),
            ),
        )

    /** realtimeInput.text: low-latency text context (e.g. the compact AX tree) streamed into the live session. */
    fun buildBidiRealtimeText(text: String): JSONObject =
        JSONObject().put("realtimeInput", JSONObject().put("text", text))

    /** Sent when the microphone is muted so the server knows the audio stream paused. */
    fun buildBidiAudioStreamEnd(): JSONObject =
        JSONObject().put("realtimeInput", JSONObject().put("audioStreamEnd", true))

    /** Discrete text turn over Bidi. */
    fun buildBidiClientContentText(text: String): JSONObject =
        JSONObject().put(
            "clientContent",
            JSONObject()
                .put(
                    "turns",
                    JSONArray().put(
                        JSONObject().put("role", "user")
                            .put("parts", JSONArray().put(JSONObject().put("text", text))),
                    ),
                )
                .put("turnComplete", true),
        )

    data class BidiFunctionResponse(val id: String, val name: String, val response: JSONObject)

    fun buildBidiToolResponse(id: String, name: String, result: JSONObject): JSONObject =
        buildBidiToolResponses(listOf(BidiFunctionResponse(id, name, result)))

    fun buildBidiToolResponses(responses: List<BidiFunctionResponse>): JSONObject {
        val array = JSONArray()
        for (r in responses) {
            array.put(JSONObject().put("id", r.id).put("name", r.name).put("response", r.response))
        }
        return JSONObject().put("toolResponse", JSONObject().put("functionResponses", array))
    }

    // ---- BidiGenerateContent server messages --------------------------------------------

    data class BidiFunctionCall(val id: String, val name: String, val args: JSONObject)

    sealed interface BidiEvent {
        data object SetupComplete : BidiEvent
        /** `serverContent.modelTurn.parts[].inlineData` — 24 kHz mono PCM16 LE audio. */
        data class AudioOutput(val pcm: ByteArray, val mimeType: String) : BidiEvent
        data class InputTranscription(val text: String) : BidiEvent
        data class OutputTranscription(val text: String) : BidiEvent
        data object Interrupted : BidiEvent
        data object TurnComplete : BidiEvent
        data class ToolCall(val calls: List<BidiFunctionCall>) : BidiEvent
        data class ToolCallCancellation(val ids: List<String>) : BidiEvent
        data class GoAway(val timeLeft: String) : BidiEvent
        data class ServerError(val code: String, val message: String) : BidiEvent
    }

    fun parseBidiServerMessage(raw: String): List<BidiEvent> {
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return emptyList()
        val events = ArrayList<BidiEvent>()
        if (root.has("setupComplete")) events.add(BidiEvent.SetupComplete)
        root.optJSONObject("serverContent")?.let { parseBidiServerContent(it, events) }
        root.optJSONObject("toolCall")?.let { toolCall ->
            val array = toolCall.optJSONArray("functionCalls")
            val calls = ArrayList<BidiFunctionCall>()
            if (array != null) {
                for (i in 0 until array.length()) {
                    val call = array.optJSONObject(i) ?: continue
                    val name = call.optString("name", "").trim()
                    if (name.isEmpty()) continue
                    val id = call.optString("id", "").ifBlank { call.optString("call_id", "") }.ifBlank { "call_$i" }
                    val args = call.optJSONObject("args")
                        ?: call.optJSONObject("arguments")
                        ?: runCatching { JSONObject(call.optString("args", call.optString("arguments", "{}"))) }.getOrNull()
                        ?: JSONObject()
                    calls.add(BidiFunctionCall(id, name, args))
                }
            }
            if (calls.isNotEmpty()) events.add(BidiEvent.ToolCall(calls))
        }
        root.optJSONObject("toolCallCancellation")?.optJSONArray("ids")?.let { ids ->
            val list = ArrayList<String>()
            for (i in 0 until ids.length()) ids.optString(i).takeIf { it.isNotBlank() }?.let(list::add)
            if (list.isNotEmpty()) events.add(BidiEvent.ToolCallCancellation(list))
        }
        root.optJSONObject("goAway")?.let { events.add(BidiEvent.GoAway(it.optString("timeLeft", ""))) }
        root.optJSONObject("error")?.let { error ->
            events.add(
                BidiEvent.ServerError(
                    code = error.optString("code", error.optString("status", "")),
                    message = error.optString("message", ""),
                ),
            )
        }
        return events
    }

    private fun parseBidiServerContent(content: JSONObject, out: MutableList<BidiEvent>) {
        content.optJSONObject("modelTurn")?.optJSONArray("parts")?.let { parts ->
            for (i in 0 until parts.length()) {
                val part = parts.optJSONObject(i) ?: continue
                val inline = part.optJSONObject("inlineData") ?: continue
                val mime = inline.optString("mimeType", "")
                val data = inline.optString("data", "")
                if (data.isEmpty() || !mime.startsWith("audio/", ignoreCase = true)) continue
                val bytes = runCatching { Base64.getDecoder().decode(data) }.getOrNull() ?: continue
                if (bytes.isNotEmpty()) out.add(BidiEvent.AudioOutput(bytes, mime))
            }
        }
        content.optJSONObject("inputTranscription")?.optString("text", "")?.takeIf { it.isNotEmpty() }
            ?.let { out.add(BidiEvent.InputTranscription(it)) }
        content.optJSONObject("outputTranscription")?.optString("text", "")?.takeIf { it.isNotEmpty() }
            ?.let { out.add(BidiEvent.OutputTranscription(it)) }
        if (content.optBoolean("interrupted", false)) out.add(BidiEvent.Interrupted)
        if (content.optBoolean("turnComplete", false)) out.add(BidiEvent.TurnComplete)
    }
}
