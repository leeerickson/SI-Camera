package com.streamingidiot.sicamera

import android.content.Context
import androidx.camera.core.DynamicRange
import androidx.camera.video.Quality

/** The user's choices. `null` means "the best this phone can do". */
data class Choice(
    val cameraId: String? = null,
    val quality: String? = null,      // Quality name: UHD, FHD, HD, SD
    val fps: Int? = null,
    val hdr: String? = null,          // HDR key, see HDR_MODES
    val stabilization: Boolean = true,
    val bitrate: String = "max",      // "max" (0.3 bits/pixel) or "high" (0.18)
) {
    fun save(ctx: Context) {
        ctx.getSharedPreferences("choice", Context.MODE_PRIVATE).edit().apply {
            putString("cameraId", cameraId); putString("quality", quality)
            putInt("fps", fps ?: 0); putString("hdr", hdr)
            putBoolean("stab", stabilization); putString("bitrate", bitrate)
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
    val bpp = if (level == "max") 0.30 else 0.18
    val bits = w.toDouble() * h * fps * bpp * (if (hdr) 1.0 else 1.15)
    return bits.coerceIn(16_000_000.0, 400_000_000.0).toInt()
}
