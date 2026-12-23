package inc.`fun`.joyride.live

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/** One model from https://openrouter.ai/api/v1/models with the fields used for :free ranking. */
data class OpenRouterModel(
    val id: String,
    val name: String,
    val contextLength: Int,
    val inputModalities: List<String>,
    val outputModalities: List<String>,
    val supportsTools: Boolean,
    val promptPrice: String,
    val completionPrice: String,
    val created: Long,
    val score: Int,
    val description: String = "",
) {
    val isFree: Boolean
        get() = id.endsWith(":free", ignoreCase = true) ||
            (zeroPrice(promptPrice) && zeroPrice(completionPrice) && promptPrice.isNotBlank() && completionPrice.isNotBlank())
    val hasImage: Boolean get() = inputModalities.any { it == "image" }
    val hasAudio: Boolean get() = inputModalities.any { it == "audio" }
    val hasAudioOutput: Boolean get() = outputModalities.any { it == "audio" }
    val isVision: Boolean get() = hasImage
    val isAudioVision: Boolean get() = hasImage && hasAudio

    companion object {
        fun zeroPrice(value: String?): Boolean {
            val text = value?.trim().orEmpty()
            if (text.isEmpty()) return false
            val number = text.toDoubleOrNull() ?: return false
            return number == 0.0
        }
    }
}

/**
 * Picks the FREE vision-capable OpenRouter model in the user's priority order:
 *  0. mandatory baseline: only :free (or $0/$0 pricing) models whose input modalities include "image"
 *  1. combined speed + intelligence (balanced 50/50 — a fast AND smart model beats both a slow giant and a fast-but-dumb tiny model)
 *  2. audio        (native audio input/output, tie-breaker)
 *  3. live         (realtime / live / duplex / omni / native-audio / streaming hints, final tie-breaker)
 *
 * Place-value weights keep the tiers strict: a single combined point outweighs every lower tier combined:
 *   combined = speed(0..99) + intelligence(0..99)   (equal 50/50 balance, 0..198)
 *   score = combined * 100 + audio(0..9) * 10 + live(0..9)
 * (100 > 9*10 + 9, 10 > 9).
 *
 * The ranked list is also the failover order: 429/503/404/timeout immediately moves to the next model.
 * Curated fallback list is used only when the live /models list cannot be fetched (offline).
 */
object OpenRouterFreePicker {
    const val MODELS_URL = "https://openrouter.ai/api/v1/models"
    const val CHAT_COMPLETIONS_URL = "https://openrouter.ai/api/v1/chat/completions"

    // Tier weights: Tier 1 = balanced speed+intelligence composite, then audio, then live.
    const val COMBINED_UNIT = 100
    const val AUDIO_UNIT = 10
    const val LIVE_UNIT = 1

    const val SPEED_MAX = 99
    const val INTELLIGENCE_MAX = 99
    const val COMBINED_MAX = SPEED_MAX + INTELLIGENCE_MAX
    const val AUDIO_MAX = 9
    const val LIVE_MAX = 9

    private val paramRegex = Regex("(\\d+(?:\\.\\d+)?)\\s*[bB]\\b")

    /** Fast / lightweight model-name tokens. Word-boundaried so "gemini" never matches "mini". */
    private val fastTokenRegex = Regex(
        "(?<![a-z0-9])(flash|lite|mini|nano|instant|turbo|fast|haiku|small|tiny|micro|edge|swift|quick|lightweight|speed|fastest)(?![a-z0-9])",
    )
    /** Explicit low-latency / throughput hints that may appear in the model description. */
    private val latencyHintRegex = Regex("low[- ]latency|high[- ]throughput|fastest|real[- ]time speed")
    /** Slow, heavy or reasoning-first defaults that should not win the speed tier. */
    private val heavyTokenRegex = Regex(
        "(?<![a-z0-9])(pro|max|ultra|opus|large|heavy|thinking|reasoning|reasoner|r1|qwq|o1|o3|o4)(?![a-z0-9])",
    )
    /** Reasoning / thinking quality signals (intelligence tier). */
    private val reasoningTokenRegex = Regex(
        "(?<![a-z0-9])(thinking|reasoning|reasoner|r1|qwq|o1|o3|o4)(?![a-z0-9])",
    )
    /** Flagship quality words (intelligence tier). */
    private val flagshipTokenRegex = Regex("(?<![a-z0-9])(pro|max|ultra|opus)(?![a-z0-9])")
    /** Priority 4 — live / realtime / streaming-friendly hints (id, name or description). */
    private val liveTokenRegex = Regex(
        "(?<![a-z0-9])(live|realtime|real[- ]time|duplex|omni|native[- ]audio|streaming|stream)(?![a-z0-9])",
    )

    private fun curated(
        id: String,
        name: String,
        inputs: List<String>,
        tools: Boolean,
        context: Int,
        created: Long,
        outputs: List<String> = listOf("text"),
    ): OpenRouterModel =
        OpenRouterModel(
            id = id, name = name, contextLength = context, inputModalities = inputs,
            outputModalities = outputs, supportsTools = tools,
            promptPrice = "0", completionPrice = "0", created = created,
            score = scoreModel(id, name, inputs, tools, context, created, outputs),
        )

    /** Offline fallback candidates (free vision models that accept image input). */
    val CURATED_FALLBACK: List<OpenRouterModel> = listOf(
        curated("google/gemini-2.0-flash-exp:free", "Google: Gemini 2.0 Flash (free)", listOf("text", "image", "audio"), true, 1_048_576, 1_735_689_600L),
        curated("qwen/qwen2.5-omni-7b:free", "Qwen2.5 Omni 7B (free)", listOf("text", "image", "audio"), false, 32_768, 1_744_000_000L),
        curated("qwen/qwen2.5-vl-72b-instruct:free", "Qwen2.5 VL 72B Instruct (free)", listOf("text", "image"), false, 32_768, 1_739_000_000L),
        curated("google/gemma-3-27b-it:free", "Google: Gemma 3 27B (free)", listOf("text", "image"), false, 96_000, 1_742_000_000L),
        curated("mistralai/mistral-small-3.2-24b-instruct:free", "Mistral Small 3.2 24B (free)", listOf("text", "image"), true, 128_000, 1_746_000_000L),
        curated("meta-llama/llama-3.2-11b-vision-instruct:free", "Llama 3.2 11B Vision (free)", listOf("text", "image"), false, 131_072, 1_729_000_000L),
    )

    fun parseModelsJson(raw: String): List<OpenRouterModel> = runCatching {
        parseModels(JSONObject(raw))
    }.getOrDefault(emptyList())

    fun parseModels(root: JSONObject): List<OpenRouterModel> {
        val data = root.optJSONArray("data") ?: return emptyList()
        val out = ArrayList<OpenRouterModel>(data.length())
        for (i in 0 until data.length()) {
            data.optJSONObject(i)?.let { parseModel(it) }?.let(out::add)
        }
        return out
    }

    fun parseModel(o: JSONObject): OpenRouterModel? {
        val id = o.optString("id", "").trim()
        if (id.isEmpty()) return null
        val name = o.optString("name", id).trim().ifEmpty { id }
        val arch = o.optJSONObject("architecture")
        val modality = arch?.optString("modality", "").orEmpty().lowercase(Locale.ROOT)
        val inputs = arch?.optJSONArray("input_modalities")?.let { arrayToList(it) }
            ?: modality.substringBefore("->", modality).split('+').map { it.trim() }.filter { it.isNotEmpty() }
        val outputs = arch?.optJSONArray("output_modalities")?.let { arrayToList(it) }
            ?: modality.substringAfter("->", "").split('+').map { it.trim() }.filter { it.isNotEmpty() }
        val pricing = o.optJSONObject("pricing")
        val promptPrice = pricing?.optString("prompt", "") ?: ""
        val completionPrice = pricing?.optString("completion", "") ?: ""
        val context = o.optInt("context_length", 0).coerceAtLeast(0)
        val created = o.optLong("created", 0L)
        val description = o.optString("description", "").trim()
        val supportedParams = o.optJSONArray("supported_parameters")?.let { arrayToList(it) } ?: emptyList()
        val tools = supportedParams.any { it.equals("tools", true) || it.equals("tool_choice", true) } ||
            o.optBoolean("supports_tools", false) ||
            o.optBoolean("supports_function_calling", false)
        return OpenRouterModel(
            id = id,
            name = name,
            contextLength = context,
            inputModalities = inputs,
            outputModalities = outputs,
            supportsTools = tools,
            promptPrice = promptPrice,
            completionPrice = completionPrice,
            created = created,
            score = scoreModel(id, name, inputs, tools, context, created, outputs, description),
            description = description,
        )
    }

    private fun arrayToList(array: JSONArray): List<String> =
        (0 until array.length()).mapNotNull { array.optString(it, "").trim().lowercase(Locale.ROOT).takeIf { s -> s.isNotEmpty() } }

    fun scoreModel(
        id: String,
        name: String,
        inputs: List<String>,
        supportsTools: Boolean,
        contextLength: Int,
        created: Long,
        outputs: List<String> = emptyList(),
        description: String = "",
    ): Int {
        val nameHaystack = (id + " " + name).lowercase(Locale.ROOT)
        val fullHaystack = (nameHaystack + " " + description).lowercase(Locale.ROOT)
        val params = paramRegex.find(nameHaystack)?.groupValues?.getOrNull(1)?.toDoubleOrNull()
        val speed = speedScore(nameHaystack, fullHaystack, params)
        val intelligence = intelligenceScore(nameHaystack, params, supportsTools, contextLength, created)
        val audio = audioScore(inputs, outputs)
        val live = liveScore(fullHaystack)
        val combined = combinedScore(speed, intelligence)
        return combined * COMBINED_UNIT + audio * AUDIO_UNIT + live * LIVE_UNIT
    }

    /** Tier 1 composite: equal 50/50 balance of speed and intelligence (0..198). */
    fun combinedScore(speed: Int, intelligence: Int): Int =
        (speed.coerceIn(0, SPEED_MAX) + intelligence.coerceIn(0, INTELLIGENCE_MAX)).coerceIn(0, COMBINED_MAX)

    /** Tier 1 component — speed sub-score 0..99: fast model tokens, small parameter tiers, slow-default penalties. */
    fun speedScore(nameHaystack: String, fullHaystack: String = nameHaystack, params: Double? = null): Int {
        // Neutral baseline: unknown speed scores in the middle so explicit signals decide.
        var score = 50
        val fastHits = fastTokenRegex.findAll(nameHaystack).count()
        if (fastHits > 0) score += 30 + minOf(10, (fastHits - 1) * 5)
        if (latencyHintRegex.containsMatchIn(fullHaystack)) score += 10
        if (params != null) {
            score += when {
                params <= 8.0 -> 25
                params <= 15.0 -> 18
                params <= 30.0 -> 10
                params <= 70.0 -> 0
                else -> -20
            }
        }
        val heavyHits = heavyTokenRegex.findAll(nameHaystack).count()
        if (heavyHits > 0) score -= minOf(40, 20 * heavyHits)
        return score.coerceIn(0, SPEED_MAX)
    }

    /** Tier 1 component — intelligence sub-score 0..99: family, parameter tier, reasoning/flagship words, tools, context, recency. */
    fun intelligenceScore(
        nameHaystack: String,
        params: Double?,
        supportsTools: Boolean,
        contextLength: Int,
        created: Long,
    ): Int {
        var score = when {
            "gemini" in nameHaystack -> 14
            "gpt-5" in nameHaystack || "gpt-4" in nameHaystack || "claude" in nameHaystack || "deepseek" in nameHaystack -> 12
            "qwen" in nameHaystack -> 10
            "mistral" in nameHaystack || "magistral" in nameHaystack -> 8
            "llama" in nameHaystack -> 7
            "gemma" in nameHaystack -> 6
            "internvl" in nameHaystack || "pixtral" in nameHaystack || "molmo" in nameHaystack -> 5
            else -> 0
        }
        if (params != null) {
            score += when {
                params > 70.0 -> 26
                params > 30.0 -> 20
                params > 15.0 -> 14
                params > 8.0 -> 8
                else -> 4
            }
        }
        if (reasoningTokenRegex.containsMatchIn(nameHaystack)) score += 18
        if (flagshipTokenRegex.containsMatchIn(nameHaystack)) score += 10
        if (supportsTools) score += 8
        score += (contextLength / 1000).coerceIn(0, 15)
        if (created > 0L) {
            val months = ((created - 1_735_689_600L) / 2_592_000L).coerceIn(0L, 24L).toInt()
            score += months / 2
        }
        return score.coerceIn(0, INTELLIGENCE_MAX)
    }

    /** Tier 2 — native audio sub-score 0..9 (audio input 6 + audio output 3). */
    fun audioScore(inputs: List<String>, outputs: List<String> = emptyList()): Int {
        var score = 0
        if (inputs.any { it == "audio" }) score += 6
        if (outputs.any { it == "audio" }) score += 3
        return score.coerceIn(0, AUDIO_MAX)
    }

    /** Tier 3 — live / realtime / streaming hints sub-score 0..9 (3 per distinct hint). */
    fun liveScore(fullHaystack: String): Int {
        val hits = liveTokenRegex.findAll(fullHaystack.lowercase(Locale.ROOT)).count()
        return (hits * 3).coerceIn(0, LIVE_MAX)
    }

    /** Eligible :free vision models, best first. */
    fun rank(models: List<OpenRouterModel>): List<OpenRouterModel> =
        models.asSequence()
            .filter { it.isFree && it.hasImage }
            .sortedWith(
                compareByDescending<OpenRouterModel> { it.score }
                    .thenByDescending { it.contextLength }
                    .thenBy { it.id },
            )
            .toList()

    fun pickBest(models: List<OpenRouterModel>): OpenRouterModel? =
        rank(models).firstOrNull() ?: rank(CURATED_FALLBACK).firstOrNull()

    fun pickBest(modelsJson: String): OpenRouterModel? = pickBest(parseModelsJson(modelsJson))

    /** Ordered failover candidates, excluding [exclude] ids. */
    fun failoverOrder(models: List<OpenRouterModel>, exclude: Set<String> = emptySet()): List<OpenRouterModel> {
        val ranked = rank(models).ifEmpty { rank(CURATED_FALLBACK) }
        return ranked.filter { it.id !in exclude }.ifEmpty { ranked }
    }

    // ---- OpenRouter chat completions helpers --------------------------------------------

    /** Converts our flat Interactions function declarations into OpenAI-compatible `tools`. */
    fun toolsToOpenAi(declarations: List<JSONObject>): JSONArray {
        val tools = JSONArray()
        for (decl in declarations) {
            val function = JSONObject()
                .put("name", decl.optString("name"))
                .put("description", decl.optString("description"))
            decl.optJSONObject("parameters")?.let { function.put("parameters", it) }
            tools.put(JSONObject().put("type", "function").put("function", function))
        }
        return tools
    }

    fun chatRequestBody(
        model: String,
        messages: JSONArray,
        tools: JSONArray? = null,
        stream: Boolean = true,
        maxTokens: Int = 1024,
    ): JSONObject {
        val body = JSONObject()
            .put("model", model)
            .put("messages", messages)
            .put("stream", stream)
            .put("temperature", 0.2)
            .put("max_tokens", maxTokens)
        if (tools != null && tools.length() > 0) {
            body.put("tools", tools)
            body.put("tool_choice", "auto")
            body.put("parallel_tool_calls", false)
        }
        return body
    }

    data class ToolCall(val id: String, val name: String, val arguments: JSONObject, val rawArguments: String)
    data class AssistantTurn(val content: String, val toolCalls: List<ToolCall>, val finishReason: String)

    fun parseToolCallArguments(raw: String?): JSONObject {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return JSONObject()
        val direct = runCatching { JSONObject(text) }.getOrNull()
        if (direct != null) return direct
        val start = text.indexOf('{')
        val end = text.lastIndexOf('}')
        if (start >= 0 && end > start) {
            return runCatching { JSONObject(text.substring(start, end + 1)) }.getOrElse { JSONObject() }
        }
        return JSONObject()
    }

    /** Parses a non-streaming chat completion JSON into [AssistantTurn]. */    fun parseCompletion(json: JSONObject): AssistantTurn {
        val choice = json.optJSONArray("choices")?.optJSONObject(0)
        val message = choice?.optJSONObject("message")
        val content = message?.optString("content", "").orEmpty()
        val calls = ArrayList<ToolCall>()
        message?.optJSONArray("tool_calls")?.let { array ->
            for (i in 0 until array.length()) {
                val tc = array.optJSONObject(i) ?: continue
                val fn = tc.optJSONObject("function") ?: continue
                val name = fn.optString("name", "")
                if (name.isBlank()) continue
                val rawArgs = fn.optString("arguments", "")
                calls.add(
                    ToolCall(
                        id = tc.optString("id", "").ifBlank { "call_${i + 1}" },
                        name = name,
                        arguments = parseToolCallArguments(rawArgs),
                        rawArguments = rawArgs,
                    ),
                )
            }
        }
        return AssistantTurn(content.trim(), calls, choice?.optString("finish_reason", "") ?: "")
    }

    /**
     * Accumulates OpenAI-style SSE streaming deltas (content text + tool_calls fragments keyed by index).
     * Feed every `data:` JSON line (without the "data: " prefix). Ignore "[DONE]".
     */
    class StreamAccumulator {
        private val content = StringBuilder()
        private val calls = LinkedHashMap<Int, MutableCall>()
        private var finishReason = ""

        private class MutableCall(var id: String = "", var name: String = "", val arguments: StringBuilder = StringBuilder())

        fun feedData(dataLine: String): Boolean {
            val text = dataLine.trim()
            if (text.isEmpty() || text == "[DONE]") return false
            val root = runCatching { JSONObject(text) }.getOrNull() ?: return false
            val choice = root.optJSONArray("choices")?.optJSONObject(0) ?: return false
            choice.optString("finish_reason", "").takeIf { it.isNotEmpty() && it != "null" }?.let { finishReason = it }
            val delta = choice.optJSONObject("delta") ?: return false
            if (!delta.isNull("content")) {
                delta.optString("content", "").takeIf { it.isNotEmpty() }?.let { content.append(it) }
            }
            delta.optJSONArray("tool_calls")?.let { array ->
                for (i in 0 until array.length()) {
                    val part = array.optJSONObject(i) ?: continue
                    val index = part.optInt("index", i)
                    val call = calls.getOrPut(index) { MutableCall() }
                    part.optString("id", "").takeIf { it.isNotEmpty() }?.let { call.id = it }
                    val fn = part.optJSONObject("function")
                    if (!fn.isNull("name")) fn?.optString("name", "")?.takeIf { it.isNotEmpty() }?.let { call.name += it }
                    if (!fn.isNull("arguments")) fn?.optString("arguments", "")?.takeIf { it.isNotEmpty() }?.let { call.arguments.append(it) }
                }
            }
            // Legacy single function_call delta some :free providers still emit.
            delta.optJSONObject("function_call")?.let { fn ->
                val call = calls.getOrPut(0) { MutableCall() }
                if (!fn.isNull("name")) fn.optString("name", "").takeIf { it.isNotEmpty() }?.let { call.name += it }
                if (!fn.isNull("arguments")) fn.optString("arguments", "").takeIf { it.isNotEmpty() }?.let { call.arguments.append(it) }
            }
            return true
        }

        fun result(): AssistantTurn {
            val list = calls.entries.sortedBy { it.key }.mapNotNull { (index, call) ->
                if (call.name.isBlank()) return@mapNotNull null
                val raw = call.arguments.toString()
                ToolCall(
                    id = call.id.ifBlank { "call_${index + 1}" },
                    name = call.name,
                    arguments = parseToolCallArguments(raw),
                    rawArguments = raw,
                )
            }
            return AssistantTurn(content.toString().trim(), list, finishReason)
        }
    }

    /** Strips a surrounding ```json ... ``` / ``` ... ``` code fence when present. */
    private fun unfence(text: String): String {
        val trimmed = text.trim()
        if (!trimmed.startsWith("```")) return trimmed
        val firstNewline = trimmed.indexOf('\n')
        val body = if (firstNewline >= 0) trimmed.substring(firstNewline + 1) else trimmed.removePrefix("```")
        val withoutClose = if (body.trimEnd().endsWith("```")) body.trimEnd().removeSuffix("```") else body
        return withoutClose.trim()
    }

    private val toolCallTag = Regex("<tool_call>([\\s\\S]*?)</tool_call>", RegexOption.IGNORE_CASE)

    private fun parseCallObject(obj: JSONObject, fallbackId: String): ToolCall? {
        // { "tool": "name", "arguments": {...} } | { "name": "name", "arguments": ... } |
        // { "function": { "name": "name", "arguments": "..." } }
        val fn = obj.optJSONObject("function")
        val name = (obj.optString("tool", "").ifBlank { obj.optString("name", "") }
            .ifBlank { fn?.optString("name", "").orEmpty() }).trim()
        if (name.isEmpty()) return null
        val rawArgs = when {
            !obj.isNull("arguments") -> obj.opt("arguments")
            !obj.isNull("args") -> obj.opt("args")
            !obj.isNull("parameters") -> obj.opt("parameters")
            else -> fn?.opt("arguments") ?: fn?.opt("args")
        }
        val args: JSONObject = when (rawArgs) {
            is JSONObject -> rawArgs
            is String -> parseToolCallArguments(rawArgs)
            else -> JSONObject()
        }
        val raw = when (rawArgs) {
            is String -> rawArgs
            is JSONObject -> rawArgs.toString()
            else -> args.toString()
        }
        val id = obj.optString("id", "").trim().ifBlank { fallbackId }
        return ToolCall(id, name, args, raw)
    }

    /** Extracts every tool call from a JSON object / array / tool_calls envelope, or null when there is none. */
    private fun parseCallJson(text: String): AssistantTurn? {
        val startObj = text.indexOf('{')
        val startArr = text.indexOf('[')
        val start = when {
            startObj < 0 -> startArr
            startArr < 0 -> startObj
            else -> minOf(startObj, startArr)
        }
        if (start < 0) return null
        val endObj = text.lastIndexOf('}')
        val endArr = text.lastIndexOf(']')
        val end = maxOf(endObj, endArr)
        if (end <= start) return null
        val slice = text.substring(start, end + 1).trim()
        val calls = ArrayList<ToolCall>()
        var speak = ""
        if (slice.startsWith("[")) {
            val array = runCatching { JSONArray(slice) }.getOrNull() ?: return null
            for (i in 0 until array.length()) {
                array.optJSONObject(i)?.let { parseCallObject(it, "call_text_${i + 1}") }?.let(calls::add)
            }
        } else {
            val obj = runCatching { JSONObject(slice) }.getOrNull() ?: return null
            obj.optJSONArray("tool_calls")?.let { array ->
                for (i in 0 until array.length()) {
                    array.optJSONObject(i)?.let { parseCallObject(it, "call_text_${i + 1}") }?.let(calls::add)
                }
            }
            if (calls.isEmpty()) parseCallObject(obj, "call_text_1")?.let(calls::add)
            if (calls.isEmpty()) speak = obj.optString("speak", obj.optString("say", "")).trim()
        }
        return when {
            calls.isNotEmpty() -> AssistantTurn("", calls, "tool_calls")
            speak.isNotEmpty() -> AssistantTurn(speak, emptyList(), "stop")
            else -> null
        }
    }

    /**
     * Compact-JSON text tool fallback for :free models that put a tool call inside `content` text
     * (fenced ```json, <tool_call>...</tool_call> tags, or a bare JSON object/array) instead of populating
     * `delta.tool_calls`. Also understands {"speak":"..."} and plain prose. Always safe to call when
     * native toolCalls is empty.
     */
    fun parseTextOnlyTurn(content: String): AssistantTurn {
        val raw = content.trim()
        val tagged = toolCallTag.findAll(raw).map { it.groupValues[1].trim() }.filter { it.isNotEmpty() }.toList()
        if (tagged.isNotEmpty()) {
            val calls = ArrayList<ToolCall>()
            for ((i, block) in tagged.withIndex()) {
                val inner = unfence(block)
                val obj = runCatching { JSONObject(inner) }.getOrNull()
                    ?: runCatching { JSONObject(inner.substring(inner.indexOf('{'), inner.lastIndexOf('}') + 1)) }.getOrNull()
                    ?: continue
                parseCallObject(obj, "call_text_${i + 1}")?.let(calls::add)
            }
            if (calls.isNotEmpty()) {
                return AssistantTurn(raw.replace(toolCallTag, "").trim(), calls, "tool_calls")
            }
        }
        val text = unfence(raw)
        parseCallJson(text)?.let { return it }
        return AssistantTurn(text, emptyList(), "stop")
    }

    // ---- Failover with short cooldowns -------------------------------------------------

    class Failover(models: List<OpenRouterModel>, private val cooldownMs: Long = 60_000L) {
        private val ranked: List<String> = rank(models).ifEmpty { rank(CURATED_FALLBACK) }.map { it.id }
        private val cooldownUntil = HashMap<String, Long>()

        val orderedIds: List<String> get() = ranked

        fun isCooling(modelId: String, nowMs: Long): Boolean = (cooldownUntil[modelId] ?: 0L) > nowMs

        /** Current best model that is not cooling (falls back to the first when all are cooling). */
        fun activeModel(nowMs: Long): String = ranked.firstOrNull { !isCooling(it, nowMs) } ?: ranked.first()

        fun candidates(nowMs: Long): List<String> {
            val fresh = ranked.filter { !isCooling(it, nowMs) }
            val cooling = ranked.filter { isCooling(it, nowMs) }.sortedBy { cooldownUntil[it] ?: Long.MAX_VALUE }
            return fresh + cooling
        }

        fun markSuccess(modelId: String) {
            cooldownUntil.remove(modelId)
        }

        /** Returns true if the status should cool this model down (429/404/5xx) and move on. */
        fun markFailure(modelId: String, statusCode: Int, nowMs: Long): Boolean {
            val retryable = statusCode == 429 || statusCode == 404 || statusCode == 503 || statusCode == 502 ||
                statusCode == 500 || statusCode == 408 || statusCode == 0
            if (retryable) cooldownUntil[modelId] = nowMs + cooldownMs
            return retryable
        }

        fun cooldownRemaining(modelId: String, nowMs: Long): Long = ((cooldownUntil[modelId] ?: 0L) - nowMs).coerceAtLeast(0L)
    }
}
