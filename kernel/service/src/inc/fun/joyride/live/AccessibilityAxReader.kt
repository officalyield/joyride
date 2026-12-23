package inc.`fun`.joyride.live

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import inc.`fun`.joyride.skydive.SkydiveWindows

/** Walks the focused window's accessibility tree and hands the useful nodes to [CompactAxTree]. */
object AccessibilityAxReader {
    private const val MAX_VISITED = 700
    private const val MAX_CANDIDATES = 260
    private const val MAX_DEPTH = 48

    fun snapshot(ax: SkydiveWindows, screenWidth: Int, screenHeight: Int, nowMs: Long): AxSnapshot? {
        if (screenWidth <= 0 || screenHeight <= 0) return null
        val target = ax.target() ?: return null
        val root = target.root
        if (root == null) {
            // Some editors (WebView / custom keyboards) only expose an input connection, not a node tree.
            val candidates = ArrayList<AxNode>(1)
            val info = ax.inputMethod?.currentInputEditorInfo
            if (target.input != null && info != null) {
                val hint = info.hintText?.toString().orEmpty().trim()
                val sensitive = SafetyGate.sensitiveInputType(info.inputType) || SafetyGate.isSensitiveText(hint)
                candidates.add(
                    AxNode(
                        id = 1,
                        role = "EditText",
                        centerX = screenWidth / 2,
                        centerY = (screenHeight * 3) / 4,
                        text = "",
                        description = "",
                        hint = hint,
                        boundsLeft = 0,
                        boundsTop = (screenHeight * 5) / 8,
                        boundsRight = screenWidth,
                        boundsBottom = screenHeight,
                        editable = true,
                        focused = true,
                        password = sensitive,
                        viewId = "input_connection",
                        inputType = info.inputType,
                        packageName = target.app,
                    ),
                )
            }
            return CompactAxTree.build(target.app, screenWidth, screenHeight, candidates, nowMs)
        }
        val screen = Rect(0, 0, screenWidth, screenHeight)
        val candidates = ArrayList<AxNode>(64)
        val stack = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        stack.addLast(root to 0)
        var visited = 0
        while (stack.isNotEmpty() && visited < MAX_VISITED && candidates.size < MAX_CANDIDATES) {
            val (node, depth) = stack.removeLast()
            visited++
            if (depth > MAX_DEPTH) continue
            val count = node.childCount
            for (i in count - 1 downTo 0) {
                val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
                stack.addLast(child to depth + 1)
            }
            if (!node.isVisibleToUser) continue
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            if (bounds.isEmpty || !Rect.intersects(bounds, screen)) continue

            val className = node.className?.toString().orEmpty()
            val text = (if (node.isShowingHintText) "" else node.text?.toString()).orEmpty().trim()
            val desc = node.contentDescription?.toString().orEmpty().trim()
            val hint = node.hintText?.toString().orEmpty().trim()
            val editable = node.isEditable
            val actions = node.actionList
            val clickable = node.isClickable || actions.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }
            val scrollable = node.isScrollable || actions.any {
                it.id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD || it.id == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            }
            val checkable = node.isCheckable
            val passwordFlag = node.isPassword
            // Container views with no meaning of their own are skipped.
            if (text.isEmpty() && desc.isEmpty() && hint.isEmpty() && !clickable && !editable && !scrollable && !checkable && !passwordFlag) {
                continue
            }
            val viewId = node.viewIdResourceName?.substringAfterLast('/') ?: ""
            val sensitive = passwordFlag ||
                (editable && (SafetyGate.sensitiveInputType(node.inputType) || SafetyGate.isSensitiveText(hint) || SafetyGate.isSensitiveText(viewId)))
            candidates.add(
                AxNode(
                    id = candidates.size + 1,
                    role = CompactAxTree.roleName(className, editable, checkable, clickable),
                    centerX = bounds.centerX(),
                    centerY = bounds.centerY(),
                    text = text,
                    description = desc,
                    hint = hint,
                    boundsLeft = bounds.left,
                    boundsTop = bounds.top,
                    boundsRight = bounds.right,
                    boundsBottom = bounds.bottom,
                    clickable = clickable,
                    editable = editable,
                    scrollable = scrollable,
                    checkable = checkable,
                    focused = node.isFocused,
                    password = sensitive,
                    enabled = node.isEnabled,
                    viewId = viewId,
                    inputType = if (editable) node.inputType else null,
                    packageName = node.packageName?.toString() ?: target.app,
                ),
            )
        }
        return CompactAxTree.build(target.app, screenWidth, screenHeight, candidates, nowMs)
    }
}
