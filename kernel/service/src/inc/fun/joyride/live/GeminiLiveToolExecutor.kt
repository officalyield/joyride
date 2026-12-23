package inc.`fun`.joyride.live

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import inc.`fun`.joyride.JoyrideImeBridge
import inc.`fun`.joyride.skydive.SkydiveEditor
import inc.`fun`.joyride.skydive.SkydiveGesture
import inc.`fun`.joyride.skydive.SkydiveOverlays
import inc.`fun`.joyride.skydive.SkydiveWindows
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

typealias AxConn = android.accessibilityservice.InputMethod.AccessibilityInputConnection

/**
 * Executes Gemini Live function calls on the device (all calls are serialized on the session's worker thread).
 *
 * Every UI-mutating action:
 *  1. checks [SafetyGate],
 *  2. performs the gesture / accessibility action,
 *  3. smart-polls for content change (early exit, capped),
 *  4. returns the fresh compact AX tree in the tool response and asks for an immediate new JPEG frame.
 *
 * Tool-execution badges are only written to logcat — the top announcement banner is reserved for
 * actual AI speech / live transcript.
 */
internal class GeminiLiveToolExecutor(
    private val ax: SkydiveWindows,
    private val gesture: SkydiveGesture,
    private val overlays: SkydiveOverlays,
    private val screen: Rect,
    private val callbacks: Callbacks,
) : AutoCloseable {

    interface Callbacks {
        fun onSnapshot(snapshot: AxSnapshot?)
        /**
         * Starts the gated warm-frame capture on the vision thread WITHOUT blocking, so the AX tree read
         * on this tool thread overlaps the JPEG encode. Returns null when no vision pipeline is attached.
         */
        fun startCaptureFrame(force: Boolean): OnDemandScreenCapture.FrameCapture?
        /** Blocks (on the tool worker) until the capture started by [startCaptureFrame] settled. */
        fun awaitCaptureFrame(capture: OnDemandScreenCapture.FrameCapture?)
        fun onStatus(text: String)
        fun axOverlayEnabled(): Boolean
    }

    companion object {
        private const val TAG = "Joyride"
        private const val CONFIRM_TIMEOUT_MS = 15_000L
        private const val DEFAULT_SETTLE_MS = 600L
        private const val MIN_SETTLE_MS = 90L
        private const val QUIET_MS = 70L
        private const val CTRL_META = KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
    }

    private val main = Handler(Looper.getMainLooper())
    @Volatile private var latest: AxSnapshot? = null
    @Volatile private var latestVersion: Long = -1L
    @Volatile private var closed = false
    /** >0 while a batch step is running: its [respond] skips per-step screenshot/AX tree. */
    @Volatile private var batchDepth = 0

    // Clipboard preservation across type_text / editor_action paste in the same session.
    private var clipboardCaptured = false
    private var savedClip: ClipData? = null
    private var pendingClipboardRestore: Runnable? = null

    private val overlayRefresh = Runnable {
        if (!closed && callbacks.axOverlayEnabled()) callbacks.onSnapshot(snapshot())
    }

    /** Latest known AX snapshot, re-read when the window content version moved. */
    fun snapshot(force: Boolean = false): AxSnapshot? {
        val version = ax.contentVersion
        val current = latest
        if (!force && current != null && latestVersion == version) return current
        val fresh = AccessibilityAxReader.snapshot(ax, screen.width(), screen.height(), SystemClock.uptimeMillis())
        if (fresh != null) {
            latest = fresh
            latestVersion = version
        }
        return fresh ?: current
    }

    fun invalidate() {
        latest = null
        latestVersion = -1L
    }

    /** Called on the accessibility main thread for structural changes. */
    fun onWindowContentChanged() {
        if (!callbacks.axOverlayEnabled()) return
        main.removeCallbacks(overlayRefresh)
        main.postDelayed(overlayRefresh, 140L)
    }

    /** Cancel a pending confirmation if Gemini interrupts the tool call that asked for it. */
    fun cancelCalls(ids: List<String>) {
        for (id in ids) overlays.cancelConfirm("confirm-$id")
    }

    fun execute(call: ToolCallRequest): JSONObject {
        // Tool badges go to logcat only — never to the top announcement banner (speech/transcript only).
        Log.d(TAG, StallGuard.toolBadge(call.name, call.args))
        val result = executeInternal(call)
        if (result.optBoolean("ok", false)) {
            val summary = result.optString("result", "").replace(Regex("\\s+"), " ").trim()
            val short = (if (summary.isEmpty()) call.name else summary).let { if (it.length > 48) it.take(47) + "…" else it }
            Log.d(TAG, "✓ $short")
        } else {
            Log.d(TAG, StallGuard.errorBadge(result.optString("message", result.optString("error", ""))))
        }
        return result
    }

    private fun executeInternal(call: ToolCallRequest): JSONObject {
        if (closed) return error("closed", "세션이 종료되었습니다")
        require(Looper.myLooper() != Looper.getMainLooper()) { "Tools run on the session worker thread" }
        val before = snapshot()
        // `batch` gates every step individually (see batch()) so a risky step does not double-prompt.
        if (call.name != GeminiLiveTools.BATCH) {
            val gate = SafetyGate.classify(call.name, call.args, before)
            when (gate.action) {
                RiskAction.BLOCK -> return error("blocked", gate.reason)
                RiskAction.REQUIRE_CONFIRM -> {
                    val label = gate.confirmLabel ?: call.name
                    callbacks.onStatus("사용자 확인 대기: $label")
                    val approved = overlays.confirmBlocking(
                        title = "확인 필요",
                        message = "\"${CompactAxTree.sanitize(label, 48)}\" 작업을 진행할까요?\n결제·삭제 같은 되돌리기 어려운 동작입니다.",
                        confirmText = "계속",
                        cancelText = "취소",
                        token = "confirm-${call.id}",
                        timeoutMs = CONFIRM_TIMEOUT_MS,
                    )
                    if (!approved) {
                        return error("not_confirmed", "사용자가 물리 확인을 누르지 않아 실행하지 않았습니다. 이 동작을 반복하지 말고 사용자에게 알린 뒤 멈추세요.")
                    }
                }
                RiskAction.ALLOW -> Unit
            }
        }
        return try {
            perform(call)
        } catch (e: Exception) {
            error("exception", "동작 실패: " + (e.message ?: e.javaClass.simpleName))
        }
    }

    private fun perform(call: ToolCallRequest): JSONObject {
        val args = call.args
        return when (call.name) {
            GeminiLiveTools.TAP_ELEMENT -> tapElement(args)
            GeminiLiveTools.TAP_XY -> tapXy(args)
            GeminiLiveTools.DOUBLE_TAP -> doubleTap(args)
            GeminiLiveTools.LONG_PRESS -> longPress(args)
            GeminiLiveTools.DRAG -> drag(args)
            GeminiLiveTools.SWIPE -> swipe(args)
            GeminiLiveTools.PINCH -> pinch(args)
            GeminiLiveTools.SCROLL -> scroll(args)
            GeminiLiveTools.PRESS_GLOBAL -> pressGlobal(args)
            GeminiLiveTools.PRESS_KEY -> pressKey(args)
            GeminiLiveTools.OPEN_APP -> openApp(args)
            GeminiLiveTools.TYPE_TEXT -> typeText(args)
            GeminiLiveTools.EDITOR_ACTION -> editorAction(args)
            GeminiLiveTools.POINT_AT -> pointAt(args)
            GeminiLiveTools.DRAW_INK -> drawInk(args)
            GeminiLiveTools.DRAW_STROKES -> drawStrokes(args)
            GeminiLiveTools.CLEAR_INK -> clearInk()
            GeminiLiveTools.REFRESH_SCREEN -> refreshScreen()
            GeminiLiveTools.WAIT_MS -> waitMs(args)
            GeminiLiveTools.BATCH -> batch(call, args)
            else -> error("unknown_tool", "알 수 없는 도구: ${call.name}")
        }
    }

    // ---- Basic pointer tools -----------------------------------------------------------

    private fun tapElement(args: JSONObject): JSONObject {
        val id = GeminiLiveTools.intArg(args, "id", -1, -1, Int.MAX_VALUE)
        if (id < 0) return error("invalid_args", "id 값이 필요합니다")
        val before = snapshot()
            ?: return error("no_window", "지금 제어할 수 있는 앱 창이 없습니다(잠금 화면이거나 접근성 서비스 연결 안 됨).")
        val node = before.node(id)
            ?: return error("not_found", "최신 UI 트리에서 #$id 요소를 찾을 수 없습니다. 아래 state.ax의 새 #id를 확인하세요.")
        val w = screen.width().coerceAtLeast(1)
        val h = screen.height().coerceAtLeast(1)
        val cx = node.centerX.coerceIn(0, w - 1)
        val cy = node.centerY.coerceIn(0, h - 1)
        val version = ax.contentVersion
        overlays.pointAndWait(cx.toFloat(), cy.toFloat(), press = true)
        val actionClicked = runCatching { ax.clickAt(cx, cy) }.getOrDefault(false)
        val clicked = actionClicked || clickAt(cx, cy, glide = false)
        if (!clicked) {
            return error("tap_failed", "터치를 보낼 수 없습니다. 화면이 잠겨 있거나 다른 창이 막고 있을 수 있습니다.")
        }
        val waited = waitForUiSettle(version)
        return respond(
            "Tapped #$id ${node.role} \"${CompactAxTree.sanitize(node.label, 40)}\"" +
                (if (actionClicked) " (click action)" else " (touch)"),
            before,
            waited,
            extra = JSONObject().put("waited_ms", waited).put("via", if (actionClicked) "action_click" else "gesture"),
        )
    }

    private fun tapXy(args: JSONObject): JSONObject {
        val x = GeminiLiveTools.coord(args, "x")
        val y = GeminiLiveTools.coord(args, "y")
        if (x.isNaN() || y.isNaN()) return error("invalid_args", "x, y 좌표(0..1000)가 필요합니다")
        val px = CoordinateMapper.toPixels(x, y, screen.width(), screen.height())
        val before = snapshot()
        val version = ax.contentVersion
        if (!clickAt(px[0], px[1])) return error("tap_failed", "터치를 보낼 수 없습니다")
        val waited = waitForUiSettle(version)
        return respond(
            "Tapped ($x,$y) = px(${px[0]},${px[1]})",
            before,
            waited,
            extra = JSONObject().put("waited_ms", waited),
        )
    }

    private fun doubleTap(args: JSONObject): JSONObject {
        val x = GeminiLiveTools.coord(args, "x")
        val y = GeminiLiveTools.coord(args, "y")
        if (x.isNaN() || y.isNaN()) return error("invalid_args", "x, y 좌표가 필요합니다")
        val px = CoordinateMapper.toPixels(x, y, screen.width(), screen.height())
        val timing = GestureGeometry.doubleTapTiming(GeminiLiveTools.intArg(args, "interval_ms", 100, 40, 300))
        val before = snapshot()
        val version = ax.contentVersion
        overlays.pointAndWait(px[0].toFloat(), px[1].toFloat(), press = true)
        // Second ripple aligns with the second tap.
        main.postDelayed({ overlays.pulse(px[0].toFloat(), px[1].toFloat()) }, timing.secondStartMs)
        val firstPath = Path().apply { moveTo(px[0].toFloat(), px[1].toFloat()) }
        val secondPath = Path().apply { moveTo(px[0].toFloat(), px[1].toFloat()) }
        val strokes = listOf(
            GestureDescription.StrokeDescription(firstPath, 0L, timing.firstDurationMs),
            GestureDescription.StrokeDescription(secondPath, timing.secondStartMs, timing.secondDurationMs),
        )
        if (!dispatchStrokes(strokes, timing.totalMs + 1500L)) {
            return error("gesture_failed", "더블탭을 보낼 수 없습니다")
        }
        val waited = waitForUiSettle(version)
        return respond(
            "Double-tapped ($x,$y) interval ${timing.intervalMs}ms",
            before,
            waited,
            extra = JSONObject().put("waited_ms", waited).put("interval_ms", timing.intervalMs),
        )
    }

    private fun longPress(args: JSONObject): JSONObject {
        val x = GeminiLiveTools.coord(args, "x")
        val y = GeminiLiveTools.coord(args, "y")
        if (x.isNaN() || y.isNaN()) return error("invalid_args", "x, y 좌표가 필요합니다")
        val duration = GeminiLiveTools.intArg(args, "duration_ms", 600, 350, 3000).toLong()
        val px = CoordinateMapper.toPixels(x, y, screen.width(), screen.height())
        val before = snapshot()
        val version = ax.contentVersion
        overlays.pointAndWait(px[0].toFloat(), px[1].toFloat(), press = true)
        val ok = dispatchPath(Path().apply { moveTo(px[0].toFloat(), px[1].toFloat()) }, duration)
        if (!ok) return error("gesture_failed", "길게 누르기를 보낼 수 없습니다")
        val waited = waitForUiSettle(version)
        return respond("Long-pressed ($x,$y) for ${duration}ms", before, waited, extra = JSONObject().put("waited_ms", waited))
    }

    private fun drag(args: JSONObject): JSONObject {
        val x1 = GeminiLiveTools.coord(args, "x1")
        val y1 = GeminiLiveTools.coord(args, "y1")
        val x2 = GeminiLiveTools.coord(args, "x2")
        val y2 = GeminiLiveTools.coord(args, "y2")
        if (x1.isNaN() || y1.isNaN() || x2.isNaN() || y2.isNaN()) {
            return error("invalid_args", "x1, y1, x2, y2 좌표(0..1000)가 필요합니다")
        }
        val duration = GeminiLiveTools.intArg(args, "duration_ms", 450, 120, 5000).toLong()
        val hold = GeminiLiveTools.intArg(args, "hold_ms", 120, 0, 2000).toLong()
        val w = screen.width()
        val h = screen.height()
        val a = CoordinateMapper.toPixels(x1, y1, w, h)
        val b = CoordinateMapper.toPixels(x2, y2, w, h)
        val before = snapshot()
        val version = ax.contentVersion
        // Glide Joy to the grab point and ripple on arrival, then hold + follow the real drag path.
        overlays.pointAndWait(a[0].toFloat(), a[1].toFloat(), press = true)
        val dense = GestureGeometry.dragSamples(x1, y1, x2, y2, steps = 24)
        val densePx = dense.map { CoordinateMapper.toPixels(it.x, it.y, w, h) }
        val flat = FloatArray(densePx.size * 2)
        for (i in densePx.indices) {
            flat[i * 2] = densePx[i][0].toFloat()
            flat[i * 2 + 1] = densePx[i][1].toFloat()
        }
        main.postDelayed({ overlays.trace(flat, duration) }, hold)
        val dragPath = Path().apply {
            moveTo(densePx[0][0].toFloat(), densePx[0][1].toFloat())
            for (i in 1 until densePx.size) lineTo(densePx[i][0].toFloat(), densePx[i][1].toFloat())
        }
        val strokes: List<GestureDescription.StrokeDescription> = if (hold > 0L) {
            val holdPath = Path().apply { moveTo(a[0].toFloat(), a[1].toFloat()) }
            val holdStroke = GestureDescription.StrokeDescription(holdPath, 0L, hold, true)
            listOf(holdStroke, holdStroke.continueStroke(dragPath, 0L, duration, false))
        } else {
            listOf(GestureDescription.StrokeDescription(dragPath, 0L, duration))
        }
        if (!dispatchStrokes(strokes, hold + duration + 1500L)) {
            return error("gesture_failed", "드래그 제스처를 보낼 수 없습니다")
        }
        overlays.pulse(b[0].toFloat(), b[1].toFloat())
        val waited = waitForUiSettle(version)
        return respond(
            "Dragged ($x1,$y1)→($x2,$y2) hold ${hold}ms drag ${duration}ms",
            before,
            waited,
            extra = JSONObject().put("waited_ms", waited).put("hold_ms", hold).put("duration_ms", duration),
        )
    }

    private fun swipe(args: JSONObject): JSONObject {
        val x1 = GeminiLiveTools.coord(args, "x1")
        val y1 = GeminiLiveTools.coord(args, "y1")
        val x2 = GeminiLiveTools.coord(args, "x2")
        val y2 = GeminiLiveTools.coord(args, "y2")
        if (x1.isNaN() || y1.isNaN() || x2.isNaN() || y2.isNaN()) return error("invalid_args", "x1, y1, x2, y2 좌표가 필요합니다")
        val duration = GeminiLiveTools.intArg(args, "duration_ms", 240, 50, 1500).toLong()
        val w = screen.width()
        val h = screen.height()
        val a = CoordinateMapper.toPixels(x1, y1, w, h)
        val b = CoordinateMapper.toPixels(x2, y2, w, h)
        val before = snapshot()
        val version = ax.contentVersion
        overlays.pointAndWait(a[0].toFloat(), a[1].toFloat(), press = true)
        overlays.point(b[0].toFloat(), b[1].toFloat(), press = false, travelMs = duration)
        val path = Path().apply {
            moveTo(a[0].toFloat(), a[1].toFloat())
            lineTo(b[0].toFloat(), b[1].toFloat())
        }
        if (!dispatchPath(path, duration)) return error("gesture_failed", "스와이프를 보낼 수 없습니다")
        val waited = waitForUiSettle(version)
        return respond("Swiped ($x1,$y1) → ($x2,$y2) in ${duration}ms", before, waited, extra = JSONObject().put("waited_ms", waited))
    }

    private fun pinch(args: JSONObject): JSONObject {
        val cx = GeminiLiveTools.coord(args, "cx")
        val cy = GeminiLiveTools.coord(args, "cy")
        if (cx.isNaN() || cy.isNaN()) return error("invalid_args", "cx, cy 좌표(0..1000)가 필요합니다")
        val startDist = GeminiLiveTools.doubleArg(args, "start_distance", 200.0, 0.0, 500.0)
        val endDist = GeminiLiveTools.doubleArg(args, "end_distance", 200.0, 0.0, 500.0)
        val rotate = GeminiLiveTools.doubleArg(args, "rotate_deg", 0.0, -180.0, 180.0)
        val panDx = GeminiLiveTools.doubleArg(args, "pan_dx", 0.0, -1000.0, 1000.0)
        val panDy = GeminiLiveTools.doubleArg(args, "pan_dy", 0.0, -1000.0, 1000.0)
        val duration = GeminiLiveTools.intArg(args, "duration_ms", 450, 150, 2000).toLong()
        val w = screen.width()
        val h = screen.height()
        val center = CoordinateMapper.toPixels(cx, cy, w, h)
        val scaleX = (w - 1).coerceAtLeast(1).toDouble() / 1000.0
        val scaleY = (h - 1).coerceAtLeast(1).toDouble() / 1000.0
        // Isotropic distance scale on the x-axis (same as normalized x coordinates).
        val plan = GestureGeometry.pinchPlan(
            centerX = center[0].toDouble(),
            centerY = center[1].toDouble(),
            startDistance = (startDist.coerceAtLeast(2.0)) * scaleX,
            endDistance = (endDist.coerceAtLeast(2.0)) * scaleX,
            rotateDeg = rotate,
            panDx = panDx * scaleX,
            panDy = panDy * scaleY,
            steps = 24,
        )
        fun clamped(points: List<GestureGeometry.Pt>): Path {
            val path = Path()
            for ((i, p) in points.withIndex()) {
                val px = p.x.coerceIn(0.0, (w - 1).toDouble()).toFloat()
                val py = p.y.coerceIn(0.0, (h - 1).toDouble()).toFloat()
                if (i == 0) path.moveTo(px, py) else path.lineTo(px, py)
            }
            return path
        }
        val before = snapshot()
        val version = ax.contentVersion
        overlays.point(center[0].toFloat(), center[1].toFloat(), press = false, travelMs = 120L)
        val strokes = listOf(
            GestureDescription.StrokeDescription(clamped(plan.fingerA), 0L, duration),
            GestureDescription.StrokeDescription(clamped(plan.fingerB), 0L, duration),
        )
        if (!dispatchStrokes(strokes, duration + 1500L)) {
            return error("gesture_failed", "핀치 제스처를 보낼 수 없습니다")
        }
        val waited = waitForUiSettle(version)
        return respond(
            "Pinched (${cx},${cy}) dist ${startDist}→${endDist} rotate ${rotate}° pan(${panDx},${panDy}) in ${duration}ms",
            before,
            waited,
            extra = JSONObject().put("waited_ms", waited),
        )
    }

    private fun scroll(args: JSONObject): JSONObject {
        val direction = args.optString("direction", "down").trim().lowercase(Locale.ROOT)
        if (direction !in listOf("up", "down", "left", "right")) {
            return error("invalid_args", "direction은 up, down, left, right 중 하나여야 합니다")
        }
        val amount = GeminiLiveTools.doubleArg(args, "amount", 3.0, 1.0, 10.0)
        val fraction = (0.18 * amount).coerceIn(0.15, 0.72)
        val w = screen.width().toDouble()
        val h = screen.height().toDouble()
        val (sx, sy, ex, ey) = when (direction) {
            "down" -> ScrollPoints(w / 2, h * 0.72, w / 2, h * (0.72 - fraction))
            "up" -> ScrollPoints(w / 2, h * 0.28, w / 2, h * (0.28 + fraction))
            "right" -> ScrollPoints(w * 0.78, h / 2, w * (0.78 - fraction), h / 2)
            else -> ScrollPoints(w * 0.22, h / 2, w * (0.22 + fraction), h / 2)
        }
        val duration = (200 + 70 * amount).toInt().coerceIn(200, 1000).toLong()
        val before = snapshot()
        val version = ax.contentVersion
        val startX = sx.toInt().coerceIn(0, (screen.width() - 1).coerceAtLeast(0))
        val startY = sy.toInt().coerceIn(0, (screen.height() - 1).coerceAtLeast(0))
        val endX = ex.toInt().coerceIn(0, (screen.width() - 1).coerceAtLeast(0))
        val endY = ey.toInt().coerceIn(0, (screen.height() - 1).coerceAtLeast(0))
        overlays.pointAndWait(startX.toFloat(), startY.toFloat(), press = true)
        overlays.point(endX.toFloat(), endY.toFloat(), press = false, travelMs = duration)
        val path = Path().apply {
            moveTo(startX.toFloat(), startY.toFloat())
            lineTo(endX.toFloat(), endY.toFloat())
        }
        if (!dispatchPath(path, duration)) return error("gesture_failed", "스크롤 제스처를 보낼 수 없습니다")
        val waited = waitForUiSettle(version)
        return respond(
            "Scrolled $direction (amount $amount)",
            before,
            waited,
            extra = JSONObject().put("waited_ms", waited),
        )
    }

    private data class ScrollPoints(val sx: Double, val sy: Double, val ex: Double, val ey: Double)

    private fun pressGlobal(args: JSONObject): JSONObject {
        val action = args.optString("action", "").trim().lowercase(Locale.ROOT)
        val code = when (action) {
            "back" -> AccessibilityService.GLOBAL_ACTION_BACK
            "home" -> AccessibilityService.GLOBAL_ACTION_HOME
            "recents" -> AccessibilityService.GLOBAL_ACTION_RECENTS
            "notifications" -> AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS
            else -> return error("invalid_args", "action은 back, home, recents, notifications 중 하나여야 합니다")
        }
        val before = snapshot()
        val version = ax.contentVersion
        val ok = runCatching { ax.performGlobalAction(code) }.getOrDefault(false)
        if (!ok) return error("global_failed", "시스템 동작을 실행하지 못했습니다")
        val waited = waitForUiSettle(version, maxWaitMs = if (action == "home") 600L else DEFAULT_SETTLE_MS)
        return respond("Pressed $action", before, waited, extra = JSONObject().put("waited_ms", waited))
    }

    private fun openApp(args: JSONObject): JSONObject {
        val raw = args.optString("package_or_name", "").trim()
        if (raw.isEmpty()) return error("invalid_args", "package_or_name이 필요합니다")
        val query = normalizeAppQuery(raw)
        val resolved = resolveApp(query) ?: resolveApp(raw)
            ?: return error("not_found", "'$raw' 앱을 찾을 수 없습니다. 패키지 이름이나 설치된 앱 이름을 확인하세요.")
        val (pkg, label) = resolved
        val pm = ax.packageManager
        val intent = pm.getLaunchIntentForPackage(pkg)
            ?: return error("not_found", "'$query' 앱의 실행 화면이 없습니다")
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        val before = snapshot()
        val version = ax.contentVersion
        val started = runCatching { ax.startActivity(intent) }.isSuccess
        if (!started) return error("launch_failed", "'$query' 앱을 실행하지 못했습니다")
        val start = SystemClock.uptimeMillis()
        while (SystemClock.uptimeMillis() - start < 1200L) {
            if (ax.target()?.app == pkg) break
            Thread.sleep(30L)
        }
        val waited = waitForUiSettle(version, maxWaitMs = 520L)
        return respond("Opened app \"$label\" ($pkg)", before, waited, extra = JSONObject().put("waited_ms", waited))
    }

    /** Maps common spoken/English app names to package names before the label search. */
    private fun normalizeAppQuery(raw: String): String {
        val key = raw.lowercase(Locale.ROOT).replace(" ", "")
        return when (key) {
            "youtube", "유튜브", "유튜브앱" -> "com.google.android.youtube"
            "chrome", "크롬" -> "com.android.chrome"
            "kakaotalk", "카카오톡", "카톡", "카카오" -> "com.kakao.talk"
            "settings", "설정", "세팅" -> "com.android.settings"
            "phone", "전화", "전화앱", "다이얼" -> "com.google.android.dialer"
            "messages", "문자", "메시지", "sms" -> "com.google.android.apps.messaging"
            "camera", "카메라" -> "com.google.android.GoogleCamera"
            "photos", "갤러리", "포토", "사진" -> "com.google.android.apps.photos"
            "playstore", "플레이스토어", "플레이스토어앱", "구글플레이" -> "com.android.vending"
            "maps", "지도", "구글지도", "맵" -> "com.google.android.apps.maps"
            "gmail", "지메일", "메일" -> "com.google.android.gm"
            "naver", "네이버" -> "com.nhn.android.search"
            "instagram", "인스타", "인스타그램" -> "com.instagram.android"
            else -> raw
        }
    }

    private fun resolveApp(query: String): Pair<String, String>? {
        val pm = ax.packageManager
        val launch = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val activities = runCatching { pm.queryIntentActivities(launch, PackageManager.MATCH_ALL) }.getOrDefault(emptyList())
        data class Entry(val pkg: String, val label: String)
        val entries = activities.mapNotNull { info ->
            val activity = info.activityInfo ?: return@mapNotNull null
            Entry(activity.packageName, runCatching { info.loadLabel(pm)?.toString().orEmpty() }.getOrDefault(""))
        }
        val q = query.lowercase(Locale.ROOT)
        entries.firstOrNull { it.pkg == query }?.let { return it.pkg to it.label.ifBlank { it.pkg } }
        if (pm.getLaunchIntentForPackage(query) != null) {
            val label = runCatching { pm.getApplicationLabel(pm.getApplicationInfo(query, 0)).toString() }.getOrNull().orEmpty()
            return query to label.ifBlank { query }
        }
        entries.firstOrNull { it.label.equals(query, ignoreCase = true) }?.let { return it.pkg to it.label }
        entries.firstOrNull { it.label.lowercase(Locale.ROOT).startsWith(q) }?.let { return it.pkg to it.label }
        entries.firstOrNull { it.label.lowercase(Locale.ROOT).contains(q) }?.let { return it.pkg to it.label }
        entries.firstOrNull { it.pkg.lowercase(Locale.ROOT).contains(q) }?.let { return it.pkg to it.label.ifBlank { it.pkg } }
        if (pm.getLaunchIntentForPackage(query) != null) return query to query
        return null
    }

    // ---- Text / coding tools ------------------------------------------------------------

    private fun normalizeTypeMode(raw: String?): String {
        val v = raw?.trim()?.lowercase(Locale.ROOT).orEmpty()
        return when (v) {
            "replace", "append", "paste" -> v
            else -> "paste"
        }
    }

    private fun currentNodeText(node: AccessibilityNodeInfo?): String =
        if (node == null || node.isShowingHintText) "" else node.text?.toString().orEmpty()

    private fun setNodeText(node: AccessibilityNodeInfo?, fullText: String): Boolean {
        if (node == null || !node.isEditable) return false
        return runCatching {
            node.performAction(
                AccessibilityNodeInfo.ACTION_SET_TEXT,
                Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, fullText) },
            )
        }.getOrDefault(false)
    }

    private fun setNodeSelection(node: AccessibilityNodeInfo?, start: Int, end: Int): Boolean {
        if (node == null || !node.isEditable) return false
        val ok = runCatching {
            node.performAction(
                AccessibilityNodeInfo.ACTION_SET_SELECTION,
                Bundle().apply {
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, start)
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, end)
                },
            )
        }.getOrDefault(false)
        if (!ok) return false
        runCatching { node.refresh() }
        return node.textSelectionStart == start && node.textSelectionEnd == end
    }

    private fun menuAction(conn: AxConn?, id: Int): Boolean {
        if (conn == null) return false
        return runCatching { conn.performContextMenuAction(id) }.isSuccess
    }

    private fun connSelect(conn: AxConn?, start: Int, end: Int): Boolean {
        if (conn == null) return false
        return runCatching { conn.setSelection(start, end) }.isSuccess
    }

    private fun sendKeyEventVia(conn: AxConn, code: Int, meta: Int): Boolean {
        val now = SystemClock.uptimeMillis()
        return runCatching {
            conn.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0, meta))
            conn.sendKeyEvent(KeyEvent(now, now + 1, KeyEvent.ACTION_UP, code, 0, meta))
        }.isSuccess
    }

    private fun selectAllIn(node: AccessibilityNodeInfo?, conn: AxConn?, len: Int): Boolean {
        if (node != null && len > 0 && setNodeSelection(node, 0, len)) return true
        if (menuAction(conn, android.R.id.selectAll)) return true
        if (conn != null && sendKeyEventVia(conn, KeyEvent.KEYCODE_A, CTRL_META)) return true
        return len == 0 && node != null && node.isEditable
    }

    private fun moveCursorToEnd(node: AccessibilityNodeInfo?, conn: AxConn?, len: Int): Boolean {
        if (node != null && setNodeSelection(node, len, len)) return true
        if (conn != null) return sendKeyEventVia(conn, KeyEvent.KEYCODE_MOVE_END, CTRL_META)
        return len == 0
    }

    private data class PasteOutcome(val ok: Boolean, val via: String, val restoredPrev: Boolean)

    /**
     * Clipboard paste with ACTION_PASTE (then context-menu paste, then Ctrl+V) and honest guarding:
     * if the clipboard readback shows different content, nothing is pasted. The user's previous
     * clipboard is restored ~350 ms later when it was readable.
     */
    private fun clipboardPaste(text: String, node: AccessibilityNodeInfo?, conn: AxConn?): PasteOutcome {
        val cm = runCatching { ax.getSystemService(ClipboardManager::class.java) }.getOrNull()
            ?: return PasteOutcome(false, "", false)
        pendingClipboardRestore?.let(main::removeCallbacks)
        pendingClipboardRestore = null
        if (!clipboardCaptured) {
            clipboardCaptured = true
            savedClip = runCatching { cm.primaryClip }.getOrNull()
        }
        val set = runCatching { cm.setPrimaryClip(ClipData.newPlainText("joyride", text)) }.isSuccess
        if (!set) return PasteOutcome(false, "", false)
        val readBack = runCatching { cm.primaryClip }.getOrNull()
        if (readBack != null && readBack.itemCount > 0) {
            val first = runCatching { readBack.getItemAt(0)?.coerceToText(ax)?.toString().orEmpty() }.getOrDefault("")
            if (first != text && !first.contains(text)) {
                // Clipboard still holds something else — never paste stale content.
                return PasteOutcome(false, "", false)
            }
        }
        var pasted = false
        var via = ""
        if (node != null && node.isEditable) {
            pasted = runCatching { node.performAction(AccessibilityNodeInfo.ACTION_PASTE) }.getOrDefault(false)
            if (pasted) via = "clipboard_action_paste"
        }
        if (!pasted && menuAction(conn, android.R.id.paste)) {
            pasted = true
            via = "clipboard_menu_paste"
        }
        if (!pasted && conn != null) {
            pasted = sendKeyEventVia(conn, KeyEvent.KEYCODE_V, CTRL_META)
            if (pasted) via = "clipboard_key_paste"
        }
        val willRestore = savedClip != null
        val restore = Runnable {
            pendingClipboardRestore = null
            val prev = savedClip
            savedClip = null
            clipboardCaptured = false
            if (prev != null) runCatching { cm.setPrimaryClip(prev) }
        }
        if (willRestore) {
            pendingClipboardRestore = restore
            main.postDelayed(restore, 350L)
        } else {
            clipboardCaptured = false
            savedClip = null
        }
        return PasteOutcome(pasted, via, willRestore)
    }

    private fun typeText(args: JSONObject): JSONObject {
        val text = args.optString("text", "")
        if (text.isBlank() || text.length > 4000) return error("invalid_args", "text가 비어 있거나 너무 깁니다")
        val elementId = GeminiLiveTools.intArg(args, "element_id", -1, -1, Int.MAX_VALUE)
        val mode = normalizeTypeMode(args.optString("mode", "paste"))
        val submit = GeminiLiveTools.boolArg(args, "submit") || GeminiLiveTools.boolArg(args, "press_enter")
        val before = snapshot()
        val targetNode = if (elementId >= 0) before?.node(elementId) else null
        if (elementId >= 0 && targetNode == null) {
            return error("not_found", "최신 UI 트리에서 #$elementId 요소를 찾을 수 없습니다")
        }
        var version = ax.contentVersion
        if (targetNode != null) {
            if (!targetNode.editable) return error("not_editable", "#$elementId (${targetNode.role})은(는) 입력란이 아닙니다")
            if (SafetyGate.isSensitiveNode(targetNode)) {
                return error("blocked", "비밀번호·인증번호 입력란에는 대신 입력할 수 없습니다")
            }
            if (!targetNode.focused) {
                if (!clickAt(targetNode.centerX, targetNode.centerY)) return error("tap_failed", "입력란을 탭할 수 없습니다")
                waitForUiSettle(version, maxWaitMs = 280L, quietMs = 50L)
                version = ax.contentVersion
            }
        }
        val target = ax.target() ?: return error("no_window", "지금 제어할 수 있는 앱 창이 없습니다")
        val focusedNode = runCatching { ax.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }.getOrNull()
        if (focusedNode != null && (focusedNode.isPassword || SkydiveEditor.sensitive(focusedNode.inputType))) {
            return error("blocked", "비밀번호·인증번호 입력란에는 대신 입력할 수 없습니다. 사용자가 직접 입력해야 합니다.")
        }
        if (target.editor != null && (target.editor.isPassword || SkydiveEditor.sensitive(target.editor.inputType))) {
            return error("blocked", "비밀번호·인증번호 입력란에는 대신 입력할 수 없습니다. 사용자가 직접 입력해야 합니다.")
        }
        val ime = ax.inputMethod
        val conn: AxConn? = if (ime != null && ime.currentInputStarted) ime.currentInputConnection else null
        val editNode: AccessibilityNodeInfo? = focusedNode?.takeIf { it.isEditable }
        val existing = currentNodeText(editNode)
        val explicitPaste = args.has("mode") && mode == "paste"
        val usePaste = explicitPaste || text.contains('\n') || text.length > 120

        var typed = false
        var via = ""
        var clipboardRestored = false
        if (usePaste) {
            var prep = true
            if (mode == "replace" && existing.isNotEmpty()) prep = selectAllIn(editNode, conn, existing.length)
            else if (mode == "append" && existing.isNotEmpty()) prep = moveCursorToEnd(editNode, conn, existing.length)
            if (prep) {
                val outcome = clipboardPaste(text, editNode, conn)
                typed = outcome.ok
                via = outcome.via
                clipboardRestored = outcome.restoredPrev
            }
        }
        if (!typed) {
            when (mode) {
                "replace" -> {
                    if (setNodeText(editNode, text)) {
                        typed = true
                        via = "set_text"
                    } else {
                        if (existing.isNotEmpty()) selectAllIn(editNode, conn, existing.length)
                        if (SkydiveEditor.apply(ax, target, JSONObject().put("text", text), text)) {
                            typed = true
                            via = "commit_text"
                        }
                    }
                }
                "append" -> {
                    val combined = existing + text
                    if (editNode?.text != null && setNodeText(editNode, combined)) {
                        typed = true
                        via = "set_text"
                    } else {
                        if (existing.isNotEmpty()) moveCursorToEnd(editNode, conn, existing.length)
                        if (SkydiveEditor.apply(ax, target, JSONObject().put("text", text), text)) {
                            typed = true
                            via = "commit_text"
                        }
                    }
                }
                else -> {
                    if (editNode != null && editNode.isEditable && editNode.text != null) {
                        runCatching { editNode.refresh() }
                        val start = editNode.textSelectionStart.takeIf { it >= 0 }?.coerceIn(0, existing.length) ?: existing.length
                        val end = editNode.textSelectionEnd.takeIf { it >= 0 }?.coerceIn(0, existing.length) ?: existing.length
                        val replaced = existing.replaceRange(minOf(start, end), maxOf(start, end), text)
                        if (setNodeText(editNode, replaced)) {
                            typed = true
                            via = "set_text"
                        }
                    }
                    if (!typed && SkydiveEditor.apply(ax, target, JSONObject().put("text", text), text)) {
                        typed = true
                        via = "commit_text"
                    }
                }
            }
        }
        if (!typed) {
            return error("type_failed", "포커스된 입력란에 텍스트를 넣지 못했습니다. 먼저 입력란을 탭해 포커스한 뒤 다시 시도하세요.")
        }
        val submitted = if (submit) submitEditor() else false
        val waited = waitForUiSettle(version, maxWaitMs = if (submit) 520L else 360L)
        val targetText = when {
            targetNode != null -> " into #${targetNode.id} ${targetNode.role}"
            focusedNode?.className != null -> " into focused ${CompactAxTree.roleName(focusedNode.className.toString(), editable = true)}"
            else -> ""
        }
        val summary = "Typed \"${GeminiLiveTools.echo(text)}\"$targetText" +
            (if (mode != "paste") " ($mode)" else "") +
            (if (submit) (if (submitted) " and submitted" else " (submit key unavailable)") else "")
        val extra = JSONObject()
            .put("waited_ms", waited)
            .put("submitted", submitted)
            .put("mode", mode)
            .put("via", via)
            .put("clipboard_restored", clipboardRestored)
        return respond(summary, before, waited, extra = extra)
    }

    private fun submitEditor(): Boolean {
        val ime = ax.inputMethod
        val info = ime?.currentInputEditorInfo
        val activeConnection = if (ime != null && info != null && ime.currentInputStarted) ime.currentInputConnection else null
        if (activeConnection != null && info != null) {
            val action = info.imeOptions and EditorInfo.IME_MASK_ACTION
            if (action != EditorInfo.IME_ACTION_NONE && action != EditorInfo.IME_ACTION_UNSPECIFIED) {
                activeConnection.performEditorAction(action)
                return true
            }
        }
        val node = runCatching { ax.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }.getOrNull()
        if (node != null && runCatching { node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id) }.getOrDefault(false)) {
            return true
        }
        if (activeConnection != null) {
            val now = SystemClock.uptimeMillis()
            activeConnection.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, 0))
            activeConnection.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER, 0))
            return true
        }
        return false
    }

    private fun editorAction(args: JSONObject): JSONObject {
        val action = args.optString("action", "").trim().lowercase(Locale.ROOT)
        val valid = setOf("select_all", "copy", "paste", "cut", "undo", "redo", "enter", "clear", "move_cursor")
        if (action !in valid) return error("invalid_args", "action은 ${valid.joinToString("|")} 중 하나여야 합니다")
        val before = snapshot()
        val version = ax.contentVersion
        val target = ax.target() ?: return error("no_window", "지금 제어할 수 있는 텍스트 입력 창이 없습니다")
        val ime = ax.inputMethod
        val conn: AxConn? = if (ime != null && ime.currentInputStarted) ime.currentInputConnection else null
        val node = runCatching { ax.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }.getOrNull()
        if (node != null && (node.isPassword || SkydiveEditor.sensitive(node.inputType))) {
            return error("blocked", "비밀번호·인증번호 입력란에서는 편집 동작을 실행할 수 없습니다")
        }
        if (target.editor != null && (target.editor.isPassword || SkydiveEditor.sensitive(target.editor.inputType))) {
            return error("blocked", "비밀번호·인증번호 입력란에서는 편집 동작을 실행할 수 없습니다")
        }
        val existing = currentNodeText(node)
        var done = false
        var via = ""
        var detail = ""
        when (action) {
            "select_all" -> {
                done = selectAllIn(node, conn, existing.length)
                via = when {
                    done && conn != null -> "select_all"
                    done -> "ACTION_SET_SELECTION"
                    else -> ""
                }
                detail = if (existing.isNotEmpty()) "(${existing.length} chars selected)" else ""
            }
            "copy", "cut" -> {
                val nodeAction = if (action == "copy") AccessibilityNodeInfo.ACTION_COPY else AccessibilityNodeInfo.ACTION_CUT
                if (node != null && node.isEditable) {
                    done = runCatching { node.performAction(nodeAction) }.getOrDefault(false)
                    if (done) via = if (action == "copy") "ACTION_COPY" else "ACTION_CUT"
                }
                if (!done) {
                    val menu = if (action == "copy") android.R.id.copy else android.R.id.cut
                    done = menuAction(conn, menu)
                    if (done) via = "${action}_menu"
                }
                if (!done && conn != null) {
                    done = sendKeyEventVia(conn, if (action == "copy") KeyEvent.KEYCODE_C else KeyEvent.KEYCODE_X, CTRL_META)
                    if (done) via = if (action == "copy") "ctrl+c" else "ctrl+x"
                }
            }
            "paste" -> {
                val textArg = args.optString("text", "")
                if (textArg.isNotEmpty()) {
                    if (textArg.length > 8000) return error("invalid_args", "text가 너무 깁니다")
                    val outcome = clipboardPaste(textArg, node, conn)
                    done = outcome.ok
                    via = outcome.via
                    detail = if (outcome.restoredPrev) "(clipboard restored)" else ""
                } else {
                    if (node != null && node.isEditable) {
                        done = runCatching { node.performAction(AccessibilityNodeInfo.ACTION_PASTE) }.getOrDefault(false)
                        if (done) via = "ACTION_PASTE"
                    }
                    if (!done && menuAction(conn, android.R.id.paste)) {
                        done = true
                        via = "paste_menu"
                    }
                    if (!done && conn != null) {
                        done = sendKeyEventVia(conn, KeyEvent.KEYCODE_V, CTRL_META)
                        if (done) via = "ctrl+v"
                    }
                }
            }
            "undo", "redo" -> {
                val menu = if (action == "undo") android.R.id.undo else android.R.id.redo
                done = menuAction(conn, menu)
                if (done) via = "${action}_menu"
                if (!done && conn != null) {
                    done = if (action == "undo") sendKeyEventVia(conn, KeyEvent.KEYCODE_Z, CTRL_META)
                    else sendKeyEventVia(conn, KeyEvent.KEYCODE_Y, CTRL_META)
                    if (done) via = if (action == "undo") "ctrl+z" else "ctrl+y"
                }
            }
            "enter" -> {
                done = submitEditor()
                via = if (done) "ime_action" else ""
            }
            "clear" -> {
                if (node != null && node.isEditable && node.text != null && node.text.toString().isEmpty()) {
                    done = true
                    via = "already_empty"
                    detail = "(field already empty)"
                }
                if (!done && setNodeText(node, "")) {
                    done = true
                    via = "ACTION_SET_TEXT"
                }
                if (!done && node != null && conn != null && existing.isNotEmpty()) {
                    if (setNodeSelection(node, 0, existing.length)) {
                        done = sendKeyEventVia(conn, KeyEvent.KEYCODE_DEL, 0)
                        if (done) via = "clear_del"
                    }
                }
                if (done && node != null) {
                    runCatching { node.refresh() }
                    detail = if (currentNodeText(node).isEmpty()) "(field is now empty)" else "(clear requested)"
                }
            }
            "move_cursor" -> {
                val hasStart = args.has("start")
                val hasEnd = args.has("end")
                if (!hasStart && !hasEnd) return error("invalid_args", "move_cursor에는 start(또는 end) 문자가 필요합니다")
                var start = if (hasStart) GeminiLiveTools.intArg(args, "start", -1, -1, 1_000_000) else -1
                var end = if (hasEnd) GeminiLiveTools.intArg(args, "end", -1, -1, 1_000_000) else -1
                if (start < 0) start = end
                if (end < 0) end = start
                if (start < 0 || end < 0) return error("invalid_args", "start/end는 0 이상이어야 합니다")
                if (existing.isNotEmpty()) {
                    start = start.coerceIn(0, existing.length)
                    end = end.coerceIn(0, existing.length)
                }
                done = setNodeSelection(node, start, end)
                if (done) via = "ACTION_SET_SELECTION"
                if (!done && conn != null) {
                    val s = start
                    val e = end
                    done = connSelect(conn, s, e)
                    if (done) via = "setSelection"
                }
                detail = "(selection [$start,$end])"
            }
        }
        if (!done) {
            return error("action_failed", "이 앱은 '$action' 동작을 거부했거나 지원하지 않습니다.")
        }
        val waited = waitForUiSettle(version, maxWaitMs = 360L)
        return respond(
            "Editor $action $detail via $via".trim(),
            before,
            waited,
            extra = JSONObject().put("waited_ms", waited).put("action", action).put("via", via),
        )
    }

    private fun pressKey(args: JSONObject): JSONObject {
        val combo = KeyComboParser.parse(args.optString("key", ""))
            ?: return error("invalid_args", "key가 올바르지 않습니다. 예: enter, tab, esc, ctrl+c, ctrl+shift+z, arrow_down")
        val repeat = GeminiLiveTools.intArg(args, "repeat", 1, 1, 20)
        val before = snapshot()
        val version = ax.contentVersion
        var sent = 0
        var method = "ime"
        var via = ""
        var hint = ""
        if (JoyrideImeBridge.isConnected()) {
            var ok = true
            for (i in 0 until repeat) {
                if (!JoyrideImeBridge.sendKeyCombo(combo)) {
                    ok = false
                    break
                }
                sent++
                if (i < repeat - 1) runCatching { Thread.sleep(18L) }
            }
            if (ok && sent > 0) via = "JoyrideIme"
            if (!ok) sent = 0
        }
        if (sent == 0) {
            method = "accessibility_fallback"
            val fb = accessibilityPressKey(combo, repeat)
            sent = fb.sent
            via = fb.via
            hint = fb.hint
        }
        if (sent == 0) {
            val msg = "키 '${combo.label()}'를 보낼 수 없습니다. " +
                hint.ifBlank { "Joyride 키보드를 입력기로 선택해야 이 키를 보낼 수 있습니다. (설정 → 키보드 → Joyride 키보드)" }
            return JSONObject().put("ok", false).put("error", "key_failed").put("method", method)
                .put("key", combo.label()).put("message", msg).put("hint", msg.substringAfter("보낼 수 없습니다. "))
        }
        val waited = waitForUiSettle(version, maxWaitMs = 320L)
        val extra = JSONObject()
            .put("waited_ms", waited)
            .put("method", method)
            .put("via", via)
            .put("key", combo.label())
            .put("repeat", sent)
        if (hint.isNotEmpty()) extra.put("hint", hint)
        return respond(
            "Pressed ${combo.label()}" + (if (repeat > 1) " x$sent" else "") + " ($method)",
            before,
            waited,
            extra = extra,
        )
    }

    private data class FallbackKeyResult(val sent: Int, val via: String, val hint: String = "")

    private fun accessibilityPressKey(combo: KeyComboParser.KeyCombo, repeat: Int): FallbackKeyResult {
        val node = runCatching { ax.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }.getOrNull()
        val ime = ax.inputMethod
        val conn: AxConn? = if (ime != null && ime.currentInputStarted) ime.currentInputConnection else null
        val editable = node != null && node.isEditable
        val key = combo.key
        val needIme = "Joyride 키보드를 입력기로 선택하면 '${combo.label()}' 키를 보낼 수 있습니다. (설정 → 키보드 → Joyride 키보드)"

        if (combo.ctrl || combo.alt) {
            val ctrlOnly = combo.ctrl && !combo.shift && !combo.alt
            when {
                ctrlOnly && key == "a" -> {
                    val ok = selectAllIn(node, conn, currentNodeText(node).length)
                    return if (ok) FallbackKeyResult(1, "select_all") else FallbackKeyResult(0, "", needIme)
                }
                ctrlOnly && (key == "c" || key == "x") -> {
                    val act = if (key == "c") AccessibilityNodeInfo.ACTION_COPY else AccessibilityNodeInfo.ACTION_CUT
                    var ok = node != null && node.isEditable && runCatching { node.performAction(act) }.getOrDefault(false)
                    if (!ok && conn != null) {
                        ok = menuAction(conn, if (key == "c") android.R.id.copy else android.R.id.cut)
                    }
                    return if (ok) FallbackKeyResult(1, if (key == "c") "ACTION_COPY" else "ACTION_CUT") else FallbackKeyResult(0, "", needIme)
                }
                ctrlOnly && key == "v" -> {
                    var ok = node != null && node.isEditable && runCatching { node.performAction(AccessibilityNodeInfo.ACTION_PASTE) }.getOrDefault(false)
                    if (!ok) ok = menuAction(conn, android.R.id.paste)
                    return if (ok) FallbackKeyResult(1, "ACTION_PASTE") else FallbackKeyResult(0, "", needIme)
                }
                ctrlOnly && key == "z" -> {
                    val ok = menuAction(conn, android.R.id.undo)
                    return if (ok) FallbackKeyResult(1, "undo") else FallbackKeyResult(0, "", needIme)
                }
                (ctrlOnly && key == "y") || (combo.ctrl && combo.shift && !combo.alt && key == "z") -> {
                    val ok = menuAction(conn, android.R.id.redo)
                    return if (ok) FallbackKeyResult(1, "redo") else FallbackKeyResult(0, "", needIme)
                }
                else -> return FallbackKeyResult(0, "", needIme)
            }
        }
        if (key == "escape" || key == "back") {
            val ok = runCatching { ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK) }.getOrDefault(false)
            return if (ok) FallbackKeyResult(repeat, "global_back") else FallbackKeyResult(0, "", needIme)
        }
        if (key == "enter") {
            var done = 0
            for (i in 0 until repeat) {
                var ok = submitEditor()
                if (!ok && conn != null) ok = sendKeyEventVia(conn, KeyEvent.KEYCODE_ENTER, 0)
                if (!ok && editable) ok = setNodeText(node, currentNodeText(node) + "\n")
                if (!ok) break
                done++
            }
            return if (done > 0) FallbackKeyResult(done, "ime_action_or_newline") else FallbackKeyResult(0, "", needIme)
        }
        val code = JoyrideImeBridge.keyCodeFor(key)
        if (code != null && conn != null) {
            var done = 0
            for (i in 0 until repeat) {
                if (!sendKeyEventVia(conn, code, 0)) break
                done++
                if (i < repeat - 1) runCatching { Thread.sleep(18L) }
            }
            if (done > 0) return FallbackKeyResult(done, "send_key_event")
        }
        // Node-level text fallbacks without an InputConnection (simple EditTexts).
        if (editable && (key == "backspace" || key == "delete")) {
            var cur = currentNodeText(node)
            var ok = true
            for (i in 0 until repeat) {
                runCatching { node.refresh() }
                val len = cur.length
                val rawStart = node.textSelectionStart.takeIf { it >= 0 }?.coerceIn(0, len) ?: len
                val rawEnd = node.textSelectionEnd.takeIf { it >= 0 }?.coerceIn(0, len) ?: len
                val s = minOf(rawStart, rawEnd)
                val e = maxOf(rawStart, rawEnd)
                val ns: Int
                val ne: Int
                if (s != e) {
                    cur = cur.removeRange(s, e)
                    ns = s
                    ne = s
                } else if (key == "backspace") {
                    if (s == 0) break
                    cur = cur.removeRange(s - 1, s)
                    ns = s - 1
                    ne = s - 1
                } else {
                    if (s >= len) break
                    cur = cur.removeRange(s, s + 1)
                    ns = s
                    ne = s
                }
                if (!setNodeText(node, cur)) {
                    ok = false
                    break
                }
                setNodeSelection(node, ns, ne)
            }
            if (ok) return FallbackKeyResult(repeat, "set_text_edit")
        }
        if (editable && !combo.ctrl && !combo.alt && (key.length == 1 || key == "space" || key == "tab")) {
            val insert = when (key) {
                "space" -> " "
                "tab" -> "\t"
                else -> key
            }
            runCatching { node.refresh() }
            val existing = currentNodeText(node)
            val len = existing.length
            val s = node.textSelectionStart.takeIf { it >= 0 }?.coerceIn(0, len) ?: len
            val e = node.textSelectionEnd.takeIf { it >= 0 }?.coerceIn(0, len) ?: len
            val next = existing.replaceRange(minOf(s, e), maxOf(s, e), insert.repeat(repeat))
            if (setNodeText(node, next)) {
                setNodeSelection(node, s + insert.length * repeat, s + insert.length * repeat)
                return FallbackKeyResult(repeat, "set_text_insert")
            }
        }
        // No usable input connection/editor: the key truly needs the Joyride IME.
        return FallbackKeyResult(0, "", needIme)
    }

    private fun pointAt(args: JSONObject): JSONObject {
        val x = GeminiLiveTools.coord(args, "x")
        val y = GeminiLiveTools.coord(args, "y")
        if (x.isNaN() || y.isNaN()) return error("invalid_args", "x, y 좌표가 필요합니다")
        val px = CoordinateMapper.toPixels(x, y, screen.width(), screen.height())
        overlays.point(px[0].toFloat(), px[1].toFloat(), press = false)
        val label = args.optString("label", "").trim().take(120)
        if (label.isNotEmpty()) overlays.announce(label)
        return JSONObject().put("ok", true)
            .put("result", "Pointed at ($x,$y)" + if (label.isEmpty()) "" else " with label \"$label\"")
    }

    // ---- Screen drawings (overlay ink) ---------------------------------------------------

    private fun drawInk(args: JSONObject): JSONObject {
        val path = args.optJSONArray("path")
        if (path == null || path.length() == 0) return error("invalid_args", "path(점 목록)가 필요합니다")
        val text = args.optString("text", "").trim().take(300)
        val color = args.optString("color", "").trim()
        val size = GeminiLiveTools.doubleArg(args, "size", 6.0, 1.0, 16.0)
        val xy = JSONArray()
        val limit = minOf(path.length(), 128)
        for (i in 0 until limit) {
            val point = path.optJSONObject(i) ?: continue
            val x = point.optDouble("x", Double.NaN)
            val y = point.optDouble("y", Double.NaN)
            if (!x.isFinite() || !y.isFinite()) continue
            xy.put(x.coerceIn(0.0, 999.0).toInt())
            xy.put(y.coerceIn(0.0, 999.0).toInt())
        }
        val points = xy.length() / 2
        if (text.isNotEmpty()) {
            if (points < 1) return error("invalid_args", "캡션을 그리려면 path에 점이 1개 필요합니다")
        } else if (points < 2) {
            return error("invalid_args", "선을 그리려면 path에 점이 2개 이상 필요합니다")
        }
        if (points > 64) return error("invalid_args", "path는 최대 64개 점까지 그릴 수 있습니다")
        val params = JSONObject().put("xy", xy).put("size", size)
        if (text.isNotEmpty()) params.put("text", text)
        if (color.isNotEmpty()) params.put("color", color)
        val ok = overlays.draw(params, 1000, 1000)
        if (!ok) return error("ink_failed", "화면에 그리지 못했습니다")
        return JSONObject().put("ok", true)
            .put("result", if (text.isNotEmpty()) "Caption \"$text\" shown" else "Drew ${points}-point stroke")
    }

    private fun drawStrokes(args: JSONObject): JSONObject {
        val parsed = GestureGeometry.parseDrawStrokes(args)
        if (parsed.strokes.isEmpty()) {
            return error("invalid_args", "strokes에 유효한 점(points)이 필요합니다 (최대 12개 스트로크, 스트로크당 120점)")
        }
        val w = screen.width()
        val h = screen.height()
        val before = snapshot()
        val version = ax.contentVersion
        var completed = 0
        for ((index, stroke) in parsed.strokes.withIndex()) {
            val pxPts = stroke.points.map {
                val p = CoordinateMapper.toPixels(it.x, it.y, w, h)
                GestureGeometry.Pt(p[0].toDouble(), p[1].toDouble())
            }
            val startPx = pxPts.first()
            overlays.pointAndWait(startPx.x.toFloat(), startPx.y.toFloat(), press = true)
            val path = buildQuadPath(pxPts)
            val smoothPx = GestureGeometry.smoothSamples(pxPts, samplesPerSegment = 8)
            val flat = FloatArray(smoothPx.size * 2)
            for (i in smoothPx.indices) {
                flat[i * 2] = smoothPx[i].x.toFloat()
                flat[i * 2 + 1] = smoothPx[i].y.toFloat()
            }
            overlays.trace(flat, stroke.durationMs)
            val strokes: List<GestureDescription.StrokeDescription> = if (stroke.holdMs > 0L) {
                val startPath = Path().apply { moveTo(pxPts.first().x.toFloat(), pxPts.first().y.toFloat()) }
                val holdStroke = GestureDescription.StrokeDescription(startPath, 0L, stroke.holdMs, true)
                listOf(holdStroke, holdStroke.continueStroke(path, 0L, stroke.durationMs, false))
            } else {
                listOf(GestureDescription.StrokeDescription(path, 0L, stroke.durationMs))
            }
            val ok = dispatchStrokes(strokes, stroke.holdMs + stroke.durationMs + 1500L)
            if (!ok) {
                return error("gesture_failed", "그리기 스트로크를 보낼 수 없습니다 (stroke ${index + 1}/${parsed.strokes.size})")
            }
            val endPx = smoothPx.last()
            overlays.pulse(endPx.x.toFloat(), endPx.y.toFloat())
            completed++
        }
        val waited = waitForUiSettle(version)
        val summary = "Drew $completed/${parsed.strokes.size} stroke(s)" +
            (if (parsed.droppedStrokes > 0) " (dropped ${parsed.droppedStrokes})" else "") +
            (if (parsed.truncatedPoints > 0) " (points truncated ${parsed.truncatedPoints})" else "") +
            (if (parsed.invalidPoints > 0) " (invalid points ${parsed.invalidPoints})" else "")
        return respond(
            summary,
            before,
            waited,
            extra = JSONObject()
                .put("waited_ms", waited)
                .put("strokes", completed)
                .put("dropped_strokes", parsed.droppedStrokes)
                .put("truncated_points", parsed.truncatedPoints),
        )
    }

    /** Quadratic-Bezier midpoint smoothing: p0 → quadTo(p1, mid(p1,p2)) → … → quadTo(last, last). */
    private fun buildQuadPath(points: List<GestureGeometry.Pt>): Path {
        val path = Path()
        if (points.isEmpty()) return path
        path.moveTo(points[0].x.toFloat(), points[0].y.toFloat())
        if (points.size == 1) return path
        if (points.size == 2) {
            path.lineTo(points[1].x.toFloat(), points[1].y.toFloat())
            return path
        }
        for (i in 1 until points.size - 1) {
            val ctrl = points[i]
            val next = points[i + 1]
            path.quadTo(ctrl.x.toFloat(), ctrl.y.toFloat(), ((ctrl.x + next.x) / 2.0).toFloat(), ((ctrl.y + next.y) / 2.0).toFloat())
        }
        val last = points.last()
        path.quadTo(last.x.toFloat(), last.y.toFloat(), last.x.toFloat(), last.y.toFloat())
        return path
    }

    private fun clearInk(): JSONObject {
        overlays.draw(JSONObject().put("clear", true), 1000, 1000)
        return JSONObject().put("ok", true).put("result", "Cleared ink and captions")
    }

    // ---- Batch --------------------------------------------------------------------------

    private fun batch(call: ToolCallRequest, args: JSONObject): JSONObject {
        val parsed = BatchSteps.parse(args)
        if (parsed.error != null) return error("invalid_args", parsed.error)
        val steps = parsed.steps
        val total = steps.size
        val before = snapshot()
        val startAt = SystemClock.uptimeMillis()
        val summaries = JSONArray()
        var failedIndex = -1
        var failedResult: JSONObject? = null
        var completed = 0
        batchDepth += 1
        try {
            for ((i, step) in steps.withIndex()) {
                if (closed) {
                    failedIndex = i
                    failedResult = error("closed", "세션이 종료되었습니다")
                    break
                }
                Log.d(TAG, StallGuard.batchStepBadge(i + 1, total, step.tool, step.args))
                val stepCall = ToolCallRequest("batch-${call.id}-$i", step.tool, step.args)
                val result = executeInternal(stepCall)
                val ok = result.optBoolean("ok", false)
                val brief = JSONObject().put("step", i + 1).put("tool", step.tool).put("ok", ok)
                if (ok) {
                    val text = result.optString("result", "").let { if (it.isBlank()) result.optString("summary", "") else it }
                    if (text.isNotBlank()) brief.put("result", text.take(180))
                    completed++
                } else {
                    brief.put("error", result.optString("error", "failed"))
                    brief.put("message", result.optString("message", "").take(200))
                }
                summaries.put(brief)
                if (!ok) {
                    failedIndex = i
                    failedResult = result
                    break
                }
            }
        } finally {
            batchDepth -= 1
        }
        val totalMs = SystemClock.uptimeMillis() - startAt
        if (failedResult != null) {
            val snap = finalizeState(before)
            val code = failedResult.optString("error", "step_failed")
            val message = failedResult.optString("message", "")
            val state = JSONObject().put("tree_changed", before?.fingerprint != snap?.fingerprint)
            if (snap != null) {
                state.put("package", snap.packageName)
                state.put("elements", snap.nodes.size)
                state.put("ax", snap.text)
            } else {
                state.put("ax", "No accessible window right now.")
            }
            return JSONObject().put("ok", false)
                .put("error", code)
                .put("message", "step ${failedIndex + 1}/$total (${steps[failedIndex].tool}) failed: $message")
                .put("failed_step", failedIndex + 1)
                .put("completed", completed)
                .put("steps", summaries)
                .put("waited_ms", totalMs)
                .put("state", state)
        }
        return respond(
            "Batch done: $completed/$total steps",
            before,
            totalMs,
            extra = JSONObject().put("completed", completed).put("steps", summaries),
        )
    }

    private fun finalizeState(before: AxSnapshot?): AxSnapshot? {
        val capture = callbacks.startCaptureFrame(false)
        val snap = snapshot(force = true)
        callbacks.awaitCaptureFrame(capture)
        callbacks.onSnapshot(snap)
        return snap
    }

    private fun refreshScreen(): JSONObject {
        val before = latest
        val capture = callbacks.startCaptureFrame(true)
        val snap = snapshot(force = true)
        callbacks.awaitCaptureFrame(capture)
        callbacks.onSnapshot(snap)
        val changed = before?.fingerprint != snap?.fingerprint
        val state = JSONObject()
            .put("tree_changed", changed)
            .put("ax", snap?.text ?: "No accessible window right now (screen locked or unsupported window).")
        if (snap != null) state.put("package", snap.packageName).put("elements", snap.nodes.size)
        return JSONObject().put("ok", true)
            .put("result", "Fresh screen frame sent" + (if (snap == null) "" else "; updated UI tree (${snap.nodes.size} elements)"))
            .put("state", state)
    }

    private fun waitMs(args: JSONObject): JSONObject {
        val ms = GeminiLiveTools.intArg(args, "ms", 300, 0, 2000)
        val before = snapshot()
        val startVersion = ax.contentVersion
        val start = SystemClock.uptimeMillis()
        var firstChangeAt = 0L
        while (SystemClock.uptimeMillis() - start < ms) {
            if (ax.contentVersion != startVersion) {
                if (firstChangeAt == 0L) firstChangeAt = SystemClock.uptimeMillis()
                val quiet = SystemClock.uptimeMillis() - maxOf(ax.lastContentAt, firstChangeAt)
                if (quiet >= 90L) break
            }
            try {
                Thread.sleep(16L)
            } catch (_: InterruptedException) {
                break
            }
        }
        val waited = SystemClock.uptimeMillis() - start
        val capture = if (ax.contentVersion != startVersion) callbacks.startCaptureFrame(false) else null
        val snap = snapshot(force = true)
        callbacks.awaitCaptureFrame(capture)
        callbacks.onSnapshot(snap)
        val changed = before?.fingerprint != snap?.fingerprint
        val state = JSONObject().put("tree_changed", changed)
            .put("ax", snap?.text ?: "No accessible window right now.")
        return JSONObject().put("ok", true)
            .put("result", "Waited ${waited}ms")
            .put("state", state)
    }

    // ---- Plumbing ----------------------------------------------------------------------

    /** Human/model-readable before→after delta: neutral "done"/"screen updated" — never a scary "unchanged" nudge. */
    private fun actionDelta(before: AxSnapshot?, after: AxSnapshot?, changed: Boolean): String {
        val from = before?.packageName
        val to = after?.packageName
        if (from != null && to != null && from != to) return " · 앱 전환: $from → $to"
        if (changed) return " · screen updated"
        return " · done"
    }

    private fun respond(
        summary: String,
        before: AxSnapshot?,
        waitedMs: Long,
        extra: JSONObject? = null,
    ): JSONObject {
        // Inside a batch, each step returns only a compact summary; the batch end sends ONE fresh tree.
        if (batchDepth > 0) {
            val compact = JSONObject().put("ok", true).put("result", summary)
            if (extra != null) {
                val keys = extra.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    if (key == "steps") continue
                    compact.put(key, extra.opt(key))
                }
            }
            return compact
        }
        // Overlap the JPEG encode on the vision thread with the AX tree read on this tool thread.
        val capture = callbacks.startCaptureFrame(false)
        val snap = snapshot(force = true)
        callbacks.awaitCaptureFrame(capture)
        callbacks.onSnapshot(snap)
        val changed = before?.fingerprint != snap?.fingerprint
        val fromPkg = before?.packageName
        val toPkg = snap?.packageName
        val switched = fromPkg != null && toPkg != null && fromPkg != toPkg
        val result = JSONObject().put("ok", true)
            .put("result", summary + actionDelta(before, snap, changed))
            .put("waited_ms", waitedMs)
            .put("screen_changed", changed)
            .put("app_switched", switched)
        if (fromPkg != null) result.put("before_package", fromPkg)
        if (toPkg != null) result.put("after_package", toPkg)
        if (extra != null) {
            val keys = extra.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                result.put(key, extra.opt(key))
            }
        }
        val state = JSONObject().put("tree_changed", changed)
        if (snap != null) {
            state.put("package", snap.packageName)
            state.put("elements", snap.nodes.size)
            // Always return the crisp fresh compact AX tree so the model never thinks it must refresh.
            state.put("ax", snap.text)
        } else {
            state.put("ax", "No accessible window right now.")
        }
        result.put("state", state)
        return result
    }

    private fun error(code: String, message: String): JSONObject =
        JSONObject().put("ok", false).put("error", code).put("message", message)

    /** 1:1 screen-coordinate tap through Joyride's pointer animation + 70 ms gesture (always on main). */
    private fun clickAt(px: Int, py: Int, glide: Boolean = true): Boolean {
        if (screen.width() <= 0 || screen.height() <= 0) return false
        val x = px.coerceIn(0, screen.width() - 1)
        val y = py.coerceIn(0, screen.height() - 1)
        if (glide) overlays.pointAndWait(x.toFloat(), y.toFloat(), press = true)
        val params = JSONObject().put("x", x).put("y", y)
        return awaitGesture { done ->
            // SkydiveGesture/pointer touch views and animators: must run on the main looper thread.
            main.post { gesture.apply("click", params, screen.width(), screen.height(), done) }
        }
    }

    private fun awaitGesture(start: ((Boolean) -> Unit) -> Unit): Boolean {
        val latch = CountDownLatch(1)
        val ok = AtomicBoolean(false)
        start { result ->
            ok.set(result)
            latch.countDown()
        }
        latch.await(2000L, TimeUnit.MILLISECONDS)
        return ok.get()
    }

    private fun dispatchStrokes(strokes: List<GestureDescription.StrokeDescription>, timeoutMs: Long): Boolean {
        if (strokes.isEmpty()) return false
        val builder = GestureDescription.Builder()
        for (s in strokes) builder.addStroke(s)
        val gesture = builder.build()
        val latch = CountDownLatch(1)
        val ok = AtomicBoolean(false)
        val callback = object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(description: GestureDescription) {
                ok.set(true)
                latch.countDown()
            }

            override fun onCancelled(description: GestureDescription) {
                ok.set(false)
                latch.countDown()
            }
        }
        val accepted = runCatching { ax.dispatchGesture(gesture, callback, main) }.getOrDefault(false)
        if (!accepted) return false
        latch.await(timeoutMs.coerceAtLeast(1500L), TimeUnit.MILLISECONDS)
        return ok.get()
    }

    private fun dispatchPath(path: Path, durationMs: Long): Boolean {
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceAtLeast(1L))
        return dispatchStrokes(listOf(stroke), durationMs + 1500L)
    }

    /**
     * Smart short poll: returns as soon as the window content changed and stayed quiet for [quietMs],
     * or when [maxWaitMs] elapses. Never sleeps a fixed 2 seconds.
     */
    private fun waitForUiSettle(versionBefore: Long, maxWaitMs: Long = DEFAULT_SETTLE_MS, quietMs: Long = QUIET_MS): Long {
        val start = SystemClock.uptimeMillis()
        var changed = false
        while (SystemClock.uptimeMillis() - start < maxWaitMs) {
            val now = SystemClock.uptimeMillis()
            if (!changed && ax.contentVersion != versionBefore) changed = true
            if (changed && now - start >= MIN_SETTLE_MS && now - ax.lastContentAt >= quietMs) break
            try {
                Thread.sleep(16L)
            } catch (_: InterruptedException) {
                break
            }
        }
        return SystemClock.uptimeMillis() - start
    }

    override fun close() {
        closed = true
        main.removeCallbacks(overlayRefresh)
        pendingClipboardRestore?.let(main::removeCallbacks)
        overlays.cancelConfirm(null)
    }
}
