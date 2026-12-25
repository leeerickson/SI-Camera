package com.streamingidiot.sicamera

import android.content.Context
import android.graphics.LinearGradient
import android.graphics.Shader
import android.graphics.Typeface
import android.text.SpannableString
import android.text.Spanned
import android.text.TextPaint
import android.text.style.CharacterStyle
import android.text.style.UpdateAppearance
import androidx.core.content.res.ResourcesCompat

/** The SI house type: Bai Jamjuree SemiBold for the wordmark and caps labels, Inter for the rest. */
object SiType {
    private var t: Typeface? = null
    private var r: Typeface? = null
    private var s: Typeface? = null
    fun title(c: Context): Typeface = t ?: (ResourcesCompat.getFont(c, R.font.bai_jamjuree_semibold) ?: Typeface.DEFAULT_BOLD).also { t = it }
    fun body(c: Context): Typeface = r ?: (ResourcesCompat.getFont(c, R.font.inter_regular) ?: Typeface.DEFAULT).also { r = it }
    fun semi(c: Context): Typeface = s ?: (ResourcesCompat.getFont(c, R.font.inter_semibold) ?: Typeface.DEFAULT_BOLD).also { s = it }

    /** "SI" in white, the tool's name in the camera's pink-to-violet gradient. */
    fun wordmark(c: Context, name: String = "Camera"): CharSequence {
        val text = SpannableString("SI $name")
        text.setSpan(GradientSpan(c.getColor(R.color.accent1), c.getColor(R.color.accent2)), 3, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        return text
    }
}

/** Paints its text with a left-to-right gradient. */
class GradientSpan(private val from: Int, private val to: Int) : CharacterStyle(), UpdateAppearance {
    override fun updateDrawState(tp: TextPaint) {
        val w = tp.textSize * 4
        tp.shader = LinearGradient(0f, 0f, w, 0f, from, to, Shader.TileMode.CLAMP)
    }
}
