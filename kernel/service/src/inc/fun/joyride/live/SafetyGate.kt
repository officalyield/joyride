package inc.`fun`.joyride.live

import java.util.Locale

enum class RiskAction { ALLOW, REQUIRE_CONFIRM, BLOCK }

data class GateDecision(
    val action: RiskAction,
    val reason: String = "",
    val confirmLabel: String? = null,
)

/**
 * On-device safety layer that Gemini cannot talk its way around:
 *  - Never type into password, PIN, OTP, CVC or card-number fields.
 *  - Require one physical tap on a system confirmation overlay before clearly risky actions
 *    (pay, transfer, delete, uninstall, reset, sign out) even if the model asks for them.
 */
object SafetyGate {
    private val koreanSensitive = listOf(
        "비밀번호", "비밀 번호", "인증번호", "인증 번호", "암호", "보안코드", "보안 코드", "카드번호", "카드 번호", "주민등록",
    )
    private val asciiSensitive = Regex(
        "\\b(password|passwd|passcode|otp|one-time|one time|cvc|cvv|card number|cardnumber|pin code|pin|security code)\\b",
        RegexOption.IGNORE_CASE,
    )

    private val koreanRisky = listOf(
        "결제", "구매", "주문하기", "주문 완료", "송금", "이체", "삭제", "제거", "초기화", "로그아웃", "탈퇴", "전체 삭제",
    )
    private val asciiRisky = Regex(
        "\\b(pay|payment|purchase|buy now|buy|place order|checkout|transfer|send money|delete|erase|uninstall|remove|reset|factory reset|clear all|sign out|log out)\\b",
        RegexOption.IGNORE_CASE,
    )

    /** Mirrors SkydiveEditor.sensitive without importing android.text.InputType so JVM tests work. */
    fun sensitiveInputType(type: Int): Boolean {
        val masked = type and 0xfff // TYPE_MASK_CLASS | TYPE_MASK_VARIATION
        return when (masked) {
            0x81, 0x91, 0xe1, 0x12 -> true // password, visible password, web password, numeric password
            else -> false
        }
    }

    fun isSensitiveText(value: String?): Boolean {
        if (value.isNullOrBlank()) return false
        if (koreanSensitive.any { value.contains(it) }) return true
        return asciiSensitive.containsMatchIn(value)
    }

    fun isSensitiveNode(node: AxNode): Boolean {
        if (node.password) return true
        if (node.inputType != null && sensitiveInputType(node.inputType)) return true
        // Text-based hints only classify editable fields (a button labelled "Password settings" is not an input).
        if (!node.editable) return false
        val viewId = node.viewId.replace('_', ' ').replace('-', ' ')
        return isSensitiveText(node.hint) || isSensitiveText(node.text) || isSensitiveText(node.description) ||
            isSensitiveText(viewId)
    }

    /** Returns the matched label when a button/element is clearly risky and needs physical confirmation. */
    fun riskLabel(label: String?): String? {
        if (label.isNullOrBlank()) return null
        val trimmed = label.trim()
        if (koreanRisky.any { trimmed.contains(it) }) return trimmed
        if (asciiRisky.containsMatchIn(trimmed)) return trimmed
        return null
    }

    fun classify(toolName: String, args: org.json.JSONObject, snapshot: AxSnapshot?): GateDecision {
        return when (toolName) {
            GeminiLiveTools.TYPE_TEXT -> classifyTypeText(args, snapshot)
            GeminiLiveTools.TAP_ELEMENT -> {
                val id = GeminiLiveTools.intArg(args, "id", -1, -1, Int.MAX_VALUE)
                val node = snapshot?.node(id)
                val label = riskLabel(node?.label)
                if (label != null) {
                    GateDecision(RiskAction.REQUIRE_CONFIRM, "파괴적/결제 동작은 사용자 확인이 필요합니다", label)
                } else GateDecision(RiskAction.ALLOW)
            }
            GeminiLiveTools.TAP_XY, GeminiLiveTools.LONG_PRESS, GeminiLiveTools.DOUBLE_TAP -> {
                if (snapshot == null) return GateDecision(RiskAction.ALLOW)
                val x = GeminiLiveTools.coord(args, "x")
                val y = GeminiLiveTools.coord(args, "y")
                if (x.isNaN() || y.isNaN()) return GateDecision(RiskAction.ALLOW)
                val px = CoordinateMapper.toPixels(x, y, snapshot.screenWidth, snapshot.screenHeight)
                val node = snapshot.nodeAt(px[0], px[1])
                val label = riskLabel(node?.label)
                if (label != null) {
                    GateDecision(RiskAction.REQUIRE_CONFIRM, "파괴적/결제 동작은 사용자 확인이 필요합니다", label)
                } else GateDecision(RiskAction.ALLOW)
            }
            GeminiLiveTools.DRAG -> classifyDrag(args, snapshot)
            GeminiLiveTools.PRESS_KEY -> classifyPressKey(args, snapshot)
            GeminiLiveTools.EDITOR_ACTION -> classifyEditorAction(args, snapshot)
            GeminiLiveTools.BATCH -> classifyBatch(args, snapshot)
            else -> GateDecision(RiskAction.ALLOW)
        }
    }

    private fun focusedEditable(snapshot: AxSnapshot?): AxNode? =
        snapshot?.nodes?.firstOrNull { it.editable && it.focused }

    /** Drag that starts on a risky node (e.g. a "결제하기" slider) still requires physical confirmation. */
    private fun classifyDrag(args: org.json.JSONObject, snapshot: AxSnapshot?): GateDecision {
        if (snapshot == null) return GateDecision(RiskAction.ALLOW)
        val x1 = GeminiLiveTools.coord(args, "x1")
        val y1 = GeminiLiveTools.coord(args, "y1")
        if (x1.isNaN() || y1.isNaN()) return GateDecision(RiskAction.ALLOW)
        val px = CoordinateMapper.toPixels(x1, y1, snapshot.screenWidth, snapshot.screenHeight)
        val label = riskLabel(snapshot.nodeAt(px[0], px[1])?.label)
        return if (label != null) {
            GateDecision(RiskAction.REQUIRE_CONFIRM, "파괴적/결제 동작은 사용자 확인이 필요합니다", label)
        } else GateDecision(RiskAction.ALLOW)
    }

    private fun classifyEditorAction(args: org.json.JSONObject, snapshot: AxSnapshot?): GateDecision {
        val action = args.optString("action", "").trim().lowercase(Locale.ROOT)
        val guarded = setOf("select_all", "copy", "cut", "paste", "clear", "move_cursor")
        if (action !in guarded) return GateDecision(RiskAction.ALLOW)
        val focused = focusedEditable(snapshot)
        return if (focused != null && isSensitiveNode(focused)) {
            GateDecision(RiskAction.BLOCK, "비밀번호·PIN·인증번호·카드 정보 입력란에서는 편집 동작을 실행할 수 없습니다. 사용자가 직접 입력해야 합니다.")
        } else GateDecision(RiskAction.ALLOW)
    }

    private fun classifyPressKey(args: org.json.JSONObject, snapshot: AxSnapshot?): GateDecision {
        val combo = KeyComboParser.parse(args.optString("key", "")) ?: return GateDecision(RiskAction.ALLOW)
        val focused = focusedEditable(snapshot) ?: return GateDecision(RiskAction.ALLOW)
        if (!isSensitiveNode(focused)) return GateDecision(RiskAction.ALLOW)
        val navigation = setOf("enter", "escape", "back", "tab", "up", "down", "left", "right", "home", "end", "backspace", "delete", "page_up", "page_down")
        val typesText = combo.key.length == 1 || combo.key == "space" || combo.ctrl
        return if (typesText && combo.key !in navigation) {
            GateDecision(RiskAction.BLOCK, "비밀번호·PIN·인증번호·카드 정보 입력란에는 키 입력을 대신 보낼 수 없습니다. 사용자가 직접 입력해야 합니다.")
        } else GateDecision(RiskAction.ALLOW)
    }

    /** Static view of a batch: invalid/nested plans are blocked; any risky step keeps its decision. */
    private fun classifyBatch(args: org.json.JSONObject, snapshot: AxSnapshot?): GateDecision {
        val parsed = BatchSteps.parse(args)
        if (parsed.error != null) return GateDecision(RiskAction.BLOCK, parsed.error)
        for (step in parsed.steps) {
            val decision = classify(step.tool, step.args, snapshot)
            if (decision.action != RiskAction.ALLOW) return decision
        }
        return GateDecision(RiskAction.ALLOW)
    }

    private fun classifyTypeText(args: org.json.JSONObject, snapshot: AxSnapshot?): GateDecision {
        val text = args.optString("text", "")
        if (text.isBlank()) return GateDecision(RiskAction.BLOCK, "입력할 텍스트가 비어 있습니다")
        if (text.length > 4000) return GateDecision(RiskAction.BLOCK, "한 번에 입력할 수 있는 길이를 초과했습니다")
        val elementId = GeminiLiveTools.intArg(args, "element_id", -1, -1, Int.MAX_VALUE)
        if (elementId >= 0) {
            val node = snapshot?.node(elementId) ?: return GateDecision(RiskAction.ALLOW)
            if (isSensitiveNode(node)) {
                return GateDecision(RiskAction.BLOCK, "비밀번호·PIN·인증번호·카드 정보 입력란에는 대신 입력할 수 없습니다. 사용자가 직접 입력해야 합니다.")
            }
            return GateDecision(RiskAction.ALLOW)
        }
        // No explicit element: refuse if the focused editable element looks sensitive.
        val focused = snapshot?.nodes?.firstOrNull { it.editable && it.focused }
            ?: snapshot?.nodes?.firstOrNull { it.focused && (it.text.isNotBlank() || it.hint.isNotBlank()) }
        if (focused != null && focused.editable && isSensitiveNode(focused)) {
            return GateDecision(RiskAction.BLOCK, "비밀번호·PIN·인증번호·카드 정보 입력란에는 대신 입력할 수 없습니다. 사용자가 직접 입력해야 합니다.")
        }
        return GateDecision(RiskAction.ALLOW)
    }
}
