package com.streamingidiot.sicamera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/** Thin always-on slider (vertical or horizontal). Drag anywhere along it; double-tap resets. */
class SISlider @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {
    var vertical = true
    var value = 0.5f; set(v) { field = v.coerceIn(0f, 1f); invalidate() }
    var label = ""; set(v) { field = v; invalidate() }
    var onChange: ((Float) -> Unit)? = null
    var onReset: (() -> Unit)? = null

    private val dp = resources.displayMetrics.density
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x8C16152A.toInt() }
    private val trackStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xB34A4672.toInt(); style = Paint.Style.STROKE; strokeWidth = dp }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val thumb = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt(); setShadowLayer(3 * dp, 0f, dp, 0x66000000) }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt(); textSize = 11 * dp; typeface = android.graphics.Typeface.MONOSPACE; textAlign = Paint.Align.CENTER }
    private val pill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xC016152A.toInt() }
    private val taps = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDoubleTap(e: MotionEvent): Boolean { onReset?.invoke(); return true }
    })

    init { setLayerType(LAYER_TYPE_SOFTWARE, null) }

    override fun onDraw(c: Canvas) {
        val r = 10 * dp
        val w = 6 * dp
        if (vertical) {
            val x = width / 2f
            val top = 26 * dp; val bot = height - r
            val y = bot - value * (bot - top)
            c.drawRoundRect(RectF(x - w / 2, top, x + w / 2, bot), w, w, track)
            c.drawRoundRect(RectF(x - w / 2, top, x + w / 2, bot), w, w, trackStroke)
            fill.shader = LinearGradient(0f, bot, 0f, top, 0xFFF6A58A.toInt(), 0xFFF4C66E.toInt(), Shader.TileMode.CLAMP)
            c.drawRoundRect(RectF(x - w / 2, y, x + w / 2, bot), w, w, fill)
            c.drawCircle(x, y, r, thumb)
            drawLabel(c, x, 10 * dp)
        } else {
            val y = height - r - 2 * dp
            val left = r; val right = width - r
            val x = left + value * (right - left)
            c.drawRoundRect(RectF(left, y - w / 2, right, y + w / 2), w, w, track)
            c.drawRoundRect(RectF(left, y - w / 2, right, y + w / 2), w, w, trackStroke)
            fill.shader = LinearGradient(left, 0f, right, 0f, 0xFFF6A58A.toInt(), 0xFFF4C66E.toInt(), Shader.TileMode.CLAMP)
            c.drawRoundRect(RectF(left, y - w / 2, x, y + w / 2), w, w, fill)
            c.drawCircle(x, y, r, thumb)
            drawLabel(c, width / 2f, 9 * dp)
        }
    }

    private fun drawLabel(c: Canvas, cx: Float, cy: Float) {
        if (label.isEmpty()) return
        val tw = text.measureText(label) + 12 * dp
        c.drawRoundRect(RectF(cx - tw / 2, cy - 9 * dp, cx + tw / 2, cy + 9 * dp), 9 * dp, 9 * dp, pill)
        c.drawText(label, cx, cy + 4 * dp, text)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (!isEnabled) return false
        taps.onTouchEvent(e)
        if (e.action == MotionEvent.ACTION_DOWN || e.action == MotionEvent.ACTION_MOVE) {
            parent?.requestDisallowInterceptTouchEvent(true)
            val r = 10 * dp
            value = if (vertical) {
                val top = 26 * dp; val bot = height - r
                (bot - e.y) / (bot - top)
            } else (e.x - r) / (width - 2 * r)
            onChange?.invoke(value)
        }
        return true
    }
}

/** Framing guides drawn over the video area: centre, thirds, safe areas and a level. */
class OverlayView @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {
    var center = true; var thirds = true; var safe = false; var level = true
    var roll = 0.0; set(v) { field = v; if (level) invalidate() }
    /** Video size in landscape terms; the phone UI is portrait, so it is shown rotated. */
    var videoW = 16; var videoH = 9

    private val dp = resources.displayMetrics.density
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x52FFFFFF; strokeWidth = 0.75f * dp; style = Paint.Style.STROKE }
    private val dash = Paint(line).apply { color = 0x47FFFFFF; pathEffect = DashPathEffect(floatArrayOf(4 * dp, 4 * dp), 0f) }
    private val mark = Paint(line).apply { color = 0x8CFFFFFF.toInt(); strokeWidth = dp }
    private val lvl = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = 1.5f * dp; strokeCap = Paint.Cap.ROUND; style = Paint.Style.STROKE }

    fun videoRect(): RectF {
        // The sensor frame is landscape: shown upright, it's tall on a portrait screen.
        val portrait = height > width
        val vw = (if (portrait) videoH else videoW).toFloat(); val vh = (if (portrait) videoW else videoH).toFloat()
        val s = min(width / vw, height / vh)
        val w = vw * s; val h = vh * s
        return RectF((width - w) / 2, (height - h) / 2, (width + w) / 2, (height + h) / 2)
    }

    override fun onDraw(c: Canvas) {
        val r = videoRect()
        if (thirds) for (i in 1..2) {
            val x = r.left + r.width() * i / 3; val y = r.top + r.height() * i / 3
            c.drawLine(x, r.top, x, r.bottom, line); c.drawLine(r.left, y, r.right, y, line)
        }
        if (safe) {
            for ((k, p) in listOf(0.93f to line, 0.90f to dash)) {
                val w = r.width() * k; val h = r.height() * k
                c.drawRect(r.centerX() - w / 2, r.centerY() - h / 2, r.centerX() + w / 2, r.centerY() + h / 2, p)
            }
        }
        if (center) {
            val s = 9 * dp
            c.drawLine(r.centerX() - s, r.centerY(), r.centerX() + s, r.centerY(), mark)
            c.drawLine(r.centerX(), r.centerY() - s, r.centerX(), r.centerY() + s, mark)
        }
        if (level) {
            val isLevel = abs(roll) < 0.6
            lvl.color = if (isLevel) 0xD95EE08A.toInt() else 0x99F4C66E.toInt()
            val len = min(r.width(), r.height()) * 0.22f
            val a = Math.toRadians(-roll)
            val dx = (cos(a) * len).toFloat(); val dy = (sin(a) * len).toFloat()
            c.drawLine(r.centerX() - dx, r.centerY() - dy, r.centerX() - dx / 4, r.centerY() - dy / 4, lvl)
            c.drawLine(r.centerX() + dx / 4, r.centerY() + dy / 4, r.centerX() + dx, r.centerY() + dy, lvl)
        }
    }
}


/**
 * Small horizontal VU meter: -48 to 0 dBFS in segments (green, then amber from -18, red from
 * -6), meter-style ballistics (fast rise, 24 dB/s fall), a peak tick held for 1.5 s, and the
 * held peak as a number. Clipping (0 dBFS) lights the number red.
 */
class VuMeter @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {
    private val dp = resources.displayMetrics.density
    var caption = "AUD"; set(v) { field = v; invalidate() }
    private var level = -100f
    private var peak = -100f
    private var peakAt = 0L
    private var lastFrame = 0L
    private var target = -100f
    private val seg = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 9.5f * dp; typeface = android.graphics.Typeface.create(android.graphics.Typeface.MONOSPACE, android.graphics.Typeface.BOLD)
        textAlign = Paint.Align.RIGHT
    }
    private val cap = Paint(text).apply { textAlign = Paint.Align.LEFT; color = 0xFFA9A5C4.toInt() }

    /** Feed the latest block's peak level in dBFS (any thread). */
    fun push(dbfs: Float) {
        target = dbfs
        postInvalidateOnAnimation()
    }

    fun reset() { target = -100f; level = -100f; peak = -100f; postInvalidate() }

    override fun onDraw(c: Canvas) {
        val now = System.currentTimeMillis()
        val dt = if (lastFrame == 0L) 0f else (now - lastFrame) / 1000f
        lastFrame = now
        level = if (target > level) target else maxOf(target, level - 24f * dt)
        if (level >= peak || now - peakAt > 1500) { peak = level; peakAt = now }

        val capW = 24 * dp; val numW = 30 * dp
        c.drawText(caption, 0f, height / 2f + 3.5f * dp, cap)
        val left = capW; val right = width - numW
        val n = 32; val gap = 1.5f * dp
        val w = (right - left - gap * (n - 1)) / n
        val barH = 6 * dp; val top = (height - barH) / 2
        fun pos(db: Float) = ((db + 48f) / 48f).coerceIn(0f, 1f)
        val lit = pos(level) * n
        val pk = (pos(peak) * n).toInt().coerceAtMost(n - 1)
        for (i in 0 until n) {
            val db = -48f + 48f * (i + 0.5f) / n
            val on = i < lit
            val col = when { db >= -6f -> 0xFFFF4D6A.toInt(); db >= -18f -> 0xFFF4C66E.toInt(); else -> 0xFF5CF2A6.toInt() }
            seg.color = if (on || (i == pk && peak > -48f)) col else 0x33FFFFFF
            val x = left + i * (w + gap)
            c.drawRoundRect(RectF(x, top, x + w, top + barH), dp, dp, seg)
        }
        text.color = when { peak >= -0.5f -> 0xFFFF4D6A.toInt(); peak >= -6f -> 0xFFF4C66E.toInt(); else -> 0xFFFFFFFF.toInt() }
        c.drawText(if (peak <= -48f) "-∞" else String.format(java.util.Locale.US, "%.0f", peak), width.toFloat(), height / 2f + 3.5f * dp, text)
        if (level > -100f || peak > -100f) postInvalidateOnAnimation()
    }
}
