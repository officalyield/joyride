package inc.`fun`.joyride.live

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToLong
import kotlin.math.sin

/**
 * Pure gesture geometry for v7 tools (drag, draw_strokes, pinch, double_tap).
 *
 * No Android classes are referenced so everything here is unit-testable on the JVM.
 * All coordinates are normalized 0..1000 on the full screen unless a function says "px".
 */
internal object GestureGeometry {
    data class Pt(val x: Double, val y: Double)

    data class DrawStroke(val points: List<Pt>, val durationMs: Long, val holdMs: Long)

    data class ParsedStrokes(
        val strokes: List<DrawStroke>,
        val droppedStrokes: Int = 0,
        val truncatedPoints: Int = 0,
        val invalidPoints: Int = 0,
    )

    const val COORD_MAX = 1000.0
    const val MAX_STROKES = 12
    const val MAX_POINTS_PER_STROKE = 120
    const val MIN_STROKE_MS = 50L
    const val MAX_STROKE_MS = 5000L
    const val MAX_STROKE_HOLD_MS = 2000L

    /** One tap in a double-tap gesture. */
    const val TAP_MS = 45L
    const val MIN_TAP_INTERVAL_MS = 40
    const val MAX_TAP_INTERVAL_MS = 300
    const val DEFAULT_TAP_INTERVAL_MS = 100

    /** Smoothstep: gentle acceleration and deceleration (used for drag and pinch spacing). */
    fun easeInOut(t: Double): Double {
        val x = t.coerceIn(0.0, 1.0)
        return x * x * (3.0 - 2.0 * x)
    }

    /**
     * Straight drag trajectory sampled with smooth ease-in/out spacing so touch injection feels like
     * a real finger grab → glide → release. Endpoints are exact.
     */
    fun dragSamples(x1: Double, y1: Double, x2: Double, y2: Double, steps: Int = 24): List<Pt> {
        val n = steps.coerceIn(2, 128)
        val out = ArrayList<Pt>(n + 1)
        for (i in 0..n) {
            val t = easeInOut(i.toDouble() / n)
            out.add(Pt(x1 + (x2 - x1) * t, y1 + (y2 - y1) * t))
        }
        out[0] = Pt(x1, y1)
        out[n] = Pt(x2, y2)
        return out
    }

    fun pathLength(points: List<Pt>): Double {
        var len = 0.0
        for (i in 1 until points.size) {
            len += hypot(points[i].x - points[i - 1].x, points[i].y - points[i - 1].y)
        }
        return len
    }

    /** Default duration for a freehand stroke, scaled by its normalized length. */
    fun defaultStrokeDurationMs(points: List<Pt>): Long {
        val len = pathLength(points)
        return (140.0 + len * 1.5).roundToLong().coerceIn(120L, 4000L)
    }

    private fun parsePoint(item: Any?): Pt? {
        val x: Double
        val y: Double
        when (item) {
            is JSONArray -> {
                if (item.length() < 2) return null
                x = item.optDouble(0, Double.NaN)
                y = item.optDouble(1, Double.NaN)
            }
            is JSONObject -> {
                x = item.optDouble("x", Double.NaN)
                y = item.optDouble("y", Double.NaN)
            }
            else -> return null
        }
        if (!x.isFinite() || !y.isFinite()) return null
        return Pt(x.coerceIn(0.0, COORD_MAX), y.coerceIn(0.0, COORD_MAX))
    }

    private fun longArg(raw: Any?, default: Long, min: Long, max: Long): Long {
        val value = when (raw) {
            is Number -> raw.toDouble()
            is String -> raw.trim().toDoubleOrNull()
            else -> null
        }
        if (value == null || !value.isFinite()) return default
        return value.roundToLong().coerceIn(min, max)
    }

    fun parseDrawStrokes(args: JSONObject): ParsedStrokes = parseDrawStrokes(args.optJSONArray("strokes"))

    /**
     * Parses `strokes: [{ points: [[x,y], ...], duration_ms?, hold_ms? }]` defensively:
     * accepts `[x,y]` pairs or `{x,y}` objects, clamps coordinates to 0..1000, caps 12 strokes and
     * 120 points per stroke, and skips invalid points. A single-point stroke is a valid dot.
     */
    fun parseDrawStrokes(raw: JSONArray?): ParsedStrokes {
        if (raw == null) return ParsedStrokes(emptyList())
        val strokes = ArrayList<DrawStroke>()
        var dropped = 0
        var truncated = 0
        var invalid = 0
        for (i in 0 until raw.length()) {
            if (strokes.size >= MAX_STROKES) {
                dropped++
                continue
            }
            val obj = raw.optJSONObject(i)
            val ptsArr = obj?.optJSONArray("points") ?: raw.optJSONArray(i)
            if (ptsArr == null) {
                dropped++
                continue
            }
            val pts = ArrayList<Pt>()
            for (j in 0 until ptsArr.length()) {
                if (pts.size >= MAX_POINTS_PER_STROKE) {
                    truncated++
                    continue
                }
                val p = parsePoint(ptsArr.opt(j))
                if (p == null) {
                    invalid++
                    continue
                }
                pts.add(p)
            }
            if (pts.isEmpty()) {
                dropped++
                continue
            }
            val duration = longArg(obj?.opt("duration_ms"), defaultStrokeDurationMs(pts), MIN_STROKE_MS, MAX_STROKE_MS)
            val hold = longArg(obj?.opt("hold_ms"), 0L, 0L, MAX_STROKE_HOLD_MS)
            strokes.add(DrawStroke(pts, duration, hold))
        }
        return ParsedStrokes(strokes, dropped, truncated, invalid)
    }

    private fun quadPoint(p0: Pt, ctrl: Pt, p1: Pt, t: Double): Pt {
        val u = 1.0 - t
        return Pt(
            u * u * p0.x + 2.0 * u * t * ctrl.x + t * t * p1.x,
            u * u * p0.y + 2.0 * u * t * ctrl.y + t * t * p1.y,
        )
    }

    /**
     * Dense polyline of the quadratic-Bezier midpoint smoothing used for the real stroke Path:
     *   n == 1: the dot itself
     *   n == 2: straight segment
     *   n >= 3: p0 → quad(control p1 → mid(p1,p2)) → … → quad(control p_last → p_last)
     * The emulated Android Path (moveTo/quadTo) uses the exact same anchors, so the cursor trace
     * and the injected touch path match.
     */
    fun smoothSamples(points: List<Pt>, samplesPerSegment: Int = 8): List<Pt> {
        if (points.isEmpty()) return emptyList()
        if (points.size == 1) return listOf(points[0])
        val seg = samplesPerSegment.coerceIn(2, 32)
        val out = ArrayList<Pt>()
        out.add(points[0])
        if (points.size == 2) {
            for (i in 1..seg) {
                val t = i.toDouble() / seg
                out.add(Pt(points[0].x + (points[1].x - points[0].x) * t, points[0].y + (points[1].y - points[0].y) * t))
            }
            return out
        }
        var cur = points[0]
        for (i in 1 until points.size - 1) {
            val ctrl = points[i]
            val next = points[i + 1]
            val end = Pt((ctrl.x + next.x) / 2.0, (ctrl.y + next.y) / 2.0)
            for (s in 1..seg) out.add(quadPoint(cur, ctrl, end, s.toDouble() / seg))
            cur = end
        }
        val last = points.last()
        for (s in 1..seg) out.add(quadPoint(cur, last, last, s.toDouble() / seg))
        out[out.size - 1] = last
        return out
    }

    data class PinchPlan(
        val fingerA: List<Pt>,
        val fingerB: List<Pt>,
        val startCenter: Pt,
        val endCenter: Pt,
    )

    /**
     * Two-finger pinch / zoom / rotate / pan plan in any isotropic coordinate space (the executor
     * passes screen px).
     *  - finger A starts at angle -rotate/2, finger B at +rotate/2, both finish at +rotate/2 / -…
     *    i.e. the A→B vector rotates by exactly [rotateDeg]. Positive = clockwise on screen (y down).
     *  - distance(A,B) interpolates startDistance → endDistance.
     *  - midpoint interpolates center → center + (panDx, panDy).
     */
    fun pinchPlan(
        centerX: Double,
        centerY: Double,
        startDistance: Double,
        endDistance: Double,
        rotateDeg: Double = 0.0,
        panDx: Double = 0.0,
        panDy: Double = 0.0,
        steps: Int = 24,
    ): PinchPlan {
        val n = steps.coerceIn(2, 128)
        val d0 = startDistance.coerceAtLeast(0.0)
        val d1 = endDistance.coerceAtLeast(0.0)
        val halfRot = Math.toRadians(rotateDeg) / 2.0
        val startAngle = -halfRot
        val endAngle = halfRot
        val endCx = centerX + panDx
        val endCy = centerY + panDy
        val a = ArrayList<Pt>(n + 1)
        val b = ArrayList<Pt>(n + 1)
        for (i in 0..n) {
            val t = easeInOut(i.toDouble() / n)
            val cx = centerX + (endCx - centerX) * t
            val cy = centerY + (endCy - centerY) * t
            val dist = d0 + (d1 - d0) * t
            val ang = startAngle + (endAngle - startAngle) * t
            val ux = cos(ang)
            val uy = sin(ang)
            val half = dist / 2.0
            a.add(Pt(cx - ux * half, cy - uy * half))
            b.add(Pt(cx + ux * half, cy + uy * half))
        }
        return PinchPlan(a, b, Pt(centerX, centerY), Pt(endCx, endCy))
    }

    data class DoubleTapTiming(
        val firstDurationMs: Long,
        val secondStartMs: Long,
        val secondDurationMs: Long,
        val totalMs: Long,
        val intervalMs: Int,
    )

    /** Two clean taps: tap 1 at t=0..45 ms, tap 2 starts 45 + interval ms later. */
    fun doubleTapTiming(intervalMs: Int): DoubleTapTiming {
        val interval = intervalMs.coerceIn(MIN_TAP_INTERVAL_MS, MAX_TAP_INTERVAL_MS)
        val secondStart = TAP_MS + interval
        return DoubleTapTiming(TAP_MS, secondStart, TAP_MS, secondStart + TAP_MS, interval)
    }
}
