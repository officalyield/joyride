package inc.`fun`.joyride.skydive

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Color
import android.text.SpannableString
import android.text.Spanned
import android.text.TextPaint
import android.text.TextUtils
import android.text.style.CharacterStyle
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.animation.LinearInterpolator
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import inc.`fun`.joyride.R
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt

/**
 * Visibility/opacity bookkeeping for a transient banner. The banner is only ever fully opaque
 * while visible: a replacement message always restores alpha 1, and the end action of a fade-out
 * is ignored unless it presents the newest token, so a cancelled animation can never dismiss or
 * leave the fresh text half-faded.
 */
internal class BannerFade {
    var visible = false
        private set
    var alpha = 1f
        private set
    var leaving = false
        private set
    private var generation = 0

    /** A message is shown or replaced. Returns true when the banner was not visible before. */
    fun show(): Boolean {
        generation++
        leaving = false
        alpha = 1f
        val wasVisible = visible
        visible = true
        return !wasVisible
    }

    /** Starts a fade-out. Returns the token its end action must present, or null when nothing to fade. */
    fun beginFadeOut(): Int? {
        if (!visible || leaving) return null
        leaving = true
        return ++generation
    }

    /** The fade-out animation ended or was cancelled. True only when it is still the latest one. */
    fun endFadeOut(token: Int): Boolean {
        if (!leaving || token != generation) return false
        leaving = false
        visible = false
        alpha = 0f
        return true
    }

    fun dismiss() {
        generation++
        leaving = false
        visible = false
        alpha = 1f
    }
}

/** A transient message. Replacing the text starts a fresh reading interval. */
internal class SkydiveAnnouncement(context: Context, private val durationMs: Long,
    private val besideCursor: Boolean = false) : LinearLayout(context) {
    private fun dp(v: Int) = (v * resources.displayMetrics.density).roundToInt()
    private val state = BannerFade()
    private val words = TextView(context).apply {
        maxLines = 5
        ellipsize = TextUtils.TruncateAt.END
        textSize = SkydiveBubble.TEXT_SIZE
        typeface = SkydiveBubble.typeface
        setTextColor(Color.WHITE)
        includeFontPadding = false
    }
    private val bubble = SkydiveBubble(resources.displayMetrics.density, words.paint)
    private var dots: ValueAnimator? = null

    // Change only the paint of the existing glyphs. Their advances and baseline stay fixed.
    private class Dot : CharacterStyle() {
        var opacity = 255
        override fun updateDrawState(paint: TextPaint) { paint.alpha = opacity }
    }

    private fun showConnecting(value: String) {
        val text = SpannableString(value)
        val marks = List(3) { i ->
            val start = value.length - 3 + i
            Dot().also { text.setSpan(it, start, start + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
        }
        words.text = text
        dots = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1050L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener { animation ->
                marks.forEachIndexed { i, dot ->
                    val phase = animation.animatedFraction - i * 0.18
                    dot.opacity = (166 + 89 * cos(2 * PI * phase)).roundToInt()
                }
                words.invalidate()
            }
            start()
        }
    }

    private val expiry = Runnable { if (besideCursor) fadeOut() else dismiss() }

    /** Keep the current text/visibility while the window is briefly re-parented to re-stack it. */
    internal var keepOnDetach = false

    init {
        visibility = INVISIBLE
        gravity = Gravity.CENTER_VERTICAL
        background = bubble
        words.setLineSpacing(bubble.lineGap.toFloat(), 1f)
        if (!besideCursor) addView(ImageView(context).apply {
            setImageResource(R.drawable.cursor)
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }, dp(24), dp(24))
        addView(words, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
            if (!besideCursor) marginStart = dp(8)
        })
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        bubble.fit(words.lineCount, height)
    }

    fun show(value: String, persistent: Boolean = false): Boolean {
        if (!isAttachedToWindow || value.isBlank() || value.length > 8192) return false
        // Mark the new message current BEFORE cancelling the animator: a stale fade-out end action
        // sees its token is no longer current, so it can never dismiss or dim the fresh text.
        state.show()
        animate().cancel()
        dots?.cancel()
        dots = null
        if (besideCursor && persistent && value.endsWith("...") && ValueAnimator.areAnimatorsEnabled()) {
            showConnecting(value)
        } else words.text = value.trim()
        removeCallbacks(expiry)
        // Streaming transcript deltas replace the text many times a second. Always snap to a fully
        // opaque, unshifted banner so a cancelled animation can never freeze it half-faded.
        alpha = 1f
        translationY = 0f
        if (visibility != VISIBLE) visibility = VISIBLE
        if (!persistent) postDelayed(expiry, durationMs)
        return true
    }

    fun fadeOut() {
        val token = state.beginFadeOut() ?: return
        removeCallbacks(expiry)
        animate().alpha(0f).setDuration(160).withEndAction {
            if (state.endFadeOut(token)) dismiss()
        }.start()
    }

    fun dismiss() {
        if (visibility != VISIBLE && !state.visible) return
        removeCallbacks(expiry)
        dots?.cancel()
        dots = null
        state.dismiss()
        animate().cancel()
        visibility = INVISIBLE
        alpha = 1f
        translationY = 0f
        words.text = null
    }

    override fun onDetachedFromWindow() {
        if (!keepOnDetach) dismiss()
        super.onDetachedFromWindow()
    }
}
