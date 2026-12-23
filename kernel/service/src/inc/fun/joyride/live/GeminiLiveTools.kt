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
    const val DOUBLE_TAP = "double_tap"
    const val LONG_PRESS = "long_press"
    const val DRAG = "drag"
    const val SWIPE = "swipe"
    const val PINCH = "pinch"
    const val SCROLL = "scroll"
    const val PRESS_GLOBAL = "press_global"
    const val PRESS_KEY = "press_key"
    const val OPEN_APP = "open_app"
    const val TYPE_TEXT = "type_text"
    const val EDITOR_ACTION = "editor_action"
    const val POINT_AT = "point_at"
    const val DRAW_INK = "draw_ink"
    const val DRAW_STROKES = "draw_strokes"
    const val CLEAR_INK = "clear_ink"
    const val REFRESH_SCREEN = "refresh_screen"
    const val WAIT_MS = "wait_ms"
    const val BATCH = "batch"

    val NAMES = listOf(
        TAP_ELEMENT, TAP_XY, DOUBLE_TAP, LONG_PRESS, DRAG, SWIPE, PINCH, SCROLL, PRESS_GLOBAL, PRESS_KEY,
        OPEN_APP, TYPE_TEXT, EDITOR_ACTION, POINT_AT, DRAW_INK, DRAW_STROKES, CLEAR_INK, REFRESH_SCREEN,
        WAIT_MS, BATCH,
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

        val pointPair = JSONObject().put("type", "array")
            .put("description", "[x, y] normalized 0..1000.")
            .put("items", prop("NUMBER", "Coordinate 0..1000.", minimum = 0.0, maximum = 1000.0))

        val strokeItem = JSONObject().put("type", "object").put(
            "properties",
            JSONObject()
                .put("points", prop("ARRAY", "Path [[x,y],...] normalized 0..1000, max 120 points.", items = pointPair))
                .put("duration_ms", prop("INTEGER", "Stroke time ms, 50..5000 (default by length).", minimum = 50.0, maximum = 5000.0))
                .put("hold_ms", prop("INTEGER", "Hold at start ms, 0..2000 (default 0).", minimum = 0.0, maximum = 2000.0)),
        ).put("required", JSONArray().put("points"))

        val batchItem = JSONObject().put("type", "object").put(
            "properties",
            JSONObject()
                .put("tool", prop("STRING", "Tool name (never batch)."))
                .put("args", JSONObject().put("type", "object").put("description", "Arguments object for that tool.")),
        ).put("required", JSONArray().put("tool").put("args"))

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
                DOUBLE_TAP,
                "Double-tap at normalized (x,y): select a word/object, activate, reset canvas view. Two clean taps interval_ms apart (default 100).",
                params(
                    JSONObject()
                        .put("x", prop("NUMBER", "Normalized x 0..1000.", minimum = 0.0, maximum = 1000.0))
                        .put("y", prop("NUMBER", "Normalized y 0..1000.", minimum = 0.0, maximum = 1000.0))
                        .put("interval_ms", prop("INTEGER", "Gap between taps ms, 40..300 (default 100).", minimum = 40.0, maximum = 300.0)),
                    listOf("x", "y"),
                ),
            ),
            declaration(
                LONG_PRESS,
                "Press and hold at normalized (x,y) for duration_ms (350..3000, default 600).",
                params(
                    JSONObject()
                        .put("x", prop("NUMBER", "Normalized x 0..1000.", minimum = 0.0, maximum = 1000.0))
                        .put("y", prop("NUMBER", "Normalized y 0..1000.", minimum = 0.0, maximum = 1000.0))
                        .put("duration_ms", prop("INTEGER", "Hold time ms, 350..3000 (default 600).", minimum = 350.0, maximum = 3000.0)),
                    listOf("x", "y"),
                ),
            ),
            declaration(
                DRAG,
                "Drag-and-drop from (x1,y1) to (x2,y2) in normalized 0..1000: press, hold hold_ms (grab icon/handle/gizmo), glide, release. Use for drag-and-drop, reorder lists, sliders, moving 3D objects.",
                params(
                    JSONObject()
                        .put("x1", prop("NUMBER", "Start x 0..1000.", minimum = 0.0, maximum = 1000.0))
                        .put("y1", prop("NUMBER", "Start y 0..1000.", minimum = 0.0, maximum = 1000.0))
                        .put("x2", prop("NUMBER", "End x 0..1000.", minimum = 0.0, maximum = 1000.0))
                        .put("y2", prop("NUMBER", "End y 0..1000.", minimum = 0.0, maximum = 1000.0))
                        .put("duration_ms", prop("INTEGER", "Drag time ms, 120..5000 (default 450).", minimum = 120.0, maximum = 5000.0))
                        .put("hold_ms", prop("INTEGER", "Hold before moving ms, 0..2000 (default 120).", minimum = 0.0, maximum = 2000.0)),
                    listOf("x1", "y1", "x2", "y2"),
                ),
            ),
            declaration(
                SWIPE,
                "Quick swipe a finger from (x1,y1) to (x2,y2) in normalized 0..1000 coordinates.",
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
                PINCH,
                "Two-finger pinch/zoom/rotate/pan around (cx,cy). Distances are normalized x-scale 0..500 (grow = zoom in, shrink = zoom out); rotate_deg -180..180 (+ = clockwise); optional pan_dx/pan_dy for two-finger pan. Use for drawing canvas zoom/rotate and 3D viewport orbit/zoom/pan.",
                params(
                    JSONObject()
                        .put("cx", prop("NUMBER", "Center x 0..1000.", minimum = 0.0, maximum = 1000.0))
                        .put("cy", prop("NUMBER", "Center y 0..1000.", minimum = 0.0, maximum = 1000.0))
                        .put("start_distance", prop("NUMBER", "Initial finger distance 0..500 (normalized x-scale).", minimum = 0.0, maximum = 500.0))
                        .put("end_distance", prop("NUMBER", "Final finger distance 0..500.", minimum = 0.0, maximum = 500.0))
                        .put("rotate_deg", prop("NUMBER", "Rotation degrees -180..180 (default 0, + clockwise).", minimum = -180.0, maximum = 180.0))
                        .put("pan_dx", prop("NUMBER", "Two-finger pan x offset in normalized 0..1000 units (default 0).", minimum = -1000.0, maximum = 1000.0))
                        .put("pan_dy", prop("NUMBER", "Two-finger pan y offset in normalized 0..1000 units (default 0).", minimum = -1000.0, maximum = 1000.0))
                        .put("duration_ms", prop("INTEGER", "Gesture time ms, 150..2000 (default 450).", minimum = 150.0, maximum = 2000.0)),
                    listOf("cx", "cy", "start_distance", "end_distance"),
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
                PRESS_KEY,
                "Press a hardware/software key or shortcut in the focused field: enter, tab, esc, back, backspace, delete, space, up/down/left/right, home, end, page_up, page_down, f1..f12, any single letter/digit/symbol, or combos like ctrl+c, ctrl+v, ctrl+z, ctrl+s, ctrl+shift+z. Uses Joyride 키보드 when active, else accessibility fallback.",
                params(
                    JSONObject()
                        .put("key", prop("STRING", "Key name or combo, e.g. 'enter', 'tab', 'esc', 'ctrl+c', 'arrow_down'."))
                        .put("repeat", prop("INTEGER", "Repeat count 1..20 (default 1).", minimum = 1.0, maximum = 20.0)),
                    listOf("key"),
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
                "Insert text into the focused field or #element_id after focusing it. mode: 'paste' (default; insert at cursor/replace selection), 'replace' (replace whole field), 'append' (add at end). Multi-line/long text auto-pastes cleanly via clipboard. press_enter/submit presses the keyboard action. Blocked for password, PIN, OTP and card-CVC fields; never try to type those.",
                params(
                    JSONObject()
                        .put("text", prop("STRING", "Text to insert."))
                        .put("element_id", prop("INTEGER", "Optional #id of an editable element from the UI tree."))
                        .put("mode", prop("STRING", "Insert mode.", enumValues = listOf("paste", "replace", "append")))
                        .put("submit", prop("BOOLEAN", "If true, press the editor action after typing."))
                        .put("press_enter", prop("BOOLEAN", "Alias of submit; presses Enter/keyboard action after typing.")),
                    listOf("text"),
                ),
            ),
            declaration(
                EDITOR_ACTION,
                "Edit/code action on the focused text field: select_all, copy, paste (with optional text), cut, undo, redo, enter, clear, move_cursor (start/end character indices). Returns honest success/error.",
                params(
                    JSONObject()
                        .put("action", prop("STRING", "Editor action.", enumValues = listOf("select_all", "copy", "paste", "cut", "undo", "redo", "enter", "clear", "move_cursor")))
                        .put("start", prop("INTEGER", "move_cursor start index (0-based).", minimum = 0.0))
                        .put("end", prop("INTEGER", "move_cursor end index (0-based, for selection).", minimum = 0.0))
                        .put("text", prop("STRING", "Optional text to paste (clipboard is set temporarily).")),
                    listOf("action"),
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
            declaration(
                DRAW_STROKES,
                "Draw 1..12 freehand strokes sequentially on the screen (drawing apps, notes, sculpting). Each stroke has points [[x,y],...] normalized 0..1000 (max 120), optional duration_ms and hold_ms. Quadratic bezier smoothing makes curves hand-drawn.",
                params(
                    JSONObject().put("strokes", prop("ARRAY", "Up to 12 strokes.", items = strokeItem)),
                    listOf("strokes"),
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
            declaration(
                BATCH,
                "Run 1..12 tool steps sequentially in one call (no nested batch; SafetyGate applies to every step; stops on first error). Returns per-step summaries + one fresh screen tree. Use for multi-step workflows to cut latency/round-trips.",
                params(
                    JSONObject().put("steps", prop("ARRAY", "Sequential steps {tool, args}.", items = batchItem)),
                    listOf("steps"),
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
