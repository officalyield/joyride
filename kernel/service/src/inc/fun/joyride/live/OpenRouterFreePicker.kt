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
) {
    val isFree: Boolean
        get() = id.endsWith(":free", ignoreCase = true) ||
            (zeroPrice(promptPrice) && zeroPrice(completionPrice) && promptPrice.isNotBlank() && completionPrice.isNotBlank())
    val hasImage: Boolean get() = inputModalities.any { it == "image" }
    val hasAudio: Boolean get() = inputModalities.any { it == "audio" }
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
 * Picks the smartest FREE vision-capable OpenRouter model (preferring models that also accept audio):
 *  1. keep only :free (or $0/$0 pricing) models whose input modalities include "image"
 *  2. rank with heuristics: audio+image bonus, parameter count, flagship family, reasoning keywords,
 *     native tool support, context length and recency
 *  3. expose a failover order so 429/503/404/timeout immediately moves to the next model
 *
 * Curated fallback list is used only when the live /models list cannot be fetched (offline).
 */
object OpenRouterFreePicker {
    const val MODELS_URL = "https://openrouter.ai/api/v1/models"
    const val CHAT_COMPLETIONS_URL = "https://openrouter.ai/api/v1/chat/completions"

    private val paramRegex = Regex("(\\d+(?:\\.\\d+)?)\\s*[bB]\\b")

    private fun curated(id: String, name: String, inputs: List<String>, tools: Boolean, context: Int, created: Long): OpenRouterModel =
        OpenRouterModel(
            id = id, name = name, contextLength = context, inputModalities = inputs,
            outputModalities = listOf("text"), supportsTools = tools,
            promptPrice = "0", completionPrice = "0", created = created,
            score = scoreModel(id, name, inputs, tools, context, created),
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
            score = scoreModel(id, name, inputs, tools, context, created),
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
    ): Int {
        val haystack = (id + " " + name).lowercase(Locale.ROOT)
        var score = 0
        if (inputs.contains("image")) score += 100
        // Audio+image models are strongly preferred (native audio understanding).
        if (inputs.contains("audio")) score += 1000
        // Parameter count heuristic: 72B ≈ 288, capped at 400.
        val params = paramRegex.find(haystack)?.groupValues?.getOrNull(1)?.toDoubleOrNull()
        if (params != null) score += minOf(400, (params * 4).toInt())
        // Flagship / capable families.
        score += when {
            "gemini" in haystack -> 170
            "gpt-5" in haystack || "gpt-4" in haystack || "o3" in haystack || "o4" in haystack -> 150
            "claude" in haystack -> 140
            "deepseek" in haystack -> 120
            "qwen" in haystack -> 105
            "llama" in haystack -> 85
            "mistral" in haystack || "magistral" in haystack -> 75
            "gemma" in haystack -> 60
            "internvl" in haystack || "pixtral" in haystack || "molmo" in haystack -> 55
            else -> 0
        }
        if ("thinking" in haystack || "reasoning" in haystack || "qwq" in haystack || "r1" in haystack) score += 90
        if ("vision" in haystack || " vl" in haystack || "-vl" in haystack || "omni" in haystack) score += 30
        if (supportsTools) score += 45
        score += (contextLength / 1000).coerceAtMost(200)
        // Recency: months since 2025-01-01, capped at 36 months.
        if (created > 0L) {
            val months = ((created - 1_735_689_600L) / 2_592_000L).coerceIn(0L, 36L).toInt()
            score += months * 3
        }
        return score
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
            delta.optString("content", "").takeIf { it.isNotEmpty() }?.let { content.append(it) }
            delta.optJSONArray("tool_calls")?.let { array ->
                for (i in 0 until array.length()) {
                    val part = array.optJSONObject(i) ?: continue
                    val index = part.optInt("index", i)
                    val call = calls.getOrPut(index) { MutableCall() }
                    part.optString("id", "").takeIf { it.isNotEmpty() }?.let { call.id = it }
                    val fn = part.optJSONObject("function")
                    fn?.optString("name", "")?.takeIf { it.isNotEmpty() }?.let { call.name += it }
                    fn?.optString("arguments", "")?.takeIf { it.isNotEmpty() }?.let { call.arguments.append(it) }
                }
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

    /**
     * Strict compact-JSON fallback for :free models without native tool support.
     * Accepts {"tool":"tap_element","arguments":{...}} or {"speak":"..."} (optionally inside code fences).
     */
    fun parseTextOnlyTurn(content: String): AssistantTurn {
        val text = content.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        val start = text.indexOf('{')
        val end = text.lastIndexOf('}')
        if (start >= 0 && end > start) {
            val obj = runCatching { JSONObject(text.substring(start, end + 1)) }.getOrNull()
            if (obj != null) {
                val tool = obj.optString("tool", obj.optString("name", "")).trim()
                if (tool.isNotEmpty()) {
                    val args = obj.optJSONObject("arguments") ?: obj.optJSONObject("args") ?: JSONObject()
                    return AssistantTurn(
                        content = "",
                        toolCalls = listOf(ToolCall("call_text_1", tool, args, args.toString())),
                        finishReason = "tool_calls",
                    )
                }
                val speak = obj.optString("speak", obj.optString("say", "")).trim()
                if (speak.isNotEmpty()) return AssistantTurn(speak, emptyList(), "stop")
            }
        }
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
