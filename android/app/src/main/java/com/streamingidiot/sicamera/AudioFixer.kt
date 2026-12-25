@file:Suppress("UnsafeOptInUsageError")

package com.streamingidiot.sicamera

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * SI Audio Fixer, the same engine as the VST3/CLAP plugin (C++ from SI-VST-Plugins, built
 * with the NDK). One instance processes one stereo stream.
 */
class AudioFixer(sampleRate: Double) {
    private var h = nCreate(sampleRate)

    /** Every parameter back to its default, then the preset's values (by plugin symbol). */
    fun apply(p: FixerPreset) {
        for (i in 0 until nCount()) nSet(h, i, nDefault(i))
        for ((sym, v) in p.values) { val i = nIndex(sym); if (i >= 0) nSet(h, i, v) }
    }
    fun process(l: FloatArray, r: FloatArray, n: Int) = nProcess(h, l, r, n)
    fun reset() = nReset(h)
    fun release() { if (h != 0L) nRelease(h); h = 0L }

    companion object {
        init { System.loadLibrary("siafx") }
        @JvmStatic private external fun nCreate(fs: Double): Long
        @JvmStatic private external fun nRelease(h: Long)
        @JvmStatic private external fun nReset(h: Long)
        @JvmStatic private external fun nSet(h: Long, i: Int, v: Float)
        @JvmStatic private external fun nIndex(sym: String): Int
        @JvmStatic private external fun nDefault(i: Int): Float
        @JvmStatic private external fun nCount(): Int
        @JvmStatic private external fun nProcess(h: Long, l: FloatArray, r: FloatArray, n: Int)
    }
}

/** The plugin's own presets (Input and Volume are left alone, as in the plugin). */
data class FixerPreset(val name: String, val about: String, val values: Map<String, Float>) {
    val off get() = name == "Off"

    companion object {
        val OFF = FixerPreset("Off", "sound as recorded", emptyMap())
        val ALL = listOf(
            OFF,
            FixerPreset("Live Voice", "mic on air, -18 LUFS", mapOf("glue" to 60f, "width" to 70f, "clean" to 50f, "smooth" to 50f, "level" to 60f, "lvl_tgt" to 2f)),
            FixerPreset("Podcast Master", "clear voices, -16 LUFS", mapOf("glue" to 60f, "tone" to 5f, "width" to 90f, "clean" to 30f, "smooth" to 40f, "level" to 60f, "lvl_tgt" to 1f)),
            FixerPreset("Livestream Mix", "music + talk, -14 LUFS", mapOf("glue" to 55f, "width" to 125f, "sub_amt" to 20f, "air_amt" to 15f, "level" to 50f, "lvl_tgt" to 0f)),
            FixerPreset("YouTube Loud", "punchy and bright", mapOf("glue" to 75f, "sub_amt" to 25f, "air_amt" to 25f, "tone" to 10f, "width" to 115f, "level" to 70f, "lvl_tgt" to 0f, "ceiling" to -1f)),
            FixerPreset("Gentle Music Master", "light glue and air", mapOf("glue" to 45f, "width" to 110f, "air_amt" to 10f, "ceiling" to -1f)),
            FixerPreset("Bass Boost", "deeper, fuller lows", mapOf("sub_amt" to 45f, "glue" to 55f, "tone" to -15f)),
            FixerPreset("Bright and Airy", "sparkle on top", mapOf("air_amt" to 45f, "tone" to 25f, "width" to 120f)),
            FixerPreset("Broadcast -23", "EBU R128 TV level", mapOf("glue" to 55f, "level" to 70f, "lvl_tgt" to 3f, "ceiling" to -1f)),
            FixerPreset("Lo-fi Warm", "dark, narrow, squeezed", mapOf("tone" to -40f, "width" to 60f, "glue" to 65f)),
            FixerPreset("Plugin defaults", "the plugin as it opens", emptyMap()),
        )
        fun named(n: String?) = ALL.firstOrNull { it.name == n } ?: OFF
    }
}

/**
 * Runs the Audio Fixer inside Media3: in the Review player (so you hear it) and in export.
 * [preset] can change while playing; the next block picks it up. "Off" passes audio through.
 */
class FixerAudioProcessor(@Volatile var preset: FixerPreset) : BaseAudioProcessor() {
    private var fx: AudioFixer? = null
    private var applied: FixerPreset? = null
    private var l = FloatArray(0)
    private var r = FloatArray(0)

    override fun onConfigure(f: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if ((f.encoding != C.ENCODING_PCM_16BIT && f.encoding != C.ENCODING_PCM_FLOAT) || f.channelCount !in 1..2)
            throw AudioProcessor.UnhandledAudioFormatException(f)
        return f
    }

    override fun onFlush() {
        fx?.release()
        fx = AudioFixer(inputAudioFormat.sampleRate.toDouble())
        applied = null
    }

    override fun onReset() { fx?.release(); fx = null; applied = null }

    override fun queueInput(buf: ByteBuffer) {
        val fmt = inputAudioFormat
        val ch = fmt.channelCount
        val isFloat = fmt.encoding == C.ENCODING_PCM_FLOAT
        val bps = if (isFloat) 4 else 2
        val frames = buf.remaining() / (ch * bps)
        if (frames == 0) return
        buf.order(ByteOrder.nativeOrder())
        val p = preset
        val out = replaceOutputBuffer(frames * ch * bps)
        val engine = fx
        if (p.off || engine == null) {
            out.put(buf); out.flip(); return
        }
        if (applied !== p) { engine.apply(p); applied = p }
        if (l.size < frames) { l = FloatArray(frames); r = FloatArray(frames) }
        for (i in 0 until frames) {
            if (isFloat) { l[i] = buf.float; r[i] = if (ch == 2) buf.float else l[i] }
            else { l[i] = buf.short / 32768f; r[i] = if (ch == 2) buf.short / 32768f else l[i] }
        }
        engine.process(l, r, frames)
        for (i in 0 until frames) {
            if (isFloat) { out.putFloat(l[i]); if (ch == 2) out.putFloat(r[i]) }
            else {
                out.putShort((l[i] * 32767f).coerceIn(-32768f, 32767f).toInt().toShort())
                if (ch == 2) out.putShort((r[i] * 32767f).coerceIn(-32768f, 32767f).toInt().toShort())
            }
        }
        out.flip()
    }
}
