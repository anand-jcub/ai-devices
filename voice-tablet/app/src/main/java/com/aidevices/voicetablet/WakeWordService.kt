package com.aidevices.voicetablet

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.IBinder
import android.util.Log
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight 100% offline Vosk keyword spotter listening strictly for "Friday".
 * Zero API cost while idle. Yields the mic whenever a Live session starts, then resumes.
 */
class WakeWordService : Service() {
    private val active = AtomicBoolean(false)
    private var worker: Thread? = null
    private var model: Model? = null
    private var lastTriggerMs = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_PAUSE) {
            stopLoop()
            return START_NOT_STICKY
        }
        startForegroundNote()
        startLoop()
        return START_STICKY
    }

    override fun onDestroy() {
        stopLoop()
        try {
            model?.close()
        } catch (_: Throwable) {
        }
        model = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    private fun startForegroundNote() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Wake Word (Friday)", NotificationManager.IMPORTANCE_MIN)
            )
        }
        val note = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Friday ready")
            .setContentText("Say \"Friday\" or hold Volume Up")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            startForeground(NOTIF_ID, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(NOTIF_ID, note)
        }
    }

    @SuppressLint("MissingPermission")
    private fun startLoop() {
        if (!active.compareAndSet(false, true)) return

        worker = Thread({
            val modelDir = File(getExternalFilesDir(null), MODEL_FOLDER)
            if (!File(modelDir, "am/final.mdl").exists()) {
                Log.w(TAG, "Vosk model missing at ${modelDir.absolutePath}")
                active.set(false)
                stopSelf()
                return@Thread
            }

            try {
                if (model == null) {
                    Log.i(TAG, "Loading Vosk model from ${modelDir.absolutePath}")
                    model = Model(modelDir.absolutePath)
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to load Vosk model: ${t.message}")
                active.set(false)
                stopSelf()
                return@Thread
            }

            val loadedModel = model ?: return@Thread
            val grammar = """["friday", "hey friday", "ok friday", "hello friday", "hi friday", "fry day", "[unk]"]"""
            val recognizer = try {
                Recognizer(loadedModel, SAMPLE_RATE.toFloat(), grammar)
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to create Recognizer: ${t.message}")
                active.set(false)
                return@Thread
            }

            val minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(4000)

            val recorder = AudioRecord(
                MediaRecorder.AudioSource.MIC,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf * 2
            )
            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                Log.e(TAG, "WakeWord AudioRecord failed to initialize")
                recognizer.close()
                recorder.release()
                active.set(false)
                return@Thread
            }

            val prefs = AgentPrefs(this)
            val buf = ByteArray(4000) // ~125 ms
            recorder.startRecording()
            Log.i(TAG, "Listening offline for wake word 'Friday'... (source=MIC, gain=${prefs.micGain.coerceAtLeast(6)})")
            var chunks = 0
            var windowPeak = 0
            var lastHeard = ""

            try {
                while (active.get()) {
                    val read = recorder.read(buf, 0, buf.size)
                    if (read <= 0) continue

                    // Boost tablet's quiet built-in mic so soft "Friday" registers clearly
                    val gain = prefs.micGain.coerceAtLeast(6)
                    var chunkPeak = 0
                    var i = 0
                    while (i + 1 < read) {
                        val s = ((buf[i + 1].toInt() shl 8) or (buf[i].toInt() and 0xFF)).toShort().toInt()
                        val b = (s * gain).coerceIn(-32768, 32767)
                        val absB = if (b < 0) -b else b
                        if (absB > chunkPeak) chunkPeak = absB
                        buf[i] = (b and 0xFF).toByte()
                        buf[i + 1] = ((b ushr 8) and 0xFF).toByte()
                        i += 2
                    }
                    if (chunkPeak > windowPeak) windowPeak = chunkPeak
                    chunks++

                    val isFinal = recognizer.acceptWaveForm(buf, read)
                    val jsonText = if (isFinal) recognizer.result else recognizer.partialResult
                    val phrase = try {
                        val o = JSONObject(jsonText)
                        (if (isFinal) o.optString("text") else o.optString("partial")).lowercase().trim()
                    } catch (_: Throwable) {
                        ""
                    }

                    if (phrase.isNotEmpty() && phrase != lastHeard) {
                        lastHeard = phrase
                        Log.i(TAG, "wake heard='$phrase' final=$isFinal peak=$chunkPeak")
                    }
                    if (chunks % 32 == 0) {
                        Log.i(TAG, "wake mic chunks=$chunks peak=$windowPeak")
                        windowPeak = 0
                    }

                    if (phrase.contains("friday") || phrase.contains("fry day")) {
                        val now = System.currentTimeMillis()
                        if (now - lastTriggerMs > 2500L) {
                            lastTriggerMs = now
                            Log.i(TAG, "WAKE WORD DETECTED: '$phrase'")
                            recognizer.reset()
                            active.set(false)
                            // Yield microphone cleanly before starting Gemini Live
                            recorder.stop()
                            recorder.release()
                            recognizer.close()
                            VoiceAccessibilityService.instance?.onWakeWordDetected()
                            return@Thread
                        }
                    }
                }
            } catch (_: Throwable) {
            } finally {
                try {
                    if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) recorder.stop()
                } catch (_: Throwable) {
                }
                try {
                    recorder.release()
                } catch (_: Throwable) {
                }
                try {
                    recognizer.close()
                } catch (_: Throwable) {
                }
                Log.i(TAG, "WakeWord mic released cleanly")
                activeInstance = null
            }
        }, "FridayWakeWord").apply { start() }
        activeInstance = this
    }

    private fun stopLoop() {
        active.set(false)
        val t = worker
        worker = null
        if (t != null && t !== Thread.currentThread()) {
            try {
                t.interrupt()
                t.join(350L)
            } catch (_: Throwable) {
            }
        }
    }

    companion object {
        private const val TAG = "VoiceTabletWake"
        private const val CHANNEL_ID = "voice_tablet_wake_friday"
        private const val NOTIF_ID = 43
        private const val SAMPLE_RATE = 16000
        private const val MODEL_FOLDER = "vosk-model-en-in"
        private const val ACTION_PAUSE = "com.aidevices.voicetablet.WAKE_PAUSE"

        @Volatile
        private var activeInstance: WakeWordService? = null

        fun isModelInstalled(context: Context): Boolean =
            File(context.getExternalFilesDir(null), "$MODEL_FOLDER/am/final.mdl").exists()

        fun start(context: Context) {
            if (!isModelInstalled(context)) return
            val intent = Intent(context, WakeWordService::class.java)
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            activeInstance?.stopLoop()
            context.stopService(Intent(context, WakeWordService::class.java))
        }
    }
}
