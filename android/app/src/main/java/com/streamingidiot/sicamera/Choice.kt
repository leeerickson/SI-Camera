package com.streamingidiot.sicamera

import android.content.Context
import androidx.camera.core.DynamicRange
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.TonemapCurve
import androidx.camera.video.Quality
import kotlin.math.ln

/** The user's choices. `null` means "the best this phone can do". */
data class Choice(
    val cameraId: String? = null,
    val quality: String? = null,      // Quality name: UHD, FHD, HD, SD
    val fps: Int? = null,
    val hdr: String? = null,          // HDR key, see HDR_MODES
    val stabilization: Boolean = true,
    val bitrate: String = "max",      // "extreme" (0.5 bits/pixel), "max" (0.3) or "high" (0.18)
    val profile: String = "standard", // see Profile
) {
    fun save(ctx: Context) {
        ctx.getSharedPreferences("choice", Context.MODE_PRIVATE).edit().apply {
            putString("cameraId", cameraId); putString("quality", quality)
            putInt("fps", fps ?: 0); putString("hdr", hdr)
            putBoolean("stab", stabilization); putString("bitrate", bitrate)
            putString("profile", profile)
        }.apply()
    }

    companion object {
        fun load(ctx: Context): Choice {
            val p = ctx.getSharedPreferences("choice", Context.MODE_PRIVATE)
            return Choice(
                cameraId = p.getString("cameraId", null),
                quality = p.getString("quality", null),
                fps = p.getInt("fps", 0).takeIf { it > 0 },
                hdr = p.getString("hdr", null),
                stabilization = p.getBoolean("stab", true),
                bitrate = p.getString("bitrate", "max") ?: "max",
                profile = p.getString("profile", "standard") ?: "standard",
            )
        }
    }
}

/** HDR modes in order of preference for "Best": HLG plays everywhere and matches the iPhone. */
data class HdrMode(val key: String, val range: DynamicRange, val label: String, val short: String)

val HDR_MODES = listOf(
    HdrMode("hlg", DynamicRange.HLG_10_BIT, "HDR HLG (10-bit)", "HDR HLG"),
    HdrMode("hdr10plus", DynamicRange.HDR10_PLUS_10_BIT, "HDR10+ (10-bit)", "HDR10+"),
    HdrMode("hdr10", DynamicRange.HDR10_10_BIT, "HDR10 (10-bit)", "HDR10"),
    HdrMode("dv10", DynamicRange.DOLBY_VISION_10_BIT, "Dolby Vision (10-bit)", "DOLBY VISION"),
    HdrMode("sdr", DynamicRange.SDR, "SDR (8-bit)", "SDR"),
)

/** Qualities CameraX records, best first, with the frame size they normally mean. */
data class QualityInfo(val quality: Quality, val name: String, val label: String, val w: Int, val h: Int)

val QUALITIES = listOf(
    QualityInfo(Quality.UHD, "UHD", "4K (3840×2160)", 3840, 2160),
    QualityInfo(Quality.FHD, "FHD", "1080p (1920×1080)", 1920, 1080),
    QualityInfo(Quality.HD, "HD", "720p (1280×720)", 1280, 720),
    QualityInfo(Quality.SD, "SD", "480p", 720, 480),
)

/** 8K, recorded by HiResRecorder (CameraX has no 8K quality); `quality` is unused for it. */
val Q8K = QualityInfo(Quality.UHD, "8K", "8K (7680×4320)", 7680, 4320)

/** Bits per pixel per frame asked of the encoder; phones default to roughly 0.1. */
fun targetBitrate(w: Int, h: Int, fps: Int, hdr: Boolean, level: String): Int {
    val bpp = when (level) { "extreme" -> 0.50; "max" -> 0.30; else -> 0.18 }
    val bits = w.toDouble() * h * fps * bpp * (if (hdr) 1.0 else 1.15)
    return bits.coerceIn(16_000_000.0, 400_000_000.0).toInt()
}

/** Bitrate levels for Settings. */
val BITRATES = listOf(
    "extreme" to "Extreme (largest files)",
    "max" to "Maximum",
    "high" to "High (smaller files)",
)

/**
 * Picture profiles. Phones don't give apps a true Log, so Flat is built from what Camera2
 * offers: sharpening off, light noise reduction and, in SDR, a log-style tone curve. HLG HDR
 * is already a log-style curve at the top, so in HDR Flat keeps HLG and only drops sharpening.
 */
enum class Profile(val key: String, val label: String, val short: String) {
    STANDARD("standard", "Standard (phone processing)", "STD"),
    NATURAL("natural", "Natural detail (no sharpening)", "NATURAL"),
    FLAT("flat", "Flat, log-style (for grading)", "FLAT");

    companion object { fun of(key: String) = entries.firstOrNull { it.key == key } ?: STANDARD }
}

/** Something a capture request option can be written to (CameraX options or a Camera2 builder). */
interface ReqSetter { fun <T : Any> set(key: CaptureRequest.Key<T>, value: T) }

/** Writes the profile's options. [sdr] says whether the tone curve may be replaced. */
fun applyProfile(p: Profile, chars: (CameraCharacteristics.Key<IntArray>) -> IntArray?, sdr: Boolean, out: ReqSetter, still: Boolean = false) {
    if (p == Profile.STANDARD) return
    val edges = chars(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES) ?: intArrayOf()
    if (CaptureRequest.EDGE_MODE_OFF in edges) out.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
    val nr = chars(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES) ?: intArrayOf()
    // Photos get the camera's best noise reduction; video keeps the light, real-time kind.
    if (still && CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY in nr) out.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY)
    else if (CaptureRequest.NOISE_REDUCTION_MODE_FAST in nr) out.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_FAST)
    if (p == Profile.FLAT && sdr) {
        val tm = chars(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES) ?: intArrayOf()
        if (CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE in tm) {
            out.set(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE)
            out.set(CaptureRequest.TONEMAP_CURVE, FLAT_CURVE)
        }
    }
}

/** y = 0.04 + 0.96 * log2(1 + 40x) / log2(41): lifted blacks, long highlight roll-off. */
private val FLAT_CURVE: TonemapCurve by lazy {
    val n = 32
    val pts = FloatArray(n * 2)
    for (i in 0 until n) {
        val x = i / (n - 1f)
        pts[i * 2] = x
        pts[i * 2 + 1] = (0.04 + 0.96 * ln(1.0 + 40 * x) / ln(41.0)).toFloat()
    }
    TonemapCurve(pts, pts.copyOf(), pts.copyOf())
}

/** Clip file names: the title asked for at launch, then the date and time, with no colons
 *  (e.g. "Recital 2026-12-21 14-30-05"), so they sort and copy cleanly everywhere. */
object ClipName {
    fun title(ctx: Context): String = ctx.getSharedPreferences("controls", Context.MODE_PRIVATE).getString("title", "") ?: ""
    fun setTitle(ctx: Context, t: String) = ctx.getSharedPreferences("controls", Context.MODE_PRIVATE).edit().putString("title", clean(t)).apply()
    fun clean(s: String) = s.replace(Regex("[\\\\/:*?\"<>|]"), " ").replace(Regex("\\s+"), " ").trim().take(60)
    fun make(ctx: Context, suffix: String = ""): String {
        val stamp = java.text.SimpleDateFormat("yyyy-MM-dd HH-mm-ss", java.util.Locale.US).format(java.util.Date())
        return listOf(clean(title(ctx)).ifEmpty { "SI Camera" }, stamp, suffix).filter { it.isNotEmpty() }.joinToString(" ")
    }
}
