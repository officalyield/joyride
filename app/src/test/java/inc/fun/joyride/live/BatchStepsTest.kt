package inc.`fun`.joyride.live

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BatchStepsTest {
    private fun node(
        id: Int,
        cx: Int = 500,
        cy: Int = 500,
        text: String = "",
        hint: String = "",
        clickable: Boolean = false,
        editable: Boolean = false,
        focused: Boolean = false,
        password: Boolean = false,
    ) = AxNode(
        id = id, role = if (editable) "EditText" else "Button", centerX = cx, centerY = cy, text = text, hint = hint,
        boundsLeft = cx - 60, boundsTop = cy - 40, boundsRight = cx + 60, boundsBottom = cy + 40,
        clickable = clickable, editable = editable, focused = focused, password = password,
    )

    private fun snapshot(nodes: List<AxNode>) = CompactAxTree.build("com.example", 1000, 1000, nodes)

    @Test fun parsesValidStepsAndStringArgs() {
        val args = JSONObject().put(
            "steps",
            JSONArray()
                .put(JSONObject().put("tool", "tap_xy").put("args", JSONObject().put("x", 10).put("y", 20)))
                .put(JSONObject().put("tool", "type_text").put("args", "{\"text\":\"hi\",\"mode\":\"paste\"}"))
                .put(JSONObject().put("tool", "wait_ms")),
        )
        val parsed = BatchSteps.parse(args)
        assertNull(parsed.error)
        assertEquals(3, parsed.steps.size)
        assertEquals("tap_xy", parsed.steps[0].tool)
        assertEquals(10, parsed.steps[0].args.getInt("x"))
        assertEquals("paste", parsed.steps[1].args.getString("mode"))
        assertEquals(0, parsed.steps[2].args.length())
    }

    @Test fun rejectsEmptyOversizedNestedAndUnknownSteps() {
        assertNotNull(BatchSteps.parse(JSONObject()).error)
        assertNotNull(BatchSteps.parse(JSONObject().put("steps", JSONArray())).error)
        assertTrue(
            BatchSteps.parse(
                JSONObject().put("steps", JSONArray().put(JSONObject().put("tool", "batch").put("args", JSONObject()))),
            ).error!!.contains("중첩"),
        )
        assertNotNull(
            BatchSteps.parse(JSONObject().put("steps", JSONArray().put(JSONObject().put("tool", "bogus")))).error,
        )
        val many = JSONArray()
        for (i in 0 until BatchSteps.MAX_STEPS + 1) {
            many.put(JSONObject().put("tool", "tap_xy").put("args", JSONObject()))
        }
        assertTrue(BatchSteps.parse(JSONObject().put("steps", many)).error!!.contains("최대"))
        val maxOk = JSONArray()
        for (i in 0 until BatchSteps.MAX_STEPS) {
            maxOk.put(JSONObject().put("tool", "tap_xy").put("args", JSONObject()))
        }
        assertEquals(BatchSteps.MAX_STEPS, BatchSteps.parse(JSONObject().put("steps", maxOk)).steps.size)
    }

    @Test fun batchStillGatedBySafetyGateStepByStep() {
        val snap = snapshot(
            listOf(
                node(id = 1, cx = 300, cy = 500, text = "결제하기", clickable = true),
                node(id = 2, cx = 700, cy = 300, editable = true, focused = true, hint = "비밀번호"),
                node(id = 3, cx = 700, cy = 700, editable = false, text = "Settings", clickable = true),
            ),
        )
        // Risky tap inside batch → physical confirmation required.
        val risky = SafetyGate.classify(
            GeminiLiveTools.BATCH,
            JSONObject().put(
                "steps",
                JSONArray()
                    .put(JSONObject().put("tool", "wait_ms").put("args", JSONObject().put("ms", 100)))
                    .put(JSONObject().put("tool", "tap_element").put("args", JSONObject().put("id", 1))),
            ),
            snap,
        )
        assertEquals(RiskAction.REQUIRE_CONFIRM, risky.action)
        assertEquals("결제하기", risky.confirmLabel)

        // Typing into a password field inside batch → blocked.
        val sensitive = SafetyGate.classify(
            GeminiLiveTools.BATCH,
            JSONObject().put(
                "steps",
                JSONArray().put(
                    JSONObject().put("tool", "type_text")
                        .put("args", JSONObject().put("text", "1234").put("element_id", 2)),
                ),
            ),
            snap,
        )
        assertEquals(RiskAction.BLOCK, sensitive.action)

        // Nested batch → blocked by the pure parser.
        val nested = SafetyGate.classify(
            GeminiLiveTools.BATCH,
            JSONObject().put(
                "steps",
                JSONArray().put(JSONObject().put("tool", "batch").put("args", JSONObject())),
            ),
            snap,
        )
        assertEquals(RiskAction.BLOCK, nested.action)

        // Safe batch → allowed.
        val safe = SafetyGate.classify(
            GeminiLiveTools.BATCH,
            JSONObject().put(
                "steps",
                JSONArray().put(JSONObject().put("tool", "tap_element").put("args", JSONObject().put("id", 3))),
            ),
            snap,
        )
        assertEquals(RiskAction.ALLOW, safe.action)
    }

    @Test fun pressKeyAndEditorActionStayBlockedOnSensitiveFields() {
        val sensitiveSnap = snapshot(
            listOf(node(id = 1, cx = 500, cy = 300, editable = true, focused = true, hint = "비밀번호")),
        )
        assertEquals(
            RiskAction.BLOCK,
            SafetyGate.classify(GeminiLiveTools.PRESS_KEY, JSONObject().put("key", "ctrl+c"), sensitiveSnap).action,
        )
        assertEquals(
            RiskAction.BLOCK,
            SafetyGate.classify(GeminiLiveTools.PRESS_KEY, JSONObject().put("key", "a"), sensitiveSnap).action,
        )
        // Navigation keys remain allowed.
        assertEquals(
            RiskAction.ALLOW,
            SafetyGate.classify(GeminiLiveTools.PRESS_KEY, JSONObject().put("key", "enter"), sensitiveSnap).action,
        )
        assertEquals(
            RiskAction.BLOCK,
            SafetyGate.classify(GeminiLiveTools.EDITOR_ACTION, JSONObject().put("action", "copy"), sensitiveSnap).action,
        )
        assertEquals(
            RiskAction.ALLOW,
            SafetyGate.classify(GeminiLiveTools.EDITOR_ACTION, JSONObject().put("action", "enter"), sensitiveSnap).action,
        )
        // Normal field is always allowed.
        val normalSnap = snapshot(listOf(node(id = 1, cx = 500, cy = 300, editable = true, focused = true, hint = "메시지")))
        assertEquals(
            RiskAction.ALLOW,
            SafetyGate.classify(GeminiLiveTools.PRESS_KEY, JSONObject().put("key", "ctrl+v"), normalSnap).action,
        )
        assertEquals(
            RiskAction.ALLOW,
            SafetyGate.classify(GeminiLiveTools.EDITOR_ACTION, JSONObject().put("action", "copy"), normalSnap).action,
        )
    }
}
