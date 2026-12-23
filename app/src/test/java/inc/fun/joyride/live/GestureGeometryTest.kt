package inc.`fun`.joyride.live

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot

class GestureGeometryTest {
    @Test fun dragSamplesKeepExactEndpointsAndEasedSpacing() {
        val pts = GestureGeometry.dragSamples(100.0, 200.0, 900.0, 800.0, steps = 20)
        assertEquals(21, pts.size)
        assertEquals(GestureGeometry.Pt(100.0, 200.0), pts.first())
        assertEquals(GestureGeometry.Pt(900.0, 800.0), pts.last())
        // Symmetric ease: the middle sample is the straight-line midpoint.
        assertEquals(500.0, pts[10].x, 0.001)
        assertEquals(500.0, pts[10].y, 0.001)
        // Ease-in → the first step is much shorter than a middle step.
        val firstStep = hypot(pts[1].x - pts[0].x, pts[1].y - pts[0].y)
        val midStep = hypot(pts[11].x - pts[10].x, pts[11].y - pts[10].y)
        assertTrue(firstStep < midStep * 0.5f)
        // Monotonic progress and collinear.
        for (i in 1 until pts.size) {
            assertTrue(pts[i].x >= pts[i - 1].x)
            assertTrue(pts[i].y >= pts[i - 1].y)
            assertTrue(abs((pts[i].y - 200.0) / 600.0 - (pts[i].x - 100.0) / 800.0) < 1e-6)
        }
    }

    @Test fun parseDrawStrokesValidatesClampsAndCaps() {
        val longPoints = JSONArray()
        for (i in 0 until 150) longPoints.put(JSONArray().put(100 + i).put(50))
        val strokesJson = JSONArray()
        // stroke 0: mixed [x,y] and {x,y}, out-of-range coords clamp, invalid points skipped.
        strokesJson.put(
            JSONObject().put(
                "points",
                JSONArray()
                    .put(JSONArray().put(-50).put(1500))
                    .put(JSONObject().put("x", 500).put("y", 250))
                    .put(JSONArray().put(1500).put(-99))
                    .put(JSONArray().put("bogus").put(10))
                    .put(JSONArray().put(10)),
            ).put("duration_ms", 99999).put("hold_ms", 9999),
        )
        // stroke 1: >120 points → truncated.
        strokesJson.put(JSONObject().put("points", longPoints))
        // stroke 2: all-invalid → dropped.
        strokesJson.put(JSONObject().put("points", JSONArray().put(JSONArray().put("x").put("y"))))
        // 12 more strokes → total kept capped at 12 (10 of these kept, 2 overflow dropped).
        for (i in 0 until 12) {
            strokesJson.put(
                JSONObject().put("points", JSONArray().put(JSONArray().put(10).put(10)).put(JSONArray().put(20).put(20))),
            )
        }
        val parsed = GestureGeometry.parseDrawStrokes(JSONObject().put("strokes", strokesJson))
        assertEquals(GestureGeometry.MAX_STROKES, parsed.strokes.size)
        assertEquals(3, parsed.droppedStrokes)
        assertEquals(3, parsed.invalidPoints)
        val first = parsed.strokes[0]
        assertEquals(3, first.points.size)
        assertEquals(GestureGeometry.Pt(0.0, 1000.0), first.points[0])
        assertEquals(GestureGeometry.Pt(500.0, 250.0), first.points[1])
        assertEquals(GestureGeometry.Pt(1000.0, 0.0), first.points[2])
        assertEquals(5000L, first.durationMs)
        assertEquals(2000L, first.holdMs)
        val second = parsed.strokes[1]
        assertEquals(120, second.points.size)
        assertEquals(30, parsed.truncatedPoints)
        assertTrue(second.durationMs in GestureGeometry.MIN_STROKE_MS..GestureGeometry.MAX_STROKE_MS)
        assertEquals(0L, second.holdMs)
    }

    @Test fun parseDrawStrokesHandlesMissingAndEmptyInput() {
        assertEquals(0, GestureGeometry.parseDrawStrokes(JSONObject()).strokes.size)
        assertEquals(0, GestureGeometry.parseDrawStrokes(JSONObject().put("strokes", JSONArray())).strokes.size)
        // A single point is a valid dot stroke; default duration is bounded.
        val dot = GestureGeometry.parseDrawStrokes(
            JSONObject().put("strokes", JSONArray().put(JSONObject().put("points", JSONArray().put(JSONArray().put(500).put(500))))),
        )
        assertEquals(1, dot.strokes.size)
        assertEquals(1, dot.strokes[0].points.size)
        assertTrue(dot.strokes[0].durationMs in 120..4000)
        // Duration clamps to the 50..5000 range.
        val short = GestureGeometry.parseDrawStrokes(
            JSONObject().put(
                "strokes",
                JSONArray().put(
                    JSONObject().put("points", JSONArray().put(JSONArray().put(0).put(0)).put(JSONArray().put(5).put(5)))
                        .put("duration_ms", 1),
                ),
            ),
        )
        assertEquals(GestureGeometry.MIN_STROKE_MS, short.strokes[0].durationMs)
    }

    @Test fun smoothSamplesPreserveEndpointsAndMidpointAnchors() {
        val pts = listOf(
            GestureGeometry.Pt(0.0, 0.0),
            GestureGeometry.Pt(100.0, 0.0),
            GestureGeometry.Pt(100.0, 100.0),
            GestureGeometry.Pt(200.0, 100.0),
        )
        val samples = GestureGeometry.smoothSamples(pts, samplesPerSegment = 8)
        assertEquals(pts.first(), samples.first())
        assertEquals(pts.last(), samples.last())
        // First quad ends exactly at mid(p1,p2) = (100, 50).
        assertTrue(samples.any { abs(it.x - 100.0) < 1e-6 && abs(it.y - 50.0) < 1e-6 })
        // Curve cuts the corner instead of going through control point p1=(100,0).
        assertTrue(samples.none { abs(it.x - 100.0) < 1e-6 && abs(it.y - 0.0) < 1e-6 && it != pts.first() })
        // 1-point dot and 2-point straight line.
        assertEquals(1, GestureGeometry.smoothSamples(listOf(GestureGeometry.Pt(7.0, 7.0))).size)
        val line = GestureGeometry.smoothSamples(listOf(GestureGeometry.Pt(0.0, 0.0), GestureGeometry.Pt(10.0, 10.0)), 4)
        assertEquals(5, line.size)
        assertEquals(GestureGeometry.Pt(5.0, 5.0), line[2])
        // Quad sample helper is the exact quadratic Bezier.
        val q = GestureGeometry.smoothSamples(
            listOf(GestureGeometry.Pt(0.0, 0.0), GestureGeometry.Pt(10.0, 10.0), GestureGeometry.Pt(20.0, 0.0)),
            2,
        )
        assertEquals(GestureGeometry.Pt(0.0, 0.0), q.first())
        assertEquals(GestureGeometry.Pt(20.0, 0.0), q.last())
        // Midpoint anchor = assertTrue contains (15,5)
        assertTrue(q.any { abs(it.x - 15.0) < 1e-6 && abs(it.y - 5.0) < 1e-6 })
    }

    @Test fun pinchPlanZoomRotatePan() {
        val zoom = GestureGeometry.pinchPlan(500.0, 500.0, 200.0, 400.0, steps = 24)
        assertEquals(25, zoom.fingerA.size)
        assertEquals(25, zoom.fingerB.size)
        assertEquals(GestureGeometry.Pt(400.0, 500.0), zoom.fingerA.first())
        assertEquals(GestureGeometry.Pt(600.0, 500.0), zoom.fingerB.first())
        assertEquals(GestureGeometry.Pt(300.0, 500.0), zoom.fingerA.last())
        assertEquals(GestureGeometry.Pt(700.0, 500.0), zoom.fingerB.last())
        assertEquals(200.0, dist(zoom.fingerA.first(), zoom.fingerB.first()), 1e-9)
        assertEquals(400.0, dist(zoom.fingerA.last(), zoom.fingerB.last()), 1e-9)

        // Two-finger pan moves the midpoint by exactly (panDx, panDy).
        val pan = GestureGeometry.pinchPlan(500.0, 500.0, 200.0, 200.0, panDx = 50.0, panDy = -30.0)
        assertEquals(550.0, (pan.fingerA.last().x + pan.fingerB.last().x) / 2.0, 1e-9)
        assertEquals(470.0, (pan.fingerA.last().y + pan.fingerB.last().y) / 2.0, 1e-9)
        assertEquals(GestureGeometry.Pt(500.0, 500.0), pan.startCenter)
        assertEquals(GestureGeometry.Pt(550.0, 470.0), pan.endCenter)

        // Rotation: A→B vector rotates by exactly rotateDeg (positive = clockwise, y down).
        val rot = GestureGeometry.pinchPlan(500.0, 500.0, 200.0, 200.0, rotateDeg = 90.0)
        val v0x = rot.fingerB.first().x - rot.fingerA.first().x
        val v0y = rot.fingerB.first().y - rot.fingerA.first().y
        val v1x = rot.fingerB.last().x - rot.fingerA.last().x
        val v1y = rot.fingerB.last().y - rot.fingerA.last().y
        assertEquals(200.0, hypot(v0x, v0y), 1e-9)
        assertEquals(200.0, hypot(v1x, v1y), 1e-9)
        val deltaDeg = Math.toDegrees(atan2(v1y, v1x) - atan2(v0y, v0x))
        assertEquals(90.0, deltaDeg, 1e-6)
        // Positive cross product in y-down screen space = clockwise.
        assertTrue(v0x * v1y - v0y * v1x > 0.0)
        // Symmetric ±45° start/end, midpoint vector is along +x.
        assertEquals(0.0, rot.fingerB[12].y - rot.fingerA[12].y, 1e-6)
        assertEquals(200.0, rot.fingerB[12].x - rot.fingerA[12].x, 1e-6)
    }

    @Test fun doubleTapTimingClampsInterval() {
        val t = GestureGeometry.doubleTapTiming(100)
        assertEquals(100, t.intervalMs)
        assertEquals(GestureGeometry.TAP_MS, t.firstDurationMs)
        assertEquals(GestureGeometry.TAP_MS + 100L, t.secondStartMs)
        assertEquals(t.secondStartMs + t.secondDurationMs, t.totalMs)
        assertEquals(40, GestureGeometry.doubleTapTiming(1).intervalMs)
        assertEquals(300, GestureGeometry.doubleTapTiming(9999).intervalMs)
        assertEquals(GestureGeometry.TAP_MS + 300L, GestureGeometry.doubleTapTiming(9999).secondStartMs)
    }

    private fun dist(a: GestureGeometry.Pt, b: GestureGeometry.Pt): Double = hypot(b.x - a.x, b.y - a.y)
}
