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
            // Screen-refresh stalling excuses (user-reported: "화면 갱신해서 어쩌구... 하면서 이러는데")
            "화면 갱신해서 확인할게요",
            "화면을 갱신해서 볼게요",
            "잠시만요, 화면 새로고침할게요",
            "화면 다시 확인해 드릴게요",
            "화면을 확인할게요",
            "화면이 안 보이네요",
            "지금 화면이 보이지 않아요",
            "Let me refresh the screen for you",
            "I can't see the screen right now",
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

    @Test fun greetingAndHelpOffersAreNeverStalls() {
        // The initial greeting must never trigger the stall nudge (that caused the "안녕하세 안녕하세" loop).
        for (phrase in listOf(
            "안녕하세요. 무엇을 도와드릴까요?",
            "안녕하세요!",
            "안녕하세요, 무엇을 도와드릴게요?",
            "안녕하세요. 무엇을 도와드릴",
            "반갑습니다! 뭐 도와드릴까요?",
            "무엇을 도와드릴까요?",
            "도움이 필요하세요?",
            "Hello! How can I help you?",
        )) {
            assertFalse("greeting must not be nudged: $phrase", StallGuard.isStallPhrase(phrase))
        }
        // A greeting followed by an action promise with no tool call is still a stall.
        assertTrue(StallGuard.isStallPhrase("안녕하세요, 지금 바로 할게요"))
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
