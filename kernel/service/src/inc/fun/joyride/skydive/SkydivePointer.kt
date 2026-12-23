package inc.`fun`.joyride.skydive

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.*
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.animation.OvershootInterpolator
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import inc.`fun`.joyride.R
import kotlin.math.PI
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/** The cursor tip, pulse and injected touch all share the same screen coordinate.
 * Only the images move. Gesture delivery never waits for an animation. Main thread only. */
internal class SkydivePointer(context: Context) : FrameLayout(context) {
    private val d = resources.displayMetrics.density
    // Decelerating cubic-out glide: snappy start, soft landing.
    private val glideEase = PathInterpolator(.22f, 0f, .12f, 1f)
    private val ink = 0xff161522.toInt()
    // A visual position only. Input authorization and gesture coordinates belong to the current window.
    private var destination: PointF? = null
    private var available = false
    private var greeting: SkydiveAnnouncement? = null
    private var greetingPending = false
    private var connecting = false

    // Live visual position of the cursor tip (local px) + the running glide. Never teleport: a new
    // target starts from wherever the tip currently is on screen, mid-flight included.
    private var currentX = Float.NaN
    private var currentY = Float.NaN
    private var glide: ValueAnimator? = null
    private var glideSide = 1f

    // The rounded tip of the rendered cursor is at (4, 4) inside its 44 dp box.
    private val cursor = ImageView(context).apply {
        setImageResource(R.drawable.cursor)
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
        targetChanged(false)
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
            cursor.animate().cancel()
            cursor.alpha = 0f
            currentX = Float.NaN
            currentY = Float.NaN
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
        stopIdle()
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (oldw > 0 && oldh > 0) {
            cancelGlide()
            cursor.animate().cancel()
            cursor.alpha = 0f
            currentX = Float.NaN
            currentY = Float.NaN
            destination = null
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

    private fun showIfReady() {
        if ((!available && !connecting) || width == 0 || height == 0) return
        // Show connection status before Home is ready without enabling input.
        if (cursor.alpha == 0f) {
            val last = destination
            // Park Joy just left of center, with the eyes one-third down the screen.
            val startX = width * .38f - cursor.measuredWidth / 2f + cursor.pivotX
            val startY = height / 3f - 17*d + cursor.pivotY
            glideTo(last?.x ?: startX, last?.y ?: startY, travelMs = 0)
        }
        val bubble = greeting ?: return
        if (!isAttachedToWindow) return
        if (!rocking.isStarted && ValueAnimator.areAnimatorsEnabled()) rocking.start()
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

    /** Move the cursor tip to (x, y) with a smooth eased glide and an optional press ripple. */
    fun point(x: Float, y: Float, press: Boolean = false, travelMs: Long = 100) {
        if (!available) return
        dismissGreeting()
        if (press) pressPulse(x, y)
        glideTo(x, y, travelMs, press)
    }

    /** Immediate tap/swipe ring feedback at (x, y) — pulse ring + squash-pop, no position change. */
    fun pulseAt(x: Float, y: Float) {
        if (!available || width == 0 || height == 0) return
        pressPulse(x, y)
    }

    private fun flipX(x: Float) = if (x + 41*d > width) -1f else 1f
    private fun flipY(y: Float) = if (y + 41*d > height) -1f else 1f

    private fun pressPulse(x: Float, y: Float) {
        pulse.animate().cancel()
        pulse.translationX = x - 31*d
        pulse.translationY = y - 31*d
        pulse.alpha = 1f
        pulse.scaleX = .25f
        pulse.scaleY = .25f
        pulse.animate().scaleX(1f).scaleY(1f).alpha(0f).setDuration(310).start()
        val sx = flipX(x)
        val sy = flipY(y)
        cursor.scaleX = sx * .82f
        cursor.scaleY = sy * .74f
        cursor.animate().scaleX(sx).scaleY(sy).setDuration(PRESS_MS)
            .setInterpolator(OvershootInterpolator(2f)).start()
    }

    private fun applyPosition(x: Float, y: Float) {
        currentX = x
        currentY = y
        cursor.translationX = x - cursor.pivotX
        cursor.translationY = y - cursor.pivotY
    }

    private fun cancelGlide() {
        glide?.cancel()
        glide = null
    }

    /**
     * Glide from the CURRENT visual position (even mid-animation) to (x, y) along a subtle curved
     * path, ~170–360 ms scaled by distance. Never snaps and never jumps back to an old position.
     */
    private fun glideTo(x: Float, y: Float, travelMs: Long, press: Boolean = false) {
        if (width == 0 || height == 0) return
        destination = PointF(x, y)
        val sx = flipX(x)
        val sy = flipY(y)
        // First appearance (connecting / after rotation): place once, then every move is animated.
        if (cursor.alpha == 0f || currentX.isNaN() || currentY.isNaN()) {
            cursor.alpha = 1f
            cursor.scaleX = sx
            cursor.scaleY = sy
            applyPosition(x, y)
            return
        }
        cancelGlide()
        val startX = currentX
        val startY = currentY
        val dist = hypot(x - startX, y - startY)
        if (dist < 0.5f) {
            applyPosition(x, y)
            return
        }
        if (!press) {
            // Keep the arrow pointing inward near edges, without disturbing a press squash animation.
            cursor.animate().cancel()
            cursor.scaleX = sx
            cursor.scaleY = sy
        }
        val duration = (150f + dist * 0.22f + travelMs * 0.35f).toLong().coerceIn(170L, 360L)
        // Subtle arc: a small perpendicular bulge that alternates sides so repeated moves feel alive.
        glideSide = -glideSide
        val nx = -(y - startY) / dist
        val ny = (x - startX) / dist
        val bulge = min(34f * d, dist * 0.12f) * glideSide
        val animator = ValueAnimator.ofFloat(0f, 1f).apply {
            this.duration = duration
            interpolator = glideEase
            addUpdateListener { anim ->
                val t = anim.animatedValue as Float
                val arc = sin(t * PI).toFloat() * bulge
                applyPosition(startX + (x - startX) * t + nx * arc, startY + (y - startY) * t + ny * arc)
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (glide === animation) glide = null
                }
            })
            start()
        }
        glide = animator
        if (rocking.isStarted) idle.move(rocking.currentPlayTime, duration)
    }

    private companion object {
        const val GREETING_MS = 3_000L
        const val PRESS_MS = 190L
    }
}
