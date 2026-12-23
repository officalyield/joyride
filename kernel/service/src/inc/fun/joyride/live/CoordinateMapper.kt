package inc.`fun`.joyride.live

import kotlin.math.roundToInt

/**
 * One coordinate space between Gemini and Android:
 *  - Vision and the accessibility tree both speak normalized 0..1000 (x right, y down),
 *    the same convention Gemini uses for UI grounding.
 *  - Android gestures need screen pixels.
 */
object CoordinateMapper {
    const val MAX = 1000

    fun toPixels(x: Double, y: Double, width: Int, height: Int): IntArray {
        if (width <= 0 || height <= 0) return intArrayOf(0, 0)
        val nx = if (x.isNaN()) 0.0 else x.coerceIn(0.0, MAX.toDouble())
        val ny = if (y.isNaN()) 0.0 else y.coerceIn(0.0, MAX.toDouble())
        val px = ((nx / MAX) * (width - 1)).roundToInt().coerceIn(0, width - 1)
        val py = ((ny / MAX) * (height - 1)).roundToInt().coerceIn(0, height - 1)
        return intArrayOf(px, py)
    }

    fun toNormalized(px: Int, py: Int, width: Int, height: Int): IntArray {
        if (width <= 1 || height <= 1) return intArrayOf(0, 0)
        val nx = ((px.coerceIn(0, width - 1).toDouble() / (width - 1)) * MAX).roundToInt().coerceIn(0, MAX)
        val ny = ((py.coerceIn(0, height - 1).toDouble() / (height - 1)) * MAX).roundToInt().coerceIn(0, MAX)
        return intArrayOf(nx, ny)
    }
}
