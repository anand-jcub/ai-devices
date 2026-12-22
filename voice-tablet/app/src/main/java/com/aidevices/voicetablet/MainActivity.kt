package com.aidevices.voicetablet

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView

/**
 * Minimal single-screen setup and status UI observing AgentStateStore.
 */
class MainActivity : Activity() {
    private lateinit var prefs: AgentPrefs
    private lateinit var statusView: TextView
    private lateinit var primaryBtn: Button
    private lateinit var aiStatusView: TextView
    private lateinit var ttsSwitch: Switch
    private lateinit var liveSwitch: Switch
    private lateinit var wakeSwitch: Switch
    private lateinit var modelChip: Button
    private lateinit var gainChip: Button
    private lateinit var idleChip: Button

    private val observer: (AgentSnapshot) -> Unit = { snap ->
        runOnUiThread { render(snap) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = AgentPrefs(this)
        setContentView(buildUi())

        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
        }
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
        }
    }

    override fun onResume() {
        super.onResume()
        AgentStateStore.addListener(observer)
        refreshAiRow()
    }

    override fun onPause() {
        AgentStateStore.removeListener(observer)
        super.onPause()
    }

    private fun render(snap: AgentSnapshot) {
        val active = snap.serviceConnected
        statusView.text = if (active) {
            val phase = snap.phase.name.lowercase().replace('_', ' ')
            if (snap.message.isNotBlank()) "Service active  •  ${snap.message}" else "Service active  •  $phase"
        } else {
            "Accessibility service is off"
        }
        statusView.setTextColor(Color.parseColor(if (active) "#4ADE80" else "#FCA5A5"))

        primaryBtn.text = if (active) "Talk Now" else "Enable Accessibility"
        primaryBtn.setOnClickListener {
            if (active) {
                VoiceAccessibilityService.instance?.toggleListening()
            } else {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
        }
    }

    private fun refreshAiRow() {
        val wakeReady = WakeWordService.isModelInstalled(this)
        aiStatusView.text = if (prefs.isGeminiConfigured) {
            val mode = if (prefs.liveModeEnabled) "Live (${shortModel(prefs.liveModel)})" else "Offline STT + ${prefs.geminiModel}"
            val wake = if (wakeReady) (if (prefs.wakeWordEnabled) "Friday ON" else "Friday OFF") else "No wake model"
            "$mode  •  $wake"
        } else {
            "Offline commands active (add Gemini key)"
        }
        if (::modelChip.isInitialized) modelChip.text = shortModel(prefs.liveModel)
        if (::gainChip.isInitialized) gainChip.text = "Mic ${prefs.micGain}x"
        if (::idleChip.isInitialized) idleChip.text = "Idle ${prefs.idleTimeoutSec}s"
    }

    private fun shortModel(model: String): String = when {
        model.contains("4-live") -> "gemini-4-live"
        model.contains("3.8-live") -> "gemini-3.8-live"
        model.contains("native-audio") -> "2.5-audio"
        else -> model.substringAfterLast('/')
    }

    private fun makeChip(d: Float, onClick: () -> Unit): Button = Button(this).apply {
        isAllCaps = false
        setTextColor(Color.parseColor("#E2E8F0"))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        setPadding((12 * d).toInt(), (8 * d).toInt(), (12 * d).toInt(), (8 * d).toInt())
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 999f
            setColor(Color.parseColor("#1E293B"))
        }
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { marginEnd = (8 * d).toInt() }
        setOnClickListener { onClick() }
    }

    private fun showKeyDialog() {
        val input = EditText(this).apply {
            hint = "Paste Gemini API key"
            setText(prefs.geminiApiKey)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        AlertDialog.Builder(this)
            .setTitle("Gemini API Key")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                prefs.geminiApiKey = input.text.toString()
                refreshAiRow()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun buildUi(): ScrollView {
        val d = resources.displayMetrics.density
        val pad = (24 * d).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (48 * d).toInt(), pad, pad)
            setBackgroundColor(Color.parseColor("#0B0F14"))
        }

        val title = TextView(this).apply {
            text = "Voice Tablet"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 28f)
        }
        statusView = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setPadding(0, (8 * d).toInt(), 0, (24 * d).toInt())
        }

        primaryBtn = Button(this).apply {
            isAllCaps = false
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            setPadding(pad, (16 * d).toInt(), pad, (16 * d).toInt())
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 16 * d
                setColor(Color.parseColor("#2563EB"))
            }
        }

        val hint = TextView(this).apply {
            text = "Say \"Friday\" or hold Volume Up  •  Hold Volume Down to cancel"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, (14 * d).toInt(), 0, (24 * d).toInt())
        }

        val wakeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, (8 * d).toInt(), 0, (8 * d).toInt())
        }
        val wakeLabel = TextView(this).apply {
            text = "Wake word (\"Friday\")"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        wakeSwitch = Switch(this).apply {
            isChecked = prefs.wakeWordEnabled
            setOnCheckedChangeListener { _, checked ->
                prefs.wakeWordEnabled = checked
                VoiceAccessibilityService.instance?.refreshWakeWord()
                refreshAiRow()
            }
        }
        wakeRow.addView(wakeLabel)
        wakeRow.addView(wakeSwitch)

        val ttsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, (12 * d).toInt(), 0, (12 * d).toInt())
        }
        val ttsLabel = TextView(this).apply {
            text = "Spoken feedback"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        ttsSwitch = Switch(this).apply {
            isChecked = prefs.ttsEnabled
            setOnCheckedChangeListener { _, checked -> prefs.ttsEnabled = checked }
        }
        ttsRow.addView(ttsLabel)
        ttsRow.addView(ttsSwitch)

        val liveRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, (8 * d).toInt(), 0, (12 * d).toInt())
        }
        val liveLabel = TextView(this).apply {
            text = "Gemini Live voice mode"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        liveSwitch = Switch(this).apply {
            isChecked = prefs.liveModeEnabled
            setOnCheckedChangeListener { _, checked ->
                prefs.liveModeEnabled = checked
                refreshAiRow()
            }
        }
        liveRow.addView(liveLabel)
        liveRow.addView(liveSwitch)

        aiStatusView = TextView(this).apply {
            setTextColor(Color.parseColor("#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(0, (16 * d).toInt(), 0, (8 * d).toInt())
        }
        val chipRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, (8 * d).toInt(), 0, (12 * d).toInt())
        }
        val models = listOf(
            "models/gemini-4-live",
            "models/gemini-3.8-live",
            "models/gemini-2.5-flash-native-audio-latest"
        )
        modelChip = makeChip(d) {
            val next = models[(models.indexOf(prefs.liveModel) + 1) % models.size]
            prefs.liveModel = next
            refreshAiRow()
        }
        val gains = listOf(4, 6, 8)
        gainChip = makeChip(d) {
            val next = gains[(gains.indexOf(prefs.micGain) + 1) % gains.size]
            prefs.micGain = next
            refreshAiRow()
        }
        val idles = listOf(30, 45, 90)
        idleChip = makeChip(d) {
            val next = idles[(idles.indexOf(prefs.idleTimeoutSec) + 1) % idles.size]
            prefs.idleTimeoutSec = next
            refreshAiRow()
        }
        chipRow.addView(modelChip)
        chipRow.addView(gainChip)
        chipRow.addView(idleChip)

        val keyBtn = Button(this).apply {
            text = "Set Gemini API Key"
            isAllCaps = false
            setTextColor(Color.parseColor("#E2E8F0"))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 12 * d
                setColor(Color.parseColor("#1E293B"))
            }
            setOnClickListener { showKeyDialog() }
        }

        val cheatsheet = TextView(this).apply {
            text = "Offline commands:\n" +
                "• open <app> (YouTube, WhatsApp, Brave, Settings…)\n" +
                "• scroll down / up / left / right / top / bottom\n" +
                "• go back / home / recent apps / notifications / lock\n" +
                "• tap <button text>\n" +
                "• type <text> / clear / select all / copy / paste / enter\n" +
                "• pause / play / next / volume up / volume down / mute"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setLineSpacing(4 * d, 1f)
            setPadding(0, (28 * d).toInt(), 0, 0)
        }

        root.addView(title)
        root.addView(statusView)
        root.addView(primaryBtn)
        root.addView(hint)
        root.addView(wakeRow)
        root.addView(ttsRow)
        root.addView(liveRow)
        root.addView(aiStatusView)
        root.addView(chipRow)
        root.addView(keyBtn)
        root.addView(cheatsheet)

        return ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0B0F14"))
            addView(root)
        }
    }

    companion object {
        private const val REQ_MIC = 1001
        private const val REQ_NOTIF = 1002
    }
}
