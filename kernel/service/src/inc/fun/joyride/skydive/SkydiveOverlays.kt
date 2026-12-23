package inc.`fun`.joyride.skydive

import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.Log
import android.view.*
import android.view.WindowManager.LayoutParams.*
import android.widget.*
import inc.`fun`.joyride.R
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/** The cursor, ink, AX map and messages never intercept user touches. The safety card is the one touchable overlay. */
internal class SkydiveOverlays(private val ax: SkydiveWindows, announcementMs: Long) : AutoCloseable {
    private val wm = ax.getSystemService(WindowManager::class.java)!!
    private val main = Handler(Looper.getMainLooper())
    private fun dp(v: Int) = (v * ax.resources.displayMetrics.density).roundToInt()
    private fun layout(w: Int, h: Int, flags: Int) = WindowManager.LayoutParams(w, h, TYPE_ACCESSIBILITY_OVERLAY,
        FLAG_NOT_FOCUSABLE or FLAG_LAYOUT_IN_SCREEN or flags, PixelFormat.TRANSLUCENT).apply {
        gravity = Gravity.TOP or Gravity.START
        setFitInsetsTypes(0)
        layoutInDisplayCutoutMode = LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
    }
    private val topInset = wm.maximumWindowMetrics.windowInsets.getInsetsIgnoringVisibility(
        WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout()).top
    private val banner = SkydiveAnnouncement(ax, announcementMs)
    private val ink = SkydiveInk(ax)
    private val pointer = SkydivePointer(ax)

    /** Optional debug/transparency overlay showing the compact AX tree Gemini receives. */
    private val axMap = TextView(ax).apply {
        typeface = Typeface.MONOSPACE
        textSize = 9.5f
        setTextColor(0xffe3f0ff.toInt())
        includeFontPadding = false
        maxLines = 20
        ellipsize = TextUtils.TruncateAt.END
        isClickable = false
        isFocusable = false
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        setPadding(dp(8), dp(6), dp(8), dp(6))
        background = GradientDrawable().apply {
            cornerRadius = dp(10).toFloat()
            setColor(0xCC0b0f17.toInt())
            setStroke(maxOf(1, dp(1) - 1), 0x337ab8ff)
        }
        visibility = View.GONE
    }

    private val layer = FrameLayout(ax).apply {
        clipChildren = false
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        addView(ink, MATCH_PARENT, MATCH_PARENT)
        addView(pointer, MATCH_PARENT, MATCH_PARENT)
        addView(banner, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL)
            .apply { setMargins(dp(16), topInset + dp(8), dp(16), dp(48)) })
        val width = ax.resources.displayMetrics.widthPixels - dp(16)
        addView(axMap, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.START).apply {
            setMargins(dp(8), 0, dp(8), dp(96))
            axMap.maxWidth = width
        })
    }
    init {
        pointer.connecting()
        wm.addView(layer, layout(MATCH_PARENT, MATCH_PARENT, FLAG_NOT_TOUCHABLE or FLAG_KEEP_SCREEN_ON))
    }

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post(block)
    }

    fun connected(voice: Boolean) = onMain {
        if (voice) pointer.greet() else pointer.finishConnecting()
    }

    fun dismissGreeting() = onMain { pointer.dismissGreeting() }

    fun announce(value: String) = onMain {
        if (banner.show(value)) pointer.dismissGreeting()
    }

    /** Live transcript caption of Gemini's spoken answer (persistent until cleared). */
    fun showTranscript(value: String) = onMain { banner.show(value, persistent = true) }

    /** Smoothly fades the transcript caption out instead of snapping it away mid-sentence. */
    fun hideTranscript() = onMain { banner.fadeOut() }

    fun showAxMap(text: String?) {
        main.post {
            if (text.isNullOrBlank()) {
                axMap.visibility = View.GONE
            } else {
                axMap.text = text
                axMap.visibility = View.VISIBLE
            }
        }
    }

    fun hideAxMap() = showAxMap(null)

    fun draw(params: JSONObject, width: Int, height: Int): Boolean {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            if (layer.parent == null) return false
            main.post { drawOnMain(params, width, height) }
            return true
        }
        return drawOnMain(params, width, height)
    }

    private fun drawOnMain(params: JSONObject, width: Int, height: Int): Boolean {
        if (!layer.isAttachedToWindow) return false
        if (params.optBoolean("clear")) {
            ink.clear()
            banner.dismiss()
            return true
        }
        return ink.add(params, width, height).also { if (it) pointer.dismissGreeting() }
    }

    /** Cursor glide + optional press ring. Safe from any thread (always applied on main). */
    fun point(x: Float, y: Float, press: Boolean, travelMs: Long = 100) = onMain {
        pointer.point(x, y, press, travelMs)
    }

    /** Immediate tap ring feedback at (x, y) without changing the cursor target. */
    fun pulse(x: Float, y: Float) = onMain { pointer.pulseAt(x, y) }

    fun targetChanged(available: Boolean) = onMain {
        ink.clear()
        pointer.targetChanged(available)
        banner.dismiss()
    }

    // ---- Physical confirmation card ----------------------------------------------------

    private class ConfirmSession(val token: String, val cancel: () -> Unit)

    @Volatile private var confirmActive: ConfirmSession? = null

    /**
     * Shows a full-screen, touchable confirmation card and blocks the caller (a session worker thread)
     * until the user physically taps approve/cancel or [timeoutMs] passes. Returns true only on approve.
     * While waiting no other tool can run, so the model cannot tap the card for the user.
     */
    fun confirmBlocking(
        title: String,
        message: String,
        confirmText: String,
        cancelText: String,
        token: String,
        timeoutMs: Long,
    ): Boolean {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            Log.w("Joyride", "Confirmation must not block the main thread")
            return false
        }
        val latch = CountDownLatch(1)
        val approved = AtomicBoolean(false)
        main.post {
            if (confirmActive != null || layer.parent == null) {
                latch.countDown()
                return@post
            }
            val density = ax.resources.displayMetrics.density
            fun d(v: Int) = (v * density).roundToInt()
            val root = FrameLayout(ax).apply {
                setBackgroundColor(0xD90A0A0F.toInt())
                isClickable = true
                contentDescription = "Safety confirmation"
            }
            val card = LinearLayout(ax).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(d(24), d(24), d(24), d(20))
                background = GradientDrawable().apply {
                    cornerRadius = d(26).toFloat()
                    setColor(0xff17171d.toInt())
                    setStroke(d(1), 0x40ffffff)
                }
            }
            val heading = TextView(ax).apply {
                text = title
                textSize = 21f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(Color.WHITE)
                includeFontPadding = false
                gravity = Gravity.CENTER
            }
            val body = TextView(ax).apply {
                text = message
                textSize = 16f
                setTextColor(0xffe6e6ea.toInt())
                gravity = Gravity.CENTER
                includeFontPadding = false
                setLineSpacing(d(4).toFloat(), 1f)
                setPadding(0, d(12), 0, d(20))
            }
            val row = LinearLayout(ax).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
            fun pill(words: String, primary: Boolean, onClick: () -> Unit) = Button(ax).apply {
                text = words
                isAllCaps = false
                textSize = 17f
                letterSpacing = 0f
                includeFontPadding = false
                gravity = Gravity.CENTER
                typeface = Typeface.create(Typeface.DEFAULT, 600, false)
                stateListAnimator = null
                filterTouchesWhenObscured = true
                setTextColor(if (primary) Color.BLACK else 0xffe6e6e6.toInt())
                background = GradientDrawable().apply {
                    cornerRadius = d(100).toFloat()
                    setColor(if (primary) Color.WHITE else 0xff262626.toInt())
                }
                setOnClickListener { onClick() }
            }
            var done = false
            var finish: ((Boolean) -> Unit)? = null
            var timeout: Runnable? = null
            val cancel = pill(cancelText, false) { finish?.invoke(false) }
            val confirm = pill(confirmText, true) { finish?.invoke(true) }
            row.addView(cancel, LinearLayout.LayoutParams(0, d(56), 1f).apply { marginEnd = d(8) })
            row.addView(confirm, LinearLayout.LayoutParams(0, d(56), 1f).apply { marginStart = d(8) })
            card.addView(heading, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            card.addView(body, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            card.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            root.addView(card, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.CENTER)
                .apply { marginStart = d(26); marginEnd = d(26) })

            finish = { ok ->
                if (!done) {
                    done = true
                    approved.set(ok)
                    timeout?.let(main::removeCallbacks)
                    runCatching { if (root.parent != null) wm.removeViewImmediate(root) }
                    if (confirmActive?.token == token) confirmActive = null
                    latch.countDown()
                }
            }
            val timeoutTask = Runnable { finish?.invoke(false) }
            timeout = timeoutTask
            val params = WindowManager.LayoutParams(MATCH_PARENT, MATCH_PARENT, TYPE_ACCESSIBILITY_OVERLAY,
                FLAG_NOT_FOCUSABLE or FLAG_LAYOUT_IN_SCREEN or FLAG_KEEP_SCREEN_ON, PixelFormat.TRANSLUCENT).apply {
                gravity = Gravity.CENTER
                setFitInsetsTypes(0)
                layoutInDisplayCutoutMode = LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                setTitle("Joyride safety confirmation")
            }
            val added = runCatching { wm.addView(root, params) }.isSuccess
            if (!added) {
                latch.countDown()
                return@post
            }
            confirmActive = ConfirmSession(token) { finish?.invoke(false) }
            main.postDelayed(timeoutTask, timeoutMs.coerceAtLeast(500L))
            // Accessibility announcement for screen readers.
            root.announceForAccessibility(title)
        }
        val completed = try {
            latch.await(timeoutMs + 2000L, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            false
        }
        if (!completed) {
            cancelConfirm(token)
        }
        return completed && approved.get()
    }

    fun cancelConfirm(token: String?) {
        main.post {
            val active = confirmActive ?: return@post
            if (token == null || active.token == token) active.cancel()
        }
    }

    fun showEndPill(message: String): Boolean {
        if (SkydiveWindows.instance !== ax || layer.parent == null ||
            ax.getSystemService(android.app.KeyguardManager::class.java)!!.isKeyguardLocked ||
            !ax.getSystemService(android.os.PowerManager::class.java)!!.isInteractive) return false
        close()
        val icon = ax.getDrawable(R.drawable.cursor)!!.apply { setBounds(0, 0, dp(18), dp(18)) }
        val notice = TextView(ax).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            background = GradientDrawable().apply {
                setColor(0xff101014.toInt())
                cornerRadius = dp(32).toFloat()
                setStroke(maxOf(1, dp(1) - 1), 0x55ffffff)
            }
            text = message
            textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(Color.WHITE)
            includeFontPadding = false
            gravity = Gravity.CENTER
            setCompoundDrawables(icon, null, null, null)
            compoundDrawablePadding = dp(7)
            setPadding(dp(17), dp(8), dp(17), dp(8))
            minimumHeight = dp(36)
        }
        wm.addView(notice, layout(WRAP_CONTENT, WRAP_CONTENT, FLAG_NOT_TOUCHABLE).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = topInset + dp(6)
            title = "Joyride session end"
        })
        ax.keepEndPill(notice, 5_000L)
        return true
    }

    override fun close() {
        cancelConfirm(null)
        targetChanged(false)
        runCatching { if (layer.parent != null) wm.removeViewImmediate(layer) }
    }
}
