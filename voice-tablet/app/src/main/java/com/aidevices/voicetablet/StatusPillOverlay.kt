package com.aidevices.voicetablet

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.sin

/**
 * Minimal animated glowing AI orb + whisper caption rendered via TYPE_ACCESSIBILITY_OVERLAY.
 * Hidden completely while IDLE so screen chrome stays zero when not talking.
 */
class StatusPillOverlay(private val service: AccessibilityService) {
    private val windowManager = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val handler = Handler(Looper.getMainLooper())
    private var container: LinearLayout? = null
    private var orbView: OrbView? = null
    private var captionView: TextView? = null
    private var attached = false
    private val hideRunnable = Runnable { hideInternal() }

    private val observer: (AgentSnapshot) -> Unit = { snap ->
        handler.post { render(snap) }
    }

    fun start() {
        AgentStateStore.addListener(observer)
    }

    fun stop() {
        AgentStateStore.removeListener(observer)
        handler.removeCallbacks(hideRunnable)
        handler.post { hideInternal() }
    }

    private fun render(snap: AgentSnapshot) {
        handler.removeCallbacks(hideRunnable)
        if (snap.phase == AgentPhase.IDLE && snap.message.isBlank()) {
            hideInternal()
            return
        }

        val root = ensureContainer()
        val orb = orbView ?: return
        val caption = captionView ?: return

        orb.setState(snap.phase, snap.audioLevel, snap.visionPulseAtMs)
        val text = snap.message.trim()
        // Hide noisy level-bar placeholder strings now that the orb itself breathes with voice level
        val cleanText = if (text.startsWith("Live •") && (text.contains("▂") || text.contains("·"))) {
            "Listening"
        } else {
            text.ifBlank { snap.phase.name.lowercase().replace('_', ' ') }
        }
        caption.text = cleanText
        root.visibility = View.VISIBLE

        if (snap.phase == AgentPhase.IDLE || snap.phase == AgentPhase.ERROR) {
            handler.postDelayed(hideRunnable, 2200L)
        }
    }

    private fun ensureContainer(): LinearLayout {
        container?.let { if (attached) return it }
        val d = service.resources.displayMetrics.density

        val orb = OrbView(service).apply {
            layoutParams = LinearLayout.LayoutParams((34 * d).toInt(), (34 * d).toInt()).apply {
                marginEnd = (10 * d).toInt()
            }
        }
        val caption = TextView(service).apply {
            setTextColor(Color.parseColor("#F1F5F9"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.START
            maxWidth = (280 * d).toInt()
        }

        val root = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((10 * d).toInt(), (6 * d).toInt(), (16 * d).toInt(), (6 * d).toInt())
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 999f
                setColor(Color.parseColor("#D90B1220"))
                setStroke((1 * d).toInt(), Color.parseColor("#40FFFFFF"))
            }
            elevation = 10 * d
            addView(orb)
            addView(caption)
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = (30 * d).toInt()
        }

        try {
            windowManager.addView(root, params)
            attached = true
        } catch (_: Throwable) {
            attached = false
        }
        container = root
        orbView = orb
        captionView = caption
        return root
    }

    private fun hideInternal() {
        orbView?.pauseAnim()
        container?.let { view ->
            if (attached) {
                try {
                    windowManager.removeView(view)
                } catch (_: Throwable) {
                }
                attached = false
            }
        }
    }

    private class OrbView(context: Context) : View(context) {
        private val density = context.resources.displayMetrics.density
        private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeWidth = 2.6f * density
        }
        private val arcRect = RectF()
        private var phase = AgentPhase.IDLE
        private var targetLevel = 0f
        private var smoothLevel = 0f
        private var visionPulseAtMs = 0L
        private var animRunning = false
        private val startTimeMs = System.currentTimeMillis()

        fun setState(nextPhase: AgentPhase, level: Float, visionAt: Long) {
            phase = nextPhase
            targetLevel = level.coerceIn(0f, 1f)
            visionPulseAtMs = visionAt
            if (!animRunning && phase != AgentPhase.IDLE) {
                animRunning = true
                postInvalidateOnAnimation()
            } else {
                invalidate()
            }
        }

        fun pauseAnim() {
            animRunning = false
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return

            val cx = w / 2f
            val cy = h / 2f
            val baseR = minOf(w, h) * 0.28f
            val t = (System.currentTimeMillis() - startTimeMs) / 1000f

            // Smooth voice reactivity
            smoothLevel += (targetLevel - smoothLevel) * 0.35f

            val (primary, glow) = when (phase) {
                AgentPhase.LISTENING -> Color.parseColor("#38BDF8") to Color.parseColor("#2563EB")
                AgentPhase.THINKING -> Color.parseColor("#A78BFA") to Color.parseColor("#6D28D9")
                AgentPhase.EXECUTING -> Color.parseColor("#2DD4BF") to Color.parseColor("#0D9488")
                AgentPhase.AWAITING_CONFIRM -> Color.parseColor("#FBBF24") to Color.parseColor("#D97706")
                AgentPhase.ERROR -> Color.parseColor("#F87171") to Color.parseColor("#B91C1C")
                AgentPhase.IDLE -> Color.parseColor("#94A3B8") to Color.parseColor("#334155")
            }

            // Brief bright cyan flash when Auto-Vision captures a screenshot
            val sinceVision = System.currentTimeMillis() - visionPulseAtMs
            val visionActive = visionPulseAtMs > 0L && sinceVision in 0L..650L
            val activePrimary = if (visionActive) Color.parseColor("#67E8F9") else primary

            val breath = 0.5f + 0.5f * sin(t * 3.8f)
            val pulseBoost = when (phase) {
                AgentPhase.LISTENING -> smoothLevel * 0.38f + breath * 0.08f
                AgentPhase.EXECUTING -> breath * 0.20f + smoothLevel * 0.12f
                AgentPhase.AWAITING_CONFIRM -> breath * 0.22f
                else -> breath * 0.10f
            }

            val outerR = (baseR * (1.55f + pulseBoost)).coerceAtMost(minOf(w, h) * 0.49f)
            val innerR = baseR * (0.95f + pulseBoost * 0.35f)

            // Soft radial glow
            corePaint.shader = RadialGradient(
                cx, cy, outerR,
                intArrayOf(activePrimary, glow, Color.TRANSPARENT),
                floatArrayOf(0f, 0.45f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawCircle(cx, cy, outerR, corePaint)

            // Luminous core dot
            corePaint.shader = null
            corePaint.color = activePrimary
            canvas.drawCircle(cx, cy, innerR * 0.62f, corePaint)

            // State-specific outer ring motion
            if (phase == AgentPhase.THINKING) {
                val r = baseR * 1.45f
                arcRect.set(cx - r, cy - r, cx + r, cy + r)
                ringPaint.color = activePrimary
                ringPaint.alpha = 230
                val angle = (t * 240f) % 360f
                canvas.drawArc(arcRect, angle, 110f, false, ringPaint)
                canvas.drawArc(arcRect, angle + 180f, 70f, false, ringPaint)
            } else if (phase == AgentPhase.LISTENING && smoothLevel > 0.08f) {
                ringPaint.color = activePrimary
                ringPaint.alpha = (120 + (smoothLevel * 120)).toInt().coerceAtMost(255)
                canvas.drawCircle(cx, cy, baseR * (1.18f + smoothLevel * 0.42f), ringPaint)
            } else if (visionActive) {
                val p = sinceVision / 650f
                ringPaint.color = Color.parseColor("#E0F2FE")
                ringPaint.alpha = ((1f - p) * 255).toInt().coerceIn(0, 255)
                canvas.drawCircle(cx, cy, baseR * (1.1f + p * 0.85f), ringPaint)
            }

            if (animRunning && phase != AgentPhase.IDLE) {
                postInvalidateOnAnimation()
            }
        }
    }
}
