package inc.`fun`.joyride.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyComboParserTest {
    @Test fun singleKeysAndAliases() {
        assertEquals(KeyComboParser.KeyCombo("enter"), KeyComboParser.parse("enter"))
        assertEquals("enter", KeyComboParser.parse("Return")!!.key)
        assertEquals("tab", KeyComboParser.parse("TAB")!!.key)
        assertEquals("escape", KeyComboParser.parse("esc")!!.key)
        assertEquals("escape", KeyComboParser.parse("Escape")!!.key)
        assertEquals("backspace", KeyComboParser.parse("backspace")!!.key)
        assertEquals("delete", KeyComboParser.parse("del")!!.key)
        assertEquals("space", KeyComboParser.parse("space")!!.key)
        assertEquals("up", KeyComboParser.parse("arrow_up")!!.key)
        assertEquals("down", KeyComboParser.parse("Arrow_Down")!!.key)
        assertEquals("left", KeyComboParser.parse("arrow_left")!!.key)
        assertEquals("right", KeyComboParser.parse("arrow_right")!!.key)
        assertEquals("page_up", KeyComboParser.parse("pgup")!!.key)
        assertEquals("page_down", KeyComboParser.parse("pageDown")!!.key)
        assertEquals("home", KeyComboParser.parse("home")!!.key)
        assertEquals("end", KeyComboParser.parse("end")!!.key)
        assertEquals("back", KeyComboParser.parse("back")!!.key)
        for (n in 1..12) assertEquals("f$n", KeyComboParser.parse("F$n")!!.key)
        assertEquals("a", KeyComboParser.parse("A")!!.key)
        assertEquals("7", KeyComboParser.parse("7")!!.key)
        assertEquals("/", KeyComboParser.parse("/")!!.key)
        assertFalse(KeyComboParser.parse("enter")!!.ctrl)
        assertFalse(KeyComboParser.parse("enter")!!.shift)
        assertFalse(KeyComboParser.parse("enter")!!.alt)
    }

    @Test fun modifierCombosAndCaseInsensitivity() {
        val z = KeyComboParser.parse("ctrl+shift+z")!!
        assertEquals("z", z.key)
        assertTrue(z.ctrl && z.shift && !z.alt)
        assertEquals("ctrl+shift+z", z.label())

        val ctrlC = KeyComboParser.parse("Ctrl+C")!!
        assertEquals("c", ctrlC.key)
        assertTrue(ctrlC.ctrl && !ctrlC.shift && !ctrlC.alt)
        assertEquals("ctrl+c", ctrlC.label())

        val ctrlS = KeyComboParser.parse(" ctrl + s ")!!
        assertEquals("s", ctrlS.key)
        assertTrue(ctrlS.ctrl)

        val altTab = KeyComboParser.parse("alt+tab")!!
        assertEquals("tab", altTab.key)
        assertTrue(altTab.alt && !altTab.ctrl)

        val all = KeyComboParser.parse("control+shift+alt+arrow_down")!!
        assertEquals("down", all.key)
        assertTrue(all.ctrl && all.shift && all.alt)

        // Duplicate modifier tokens are tolerated.
        val dup = KeyComboParser.parse("ctrl+ctrl+v")!!
        assertEquals("v", dup.key)
        assertTrue(dup.ctrl)
    }

    @Test fun invalidInputsReturnNull() {
        assertNull(KeyComboParser.parse(null))
        assertNull(KeyComboParser.parse(""))
        assertNull(KeyComboParser.parse("   "))
        assertNull(KeyComboParser.parse("ctrl"))
        assertNull(KeyComboParser.parse("ctrl+shift"))
        assertNull(KeyComboParser.parse("ctrl+"))
        assertNull(KeyComboParser.parse("+"))
        assertNull(KeyComboParser.parse("ctrl+unknownkey"))
        assertNull(KeyComboParser.parse("f13"))
        assertNull(KeyComboParser.parse("ctrl+a+b"))
        assertNull(KeyComboParser.parse("한글"))
        assertNull(KeyComboParser.parse("ctrl++"))
    }
}
