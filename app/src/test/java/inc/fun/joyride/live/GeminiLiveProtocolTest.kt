package inc.`fun`.joyride.live

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GeminiLiveProtocolTest {
    private fun config(model: String = "gemini-live-1", thinking: String = "minimal") =
        GeminiLiveProtocol.LiveSetupConfig(
            model = model,
            voiceName = "Fola",
            languageCode = "ko-KR",
            thinkingLevel = thinking,
            systemInstruction = "You are Joy.",
            toolDeclarations = GeminiLiveTools.declarations(),
        )

    private fun createBody(model: String = "gemini-live-1", thinking: String = "minimal"): JSONObject =
        GeminiLiveProtocol.buildCreateInteraction(config(model, thinking))

    @Test fun endpointsMatchTheV1BetaLiveInteractionsRoutes() {
        assertEquals("https://generativelanguage.googleapis.com/v1beta/interactions", GeminiLiveProtocol.interactionsUrl())
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/interactions/v1_abc:webrtc",
            GeminiLiveProtocol.webrtcUrl("v1_abc"),
        )
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/interactions/v1_abc/auth_tokens",
            GeminiLiveProtocol.authTokensUrl("v1_abc"),
        )
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/interactions/v1_abc/cancel",
            GeminiLiveProtocol.cancelUrl("v1_abc"),
        )
        assertEquals("events", GeminiLiveProtocol.DATA_CHANNEL_LABEL)
    }

    @Test fun createInteractionBodyUsesStoreFalseAndVerifiedSnakeCaseFields() {
        val body = createBody()
        assertEquals("gemini-live-1", body.getString("model"))
        assertFalse("Live Interactions require store:false", body.getBoolean("store"))
        assertFalse("no input → creates a live interaction", body.has("input"))
        assertFalse(body.has("stream"))
        assertEquals("You are Joy.", body.getString("system_instruction"))

        val generation = body.getJSONObject("generation_config")
        assertEquals("minimal", generation.getString("thinking_level"))
        assertFalse("thinkingBudget is not an Interactions field", generation.has("thinking_budget"))
        val speech = generation.getJSONArray("speech_config")
        assertEquals("speech_config must be an array", 1, speech.length())
        assertEquals("Fola", speech.getJSONObject(0).getString("voice"))
        assertEquals("ko-KR", speech.getJSONObject(0).getString("language"))
        assertFalse(
            "unverified audio_config caused HTTP 400 Unknown name audio_config — must not be sent",
            generation.has("audio_config"),
        )

        val tools = body.getJSONArray("tools")
        assertEquals(GeminiLiveTools.NAMES.size, tools.length())
        for (i in 0 until tools.length()) {
            val tool = tools.getJSONObject(i)
            assertEquals("function", tool.getString("type"))
            assertEquals(GeminiLiveTools.NAMES[i], tool.getString("name"))
            assertFalse("Interactions tools have no behavior field", tool.has("behavior"))
            if (tool.has("parameters")) assertEquals("object", tool.getJSONObject("parameters").getString("type"))
        }
    }

    @Test fun thinkingLevelIsLowercaseAndDuplexRulesAreEnforced() {
        assertEquals("minimal", createBody("gemini-live-1", "minimal").getJSONObject("generation_config").getString("thinking_level"))
        assertEquals("high", createBody("gemini-live-1", "HIGH").getJSONObject("generation_config").getString("thinking_level"))
        val duplex = createBody("gemini-live-duplex-1", "medium")
        assertEquals("gemini-live-duplex-1", duplex.getString("model"))
        assertEquals("medium", duplex.getJSONObject("generation_config").getString("thinking_level"))

        assertEquals(listOf("low", "medium", "high"), GeminiLiveProtocol.thinkingLevelsFor("gemini-live-duplex-1"))
        assertEquals("medium", GeminiLiveProtocol.normalizeThinking("gemini-live-duplex-1", "minimal"))
        assertEquals("low", GeminiLiveProtocol.normalizeThinking("gemini-live-duplex-1", "LOW"))
        assertEquals("minimal", GeminiLiveProtocol.normalizeThinking("gemini-live-1", "bogus"))
        assertTrue(GeminiLiveProtocol.isDuplex("gemini-live-duplex-1"))
        assertFalse(GeminiLiveProtocol.isDuplex("gemini-live-1"))
    }

    @Test fun duplexClampsMinimalThinkingToMediumInsteadOfSendingAnInvalidRequest() {
        assertEquals("medium", createBody("gemini-live-duplex-1", "minimal").getJSONObject("generation_config").getString("thinking_level"))
    }

    @Test fun parsesInteractionIdAndAuthToken() {
        assertEquals("int_123", GeminiLiveProtocol.parseInteractionId("""{"id":"int_123","status":"in_progress"}"""))
        assertEquals("int_456", GeminiLiveProtocol.parseInteractionId("""{"interaction":{"id":"int_456"}}"""))
        assertNull(GeminiLiveProtocol.parseInteractionId("""{"nope":true}"""))
        assertNull(GeminiLiveProtocol.parseInteractionId("not json"))

        assertEquals("auth_tokens/abc", GeminiLiveProtocol.parseAuthToken("""{"auth_token":"auth_tokens/abc","expires_at":"2026-12-23T16:00:00Z"}"""))
        val expire = "2026-12-24T00:00:00Z"
        assertEquals(expire, GeminiLiveProtocol.buildAuthTokenBody(expire).getString("expire_time"))
        assertEquals(0, GeminiLiveProtocol.buildAuthTokenBody(null).length())
    }

    @Test fun webrtcSdpExchangeUsesOfferSdpAndAnswerSdp() {
        assertEquals("v=0 offer", GeminiLiveProtocol.buildWebRtcBody("v=0 offer").getString("offer_sdp"))
        assertEquals("v=0 answer", GeminiLiveProtocol.parseAnswerSdp("""{"answer_sdp":"v=0 answer"}"""))
        assertNull(GeminiLiveProtocol.parseAnswerSdp("""{"sdp":"v=0"}"""))
        assertNull(GeminiLiveProtocol.parseAnswerSdp("broken"))
    }

    @Test fun clientEventsMatchTheDataChannelWireContract() {
        // function_result
        val result = JSONObject().put("ok", true).put("result", "Tapped #3")
        val fr = GeminiLiveProtocol.buildFunctionResult("call_1", "tap_element", false, result)
        assertEquals("function_result", fr.getString("event_type"))
        assertEquals("call_1", fr.getString("call_id"))
        assertEquals("tap_element", fr.getString("name"))
        assertFalse(fr.getBoolean("is_error"))
        assertTrue(fr.getJSONObject("result").getBoolean("ok"))
        val err = GeminiLiveProtocol.buildFunctionResult("call_2", "type_text", true, JSONObject().put("ok", false))
        assertTrue(err.getBoolean("is_error"))

        // input.video.append
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())
        val video = GeminiLiveProtocol.buildInputVideoAppend(jpeg)
        assertEquals("input.video.append", video.getString("event_type"))
        assertEquals("image/jpeg", video.getString("mime_type"))
        assertEquals("/9j/", video.getString("data"))
        assertFalse(video.has("stream_id"))
        assertEquals("stream-1", GeminiLiveProtocol.buildInputVideoAppend(jpeg, "stream-1").getString("stream_id"))
        assertEquals(video.getString("event_type"), JSONObject(GeminiLiveProtocol.buildInputVideoAppendJson(jpeg)).getString("event_type"))

        // DataChannel 64 KiB SCTP safety guard (~48 KiB raw JPEG cap)
        assertTrue(GeminiLiveProtocol.fitsDataChannel(ByteArray(GeminiLiveProtocol.MAX_DATACHANNEL_JPEG_BYTES)))
        assertFalse(GeminiLiveProtocol.fitsDataChannel(ByteArray(GeminiLiveProtocol.MAX_DATACHANNEL_JPEG_BYTES + 1)))
        assertFalse(GeminiLiveProtocol.fitsDataChannel(ByteArray(0)))

        // discrete text input (gemini-live-1 only)
        val text = GeminiLiveProtocol.buildInputText("설정 열어줘")
        assertEquals("input", text.getString("event_type"))
        val part = text.getJSONArray("content").getJSONObject(0)
        assertEquals("text", part.getString("type"))
        assertEquals("설정 열어줘", part.getString("text"))

        // lifecycle events
        assertEquals("interaction.complete", GeminiLiveProtocol.buildInteractionComplete().getString("event_type"))
        assertEquals("interaction.cancel", GeminiLiveProtocol.buildInteractionCancel().getString("event_type"))
        assertEquals("interaction.disconnect", GeminiLiveProtocol.buildInteractionDisconnect().getString("event_type"))
        // Audio must never be sent on the WebRTC DataChannel.
        for (name in listOf("input.audio.append", "input.audio.activity_start", "input.audio.activity_end", "input.audio.stop")) {
            assertFalse(fr.toString().contains(name))
        }
    }

    @Test fun parsesSingleAndBatchedDataChannelServerEvents() {
        val single = GeminiLiveProtocol.parseServerEvents(
            """{"event_type":"function_call","call_id":"c1","name":"tap_element","arguments":{"id":3}}""",
        )
        assertEquals(1, single.size)
        val call = single.single() as GeminiLiveProtocol.ServerEvent.FunctionCall
        assertEquals("c1", call.callId)
        assertEquals("tap_element", call.name)
        assertEquals(3, call.arguments.getInt("id"))

        val batch = GeminiLiveProtocol.parseServerEvents(
            """{"events":[
                {"event_type":"interaction.connected"},
                {"event_type":"interaction.status_update","status":"in_progress"},
                {"event_type":"output.interrupted"},
                {"event_type":"interaction.requires_reconnection"},
                {"event_type":"output.transcript.start","transcript_id":"tr_1","source":"model"},
                {"event_type":"output.transcript.delta","transcript_id":"tr_1","transcription_type":"final","text":"안녕"},
                {"event_type":"output.transcript.stop","transcript_id":"tr_1"},
                {"event_type":"step.start"},
                {"event_type":"usage_update"}
            ]}""",
        )
        assertEquals(7, batch.size)
        assertTrue(batch[0] is GeminiLiveProtocol.ServerEvent.Connected)
        assertEquals("in_progress", (batch[1] as GeminiLiveProtocol.ServerEvent.Status).status)
        assertEquals(GeminiLiveProtocol.ServerEvent.Interrupted, batch[2])
        assertEquals(GeminiLiveProtocol.ServerEvent.RequiresReconnection, batch[3])
        assertEquals("tr_1", (batch[4] as GeminiLiveProtocol.ServerEvent.TranscriptStart).transcriptId)
        val delta = batch[5] as GeminiLiveProtocol.ServerEvent.TranscriptDelta
        assertEquals("final", delta.transcriptionType)
        assertEquals("안녕", delta.text)
        assertEquals("tr_1", (batch[6] as GeminiLiveProtocol.ServerEvent.TranscriptStop).transcriptId)
    }

    @Test fun parsesFlexibleFunctionCallShapes() {
        // `id` instead of `call_id` + `args` instead of `arguments` (object)
        val byId = GeminiLiveProtocol.parseServerEvents(
            """{"event_type":"function_call","id":"call_42","name":"open_app","args":{"package_or_name":"youtube"}}""",
        ).single() as GeminiLiveProtocol.ServerEvent.FunctionCall
        assertEquals("call_42", byId.callId)
        assertEquals("open_app", byId.name)
        assertEquals("youtube", byId.arguments.getString("package_or_name"))

        // `arguments` as a JSON-encoded string
        val stringArgs = GeminiLiveProtocol.parseServerEvents(
            """{"event_type":"function_call","call_id":"c2","name":"tap_element","arguments":"{\"id\":5}"}""",
        ).single() as GeminiLiveProtocol.ServerEvent.FunctionCall
        assertEquals(5, stringArgs.arguments.getInt("id"))

        // nested function_call object
        val nested = GeminiLiveProtocol.parseServerEvents(
            """{"event_type":"function_call","function_call":{"id":"c3","name":"scroll","args":{"direction":"down"}}}""",
        ).single() as GeminiLiveProtocol.ServerEvent.FunctionCall
        assertEquals("c3", nested.callId)
        assertEquals("scroll", nested.name)
        assertEquals("down", nested.arguments.getString("direction"))

        // `type` alias and raw JSON array root
        val array = GeminiLiveProtocol.parseServerEvents(
            """[{"type":"function_call","name":"press_global","args":{"action":"back"}}]""",
        ).single() as GeminiLiveProtocol.ServerEvent.FunctionCall
        assertEquals("press_global", array.name)
        assertEquals("back", array.arguments.getString("action"))
        assertTrue("a missing call_id must still execute the tool", array.callId.isNotBlank())
    }

    @Test fun parsesTerminalAndErrorEvents() {
        val done = GeminiLiveProtocol.parseServerEvents("""{"event_type":"interaction.completed","interaction_id":"i1"}""")
        assertEquals(GeminiLiveProtocol.ServerEvent.Completed, done.single())
        val cancelled = GeminiLiveProtocol.parseServerEvents("""{"event_type":"interaction.cancelled"}""")
        assertEquals(GeminiLiveProtocol.ServerEvent.Cancelled, cancelled.single())
        val cancelledUs = GeminiLiveProtocol.parseServerEvents("""{"event_type":"interaction.canceled"}""")
        assertEquals(GeminiLiveProtocol.ServerEvent.Cancelled, cancelledUs.single())
        val error = GeminiLiveProtocol.parseServerEvents(
            """{"event_type":"error","error":{"code":"rate_limit_exceeded","message":"too many"}}""",
        ).single() as GeminiLiveProtocol.ServerEvent.ServerError
        assertEquals("rate_limit_exceeded", error.code)
        assertTrue(GeminiLiveProtocol.serverErrorFor(error.code, error.message).contains("제한"))
        assertTrue(GeminiLiveProtocol.serverErrorFor("invalid_argument", "").contains("올바르지"))
        assertTrue(GeminiLiveProtocol.serverErrorFor("permission_denied", "").contains("API 키"))
        assertTrue(GeminiLiveProtocol.parseServerEvents("not json").isEmpty())
        assertTrue(GeminiLiveProtocol.parseServerEvents("{}").isEmpty())
    }

    @Test fun transcriptTrackerAccumulatesFinalDeltasAndReplacesInterimTail() {
        val tracker = GeminiLiveProtocol.TranscriptTracker()
        tracker.start("tr_1", "user")
        assertNull("user interim transcripts are not shown as model captions", tracker.delta("tr_1", "설정", "interim"))
        assertNull(tracker.delta("tr_1", " 설정 켜줘", "final"))
        val userLine = tracker.stop("tr_1")
        assertEquals("user", userLine?.source)
        assertEquals("설정 켜줘", userLine?.text)
        assertNull(tracker.stop("tr_1"))

        tracker.start("tr_2", "model")
        assertEquals("설정", tracker.delta("tr_2", "설정", "final")?.text)
        assertEquals("설정열", tracker.delta("tr_2", "열", "interim")?.text)
        assertEquals("설정 열게요", tracker.delta("tr_2", " 열게요", "final")?.text)
        val finalLine = tracker.stop("tr_2")
        assertEquals("model", finalLine?.source)
        assertEquals("설정 열게요", finalLine?.text)
        assertNull(tracker.stop("tr_2"))
    }

    @Test fun httpErrorsAreActionableKoreanMessages() {
        assertTrue(GeminiLiveProtocol.httpErrorFor(401, "gemini-live-1").contains("API 키"))
        assertTrue(GeminiLiveProtocol.httpErrorFor(403, "gemini-live-1").contains("유료"))
        assertTrue(GeminiLiveProtocol.httpErrorFor(404, "gemini-live-1").contains("gemini-live-1"))
        assertTrue(GeminiLiveProtocol.httpErrorFor(429, "gemini-live-1").contains("할당량"))
        assertTrue(GeminiLiveProtocol.httpErrorFor(503, "gemini-live-1").contains("503"))
        assertTrue(GeminiLiveProtocol.httpErrorFor(400, "gemini-live-1").contains("400"))
    }

    @Test fun httpErrorForAlwaysAppendsGoogleServerMessageCleanly() {
        val raw = """{"error":{"code":400,"message":"Invalid JSON payload received. Unknown name \"audio_config\" at 'generation_config'","status":"INVALID_ARGUMENT"}}"""
        val server = GeminiLiveProtocol.parseGoogleError(raw)
        assertEquals("Invalid JSON payload received. Unknown name \"audio_config\" at 'generation_config'", server)
        val message = GeminiLiveProtocol.httpErrorFor(400, "gemini-live-1", server.orEmpty())
        assertTrue(message.contains("HTTP 400"))
        assertTrue("the real server reason must never be swallowed", message.contains("Unknown name \"audio_config\""))
        assertTrue(message.contains("Google:"))

        // whitespace is collapsed and over-long messages are shortened cleanly with an ellipsis
        val long = "x".repeat(400)
        assertTrue(GeminiLiveProtocol.shortenServerMessage("a\n\n b   $long").endsWith("…"))
        assertTrue(GeminiLiveProtocol.shortenServerMessage("a\n\n b   $long").length <= 180)
        assertEquals("a b", GeminiLiveProtocol.shortenServerMessage("  a\n b  "))
        assertEquals(null, GeminiLiveProtocol.parseGoogleError(""))
        assertEquals("plain text error", GeminiLiveProtocol.parseGoogleError("plain text error"))
        assertEquals(null, GeminiLiveProtocol.parseGoogleError("{\"nope\":true}"))
    }

    @Test fun freeTierFallbackCoversExactly400_403_429() {
        assertTrue(GeminiLiveProtocol.shouldFallbackToFreeTier(400))
        assertTrue(GeminiLiveProtocol.shouldFallbackToFreeTier(403))
        assertTrue(GeminiLiveProtocol.shouldFallbackToFreeTier(429))
        assertFalse(GeminiLiveProtocol.shouldFallbackToFreeTier(401))
        assertFalse(GeminiLiveProtocol.shouldFallbackToFreeTier(404))
        assertFalse(GeminiLiveProtocol.shouldFallbackToFreeTier(500))
    }

    @Test fun modelsIncludeFreeGemini4LiveWebSocketOption() {
        val free = GeminiLiveProtocol.MODELS.firstOrNull { it.id == GeminiLiveProtocol.MODEL_FREE_4_LIVE }
        assertEquals("gemini-4-live", free?.id)
        assertEquals("Gemini 4 Live (무료 티어 · WebSocket)", free?.label)
        assertTrue(GeminiLiveProtocol.isFreeBidi("gemini-4-live"))
        assertTrue(GeminiLiveProtocol.isFreeBidi("models/gemini-4-live"))
        assertFalse(GeminiLiveProtocol.isFreeBidi("gemini-live-1"))
        assertFalse(GeminiLiveProtocol.isFreeBidi("gemini-live-duplex-1"))
        assertTrue(GeminiLiveProtocol.isWebRtc("gemini-live-1"))
        assertFalse(GeminiLiveProtocol.isWebRtc("gemini-4-live"))
    }

    @Test fun systemPromptCoversToolsSafetyAndDuplexAddendum() {
        val prompt = GeminiLiveSystemPrompt.forModel("gemini-live-1", "")
        assertTrue(prompt.contains("tap_element"))
        assertTrue(prompt.contains("password"))
        assertTrue(prompt.contains("confirmation"))
        assertFalse(prompt.contains("FULL-DUPLEX MODE"))
        val duplex = GeminiLiveSystemPrompt.forModel("gemini-live-duplex-1", "한국어로 답해")
        assertTrue(duplex.contains("FULL-DUPLEX MODE"))
        assertTrue(duplex.contains("한국어로 답해"))
    }

    @Test fun systemPromptIsActionFirstAndBansSpeechOnlyStalls() {
        val prompt = GeminiLiveSystemPrompt.DEFAULT
        assertTrue(prompt.contains("ACTION FIRST"))
        assertTrue("must ban speech-only promise", prompt.contains("NEVER end a turn with only a promise"))
        assertTrue("must name the exact user-reported stall phrase", prompt.contains("지금 바로 할게요"))
        assertTrue(prompt.contains("조금만 기다려 주세요"))
        assertTrue(prompt.contains("same turn"))
        assertTrue("must give a concrete Korean example", prompt.contains("open_app(package_or_name=\"youtube\")"))
        assertTrue(prompt.contains("refresh_screen"))
        assertTrue("must model speech-only '설정 열게요'", !prompt.contains("like \"설정 열게요\""))
        // Continuous 1 FPS real-time screen: never ask the model to refresh/check the screen first.
        assertTrue(prompt.contains("live 1 FPS screen stream"))
        assertTrue(prompt.contains("You can already see the current screen right now"))
        assertTrue(prompt.contains("NEVER stall or complain about refreshing the screen"))
        assertFalse("must not tell the model to call refresh_screen first", prompt.contains("call refresh_screen() first"))
        assertFalse(prompt.contains("call refresh_screen() as your first tool call"))
        assertFalse(prompt.contains("If you have no fresh tree/screenshot"))
    }
}
