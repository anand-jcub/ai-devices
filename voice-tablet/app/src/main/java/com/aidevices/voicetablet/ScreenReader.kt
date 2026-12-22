package com.aidevices.voicetablet

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject

data class IndexedNode(
    val id: Int,
    val label: String,
    val className: String,
    val viewId: String,
    val bounds: Rect,
    val clickable: Boolean,
    val editable: Boolean,
    val scrollable: Boolean,
    val focused: Boolean,
    val node: AccessibilityNodeInfo
)

data class ScreenSnapshot(
    val packageName: String,
    val nodes: List<IndexedNode>,
    val width: Int,
    val height: Int
) {
    fun toCompactJson(maxNodes: Int = 90): JSONObject {
        // Prioritize editable fields and labeled interactive buttons (keeps bottom nav bars & dialogs visible)
        val prioritized = nodes
            .filter { it.label.isNotBlank() || it.editable || it.scrollable || (it.clickable && it.bounds.width() < width * 0.9) }
            .sortedWith(
                compareByDescending<IndexedNode> { it.editable }
                    .thenByDescending { it.clickable && it.label.isNotBlank() }
                    .thenByDescending { it.label.isNotBlank() }
                    .thenByDescending { it.scrollable }
            )
            .take(maxNodes)
            .sortedBy { it.id }

        val arr = JSONArray()
        for (item in prioritized) {
            val obj = JSONObject().put("id", item.id)
            if (item.label.isNotBlank()) obj.put("t", item.label.take(70))
            val flags = buildString {
                if (item.clickable) append('c')
                if (item.editable) append('e')
                if (item.scrollable) append('s')
                if (item.focused) append('*')
            }
            if (flags.isNotEmpty()) obj.put("f", flags)
            // Keep center position for unlabeled icons and scrollable panes (distinguishes split-pane left vs right)
            if (item.label.isBlank() && (item.clickable || item.editable || item.scrollable)) {
                obj.put("xy", "${item.bounds.centerX()},${item.bounds.centerY()}")
            }
            arr.put(obj)
        }
        return JSONObject()
            .put("pkg", packageName)
            .put("els", arr)
    }

    private fun shortRole(className: String): String =
        className.substringAfterLast('.').ifEmpty { "View" }
}

/**
 * Walks the active accessibility window tree and builds an indexed snapshot used by both
 * offline tap-by-label matching and the Gemini AI planner.
 */
object ScreenReader {
    private const val MAX_NODES = 240
    private const val MAX_DEPTH = 26

    fun capture(service: AccessibilityService): ScreenSnapshot {
        val dm = service.resources.displayMetrics
        val root = service.rootInActiveWindow
            ?: return ScreenSnapshot("", emptyList(), dm.widthPixels, dm.heightPixels)

        val pkg = root.packageName?.toString().orEmpty()
        val list = mutableListOf<IndexedNode>()
        walk(root, 0, dm.widthPixels, dm.heightPixels, list)
        return ScreenSnapshot(pkg, list, dm.widthPixels, dm.heightPixels)
    }

    fun findNodeByLabel(snapshot: ScreenSnapshot, query: String): IndexedNode? {
        val q = query.lowercase().trim()
        if (q.isEmpty()) return null

        val nonEmpty = snapshot.nodes.filter { it.label.isNotBlank() }
        // Exact match on clickable/editable first, then any node
        nonEmpty.firstOrNull { (it.clickable || it.editable) && it.label.lowercase() == q }?.let { return it }
        nonEmpty.firstOrNull { it.label.lowercase() == q }?.let { return it }

        // Starts with
        nonEmpty.firstOrNull { it.clickable && it.label.lowercase().startsWith(q) }?.let { return it }
        nonEmpty.firstOrNull { it.label.lowercase().startsWith(q) }?.let { return it }

        // Contains (prefer clickable and shorter label for specificity)
        return nonEmpty
            .filter { it.label.lowercase().contains(q) }
            .sortedWith(compareByDescending<IndexedNode> { it.clickable }.thenBy { it.label.length })
            .firstOrNull()
    }

    fun findEditableNode(service: AccessibilityService, snapshot: ScreenSnapshot, nodeId: Int? = null): AccessibilityNodeInfo? {
        if (nodeId != null) {
            return snapshot.nodes.firstOrNull { it.id == nodeId }?.node
        }
        val root = service.rootInActiveWindow
        val focused = root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused != null && focused.isEditable) return focused
        return snapshot.nodes.firstOrNull { it.editable && it.focused }?.node
            ?: snapshot.nodes.firstOrNull { it.editable }?.node
    }

    private fun walk(
        node: AccessibilityNodeInfo,
        depth: Int,
        screenW: Int,
        screenH: Int,
        out: MutableList<IndexedNode>
    ) {
        if (depth > MAX_DEPTH || out.size >= MAX_NODES) return
        if (!node.isVisibleToUser) return

        val rect = Rect()
        node.getBoundsInScreen(rect)
        val onScreen = rect.width() > 0 && rect.height() > 0 &&
            rect.right > 0 && rect.bottom > 0 &&
            rect.left < screenW && rect.top < screenH

        val text = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        val hint = node.hintText?.toString()?.trim().orEmpty()
        val label = text.ifEmpty { desc.ifEmpty { hint } }

        val interesting = onScreen && (
            node.isClickable ||
                node.isEditable ||
                node.isScrollable ||
                label.isNotEmpty()
            )

        if (interesting) {
            out.add(
                IndexedNode(
                    id = out.size + 1,
                    label = label,
                    className = node.className?.toString().orEmpty(),
                    viewId = node.viewIdResourceName.orEmpty(),
                    bounds = rect,
                    clickable = node.isClickable,
                    editable = node.isEditable,
                    scrollable = node.isScrollable,
                    focused = node.isFocused,
                    node = node
                )
            )
        }

        val count = node.childCount
        for (i in 0 until count) {
            if (out.size >= MAX_NODES) break
            val child = node.getChild(i) ?: continue
            walk(child, depth + 1, screenW, screenH, out)
        }
    }
}
