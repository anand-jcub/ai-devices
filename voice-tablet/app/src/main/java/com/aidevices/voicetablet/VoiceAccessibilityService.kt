package com.aidevices.voicetablet

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.util.Log
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import java.util.Locale

/**
 * Core standalone AccessibilityService owning hardware-key triggers, STT, TTS, and AgentController.
 */
class VoiceAccessibilityService : AccessibilityService(), TextToSpeech.OnInitListener {
    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var prefs: AgentPrefs
    private lateinit var appIndex: AppIndex
    private lateinit var overlay: StatusPillOverlay
    private lateinit var ripple: TapRippleOverlay
    private lateinit var controller: AgentController
    private lateinit var liveSession: GeminiLiveSession
    private lateinit var audioManager: AudioManager
    private var vibrator: Vibrator? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var recognizer: SpeechRecognizer? = null
    private var listening = false
    private var lastPartial = ""
    private var rmsPeak = -10f
    private var lastRmsUpdateMs = 0L

    private var volUpHeld = false
    private var volUpLongFired = false
    private var volDownHeld = false
    private var volDownLongFired = false

    private val volUpLongTask = Runnable {
        if (volUpHeld) {
            volUpLongFired = true
            toggleListening()
        }
    }

    private val volDownLongTask = Runnable {
        if (volDownHeld) {
            volDownLongFired = true
            buzz(55L)
            if (::liveSession.isInitialized && liveSession.isActive) {
                liveSession.stop("Live cancelled")
            }
            stopListening()
            controller.cancelAll()
            speak("Cancelled")
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        prefs = AgentPrefs(this)
        appIndex = AppIndex(this)
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
        overlay = StatusPillOverlay(this).apply { start() }
        ripple = TapRippleOverlay(this)
        tts = TextToSpeech(this, this)

        val executor = ActionExecutor(this, appIndex, ripple)
        controller = AgentController(
            prefs = prefs,
            executor = executor,
            screenProvider = { ScreenReader.capture(this) },
            appIndex = appIndex,
            speaker = { msg -> speak(msg) }
        )
        liveSession = GeminiLiveSession(
            service = this,
            prefs = prefs,
            executor = executor,
            screenProvider = { ScreenReader.capture(this) },
            appIndex = appIndex,
            onReadyBuzz = { buzz(40L) },
            onFallbackOffline = { reason ->
                Log.w(TAG, "Falling back to offline STT: $reason")
                AgentStateStore.update(AgentPhase.ERROR, "$reason • Offline STT")
                mainHandler.postDelayed({ startListening() }, 350L)
            },
            onSessionEnded = {
                mainHandler.postDelayed({ resumeWakeWordIfEnabled() }, 450L)
            }
        )

        AgentStateStore.update(AgentPhase.IDLE, "", serviceConnected = true)
        resumeWakeWordIfEnabled()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Screen state is queried on demand via ScreenReader to stay fast and low-power.
    }

    override fun onInterrupt() {
        if (::liveSession.isInitialized && liveSession.isActive) liveSession.stop("")
        stopListening()
        if (::controller.isInitialized) controller.cancelAll()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        WakeWordService.stop(this)
        if (::liveSession.isInitialized) liveSession.stop("")
        stopListening()
        if (::ripple.isInitialized) ripple.stop()
        if (::overlay.isInitialized) overlay.stop()
        if (::controller.isInitialized) controller.shutdown()
        tts?.stop()
        tts?.shutdown()
        recognizer?.destroy()
        AgentStateStore.update(AgentPhase.IDLE, "", serviceConnected = false)
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            tts?.language = Locale.getDefault()
            ttsReady = true
        }
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        if (code != KeyEvent.KEYCODE_VOLUME_UP && code != KeyEvent.KEYCODE_VOLUME_DOWN) {
            return super.onKeyEvent(event)
        }

        if (code == KeyEvent.KEYCODE_VOLUME_UP) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                if (event.repeatCount == 0) {
                    volUpHeld = true
                    volUpLongFired = false
                    mainHandler.postDelayed(volUpLongTask, prefs.longPressMs)
                }
                return true
            }
            if (event.action == KeyEvent.ACTION_UP) {
                mainHandler.removeCallbacks(volUpLongTask)
                val wasLong = volUpLongFired
                volUpHeld = false
                volUpLongFired = false
                if (!wasLong) {
                    audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
                }
                return true
            }
        }

        if (code == KeyEvent.KEYCODE_VOLUME_DOWN) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                if (event.repeatCount == 0) {
                    volDownHeld = true
                    volDownLongFired = false
                    mainHandler.postDelayed(volDownLongTask, prefs.longPressMs)
                }
                return true
            }
            if (event.action == KeyEvent.ACTION_UP) {
                mainHandler.removeCallbacks(volDownLongTask)
                val wasLong = volDownLongFired
                volDownHeld = false
                volDownLongFired = false
                if (!wasLong) {
                    audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
                }
                return true
            }
        }

        return super.onKeyEvent(event)
    }

    fun onWakeWordDetected() {
        mainHandler.post {
            if (::liveSession.isInitialized && liveSession.isActive) return@post
            if (listening) return@post
            buzz(30L)
            if (prefs.liveModeEnabled && prefs.isGeminiConfigured && ::liveSession.isInitialized) {
                tts?.stop()
                liveSession.start()
            } else {
                startListening()
            }
        }
    }

    fun refreshWakeWord() {
        mainHandler.post {
            if (prefs.wakeWordEnabled && !(::liveSession.isInitialized && liveSession.isActive) && !listening) {
                WakeWordService.start(this)
            } else {
                WakeWordService.stop(this)
            }
        }
    }

    private fun resumeWakeWordIfEnabled() {
        if (prefs.wakeWordEnabled && !(::liveSession.isInitialized && liveSession.isActive) && !listening) {
            try {
                WakeWordService.start(this)
            } catch (t: Throwable) {
                Log.w(TAG, "WakeWordService start warning: ${t.message}")
            }
        }
    }

    fun toggleListening() {
        mainHandler.post {
            if (::liveSession.isInitialized && liveSession.isActive) {
                liveSession.stop("Live closed")
                buzz(25L)
                return@post
            }
            if (listening) {
                stopListening()
                resumeWakeWordIfEnabled()
                return@post
            }
            WakeWordService.stop(this)
            if (prefs.liveModeEnabled && prefs.isGeminiConfigured && ::liveSession.isInitialized) {
                tts?.stop()
                // Brief settle so AudioRecord is fully released before Gemini Live opens the mic
                mainHandler.postDelayed({ liveSession.start() }, 180L)
            } else {
                mainHandler.postDelayed({ startListening() }, 180L)
            }
        }
    }

    fun submitTextCommand(command: String) {
        mainHandler.post {
            if (::liveSession.isInitialized && liveSession.isActive) liveSession.stop("")
            stopListening()
            controller.handleUtterance(command)
        }
    }

    fun cancelCurrent() {
        mainHandler.post {
            if (::liveSession.isInitialized && liveSession.isActive) liveSession.stop("Live cancelled")
            stopListening()
            controller.cancelAll()
        }
    }

    private fun startListening() {
        WakeWordService.stop(this)
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            AgentStateStore.update(AgentPhase.ERROR, "Speech recognizer unavailable")
            speak("Speech recognition is not available.")
            return
        }
        tts?.stop()
        lastPartial = ""
        rmsPeak = -10f
        lastRmsUpdateMs = 0L

        recognizer?.destroy()
        val sr = SpeechRecognizer.createSpeechRecognizer(this)
        sr.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                Log.i(TAG, "onReadyForSpeech")
                buzz(35L)
                AgentStateStore.update(AgentPhase.LISTENING, "Speak now")
            }
            override fun onBeginningOfSpeech() {
                Log.i(TAG, "onBeginningOfSpeech")
            }
            override fun onRmsChanged(rmsdB: Float) {
                if (rmsdB > rmsPeak) rmsPeak = rmsdB
                val now = System.currentTimeMillis()
                if (listening && lastPartial.isEmpty() && now - lastRmsUpdateMs >= 160L) {
                    lastRmsUpdateMs = now
                    val level = when {
                        rmsdB >= 8f -> "▂▅▇"
                        rmsdB >= 4f -> "▂▅"
                        rmsdB >= 1f -> "▂"
                        else -> "…"
                    }
                    AgentStateStore.update(AgentPhase.LISTENING, "Speak now  $level")
                }
            }
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {
                Log.i(TAG, "onEndOfSpeech rmsPeak=$rmsPeak lastPartial='$lastPartial'")
                AgentStateStore.update(AgentPhase.THINKING, "Processing...")
            }
            override fun onError(error: Int) {
                listening = false
                Log.w(TAG, "onError code=$error rmsPeak=$rmsPeak lastPartial='$lastPartial'")
                // Rescue valid speech caught in partial results when finalizer returns NO_MATCH
                if ((error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) &&
                    lastPartial.isNotBlank()
                ) {
                    val rescued = lastPartial
                    lastPartial = ""
                    Log.i(TAG, "Rescuing partial result: '$rescued'")
                    controller.handleUtterance(rescued)
                    return
                }
                val msg = when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH -> "Didn't catch that (speak closer/louder)"
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "No speech heard"
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Mic permission needed"
                    SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Network error"
                    SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Mic busy, try again"
                    else -> "Voice error ($error)"
                }
                AgentStateStore.update(AgentPhase.ERROR, msg)
            }
            override fun onResults(results: Bundle?) {
                listening = false
                val candidates = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                Log.i(TAG, "onResults candidates=$candidates rmsPeak=$rmsPeak lastPartial='$lastPartial'")
                val phrase = pickBestCandidate(candidates).ifBlank { lastPartial }
                lastPartial = ""
                if (phrase.isNotBlank()) {
                    controller.handleUtterance(phrase)
                } else {
                    AgentStateStore.update(AgentPhase.ERROR, "Didn't catch that")
                }
            }
            override fun onPartialResults(partialResults: Bundle?) {
                val part = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty().trim()
                if (part.isNotBlank()) {
                    lastPartial = part
                    Log.i(TAG, "onPartialResults '$part'")
                    AgentStateStore.update(AgentPhase.LISTENING, part)
                }
            }
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        recognizer = sr
        val tag = Locale.getDefault().toLanguageTag().ifBlank { "en-IN" }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, tag)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, tag)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 600L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1100L)
        }
        listening = true
        AgentStateStore.update(AgentPhase.LISTENING, "Opening mic...")
        Log.i(TAG, "startListening locale=$tag")
        sr.startListening(intent)
    }

    private fun pickBestCandidate(candidates: List<String>): String {
        if (candidates.isEmpty()) return ""
        // Prefer any candidate that matches a known offline command cleanly
        for (c in candidates) {
            val action = CommandRouter.route(c, awaitingConfirm = false, geminiConfigured = false)
            if (action !is DeviceAction.Speak) return c
        }
        return candidates.first()
    }

    private fun stopListening() {
        listening = false
        try {
            recognizer?.stopListening()
            recognizer?.cancel()
        } catch (_: Throwable) {
        }
        resumeWakeWordIfEnabled()
    }

    private fun speak(text: String) {
        if (!prefs.ttsEnabled || !ttsReady || text.isBlank()) return
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "vt_${System.currentTimeMillis()}")
    }

    private fun buzz(ms: Long) {
        val vib = vibrator ?: return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vib.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                vib.vibrate(ms)
            }
        } catch (_: Throwable) {
        }
    }

    companion object {
        private const val TAG = "VoiceTablet"

        @Volatile
        var instance: VoiceAccessibilityService? = null
            private set
    }
}
