package inc.`fun`.joyride.skydive

import kotlin.math.PI
import kotlin.math.hypot
import kotlin.math.roundToLong
import kotlin.math.sin

/**
 * Pure motion math for the cursor: comfortable human-paced glide durations, a gentle hand-like
 * ease curve and a subtle quadratic arc. Kept free of Android types so it can be unit tested.
 */
internal object CursorMotion {
    /** A short hop still takes a visible moment: never a 100 ms teleport. */
    const val MIN_GLIDE_MS = 380L
    /** A full-screen diagonal crossing. */
    const val MAX_GLIDE_MS = 820L
    /** Upper bound for gesture-synced travel (long swipes). */
    const val MAX_TRAVEL_MS = 1200L
    /** Brief settle on the target before the press starts, like a hand slowing to aim. */
    const val HOVER_MS = 80L
    const val PRESS_DIP_MS = 70L
    const val PRESS_SPRING_MS = 180L
    const val FADE_IN_MS = 180L
    const val FADE_OUT_MS = 220L

    /** Distance-scaled glide time: 0 px stays put, short hops ~380 ms, full diagonal ~820 ms. */
    fun glideMs(dist: Float, diagonal: Float): Long {
        if (!dist.isFinite() || dist <= 0f) return 0L
        val ratio = (dist / diagonal.coerceAtLeast(1f)).coerceIn(0f, 1f)
        return MIN_GLIDE_MS + ((MAX_GLIDE_MS - MIN_GLIDE_MS) * ratio).roundToLong()
    }

    /**
     * Human hand curve (cubic-bezier 0.4, 0, 0.15, 1): smooth take-off, peak speed early and a
     * long gentle deceleration as the tip approaches the target.
     */
    fun ease(t: Float): Float {
        val x = t.coerceIn(0f, 1f)
        if (x == 0f || x == 1f) return x
        var u = x
        repeat(6) {
            val dx = cubicSlope(u, .4f, .15f)
            if (dx > 1e-4f) u = (u - (cubicValue(u, .4f, .15f) - x) / dx).coerceIn(0f, 1f)
        }
        return cubicValue(u, 0f, 1f).coerceIn(0f, 1f)
    }

    private fun cubicValue(u: Float, p1: Float, p2: Float): Float {
        val v = 1f - u
        return 3f * v * v * u * p1 + 3f * v * u * u * p2 + u * u * u
    }

    private fun cubicSlope(u: Float, p1: Float, p2: Float): Float {
        val v = 1f - u
        return 3f * v * v * p1 + 6f * v * u * (p2 - p1) + 3f * u * u * (1f - p2)
    }

    /** Subtle arc offset of the quadratic control point, scaled with distance and capped. */
    fun arc(dist: Float, maxArc: Float): Float = minOf(dist * .16f, maxArc)

    /** Deterministic phase seed from the stroke geometry, so the same move always trembles the same. */
    fun seed(startX: Float, startY: Float, endX: Float, endY: Float, durationMs: Long): Int {
        var h = 17
        h = 31 * h + startX.toBits()
        h = 31 * h + startY.toBits()
        h = 31 * h + endX.toBits()
        h = 31 * h + endY.toBits()
        h = 31 * h + (durationMs xor (durationMs ushr 32)).toInt()
        return h
    }
}

/**
 * Mathematically grounded, imperceptible hand micro-tremor.
 *
 * A band-limited superposition of three incommensurate low-frequency sine waves drifts the tip a
 * hair along the path normal and tangent. A sin(pi*u) bell pinches the amplitude to exactly zero
 * at the start (u=0) and at the target (u=1), so it never misses a button; every phase is seeded
 * from the stroke itself, so the drift is deterministic with zero frame-to-frame noise.
 */
internal class CursorTremor {
    companion object {
        /** Tightly capped physiological amplitude: butter-smooth hand motion, never visible shaking. */
        const val MAX_NORMAL_DP = 1.1f
        const val MAX_TANGENT_DP = 0.44f
        private val NORMAL_WEIGHT = floatArrayOf(.62f, .26f, .12f)
        private val NORMAL_FREQ = floatArrayOf(1.05f, 1.9f, 3.2f)
        private val TANGENT_WEIGHT = floatArrayOf(.55f, .3f, .15f)
        private val TANGENT_FREQ = floatArrayOf(.8f, 1.55f, 2.7f)
        private const val TWO_PI = (2.0 * PI).toFloat()

        fun envelope(u: Float): Float = if (u <= 0f || u >= 1f) 0f else sin(PI.toFloat() * u)

        fun normalAmplitudeDp(distanceDp: Float): Float =
            (0.35f + 0.75f * (distanceDp / 900f).coerceIn(0f, 1f)).coerceAtMost(MAX_NORMAL_DP)

        fun tangentAmplitudeDp(distanceDp: Float): Float =
            (normalAmplitudeDp(distanceDp) * .4f).coerceAtMost(MAX_TANGENT_DP)
    }

    private val normalPhase = FloatArray(3)
    private val tangentPhase = FloatArray(3)
    private var normalAmpPx = 0f
    private var tangentAmpPx = 0f
    private var durationMs = 1f

    val normalAmplitudePx get() = normalAmpPx
    val tangentAmplitudePx get() = tangentAmpPx

    fun configure(seed: Int, durationMs: Long, distancePx: Float, density: Float) {
        this.durationMs = durationMs.coerceAtLeast(1L).toFloat()
        val distanceDp = distancePx / density.coerceAtLeast(.01f)
        normalAmpPx = normalAmplitudeDp(distanceDp) * density
        tangentAmpPx = tangentAmplitudeDp(distanceDp) * density
        var state = (seed * 0x9E3779B1.toInt()) xor 0x5F356495
        if (state == 0) state = 0x6D2B79F5
        fun nextPhase(): Float {
            state = state xor (state shl 13)
            state = state xor (state ushr 17)
            state = state xor (state shl 5)
            return (state and 0xFFFF) / 65536f * TWO_PI
        }
        for (i in 0 until 3) {
            normalPhase[i] = nextPhase()
            tangentPhase[i] = nextPhase()
        }
    }

    /** Normal-direction displacement in px at eased progress u (exactly 0 at u=0 and u=1). */
    fun normal(u: Float): Float = wave(u, normalAmpPx, NORMAL_WEIGHT, NORMAL_FREQ, normalPhase)

    /** Travel-direction displacement in px at eased progress u (exactly 0 at u=0 and u=1). */
    fun tangent(u: Float): Float = wave(u, tangentAmpPx, TANGENT_WEIGHT, TANGENT_FREQ, tangentPhase)

    private fun wave(u: Float, amplitudePx: Float, weight: FloatArray, freq: FloatArray, phase: FloatArray): Float {
        val env = envelope(u)
        if (env == 0f || amplitudePx == 0f) return 0f
        val t = u * durationMs / 1000f
        var sum = 0f
        for (i in weight.indices) sum += weight[i] * sin(TWO_PI * freq[i] * t + phase[i])
        return env * amplitudePx * sum
    }
}

/** Mutable quadratic Bezier path in screen pixels; no allocations per frame. */
internal class CursorPath {
    private var x0 = 0f
    private var y0 = 0f
    private var cx = 0f
    private var cy = 0f
    private var x1 = 0f
    private var y1 = 0f

    fun set(startX: Float, startY: Float, endX: Float, endY: Float, arc: Float, side: Float) {
        x0 = startX
        y0 = startY
        x1 = endX
        y1 = endY
        val dx = endX - startX
        val dy = endY - startY
        val dist = hypot(dx, dy)
        if (dist < 0.001f) {
            cx = startX
            cy = startY
            return
        }
        // Control point sits perpendicular from the midpoint, so the path bows by arc/2 at its apex.
        cx = (startX + endX) / 2f + (-dy / dist) * side * arc
        cy = (startY + endY) / 2f + (dx / dist) * side * arc
    }

    fun x(t: Float): Float {
        val u = 1f - t
        return u * u * x0 + 2f * u * t * cx + t * t * x1
    }

    fun y(t: Float): Float {
        val u = 1f - t
        return u * u * y0 + 2f * u * t * cy + t * t * y1
    }
}
