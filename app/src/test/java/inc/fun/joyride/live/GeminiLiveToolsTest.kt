package inc.`fun`.joyride.live

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GeminiLiveToolsTest {
    private val declarations = GeminiLiveTools.declarations()
    private fun tool(name: String) = declarations.first { it.getString("name") == name }

    @Test fun declaresAllThirteenToolsAsInteractionsFunctions() {
        assertEquals(13, declarations.size)
        assertEquals(
            listOf(
                "tap_element", "tap_xy", "long_press", "swipe", "scroll", "press_global", "open_app", "type_text",
                "point_at", "draw_ink", "clear_ink", "refresh_screen", "wait_ms",
            ),
            declarations.map { it.getString("name") },
        )
        for (tool in declarations) {
            assertEquals("function", tool.getString("type"))
            assertTrue(tool.getString("description").isNotBlank())
            assertFalse(tool.has("behavior"))
        }
    }

    @Test fun parameterSchemasUseLowercaseJsonSchemaTypesAndRequiredFields() {
        fun params(name: String) = tool(name).getJSONObject("parameters")
        fun type(tool: String, prop: String) = params(tool).getJSONObject("properties").getJSONObject(prop).getString("type")
        fun required(tool: String): List<String> {
            val arr = params(tool).optJSONArray("required") ?: return emptyList()
            return (0 until arr.length()).map { arr.getString(it) }
        }

        assertEquals("object", params("tap_element").getString("type"))
        assertEquals("integer", type("tap_element", "id"))
        assertEquals(listOf("id"), required("tap_element"))
        assertEquals("number", type("tap_xy", "x"))
        assertEquals(listOf("x", "y"), required("tap_xy"))
        assertEquals("integer", type("long_press", "duration_ms"))
        assertEquals(listOf("x1", "y1", "x2", "y2"), required("swipe"))
        assertEquals("integer", type("swipe", "duration_ms"))
        assertEquals(listOf("direction"), required("scroll"))
        assertEquals(listOf("up", "down", "left", "right"), params("scroll").getJSONObject("properties").getJSONObject("direction").getJSONArray("enum").let { e ->
            (0 until e.length()).map { e.getString(it) }
        })
        assertEquals(listOf("back", "home", "recents", "notifications"), params("press_global").getJSONObject("properties").getJSONObject("action").getJSONArray("enum").let { e ->
            (0 until e.length()).map { e.getString(it) }
        })
        assertEquals(listOf("package_or_name"), required("open_app"))
        assertEquals(listOf("text"), required("type_text"))
        assertEquals("integer", type("type_text", "element_id"))
        assertEquals("boolean", type("type_text", "submit"))
        assertEquals(listOf("x", "y"), required("point_at"))
        val path = params("draw_ink").getJSONObject("properties").getJSONObject("path")
        assertEquals("array", path.getString("type"))
        val item = path.getJSONObject("items")
        assertEquals("object", item.getString("type"))
        assertEquals("number", item.getJSONObject("properties").getJSONObject("x").getString("type"))
        assertEquals("number", item.getJSONObject("properties").getJSONObject("y").getString("type"))
        assertEquals(listOf("ms"), required("wait_ms"))
        // No-argument tools omit parameters entirely.
        assertFalse(tool("clear_ink").has("parameters"))
        assertFalse(tool("refresh_screen").has("parameters"))
    }

    @Test fun argumentHelpersClampAndDefaultHostileValues() {
        val args = JSONObject()
            .put("x", 5000.0).put("y", -20.0).put("duration_ms", "999999")
            .put("amount", "bogus").put("submit", "true").put("text", "a\nb")
        assertEquals(1000.0, GeminiLiveTools.coord(args, "x"), 0.0)
        assertEquals(0.0, GeminiLiveTools.coord(args, "y"), 0.0)
        assertEquals(2500, GeminiLiveTools.intArg(args, "duration_ms", 650, 300, 2500))
        assertEquals(650, GeminiLiveTools.intArg(args, "missing", 650, 300, 2500))
        assertEquals(3.0, GeminiLiveTools.doubleArg(args, "amount", 3.0, 1.0, 10.0), 0.0)
        assertEquals(10.0, GeminiLiveTools.doubleArg(JSONObject().put("amount", 99.0), "amount", 3.0, 1.0, 10.0), 0.0)
        assertTrue(GeminiLiveTools.boolArg(args, "submit"))
        assertFalse(GeminiLiveTools.boolArg(args, "absent"))
        assertEquals("a b", GeminiLiveTools.echo("a\nb", 60))
        assertEquals(5, GeminiLiveTools.echo("abcdefghij", 5).length)
        assertTrue(GeminiLiveTools.echo("abcdefghij", 5).endsWith("…"))
        assertTrue(GeminiLiveTools.coord(JSONObject(), "x").isNaN())
    }

    @Test fun visionProfilesAndModesHaveSafeDefaults() {
        assertEquals(VisionProfile.BALANCED, VisionProfile.from("balanced"))
        assertEquals(VisionProfile.BALANCED, VisionProfile.from(null))
        assertEquals(VisionMode.CONTINUOUS, VisionMode.DEFAULT)
        assertEquals(VisionMode.CONTINUOUS, VisionMode.from(null))
        assertEquals(VisionMode.CONTINUOUS, VisionMode.from("bogus"))
        assertEquals(VisionMode.CONTINUOUS, VisionMode.from("continuous"))
        assertEquals(VisionMode.ON_DEMAND, VisionMode.from("on_demand"))
        // One-time migration: old implicit ON_DEMAND default → CONTINUOUS 1 FPS, manual ON_DEMAND kept afterwards.
        assertEquals(VisionMode.CONTINUOUS, VisionMode.migratedDefault(null, false))
        assertEquals(VisionMode.CONTINUOUS, VisionMode.migratedDefault("ON_DEMAND", false))
        assertEquals(null, VisionMode.migratedDefault("bogus", false))
        assertEquals(null, VisionMode.migratedDefault("CONTINUOUS", false))
        assertEquals(null, VisionMode.migratedDefault("ON_DEMAND", true))
        assertEquals(null, VisionMode.migratedDefault(null, true))
        for (profile in VisionProfile.entries) {
            assertTrue(profile.maxSide in 640..1024)
            assertTrue(profile.jpegQuality in 50..85)
            assertTrue(profile.diffThreshold in 1..12)
        }
        assertNotNull(GeminiLiveTools.declarations().first())
    }
}
