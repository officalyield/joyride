package inc.`fun`.joyride.live

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

data class ToolCallRequest(val id: String, val name: String, val args: JSONObject)

/**
 * Native Gemini Live function declarations and their argument contract.
 * Everything here is pure JSON so tests can lock the exact schema Gemini receives.
 */
object GeminiLiveTools {
    const val TAP_ELEMENT = "tap_element"
    const val TAP_XY = "tap_xy"
    const val LONG_PRESS = "long_press"
    const val SWIPE = "swipe"
    const val SCROLL = "scroll"
    const val PRESS_GLOBAL = "press_global"
    const val OPEN_APP = "open_app"
    const val TYPE_TEXT = "type_text"
    const val POINT_AT = "point_at"
    const val DRAW_INK = "draw_ink"
    const val CLEAR_INK = "clear_ink"
    const val REFRESH_SCREEN = "refresh_screen"
    const val WAIT_MS = "wait_ms"

    val NAMES = listOf(
        TAP_ELEMENT, TAP_XY, LONG_PRESS, SWIPE, SCROLL, PRESS_GLOBAL, OPEN_APP, TYPE_TEXT,
        POINT_AT, DRAW_INK, CLEAR_INK, REFRESH_SCREEN, WAIT_MS,
    )

    /**
     * Live Interactions tools use the flat schema:
     *   { "type": "function", "name", "description", "parameters": { "type": "object", ... } }
     * with lowercase JSON-schema type names. Function calls are asynchronous events (`function_call` ↔
     * `function_result`) on the "events" DataChannel; there is no behavior/scheduling field.
     */
    fun declarations(): List<JSONObject> = baseDeclarations()

    private fun prop(
        type: String,
        description: String,
        enumValues: List<String>? = null,
        minimum: Double? = null,
        maximum: Double? = null,
        items: JSONObject? = null,
    ): JSONObject {
        val o = JSONObject().put("type", type.lowercase(Locale.ROOT)).put("description", description)
        if (enumValues != null) o.put("enum", JSONArray(enumValues))
        if (minimum != null) o.put("minimum", minimum)
        if (maximum != null) o.put("maximum", maximum)
        if (items != null) o.put("items", items)
        return o
    }

    private fun params(properties: JSONObject, required: List<String> = emptyList()): JSONObject =
        JSONObject().put("type", "object").put("properties", properties).also {
            if (required.isNotEmpty()) it.put("required", JSONArray(required))
        }

    private fun declaration(name: String, description: String, parameters: JSONObject? = null): JSONObject =
        JSONObject().put("type", "function").put("name", name).put("description", description).also {
            if (parameters != null) it.put("parameters", parameters)
        }

    private fun baseDeclarations(): List<JSONObject> {
        val point = JSONObject().put("type", "object").put(
            "properties",
            JSONObject()
                .put("x", prop("NUMBER", "Normalized x, 0 (left) to 1000 (right).", minimum = 0.0, maximum = 1000.0))
                .put("y", prop("NUMBER", "Normalized y, 0 (top) to 1000 (bottom).", minimum = 0.0, maximum = 1000.0)),
        ).put("required", JSONArray().put("x").put("y"))

        return listOf(
            declaration(
                TAP_ELEMENT,
                "Tap the center of element #id from the latest UI tree. ALWAYS prefer this over tap_xy for anything listed in the tree.",
                params(
                    JSONObject().put("id", prop("INTEGER", "The #id number from the latest UI tree, e.g. 3 for #3.")),
                    listOf("id"),
                ),
            ),
            declaration(
                TAP_XY,
                "Tap at normalized screen coordinates 0..1000 (x: left→right, y: top→bottom). Use only for canvas, games, video or unlabeled content not present in the UI tree.",
                params(
                    JSONObject()
                        .put("x", prop("NUMBER", "Normalized x, 0 (left) to 1000 (right).", minimum = 0.0, maximum = 1000.0))
                        .put("y", prop("NUMBER", "Normalized y, 0 (top) to 1000 (bottom).", minimum = 0.0, maximum = 1000.0)),
                    listOf("x", "y"),
                ),
            ),
            declaration(
                LONG_PRESS,
                "Press and hold at normalized coordinates 0..1000 for duration_ms (default 650 ms).",
                params(
                    JSONObject()
                        .put("x", prop("NUMBER", "Normalized x 0..1000.", minimum = 0.0, maximum = 1000.0))
                        .put("y", prop("NUMBER", "Normalized y 0..1000.", minimum = 0.0, maximum = 1000.0))
                        .put("duration_ms", prop("INTEGER", "Hold time in milliseconds, 300..2500 (default 650).", minimum = 300.0, maximum = 2500.0)),
                    listOf("x", "y"),
                ),
            ),
            declaration(
                SWIPE,
                "Drag a finger from (x1,y1) to (x2,y2) in normalized 0..1000 coordinates.",
                params(
                    JSONObject()
                        .put("x1", prop("NUMBER", "Start x 0..1000.", minimum = 0.0, maximum = 1000.0))
                        .put("y1", prop("NUMBER", "Start y 0..1000.", minimum = 0.0, maximum = 1000.0))
                        .put("x2", prop("NUMBER", "End x 0..1000.", minimum = 0.0, maximum = 1000.0))
                        .put("y2", prop("NUMBER", "End y 0..1000.", minimum = 0.0, maximum = 1000.0))
                        .put("duration_ms", prop("INTEGER", "Swipe time in ms, 50..1500 (default 240).", minimum = 50.0, maximum = 1500.0)),
                    listOf("x1", "y1", "x2", "y2"),
                ),
            ),
            declaration(
                SCROLL,
                "Scroll the screen content. direction = where you want to reveal more content: down = next/lower content (finger swipes up), up = previous/upper content, right/left = horizontal. amount 1..10 (default 3) controls distance.",
                params(
                    JSONObject()
                        .put("direction", prop("STRING", "Scroll direction.", enumValues = listOf("up", "down", "left", "right")))
                        .put("amount", prop("NUMBER", "Distance in finger swipes, 1..10 (default 3).", minimum = 1.0, maximum = 10.0)),
                    listOf("direction"),
                ),
            ),
            declaration(
                PRESS_GLOBAL,
                "Press a system navigation button: back, home, recents (recent apps) or notifications (open the notification shade).",
                params(
                    JSONObject().put("action", prop("STRING", "System action.", enumValues = listOf("back", "home", "recents", "notifications"))),
                    listOf("action"),
                ),
            ),
            declaration(
                OPEN_APP,
                "Launch an installed app by package name (e.g. com.android.settings) or by its app label (e.g. '설정', 'Chrome', '카카오톡').",
                params(
                    JSONObject().put("package_or_name", prop("STRING", "Package name or app label to search for.")),
                    listOf("package_or_name"),
                ),
            ),
            declaration(
                TYPE_TEXT,
                "Type text into the currently focused text field, or into #element_id after focusing it. submit=true presses the keyboard action (search/send/go/enter). Blocked automatically for password, PIN, OTP and card-CVC fields; never try to type those.",
                params(
                    JSONObject()
                        .put("text", prop("STRING", "Text to insert."))
                        .put("element_id", prop("INTEGER", "Optional #id of an editable element from the UI tree."))
                        .put("submit", prop("BOOLEAN", "If true, press the editor action after typing.")),
                    listOf("text"),
                ),
            ),
            declaration(
                POINT_AT,
                "Move the on-screen cursor to normalized (x,y) and optionally show a short label near the top of the screen to guide the user. Does not tap anything.",
                params(
                    JSONObject()
                        .put("x", prop("NUMBER", "Normalized x 0..1000.", minimum = 0.0, maximum = 1000.0))
                        .put("y", prop("NUMBER", "Normalized y 0..1000.", minimum = 0.0, maximum = 1000.0))
                        .put("label", prop("STRING", "Optional short caption (max 120 chars).")),
                    listOf("x", "y"),
                ),
            ),
            declaration(
                DRAW_INK,
                "Draw a pen stroke through normalized points (2..64 points) on the screen, or show a text caption bubble at a point when 'text' is given (provide 1 point in path). Use clear_ink to erase.",
                params(
                    JSONObject()
                        .put("path", prop("ARRAY", "Points of the stroke in normalized 0..1000; 2..64 points, or 1 point with text.", items = point))
                        .put("text", prop("STRING", "Optional caption text shown at the first point instead of a stroke."))
                        .put("color", prop("STRING", "Optional color name: blue, red, orange, yellow, green, cyan, purple, pink, white, black."))
                        .put("size", prop("NUMBER", "Optional stroke/caption weight, 1..16 (default 6).", minimum = 1.0, maximum = 16.0)),
                ),
            ),
            declaration(CLEAR_INK, "Remove all drawings and caption bubbles you added to the screen."),
            declaration(
                REFRESH_SCREEN,
                "Force an immediate fresh screenshot and UI tree. Call when the screen looks stale or you have not received a new tree yet.",
            ),
            declaration(
                WAIT_MS,
                "Wait for the screen to settle (loading, animation, transition). Returns early once the UI stops changing. Maximum 2000 ms.",
                params(
                    JSONObject().put("ms", prop("INTEGER", "Milliseconds to wait, 0..2000.", minimum = 0.0, maximum = 2000.0)),
                    listOf("ms"),
                ),
            ),
        )
    }

    // ---- Argument helpers (pure, clamp hostile or sloppy model values) -----------------

    fun coord(args: JSONObject, key: String): Double = args.optDouble(key, Double.NaN).let {
        if (it.isFinite()) it.coerceIn(0.0, 1000.0) else Double.NaN
    }

    fun intArg(args: JSONObject, key: String, default: Int, min: Int, max: Int): Int {
        val raw = args.opt(key)
        val value = when (raw) {
            is Number -> raw.toDouble().toInt()
            is String -> raw.trim().toDoubleOrNull()?.toInt()
            else -> null
        } ?: default
        return value.coerceIn(min, max)
    }

    fun doubleArg(args: JSONObject, key: String, default: Double, min: Double, max: Double): Double {
        val raw = args.opt(key)
        val value = when (raw) {
            is Number -> raw.toDouble()
            is String -> raw.trim().toDoubleOrNull()
            else -> null
        } ?: default
        if (!value.isFinite()) return default
        return value.coerceIn(min, max)
    }

    fun boolArg(args: JSONObject, key: String): Boolean {
        val raw = args.opt(key) ?: return false
        return when (raw) {
            is Boolean -> raw
            is String -> raw.equals("true", true) || raw == "1"
            is Number -> raw.toInt() != 0
            else -> false
        }
    }

    fun echo(text: String, max: Int = 60): String {
        val clean = text.replace('\n', ' ').replace('\r', ' ').trim()
        return if (clean.length <= max) clean else clean.take(max - 1) + "…"
    }
}
