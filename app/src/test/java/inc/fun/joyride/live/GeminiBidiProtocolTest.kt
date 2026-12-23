package inc.`fun`.joyride.live

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class GeminiBidiProtocolTest {
    private fun setup() = GeminiLiveProtocol.buildBidiSetup(
        GeminiLiveProtocol.BidiSetupConfig(
            model = GeminiLiveProtocol.MODEL_FREE_4_LIVE,
            voiceName = "Fola",
            languageCode = "ko-KR",
            systemInstruction = "You are Joy.",
            toolDeclarations = GeminiLiveTools.declarations(),
        ),
    )

    @Test fun websocketUrlPointsAtOfficialBidiRouteWithKey() {
        val url = GeminiLiveProtocol.bidiWebSocketUrl(" AIza-test_key ")
        assertTrue(url.startsWith("wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key="))
        assertTrue(url.endsWith("key=AIza-test_key"))
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/models?pageSize=1000",
            GeminiLiveProtocol.modelsUrl(),
        )
    }

    @Test fun setupMessageMatchesVerifiedFreeTierShape() {
        val root = setup()
        val setup = root.getJSONObject("setup")
        assertEquals("models/gemini-4-live", setup.getString("model"))

        val generation = setup.getJSONObject("generationConfig")
        val modalities = generation.getJSONArray("responseModalities")
        assertEquals(1, modalities.length())
        assertEquals("AUDIO", modalities.getString(0))
        val speech = generation.getJSONObject("speechConfig")
        assertEquals("ko-KR", speech.getString("languageCode"))
        assertEquals(
            "Fola",
            speech.getJSONObject("voiceConfig").getJSONObject("prebuiltVoiceConfig").getString("voiceName"),
        )
        assertEquals("You are Joy.", setup.getJSONObject("systemInstruction").getJSONArray("parts").getJSONObject(0).getString("text"))
        assertFalse("Bidi setup has no snake_case thinking_level", generation.has("thinking_level"))
        assertFalse("Bidi setup does not send Live Interactions audio_config", generation.has("audio_config"))

        val declarations = setup.getJSONArray("tools").getJSONObject(0).getJSONArray("functionDeclarations")
        assertEquals(GeminiLiveTools.NAMES.size, declarations.length())
        for (i in 0 until declarations.length()) {
            val d = declarations.getJSONObject(i)
            assertEquals(GeminiLiveTools.NAMES[i], d.getString("name"))
            assertFalse("Bidi functionDeclarations have no type:function", d.has("type"))
            val params = d.optJSONObject("parameters")
            if (params != null) {
                assertEquals("OBJECT", params.getString("type"))
                val props = params.optJSONObject("properties")
                if (props != null) {
                    for (key in props.keys()) {
                        val prop = props.getJSONObject(key)
                        val type = prop.optString("type", "")
                        if (type.isNotEmpty()) assertEquals(type.uppercase(), type)
                        prop.optJSONObject("items")?.optString("type", "")?.takeIf { it.isNotEmpty() }?.let {
                            assertEquals(it.uppercase(), it)
                        }
                    }
                }
            }
        }
        // transcription enabled with empty config objects, as verified in the docs
        assertNotNull(setup.optJSONObject("inputAudioTranscription"))
        assertNotNull(setup.optJSONObject("outputAudioTranscription"))
    }

    @Test fun freeTierSetupWithoutToolsAndWithoutLanguageOmitsEmptyFields() {
        val body = GeminiLiveProtocol.buildBidiSetup(
            GeminiLiveProtocol.BidiSetupConfig(
                model = "models/gemini-4-live",
                languageCode = "",
                systemInstruction = "hi",
                toolDeclarations = emptyList(),
            ),
        ).getJSONObject("setup")
        assertEquals("models/gemini-4-live", body.getString("model"))
        assertFalse(body.has("tools"))
        assertFalse(body.getJSONObject("generationConfig").getJSONObject("speechConfig").has("languageCode"))
        assertEquals("Fola", body.getJSONObject("generationConfig").getJSONObject("speechConfig")
            .getJSONObject("voiceConfig").getJSONObject("prebuiltVoiceConfig").getString("voiceName"))
    }

    @Test fun realtimeInputBuildersUseAudioVideoAndAudioStreamEnd() {
        val pcm = byteArrayOf(1, 2, 3, 4)
        val audio = GeminiLiveProtocol.buildBidiRealtimeAudio(pcm).getJSONObject("realtimeInput").getJSONObject("audio")
        assertEquals("audio/pcm;rate=16000", audio.getString("mimeType"))
        assertArrayEquals(pcm, Base64.getDecoder().decode(audio.getString("data")))

        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())
        val video = GeminiLiveProtocol.buildBidiRealtimeVideo(jpeg).getJSONObject("realtimeInput").getJSONObject("video")
        assertEquals("image/jpeg", video.getString("mimeType"))
        assertEquals("/9j/", video.getString("data"))

        assertTrue(
            GeminiLiveProtocol.buildBidiAudioStreamEnd()
                .getJSONObject("realtimeInput").getBoolean("audioStreamEnd"),
        )

        val text = GeminiLiveProtocol.buildBidiClientContentText("설정 열어줘").getJSONObject("clientContent")
        assertTrue(text.getBoolean("turnComplete"))
        val turn = text.getJSONArray("turns").getJSONObject(0)
        assertEquals("user", turn.getString("role"))
        assertEquals("설정 열어줘", turn.getJSONArray("parts").getJSONObject(0).getString("text"))

        // realtimeInput.text carries the compact AX tree context into the live session
        val axText = GeminiLiveProtocol.buildBidiRealtimeText("#1 [Button] \"설정\" (500,300)").getJSONObject("realtimeInput")
        assertEquals("#1 [Button] \"설정\" (500,300)", axText.getString("text"))
    }

    @Test fun toolResponseMatchesFunctionCallIds() {
        val result = JSONObject().put("ok", true).put("result", "Tapped #3")
        val single = GeminiLiveProtocol.buildBidiToolResponse("call_1", "tap_element", result)
            .getJSONObject("toolResponse").getJSONArray("functionResponses")
        assertEquals(1, single.length())
        val r = single.getJSONObject(0)
        assertEquals("call_1", r.getString("id"))
        assertEquals("tap_element", r.getString("name"))
        assertTrue(r.getJSONObject("response").getBoolean("ok"))

        val multi = GeminiLiveProtocol.buildBidiToolResponses(
            listOf(
                GeminiLiveProtocol.BidiFunctionResponse("a", "tap_xy", JSONObject().put("ok", true)),
                GeminiLiveProtocol.BidiFunctionResponse("b", "wait_ms", JSONObject().put("ok", true)),
            ),
        ).getJSONObject("toolResponse").getJSONArray("functionResponses")
        assertEquals(2, multi.length())
        assertEquals("b", multi.getJSONObject(1).getString("id"))
    }

    @Test fun parsesSetupCompleteAndServerContentAudioAndTranscriptions() {
        val pcm = byteArrayOf(9, 8, 7, 6)
        val frame = JSONObject()
            .put("serverContent", JSONObject()
                .put("modelTurn", JSONObject().put("parts", org.json.JSONArray().put(
                    JSONObject().put("inlineData", JSONObject()
                        .put("mimeType", "audio/pcm;rate=24000")
                        .put("data", Base64.getEncoder().encodeToString(pcm))),
                )))
                .put("inputTranscription", JSONObject().put("text", "설정 열어줘"))
                .put("outputTranscription", JSONObject().put("text", "설정 열게요"))
                .put("interrupted", true)
                .put("turnComplete", true))
        val events = GeminiLiveProtocol.parseBidiServerMessage(frame.toString())
        val audio = events.filterIsInstance<GeminiLiveProtocol.BidiEvent.AudioOutput>().single()
        assertEquals("audio/pcm;rate=24000", audio.mimeType)
        assertArrayEquals(pcm, audio.pcm)
        assertEquals("설정 열어줘", events.filterIsInstance<GeminiLiveProtocol.BidiEvent.InputTranscription>().single().text)
        assertEquals("설정 열게요", events.filterIsInstance<GeminiLiveProtocol.BidiEvent.OutputTranscription>().single().text)
        assertTrue(events.contains(GeminiLiveProtocol.BidiEvent.Interrupted))
        assertTrue(events.contains(GeminiLiveProtocol.BidiEvent.TurnComplete))

        assertEquals(
            listOf(GeminiLiveProtocol.BidiEvent.SetupComplete),
            GeminiLiveProtocol.parseBidiServerMessage("""{"setupComplete":{}}"""),
        )
    }

    @Test fun parsesToolCallToolCallCancellationGoAwayAndError() {
        val toolCall = GeminiLiveProtocol.parseBidiServerMessage(
            """{"toolCall":{"functionCalls":[
                {"id":"c1","name":"tap_element","args":{"id":3}},
                {"id":"c2","name":"wait_ms","args":"{\"ms\":200}"},
                {"name":"refresh_screen"}
            ]}}""",
        ).single() as GeminiLiveProtocol.BidiEvent.ToolCall
        assertEquals(3, toolCall.calls.size)
        assertEquals("c1", toolCall.calls[0].id)
        assertEquals("tap_element", toolCall.calls[0].name)
        assertEquals(3, toolCall.calls[0].args.getInt("id"))
        assertEquals(200, toolCall.calls[1].args.getInt("ms"))
        assertEquals("refresh_screen", toolCall.calls[2].name)
        assertTrue(toolCall.calls[2].id.isNotBlank())

        // tolerate `arguments` instead of `args` (object or JSON string)
        val alt = GeminiLiveProtocol.parseBidiServerMessage(
            """{"toolCall":{"functionCalls":[{"id":"c9","name":"open_app","arguments":{"package_or_name":"youtube"}}]}}""",
        ).single() as GeminiLiveProtocol.BidiEvent.ToolCall
        assertEquals("youtube", alt.calls.single().args.getString("package_or_name"))

        val cancel = GeminiLiveProtocol.parseBidiServerMessage(
            """{"toolCallCancellation":{"ids":["c1","c2"]}}""",
        ).single() as GeminiLiveProtocol.BidiEvent.ToolCallCancellation
        assertEquals(listOf("c1", "c2"), cancel.ids)

        val goAway = GeminiLiveProtocol.parseBidiServerMessage("""{"goAway":{"timeLeft":"30s"}}""")
            .single() as GeminiLiveProtocol.BidiEvent.GoAway
        assertEquals("30s", goAway.timeLeft)

        val error = GeminiLiveProtocol.parseBidiServerMessage(
            """{"error":{"code":429,"message":"quota exceeded"}}""",
        ).single() as GeminiLiveProtocol.BidiEvent.ServerError
        assertEquals("429", error.code)
        assertEquals("quota exceeded", error.message)

        // unknown/ignored frames never throw
        assertTrue(GeminiLiveProtocol.parseBidiServerMessage("""{"usageMetadata":{"totalTokenCount":10}}""").isEmpty())
        assertTrue(GeminiLiveProtocol.parseBidiServerMessage("not json").isEmpty())
    }

    @Test fun modelsListParsingStripsModelsPrefix() {
        val raw = """{"models":[{"name":"models/gemini-4-live"},{"name":"models/gemini-live-1"},{"bad":true}]}"""
        assertEquals(listOf("gemini-4-live", "gemini-live-1"), GeminiLiveProtocol.modelNamesFromList(raw))
        assertTrue(GeminiLiveProtocol.modelNamesFromList("not json").isEmpty())
    }
}
