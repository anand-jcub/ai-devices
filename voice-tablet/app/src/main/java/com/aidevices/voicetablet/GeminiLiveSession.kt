package com.aidevices.voicetablet

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import android.view.Display
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Bidirectional Gemini Live API session over WebSocket.
 * Streams 16 kHz mono PCM mic audio up, plays 24 kHz mono PCM speech down,
 * and dispatches tablet actions synchronously via toolCall / toolResponse.
 */
class GeminiLiveSession(
    private val service: AccessibilityService,
    private val prefs: AgentPrefs,
    private val executor: ActionExecutor,
    private val screenProvider: () -> ScreenSnapshot,
    private val appIndex: AppIndex,
    private val onReadyBuzz: () -> Unit,
    private val onFallbackOffline: (reason: String) -> Unit,
    private val onSessionEnded: () -> Unit
) {
    private val context: Context = service
    private val mainHandler = Handler(Looper.getMainLooper())
    private val httpClient = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    private val running = AtomicBoolean(false)
    private val setupDone = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)

    @Volatile
    private var webSocket: WebSocket? = null
    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null
    private var aec: AcousticEchoCanceler? = null
    private var ns: NoiseSuppressor? = null
    private var recordThread: Thread? = null
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var focusRequest: AudioFocusRequest? = null
    private var lastTranscript = StringBuilder()
    private var lastUserUtterance = StringBuilder()
    private var hasUserTranscript = false
    private var lastMeterUpdateMs = 0L
    private var usingFallbackMic = false
    private var lastScreenHash = 0
    private var lastVisionScreenHash = 0
    private var autoVisionSentThisTurn = false
    private var toolCallsThisTurn = 0
    private var lastInteractionStatus = ""
    private val userHeard = AtomicBoolean(false)
    private val toolBusy = AtomicBoolean(false)
    @Volatile
    private var suppressMicUntilMs = 0L
    @Volatile
    private var lastUserEnergyMs = 0L
    private var lastIdleTouchMs = 0L
    @Volatile
    private var closeWhenQuiet = false
    @Volatile
    private var playbackEndsAtMs = 0L
    private var closeArmedMs = 0L
    private val recentToolSigs = mutableListOf<String>()
    private val idleTimeoutTask: Runnable = object : Runnable {
        override fun run() {
            if (!running.get() || closed.get()) return
            val sinceSpeech = System.currentTimeMillis() - lastUserEnergyMs
            when {
                toolBusy.get() || (lastUserEnergyMs > 0L && sinceSpeech < 8_000L) ->
                    mainHandler.postDelayed(this, 4_000L)
                else -> {
                    Log.i(TAG, "Idle timeout (${prefs.idleTimeoutSec}s) — closing Live session to save tokens")
                    stop("Live paused (idle)")
                }
            }
        }
    }

    private val closeWhenQuietTask: Runnable = object : Runnable {
        override fun run() {
            if (!running.get() || closed.get() || !closeWhenQuiet) return
            val now = System.currentTimeMillis()
            val armedFor = now - closeArmedMs
            val playedOut = playbackEndsAtMs > 0L && now >= playbackEndsAtMs + 500L
            val noAudio = playbackEndsAtMs == 0L && armedFor >= 4_000L
            if (playedOut || noAudio || armedFor >= 12_000L) {
                Log.i(TAG, "Reply finished — closing Live session")
                stop("Live closed")
            } else {
                mainHandler.postDelayed(this, 200L)
            }
        }
    }

    val isActive: Boolean
        get() = running.get()

    fun start() {
        if (!running.compareAndSet(false, true)) return
        closed.set(false)
        setupDone.set(false)
        lastTranscript.clear()
        lastUserUtterance.clear()
        lastScreenHash = 0
        lastVisionScreenHash = 0
        autoVisionSentThisTurn = false
        toolCallsThisTurn = 0
        lastInteractionStatus = ""
        userHeard.set(false)
        toolBusy.set(false)
        lastUserEnergyMs = 0L
        lastIdleTouchMs = 0L
        suppressMicUntilMs = 0L
        closeWhenQuiet = false
        playbackEndsAtMs = 0L
        closeArmedMs = 0L
        recentToolSigs.clear()
        mainHandler.removeCallbacks(idleTimeoutTask)
        mainHandler.removeCallbacks(closeWhenQuietTask)

        val apiKey = prefs.geminiApiKey
        if (apiKey.isBlank()) {
            running.set(false)
            onFallbackOffline("No Gemini key")
            return
        }

        AgentStateStore.update(AgentPhase.THINKING, "Connecting Live...")
        val url =
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=$apiKey"
        Log.i(TAG, "Opening Gemini Live model=${prefs.liveModel}")

        val req = Request.Builder().url(url).build()
        webSocket = httpClient.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                Log.i(TAG, "WebSocket opened, sending setup")
                sendSetup(webSocket)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleServerMessage(text)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                handleServerMessage(bytes.utf8())
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                Log.i(TAG, "WebSocket closing code=$code reason=$reason")
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                Log.i(TAG, "WebSocket closed code=$code reason=$reason")
                finish(if (code == 1000) "" else "Live ended ($code)")
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val msg = t.message ?: "connection failed"
                Log.w(TAG, "WebSocket failure: $msg http=${response?.code}")
                val fallback = !setupDone.get()
                finish(if (fallback) "" else "Live lost: $msg")
                if (fallback) {
                    mainHandler.post { onFallbackOffline("Live unavailable") }
                }
            }
        })
    }

    fun stop(statusMessage: String = "Live closed") {
        if (!closed.compareAndSet(false, true)) return
        running.set(false)
        setupDone.set(false)
        mainHandler.removeCallbacks(idleTimeoutTask)
        mainHandler.removeCallbacks(closeWhenQuietTask)
        closeWhenQuiet = false
        try {
            webSocket?.close(1000, "user_stop")
        } catch (_: Throwable) {
        }
        webSocket = null
        stopAudio()
        mainHandler.post {
            AgentStateStore.update(AgentPhase.IDLE, statusMessage)
            onSessionEnded()
        }
    }

    private fun finish(statusMessage: String) {
        if (!closed.compareAndSet(false, true)) return
        val fallback = setupDone.get() && !userHeard.get()
        running.set(false)
        setupDone.set(false)
        mainHandler.removeCallbacks(idleTimeoutTask)
        mainHandler.removeCallbacks(closeWhenQuietTask)
        closeWhenQuiet = false
        webSocket = null
        stopAudio()
        mainHandler.post {
            if (fallback) {
                onFallbackOffline("Live dropped")
            } else {
                AgentStateStore.update(AgentPhase.IDLE, statusMessage)
                onSessionEnded()
            }
        }
    }

    private fun sendSetup(ws: WebSocket) {
        val modelName = prefs.liveModel.let {
            if (it.startsWith("models/")) it else "models/$it"
        }
        val appsList = appIndex.getApps().joinToString(", ") { it.label }
        val systemInstruction = """
            You are Friday, a concise, fast voice assistant living directly inside the user's Lenovo Android tablet.
            The tablet touchscreen is flaky, so the user relies on you to operate the tablet by voice.
            Available tools let you open apps, read the screen tree, take a screenshot (look_at_screen) for images/unlabeled icons/games, tap elements, scroll, type/edit text, press back/home/recents/notifications/lock, control media/volume, and end the session.
            Rules:
            - CONTINUITY (critical): Treat every user request as a FULL multi-step goal. Keep calling tools back-to-back using each fresh screen snapshot until the ENTIRE goal is actually completed and visible on screen. Do NOT stop after step 1, do NOT announce "I will tap X next" and wait for the user, and NEVER ask the user to say "continue".
            - Examples:
              * "Open Google Accounts" -> (1) open_app("Google") -> (2) tap the profile/account icon ("Signed in as...") -> (3) confirm account screen is open -> then speak.
              * "Open YouTube and search for music" -> (1) open_app("YouTube") -> (2) tap_element(label="Search") -> (3) type_text(text="music", submit=true) -> (4) confirm results appear -> then speak.
            - Act immediately when asked to open an app, scroll, go back/home, pause/play, adjust volume, or type text.
            - Call scroll at most ONCE per user request unless the user explicitly says to keep scrolling. If screenUnchanged=true, stop scrolling immediately and report it.
            - For Location, Wi-Fi, Bluetooth, Accounts, Display, Sound, Battery, or Apps settings, ALWAYS call open_setting(page) directly instead of scrolling through Settings!
            - Never call the same tool twice in a row unless the previous screen changed.
            - Bottom navigation tabs (Home, Search, Store, Downloads) are fixed — NEVER scroll to reach them; tap them directly via tap_element(label="Search").
            - Screen snapshots use compact keys: pkg=app package, els=[{id, t=label, f=flags(c=clickable,e=editable,s=scrollable,*=focused), xy=optional center}].
            - Screen-changing tool responses automatically include the fresh "screen" snapshot (unless unchanged) — use those fresh node_id values and NEVER guess an old node_id.
            - Auto-vision attaches a screenshot automatically when the screen has few text labels or when the user asks a visual question; you can also call look_at_screen anytime you need a clearer image.
            - NEVER say an action worked, or that something is "already updating" or "moved/deleted/sent" or "here are the results", if the tool returned ok=false or stop=true, or unless the fresh screen confirms it.
            - If type_text fails with "No text box found", immediately tap the Search button/icon yourself in the same turn and continue typing — do NOT stop and wait for the user.
            - When typing a search query, always pass submit=true on type_text so it submits immediately in one step.
            - Never emit JSON, markdown fences, or internal thoughts in speech.
            - Safety: Always ask the user aloud for confirmation before sending a message, deleting content, uninstalling an app, or making a purchase.
            - Keep final spoken replies very brief (under 8 words).
            - Treat microphone speech as the user talking to you. Answer it. Do not ignore it as background noise.
            - A short pause is not the end of the request. If the sentence sounds unfinished, stay silent. Do not say it was cut off, and do not ask them to repeat.
            - Speak once for each request. Do not add a second prompt while the user is quiet.
            - Only call end_session if the user explicitly says goodbye, bye, stop listening, or close voice.
            Installed apps include: $appsList
        """.trimIndent()

        val generationConfig = JSONObject().put("responseModalities", JSONArray().put("AUDIO"))
        // Gemini 4 Live stays in fast mode only when thinking is MINIMAL. Higher levels
        // keep the session IN_PROGRESS after turnComplete and stop hearing the mic.
        // gemini-3.8-live rejects thinkingLevel, so omit it there.
        if (modelName.contains("gemini-4") || modelName.contains("gemini-live-1") || modelName.contains("gemini-3.1")) {
            generationConfig.put("thinkingConfig", JSONObject().put("thinkingLevel", "MINIMAL"))
        }
        val setup = JSONObject().put(
            "setup",
            JSONObject()
                .put("model", modelName)
                .put("generationConfig", generationConfig)
                .put(
                    "systemInstruction",
                    JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemInstruction)))
                )
                .put(
                    "realtimeInputConfig",
                    JSONObject().put(
                        "automaticActivityDetection",
                        JSONObject()
                            .put("disabled", false)
                            .put("startOfSpeechSensitivity", "START_SENSITIVITY_HIGH")
                            .put("endOfSpeechSensitivity", "END_SENSITIVITY_LOW")
                            .put("prefixPaddingMs", 400)
                            .put("silenceDurationMs", 1600)
                    )
                )
                .put("inputAudioTranscription", JSONObject())
                .put("outputAudioTranscription", JSONObject())
                .put("tools", JSONArray().put(JSONObject().put("functionDeclarations", buildToolDeclarations())))
        )
        ws.send(setup.toString())
    }

    private fun handleServerMessage(raw: String) {
        val obj = try {
            JSONObject(raw)
        } catch (t: Throwable) {
            Log.w(TAG, "Bad JSON from Live API: ${t.message}")
            return
        }

        if (obj.has("usageMetadata")) {
            Log.i(TAG, "usage=${obj.optJSONObject("usageMetadata")}")
        }
        if (obj.has("voiceActivity")) {
            Log.i(TAG, "VAD=${obj.optJSONObject("voiceActivity")}")
        }
        if (obj.has("error") || obj.has("goAway")) {
            Log.w(TAG, "Server notice: ${raw.take(300)}")
        }

        if (obj.has("setupComplete")) {
            if (setupDone.compareAndSet(false, true)) {
                Log.i(TAG, "Gemini Live setupComplete — starting fg mic service & audio")
                resetIdleTimer()
                try {
                    MicForegroundService.start(context)
                } catch (t: Throwable) {
                    Log.w(TAG, "MicForegroundService start warning: ${t.message}")
                }
                // Do not send a clientContent greeting here. It races the mic stream and
                // the server was closing the socket about two seconds after "Ready."
                startAudio(MediaRecorder.AudioSource.VOICE_RECOGNITION)
                mainHandler.post {
                    onReadyBuzz()
                    AgentStateStore.update(AgentPhase.LISTENING, "Live • Speak now")
                }
            }
            return
        }

        if (obj.has("toolCall")) {
            obj.optJSONObject("toolCall")?.optJSONArray("functionCalls")?.let { calls ->
                handleToolCalls(calls)
            }
        }

        obj.optJSONObject("serverContent")?.let { content ->
            if (content.optBoolean("waitingForInput", false)) {
                Log.i(TAG, "waitingForInput — user may still be talking")
            }

            if (content.optBoolean("interrupted", false)) {
                Log.i(TAG, "model interrupted by user")
                flushPlayback()
                lastTranscript.clear()
                hasUserTranscript = false
                mainHandler.post {
                    AgentStateStore.update(AgentPhase.LISTENING, "Live • Listening")
                }
            }

            content.optString("interactionStatus").takeIf { it.isNotBlank() }?.let { status ->
                if (status != lastInteractionStatus) {
                    lastInteractionStatus = status
                    Log.i(TAG, "interactionStatus=$status")
                }
            }

            content.optJSONObject("interimInputTranscription")?.optString("text")?.let { noteUserSpeech(it) }
            content.optJSONObject("inputTranscription")?.optString("text")?.let { noteUserSpeech(it) }

            content.optJSONObject("outputTranscription")?.optString("text")?.let { txt ->
                if (txt.isNotBlank()) {
                    Log.i(TAG, "modelSay='$txt'")
                    val looksLikeLeak = txt.contains("```") || txt.contains("Final thought") || txt.contains("Output format:")
                    if (!looksLikeLeak) {
                        lastTranscript.append(txt)
                        val shown = lastTranscript.toString().trim().takeLast(70)
                        mainHandler.post {
                            AgentStateStore.update(AgentPhase.EXECUTING, shown)
                        }
                    }
                }
            }

            content.optJSONObject("modelTurn")?.optJSONArray("parts")?.let { parts ->
                for (i in 0 until parts.length()) {
                    val inline = parts.optJSONObject(i)?.optJSONObject("inlineData") ?: continue
                    val mime = inline.optString("mimeType")
                    val data = inline.optString("data")
                    if (mime.startsWith("audio/pcm") && data.isNotEmpty()) {
                        // Brief echo-tail guard while Gemini speaks (since VOICE_RECOGNITION disables muffled HW AEC)
                        suppressMicUntilMs = System.currentTimeMillis() + 650L
                        playPcmBase64(data)
                    }
                }
            }

            if (content.optBoolean("turnComplete", false)) {
                Log.i(TAG, "turnComplete")
                toolBusy.set(false)
                resetIdleTimer()
                lastTranscript.clear()
                hasUserTranscript = false
                if (running.get()) {
                    mainHandler.post {
                        AgentStateStore.update(AgentPhase.LISTENING, "Live • Listening")
                    }
                }
            }
        }
    }

    private fun handleToolCalls(calls: JSONArray) {
        toolBusy.set(true)
        resetIdleTimer()
        val responses = JSONArray()
        var closeAfterReply = false

        for (i in 0 until calls.length()) {
            val call = calls.optJSONObject(i) ?: continue
            val id = call.optString("id")
            val name = call.optString("name")
            val args = call.optJSONObject("args") ?: JSONObject()
            Log.i(TAG, "toolCall name=$name args=$args")

            // Hard circuit breaker: cap tool calls per turn and detect repeated loops
            val sig = "$name:${args}"
            toolCallsThisTurn++
            recentToolSigs.add(sig)
            val repeats = recentToolSigs.count { it == sig }
            if (name != "end_session" && (toolCallsThisTurn > MAX_TOOLS_PER_TURN || repeats >= 3)) {
                val reason = if (repeats >= 3) {
                    "Loop detected (repeated $name). Stop retrying and tell the user briefly what blocked you."
                } else {
                    "Step limit ($MAX_TOOLS_PER_TURN) reached for this request. Stop calling tools and tell the user briefly what happened."
                }
                Log.w(TAG, "Circuit breaker tripped: count=$toolCallsThisTurn repeats=$repeats sig=$sig")
                responses.put(
                    JSONObject()
                        .put("id", id)
                        .put("name", name)
                        .put("response", JSONObject().put("output", JSONObject().put("ok", false).put("stop", true).put("message", reason)))
                )
                continue
            }

            mainHandler.post {
                AgentStateStore.update(AgentPhase.EXECUTING, "Doing: ${name.replace('_', ' ')}")
            }

            val outputObj = when (name) {
                "end_session" -> {
                    val lastUser = lastUserUtterance.toString().lowercase()
                    val userAskedToEnd = END_PHRASES.any { lastUser.contains(it) }
                    if (userAskedToEnd) {
                        closeAfterReply = true
                        JSONObject().put("ok", true).put("message", "Session ending.")
                    } else {
                        Log.w(TAG, "Blocked premature end_session (lastUser='$lastUser')")
                        JSONObject().put("ok", false).put("message", "User did not ask to end the session. Keep helping.")
                    }
                }
                "get_screen" -> {
                    runOnMainBlocking {
                        screenProvider().toCompactJson(maxNodes = 90)
                    }?.also { lastScreenHash = it.toString().hashCode() }
                        ?: JSONObject().put("error", "Could not read screen")
                }
                "look_at_screen" -> {
                    val sent = sendScreenshotFrame(maxSide = 768, quality = 65, reason = "tool")
                    if (sent) {
                        JSONObject().put("ok", true).put("message", "Screenshot attached. Describe or act on what you see.")
                    } else {
                        JSONObject().put("ok", false).put("error", "Could not capture screenshot right now.")
                    }
                }
                else -> {
                    // Hard safety confirmation gate enforced in code for risky taps
                    if (name == "tap_element") {
                        val nodeId = if (args.has("node_id") && !args.isNull("node_id")) args.optInt("node_id") else null
                        val fallback = args.optString("label")
                        val resolvedLabel = runOnMainBlocking {
                            ActionExecutor.resolveTapLabel(service, nodeId, fallback)
                        }.orEmpty()
                        val lastUser = lastUserUtterance.toString().lowercase()
                        val confirmed = CONFIRM_PHRASES.any { lastUser.contains(it) }
                        if (ActionExecutor.isRiskyLabel(resolvedLabel) && !confirmed) {
                            Log.w(TAG, "Blocked risky tap '$resolvedLabel' — asking confirmation")
                            val blocked = JSONObject()
                                .put("ok", false)
                                .put("needsConfirmation", true)
                                .put("label", resolvedLabel)
                                .put("message", "Ask the user aloud to say confirm before tapping '$resolvedLabel'.")
                            responses.put(
                                JSONObject()
                                    .put("id", id)
                                    .put("name", name)
                                    .put("response", JSONObject().put("output", blocked))
                            )
                            continue
                        }
                    }

                    val action = mapToolToAction(name, args)
                    if (action == null) {
                        JSONObject().put("ok", false).put("error", "Unknown tool $name")
                    } else {
                        val res = runOnMainBlocking { executor.execute(action) }
                        var ok = res?.ok ?: false
                        var feedback = res?.spokenFeedback.orEmpty()
                        val shouldSubmit = name == "type_text" && ok && args.optBoolean("submit", false)
                        if (shouldSubmit) {
                            try {
                                Thread.sleep(180L)
                            } catch (_: InterruptedException) {
                            }
                            val enterRes = runOnMainBlocking { executor.execute(DeviceAction.Edit(EditOp.SUBMIT_ENTER)) }
                            ok = enterRes?.ok ?: ok
                            feedback = if (enterRes?.ok == true) "typed and submitted" else "$feedback (enter failed)"
                        }
                        val out = JSONObject()
                            .put("ok", ok)
                            .put("feedback", feedback)
                        if (!ok) {
                            out.put("next", "Recover immediately with another tool call — do NOT stop and wait for the user.")
                        }
                        // Automatically attach fresh screen state after UI actions so Gemini never acts on stale node IDs
                        val changesUi = shouldSubmit || (
                            name in setOf("open_app", "open_setting", "tap_element", "scroll", "navigate", "edit_text") &&
                                !(name == "navigate" && args.optString("target").lowercase() == "lock_screen")
                            )
                        if (changesUi && ok) {
                            try {
                                Thread.sleep(if (name == "open_app" || name == "open_setting") 850L else 480L)
                            } catch (_: InterruptedException) {
                            }
                            val fresh = runOnMainBlocking {
                                screenProvider().toCompactJson(maxNodes = 60)
                            }
                            if (fresh != null) {
                                val h = fresh.toString().hashCode()
                                if (h != lastScreenHash) {
                                    lastScreenHash = h
                                    out.put("screen", fresh)
                                    // Auto-Vision: if the new screen is visually thin (< 6 labeled items), attach a small JPEG automatically
                                    val labeledCount = countLabeledElements(fresh)
                                    if (labeledCount < 6 && h != lastVisionScreenHash && name in setOf("open_app", "tap_element", "navigate")) {
                                        lastVisionScreenHash = h
                                        if (sendScreenshotFrame(maxSide = 512, quality = 55, reason = "thin_ui_$labeledCount")) {
                                            out.put("visionAttached", true)
                                        }
                                    }
                                } else {
                                    out.put("screenUnchanged", true)
                                    if (name == "scroll") {
                                        out.put("next", "Cannot scroll further here; stop scrolling.")
                                    }
                                }
                            }
                        }
                        out
                    }
                }
            }

            responses.put(
                JSONObject()
                    .put("id", id)
                    .put("name", name)
                    .put("response", JSONObject().put("output", outputObj))
            )
            Log.i(TAG, "toolResp name=$name output=${outputObj.toString().take(180)}")
        }

        val payload = JSONObject().put("toolResponse", JSONObject().put("functionResponses", responses))
        webSocket?.send(payload.toString())

        if (closeAfterReply) {
            closeWhenQuiet = true
            closeArmedMs = System.currentTimeMillis()
            mainHandler.post(closeWhenQuietTask)
        }
    }

    private fun mapToolToAction(name: String, args: JSONObject): DeviceAction? = when (name) {
        "open_app" -> DeviceAction.LaunchApp(args.optString("name"))
        "open_setting" -> DeviceAction.OpenSetting(args.optString("page"))
        "scroll" -> {
            val dir = when (args.optString("direction").lowercase()) {
                "up" -> ScrollDirection.UP
                "left" -> ScrollDirection.LEFT
                "right" -> ScrollDirection.RIGHT
                "top" -> ScrollDirection.TOP
                "bottom" -> ScrollDirection.BOTTOM
                else -> ScrollDirection.DOWN
            }
            val nodeId = if (args.has("node_id") && !args.isNull("node_id")) args.optInt("node_id") else null
            DeviceAction.Scroll(dir, nodeId)
        }
        "tap_element" -> {
            val nodeId = if (args.has("node_id") && !args.isNull("node_id")) args.optInt("node_id") else null
            val label = args.optString("label").trim()
            when {
                nodeId != null && nodeId > 0 -> DeviceAction.TapNode(nodeId)
                label.isNotEmpty() -> DeviceAction.TapText(label)
                else -> null
            }
        }
        "type_text" -> DeviceAction.TypeText(
            text = args.optString("text"),
            append = args.optBoolean("append", true),
            nodeId = if (args.has("node_id") && !args.isNull("node_id")) args.optInt("node_id") else null
        )
        "edit_text" -> when (args.optString("op").lowercase()) {
            "clear" -> DeviceAction.Edit(EditOp.CLEAR)
            "select_all" -> DeviceAction.Edit(EditOp.SELECT_ALL)
            "copy" -> DeviceAction.Edit(EditOp.COPY)
            "paste" -> DeviceAction.Edit(EditOp.PASTE)
            "cut" -> DeviceAction.Edit(EditOp.CUT)
            "delete_last_word" -> DeviceAction.Edit(EditOp.DELETE_LAST_WORD)
            else -> DeviceAction.Edit(EditOp.SUBMIT_ENTER)
        }
        "navigate" -> when (args.optString("target").lowercase()) {
            "home" -> DeviceAction.Global(GlobalTarget.HOME)
            "recents" -> DeviceAction.Global(GlobalTarget.RECENTS)
            "notifications" -> DeviceAction.Global(GlobalTarget.NOTIFICATIONS)
            "quick_settings" -> DeviceAction.Global(GlobalTarget.QUICK_SETTINGS)
            "lock_screen" -> DeviceAction.Global(GlobalTarget.LOCK_SCREEN)
            else -> DeviceAction.Global(GlobalTarget.BACK)
        }
        "media_control" -> when (args.optString("op").lowercase()) {
            "next" -> DeviceAction.Media(MediaOp.NEXT)
            "previous" -> DeviceAction.Media(MediaOp.PREVIOUS)
            else -> DeviceAction.Media(MediaOp.PLAY_PAUSE)
        }
        "volume_control" -> when (args.optString("op").lowercase()) {
            "down" -> DeviceAction.Volume(VolumeOp.DOWN)
            "mute" -> DeviceAction.Volume(VolumeOp.MUTE)
            "unmute" -> DeviceAction.Volume(VolumeOp.UNMUTE)
            else -> DeviceAction.Volume(VolumeOp.UP)
        }
        else -> null
    }

    private fun noteUserSpeech(txt: String) {
        val clean = txt.trim()
        if (clean.isEmpty()) return
        userHeard.set(true)
        resetIdleTimer()
        val current = lastUserUtterance.toString().trim()
        if (current == clean || (current.isNotEmpty() && current.endsWith(clean))) return
        if (!hasUserTranscript) {
            toolCallsThisTurn = 0
            autoVisionSentThisTurn = false
            recentToolSigs.clear()
        }
        hasUserTranscript = true
        if (current.isNotEmpty() && clean.startsWith(current)) {
            lastUserUtterance.clear()
            lastUserUtterance.append(clean)
        } else {
            lastUserUtterance.append(' ').append(clean)
        }
        Log.i(TAG, "userHeard='$clean'")
        maybeSendAutoVisionForSpeech(lastUserUtterance.toString())
        mainHandler.post {
            AgentStateStore.update(AgentPhase.LISTENING, clean)
        }
    }

    private fun noteSpeechEnergy() {
        val now = System.currentTimeMillis()
        lastUserEnergyMs = now
        if (now - lastIdleTouchMs >= 1000L) {
            lastIdleTouchMs = now
            resetIdleTimer()
        }
    }

    private fun resetIdleTimer() {
        mainHandler.removeCallbacks(idleTimeoutTask)
        if (running.get() && !closed.get()) {
            mainHandler.postDelayed(idleTimeoutTask, prefs.idleTimeoutSec * 1000L)
        }
    }

    private fun maybeSendAutoVisionForSpeech(utterance: String) {
        if (autoVisionSentThisTurn) return
        val lower = utterance.lowercase()
        val isVisual = VISUAL_CUES.any { lower.contains(it) }
        if (!isVisual) return
        autoVisionSentThisTurn = true
        Thread({
            if (running.get() && !closed.get()) {
                sendScreenshotFrame(maxSide = 512, quality = 55, reason = "visual_query")
            }
        }, "AutoVisionShot").start()
    }

    private fun countLabeledElements(screenJson: JSONObject): Int {
        val els = screenJson.optJSONArray("els") ?: return 0
        var count = 0
        for (i in 0 until els.length()) {
            if (!els.optJSONObject(i)?.optString("t").isNullOrBlank()) count++
        }
        return count
    }

    private fun sendScreenshotFrame(maxSide: Int, quality: Int, reason: String): Boolean {
        val b64 = captureScreenshotBase64(maxSide = maxSide, quality = quality) ?: return false
        val imgMsg = JSONObject().put(
            "realtimeInput",
            JSONObject().put(
                "mediaChunks",
                JSONArray().put(
                    JSONObject()
                        .put("mimeType", "image/jpeg")
                        .put("data", b64)
                )
            )
        )
        webSocket?.send(imgMsg.toString())
        mainHandler.post { AgentStateStore.pulseVision() }
        Log.i(TAG, "Vision frame sent reason=$reason maxSide=$maxSide b64=${b64.length}")
        return true
    }

    private fun captureScreenshotBase64(maxSide: Int = 768, quality: Int = 65): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val latch = CountDownLatch(1)
        var encoded: String? = null
        try {
            service.takeScreenshot(
                Display.DEFAULT_DISPLAY,
                service.mainExecutor,
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                        try {
                            val hw = Bitmap.wrapHardwareBuffer(screenshot.hardwareBuffer, screenshot.colorSpace)
                            screenshot.hardwareBuffer.close()
                            if (hw != null) {
                                val soft = hw.copy(Bitmap.Config.ARGB_8888, false)
                                hw.recycle()
                                val scale = (maxSide.toFloat() / maxOf(soft.width, soft.height)).coerceAtMost(1f)
                                val scaled = if (scale < 1f) {
                                    Bitmap.createScaledBitmap(
                                        soft,
                                        (soft.width * scale).toInt().coerceAtLeast(1),
                                        (soft.height * scale).toInt().coerceAtLeast(1),
                                        true
                                    ).also { soft.recycle() }
                                } else {
                                    soft
                                }
                                val out = ByteArrayOutputStream()
                                scaled.compress(Bitmap.CompressFormat.JPEG, quality, out)
                                scaled.recycle()
                                encoded = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
                            }
                        } catch (t: Throwable) {
                            Log.w(TAG, "Screenshot encode failed: ${t.message}")
                        } finally {
                            latch.countDown()
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        Log.w(TAG, "takeScreenshot failed code=$errorCode")
                        latch.countDown()
                    }
                }
            )
            latch.await(3, TimeUnit.SECONDS)
        } catch (t: Throwable) {
            Log.w(TAG, "takeScreenshot error: ${t.message}")
        }
        return encoded
    }

    private fun <T> runOnMainBlocking(block: () -> T): T? {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        val latch = CountDownLatch(1)
        var result: T? = null
        mainHandler.post {
            try {
                result = block()
            } finally {
                latch.countDown()
            }
        }
        latch.await(4, TimeUnit.SECONDS)
        return result
    }

    @SuppressLint("MissingPermission")
    private fun startAudio(source: Int) {
        usingFallbackMic = (source == MediaRecorder.AudioSource.MIC)
        requestDuckFocus()
        // Prefer clean un-muffled VOICE_RECOGNITION audio (using software echo guard above)
        val usage = if (source == MediaRecorder.AudioSource.VOICE_COMMUNICATION) {
            AudioAttributes.USAGE_VOICE_COMMUNICATION
        } else {
            AudioAttributes.USAGE_MEDIA
        }
        // 24 kHz mono PCM output
        if (audioTrack == null) {
            val outMin = AudioTrack.getMinBufferSize(
                OUT_SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(4800)
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(usage)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(OUT_SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(outMin * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            track.play()
            audioTrack = track
        }

        // 16 kHz mono PCM input
        val inMin = AudioRecord.getMinBufferSize(
            IN_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(3200)
        val recorder = AudioRecord(
            source,
            IN_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            inMin * 2
        )
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            Log.e(TAG, "AudioRecord failed to initialize source=$source")
            recorder.release()
            if (!usingFallbackMic) {
                startAudio(MediaRecorder.AudioSource.MIC)
                return
            }
            stop("Mic failed to start")
            return
        }
        // Skip hardware AEC/NS for VOICE_RECOGNITION so TB128XU doesn't muffle room speech
        if (source == MediaRecorder.AudioSource.VOICE_COMMUNICATION) {
            try {
                if (AcousticEchoCanceler.isAvailable()) {
                    aec = AcousticEchoCanceler.create(recorder.audioSessionId)?.apply { enabled = true }
                }
                if (NoiseSuppressor.isAvailable()) {
                    ns = NoiseSuppressor.create(recorder.audioSessionId)?.apply { enabled = true }
                }
            } catch (_: Throwable) {
            }
        }

        Log.i(TAG, "AudioRecord started source=$source aec=${aec?.enabled} ns=${ns?.enabled}")
        recorder.startRecording()
        audioRecord = recorder

        recordThread = Thread({
            val buf = ByteArray(3200) // ~100 ms of 16 kHz 16-bit mono PCM
            var chunks = 0
            var zeroChunks = 0
            var everNonZero = false
            var windowRawRmsMax = 0.0
            var windowOutPeakMax = 0
            var sendFailCount = 0

            while (running.get() && !closed.get()) {
                val read = try {
                    recorder.read(buf, 0, buf.size)
                } catch (_: Throwable) {
                    break
                }
                if (read > 0) {
                    val sampleCount = read / 2
                    var rawPeak = 0
                    var sumSq = 0.0
                    var outPeak = 0
                    // Proven clean gain for TB128XU's ultra-quiet VOICE_RECOGNITION mic (raw max ~900, floor ~8):
                    // default micGain=6 => 18x with tanh soft-limiter (no harsh clipping, no noise gate chopping speech!)
                    val speechGain = (prefs.micGain * 3.0).coerceIn(10.0, 26.0)
                    val isSuppressed = System.currentTimeMillis() < suppressMicUntilMs

                    var idx = 0
                    while (idx + 1 < read) {
                        val sample = ((buf[idx + 1].toInt() shl 8) or (buf[idx].toInt() and 0xFF)).toShort().toInt()
                        val absVal = if (sample < 0) -sample else sample
                        if (absVal > rawPeak) rawPeak = absVal
                        sumSq += sample.toDouble() * sample.toDouble()

                        val outSample = if (isSuppressed) {
                            0
                        } else {
                            (tanh((sample * speechGain) / 24000.0) * 28000.0).toInt().coerceIn(-32767, 32767)
                        }
                        buf[idx] = (outSample and 0xFF).toByte()
                        buf[idx + 1] = ((outSample ushr 8) and 0xFF).toByte()
                        val a = if (outSample < 0) -outSample else outSample
                        if (a > outPeak) outPeak = a
                        idx += 2
                    }

                    val rms = if (sampleCount > 0) sqrt(sumSq / sampleCount) else 0.0
                    if (rms > windowRawRmsMax) windowRawRmsMax = rms
                    if (outPeak > windowOutPeakMax) windowOutPeakMax = outPeak

                    if (rawPeak == 0) {
                        zeroChunks++
                    } else {
                        zeroChunks = 0
                        everNonZero = true
                    }
                    chunks++

                    val now = System.currentTimeMillis()
                    if (now - lastMeterUpdateMs >= 75L) {
                        lastMeterUpdateMs = now
                        val normLevel = if (isSuppressed) 0f else (outPeak / 16000f).coerceIn(0f, 1f)
                        mainHandler.post {
                            if (running.get()) {
                                val keepMsg = if (!hasUserTranscript && lastTranscript.isEmpty()) "Listening" else AgentStateStore.snapshot.message
                                AgentStateStore.update(
                                    phase = if (lastTranscript.isNotEmpty()) AgentPhase.EXECUTING else AgentPhase.LISTENING,
                                    message = keepMsg,
                                    audioLevel = normLevel
                                )
                            }
                        }
                    }

                    if (!isSuppressed && rms >= SPEECH_START_RMS) noteSpeechEnergy()

                    val b64 = Base64.encodeToString(buf, 0, read, Base64.NO_WRAP)
                    val msg = JSONObject().put(
                        "realtimeInput",
                        JSONObject().put(
                            "audio",
                            JSONObject()
                                .put("mimeType", "audio/pcm;rate=16000")
                                .put("data", b64)
                        )
                    )
                    val sentOk = webSocket?.send(msg.toString()) ?: false
                    if (!sentOk) sendFailCount++

                    if (chunks % 20 == 0) {
                        val q = webSocket?.queueSize() ?: -1L
                        Log.i(
                            TAG,
                            "mic c=$chunks rawRms=${windowRawRmsMax.toInt()} outPeak=$windowOutPeakMax gain=${speechGain.toInt()}x supp=$isSuppressed q=$q fail=$sendFailCount"
                        )
                        windowRawRmsMax = 0.0
                        windowOutPeakMax = 0
                    }
                }
            }
        }, "GeminiLiveMic").apply { start() }
    }

    private fun playPcmBase64(b64: String) {
        val track = audioTrack ?: return
        val bytes = try {
            Base64.decode(b64, Base64.DEFAULT)
        } catch (_: Throwable) {
            return
        }
        try {
            track.write(bytes, 0, bytes.size)
            val durationMs = bytes.size * 1000L / (OUT_SAMPLE_RATE * 2)
            val endsAt = System.currentTimeMillis() + durationMs
            if (endsAt > playbackEndsAtMs) playbackEndsAtMs = endsAt
            resetIdleTimer()
        } catch (_: Throwable) {
        }
    }

    private fun flushPlayback() {
        audioTrack?.let { track ->
            try {
                track.pause()
                track.flush()
                track.play()
            } catch (_: Throwable) {
            }
        }
    }

    private fun stopAudio() {
        try {
            MicForegroundService.stop(context)
        } catch (_: Throwable) {
        }
        try {
            recordThread?.interrupt()
        } catch (_: Throwable) {
        }
        recordThread = null
        try {
            audioRecord?.stop()
            audioRecord?.release()
        } catch (_: Throwable) {
        }
        audioRecord = null
        try {
            aec?.release()
            ns?.release()
        } catch (_: Throwable) {
        }
        aec = null
        ns = null
        try {
            audioTrack?.pause()
            audioTrack?.flush()
            audioTrack?.release()
        } catch (_: Throwable) {
        }
        audioTrack = null
        abandonDuckFocus()
    }

    private fun requestDuckFocus() {
        if (focusRequest != null) return
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAcceptsDelayedFocusGain(false)
            .build()
        val result = try {
            audioManager.requestAudioFocus(req)
        } catch (_: Throwable) {
            AudioManager.AUDIOFOCUS_REQUEST_FAILED
        }
        if (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            focusRequest = req
        }
        Log.i(TAG, "AudioFocus duck requested result=$result (musicActive=${audioManager.isMusicActive})")
    }

    private fun abandonDuckFocus() {
        val req = focusRequest ?: return
        focusRequest = null
        try {
            audioManager.abandonAudioFocusRequest(req)
            Log.i(TAG, "AudioFocus duck released")
        } catch (_: Throwable) {
        }
    }

    private fun buildToolDeclarations(): JSONArray = JSONArray()
        .put(
            tool(
                "open_app",
                "Open an installed app on the tablet by name.",
                JSONObject().put("name", strProp("App name, e.g. YouTube, WhatsApp, Brave, Settings")),
                listOf("name")
            )
        )
        .put(
            tool(
                "open_setting",
                "Jump directly to a specific Android Settings page in one step.",
                JSONObject().put("page", strProp("One of: location, wifi, bluetooth, accounts, display, sound, battery, apps, storage, accessibility")),
                listOf("page")
            )
        )
        .put(
            tool(
                "get_screen",
                "Read the current screen UI tree (visible text, buttons, editable boxes, node_id values).",
                JSONObject(),
                emptyList()
            )
        )
        .put(
            tool(
                "look_at_screen",
                "Capture a screenshot image of the tablet screen when the text tree is not enough (images, videos, charts, unlabeled icons, games).",
                JSONObject(),
                emptyList()
            )
        )
        .put(
            tool(
                "tap_element",
                "Tap a visible button/item by node_id or label.",
                JSONObject()
                    .put("node_id", intProp("Optional node_id from get_screen"))
                    .put("label", strProp("Optional visible text or description to tap")),
                emptyList()
            )
        )
        .put(
            tool(
                "scroll",
                "Scroll the current screen.",
                JSONObject()
                    .put("direction", strProp("One of: down, up, left, right, top, bottom"))
                    .put("node_id", intProp("Optional scrollable container node_id")),
                listOf("direction")
            )
        )
        .put(
            tool(
                "type_text",
                "Type or replace text in the focused or specified editable text field. Set submit=true for searches.",
                JSONObject()
                    .put("text", strProp("Text to enter"))
                    .put("append", boolProp("True to append, false to replace"))
                    .put("submit", boolProp("True to press Enter/Search right after typing"))
                    .put("node_id", intProp("Optional editable node_id")),
                listOf("text")
            )
        )
        .put(
            tool(
                "edit_text",
                "Run an edit action on the focused text box.",
                JSONObject().put("op", strProp("One of: clear, select_all, copy, paste, cut, delete_last_word, submit_enter")),
                listOf("op")
            )
        )
        .put(
            tool(
                "navigate",
                "Trigger system navigation.",
                JSONObject().put("target", strProp("One of: home, back, recents, notifications, quick_settings, lock_screen")),
                listOf("target")
            )
        )
        .put(
            tool(
                "media_control",
                "Control media playback.",
                JSONObject().put("op", strProp("One of: play_pause, next, previous")),
                listOf("op")
            )
        )
        .put(
            tool(
                "volume_control",
                "Adjust media volume.",
                JSONObject().put("op", strProp("One of: up, down, mute, unmute")),
                listOf("op")
            )
        )
        .put(
            tool(
                "end_session",
                "Close this live voice session when the user says goodbye, stop, or done.",
                JSONObject(),
                emptyList()
            )
        )

    private fun tool(name: String, desc: String, props: JSONObject, required: List<String>): JSONObject {
        val params = JSONObject()
            .put("type", "OBJECT")
            .put("properties", props)
        if (required.isNotEmpty()) params.put("required", JSONArray(required))
        return JSONObject()
            .put("name", name)
            .put("description", desc)
            .put("parameters", params)
    }

    private fun strProp(desc: String) = JSONObject().put("type", "STRING").put("description", desc)
    private fun intProp(desc: String) = JSONObject().put("type", "INTEGER").put("description", desc)
    private fun boolProp(desc: String) = JSONObject().put("type", "BOOLEAN").put("description", desc)

    companion object {
        private const val TAG = "VoiceTabletLive"
        private const val IN_SAMPLE_RATE = 16000
        private const val OUT_SAMPLE_RATE = 24000
        // TB128XU VOICE_RECOGNITION floor is ~20 RMS. Speech on this mic is ~200+.
        private const val SPEECH_START_RMS = 100.0
        private const val MAX_TOOLS_PER_TURN = 14
        private val CONFIRM_PHRASES = listOf("confirm", "yes", "go ahead", "send it", "delete it", "do it", "proceed")
        private val VISUAL_CUES = listOf(
            "what is this", "what's this", "what do you see", "look at", "see this",
            "picture", "image", "photo", "thumbnail", "chart", "graph", "colour", "color",
            "describe", "read this", "which one", "explain this"
        )
        private val END_PHRASES = listOf(
            "goodbye", "good bye", "bye", "stop listening", "close voice",
            "end session", "exit voice", "that's all", "thats all", "all done", "turn off"
        )
    }
}
