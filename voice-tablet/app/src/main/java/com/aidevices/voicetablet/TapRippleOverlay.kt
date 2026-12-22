package com.aidevices.voicetablet

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager

/**
 * Tiny non-touchable TYPE_ACCESSIBILITY_OVERLAY flashing a ring/path where Friday taps or swipes.
 */
class TapRippleOverlay(private val service: AccessibilityService) {
    private val wm = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val handler = Handler(Looper.getMainLooper())
    private var canvasView: RippleView? = null
    private var attached = false

    fun showTap(x: Float, y: Float) {
        handler.post {
            val view = ensureView()
            view.setTap(x, y)
            handler.removeCallbacks(clearTask)
            handler.postDelayed(clearTask, 450L)
        }
    }

    fun showSwipe(x1: Float, y1: Float, x2: Float, y2: Float) {
        handler.post {
            val view = ensureView()
            view.setSwipe(x1, y1, x2, y2)
            handler.removeCallbacks(clearTask)
            handler.postDelayed(clearTask, 480L)
        }
    }

    fun stop() {
        handler.removeCallbacks(clearTask)
        handler.post { detach() }
    }

    private val clearTask = Runnable {
        canvasView?.clear()
        detach()
    }

    private fun ensureView(): RippleView {
        canvasView?.let { if (attached) return it }
        val view = RippleView(service)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }
        try {
            wm.addView(view, params)
            attached = true
        } catch (_: Throwable) {
            attached = false
        }
        canvasView = view
        return view
    }

    private fun detach() {
        canvasView?.let { v ->
            if (attached) {
                try {
                    wm.removeView(v)
                } catch (_: Throwable) {
                }
                attached = false
            }
        }
    }

    private class RippleView(context: Context) : View(context) {
        private val density = context.resources.displayMetrics.density
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 4f * density
            color = Color.parseColor("#CC38BDF8")
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#4438BDF8")
        }
        private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 5f * density
            strokeCap = Paint.Cap.ROUND
            color = Color.parseColor("#AA38BDF8")
        }

        private var tapX = -1f
        private var tapY = -1f
        private var swipe: FloatArray? = null

        fun setTap(x: Float, y: Float) {
            tapX = x
            tapY = y
            swipe = null
            invalidate()
        }

        fun setSwipe(x1: Float, y1: Float, x2: Float, y2: Float) {
            tapX = -1f
            tapY = -1f
            swipe = floatArrayOf(x1, y1, x2, y2)
            invalidate()
        }

        fun clear() {
            tapX = -1f
            tapY = -1f
            swipe = null
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            if (tapX >= 0f && tapY >= 0f) {
                val r = 24f * density
                canvas.drawCircle(tapX, tapY, r, fillPaint)
                canvas.drawCircle(tapX, tapY, r, ringPaint)
                canvas.drawCircle(tapX, tapY, 5f * density, ringPaint)
            }
            swipe?.let { s ->
                canvas.drawLine(s[0], s[1], s[2], s[3], linePaint)
                canvas.drawCircle(s[2], s[3], 10f * density, fillPaint)
                canvas.drawCircle(s[2], s[3], 10f * density, ringPaint)
            }
        }
    }
}
