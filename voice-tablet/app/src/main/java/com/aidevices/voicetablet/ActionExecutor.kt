package com.aidevices.voicetablet

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo

data class ActionResult(val ok: Boolean, val spokenFeedback: String)

/**
 * Single owner executing DeviceActions through the active AccessibilityService and AudioManager.
 */
class ActionExecutor(
    private val service: AccessibilityService,
    private val appIndex: AppIndex,
    private val ripple: TapRippleOverlay? = null
) {
    private val audio = service.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())

    fun execute(action: DeviceAction): ActionResult = when (action) {
        is DeviceAction.Global -> runGlobal(action.target)
        is DeviceAction.Scroll -> runScroll(action.direction, action.nodeId)
        is DeviceAction.TapText -> runTapText(action.label)
        is DeviceAction.TapNode -> runTapNode(action.nodeId)
        is DeviceAction.TapCoords -> runTapCoords(action.x, action.y)
        is DeviceAction.LaunchApp -> runLaunchApp(action.query)
        is DeviceAction.LaunchPackage -> runLaunchPackage(action.packageName)
        is DeviceAction.OpenSetting -> runOpenSetting(action.page)
        is DeviceAction.TypeText -> runTypeText(action.text, action.append, action.nodeId)
        is DeviceAction.Edit -> runEdit(action.op)
        is DeviceAction.Media -> runMedia(action.op)
        is DeviceAction.Volume -> runVolume(action.op)
        is DeviceAction.Speak -> ActionResult(true, action.text)
        DeviceAction.ShowHelp -> ActionResult(
            true,
            "Try open YouTube, scroll down, go back, tap a button name, type hello, pause, or hold Volume Down to cancel."
        )
        DeviceAction.CancelAll, DeviceAction.ConfirmPending, is DeviceAction.AskConfirm, is DeviceAction.UseAi ->
            ActionResult(false, "")
    }

    private fun runGlobal(target: GlobalTarget): ActionResult {
        val code = when (target) {
            GlobalTarget.HOME -> AccessibilityService.GLOBAL_ACTION_HOME
            GlobalTarget.BACK -> AccessibilityService.GLOBAL_ACTION_BACK
            GlobalTarget.RECENTS -> AccessibilityService.GLOBAL_ACTION_RECENTS
            GlobalTarget.NOTIFICATIONS -> AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS
            GlobalTarget.QUICK_SETTINGS -> AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS
            GlobalTarget.LOCK_SCREEN -> AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN
        }
        val ok = service.performGlobalAction(code)
        val label = target.name.lowercase().replace('_', ' ')
        return ActionResult(ok, if (ok) label else "Could not perform $label")
    }

    private fun runScroll(dir: ScrollDirection, nodeId: Int?): ActionResult {
        val snapshot = ScreenReader.capture(service)
        val nodeAction = when (dir) {
            ScrollDirection.DOWN, ScrollDirection.RIGHT, ScrollDirection.BOTTOM ->
                AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            ScrollDirection.UP, ScrollDirection.LEFT, ScrollDirection.TOP ->
                AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        }
        val repeats = if (dir == ScrollDirection.TOP || dir == ScrollDirection.BOTTOM) 3 else 1

        // 1. Target explicit nodeId if given
        if (nodeId != null) {
            val node = snapshot.nodes.firstOrNull { it.id == nodeId }?.node
            if (node != null && node.performAction(nodeAction)) {
                return ActionResult(true, "scrolled ${dir.name.lowercase()}")
            }
        }

        // 2. Prefer largest scrollable container (fixes tablet split-pane Settings & Maps bottom sheets)
        val bestScrollable = snapshot.nodes
            .filter { it.scrollable }
            .maxByOrNull { it.bounds.width() * it.bounds.height() }
            ?.node
        if (bestScrollable != null) {
            var scrolled = false
            repeat(repeats) { idx ->
                val delay = idx * 200L
                if (delay == 0L) {
                    scrolled = bestScrollable.performAction(nodeAction)
                } else if (scrolled) {
                    mainHandler.postDelayed({ bestScrollable.performAction(nodeAction) }, delay)
                }
            }
            if (scrolled) {
                return ActionResult(true, "scrolled ${dir.name.lowercase()}")
            }
        }

        // 3. Gesture fallback
        val w = snapshot.width.toFloat().coerceAtLeast(400f)
        val h = snapshot.height.toFloat().coerceAtLeast(400f)
        var dispatched = true
        repeat(repeats) { idx ->
            val coords = swipeCoords(dir, w, h)
            val delay = idx * 240L
            if (delay == 0L) {
                dispatched = dispatchSwipe(coords[0], coords[1], coords[2], coords[3], 220L) && dispatched
            } else {
                mainHandler.postDelayed({
                    dispatchSwipe(coords[0], coords[1], coords[2], coords[3], 180L)
                }, delay)
            }
        }
        return ActionResult(dispatched, "scrolling ${dir.name.lowercase()}")
    }

    private fun swipeCoords(dir: ScrollDirection, w: Float, h: Float): FloatArray = when (dir) {
        ScrollDirection.DOWN, ScrollDirection.BOTTOM -> floatArrayOf(w * 0.5f, h * 0.78f, w * 0.5f, h * 0.24f)
        ScrollDirection.UP, ScrollDirection.TOP -> floatArrayOf(w * 0.5f, h * 0.24f, w * 0.5f, h * 0.78f)
        ScrollDirection.RIGHT -> floatArrayOf(w * 0.82f, h * 0.5f, w * 0.18f, h * 0.5f)
        ScrollDirection.LEFT -> floatArrayOf(w * 0.18f, h * 0.5f, w * 0.82f, h * 0.5f)
    }

    private fun runTapText(label: String): ActionResult {
        val snap = ScreenReader.capture(service)
        val hit = ScreenReader.findNodeByLabel(snap, label)
            ?: return ActionResult(false, "Could not find $label on screen")
        return clickIndexedNode(hit)
    }

    private fun runTapNode(nodeId: Int): ActionResult {
        val snap = ScreenReader.capture(service)
        val hit = snap.nodes.firstOrNull { it.id == nodeId }
            ?: return ActionResult(false, "Element $nodeId is no longer visible")
        return clickIndexedNode(hit)
    }

    private fun clickIndexedNode(target: IndexedNode): ActionResult {
        ripple?.showTap(target.bounds.exactCenterX(), target.bounds.exactCenterY())
        var cur: AccessibilityNodeInfo? = target.node
        var steps = 0
        while (cur != null && steps < 5) {
            if (cur.isClickable && cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return ActionResult(true, "tapped ${target.label.ifEmpty { "item" }}")
            }
            cur = cur.parent
            steps++
        }
        val cx = target.bounds.exactCenterX()
        val cy = target.bounds.exactCenterY()
        val ok = runTapCoords(cx, cy).ok
        return ActionResult(ok, if (ok) "tapped ${target.label.ifEmpty { "item" }}" else "Tap failed")
    }

    private fun runTapCoords(x: Float, y: Float): ActionResult {
        ripple?.showTap(x, y)
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 60L)
        val ok = service.dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
        return ActionResult(ok, if (ok) "tapped" else "Tap gesture failed")
    }

    private fun dispatchSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long): Boolean {
        ripple?.showSwipe(x1, y1, x2, y2)
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        return service.dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }

    private fun runLaunchApp(query: String): ActionResult {
        val match = appIndex.findBestMatch(query)
            ?: return ActionResult(false, "Could not find an app matching $query")
        return runLaunchPackage(match.packageName, match.label)
    }

    private fun runLaunchPackage(pkg: String, friendlyName: String = pkg): ActionResult {
        val intent = service.packageManager.getLaunchIntentForPackage(pkg)
            ?: return ActionResult(false, "Cannot open $friendlyName")
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        return try {
            service.startActivity(intent)
            ActionResult(true, "opening $friendlyName")
        } catch (t: Throwable) {
            ActionResult(false, "Failed to open $friendlyName")
        }
    }

    private fun runOpenSetting(page: String): ActionResult {
        val key = page.lowercase().trim()
        val intentAction = when (key) {
            "location", "gps" -> android.provider.Settings.ACTION_LOCATION_SOURCE_SETTINGS
            "wifi", "wi-fi", "internet" -> android.provider.Settings.ACTION_WIFI_SETTINGS
            "bluetooth" -> android.provider.Settings.ACTION_BLUETOOTH_SETTINGS
            "accounts", "account", "passwords" -> android.provider.Settings.ACTION_SYNC_SETTINGS
            "display", "brightness" -> android.provider.Settings.ACTION_DISPLAY_SETTINGS
            "sound", "volume" -> android.provider.Settings.ACTION_SOUND_SETTINGS
            "battery" -> android.provider.Settings.ACTION_BATTERY_SAVER_SETTINGS
            "apps", "applications" -> android.provider.Settings.ACTION_APPLICATION_SETTINGS
            "storage" -> android.provider.Settings.ACTION_INTERNAL_STORAGE_SETTINGS
            "accessibility" -> android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS
            "system" -> android.provider.Settings.ACTION_SETTINGS
            else -> android.provider.Settings.ACTION_SETTINGS
        }
        val intent = Intent(intentAction).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            service.startActivity(intent)
            ActionResult(true, "opening $key settings")
        } catch (t: Throwable) {
            ActionResult(false, "Could not open $key settings")
        }
    }

    private fun runTypeText(text: String, append: Boolean, nodeId: Int?): ActionResult {
        val snap = ScreenReader.capture(service)
        var field = ScreenReader.findEditableNode(service, snap, nodeId)

        // Auto-tap clickable non-editable search headers (e.g., YouTube/Maps) and retry while animating open
        if (field != null && !field.isEditable && nodeId != null) {
            val target = snap.nodes.firstOrNull { it.id == nodeId }
            if (target != null) {
                clickIndexedNode(target)
                field = null
                for (attempt in 1..4) {
                    try {
                        Thread.sleep(230L)
                    } catch (_: InterruptedException) {
                        break
                    }
                    val fresh = ScreenReader.capture(service)
                    val candidate = ScreenReader.findEditableNode(service, fresh, null)
                    if (candidate != null && candidate.isEditable) {
                        field = candidate
                        break
                    }
                }
            }
        }

        if (field == null || !field.isEditable) {
            return ActionResult(false, "No text box found on screen")
        }

        val existing = if (append && field.text != null) field.text.toString() else ""
        val hint = field.hintText?.toString().orEmpty()
        val base = if (existing == hint) "" else existing
        val combined = if (base.isEmpty()) text else "$base $text"

        field.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        field.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, combined)
        }
        if (field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
            return ActionResult(true, "typed")
        }
        if (pasteText(field, combined)) {
            Log.i(TAG, "type_text used clipboard paste")
            return ActionResult(true, "typed")
        }
        return ActionResult(false, "Could not type in this field")
    }

    private fun pasteText(field: AccessibilityNodeInfo, text: String): Boolean {
        val clipboard = service.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
        return try {
            clipboard.setPrimaryClip(ClipData.newPlainText("voice", text))
            field.performAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS)
            field.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            field.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            if (field.performAction(AccessibilityNodeInfo.ACTION_PASTE)) return true
            val focused = service.rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            focused != null && focused.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        } catch (t: Throwable) {
            Log.w(TAG, "clipboard paste failed: ${t.message}")
            false
        }
    }

    private fun runEdit(op: EditOp): ActionResult {
        val snap = ScreenReader.capture(service)
        val field = ScreenReader.findEditableNode(service, snap)
            ?: return ActionResult(false, "No text box focused")

        val ok = when (op) {
            EditOp.CLEAR -> field.performAction(
                AccessibilityNodeInfo.ACTION_SET_TEXT,
                Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "") }
            )
            EditOp.SELECT_ALL -> {
                val len = field.text?.length ?: 0
                field.performAction(
                    AccessibilityNodeInfo.ACTION_SET_SELECTION,
                    Bundle().apply {
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, len)
                    }
                )
            }
            EditOp.COPY -> field.performAction(AccessibilityNodeInfo.ACTION_COPY)
            EditOp.PASTE -> field.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            EditOp.CUT -> field.performAction(AccessibilityNodeInfo.ACTION_CUT)
            EditOp.DELETE_LAST_WORD -> {
                val current = field.text?.toString().orEmpty().trimEnd()
                val idx = current.lastIndexOf(' ')
                val shortened = if (idx >= 0) current.substring(0, idx) else ""
                field.performAction(
                    AccessibilityNodeInfo.ACTION_SET_TEXT,
                    Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, shortened) }
                )
            }
            EditOp.SUBMIT_ENTER -> field.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        }
        val label = op.name.lowercase().replace('_', ' ')
        return ActionResult(ok, if (ok) label else "Could not $label")
    }

    private fun runMedia(op: MediaOp): ActionResult {
        val key = when (op) {
            MediaOp.PLAY_PAUSE -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
            MediaOp.NEXT -> KeyEvent.KEYCODE_MEDIA_NEXT
            MediaOp.PREVIOUS -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
        }
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, key))
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, key))
        return ActionResult(true, op.name.lowercase().replace('_', ' '))
    }

    private fun runVolume(op: VolumeOp): ActionResult {
        val dir = when (op) {
            VolumeOp.UP -> AudioManager.ADJUST_RAISE
            VolumeOp.DOWN -> AudioManager.ADJUST_LOWER
            VolumeOp.MUTE -> AudioManager.ADJUST_MUTE
            VolumeOp.UNMUTE -> AudioManager.ADJUST_UNMUTE
        }
        audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, dir, AudioManager.FLAG_SHOW_UI)
        return ActionResult(true, "volume ${op.name.lowercase()}")
    }

    companion object {
        private const val TAG = "VoiceTablet"
        private val RISKY_TAP_WORDS = listOf(
            "send", "delete", "remove permanently", "uninstall", "pay now",
            "place order", "buy now", "confirm payment", "purchase", "transfer"
        )

        fun resolveTapLabel(service: AccessibilityService, nodeId: Int?, fallbackLabel: String): String {
            if (nodeId != null && nodeId > 0) {
                val hit = ScreenReader.capture(service).nodes.firstOrNull { it.id == nodeId }
                if (hit != null && hit.label.isNotBlank()) return hit.label
            }
            return fallbackLabel
        }

        fun isRiskyLabel(label: String): Boolean {
            val l = label.lowercase().trim()
            if (l.isEmpty()) return false
            return RISKY_TAP_WORDS.any { word ->
                l == word || Regex("\\b${Regex.escape(word)}\\b").containsMatchIn(l)
            }
        }
    }
}
