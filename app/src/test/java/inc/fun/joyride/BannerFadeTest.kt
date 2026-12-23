package inc.`fun`.joyride.skydive

import org.junit.Assert.*
import org.junit.Test

class BannerFadeTest {
    @Test fun streamingReplacementsAlwaysRestoreFullOpacity() {
        val fade = BannerFade()
        assertTrue(fade.show())
        assertTrue(fade.visible)
        assertEquals(1f, fade.alpha, 0f)
        // Every streaming delta replaces the text while the banner is already visible.
        repeat(5) {
            assertFalse(fade.show())
            assertEquals(1f, fade.alpha, 0f)
            assertTrue(fade.visible)
            assertFalse(fade.leaving)
        }
    }

    @Test fun replacementDuringFadeOutCancelsStaleEndActionInsteadOfDismissing() {
        val fade = BannerFade()
        fade.show()
        val stale = fade.beginFadeOut()!!
        // A new delta arrives while the fade-out is still animating.
        fade.show()
        assertEquals(1f, fade.alpha, 0f)
        assertFalse(fade.leaving)
        // The cancelled animation's end action runs afterwards and must be rejected.
        assertFalse(fade.endFadeOut(stale))
        assertEquals(1f, fade.alpha, 0f)
        assertTrue(fade.visible)
    }

    @Test fun fadeOutCannotStartTwiceOrFromHidden() {
        val fade = BannerFade()
        assertNull(fade.beginFadeOut())
        fade.show()
        val token = fade.beginFadeOut()!!
        assertNull(fade.beginFadeOut())
        assertTrue(fade.endFadeOut(token))
        assertEquals(0f, fade.alpha, 0f)
        assertNull(fade.beginFadeOut())
    }

    @Test fun dismissResetsForNextAppearance() {
        val fade = BannerFade()
        fade.show()
        val token = fade.beginFadeOut()!!
        assertTrue(fade.endFadeOut(token))
        fade.dismiss()
        assertFalse(fade.visible)
        assertEquals(1f, fade.alpha, 0f)
        assertTrue(fade.show())
        // A token from before the dismiss can never end the next message.
        assertFalse(fade.endFadeOut(token))
    }
}
