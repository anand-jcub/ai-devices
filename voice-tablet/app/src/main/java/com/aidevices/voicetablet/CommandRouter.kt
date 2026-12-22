package com.aidevices.voicetablet

/**
 * Single owner mapping spoken utterances -> instant offline DeviceActions,
 * falling back to Gemini AI when no deterministic local command matches.
 */
object CommandRouter {

    fun route(raw: String, awaitingConfirm: Boolean, geminiConfigured: Boolean): DeviceAction {
        val original = raw.trim()
        val clean = original.lowercase()
            .replace(Regex("^(hey agent|ok agent|agent)\\s*,?\\s*"), "")
            .replace(Regex("[.!?]+$"), "")
            .trim()

        if (clean.isEmpty()) return DeviceAction.Speak("I didn't catch that.")

        // Confirmation / cancel checks
        if (clean in setOf("cancel", "stop", "never mind", "nevermind", "abort", "no")) {
            return DeviceAction.CancelAll
        }
        if (awaitingConfirm && clean in setOf("confirm", "yes", "yes do it", "send it", "go ahead", "ok", "okay", "proceed")) {
            return DeviceAction.ConfirmPending
        }

        if (clean in setOf("help", "what can you do", "commands")) {
            return DeviceAction.ShowHelp
        }

        // Navigation
        when (clean) {
            "home", "go home", "home screen" -> return DeviceAction.Global(GlobalTarget.HOME)
            "back", "go back" -> return DeviceAction.Global(GlobalTarget.BACK)
            "recents", "recent", "recent apps", "app switcher", "overview" -> return DeviceAction.Global(GlobalTarget.RECENTS)
            "notifications", "open notifications", "show notifications", "notification shade" ->
                return DeviceAction.Global(GlobalTarget.NOTIFICATIONS)
            "quick settings", "open quick settings" -> return DeviceAction.Global(GlobalTarget.QUICK_SETTINGS)
            "lock", "lock screen", "sleep", "turn off screen" -> return DeviceAction.Global(GlobalTarget.LOCK_SCREEN)
        }

        // Scrolling
        when (clean) {
            "scroll down", "down", "page down", "next page" -> return DeviceAction.Scroll(ScrollDirection.DOWN)
            "scroll up", "up", "page up", "previous page" -> return DeviceAction.Scroll(ScrollDirection.UP)
            "scroll left", "swipe left", "left" -> return DeviceAction.Scroll(ScrollDirection.LEFT)
            "scroll right", "swipe right", "right" -> return DeviceAction.Scroll(ScrollDirection.RIGHT)
            "top", "go to top", "scroll to top", "back to top" -> return DeviceAction.Scroll(ScrollDirection.TOP)
            "bottom", "go to bottom", "scroll to bottom" -> return DeviceAction.Scroll(ScrollDirection.BOTTOM)
        }

        // Media & Volume
        when (clean) {
            "pause", "play", "resume", "play pause", "pause video", "resume video" ->
                return DeviceAction.Media(MediaOp.PLAY_PAUSE)
            "next", "next song", "next track", "skip" -> return DeviceAction.Media(MediaOp.NEXT)
            "previous", "previous song", "previous track" -> return DeviceAction.Media(MediaOp.PREVIOUS)
            "volume up", "louder", "increase volume", "turn it up" -> return DeviceAction.Volume(VolumeOp.UP)
            "volume down", "quieter", "decrease volume", "turn it down", "lower volume" -> return DeviceAction.Volume(VolumeOp.DOWN)
            "mute", "silence" -> return DeviceAction.Volume(VolumeOp.MUTE)
            "unmute" -> return DeviceAction.Volume(VolumeOp.UNMUTE)
        }

        // Editing
        when (clean) {
            "clear", "clear text", "delete all", "erase all" -> return DeviceAction.Edit(EditOp.CLEAR)
            "select all" -> return DeviceAction.Edit(EditOp.SELECT_ALL)
            "copy", "copy that" -> return DeviceAction.Edit(EditOp.COPY)
            "paste", "paste that" -> return DeviceAction.Edit(EditOp.PASTE)
            "cut" -> return DeviceAction.Edit(EditOp.CUT)
            "delete last word", "backspace", "undo word", "delete word" ->
                return DeviceAction.Edit(EditOp.DELETE_LAST_WORD)
            "enter", "press enter", "submit", "search", "done typing" ->
                return DeviceAction.Edit(EditOp.SUBMIT_ENTER)
        }

        // Multi-step or natural-language cues should go to AI when Gemini is configured
        val looksMultiStep = clean.contains(" and ") ||
            clean.startsWith("summarize") ||
            clean.startsWith("explain") ||
            clean.startsWith("read this") ||
            clean.startsWith("fix ") ||
            clean.startsWith("rewrite") ||
            clean.startsWith("make this") ||
            clean.startsWith("find ") ||
            clean.startsWith("what is on") ||
            clean.startsWith("what's on")

        if (looksMultiStep && geminiConfigured) {
            return DeviceAction.UseAi(original)
        }

        // Open / Launch app
        val openPrefixes = listOf("open ", "launch ", "start ")
        for (prefix in openPrefixes) {
            if (clean.startsWith(prefix)) {
                val target = clean.removePrefix(prefix).trim()
                if (target.isNotEmpty() && !looksMultiStep) {
                    return DeviceAction.LaunchApp(target)
                }
            }
        }

        // Tap / Click visible text
        val tapPrefixes = listOf("tap ", "click ", "press ", "select ")
        for (prefix in tapPrefixes) {
            if (clean.startsWith(prefix)) {
                val target = clean.removePrefix(prefix).trim()
                if (target.isNotEmpty()) {
                    return DeviceAction.TapText(target)
                }
            }
        }

        // Type / Write / Dictate text (preserve original capitalization)
        val typePatterns = listOf(
            Regex("^(?:type|write|dictate)\\s+(.+)$", RegexOption.IGNORE_CASE),
            Regex("^replace with\\s+(.+)$", RegexOption.IGNORE_CASE)
        )
        for ((idx, pattern) in typePatterns.withIndex()) {
            val match = pattern.find(original.replace(Regex("^(hey agent|ok agent|agent)\\s*,?\\s*", RegexOption.IGNORE_CASE), ""))
            if (match != null) {
                val text = match.groupValues[1].trim()
                if (text.isNotEmpty()) {
                    return DeviceAction.TypeText(text = text, append = idx == 0)
                }
            }
        }

        // Anything else goes to Gemini AI if configured, otherwise give a helpful fallback
        return if (geminiConfigured) {
            DeviceAction.UseAi(original)
        } else {
            DeviceAction.Speak("I didn't recognize $clean. Try open YouTube, scroll down, go back, or add a Gemini key for AI commands.")
        }
    }
}
