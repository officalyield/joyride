package inc.`fun`.joyride.live

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StallGuardTest {
    @Test fun detectsKoreanAndEnglishPromisePhrasesWithoutToolCalls() {
        for (phrase in listOf(
            "지금 바로 할게요",
            "조금만 기다려 주세요",
            "잠시만요, 확인해 볼게요",
            "유튜브 열어 드릴게요",
            "설정 열게요",
            "눌러 볼게요",
            "바로 실행할게요",
            "One moment please",
            "Let me open YouTube for you",
        )) {
            assertTrue("must detect stall: $phrase", StallGuard.isStallPhrase(phrase))
        }
    }

    @Test fun completedConfirmationsAreNotStalls() {
        for (phrase in listOf(
            "유튜브를 열었어요",
            "설정을 눌렀어요",
            "완료했어요",
            "네, 알겠어요",
            "지금 화면에는 설정이 열려 있어요",
            "",
        )) {
            assertFalse("must not nudge a finished action: $phrase", StallGuard.isStallPhrase(phrase))
        }
    }

    @Test fun nudgeOnlyFiresWhenZeroToolsAndNotAlreadyNudged() {
        assertTrue(StallGuard.shouldNudge("지금 바로 할게요", 0, false))
        assertFalse("a tool call in the same turn is NOT a stall", StallGuard.shouldNudge("지금 바로 할게요", 1, false))
        assertFalse("nudge at most once per turn", StallGuard.shouldNudge("지금 바로 할게요", 0, true))
        assertFalse(StallGuard.shouldNudge("유튜브를 열었어요", 0, false))
    }

    @Test fun nudgeTextCarriesTheInstructionAndFreshAxTree() {
        assertTrue(StallGuard.NUDGE_TEXT.contains("도구 호출 없이 말만 했습니다"))
        assertTrue(StallGuard.NUDGE_TEXT.contains("지금 바로"))
        val withAx = StallGuard.nudgeWithScreen("#3 [Button] \"YouTube\" (500,400)")
        assertTrue(withAx.contains(StallGuard.NUDGE_TEXT))
        assertTrue(withAx.contains("#3 [Button] \"YouTube\""))
        assertEquals(StallGuard.NUDGE_TEXT, StallGuard.nudgeWithScreen(null))
    }

    @Test fun toolBadgesAreCrispAndReadable() {
        assertEquals(
            "▶ open_app(\"youtube\")",
            StallGuard.toolBadge("open_app", JSONObject().put("package_or_name", "youtube")),
        )
        assertEquals(
            "▶ tap_element(#3)",
            StallGuard.toolBadge("tap_element", JSONObject().put("id", 3)),
        )
        assertEquals(
            "▶ scroll(down)",
            StallGuard.toolBadge("scroll", JSONObject().put("direction", "down")),
        )
        assertEquals(
            "▶ press_global(back)",
            StallGuard.toolBadge("press_global", JSONObject().put("action", "back")),
        )
        assertEquals("▶ refresh_screen", StallGuard.toolBadge("refresh_screen", JSONObject()))
        assertTrue(StallGuard.errorBadge("접근성 연결 안 됨").startsWith("⚠ 도구 오류: "))
        assertTrue(StallGuard.noToolBadge("지금 바로 할게요").startsWith("⚠ 도구 호출 없음"))
    }
}
