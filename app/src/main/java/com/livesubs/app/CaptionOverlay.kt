package com.livesubs.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs

/** Floating, draggable caption box drawn over other apps. Must be used on the main thread. */
class CaptionOverlay(
    private val ctx: Context,
    private val prefs: Prefs,
    private val onClose: () -> Unit
) {
    private val wm = ctx.getSystemService(WindowManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private val density = ctx.resources.displayMetrics.density
    private fun dp(v: Int) = (v * density).toInt()

    private val lines = ArrayDeque<Pair<Long, String>>()
    private val maxLines = 2          // finished lines kept above the live line
    private var provisional: String? = null
    private var provisionalId = -1L
    private var provisionalAt = 0L
    private val lineLifetimeMs = 12_000L

    private val status = TextView(ctx).apply {
        setTextColor(Color.parseColor("#B0FFFFFF"))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        text = "Starting…"
    }
    private val close = TextView(ctx).apply {
        text = "  ✕  "
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        setOnClickListener { onClose() }
    }
    private val caption = TextView(ctx).apply {
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, prefs.textSizeSp.toFloat())
        typeface = Typeface.DEFAULT_BOLD
        setShadowLayer(4f, 0f, 1f, Color.BLACK)
        visibility = View.GONE
    }

    private val root = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(12), dp(6), dp(6), dp(10))
        background = GradientDrawable().apply {
            cornerRadius = dp(12).toFloat()
            setColor(Color.parseColor("#B3000000"))
        }
        val top = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(status, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(close)
        }
        addView(top)
        addView(caption)
    }

    private val params: WindowManager.LayoutParams

    init {
        val metrics = ctx.resources.displayMetrics
        params = WindowManager.LayoutParams(
            (metrics.widthPixels * 0.94).toInt(),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = if (prefs.overlayX >= 0) prefs.overlayX else (metrics.widthPixels * 0.03).toInt()
            y = if (prefs.overlayY >= 0) prefs.overlayY else (metrics.heightPixels * 0.62).toInt()
        }
        enableDrag()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun enableDrag() {
        var startX = 0; var startY = 0
        var touchX = 0f; var touchY = 0f
        var moved = false
        root.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x; startY = params.y
                    touchX = e.rawX; touchY = e.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - touchX
                    val dy = e.rawY - touchY
                    if (abs(dx) > 8 || abs(dy) > 8) moved = true
                    params.x = startX + dx.toInt()
                    params.y = startY + dy.toInt()
                    if (root.isAttachedToWindow) wm.updateViewLayout(root, params)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (moved) { prefs.overlayX = params.x; prefs.overlayY = params.y }
                    true
                }
                else -> false
            }
        }
    }

    private val expire = object : Runnable {
        override fun run() {
            val now = SystemClock.elapsedRealtime()
            var changed = false
            while (lines.isNotEmpty() && now - lines.first().first > lineLifetimeMs) {
                lines.removeFirst(); changed = true
            }
            if (provisional != null && now - provisionalAt > 6000) {
                provisional = null; changed = true   // stale live line (speech stopped mid-way)
            }
            if (changed) render()
            handler.postDelayed(this, 1000)
        }
    }

    fun show() {
        if (!root.isAttachedToWindow) wm.addView(root, params)
        handler.postDelayed(expire, 1000)
    }

    fun remove() {
        handler.removeCallbacks(expire)
        if (root.isAttachedToWindow) wm.removeView(root)
    }

    fun setStatus(s: String) { status.text = s }

    /** Live, still-changing translation of the sentence currently being spoken. */
    fun setProvisional(id: Long, text: String) {
        if (id < provisionalId) return
        provisionalId = id
        provisional = text
        provisionalAt = SystemClock.elapsedRealtime()
        render()
    }

    /** The sentence finished: replace the live line with the final translation. */
    fun commit(text: String) {
        provisional = null
        if (text.isNotEmpty() && (lines.isEmpty() || lines.last().second != text)) {
            lines.addLast(SystemClock.elapsedRealtime() to text)
            while (lines.size > maxLines) lines.removeFirst()
        }
        render()
    }

    private fun render() {
        val live = provisional
        if (lines.isEmpty() && live == null) {
            caption.visibility = View.GONE
            return
        }
        val sb = SpannableStringBuilder()
        for ((_, t) in lines) {
            if (sb.isNotEmpty()) sb.append('\n')
            sb.append(t)
        }
        if (live != null) {
            if (sb.isNotEmpty()) sb.append('\n')
            val st = sb.length
            sb.append(live)
            sb.setSpan(ForegroundColorSpan(Color.parseColor("#FFE9A8")), st, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(StyleSpan(Typeface.ITALIC), st, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        caption.visibility = View.VISIBLE
        caption.text = sb
    }
}
