package inc.`fun`.joyride.live

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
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

/**
 * Executes Gemini Live function calls on the device (all calls are serialized on the session's worker thread).
 *
 * Every UI-mutating action:
 *  1. checks [SafetyGate],
 *  2. performs the gesture / accessibility action,
 *  3. smart-polls for content change (early exit, capped),
 *  4. returns the fresh compact AX tree in the tool response and asks for an immediate new JPEG frame.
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
        private const val CONFIRM_TIMEOUT_MS = 15_000L
        private const val DEFAULT_SETTLE_MS = 600L
        private const val MIN_SETTLE_MS = 90L
        private const val QUIET_MS = 70L
    }

    private val main = Handler(Looper.getMainLooper())
    @Volatile private var latest: AxSnapshot? = null
    @Volatile private var latestVersion: Long = -1L
    @Volatile private var closed = false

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
        // Visibly show on the overlay that a tool actually fired (▶ open_app("youtube") …),
        // so the user can tell a real tool call from a speech-only stall.
        callbacks.onStatus(StallGuard.toolBadge(call.name, call.args))
        val result = executeInternal(call)
        if (result.optBoolean("ok", false)) {
            val summary = result.optString("result", "").replace(Regex("\\s+"), " ").trim()
            callbacks.onStatus("✓ " + (if (summary.isEmpty()) call.name else summary).let { if (it.length > 48) it.take(47) + "…" else it })
        } else {
            callbacks.onStatus(StallGuard.errorBadge(result.optString("message", result.optString("error", ""))))
        }
        return result
    }

    private fun executeInternal(call: ToolCallRequest): JSONObject {
        if (closed) return error("closed", "세션이 종료되었습니다")
        require(Looper.myLooper() != Looper.getMainLooper()) { "Tools run on the session worker thread" }
        val before = snapshot()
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
            GeminiLiveTools.LONG_PRESS -> longPress(args)
            GeminiLiveTools.SWIPE -> swipe(args)
            GeminiLiveTools.SCROLL -> scroll(args)
            GeminiLiveTools.PRESS_GLOBAL -> pressGlobal(args)
            GeminiLiveTools.OPEN_APP -> openApp(args)
            GeminiLiveTools.TYPE_TEXT -> typeText(args)
            GeminiLiveTools.POINT_AT -> pointAt(args)
            GeminiLiveTools.DRAW_INK -> drawInk(args)
            GeminiLiveTools.CLEAR_INK -> clearInk()
            GeminiLiveTools.REFRESH_SCREEN -> refreshScreen()
            GeminiLiveTools.WAIT_MS -> waitMs(args)
            else -> error("unknown_tool", "알 수 없는 도구: ${call.name}")
        }
    }

    // ---- Tools -------------------------------------------------------------------------

    private fun tapElement(args: JSONObject): JSONObject {
        val id = GeminiLiveTools.intArg(args, "id", -1, -1, Int.MAX_VALUE)
        if (id < 0) return error("invalid_args", "id 값이 필요합니다")
        val before = snapshot()
            ?: return error("no_window", "지금 제어할 수 있는 앱 창이 없습니다(잠금 화면이거나 접근성 서비스 연결 안 됨).")
        val node = before.node(id)
            ?: return error("not_found", "최신 UI 트리에서 #$id 요소를 찾을 수 없습니다. 아래 state.ax의 새 #id를 확인하세요.")
        val w = screen.width().coerceAtLeast(1)
        val h = screen.height().coerceAtLeast(1)
        // AX bounds can extend past the screen edge; clamp the center so the gesture is never rejected.
        val cx = node.centerX.coerceIn(0, w - 1)
        val cy = node.centerY.coerceIn(0, h - 1)
        val version = ax.contentVersion
        // Glide Joy smoothly onto the target first; the press ripples on arrival so the tap syncs with it.
        overlays.pointAndWait(cx.toFloat(), cy.toFloat(), press = true)
        // Prefer the accessibility ACTION_CLICK of the smallest clickable node at the center; nodes that
        // reject it (custom-drawn, games, some WebViews/Compose) fall back to a real dispatchGesture tap.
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

    private fun longPress(args: JSONObject): JSONObject {
        val x = GeminiLiveTools.coord(args, "x")
        val y = GeminiLiveTools.coord(args, "y")
        if (x.isNaN() || y.isNaN()) return error("invalid_args", "x, y 좌표가 필요합니다")
        val duration = GeminiLiveTools.intArg(args, "duration_ms", 650, 300, 2500).toLong()
        val px = CoordinateMapper.toPixels(x, y, screen.width(), screen.height())
        val before = snapshot()
        val version = ax.contentVersion
        overlays.pointAndWait(px[0].toFloat(), px[1].toFloat(), press = true)
        val ok = dispatchPath(Path().apply { moveTo(px[0].toFloat(), px[1].toFloat()) }, duration)
        if (!ok) return error("gesture_failed", "길게 누르기를 보낼 수 없습니다")
        val waited = waitForUiSettle(version)
        return respond("Long-pressed ($x,$y) for ${duration}ms", before, waited, extra = JSONObject().put("waited_ms", waited))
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

    private fun typeText(args: JSONObject): JSONObject {
        val text = args.optString("text", "")
        if (text.isBlank() || text.length > 4000) return error("invalid_args", "text가 비어 있거나 너무 깁니다")
        val elementId = GeminiLiveTools.intArg(args, "element_id", -1, -1, Int.MAX_VALUE)
        val submit = GeminiLiveTools.boolArg(args, "submit")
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
        val params = JSONObject().put("text", text)
        var typed = runCatching { SkydiveEditor.apply(ax, target, params, text) }.getOrDefault(false)
        if (!typed && focusedNode != null && focusedNode.isEditable && !focusedNode.isPassword &&
            !SkydiveEditor.sensitive(focusedNode.inputType)
        ) {
            // Editors with no IME connection: replace the current selection/text via ACTION_SET_TEXT.
            val existing = if (focusedNode.isShowingHintText) "" else focusedNode.text?.toString().orEmpty()
            val startSel = focusedNode.textSelectionStart.takeIf { it >= 0 }?.coerceIn(0, existing.length) ?: existing.length
            val endSel = focusedNode.textSelectionEnd.takeIf { it >= 0 }?.coerceIn(0, existing.length) ?: existing.length
            val replaced = existing.replaceRange(minOf(startSel, endSel), maxOf(startSel, endSel), text)
            typed = focusedNode.performAction(
                AccessibilityNodeInfo.ACTION_SET_TEXT,
                Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, replaced) },
            )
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
            (if (submit) (if (submitted) " and submitted" else " (submit key unavailable)") else "")
        return respond(summary, before, waited, extra = JSONObject().put("waited_ms", waited).put("submitted", submitted))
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
        // The ink canvas speaks normalized 0..1000 as its "picture" space, matching every other tool.
        val params = JSONObject().put("xy", xy).put("size", size)
        if (text.isNotEmpty()) params.put("text", text)
        if (color.isNotEmpty()) params.put("color", color)
        val ok = overlays.draw(params, 1000, 1000)
        if (!ok) return error("ink_failed", "화면에 그리지 못했습니다")
        return JSONObject().put("ok", true)
            .put("result", if (text.isNotEmpty()) "Caption \"$text\" shown" else "Drew ${points}-point stroke")
    }

    private fun clearInk(): JSONObject {
        overlays.draw(JSONObject().put("clear", true), 1000, 1000)
        return JSONObject().put("ok", true).put("result", "Cleared ink and captions")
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
        // Glide Joy to the target and hover briefly; its press ripple fires exactly on arrival.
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

    private fun dispatchPath(path: Path, durationMs: Long): Boolean {
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceAtLeast(1L))
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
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
        latch.await(durationMs + 1500L, TimeUnit.MILLISECONDS)
        return ok.get()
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
        overlays.cancelConfirm(null)
    }
}
