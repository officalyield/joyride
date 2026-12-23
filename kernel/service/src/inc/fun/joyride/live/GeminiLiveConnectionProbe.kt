package inc.`fun`.joyride.live

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * "Test connection" for the API key screen: creates a minimal Live Interactions session
 * (POST /v1beta/interactions with store:false) and immediately cancels it. This verifies the
 * API key, paid-tier Live Interactions access and the selected model without opening WebRTC media.
 */
object GeminiLiveConnectionProbe {
    sealed interface Result {
        data object Ok : Result
        data class Failed(val message: String) : Result
    }

    private const val JSON_MEDIA = "application/json; charset=utf-8"

    fun test(apiKey: String, model: String): Result {
        val key = apiKey.trim()
        if (key.isEmpty()) return Result.Failed("API 키를 입력하세요.")
        val client = OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .build()
        try {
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
                if (!response.isSuccessful) {
                    return Result.Failed(GeminiLiveProtocol.httpErrorFor(response.code, model))
                }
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
}
