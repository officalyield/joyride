package inc.`fun`.joyride.live

import java.security.MessageDigest
import java.util.Locale

/** One relevant accessibility node, already filtered to on-screen and interactive/labeled elements. */
data class AxNode(
    val id: Int,
    val role: String,
    val centerX: Int,
    val centerY: Int,
    val text: String = "",
    val description: String = "",
    val hint: String = "",
    val boundsLeft: Int = centerX,
    val boundsTop: Int = centerY,
    val boundsRight: Int = centerX,
    val boundsBottom: Int = centerY,
    val clickable: Boolean = false,
    val editable: Boolean = false,
    val scrollable: Boolean = false,
    val checkable: Boolean = false,
    val focused: Boolean = false,
    val password: Boolean = false,
    val enabled: Boolean = true,
    val viewId: String = "",
    val inputType: Int? = null,
    val packageName: String = "",
) {
    val label: String get() = text.ifBlank { description.ifBlank { hint } }
    val area: Long
        get() = (boundsRight - boundsLeft).toLong().coerceAtLeast(0L) *
            (boundsBottom - boundsTop).toLong().coerceAtLeast(0L)
    val actionable: Boolean get() = clickable || editable || scrollable || checkable

    fun contains(px: Int, py: Int): Boolean =
        px >= boundsLeft && px <= boundsRight && py >= boundsTop && py <= boundsBottom
}

data class AxSnapshot(
    val packageName: String,
    val screenWidth: Int,
    val screenHeight: Int,
    val nodes: List<AxNode>,
    val text: String,
    val fingerprint: String,
    val truncated: Boolean,
    val totalCandidates: Int,
    val capturedAtMs: Long,
) {
    fun node(id: Int): AxNode? = nodes.firstOrNull { it.id == id }

    /** Smallest labeled/actionable node under a screen point (for risk checks on raw coordinates). */
    fun nodeAt(px: Int, py: Int): AxNode? = nodes
        .asSequence()
        .filter { it.contains(px, py) && (it.actionable || it.label.isNotBlank()) }
        .minByOrNull { if (it.area <= 0L) Long.MAX_VALUE else it.area }

    val empty: Boolean get() = nodes.isEmpty()
}

/**
 * Compact, indexed accessibility tree:
 *
 *     screen: com.example.app (4 elements)
 *     #1 [Button] "Back" (45,52) [clickable]
 *     #2 [EditText] "Search" (500,120) [editable,focused]
 *     #3 [Button] "Send" (950,880) [clickable]
 *
 * Coordinates are normalized 0..1000 so they match tap_xy / swipe exactly.
 */
object CompactAxTree {
    const val MAX_NODES = 120
    const val MAX_CHARS = 5000
    const val MAX_LABEL = 72
    const val NO_CHANGE = "UI tree unchanged since the last message."

    private val whitespace = Regex("\\s+")

    fun roleName(className: String, editable: Boolean = false, checkable: Boolean = false, clickable: Boolean = false): String {
        val simple = className.substringAfterLast('.').trim()
        if (editable) return "EditText"
        return when (simple.lowercase(Locale.ROOT)) {
            "button", "materialbutton", "appcompatbutton", "imagebutton" -> if (simple.lowercase(Locale.ROOT) == "imagebutton") "ImageButton" else "Button"
            "checkbox", "materialcheckbox", "switch", "materialswitch", "switchcompat", "togglebutton", "compoundbutton" ->
                if (checkable) "CheckBox" else "Button"
            "radiobutton", "materialradiobutton" -> "RadioButton"
            "edittext", "appcompatedittext", "textinputedittext", "autocompletetextview",
            "multiautocompletetextview", "searchautocomplete" -> "EditText"
            "textview", "appcompattextview", "materialtextview" -> "Text"
            "imageview", "appcompatimageview" -> "Image"
            "recyclerview", "listview", "gridview", "abslistview" -> "List"
            "scrollview", "nestedscrollview", "horizontalscrollview" -> "Scroll"
            "viewpager", "viewpager2" -> "Pager"
            "spinner", "dropdownlist" -> "Spinner"
            "seekbar", "slider" -> "Slider"
            "tablayout", "tab" -> "Tab"
            "webview" -> "WebView"
            "progressbar", "loading" -> "Progress"
            "view", "viewgroup", "frameLayout".lowercase(Locale.ROOT), "linearlayout", "relativelayout", "constraintlayout" ->
                if (clickable) "Button" else "View"
            "" -> if (checkable) "CheckBox" else if (clickable) "Button" else "Node"
            else -> if (checkable) "CheckBox" else if (clickable) "Button" else simple.take(24)
        }
    }

    /** One-line, quote-safe label. */
    fun sanitize(raw: String, limit: Int = MAX_LABEL): String {
        if (raw.isEmpty()) return ""
        val cleaned = raw.replace('"', '\'').replace('\n', ' ').replace('\r', ' ').replace(whitespace, " ").trim()
        if (cleaned.length <= limit) return cleaned
        return cleaned.take((limit - 1).coerceAtLeast(1)).trimEnd() + "…"
    }

    fun formatNode(index: Int, node: AxNode, screenWidth: Int, screenHeight: Int): String {
        val center = CoordinateMapper.toNormalized(node.centerX, node.centerY, screenWidth, screenHeight)
        val text = sanitize(node.text)
        val desc = sanitize(node.description)
        val hint = sanitize(node.hint)
        val labels = ArrayList<String>(2)
        if (text.isNotEmpty()) labels.add("\"$text\"")
        if (desc.isNotEmpty() && desc != text) labels.add("\"$desc\"")
        if (labels.isEmpty() && hint.isNotEmpty()) labels.add("\"$hint\"")
        val labelPart = if (labels.isEmpty()) "" else " " + labels.joinToString(" / ")

        val flags = ArrayList<String>(6)
        if (node.clickable) flags.add("clickable")
        if (node.editable) flags.add("editable")
        if (node.scrollable) flags.add("scrollable")
        if (node.checkable) flags.add("checkable")
        if (node.focused) flags.add("focused")
        if (node.password) flags.add("password")
        if (!node.enabled) flags.add("disabled")
        val flagPart = if (flags.isEmpty()) "" else " [" + flags.joinToString(",") + "]"
        return "#$index [${node.role}]$labelPart (${center[0]},${center[1]})$flagPart"
    }

    private fun relevant(node: AxNode): Boolean =
        node.label.isNotBlank() || node.actionable || node.password

    private fun signatureOf(node: AxNode): String =
        node.role + "|" + node.text + "|" + node.description + "|" + node.hint + "|" +
            node.boundsLeft + "," + node.boundsTop + "," + node.boundsRight + "," + node.boundsBottom + "|" +
            node.clickable + node.editable + node.scrollable + node.checkable + node.password + node.enabled

    fun build(
        packageName: String,
        screenWidth: Int,
        screenHeight: Int,
        candidates: List<AxNode>,
        capturedAtMs: Long = 0L,
        maxNodes: Int = MAX_NODES,
        maxChars: Int = MAX_CHARS,
    ): AxSnapshot {
        val seen = HashSet<String>()
        val kept = ArrayList<AxNode>(minOf(candidates.size, maxNodes))
        var hitNodeCap = false
        for (raw in candidates) {
            if (!relevant(raw) || raw.role.isBlank()) continue
            val signature = signatureOf(raw)
            if (!seen.add(signature)) continue
            if (kept.size >= maxNodes) {
                hitNodeCap = true
                break
            }
            kept.add(raw.copy(id = kept.size + 1))
        }

        val pkg = packageName.ifBlank { "unknown" }
        val header = "screen: $pkg (${kept.size} elements${if (hitNodeCap) "+" else ""})"
        val lines = ArrayList<String>(kept.size + 2)
        lines.add(header)
        var chars = header.length
        var included = 0
        var truncated = hitNodeCap
        for (node in kept) {
            val line = formatNode(node.id, node, screenWidth, screenHeight)
            val extra = 1 + line.length
            // Keep room for a trailing "… (+N more)" marker.
            if (chars + extra > maxChars - 24) {
                truncated = true
                break
            }
            lines.add(line)
            chars += extra
            included++
        }
        if (included < kept.size) {
            lines.add("… (+${kept.size - included} more)")
        }
        val text = if (kept.isEmpty()) "$header\n(no labeled or interactive elements; use tap_xy with the screenshot)" else lines.joinToString("\n")
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        val fingerprint = digest.take(8).joinToString("") { "%02x".format(it) }
        return AxSnapshot(
            packageName = pkg,
            screenWidth = screenWidth,
            screenHeight = screenHeight,
            nodes = kept.take(included),
            text = text,
            fingerprint = fingerprint,
            truncated = truncated,
            totalCandidates = candidates.size,
            capturedAtMs = capturedAtMs,
        )
    }
}
