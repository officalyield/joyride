package inc.`fun`.joyride.skydive

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs
import kotlin.math.hypot

class CursorMotionTest {
    @Test fun glideDurationScalesComfortablyWithDistance() {
        assertEquals(0L, CursorMotion.glideMs(0f, 2400f))
        assertEquals(CursorMotion.MIN_GLIDE_MS, CursorMotion.glideMs(1f, 2400f))
        assertEquals(CursorMotion.MIN_GLIDE_MS, CursorMotion.glideMs(0f, 2400f) + 380L)
        assertEquals(CursorMotion.MAX_GLIDE_MS, CursorMotion.glideMs(2400f, 2400f))
        assertEquals(CursorMotion.MAX_GLIDE_MS, CursorMotion.glideMs(5000f, 2400f))
        val mid = CursorMotion.glideMs(1200f, 2400f)
        assertTrue(mid in 590L..610L)
        assertTrue(CursorMotion.MIN_GLIDE_MS >= 380L && CursorMotion.MAX_GLIDE_MS <= 850L)
    }

    @Test fun easeIsAContinuousHumanCurve() {
        assertEquals(0f, CursorMotion.ease(0f), 0f)
        assertEquals(1f, CursorMotion.ease(1f), 0f)
        var previous = 0f
        var maxStep = 0f
        for (i in 1..1000) {
            val t = i / 1000f
            val e = CursorMotion.ease(t)
            assertTrue("ease must be monotonic at $t", e >= previous - 1e-5f)
            assertTrue(e in 0f..1f)
            maxStep = maxOf(maxStep, e - previous)
            previous = e
        }
        // Peak speed is bounded and the curve is ahead of linear mid-way (fast take-off, soft landing).
        assertTrue(maxStep < 0.01f)
        assertTrue(CursorMotion.ease(0.5f) > 0.7f)
        assertTrue(CursorMotion.ease(0.5f) < 0.9f)
        // Gentle ends: tiny movement in the first and last percent.
        assertTrue(CursorMotion.ease(0.01f) < 0.005f)
        assertTrue(1f - CursorMotion.ease(0.99f) < 0.01f)
    }

    @Test fun pathHitsBothEndpointsExactlyAndBowsGently() {
        val path = CursorPath()
        path.set(100f, 200f, 900f, 600f, arc = 60f, side = 1f)
        assertEquals(100f, path.x(0f), 1e-3f)
        assertEquals(200f, path.y(0f), 1e-3f)
        assertEquals(900f, path.x(1f), 1e-3f)
        assertEquals(600f, path.y(1f), 1e-3f)
        val dist = hypot(800f, 400f)
        val mx = path.x(0.5f) - 500f
        val my = path.y(0.5f) - 400f
        val offset = hypot(mx, my)
        assertEquals(60f / 2f, offset, 0.5f)
        // The bow is perpendicular to the line of travel, and the side flips the direction.
        assertEquals(0f, mx * 800f + my * 400f, 50f)
        val mirrored = CursorPath().apply { set(100f, 200f, 900f, 600f, 60f, -1f) }
        assertEquals(1000f - path.x(0.5f), mirrored.x(0.5f), 0.5f)
        assertEquals(800f - path.y(0.5f), mirrored.y(0.5f), 0.5f)
        // Zero distance collapses to the start point without dividing by zero.
        path.set(50f, 60f, 50f, 60f, 30f, 1f)
        assertEquals(50f, path.x(0.5f), 0.001f)
        assertEquals(60f, path.y(0.5f), 0.001f)
        assertTrue(CursorMotion.arc(dist, 44f) <= 44f)
    }

    @Test fun tremorIsExactlyZeroAtBothEndpointsAndTightlyBounded() {
        val density = 3f
        val tremor = CursorTremor()
        val seed = CursorMotion.seed(120f, 400f, 1500f, 2100f, 700L)
        tremor.configure(seed, 700L, 2260f, density)
        assertEquals(0f, tremor.normal(0f), 0f)
        assertEquals(0f, tremor.normal(1f), 0f)
        assertEquals(0f, tremor.tangent(0f), 0f)
        assertEquals(0f, tremor.tangent(1f), 0f)
        assertTrue(tremor.normalAmplitudePx <= CursorTremor.MAX_NORMAL_DP * density + 1e-4f)
        assertTrue(tremor.tangentAmplitudePx <= CursorTremor.MAX_TANGENT_DP * density + 1e-4f)
        for (i in 0..1000) {
            val u = i / 1000f
            assertTrue(abs(tremor.normal(u)) <= tremor.normalAmplitudePx + 1e-3f)
            assertTrue(abs(tremor.tangent(u)) <= tremor.tangentAmplitudePx + 1e-3f)
        }
        // Butter-smooth: continuous at fine resolution and no frame-to-frame jump at 120 Hz.
        var prevN = tremor.normal(0f)
        var prevT = tremor.tangent(0f)
        for (i in 1..1000) {
            val n = tremor.normal(i / 1000f)
            val t = tremor.tangent(i / 1000f)
            assertTrue(abs(n - prevN) < tremor.normalAmplitudePx * 0.04f)
            assertTrue(abs(t - prevT) < tremor.tangentAmplitudePx * 0.04f + 1e-4f)
            prevN = n
            prevT = t
        }
        var lastN = tremor.normal(0f)
        var lastT = tremor.tangent(0f)
        for (frame in 1..84) {
            val u = CursorMotion.ease(frame / 84f)
            val n = tremor.normal(u)
            val t = tremor.tangent(u)
            assertTrue(abs(n - lastN) < tremor.normalAmplitudePx * 0.5f)
            assertTrue(abs(t - lastT) < tremor.tangentAmplitudePx * 0.5f + 1e-4f)
            lastN = n
            lastT = t
        }
    }

    @Test fun tremorIsDeterministicPerStrokeAndAmplitudeIsCapped() {
        val a = CursorTremor().apply { configure(42, 600L, 800f, 3f) }
        val b = CursorTremor().apply { configure(42, 600L, 800f, 3f) }
        val c = CursorTremor().apply { configure(43, 600L, 800f, 3f) }
        var differs = false
        for (i in 1..99) {
            val u = i / 100f
            assertEquals(a.normal(u), b.normal(u), 0f)
            assertEquals(a.tangent(u), b.tangent(u), 0f)
            if (a.normal(u) != c.normal(u)) differs = true
        }
        assertTrue(differs)
        assertTrue(CursorTremor.normalAmplitudeDp(0f) in 0.3f..0.5f)
        assertEquals(CursorTremor.MAX_NORMAL_DP, CursorTremor.normalAmplitudeDp(5000f), 0f)
        assertTrue(CursorTremor.tangentAmplitudeDp(5000f) <= CursorTremor.MAX_TANGENT_DP)
        assertEquals(0f, CursorTremor.envelope(0f), 0f)
        assertEquals(0f, CursorTremor.envelope(1f), 0f)
        assertEquals(1f, CursorTremor.envelope(0.5f), 1e-4f)
    }

    @Test fun composedGlideHitsStartAndTargetExactly() {
        // Same composition the pointer applies per frame.
        val startX = 120f; val startY = 400f
        val endX = 1500f; val endY = 2100f
        val duration = 700L
        val dist = hypot(endX - startX, endY - startY)
        val trem = CursorTremor().apply { configure(CursorMotion.seed(startX, startY, endX, endY, duration), duration, dist, 3f) }
        val path = CursorPath().apply { set(startX, startY, endX, endY, CursorMotion.arc(dist, 44f * 3f), 1f) }
        val ux = (endX - startX) / dist
        val uy = (endY - startY) / dist
        fun pos(t: Float): Pair<Float, Float> {
            val e = CursorMotion.ease(t)
            val n = trem.normal(e)
            val tg = trem.tangent(e)
            return path.x(e) + (-uy) * n + ux * tg to path.y(e) + ux * n + uy * tg
        }
        val first = pos(0f)
        assertEquals(startX, first.first, 1e-3f)
        assertEquals(startY, first.second, 1e-3f)
        val last = pos(1f)
        assertEquals(endX, last.first, 1e-3f)
        assertEquals(endY, last.second, 1e-3f)
    }
}
