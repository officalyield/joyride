package inc.`fun`.joyride.live

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenRouterFreePickerTest {
    private fun model(
        id: String,
        name: String = id,
        inputs: List<String> = listOf("text", "image"),
        prompt: String = "0",
        completion: String = "0",
        context: Int = 32_768,
        created: Long = 1_760_000_000L,
        params: List<String> = listOf("tools"),
    ): JSONObject = JSONObject()
        .put("id", id)
        .put("name", name)
        .put("context_length", context)
        .put("created", created)
        .put("architecture", JSONObject().put("input_modalities", JSONArray(inputs)).put("output_modalities", JSONArray(listOf("text"))))
        .put("pricing", JSONObject().put("prompt", prompt).put("completion", completion))
        .put("supported_parameters", JSONArray(params))

    private val modelsJson = JSONObject().put(
        "data",
        JSONArray(
            listOf(
                model("google/gemini-2.5-pro:free", "Google: Gemini 2.5 Pro (free)", listOf("text", "image", "audio"), context = 1_000_000, params = listOf("tools", "tool_choice"))
                    .put("pricing", JSONObject().put("prompt", "0.000000").put("completion", "0")),
                model("qwen/qwen2.5-vl-72b-instruct:free", "Qwen2.5 VL 72B Instruct (free)"),
                model("meta-llama/llama-3.2-11b-vision-instruct:free", "Llama 3.2 11B Vision (free)"),
                model("paid/vision-pro", "Paid Vision Pro", listOf("text", "image"), prompt = "0.001", completion = "0.002"),
                model("text-only:free", "Text only free", listOf("text")),
                model("zero-price-vision", "Zero Price Vision 27B", listOf("text", "image"), prompt = "0", completion = "0.0"),
                model("google/gemini-2.0-flash-exp:free", "Gemini 2.0 Flash (free)", listOf("text", "image"), context = 1_048_576),
            ),
        ),
    )

    @Test fun parsesModalitiesPricingToolsAndFreeFlag() {
        val models = OpenRouterFreePicker.parseModels(modelsJson)
        assertEquals(7, models.size)
        val gemini = models.first { it.id == "google/gemini-2.5-pro:free" }
        assertTrue(gemini.isFree)
        assertTrue(gemini.hasImage)
        assertTrue(gemini.hasAudio)
        assertTrue(gemini.isAudioVision)
        assertTrue(gemini.supportsTools)
        assertEquals(1_000_000, gemini.contextLength)

        val paid = models.first { it.id == "paid/vision-pro" }
        assertFalse(paid.isFree)
        assertTrue(paid.hasImage)
        // $0/$0 pricing without the :free suffix still counts as free.
        assertTrue(models.first { it.id == "zero-price-vision" }.isFree)
    }

    @Test fun legacyModalityStringIsSupported() {
        val legacy = JSONObject().put("id", "x/y:free").put("architecture", JSONObject().put("modality", "text+image+audio->text"))
            .put("pricing", JSONObject().put("prompt", "0").put("completion", "0"))
        val parsed = OpenRouterFreePicker.parseModel(legacy)!!
        assertEquals(listOf("text", "image", "audio"), parsed.inputModalities)
        assertTrue(parsed.hasImage && parsed.hasAudio)
        assertNull(OpenRouterFreePicker.parseModel(JSONObject().put("id", "")))
    }

    @Test fun rankKeepsOnlyFreeVisionModelsAndUsesBalancedCombinedScore() {
        val ranked = OpenRouterFreePicker.rank(OpenRouterFreePicker.parseModels(modelsJson))
        assertTrue(ranked.none { it.id == "paid/vision-pro" })
        assertTrue(ranked.none { it.id == "text-only:free" })
        assertEquals(5, ranked.size)
        // Tier 1 is the balanced speed+intelligence composite, then audio and live tie-breakers.
        for (m in ranked) {
            val audio = OpenRouterFreePicker.audioScore(m.inputModalities, m.outputModalities)
            val live = OpenRouterFreePicker.liveScore(m.id + " " + m.name)
            val combined = m.score / OpenRouterFreePicker.COMBINED_UNIT
            assertEquals(
                m.score,
                combined * OpenRouterFreePicker.COMBINED_UNIT + audio * OpenRouterFreePicker.AUDIO_UNIT + live * OpenRouterFreePicker.LIVE_UNIT,
            )
            assertTrue(m.isFree && m.hasImage)
        }
        val best = OpenRouterFreePicker.pickBest(OpenRouterFreePicker.parseModels(modelsJson))!!
        assertTrue(best.isFree && best.hasImage)
        // Ranked best first.
        for (i in 1 until ranked.size) assertTrue(ranked[i - 1].score >= ranked[i].score)
    }

    @Test fun tierOneBalancesSpeedAndIntelligenceFiftyFiftyThenAudioThenLive() {
        // Place-value tiers: one combined point outweighs audio + live combined.
        val audioMax = OpenRouterFreePicker.AUDIO_MAX * OpenRouterFreePicker.AUDIO_UNIT
        val liveMax = OpenRouterFreePicker.LIVE_MAX * OpenRouterFreePicker.LIVE_UNIT
        assertTrue(OpenRouterFreePicker.COMBINED_UNIT > audioMax + liveMax)
        assertTrue(OpenRouterFreePicker.AUDIO_UNIT > liveMax)
        assertEquals(198, OpenRouterFreePicker.COMBINED_MAX)
        assertEquals(198, OpenRouterFreePicker.combinedScore(99, 99))
        // Symmetric 50/50 balance: swapping speed and intelligence gives the same combined score.
        assertEquals(OpenRouterFreePicker.combinedScore(70, 50), OpenRouterFreePicker.combinedScore(50, 70))
        assertEquals(120, OpenRouterFreePicker.combinedScore(70, 50))

        // Balanced (fast AND smart) beats both a slow giant and a fast-but-dumb tiny model.
        val slowGiant = OpenRouterFreePicker.parseModel(
            model(
                "a/giant-vision-72b-reasoning-pro:free", "Giant Vision 72B Reasoning Pro",
                listOf("text", "image", "audio"), context = 128_000,
            ),
        )!!
        val fastDumb = OpenRouterFreePicker.parseModel(
            model("a/tiny-vision-3b:free", "Tiny Vision 3B", listOf("text", "image"), context = 8_000, created = 1_735_689_600L),
        )!!
        val balancedFlash = OpenRouterFreePicker.parseModel(
            model(
                "google/gemini-2.5-flash:free", "Google: Gemini 2.5 Flash (free)",
                listOf("text", "image"), context = 1_048_576, created = 1_760_000_000L,
            ),
        )!!
        assertTrue("balanced beats slow giant", balancedFlash.score > slowGiant.score)
        assertTrue("balanced beats fast-but-dumb tiny", balancedFlash.score > fastDumb.score)

        // "gemini" must never be mistaken for the "mini" speed token.
        val geminiName = "a/gemini-3-27b:free gemini 3 27b"
        val plainName = "a/plain-27b:free plain 27b"
        assertEquals(
            OpenRouterFreePicker.speedScore(plainName, plainName, 27.0),
            OpenRouterFreePicker.speedScore(geminiName, geminiName, 27.0),
        )

        // Same speed → smarter family wins (intelligence shares Tier 1 equally with speed).
        val smart = OpenRouterFreePicker.parseModel(model("a/gemini-3-27b:free", "Gemini 3 27B", context = 128_000))!!
        val plain = OpenRouterFreePicker.parseModel(model("a/plain-27b:free", "Plain 27B", context = 128_000))!!
        assertTrue(smart.score > plain.score)

        // Tier 2 audio: equal speed + intelligence → native audio input wins.
        val audio = OpenRouterFreePicker.parseModel(
            model("a/plain-27b-audio:free", "Plain 27B Audio", listOf("text", "image", "audio"), context = 128_000),
        )!!
        assertEquals(
            plain.score + OpenRouterFreePicker.audioScore(listOf("text", "image", "audio")) * OpenRouterFreePicker.AUDIO_UNIT,
            audio.score,
        )
        assertTrue(audio.score > plain.score)

        // Tier 3 live: equal speed + intelligence + audio → live/realtime hint wins.
        val live = OpenRouterFreePicker.parseModel(
            model("a/plain-27b-realtime:free", "Plain 27B Realtime", context = 128_000),
        )!!
        assertTrue(live.score > plain.score)
        assertEquals(
            plain.score + OpenRouterFreePicker.liveScore("a/plain-27b-realtime:free plain 27b realtime") * OpenRouterFreePicker.LIVE_UNIT,
            live.score,
        )
    }

    @Test fun offlineFallbackUsesCuratedListWhenLiveListIsEmpty() {
        val best = OpenRouterFreePicker.pickBest(emptyList())!!
        assertTrue(best.isFree && best.hasImage)
        val curated = OpenRouterFreePicker.rank(OpenRouterFreePicker.CURATED_FALLBACK)
        assertTrue(curated.isNotEmpty())
        assertTrue(curated.all { it.isFree && it.isVision })
        assertNotNull(OpenRouterFreePicker.pickBest(OpenRouterFreePicker.parseModelsJson("{not json")))
        assertNotNull(curated.firstOrNull { it.hasAudio })
    }

    @Test fun failoverCooldownMovesToNextRankedModelImmediately() {
        val ranked = OpenRouterFreePicker.rank(OpenRouterFreePicker.parseModels(modelsJson))
        val failover = OpenRouterFreePicker.Failover(ranked)
        val first = failover.activeModel(1_000L)
        assertEquals(ranked.first().id, first)
        assertFalse(failover.isCooling(first, 1_000L))

        // 429 cools the top model; next candidate is immediately active.
        assertTrue(failover.markFailure(first, 429, 1_000L))
        assertTrue(failover.isCooling(first, 1_001L))
        val candidates = failover.candidates(2_000L)
        assertEquals(ranked[1].id, candidates.first())
        assertEquals(first, candidates.last())
        assertEquals(ranked[1].id, failover.activeModel(2_000L))
        assertEquals(59_000L, failover.cooldownRemaining(first, 2_000L))

        // Another failure cascades to the third model.
        assertTrue(failover.markFailure(ranked[1].id, 503, 2_000L))
        assertEquals(ranked[2].id, failover.activeModel(2_000L))

        // Unknown/non-retryable status does not cool down.
        assertFalse(failover.markFailure(ranked[2].id, 400, 2_000L))
        assertFalse(failover.isCooling(ranked[2].id, 2_000L))

        // After the 60 s cooldown, the top model is back first.
        val after = 1_000L + 60_001L
        assertEquals(first, failover.activeModel(after))
        assertFalse(failover.isCooling(first, after))
        failover.markSuccess(first)
        assertEquals(0L, failover.cooldownRemaining(first, after))
    }

    @Test fun streamingAccumulatorBuildsContentAndToolCallFragments() {
        val acc = OpenRouterFreePicker.StreamAccumulator()
        acc.feedData("""{"choices":[{"delta":{"role":"assistant","content":"설정"},"finish_reason":null}]}""")
        acc.feedData("""{"choices":[{"delta":{"content":" 열게요"},"finish_reason":null}]}""")
        acc.feedData("""{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_9","type":"function","function":{"name":"tap_element","arguments":"{\"id\""}}]},"finish_reason":null}]}""")
        acc.feedData("""{"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":":7}"}}]},"finish_reason":"tool_calls"}]}""")
        acc.feedData("""{"choices":[{"delta":{"tool_calls":[{"index":1,"id":"call_10","type":"function","function":{"name":"wait_ms","arguments":"{\"ms\":300}"}}]}}]}""")
        assertFalse(acc.feedData("[DONE]"))
        val turn = acc.result()
        assertEquals("설정 열게요", turn.content)
        assertEquals("tool_calls", turn.finishReason)
        assertEquals(2, turn.toolCalls.size)
        assertEquals("call_9", turn.toolCalls[0].id)
        assertEquals("tap_element", turn.toolCalls[0].name)
        assertEquals(7, turn.toolCalls[0].arguments.getInt("id"))
        assertEquals("wait_ms", turn.toolCalls[1].name)
        assertEquals(300, turn.toolCalls[1].arguments.getInt("ms"))
    }

    @Test fun nonStreamingCompletionAndTextOnlyFallbackAreParsed() {
        val completion = JSONObject().put(
            "choices",
            JSONArray().put(
                JSONObject().put("finish_reason", "tool_calls").put(
                    "message",
                    JSONObject().put("role", "assistant").put("content", JSONObject.NULL)
                        .put(
                            "tool_calls",
                            JSONArray().put(
                                JSONObject().put("id", "c1").put("type", "function")
                                    .put("function", JSONObject().put("name", "open_app").put("arguments", "{\"package_or_name\":\"설정\"}")),
                            ),
                        ),
                ),
            ),
        )
        val turn = OpenRouterFreePicker.parseCompletion(completion)
        assertEquals("", turn.content)
        assertEquals("open_app", turn.toolCalls.single().name)
        assertEquals("설정", turn.toolCalls.single().arguments.getString("package_or_name"))

        val fenced = OpenRouterFreePicker.parseTextOnlyTurn(
            "```json\n{\"tool\":\"scroll\",\"arguments\":{\"direction\":\"down\"}}\n```",
        )
        assertEquals("scroll", fenced.toolCalls.single().name)
        assertEquals("down", fenced.toolCalls.single().arguments.getString("direction"))
        assertEquals("안녕하세요", OpenRouterFreePicker.parseTextOnlyTurn("{\"speak\":\"안녕하세요\"}").content)
        assertEquals("그냥 한 줄", OpenRouterFreePicker.parseTextOnlyTurn("그냥 한 줄").content)
        assertEquals(0, OpenRouterFreePicker.parseToolCallArguments("not json").length())
    }

    @Test fun textOnlyToolFallbackHandlesFencedNameAndToolCallTags() {
        // bare {"name":..., "arguments": <JSON string>} inside content
        val named = OpenRouterFreePicker.parseTextOnlyTurn(
            "{\"name\":\"tap_element\",\"arguments\":\"{\\\"id\\\":3}\"}",
        )
        assertEquals("tap_element", named.toolCalls.single().name)
        assertEquals(3, named.toolCalls.single().arguments.getInt("id"))
        assertEquals("", named.content)

        // <tool_call>...</tool_call> tag (Qwen-style) with args
        val tagged = OpenRouterFreePicker.parseTextOnlyTurn(
            "<tool_call>{\"tool\":\"open_app\",\"arguments\":{\"package_or_name\":\"youtube\"}}</tool_call>",
        )
        assertEquals("open_app", tagged.toolCalls.single().name)
        assertEquals("youtube", tagged.toolCalls.single().arguments.getString("package_or_name"))

        // multiple <tool_call> blocks
        val multi = OpenRouterFreePicker.parseTextOnlyTurn(
            "<tool_call>{\"name\":\"press_global\",\"arguments\":{\"action\":\"home\"}}</tool_call>\n" +
                "<tool_call>{\"name\":\"wait_ms\",\"arguments\":{\"ms\":200}}</tool_call>",
        )
        assertEquals(listOf("press_global", "wait_ms"), multi.toolCalls.map { it.name })

        // prose that merely mentions a stall phrase stays text (watchdog handles it)
        val prose = OpenRouterFreePicker.parseTextOnlyTurn("지금 바로 할게요")
        assertTrue(prose.toolCalls.isEmpty())
        assertEquals("지금 바로 할게요", prose.content)

        // fenced JSON with a surrounding sentence still yields the tool call
        val sentence = OpenRouterFreePicker.parseTextOnlyTurn(
            "열게요\n```json\n{\"tool\":\"open_app\",\"arguments\":{\"package_or_name\":\"설정\"}}\n```",
        )
        assertEquals("open_app", sentence.toolCalls.single().name)
        assertEquals("설정", sentence.toolCalls.single().arguments.getString("package_or_name"))
    }

    @Test fun streamingAccumulatorIgnoresNullContentAndReadsLegacyFunctionCall() {
        val acc = OpenRouterFreePicker.StreamAccumulator()
        acc.feedData("""{"choices":[{"delta":{"role":"assistant","content":null,"tool_calls":[{"index":0,"id":"c1","function":{"name":"refresh_screen","arguments":"{}"}}]}}]}""")
        val turn = acc.result()
        assertEquals("", turn.content)
        assertEquals("refresh_screen", turn.toolCalls.single().name)

        val legacy = OpenRouterFreePicker.StreamAccumulator()
        legacy.feedData("""{"choices":[{"delta":{"function_call":{"name":"open_app","arguments":"{\"package_or_name\":\"youtube\"}"}}}]}""")
        assertEquals("open_app", legacy.result().toolCalls.single().name)
    }

    @Test fun toolsAndChatRequestBodyAreOpenAiCompatible() {
        val tools = OpenRouterFreePicker.toolsToOpenAi(GeminiLiveTools.declarations())
        assertEquals(GeminiLiveTools.declarations().size, tools.length())
        val first = tools.getJSONObject(0)
        assertEquals("function", first.getString("type"))
        assertEquals("tap_element", first.getJSONObject("function").getString("name"))
        assertEquals("object", first.getJSONObject("function").getJSONObject("parameters").getString("type"))

        val messages = JSONArray().put(JSONObject().put("role", "user").put("content", "hi"))
        val body = OpenRouterFreePicker.chatRequestBody("google/gemini-2.5-pro:free", messages, tools, stream = true)
        assertEquals("google/gemini-2.5-pro:free", body.getString("model"))
        assertTrue(body.getBoolean("stream"))
        assertEquals("auto", body.getString("tool_choice"))
        assertFalse(body.getBoolean("parallel_tool_calls"))
        assertEquals(GeminiLiveTools.declarations().size, body.getJSONArray("tools").length())

        val textOnly = OpenRouterFreePicker.chatRequestBody("m:free", messages, null)
        assertFalse(textOnly.has("tools"))
        assertFalse(textOnly.has("tool_choice"))
    }
}
