package inc.`fun`.joyride.live

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SafetyGateTest {
    private fun node(
        id: Int = 1,
        role: String = "Button",
        cx: Int = 500,
        cy: Int = 500,
        text: String = "",
        desc: String = "",
        hint: String = "",
        left: Int = cx - 40,
        top: Int = cy - 40,
        right: Int = cx + 40,
        bottom: Int = cy + 40,
        clickable: Boolean = false,
        editable: Boolean = false,
        focused: Boolean = false,
        password: Boolean = false,
        inputType: Int? = null,
        viewId: String = "",
    ) = AxNode(
        id = id, role = role, centerX = cx, centerY = cy, text = text, description = desc, hint = hint,
        boundsLeft = left, boundsTop = top, boundsRight = right, boundsBottom = bottom,
        clickable = clickable, editable = editable, focused = focused, password = password,
        inputType = inputType, viewId = viewId,
    )

    private fun snapshot(nodes: List<AxNode>) = CompactAxTree.build("com.example", 1000, 1000, nodes)

    @Test fun sensitiveInputTypesCoverPasswordAndNumericPinVariants() {
        for (type in listOf(0x81, 0x91, 0xe1, 0x12)) assertTrue(SafetyGate.sensitiveInputType(type))
        for (type in listOf(0x01, 0x21, 0x02, 0x11, 0x03)) assertFalse(SafetyGate.sensitiveInputType(type))
    }

    @Test fun sensitiveHintsViewsAndPasswordsAreRecognised() {
        for (text in listOf("Password", "Enter PIN", "OTP code", "Card number", "CVC", "비밀번호", "인증번호", "카드번호", "비밀 번호")) {
            assertTrue("expected sensitive: $text", SafetyGate.isSensitiveText(text))
        }
        for (text in listOf("Search", "이메일 주소", "Username", "spinning top", "Message")) {
            assertFalse("expected safe: $text", SafetyGate.isSensitiveText(text))
        }
        assertTrue(SafetyGate.isSensitiveNode(node(editable = true, password = true)))
        assertTrue(SafetyGate.isSensitiveNode(node(editable = true, inputType = 0x91)))
        assertTrue(SafetyGate.isSensitiveNode(node(editable = true, hint = "인증번호 6자리")))
        assertTrue(SafetyGate.isSensitiveNode(node(editable = true, viewId = "et_otp")))
        assertFalse(SafetyGate.isSensitiveNode(node(editable = true, hint = "검색어", viewId = "search_src_text")))
        assertFalse(SafetyGate.isSensitiveNode(node(clickable = true, text = "Password settings")))
    }

    @Test fun typeTextIntoPasswordOrOtpFieldIsBlockedIncludingWithoutElementId() {
        val snap = snapshot(
            listOf(
                node(id = 1, role = "EditText", cx = 500, cy = 300, editable = true, focused = true, hint = "비밀번호"),
                node(id = 2, role = "EditText", cx = 500, cy = 500, editable = true, hint = "메시지"),
                node(id = 3, role = "EditText", cx = 500, cy = 700, editable = true, password = true, text = "••••"),
            ),
        )
        // focused field is a password field → typing without element_id is blocked
        val byFocus = SafetyGate.classify(GeminiLiveTools.TYPE_TEXT, JSONObject().put("text", "1234"), snap)
        assertEquals(RiskAction.BLOCK, byFocus.action)

        // explicit password element
        val byElement = SafetyGate.classify(
            GeminiLiveTools.TYPE_TEXT,
            JSONObject().put("text", "1234").put("element_id", 3),
            snap,
        )
        assertEquals(RiskAction.BLOCK, byElement.action)

        // visible OTP hint
        val byHint = SafetyGate.classify(
            GeminiLiveTools.TYPE_TEXT,
            JSONObject().put("text", "000000").put("element_id", 1),
            snap,
        )
        assertEquals(RiskAction.BLOCK, byHint.action)

        // blank text is always rejected
        assertEquals(
            RiskAction.BLOCK,
            SafetyGate.classify(GeminiLiveTools.TYPE_TEXT, JSONObject().put("text", "  "), snap).action,
        )
    }

    @Test fun typeTextIntoNormalFieldIsAllowedEvenWhenAnotherPasswordFieldExists() {
        val snap = snapshot(
            listOf(
                node(id = 1, role = "EditText", cx = 500, cy = 300, editable = true, focused = true, hint = "메시지"),
                node(id = 2, role = "EditText", cx = 500, cy = 700, editable = true, password = true),
            ),
        )
        val allowed = SafetyGate.classify(GeminiLiveTools.TYPE_TEXT, JSONObject().put("text", "안녕"), snap)
        assertEquals(RiskAction.ALLOW, allowed.action)
        val targetNormal = SafetyGate.classify(
            GeminiLiveTools.TYPE_TEXT,
            JSONObject().put("text", "안녕").put("element_id", 1),
            snap,
        )
        assertEquals(RiskAction.ALLOW, targetNormal.action)
    }

    @Test fun riskyButtonLabelsRequirePhysicalConfirmation() {
        val snap = snapshot(
            listOf(
                node(id = 1, role = "Button", cx = 500, cy = 900, text = "결제하기", clickable = true),
                node(id = 2, role = "Button", cx = 200, cy = 200, text = "Delete", clickable = true),
                node(id = 3, role = "Button", cx = 800, cy = 200, text = "Settings", clickable = true),
                node(id = 4, role = "Button", cx = 500, cy = 100, text = "Back", clickable = true),
                node(id = 5, role = "Button", cx = 300, cy = 500, text = "송금", clickable = true),
            ),
        )
        val pay = SafetyGate.classify(GeminiLiveTools.TAP_ELEMENT, JSONObject().put("id", 1), snap)
        assertEquals(RiskAction.REQUIRE_CONFIRM, pay.action)
        assertEquals("결제하기", pay.confirmLabel)
        assertEquals(RiskAction.REQUIRE_CONFIRM, SafetyGate.classify(GeminiLiveTools.TAP_ELEMENT, JSONObject().put("id", 2), snap).action)
        assertEquals(RiskAction.ALLOW, SafetyGate.classify(GeminiLiveTools.TAP_ELEMENT, JSONObject().put("id", 3), snap).action)
        assertEquals(RiskAction.ALLOW, SafetyGate.classify(GeminiLiveTools.TAP_ELEMENT, JSONObject().put("id", 4), snap).action)
        // missing element id: let the executor report not_found
        assertEquals(RiskAction.ALLOW, SafetyGate.classify(GeminiLiveTools.TAP_ELEMENT, JSONObject().put("id", 99), snap).action)
    }

    @Test fun rawCoordinateTapsOnRiskyNodesRequireConfirmationToo() {
        val snap = snapshot(
            listOf(
                node(id = 1, role = "Button", cx = 300, cy = 500, text = "송금", clickable = true, left = 250, top = 470, right = 350, bottom = 530),
                node(id = 2, role = "View", cx = 700, cy = 500, text = "지도", clickable = false, left = 600, top = 400, right = 800, bottom = 600),
            ),
        )
        val riskyTap = SafetyGate.classify(
            GeminiLiveTools.TAP_XY,
            JSONObject().put("x", 300).put("y", 500),
            snap,
        )
        assertEquals(RiskAction.REQUIRE_CONFIRM, riskyTap.action)
        assertEquals("송금", riskyTap.confirmLabel)
        val riskyLongPress = SafetyGate.classify(
            GeminiLiveTools.LONG_PRESS,
            JSONObject().put("x", 300).put("y", 500),
            snap,
        )
        assertEquals(RiskAction.REQUIRE_CONFIRM, riskyLongPress.action)
        val safeTap = SafetyGate.classify(
            GeminiLiveTools.TAP_XY,
            JSONObject().put("x", 700).put("y", 500),
            snap,
        )
        assertEquals(RiskAction.ALLOW, safeTap.action)
    }

    @Test fun riskLabelMatchesPaymentDeletionAndAccountPhrasesButNotUnrelatedWords() {
        for (label in listOf("결제", "즉시 구매", "송금하기", "계정 삭제", "Delete account", "Uninstall", "Reset phone", "Sign out", "Checkout")) {
            assertTrue("expected risky: $label", SafetyGate.riskLabel(label) != null)
        }
        for (label in listOf("Display", "Settings", "Order history", "Back", "Send", "더 보기", "카메라")) {
            assertNull("expected safe: $label", SafetyGate.riskLabel(label))
        }
    }

    @Test fun nonMutatingToolsAreAlwaysAllowedByTheGate() {
        val snap = snapshot(listOf(node(role = "Button", text = "결제", clickable = true)))
        for (tool in listOf(GeminiLiveTools.SCROLL, GeminiLiveTools.OPEN_APP, GeminiLiveTools.PRESS_GLOBAL, GeminiLiveTools.REFRESH_SCREEN, GeminiLiveTools.WAIT_MS)) {
            assertEquals(RiskAction.ALLOW, SafetyGate.classify(tool, JSONObject(), snap).action)
        }
    }
}
