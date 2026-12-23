package inc.`fun`.joyride

import android.graphics.Color
import android.inputmethodservice.InputMethodService
import android.os.SystemClock
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import inc.`fun`.joyride.live.KeyComboParser
import java.lang.ref.WeakReference
import java.util.Locale

/**
 * Built-in lightweight IME that lets Joy send real KeyEvents (Tab/Esc/arrows/Ctrl combos) to
 * code editors, Termux and other apps that only accept genuine IME input.
 *
 * It is optional: when the user keeps their usual keyboard, [JoyrideImeBridge.isConnected] is false
 * and `press_key` falls back to accessibility actions / the active IME's input connection.
 * The input view only shows a thin bar with a "다른 키보드" switcher so the user is never stuck.
 */
class JoyrideIme : InputMethodService() {
    override fun onCreate() {
        super.onCreate()
        JoyrideImeBridge.attach(this)
    }

    override fun onDestroy() {
        JoyrideImeBridge.detach(this)
        super.onDestroy()
    }

    override fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        JoyrideImeBridge.lastPackage = attribute?.packageName?.toString()
    }

    override fun onCreateInputView(): View {
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(6), dp(12), dp(6))
            setBackgroundColor(0xff111118.toInt())
        }
        val label = TextView(this).apply {
            text = "Joyride 키보드 · 도구 입력 전용"
            textSize = 13f
            setTextColor(0xffe6e6ea.toInt())
        }
        val switcher = Button(this).apply {
            text = "다른 키보드"
            textSize = 12f
            isAllCaps = false
            setTextColor(Color.WHITE)
            setOnClickListener {
                runCatching { getSystemService(InputMethodManager::class.java).showInputMethodPicker() }
            }
        }
        row.addView(label, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        row.addView(switcher, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        return row
    }
}

/**
 * Tiny singleton bridge between the Joyride accessibility service / tool executor (other threads)
 * and the active [JoyrideIme] connection.
 */
object JoyrideImeBridge {
    @Volatile private var ref: WeakReference<JoyrideIme>? = null
    @Volatile var lastPackage: String? = null

    fun attach(ime: JoyrideIme) {
        ref = WeakReference(ime)
    }

    fun detach(ime: JoyrideIme) {
        if (ref?.get() === ime) {
            ref = null
            lastPackage = null
        }
    }

    fun service(): JoyrideIme? = ref?.get()

    fun connection(): InputConnection? = runCatching { service()?.currentInputConnection }.getOrNull()

    /** True only while JoyrideIme is the active input method and has a live editor connection. */
    fun isConnected(): Boolean = connection() != null

    private fun metaFor(combo: KeyComboParser.KeyCombo): Int {
        var meta = 0
        if (combo.ctrl) meta = meta or KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
        if (combo.shift) meta = meta or KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON
        if (combo.alt) meta = meta or KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON
        return meta
    }

    fun sendKeyCombo(combo: KeyComboParser.KeyCombo): Boolean {
        val conn = connection() ?: return false
        val code = keyCodeFor(combo.key) ?: return false
        val meta = metaFor(combo)
        val now = SystemClock.uptimeMillis()
        val down = runCatching { conn.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0, meta)) }.getOrDefault(false)
        val up = runCatching { conn.sendKeyEvent(KeyEvent(now, now + 1, KeyEvent.ACTION_UP, code, 0, meta)) }.getOrDefault(false)
        return down || up
    }

    fun sendKey(keyName: String, ctrl: Boolean = false, shift: Boolean = false, alt: Boolean = false): Boolean =
        sendKeyCombo(KeyComboParser.KeyCombo(keyName.trim().lowercase(Locale.ROOT), ctrl, shift, alt))

    /** Commits arbitrary text (including multi-line code with indentation) through the IME. */
    fun commitText(text: String): Boolean =
        runCatching { connection()?.commitText(text, 1) == true }.getOrDefault(false)

    /** Performs an editor action such as IME_ACTION_ENTER / SEARCH / SEND / DONE / GO / NEXT. */
    fun performEditorAction(actionId: Int): Boolean =
        runCatching { connection()?.performEditorAction(actionId) == true }.getOrDefault(false)

    /** Maps a parsed canonical key name (or single ASCII char) to an Android KeyEvent key code. */
    fun keyCodeFor(key: String): Int? {
        val k = key.trim().lowercase(Locale.ROOT)
        when (k) {
            "enter" -> return KeyEvent.KEYCODE_ENTER
            "tab" -> return KeyEvent.KEYCODE_TAB
            "escape" -> return KeyEvent.KEYCODE_ESCAPE
            "back" -> return KeyEvent.KEYCODE_BACK
            "backspace" -> return KeyEvent.KEYCODE_DEL
            "delete" -> return KeyEvent.KEYCODE_FORWARD_DEL
            "space" -> return KeyEvent.KEYCODE_SPACE
            "up" -> return KeyEvent.KEYCODE_DPAD_UP
            "down" -> return KeyEvent.KEYCODE_DPAD_DOWN
            "left" -> return KeyEvent.KEYCODE_DPAD_LEFT
            "right" -> return KeyEvent.KEYCODE_DPAD_RIGHT
            "home" -> return KeyEvent.KEYCODE_MOVE_HOME
            "end" -> return KeyEvent.KEYCODE_MOVE_END
            "page_up" -> return KeyEvent.KEYCODE_PAGE_UP
            "page_down" -> return KeyEvent.KEYCODE_PAGE_DOWN
        }
        if (k.length == 2 && k[0] == 'f' && k[1] in '1'..'9' || k.matches(Regex("f1[0-2]"))) {
            val n = k.substring(1).toIntOrNull() ?: return null
            if (n in 1..12) return KeyEvent.KEYCODE_F1 + (n - 1)
        }
        if (k.length == 1) {
            val c = k[0]
            if (c in 'a'..'z') return KeyEvent.KEYCODE_A + (c - 'a')
            if (c in '0'..'9') return KeyEvent.KEYCODE_0 + (c - '0')
            return when (c) {
                ' ' -> KeyEvent.KEYCODE_SPACE
                '/' -> KeyEvent.KEYCODE_SLASH
                '.' -> KeyEvent.KEYCODE_PERIOD
                ',' -> KeyEvent.KEYCODE_COMMA
                ';' -> KeyEvent.KEYCODE_SEMICOLON
                '\'' -> KeyEvent.KEYCODE_APOSTROPHE
                '[' -> KeyEvent.KEYCODE_LEFT_BRACKET
                ']' -> KeyEvent.KEYCODE_RIGHT_BRACKET
                '\\' -> KeyEvent.KEYCODE_BACKSLASH
                '-' -> KeyEvent.KEYCODE_MINUS
                '=' -> KeyEvent.KEYCODE_EQUALS
                '`' -> KeyEvent.KEYCODE_GRAVE
                else -> null
            }
        }
        return null
    }
}
