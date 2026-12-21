package com.streamingidiot.sicamera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/** Which exposure and focus aids are on. */
data class Assists(
    val zebra: Int = 0,            // 0 off, else the threshold in % (95 = clipping, 70 = skin)
    val falseColour: Boolean = false,
    val peaking: Boolean = false,
    val scope: Int = 0,            // 0 off, 1 histogram, 2 waveform
    val desqueeze: Float = 1f,     // anamorphic stretch for the preview
) {
    val needsPixels get() = zebra > 0 || falseColour || peaking || scope > 0
}

/**
 * Works out zebras, false colour, focus peaking and scope data from a small copy of the
 * preview. Values are the preview's 8-bit display levels (0-100 IRE-like), which is what
 * zebras and false colour normally read.
 */
class AssistFrame(val overlay: Bitmap?, val histogram: IntArray, val waveform: Array<IntArray>, val meanLinear: Float)

object AssistMath {
    // False colour bands by display level (%), ARRI-style.
    private fun falseColour(l: Int): Int = when {
        l < 3 -> 0xFF7A1FA2.toInt()      // crushed: purple
        l < 10 -> 0xFF1E5BFF.toInt()     // deep shadow: blue
        l < 38 -> grey(l)
        l < 44 -> 0xFF3BC46B.toInt()     // mid grey (18%): green
        l < 52 -> grey(l)
        l < 60 -> 0xFFFF7FC8.toInt()     // light skin: pink
        l < 95 -> grey(l)
        l < 99 -> 0xFFFFE23D.toInt()     // nearly clipping: yellow
        else -> 0xFFFF2A2A.toInt()       // clipped: red
    }
    private fun grey(l: Int): Int { val g = (l * 255 / 100).coerceIn(0, 255); return (0xFF shl 24) or (g shl 16) or (g shl 8) or g }

    /** [orient] is the phone's turn (0, 90, 180 or 270 degrees) so the waveform runs along the clip's width. */
    fun analyse(src: Bitmap, a: Assists, video: Rect, phase: Int, orient: Int = 90): AssistFrame {
        val w = src.width; val h = src.height
        val px = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)
        val lum = IntArray(w * h)
        for (i in px.indices) {
            val c = px[i]
            val r = (c shr 16) and 0xFF; val g = (c shr 8) and 0xFF; val b = c and 0xFF
            lum[i] = (r * 54 + g * 183 + b * 19) shr 8   // Rec.709 weights on display levels, 0-255
        }
        val hist = IntArray(64)
        val cols = 96; val rows = 48
        val wave = Array(cols) { IntArray(rows) }
        var sumLin = 0.0; var n = 0
        val vx0 = video.left.coerceIn(0, w - 1); val vx1 = video.right.coerceIn(vx0 + 1, w)
        val vy0 = video.top.coerceIn(0, h - 1); val vy1 = video.bottom.coerceIn(vy0 + 1, h)
        val cx = (vx0 + vx1) / 2f; val cy = (vy0 + vy1) / 2f
        val rx = (vx1 - vx0) / 2f; val ry = (vy1 - vy0) / 2f
        for (y in vy0 until vy1) for (x in vx0 until vx1) {
            val l = lum[y * w + x]
            hist[l shr 2]++
            // Waveform: left to right across the clip as it will play.
            val u = when (orient) {
                90 -> (y - vy0).toFloat() / (vy1 - vy0)
                270 -> 1f - (y - vy0).toFloat() / (vy1 - vy0)
                180 -> 1f - (x - vx0).toFloat() / (vx1 - vx0)
                else -> (x - vx0).toFloat() / (vx1 - vx0)
            }
            val col = (u * cols).toInt().coerceIn(0, cols - 1)
            wave[col][(l * (rows - 1) / 255)]++
            // Centre-weighted mean, in linear light, for automatic ISO.
            val dx = (x - cx) / rx; val dy = (y - cy) / ry
            val wgt = if (dx * dx + dy * dy < 0.36f) 3 else 1
            sumLin += (l / 255.0).pow(2.2) * wgt; n += wgt
        }
        var overlay: Bitmap? = null
        if (a.zebra > 0 || a.falseColour || a.peaking) {
            val out = IntArray(w * h)
            val zt = a.zebra * 255 / 100
            var gmax = 1
            val grad = if (a.peaking) IntArray(w * h).also { gr ->
                for (y in 1 until h - 1) for (x in 1 until w - 1) {
                    val i = y * w + x
                    val gx = lum[i + 1] - lum[i - 1]
                    val gy = lum[i + w] - lum[i - w]
                    val m = abs(gx) + abs(gy)
                    gr[i] = m; if (m > gmax) gmax = m
                }
            } else null
            val peakT = max(28, gmax * 45 / 100)
            for (i in out.indices) {
                val l = lum[i]
                var c = 0
                if (a.falseColour) c = falseColour(l * 100 / 255)
                else if (a.zebra > 0 && l >= zt) {
                    val x = i % w; val y = i / w
                    c = if (((x + y + phase) / 3) % 2 == 0) 0xCCFFFFFF.toInt() else 0x88000000.toInt()
                }
                if (grad != null && grad[i] >= peakT) c = 0xFFFF3B5C.toInt()
                out[i] = c
            }
            overlay = Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888)
        }
        return AssistFrame(overlay, hist, wave, if (n > 0) (sumLin / n).toFloat() else 0.18f)
    }
}

/** Draws the zebra, false colour and peaking layer over the preview. */
class AssistView @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {
    private var bmp: Bitmap? = null
    private var dest: RectF? = null
    private val paint = Paint().apply { isFilterBitmap = true }
    /** [into] is where the picture sits in this view; null means the whole view. */
    fun show(b: Bitmap?, into: RectF? = null) { bmp?.recycle(); bmp = b; dest = into; invalidate() }
    override fun onDraw(c: Canvas) {
        val b = bmp ?: return
        c.drawBitmap(b, null, dest ?: RectF(0f, 0f, width.toFloat(), height.toFloat()), paint)
    }
}

/** Small histogram or waveform in a glass box. */
class ScopeView @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {
    private val dp = resources.displayMetrics.density
    private val glass = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xB016152A.toInt() }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x40FFFFFF; strokeWidth = dp * 0.6f }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xD9FFFFFF.toInt() }
    private val clip = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFF3B5C.toInt() }
    private var hist: IntArray? = null
    private var wave: Array<IntArray>? = null
    var mode = 0; set(v) { field = v; visibility = if (v == 0) GONE else VISIBLE; invalidate() }

    fun show(f: AssistFrame) { hist = f.histogram; wave = f.waveform; invalidate() }

    override fun onDraw(c: Canvas) {
        val r = RectF(0f, 0f, width.toFloat(), height.toFloat())
        c.drawRoundRect(r, 8 * dp, 8 * dp, glass)
        val pad = 5 * dp
        val box = RectF(pad, pad, width - pad, height - pad)
        for (k in 1..3) { val y = box.bottom - box.height() * k / 4; c.drawLine(box.left, y, box.right, y, line) }
        if (mode == 1) {
            val h = hist ?: return
            val peak = max(1, h.sortedArray()[h.size - 3])   // ignore one or two spikes
            val bw = box.width() / h.size
            for (i in h.indices) {
                val v = min(1f, h[i].toFloat() / peak)
                c.drawRect(box.left + i * bw, box.bottom - v * box.height(), box.left + (i + 1) * bw, box.bottom, if (i >= h.size - 1) clip else fill)
            }
        } else if (mode == 2) {
            val wv = wave ?: return
            val cols = wv.size; val rows = wv[0].size
            var peak = 1
            for (col in wv) for (v in col) peak = max(peak, v)
            val cw = box.width() / cols; val rh = box.height() / rows
            for (x in 0 until cols) for (y in 0 until rows) {
                val v = wv[x][y]
                if (v == 0) continue
                val a = (60 + 195 * min(1f, (v.toFloat() / peak).pow(0.4f))).toInt()
                fill.alpha = a
                c.drawRect(box.left + x * cw, box.bottom - (y + 1) * rh, box.left + (x + 1) * cw, box.bottom - y * rh, if (y >= rows - 1) clip else fill)
            }
            fill.alpha = 0xD9
        }
    }
}
