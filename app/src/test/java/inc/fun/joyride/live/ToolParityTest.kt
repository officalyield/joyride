package inc.`fun`.joyride.live

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** All 3 engines (WebRTC Interactions, Bidi WS free tier, OpenRouter :free) must share every v7 tool. */
class ToolParityTest {
    private val declarations = GeminiLiveTools.declarations()
    private val v7Tools = listOf(
        "drag", "draw_strokes", "pinch", "double_tap", "editor_action", "batch", "press_key",
    )

    @Test fun webRtcInteractionsBodyCarriesEveryV7Tool() {
        val body = GeminiLiveProtocol.buildCreateInteraction(
            GeminiLiveProtocol.LiveSetupConfig(systemInstruction = "You are Joy.", toolDeclarations = declarations),
        )
        val tools = body.getJSONArray("tools")
        assertEquals(declarations.size, tools.length())
        val names = (0 until tools.length()).map { tools.getJSONObject(it).getString("name") }
        for (name in v7Tools) assertTrue("missing $name", name in names)
        assertEquals(GeminiLiveTools.NAMES, names)
    }

    @Test fun bidiSetupConvertsNestedV7SchemasToUppercaseTypes() {
        val setup = GeminiLiveProtocol.buildBidiSetup(
            GeminiLiveProtocol.BidiSetupConfig(systemInstruction = "You are Joy.", toolDeclarations = declarations),
        )
        val fns = setup.getJSONObject("setup").getJSONArray("tools").getJSONObject(0).getJSONArray("functionDeclarations")
        assertEquals(declarations.size, fns.length())
        val byName = (0 until fns.length()).associate { fns.getJSONObject(it).getString("name") to fns.getJSONObject(it) }
        for (name in v7Tools) assertTrue("missing $name in Bidi setup", byName.containsKey(name))
        assertEquals(declarations.map { it.getString("name") }, (0 until fns.length()).map { fns.getJSONObject(it).getString("name") })

        val draw = byName["draw_strokes"]!!.getJSONObject("parameters")
        assertEquals("OBJECT", draw.getString("type"))
        val strokes = draw.getJSONObject("properties").getJSONObject("strokes")
        assertEquals("ARRAY", strokes.getString("type"))
        assertEquals("OBJECT", strokes.getJSONObject("items").getString("type"))
        val points = strokes.getJSONObject("items").getJSONObject("properties").getJSONObject("points")
        assertEquals("ARRAY", points.getString("type"))
        assertEquals("ARRAY", points.getJSONObject("items").getString("type"))
        assertEquals("NUMBER", points.getJSONObject("items").getJSONObject("items").getString("type"))

        val batch = byName["batch"]!!.getJSONObject("parameters")
        val steps = batch.getJSONObject("properties").getJSONObject("steps")
        assertEquals("ARRAY", steps.getString("type"))
        assertEquals("OBJECT", steps.getJSONObject("items").getString("type"))
        val argsSchema = steps.getJSONObject("items").getJSONObject("properties").getJSONObject("args")
        assertEquals("OBJECT", argsSchema.getString("type"))

        val pressKey = byName["press_key"]!!.getJSONObject("parameters")
        assertEquals("STRING", pressKey.getJSONObject("properties").getJSONObject("key").getString("type"))
        assertEquals("INTEGER", pressKey.getJSONObject("properties").getJSONObject("repeat").getString("type"))

        // No lowercase schema types may leak into the Bidi payload.
        assertTrue(!setup.toString().contains("\"type\":\"object\""))
        assertTrue(!setup.toString().contains("\"type\":\"string\""))
        assertTrue(!setup.toString().contains("\"type\":\"number\""))
    }

    @Test fun openRouterToolsCarryEveryV7ToolAndValidParameters() {
        val tools = OpenRouterFreePicker.toolsToOpenAi(declarations)
        assertEquals(declarations.size, tools.length())
        val names = (0 until tools.length()).map { tools.getJSONObject(it).getJSONObject("function").getString("name") }
        for (name in v7Tools) assertTrue("missing $name in OpenRouter tools", name in names)
        for (i in 0 until tools.length()) {
            val fn = tools.getJSONObject(i).getJSONObject("function")
            assertTrue(fn.getString("description").isNotBlank())
            fn.optJSONObject("parameters")?.let { p ->
                assertEquals("object", p.getString("type"))
                assertNotNull(p.getJSONObject("properties"))
            }
        }
        // Tool declarations stay compact (token budget guard).
        val schemaChars = declarations.sumOf { it.toString().length }
        assertTrue("schema too large: $schemaChars", schemaChars < 18_000)
    }

    @Test fun systemPromptCoversV7RoutingCompactly() {
        val prompt = GeminiLiveSystemPrompt.DEFAULT
        for (token in listOf("drag", "hold_ms", "draw_strokes", "pinch", "double_tap", "type_text", "mode:\"paste\"", "press_enter", "editor_action", "batch", "press_key", "12")) {
            assertTrue("prompt missing $token", prompt.contains(token))
        }
        assertTrue("prompt must stay lean (was ~7000 chars)", prompt.length < 5200)
        assertTrue(prompt.contains("NEVER end a turn with only a promise"))
        assertTrue(prompt.contains("live 1 FPS screen stream"))
        assertTrue(prompt.contains("조금만 기다려 주세요"))
        assertTrue(prompt.contains("지금 바로 할게요"))
        assertTrue(prompt.contains("ACTION FIRST"))
        assertTrue(prompt.contains("open_app(package_or_name=\"youtube\")"))
    }
}
