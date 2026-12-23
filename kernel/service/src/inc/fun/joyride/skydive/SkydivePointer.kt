package inc.`fun`.joyride.skydive

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.*
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import inc.`fun`.joyride.R
import kotlin.math.hypot
import kotlin.math.roundToInt

/** The cursor tip, pulse and injected touch all share the same screen coordinate.
 * Only the images move. Gesture delivery never waits for an animation. Main thread only. */
internal class SkydivePointer(context: Context) : FrameLayout(context) {
    private val d = resources.displayMetrics.density
    private val main = Handler(Looper.getMainLooper())
    private val ink = 0xff161522.toInt()
    // A visual position only. Input authorization and gesture coordinates belong to the current window.
    private var available = false
    private var greeting: SkydiveAnnouncement? = null
    private var greetingPending = false
    private var connecting = false
    private var shown = false

    // Live visual position of the cursor tip (local px) + the running glide. Never teleport: a new
    // target starts from wherever the tip currently is on screen, mid-flight included.
    private var currentX = Float.NaN
    private var currentY = Float.NaN
    private var glide: ValueAnimator? = null
    private var glideSide = 1f
    private val path = CursorPath()
    private val tremor = CursorTremor()
    private var unitX = 0f
    private var unitY = 0f
    private var pendingPress: Runnable? = null
    private var pressSeq = 0

    // The rounded tip of the rendered cursor is at (4, 4) inside its 44 dp box.
    private val cursor = ImageView(context).apply {
        setImageResource(R.drawable.cursor)
        alpha = 0f
        setLayerType(LAYER_TYPE_SOFTWARE, Paint().apply {
            setShadowLayer(2.5f*d, 0f, 1f*d, 0xbd10142c.toInt())
        })
    }
    // Animate only rotation, around the tip. Gliding and pressing own translation and scale.
    private val idle = CursorIdle()
    private val rocking = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = CursorIdle.PERIOD_MS
        repeatCount = ValueAnimator.INFINITE
        addUpdateListener { cursor.rotation = idle.angle(it.currentPlayTime) }
    }
    private val pulse = object : View(context) {
        private val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        override fun onDraw(canvas: Canvas) {
            pen.color = ink
            pen.strokeWidth = 5 * d
            canvas.drawCircle(width/2f, height/2f, 27*d, pen)
            pen.color = Color.WHITE
            pen.strokeWidth = 3 * d
            canvas.drawCircle(width/2f, height/2f, 27*d, pen)
        }
    }
    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        clipChildren = false // Let the greeting's shadow extend beyond the text view.
        // Touch coordinates and the parked cursor are measured from the left edge.
        layoutDirection = LAYOUT_DIRECTION_LTR
        addView(pulse, (62*d).toInt(), (62*d).toInt())
        addView(cursor, (44*d).toInt(), (44*d).toInt())
        cursor.pivotX = 4 * d
        cursor.pivotY = 4 * d
        pulse.alpha = 0f
        stopIdle()
    }

    private fun prepareBubble() {
        if (greeting != null) return
        greeting = SkydiveAnnouncement(context, GREETING_MS, besideCursor = true).apply {
            // Keep the moving tip in front. A separate alpha layer would clip the soft shadow.
            translationZ = -1f
            forceHasOverlappingRendering(false)
        }
        addView(greeting, LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.START).apply {
            rightMargin = (12*d).roundToInt()
        })
    }

    fun connecting() {
        prepareBubble()
        connecting = true
        greetingPending = true
        showIfReady()
    }

    fun greet() {
        if (greeting != null && !connecting) return
        prepareBubble()
        connecting = false
        greetingPending = true
        if (!available) targetChanged(false) else showIfReady()
    }

    fun finishConnecting() {
        connecting = false
        dismissGreeting()
        if (!available) targetChanged(false)
    }

    fun dismissGreeting() {
        greetingPending = false
        greeting?.fadeOut()
    }

    fun targetChanged(available: Boolean) {
        this.available = available
        pulse.animate().cancel()
        pulse.alpha = 0f
        if (available || connecting) {
            showIfReady()
        } else {
            greeting?.dismiss()
            cancelGlide()
            cancelPendingPress()
            if (shown) {
                shown = false
                // Linger, then fade out gently instead of vanishing mid-tap. The last position is
                // kept so the next appearance continues from where Joy was, never a teleport.
                cursor.animate().cancel()
                cursor.animate().alpha(0f).setDuration(CursorMotion.FADE_OUT_MS)
                    .setInterpolator(DecelerateInterpolator()).start()
            }
            stopIdle()
        }
    }

    private fun stopIdle() {
        rocking.cancel()
        cursor.rotation = 0f
        idle.reset()
    }

    override fun onDetachedFromWindow() {
        cancelGlide()
        cancelPendingPress()
        stopIdle()
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (oldw > 0 && oldh > 0) {
            cancelGlide()
            cancelPendingPress()
            cursor.animate().cancel()
            cursor.alpha = 0f
            shown = false
            currentX = Float.NaN
            currentY = Float.NaN
            if (connecting) greetingPending = true else dismissGreeting()
        }
        showIfReady()
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        val bubble = greeting ?: return
        if (bubble.visibility == VISIBLE) {
            // Align the middle of the bubble with Joy's eyes, including wrapped text.
            val top = (cursor.y + 17*d - bubble.height / 2f).roundToInt()
            bubble.offsetTopAndBottom(top - bubble.top)
        }
    }

    /** Park Joy just left of center, with the eyes one-third down the screen. */
    private fun parkAtRest() {
        currentX = width * .38f - cursor.measuredWidth / 2f + cursor.pivotX
        currentY = height / 3f - 17*d + cursor.pivotY
        applyPosition(currentX, currentY)
    }

    /** Bring Joy on screen with a gentle fade where it rests (or last lingered) — never a jump from (0,0). */
    private fun revealCursor() {
        if (shown) return
        shown = true
        if (currentX.isNaN() || currentY.isNaN()) parkAtRest()
        applyPosition(currentX, currentY)
        val returning = cursor.alpha > 0.01f
        cursor.animate().cancel()
        if (!returning) {
            cursor.alpha = 0f
            cursor.scaleX = flipX(currentX)
            cursor.scaleY = flipY(currentY)
        }
        cursor.animate().alpha(1f).setDuration(if (returning) 140L else CursorMotion.FADE_IN_MS)
            .setInterpolator(DecelerateInterpolator()).start()
        if (!rocking.isStarted && ValueAnimator.areAnimatorsEnabled()) rocking.start()
    }

    private fun showIfReady() {
        if ((!available && !connecting) || width == 0 || height == 0) return
        // Show connection status before Home is ready without enabling input.
        if (available || connecting) revealCursor()
        val bubble = greeting ?: return
        if (!isAttachedToWindow) return
        if (!greetingPending) return
        // onSizeChanged runs after measuring the children. Change the text outside that layout.
        if (isInLayout) {
            post { showIfReady() }
            return
        }
        val params = bubble.layoutParams as LayoutParams
        params.leftMargin = (cursor.x + cursor.width + 8*d).roundToInt()
        val text = if (connecting) R.string.connecting else R.string.voice_greeting
        greetingPending = !bubble.show(context.getString(text), persistent = connecting)
    }

    /**
     * Glide Joy from its current tip position to (x, y) along a soft curved path and return how long
     * the glide takes, including the short hover settle before a press. A press ripples at the target
     * when Joy arrives. Main thread only.
     */
    fun point(x: Float, y: Float, press: Boolean = false, travelMs: Long = 0L): Long {
        if (!available || width == 0 || height == 0) return 0L
        dismissGreeting()
        cancelPendingPress()
        revealCursor()
        val dist = hypot(x - currentX, y - currentY)
        val duration = if (travelMs > 0L) {
            travelMs.coerceIn(CursorMotion.MIN_GLIDE_MS, CursorMotion.MAX_TRAVEL_MS)
        } else {
            CursorMotion.glideMs(dist, hypot(width.toFloat(), height.toFloat()))
        }
        val total = duration + if (press) CursorMotion.HOVER_MS else 0L
        if (press) {
            val run = Runnable { pressAt(x, y) }
            pendingPress = run
            main.postDelayed(run, total)
        }
        glideTo(x, y, duration)
        return total
    }

    /** Immediate tap/swipe ring feedback at (x, y) without changing the cursor target. */
    fun pulseAt(x: Float, y: Float) {
        if (!available || width == 0 || height == 0) return
        pressAt(x, y)
    }

    /**
     * Glide Joy along a real screen-pixel polyline `[x0,y0,x1,y1,...]` over [durationMs] at the same
     * constant path speed as the injected touch, so a drag / drawing stroke visibly tracks the finger.
     * Main thread only.
     */
    fun trace(points: FloatArray, durationMs: Long) {
        if (!available || width == 0 || height == 0) return
        val n = points.size / 2
        if (n < 1) return
        dismissGreeting()
        cancelPendingPress()
        revealCursor()
        cancelGlide()
        if (currentX.isNaN() || currentY.isNaN()) parkAtRest()
        if (n == 1) {
            applyPosition(points[0], points[1])
            return
        }
        val cumulative = FloatArray(n)
        for (i in 1 until n) {
            val dx = points[2 * i] - points[2 * (i - 1)]
            val dy = points[2 * i + 1] - points[2 * (i - 1) + 1]
            cumulative[i] = cumulative[i - 1] + hypot(dx, dy)
        }
        val total = cumulative[n - 1]
        if (total < 0.5f) {
            applyPosition(points[2 * (n - 1)], points[2 * (n - 1) + 1])
            return
        }
        val endX = points[2 * (n - 1)]
        val endY = points[2 * (n - 1) + 1]
        val sx = flipX(endX)
        val sy = flipY(endY)
        cursor.animate().cancel()
        cursor.scaleX = sx
        cursor.scaleY = sy
        val duration = durationMs.coerceAtLeast(1L)
        val animator = ValueAnimator.ofFloat(0f, 1f).apply {
            this.duration = duration
            interpolator = LinearInterpolator()
            addUpdateListener { anim ->
                val target = anim.animatedFraction * total
                var i = 1
                while (i < n - 1 && cumulative[i] < target) i++
                val segStart = cumulative[i - 1]
                val segLen = cumulative[i] - segStart
                val f = if (segLen < 0.0001f) 1f else ((target - segStart) / segLen).coerceIn(0f, 1f)
                val ax = points[2 * (i - 1)]
                val ay = points[2 * (i - 1) + 1]
                val bx = points[2 * i]
                val by = points[2 * i + 1]
                applyPosition(ax + (bx - ax) * f, ay + (by - ay) * f)
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (glide === animation) {
                        glide = null
                        applyPosition(endX, endY)
                    }
                }
            })
            start()
        }
        glide = animator
        if (rocking.isStarted) idle.move(rocking.currentPlayTime, duration)
    }

    private fun cancelPendingPress() {
        pendingPress?.let(main::removeCallbacks)
        pendingPress = null
        pressSeq++
    }

    private fun flipX(x: Float) = if (x + 41*d > width) -1f else 1f
    private fun flipY(y: Float) = if (y + 41*d > height) -1f else 1f

    /** Natural click: a small dip of Joy's tip with a soft expanding ripple, then a spring back. */
    private fun pressAt(x: Float, y: Float) {
        pendingPress = null
        pulse.animate().cancel()
        pulse.translationX = x - pulse.width / 2f
        pulse.translationY = y - pulse.height / 2f
        pulse.alpha = 1f
        pulse.scaleX = .3f
        pulse.scaleY = .3f
        pulse.animate().scaleX(1f).scaleY(1f).alpha(0f).setDuration(360)
            .setInterpolator(DecelerateInterpolator(1.8f)).start()
        val sx = flipX(x)
        val sy = flipY(y)
        val seq = ++pressSeq
        cursor.animate().cancel()
        cursor.animate().scaleX(sx * .88f).scaleY(sy * .88f).setDuration(CursorMotion.PRESS_DIP_MS)
            .setInterpolator(DecelerateInterpolator()).start()
        main.postDelayed({
            if (seq != pressSeq) return@postDelayed
            cursor.animate().scaleX(sx).scaleY(sy).setDuration(CursorMotion.PRESS_SPRING_MS)
                .setInterpolator(OvershootInterpolator(1.6f)).start()
        }, CursorMotion.PRESS_DIP_MS)
    }

    private fun applyPosition(x: Float, y: Float) {
        currentX = x
        currentY = y
        cursor.translationX = x - cursor.pivotX
        cursor.translationY = y - cursor.pivotY
    }

    private fun cancelGlide() {
        val running = glide
        glide = null
        running?.cancel()
    }

    /**
     * Glide from the CURRENT rendered position to (x, y) along a gentle quadratic arc with a human
     * ease-in-out curve. Never snaps and never jumps back to an old position.
     */
    private fun glideTo(x: Float, y: Float, duration: Long) {
        if (width == 0 || height == 0) return
        cancelGlide()
        if (currentX.isNaN() || currentY.isNaN()) parkAtRest()
        val startX = currentX
        val startY = currentY
        val sx = flipX(x)
        val sy = flipY(y)
        val dist = hypot(x - startX, y - startY)
        if (dist < 0.5f || duration <= 0L) {
            cursor.animate().cancel()
            cursor.scaleX = sx
            cursor.scaleY = sy
            applyPosition(x, y)
            return
        }
        // Restarting mid-flight keeps the arc gentle: alternate sides so repeated moves feel alive.
        glideSide = -glideSide
        path.set(startX, startY, x, y, CursorMotion.arc(dist, 44f * d), glideSide)
        unitX = (x - startX) / dist
        unitY = (y - startY) / dist
        tremor.configure(CursorMotion.seed(startX, startY, x, y, duration), duration, dist, d)
        cursor.animate().cancel()
        cursor.scaleX = sx
        cursor.scaleY = sy
        val animator = ValueAnimator.ofFloat(0f, 1f).apply {
            this.duration = duration
            interpolator = LinearInterpolator()
            addUpdateListener { anim ->
                val eased = CursorMotion.ease(anim.animatedFraction)
                // Curved Bezier path + imperceptible band-limited hand tremor (zero at both ends).
                val n = tremor.normal(eased)
                val t = tremor.tangent(eased)
                applyPosition(
                    path.x(eased) + (-unitY) * n + unitX * t,
                    path.y(eased) + unitX * n + unitY * t,
                )
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    // A cancelled glide leaves Joy exactly where it was drawn mid-flight.
                    if (glide === animation) {
                        glide = null
                        applyPosition(x, y)
                    }
                }
            })
            start()
        }
        glide = animator
        if (rocking.isStarted) idle.move(rocking.currentPlayTime, duration)
    }

    private companion object {
        const val GREETING_MS = 3_000L
    }
}
