package com.aidevices.voicetablet

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

data class AiPlanResult(
    val action: DeviceAction,
    val note: String = "",
    val done: Boolean = false
)

/**
 * Lightweight zero-dependency Gemini REST client returning one structured action step per call.
 */
class GeminiPlanner(private val prefs: AgentPrefs) {

    fun nextStep(
        goal: String,
        screenJson: JSONObject,
        installedApps: List<AppEntry>,
        history: List<String>
    ): AiPlanResult {
        val apiKey = prefs.geminiApiKey
        if (apiKey.isBlank()) {
            return AiPlanResult(
                action = DeviceAction.Speak("Gemini API key is not set yet."),
                done = true
            )
        }

        val endpoint =
            "https://generativelanguage.googleapis.com/v1beta/models/${prefs.geminiModel}:generateContent?key=$apiKey"

        val appSample = installedApps.take(80).joinToString(", ") { "${it.label} (${it.packageName})" }
        val systemPrompt = """
            You control an Android tablet via AccessibilityService.
            Given the user's goal, current screen JSON, history of steps taken, and installed apps,
            respond with ONE strict JSON object (no markdown fences) describing the next single action:
            {
              "action": "launch_app"|"click_node"|"tap_xy"|"scroll"|"set_text"|"append_text"|"global"|"edit"|"media"|"volume"|"speak"|"ask_confirm"|"done",
              "package": "<pkg for launch_app>",
              "node_id": <int for click_node/set_text/append_text/scroll>,
              "x": <float>, "y": <float>,
              "direction": "down"|"up"|"left"|"right"|"top"|"bottom",
              "text": "<text for set_text/append_text/speak/ask_confirm/done>",
              "global": "home"|"back"|"recents"|"notifications"|"quick_settings"|"lock_screen",
              "edit": "clear"|"select_all"|"copy"|"paste"|"cut"|"delete_last_word"|"submit_enter",
              "media": "play_pause"|"next"|"previous",
              "volume": "up"|"down"|"mute"|"unmute",
              "confirm_action": { ...nested action object when action == ask_confirm... },
              "note": "<short status phrase>"
            }
            Safety rule: Always use "ask_confirm" before sending a message, deleting data, uninstalling, or making a purchase.
            Keep "speak" and "done" messages brief and conversational.
        """.trimIndent()

        val userPayload = JSONObject()
            .put("goal", goal)
            .put("history", JSONArray(history))
            .put("screen", screenJson)
            .put("apps", appSample)
            .toString()

        val body = JSONObject()
            .put(
                "system_instruction",
                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt)))
            )
            .put(
                "contents",
                JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put("parts", JSONArray().put(JSONObject().put("text", userPayload)))
                )
            )
            .put(
                "generationConfig",
                JSONObject()
                    .put("responseMimeType", "application/json")
                    .put("temperature", 0.2)
            )

        val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 10_000
            readTimeout = 20_000
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
        }

        return try {
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(body.toString()) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val raw = BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { it.readText() }
            if (code !in 200..299) {
                return AiPlanResult(DeviceAction.Speak("Gemini request failed with code $code."), done = true)
            }
            parseResponse(raw)
        } catch (t: Throwable) {
            AiPlanResult(DeviceAction.Speak("Could not reach Gemini right now."), done = true)
        } finally {
            conn.disconnect()
        }
    }

    private fun parseResponse(raw: String): AiPlanResult {
        val root = JSONObject(raw)
        val text = root
            .optJSONArray("candidates")
            ?.optJSONObject(0)
            ?.optJSONObject("content")
            ?.optJSONArray("parts")
            ?.optJSONObject(0)
            ?.optString("text")
            .orEmpty()
            .trim()
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()

        if (text.isEmpty()) {
            return AiPlanResult(DeviceAction.Speak("Gemini returned an empty response."), done = true)
        }
        val obj = JSONObject(text)
        val type = obj.optString("action").lowercase()
        val note = obj.optString("note")

        if (type == "done") {
            return AiPlanResult(DeviceAction.Speak(obj.optString("text", "Done.")), note, done = true)
        }
        if (type == "ask_confirm") {
            val inner = obj.optJSONObject("confirm_action")
            val parsedInner = inner?.let { decodeAction(it) } ?: DeviceAction.Speak("Okay.")
            val prompt = obj.optString("text", "Say confirm to proceed, or cancel.")
            return AiPlanResult(DeviceAction.AskConfirm(prompt, parsedInner), note, done = true)
        }
        val action = decodeAction(obj)
        return AiPlanResult(action, note, done = action is DeviceAction.Speak)
    }

    private fun decodeAction(obj: JSONObject): DeviceAction = when (obj.optString("action").lowercase()) {
        "launch_app" -> DeviceAction.LaunchPackage(obj.optString("package"))
        "click_node" -> DeviceAction.TapNode(obj.optInt("node_id"))
        "tap_xy" -> DeviceAction.TapCoords(obj.optDouble("x", 0.0).toFloat(), obj.optDouble("y", 0.0).toFloat())
        "scroll" -> {
            val d = when (obj.optString("direction").lowercase()) {
                "up" -> ScrollDirection.UP
                "left" -> ScrollDirection.LEFT
                "right" -> ScrollDirection.RIGHT
                "top" -> ScrollDirection.TOP
                "bottom" -> ScrollDirection.BOTTOM
                else -> ScrollDirection.DOWN
            }
            val nId = if (obj.has("node_id") && !obj.isNull("node_id")) obj.optInt("node_id") else null
            DeviceAction.Scroll(d, nId)
        }
        "set_text" -> DeviceAction.TypeText(
            text = obj.optString("text"),
            append = false,
            nodeId = if (obj.has("node_id") && !obj.isNull("node_id")) obj.optInt("node_id") else null
        )
        "append_text" -> DeviceAction.TypeText(
            text = obj.optString("text"),
            append = true,
            nodeId = if (obj.has("node_id") && !obj.isNull("node_id")) obj.optInt("node_id") else null
        )
        "global" -> when (obj.optString("global").lowercase()) {
            "home" -> DeviceAction.Global(GlobalTarget.HOME)
            "recents" -> DeviceAction.Global(GlobalTarget.RECENTS)
            "notifications" -> DeviceAction.Global(GlobalTarget.NOTIFICATIONS)
            "quick_settings" -> DeviceAction.Global(GlobalTarget.QUICK_SETTINGS)
            "lock_screen" -> DeviceAction.Global(GlobalTarget.LOCK_SCREEN)
            else -> DeviceAction.Global(GlobalTarget.BACK)
        }
        "edit" -> when (obj.optString("edit").lowercase()) {
            "clear" -> DeviceAction.Edit(EditOp.CLEAR)
            "select_all" -> DeviceAction.Edit(EditOp.SELECT_ALL)
            "copy" -> DeviceAction.Edit(EditOp.COPY)
            "paste" -> DeviceAction.Edit(EditOp.PASTE)
            "cut" -> DeviceAction.Edit(EditOp.CUT)
            "delete_last_word" -> DeviceAction.Edit(EditOp.DELETE_LAST_WORD)
            else -> DeviceAction.Edit(EditOp.SUBMIT_ENTER)
        }
        "media" -> when (obj.optString("media").lowercase()) {
            "next" -> DeviceAction.Media(MediaOp.NEXT)
            "previous" -> DeviceAction.Media(MediaOp.PREVIOUS)
            else -> DeviceAction.Media(MediaOp.PLAY_PAUSE)
        }
        "volume" -> when (obj.optString("volume").lowercase()) {
            "down" -> DeviceAction.Volume(VolumeOp.DOWN)
            "mute" -> DeviceAction.Volume(VolumeOp.MUTE)
            "unmute" -> DeviceAction.Volume(VolumeOp.UNMUTE)
            else -> DeviceAction.Volume(VolumeOp.UP)
        }
        else -> DeviceAction.Speak(obj.optString("text", "Done."))
    }
}
