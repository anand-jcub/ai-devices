package com.aidevices.voicetablet

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Shell-only receiver (android.permission.DUMP) for initial ADB setup, testing, and API key provisioning.
 */
class AdbCommandReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val service = VoiceAccessibilityService.instance
        when (intent.action) {
            ACTION_TRIGGER -> service?.toggleListening()
            ACTION_CANCEL -> service?.cancelCurrent()
            ACTION_COMMAND -> {
                val text = intent.getStringExtra("text").orEmpty()
                if (text.isNotBlank()) service?.submitTextCommand(text)
            }
            ACTION_SET_CONFIG -> {
                val prefs = AgentPrefs(context)
                intent.getStringExtra("gemini_api_key")?.let { prefs.geminiApiKey = it }
                intent.getStringExtra("gemini_model")?.let { prefs.geminiModel = it }
                intent.getStringExtra("live_model")?.let { prefs.liveModel = it }
                if (intent.hasExtra("live_mode_enabled")) {
                    prefs.liveModeEnabled = intent.getBooleanExtra("live_mode_enabled", true)
                }
                if (intent.hasExtra("wake_word_enabled")) {
                    prefs.wakeWordEnabled = intent.getBooleanExtra("wake_word_enabled", true)
                }
                if (intent.hasExtra("mic_gain")) {
                    prefs.micGain = intent.getIntExtra("mic_gain", 6)
                }
                if (intent.hasExtra("idle_timeout_sec")) {
                    prefs.idleTimeoutSec = intent.getIntExtra("idle_timeout_sec", 45)
                }
                if (intent.hasExtra("tts_enabled")) {
                    prefs.ttsEnabled = intent.getBooleanExtra("tts_enabled", true)
                }
                if (intent.hasExtra("long_press_ms")) {
                    prefs.longPressMs = intent.getLongExtra("long_press_ms", 450L)
                }
                service?.refreshWakeWord()
            }
        }
    }

    companion object {
        const val ACTION_TRIGGER = "com.aidevices.voicetablet.ACTION_TRIGGER"
        const val ACTION_COMMAND = "com.aidevices.voicetablet.ACTION_COMMAND"
        const val ACTION_SET_CONFIG = "com.aidevices.voicetablet.ACTION_SET_CONFIG"
        const val ACTION_CANCEL = "com.aidevices.voicetablet.ACTION_CANCEL"
    }
}
