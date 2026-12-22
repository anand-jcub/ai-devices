package com.aidevices.voicetablet

import android.content.Context
import android.content.SharedPreferences

/**
 * Single owner for persisted app settings. API keys are provisioned via ADB or Settings UI,
 * never hardcoded in source control.
 */
class AgentPrefs(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var ttsEnabled: Boolean
        get() = prefs.getBoolean(KEY_TTS_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_TTS_ENABLED, value).apply()

    var longPressMs: Long
        get() = prefs.getLong(KEY_LONG_PRESS_MS, 450L)
        set(value) = prefs.edit().putLong(KEY_LONG_PRESS_MS, value.coerceIn(250L, 1200L)).apply()

    var geminiApiKey: String
        get() = prefs.getString(KEY_GEMINI_API_KEY, "") ?: ""
        set(value) = prefs.edit().putString(KEY_GEMINI_API_KEY, value.trim()).apply()

    var geminiModel: String
        get() = prefs.getString(KEY_GEMINI_MODEL, DEFAULT_GEMINI_MODEL) ?: DEFAULT_GEMINI_MODEL
        set(value) = prefs.edit().putString(KEY_GEMINI_MODEL, value.trim().ifEmpty { DEFAULT_GEMINI_MODEL }).apply()

    var liveModel: String
        get() = prefs.getString(KEY_LIVE_MODEL, DEFAULT_LIVE_MODEL) ?: DEFAULT_LIVE_MODEL
        set(value) = prefs.edit().putString(KEY_LIVE_MODEL, value.trim().ifEmpty { DEFAULT_LIVE_MODEL }).apply()

    var liveModeEnabled: Boolean
        get() = prefs.getBoolean(KEY_LIVE_MODE_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_LIVE_MODE_ENABLED, value).apply()

    var wakeWordEnabled: Boolean
        get() = prefs.getBoolean(KEY_WAKE_WORD_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_WAKE_WORD_ENABLED, value).apply()

    var micGain: Int
        get() = prefs.getInt(KEY_MIC_GAIN, 6).coerceIn(2, 10)
        set(value) = prefs.edit().putInt(KEY_MIC_GAIN, value.coerceIn(2, 10)).apply()

    var idleTimeoutSec: Int
        get() = prefs.getInt(KEY_IDLE_TIMEOUT_SEC, 45).coerceIn(20, 180)
        set(value) = prefs.edit().putInt(KEY_IDLE_TIMEOUT_SEC, value.coerceIn(20, 180)).apply()

    val isGeminiConfigured: Boolean
        get() = geminiApiKey.isNotBlank()

    companion object {
        private const val PREFS_NAME = "voice_tablet_prefs"
        private const val KEY_TTS_ENABLED = "tts_enabled"
        private const val KEY_LONG_PRESS_MS = "long_press_ms"
        private const val KEY_GEMINI_API_KEY = "gemini_api_key"
        private const val KEY_GEMINI_MODEL = "gemini_model"
        private const val KEY_LIVE_MODEL = "live_model"
        private const val KEY_LIVE_MODE_ENABLED = "live_mode_enabled"
        private const val KEY_WAKE_WORD_ENABLED = "wake_word_enabled"
        private const val KEY_MIC_GAIN = "mic_gain"
        private const val KEY_IDLE_TIMEOUT_SEC = "idle_timeout_sec"
        const val DEFAULT_GEMINI_MODEL = "gemini-2.5-flash"
        const val DEFAULT_LIVE_MODEL = "models/gemini-4-live"
    }
}
