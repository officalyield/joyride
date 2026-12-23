package inc.`fun`.joyride.live

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * "Test connection & save" for the API key screen.
 *
 *  1. `GET /v1beta/models` (header `x-goog-api-key`) validates the key itself — free and paid
 *     Gemini API keys both answer 200 here, so 400/401/403 at this step means a genuinely bad key
 *     and Google's actual `error.message` is shown.
 *  2. `gemini-4-live` (free tier) runs over the BidiGenerateContent WebSocket: a valid key is all
 *     that is needed, so it returns [Result.Ok] right away.
 *  3. Paid WebRTC models (`gemini-live-1` / `gemini-live-duplex-1`) are probed with
 *     `POST /v1beta/interactions` (clean payload, store:false) and cancelled immediately on success.
 *     If the create is rejected with HTTP 400/403/429 (no paid Live Interactions access, e.g. a
 *     free-tier key, quota, or request rejection), the probe still lets the key be saved and returns
 *     [Result.OkFallbackFreeTier] so the app can switch the model to `gemini-4-live` and explain why.
 */
object GeminiLiveConnectionProbe {
    sealed interface Result {
        data object Ok : Result
        /** Key is valid, but Live Interactions refused it — caller saves the key and switches to gemini-4-live. */
        data class OkFallbackFreeTier(val reason: String) : Result
        data class Failed(val message: String) : Result
    }

    private const val JSON_MEDIA = "application/json; charset=utf-8"

    private fun client(): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .build()

    fun test(apiKey: String, model: String): Result {
        val key = apiKey.trim()
        if (key.isEmpty()) return Result.Failed("API 키를 입력하세요.")
        val client = client()
        try {
            // Step 1: validate the key itself (GET /v1beta/models).
            validateKey(client, key, model)?.let { return it }

            // Step 2: gemini-4-live (free tier · BidiGenerateContent WebSocket) — valid key is enough.
            if (GeminiLiveProtocol.isFreeBidi(model)) return Result.Ok

            // Step 3: probe the paid Live Interactions create with the clean payload (no audio_config).
            val setup = GeminiLiveProtocol.LiveSetupConfig(
                model = model,
                voiceName = GeminiLiveProtocol.DEFAULT_VOICE,
                languageCode = GeminiLiveProtocol.DEFAULT_LANGUAGE,
                thinkingLevel = GeminiLiveProtocol.normalizeThinking(model, null),
                systemInstruction = "Reply with a single word: OK.",
                toolDeclarations = emptyList(),
            )
            val body = GeminiLiveProtocol.buildCreateInteraction(setup).toString().toRequestBody(JSON_MEDIA.toMediaType())
            val request = Request.Builder()
                .url(GeminiLiveProtocol.interactionsUrl())
                .header("x-goog-api-key", key)
                .post(body)
                .build()
            client.newCall(request).execute().use { response ->
                val text = response.body?.string().orEmpty()
                if (response.isSuccessful) {
                    val id = GeminiLiveProtocol.parseInteractionId(text)
                        ?: return Result.Failed("세션 ID를 받지 못했습니다. API 응답 형식을 확인하세요.")
                    // Best-effort cancel so the probe interaction does not linger on the server.
                    runCatching {
                        val cancel = Request.Builder()
                            .url(GeminiLiveProtocol.cancelUrl(id))
                            .header("x-goog-api-key", key)
                            .post("{}".toRequestBody(JSON_MEDIA.toMediaType()))
                            .build()
                        client.newCall(cancel).execute().use { }
                    }
                    return Result.Ok
                }
                val server = GeminiLiveProtocol.parseGoogleError(text).orEmpty()
                return if (GeminiLiveProtocol.shouldFallbackToFreeTier(response.code)) {
                    Result.OkFallbackFreeTier(
                        reason = server.takeIf { it.isNotBlank() }
                            ?: "Live Interactions가 이 키를 HTTP ${response.code}로 거부했습니다.",
                    )
                } else {
                    Result.Failed(GeminiLiveProtocol.httpErrorFor(response.code, model, server))
                }
            }
        } catch (e: java.net.UnknownHostException) {
            return Result.Failed("네트워크에 연결할 수 없습니다. 인터넷 연결을 확인하세요.")
        } catch (e: java.net.SocketTimeoutException) {
            return Result.Failed("연결 시간이 초과되었습니다. 네트워크를 확인하고 다시 시도하세요.")
        } catch (e: Exception) {
            return Result.Failed("연결하지 못했습니다. API 키와 네트워크를 확인하세요. (" + e.javaClass.simpleName + ")")
        } finally {
            runCatching { client.dispatcher.executorService.shutdown() }
            runCatching { client.connectionPool.evictAll() }
        }
    }

    /** Returns null when the key is valid, otherwise a Failed result carrying Google's real message. */
    private fun validateKey(client: OkHttpClient, key: String, model: String): Result? {
        val request = Request.Builder()
            .url(GeminiLiveProtocol.modelsUrl())
            .header("x-goog-api-key", key)
            .get()
            .build()
        client.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                val server = GeminiLiveProtocol.parseGoogleError(text).orEmpty()
                return Result.Failed(GeminiLiveProtocol.httpErrorFor(response.code, model, server))
            }
            // Key is valid. For gemini-4-live the BidiGenerateContent WebSocket answers directly with
            // this key, so no extra create/cancel probe is needed (see step 2 in test()).
            return null
        }
    }
}
