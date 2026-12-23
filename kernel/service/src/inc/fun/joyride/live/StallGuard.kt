package inc.`fun`.joyride.live

import org.json.JSONObject
import java.util.Locale

/**
 * Shared action-first watchdog helpers used by ALL THREE engines
 * (paid WebRTC `gemini-live-1`, free WS `gemini-4-live`, OpenRouter `:free`).
 *
 * The model sometimes ends its turn with only a spoken promise ("지금 바로 할게요", "조금만 기다려 주세요",
 * "확인해 볼게요") and never emits a tool call. [isStallPhrase] detects that turn so every engine can
 * silently nudge the model once (`도구 호출 없이 말만 했습니다…`) with a fresh AX tree, and can show a
 * visible diagnostic badge on the overlay so the user sees whether a tool actually fired.
 *
 * Pure Kotlin/JSON only — fully unit-testable on the JVM.
 */
object StallGuard {
    /** Silent user-turn text sent to the model when a turn ended with 0 tool calls and a stall phrase. */
    const val NUDGE_TEXT: String =
        "도구 호출 없이 말만 했습니다. 화면은 실시간 1 FPS로 이미 보고 있습니다 — 화면 갱신·확인하겠다는 말 대신 지금 바로 필요한 도구를 호출해 실제로 실행하세요. (말로만 '할게요/기다려' 금지)"

    /** Action-promise / stalling phrases (Korean). */
    private val koreanStall = Regex(
        "(" +
            "할게요|할께요|할게여|할게|드릴게요|드릴께요|드릴게|드리겠|드립니다|" +
            "기다려|기달려|기다리세요|기달|잠시만|잠시요|잠깐만|잠깐요|" +
            "확인해\\s*볼|확인해볼|확인할게|확인해\\s*드릴|확인해보겠|확인\\s*중|" +
            "열게요|열어\\s*드릴|열어드릴|열어\\s*줄게|열어줄게|열어\\s*볼게|열어볼게|" +
            "눌러\\s*볼|눌러볼|눌러\\s*드릴|눌러드릴|눌러\\s*줄게|" +
            "해\\s*볼게|해볼게|해볼께|해\\s*드릴|해드릴|해보겠|하겠습니다|하겠어요|" +
            "시작할게|진행할게|처리할게|처리해\\s*드릴|켜\\s*드릴|켜드릴|켜볼게|켜\\s*줄게|" +
            "실행할게|실행해\\s*볼|찾아볼게|찾아\\s*볼게|가져올게|가져다\\s*드릴|" +
            "보여\\s*드릴|보여드릴|바로\\s*(할|열|누|해|실행|켜|보여|가)|갈게요|볼게요|" +
            "화면\\s*갱신|화면을\\s*갱신|새로고침|화면\\s*다시|화면을\\s*확인|화면이\\s*안\\s*보|안\\s*보이네|보이지\\s*않" +
            ")",
        RegexOption.IGNORE_CASE,
    )

    /** English stall phrases. */
    private val englishStall = Regex(
        "(one moment|just a (second|sec|moment)|hold on|give me a (sec|second|moment)|" +
            "let me (open|check|see|look|try|do)|i'?ll (open|check|do|try|take|launch|start|handle)|" +
            "i will (open|check|do|try|launch|start|handle)|right away|working on it|" +
            "refreshing the screen|refresh the screen|refresh screen|let me refresh|i'?ll refresh|" +
            "can'?t see the screen|cannot see the screen|screen (isn'?t|is not) visible|screen is not showing)",
        RegexOption.IGNORE_CASE,
    )

    /** A completed-action confirmation must never be treated as a stall. */
    private val doneRegex = Regex(
        "(열었어요|열었습니다|열었어|했어요|했습니다|눌렀어요|눌렀습니다|완료|켰어요|켰습니다|" +
            "보냈어요|보냈습니다|검색했어요|실행했어요|켜졌|열려\\s*있|돼\\s*있어요|되고\\s*있)",
        RegexOption.IGNORE_CASE,
    )

    /**
     * Pure greeting / help-offer turns ("안녕하세요. 무엇을 도와드릴까요?") must never trigger the stall
     * watchdog — otherwise the silent nudge re-prompts the model and causes a greeting loop.
     */
    private const val HELP_OFFER =
        "(?:(?:무엇을|무얼|뭘|뭐)\\s*)?도와\\s*드릴(?:까요|게요|까)?|도움이\\s*필요하(?:신가요|세요)|말씀해\\s*주세요"
    private val pureGreeting = Regex(
        "^\\s*(?:(?:안녕하세요|안녕하십니까|안녕|반가워요|반갑습니다|반갑네요|어서\\s*오세요|hello|hi|hey)" +
            "\\s*[,!~.]*\\s*(?:$HELP_OFFER)?|$HELP_OFFER)\\s*[?!~.]*\\s*$",
        RegexOption.IGNORE_CASE,
    )

    fun isStallPhrase(text: String?): Boolean {
        val clean = text?.trim().orEmpty()
        if (clean.length < 2) return false
        if (pureGreeting.matches(clean)) return false
        if (doneRegex.containsMatchIn(clean)) return false
        return koreanStall.containsMatchIn(clean) || englishStall.containsMatchIn(clean)
    }

    /** True when a turn ended with a stall phrase, zero tool calls ran, and we have not nudged this turn yet. */
    fun shouldNudge(modelText: String?, toolCallsInTurn: Int, alreadyNudged: Boolean): Boolean =
        !alreadyNudged && toolCallsInTurn == 0 && isStallPhrase(modelText)

    /** Concise visible diagnostic badge for a tool call, e.g. `▶ open_app("youtube")` or `▶ tap_element(#3)`. */
    fun toolBadge(name: String, args: JSONObject): String {
        val arg = summarizeArgs(name, args)
        return "▶ $name" + if (arg.isEmpty()) "" else "($arg)"
    }

    /** Per-step batch badge (logcat only), e.g. `▶ [2/5] draw_strokes`. */
    fun batchStepBadge(index: Int, total: Int, name: String, args: JSONObject): String {
        val arg = summarizeArgs(name, args)
        return "▶ [$index/$total] $name" + if (arg.isEmpty()) "" else "($arg)"
    }

    /** Visible error badge shown when a tool actually ran but failed / was blocked. */
    fun errorBadge(message: String?): String {
        val clean = message?.replace(Regex("\\s+"), " ")?.trim().orEmpty().ifEmpty { "실행 실패" }
        return "⚠ 도구 오류: " + (if (clean.length > 64) clean.take(63) + "…" else clean)
    }

    /** Visible badge shown when the model spoke a promise with zero tool calls (before the silent nudge). */
    fun noToolBadge(modelText: String?): String {
        val clean = modelText?.replace(Regex("\\s+"), " ")?.trim().orEmpty()
        val short = if (clean.length > 28) clean.take(27) + "…" else clean
        return "⚠ 도구 호출 없음" + if (short.isEmpty()) "" else " · \"$short\""
    }

    /** Silent nudge text with the current compact AX tree appended so the model can tap_element right away. */
    fun nudgeWithScreen(axText: String?): String =
        NUDGE_TEXT + if (axText.isNullOrBlank()) "" else "\n\n[현재 화면 UI 트리 — 이 #id로 tap_element 하세요]\n" + axText

    private fun quote(value: String, max: Int = 28): String {
        val clean = value.replace(Regex("\\s+"), " ").trim()
        if (clean.isEmpty()) return ""
        val short = if (clean.length > max) clean.take(max - 1) + "…" else clean
        return "\"" + short.replace("\"", "'") + "\""
    }

    private fun num(value: Double): String =
        if (value == Math.floor(value) && !value.isInfinite()) value.toInt().toString()
        else String.format(Locale.US, "%.1f", value)

    private fun summarizeArgs(name: String, args: JSONObject): String = when (name) {
        GeminiLiveTools.TAP_ELEMENT -> {
            val id = GeminiLiveTools.intArg(args, "id", -1, -1, Int.MAX_VALUE)
            if (id >= 0) "#$id" else ""
        }
        GeminiLiveTools.TAP_XY, GeminiLiveTools.POINT_AT -> {
            val x = GeminiLiveTools.coord(args, "x")
            val y = GeminiLiveTools.coord(args, "y")
            if (x.isNaN() || y.isNaN()) "" else "x=${num(x)}, y=${num(y)}"
        }
        GeminiLiveTools.LONG_PRESS -> {
            val x = GeminiLiveTools.coord(args, "x")
            val y = GeminiLiveTools.coord(args, "y")
            if (x.isNaN() || y.isNaN()) "" else "x=${num(x)}, y=${num(y)}"
        }
        GeminiLiveTools.SCROLL -> args.optString("direction", "").trim().lowercase(Locale.ROOT)
        GeminiLiveTools.PRESS_GLOBAL -> args.optString("action", "").trim().lowercase(Locale.ROOT)
        GeminiLiveTools.OPEN_APP -> quote(args.optString("package_or_name", ""))
        GeminiLiveTools.TYPE_TEXT -> quote(args.optString("text", ""), 22)
        GeminiLiveTools.SWIPE -> {
            val x1 = GeminiLiveTools.coord(args, "x1")
            val y1 = GeminiLiveTools.coord(args, "y1")
            val x2 = GeminiLiveTools.coord(args, "x2")
            val y2 = GeminiLiveTools.coord(args, "y2")
            if (x1.isNaN() || y1.isNaN() || x2.isNaN() || y2.isNaN()) ""
            else "${num(x1)},${num(y1)}→${num(x2)},${num(y2)}"
        }
        GeminiLiveTools.WAIT_MS -> GeminiLiveTools.intArg(args, "ms", 300, 0, 2000).toString() + "ms"
        GeminiLiveTools.DRAW_INK -> args.optString("text", "").trim().let { if (it.isEmpty()) "" else quote(it, 20) }
        GeminiLiveTools.DOUBLE_TAP -> {
            val x = GeminiLiveTools.coord(args, "x")
            val y = GeminiLiveTools.coord(args, "y")
            if (x.isNaN() || y.isNaN()) "" else "x=${num(x)}, y=${num(y)}"
        }
        GeminiLiveTools.DRAG -> {
            val x1 = GeminiLiveTools.coord(args, "x1")
            val y1 = GeminiLiveTools.coord(args, "y1")
            val x2 = GeminiLiveTools.coord(args, "x2")
            val y2 = GeminiLiveTools.coord(args, "y2")
            if (x1.isNaN() || y1.isNaN() || x2.isNaN() || y2.isNaN()) ""
            else "${num(x1)},${num(y1)}→${num(x2)},${num(y2)}"
        }
        GeminiLiveTools.PINCH -> {
            val cx = GeminiLiveTools.coord(args, "cx")
            val cy = GeminiLiveTools.coord(args, "cy")
            if (cx.isNaN() || cy.isNaN()) "" else "x=${num(cx)}, y=${num(cy)}"
        }
        GeminiLiveTools.DRAW_STROKES -> args.optJSONArray("strokes")?.let { it.length().toString() + " strokes" }.orEmpty()
        GeminiLiveTools.EDITOR_ACTION -> args.optString("action", "").trim().lowercase(Locale.ROOT)
        GeminiLiveTools.PRESS_KEY -> quote(args.optString("key", ""), 20)
        GeminiLiveTools.BATCH -> args.optJSONArray("steps")?.let { it.length().toString() + " steps" }.orEmpty()
        else -> ""
    }
}
