package inc.`fun`.joyride.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CompactAxTreeTest {
    private fun node(
        id: Int = 1,
        role: String = "Button",
        cx: Int = 500,
        cy: Int = 500,
        text: String = "",
        desc: String = "",
        hint: String = "",
        left: Int = cx - 20,
        top: Int = cy - 20,
        right: Int = cx + 20,
        bottom: Int = cy + 20,
        clickable: Boolean = false,
        editable: Boolean = false,
        scrollable: Boolean = false,
        checkable: Boolean = false,
        focused: Boolean = false,
        password: Boolean = false,
        enabled: Boolean = true,
    ) = AxNode(
        id = id, role = role, centerX = cx, centerY = cy, text = text, description = desc, hint = hint,
        boundsLeft = left, boundsTop = top, boundsRight = right, boundsBottom = bottom,
        clickable = clickable, editable = editable, scrollable = scrollable, checkable = checkable,
        focused = focused, password = password, enabled = enabled,
    )

    @Test fun formatsIndexedNodeInExactContractShape() {
        val n = node(id = 3, role = "Button", cx = 950, cy = 880, text = "Send", clickable = true)
        assertEquals("#3 [Button] \"Send\" (950,880) [clickable]", CompactAxTree.formatNode(3, n, 1001, 1001))
    }

    @Test fun flagsStayInStableOrderAndLabelsCombineTextAndDescription() {
        val n = node(
            role = "EditText", cx = 500, cy = 120, text = "검색", desc = "Search box",
            clickable = true, editable = true, scrollable = true, checkable = true, focused = true, password = true, enabled = false,
        )
        assertEquals(
            "#2 [EditText] \"검색\" / \"Search box\" (500,120) [clickable,editable,scrollable,checkable,focused,password,disabled]",
            CompactAxTree.formatNode(2, n, 1001, 1001),
        )
    }

    @Test fun hintIsUsedOnlyWhenThereIsNoTextOrDescriptionAndQuotesAreNeutered() {
        val hintNode = node(role = "EditText", text = "", desc = "", hint = "이메일 주소", editable = true)
        assertEquals("#1 [EditText] \"이메일 주소\" (500,500) [editable]", CompactAxTree.formatNode(1, hintNode, 1001, 1001))
        assertEquals("Tap 'OK' now", CompactAxTree.sanitize("Tap \"OK\"\nnow"))
        val long = CompactAxTree.sanitize("가".repeat(200))
        assertTrue(long.endsWith("…"))
        assertTrue(long.length <= CompactAxTree.MAX_LABEL)
    }

    @Test fun pixelCentersBecomeNormalizedZeroToThousandCoordinates() {
        val topLeft = node(cx = 0, cy = 0, text = "A", clickable = true)
        val bottomRight = node(cx = 1079, cy = 2399, text = "B", clickable = true)
        val center = node(cx = 540, cy = 1200, text = "C", clickable = true)
        assertTrue(CompactAxTree.formatNode(1, topLeft, 1080, 2400).contains("(0,0)"))
        assertTrue(CompactAxTree.formatNode(1, bottomRight, 1080, 2400).contains("(1000,1000)"))
        assertTrue(CompactAxTree.formatNode(1, center, 1080, 2400).contains("(500,500)"))
    }

    @Test fun coordinateMapperClampsAndRoundTrips() {
        assertEquals(0, CoordinateMapper.toPixels(0.0, 0.0, 1080, 2400)[0])
        assertEquals(0, CoordinateMapper.toPixels(0.0, 0.0, 1080, 2400)[1])
        assertEquals(1079, CoordinateMapper.toPixels(1000.0, 1000.0, 1080, 2400)[0])
        assertEquals(2399, CoordinateMapper.toPixels(1000.0, 1000.0, 1080, 2400)[1])
        assertEquals(0, CoordinateMapper.toPixels(-50.0, -50.0, 1080, 2400)[0])
        assertEquals(1079, CoordinateMapper.toPixels(5000.0, 5000.0, 1080, 2400)[0])
        val px = CoordinateMapper.toPixels(333.0, 777.0, 1080, 2400)
        val back = CoordinateMapper.toNormalized(px[0], px[1], 1080, 2400)
        assertTrue(kotlin.math.abs(back[0] - 333) <= 1)
        assertTrue(kotlin.math.abs(back[1] - 777) <= 1)
        assertEquals(500, CoordinateMapper.toPixels(500.0, 500.0, 1001, 1001)[0])
    }

    @Test fun buildDropsContainersDedupesAndAssignsSequentialIds() {
        val candidates = listOf(
            node(id = 99, role = "View", text = "", clickable = false),
            node(id = 5, role = "Button", cx = 100, cy = 100, text = "Back", clickable = true, left = 0, top = 0, right = 200, bottom = 200),
            node(id = 6, role = "Button", cx = 100, cy = 100, text = "Back", clickable = true, left = 0, top = 0, right = 200, bottom = 200),
            node(id = 7, role = "EditText", cx = 500, cy = 300, text = "", hint = "검색", editable = true, focused = true, left = 100, top = 250, right = 900, bottom = 350),
        )
        val snap = CompactAxTree.build("com.example.app", 1001, 1001, candidates, capturedAtMs = 123L)
        assertEquals("com.example.app", snap.packageName)
        assertEquals(2, snap.nodes.size)
        assertEquals(listOf(1, 2), snap.nodes.map { it.id })
        assertEquals("Button", snap.node(1)?.role)
        assertEquals("EditText", snap.node(2)?.role)
        assertNull(snap.node(3))
        assertEquals("Back", snap.node(1)?.text)
        assertTrue(snap.text.startsWith("screen: com.example.app (2 elements)"))
        assertTrue(snap.text.contains("#1 [Button] \"Back\" (100,100) [clickable]"))
        assertTrue(snap.text.contains("#2 [EditText] \"검색\" (500,300) [editable,focused]"))
        assertEquals(4, snap.totalCandidates)
        assertFalse(snap.truncated)
    }

    @Test fun emptyTreeTellsGeminiToUseTapXy() {
        val snap = CompactAxTree.build("com.game", 1080, 2400, emptyList())
        assertTrue(snap.empty)
        assertTrue(snap.text.contains("screen: com.game (0 elements)"))
        assertTrue(snap.text.contains("tap_xy"))
    }

    @Test fun capsNodeCountAndCharactersWithTruncationMarker() {
        val many = (1..10).map { i ->
            node(id = i, role = "Button", cx = i * 50, cy = 100, text = "Button $i", clickable = true)
        }
        val capped = CompactAxTree.build("app", 1001, 1001, many, maxNodes = 3)
        assertEquals(3, capped.nodes.size)
        assertTrue(capped.truncated)

        val tiny = CompactAxTree.build("app", 1001, 1001, many, maxNodes = 10, maxChars = 80)
        assertTrue(tiny.truncated)
        assertTrue(tiny.nodes.size < 10)
        assertTrue(tiny.text.contains("more)"))
    }

    @Test fun fingerprintIsStableAndChangesWithContent() {
        val a = CompactAxTree.build("app", 1001, 1001, listOf(node(text = "Send", clickable = true)))
        val aAgain = CompactAxTree.build("app", 1001, 1001, listOf(node(text = "Send", clickable = true)))
        val b = CompactAxTree.build("app", 1001, 1001, listOf(node(text = "Sent", clickable = true)))
        assertEquals(a.fingerprint, aAgain.fingerprint)
        assertNotEquals(a.fingerprint, b.fingerprint)
    }

    @Test fun nodeAtPrefersTheSmallestNodeContainingThePoint() {
        val screen = CompactAxTree.build(
            "app", 1001, 1001,
            listOf(
                node(role = "List", cx = 500, cy = 500, text = "", scrollable = true, left = 0, top = 0, right = 1000, bottom = 1000),
                node(role = "Button", cx = 500, cy = 500, text = "삭제", clickable = true, left = 450, top = 480, right = 550, bottom = 520),
            ),
        )
        assertEquals("삭제", screen.nodeAt(500, 500)?.label)
        assertEquals("List", screen.nodeAt(100, 100)?.role)
        assertNull(screen.nodeAt(2000, 2000))
    }

    @Test fun roleNamesMapCommonAndroidClasses() {
        assertEquals("Button", CompactAxTree.roleName("android.widget.Button"))
        assertEquals("Button", CompactAxTree.roleName("com.google.android.material.button.MaterialButton"))
        assertEquals("ImageButton", CompactAxTree.roleName("android.widget.ImageButton"))
        assertEquals("EditText", CompactAxTree.roleName("android.widget.EditText"))
        assertEquals("EditText", CompactAxTree.roleName("android.view.View", editable = true))
        assertEquals("CheckBox", CompactAxTree.roleName("android.widget.Switch", checkable = true))
        assertEquals("List", CompactAxTree.roleName("androidx.recyclerview.widget.RecyclerView"))
        assertEquals("WebView", CompactAxTree.roleName("android.webkit.WebView"))
        assertEquals("Button", CompactAxTree.roleName("android.view.View", clickable = true))
        assertEquals("View", CompactAxTree.roleName("android.view.View"))
    }
}
