package inc.`fun`.joyride.live

import java.util.Locale

/**
 * Pure parser for `press_key` key strings such as "ctrl+shift+z", "tab", "esc", "ctrl+s", "arrow_left".
 * No Android classes are referenced so it is unit-testable on the JVM.
 */
object KeyComboParser {
    data class KeyCombo(
        val key: String,
        val ctrl: Boolean = false,
        val shift: Boolean = false,
        val alt: Boolean = false,
    ) {
        /** Canonical text form, e.g. "ctrl+shift+z". */
        fun label(): String = buildString {
            if (ctrl) append("ctrl+")
            if (shift) append("shift+")
            if (alt) append("alt+")
            append(key)
        }
    }

    /** Canonical key names accepted besides single printable ASCII characters. */
    private val canonical = setOf(
        "enter", "tab", "escape", "back", "backspace", "delete", "space",
        "up", "down", "left", "right", "home", "end", "page_up", "page_down",
        "f1", "f2", "f3", "f4", "f5", "f6", "f7", "f8", "f9", "f10", "f11", "f12",
    )

    private val aliases: Map<String, String> = mapOf(
        "return" to "enter",
        "esc" to "escape",
        "del" to "delete",
        "spacebar" to "space",
        "arrow_up" to "up", "up_arrow" to "up", "arrowup" to "up",
        "arrow_down" to "down", "down_arrow" to "down", "arrowdown" to "down",
        "arrow_left" to "left", "left_arrow" to "left", "arrowleft" to "left",
        "arrow_right" to "right", "right_arrow" to "right", "arrowright" to "right",
        "pgup" to "page_up", "pageup" to "page_up",
        "pgdn" to "page_down", "pagedown" to "page_down",
        "control" to "ctrl",
    )

    private fun normalizeToken(token: String): String =
        aliases[token.trim().lowercase(Locale.ROOT)] ?: token.trim().lowercase(Locale.ROOT)

    private fun isSingleKey(token: String): Boolean {
        if (token.length != 1) return false
        val c = token[0]
        return c.code in 33..126
    }

    /** Parses "Ctrl + Shift + Z" / "ctrl+shift+z" / "tab"; returns null for invalid input. */
    fun parse(input: String?): KeyCombo? {
        val raw = input?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val parts = raw.split('+').map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.isEmpty()) return null
        var ctrl = false
        var shift = false
        var alt = false
        var key: String? = null
        for (part in parts) {
            val token = part.lowercase(Locale.ROOT)
            when (token) {
                "ctrl", "control" -> ctrl = true
                "shift" -> shift = true
                "alt", "option", "opt" -> alt = true
                else -> {
                    if (key != null) return null // two non-modifier keys
                    key = normalizeToken(token)
                }
            }
        }
        val k = key ?: return null
        val valid = k in canonical || isSingleKey(k)
        if (!valid) return null
        return KeyCombo(k, ctrl, shift, alt)
    }
}
