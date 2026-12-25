package com.streamingidiot.sicamera

import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.camera.video.ExperimentalHighSpeedVideo
import androidx.camera.video.Recorder
import com.google.android.material.bottomsheet.BottomSheetDialog
import java.util.Locale

/** The quality sheet: every row opens a list; "Best" leaves the choice to the app. */
class SettingsSheet(private val act: MainActivity) {
    private val dialog = BottomSheetDialog(act)
    private val dp = act.resources.displayMetrics.density
    private val list = LinearLayout(act).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(px(18), px(16), px(18), px(28))
        setBackgroundColor(act.getColor(R.color.ground))
    }

    fun show() {
        dialog.setContentView(ScrollView(act).apply { addView(list) })
        build()
        dialog.show()
    }

    private fun px(v: Int) = (v * dp).toInt()

    @OptIn(ExperimentalHighSpeedVideo::class)
    private fun build() {
        list.removeAllViews()
        val cam = act.currentCam() ?: return
        val a = act.active
        val c = act.choice

        // House header: wordmark, then BY STREAMING IDIOT, then the section.
        list.addView(TextView(act).apply {
            text = SiType.wordmark(act)
            setTextColor(act.getColor(R.color.label)); textSize = 24f; typeface = SiType.title(act)
        })
        list.addView(TextView(act).apply {
            text = "BY STREAMING IDIOT"
            setTextColor(act.getColor(R.color.value)); textSize = 10f; typeface = SiType.title(act); letterSpacing = 0.18f
        })
        list.addView(TextView(act).apply {
            text = "QUALITY"
            setTextColor(act.getColor(R.color.label)); textSize = 15f; typeface = SiType.title(act)
            letterSpacing = 0.1f
            setPadding(0, px(14), 0, 0)
        })
        list.addView(TextView(act).apply {
            text = "BEST THIS PHONE CAN DO"
            gravity = Gravity.CENTER
            setTextColor(act.getColor(R.color.navy_text)); textSize = 15f; typeface = SiType.semi(act)
            setBackgroundResource(R.drawable.pill_on)
            setPadding(0, px(12), 0, px(12))
            setOnClickListener { act.applyChoice(Choice(cameraId = c.cameraId)); build() }
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(14); bottomMargin = px(10) })

        if (a?.photo != null) {
            info("Now", "Photo ${a.width}×${a.height} · ${a.photo}")
            info("Lens", "${cam.badge} (${Math.round(cam.equivMm)} mm equivalent)")
        } else if (a != null) {
            info("Now", "${a.width}×${a.height} · ${a.fps} fps · ${a.hdr.label}")
            info("Lens", "${cam.badge} (${Math.round(cam.equivMm)} mm equivalent)")
            info("Bitrate", "${a.bitrate / 1_000_000} Mb/s, about ${String.format(Locale.US, "%.0f", a.megabytesPerMinute * 60 / 1000)} GB per hour")
            info("Stabilization", if (a.stabilized) "On" else "Off")
        }

        section("PICTURE")
        val hdrs = act.hdrOptions(cam)
        val qualities = (if (HiResRecorder.supports8K(act, cam.id)) listOf(Q8K) else emptyList()) + act.allQualities(cam)
        pick("Resolution", c.quality?.let { q -> (listOf(Q8K) + QUALITIES).firstOrNull { it.name == q }?.label } ?: "Best",
            listOf("Best") + qualities.map { it.label }) { i ->
            act.applyChoice(c.copy(quality = if (i == 0) null else qualities[i - 1].name))
        }
        val rates = act.fpsOptions(cam)
        pick("Frame rate", c.fps?.let { "$it fps" } ?: "Best (up to 60)", listOf("Best (up to 60)") + rates.map { "$it fps" }) { i ->
            act.applyChoice(c.copy(fps = if (i == 0) null else rates[i - 1]))
        }
        pick("Colour", c.hdr?.let { k -> HDR_MODES.firstOrNull { it.key == k }?.label } ?: "Best", listOf("Best") + hdrs.map { it.label }) { i ->
            act.applyChoice(c.copy(hdr = if (i == 0) null else hdrs[i - 1].key))
        }
        pick("Bitrate", BITRATES.firstOrNull { it.first == c.bitrate }?.second ?: "Maximum", BITRATES.map { it.second }) { i ->
            act.applyChoice(c.copy(bitrate = BITRATES[i].first))
        }
        val profiles = Profile.entries
        pick("Picture profile", Profile.of(c.profile).label, profiles.map { it.label }) { i ->
            act.applyChoice(c.copy(profile = profiles[i].key))
            if (profiles[i] == Profile.FLAT) act.toast("Flat: sharpening off and, in SDR, a log-style curve. In HDR, HLG already holds the highlights like a log curve, so it stays on.", long = true)
        }
        pick("Exposure during a take", if (act.lockExposureOnRecord) "Locked when you press record" else "Follows the scene",
            listOf("Follows the scene", "Locked when you press record (auto exposure)")) { i -> act.setLockExposureOnRecord(i == 1) }
        pick("Stabilization", if (c.stabilization) "On" else "Off (full sensor width)", listOf("On", "Off (full sensor width)")) { i ->
            act.applyChoice(c.copy(stabilization = i == 0))
        }

        section("PHOTOS")
        val formats = act.photoFormats(cam)
        pick("Photo format", if (act.photoFormat == "best") "Best (${formats.first().second})" else formats.firstOrNull { it.first == act.photoFormat }?.second ?: "Best",
            listOf("Best (${formats.first().second})") + formats.map { it.second }) { i ->
            act.setPhotoFormat(if (i == 0) "best" else formats[i - 1].first)
        }
        if (a?.photo != null) info("Photo size", "${a.width}×${a.height} (${a.megapixels} MP), the largest this lens gives apps")
        info("Lens reports", act.photoSizesReport(cam))
        pick("Matte border", Matte.LABELS[Matte.level(act)], Matte.LABELS.mapIndexed { i, l ->
            l + when (i) { 1 -> " (very soft, about 1 stop at the edge)"; 2 -> " (about 1.7 stops at the edge)"; else -> "" } }) { i ->
            act.setMatte(i)
        }

        section("CLIPS")
        row("Clip title", ClipName.title(act).ifEmpty { "None (SI Camera)" }) { act.askTitle { build() } }

        section("WHAT THIS LENS CAN DO")
        val caps = act.capabilities(cam)
        val lines = mutableListOf<String>()
        val bestQ = hdrs.flatMap { act.qualityOptions(cam, it) }.minByOrNull { QUALITIES.indexOf(it) }
        bestQ?.let { lines += "Largest recording: ${if (HiResRecorder.supports8K(act, cam.id)) Q8K.label else it.label}" }
        lines += "Colour: " + hdrs.joinToString(", ") { it.short }
        act.fpsOptions(cam).maxOrNull()?.let { lines += "Fastest normal frame rate: $it fps" }
        Recorder.getHighSpeedVideoCapabilities(cam.info)?.let { lines += "Slow motion supported (high-speed recording)" }
        if (caps.isStabilizationSupported) lines += "Video stabilization"
        // What the phone reports, per colour mode, to help track down a missing resolution.
        lines += "Reported: " + hdrs.joinToString("; ") { h -> "${h.short} " + act.qualityOptions(cam, h).joinToString("/") { q -> q.name } }
        act.bindLog.take(4).forEach { lines += "Couldn't start $it" }
        lines.forEach { l ->
            list.addView(TextView(act).apply {
                text = l; setTextColor(act.getColor(R.color.text)); textSize = 14f
                setPadding(0, px(4), 0, px(4))
            })
        }
        list.addView(TextView(act).apply {
            text = "Videos go to Movies › SI Camera, photos to Pictures › SI Camera. Swipe sideways on the picture (or tap VIDEO / PHOTO) to switch. Best picks the most pixels, then HDR, then the highest frame rate up to 60 that the camera accepts together, at about three times the phone's usual bitrate.\n\nSI Camera by Streaming Idiot"
            setTextColor(act.getColor(R.color.value)); textSize = 12f
            setPadding(0, px(16), 0, 0)
        })
    }

    private fun section(title: String) {
        list.addView(TextView(act).apply {
            text = title
            setTextColor(act.getColor(R.color.cyan)); textSize = 12f; typeface = SiType.title(act)
            letterSpacing = 0.12f
            setPadding(0, px(18), 0, px(6))
        })
    }

    private fun row(label: String, value: String, onClick: (() -> Unit)?): View {
        val r = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, px(10), 0, px(10))
            onClick?.let { f -> setOnClickListener { f() } }
        }
        r.addView(TextView(act).apply { text = label; setTextColor(act.getColor(R.color.label)); textSize = 15f; typeface = SiType.body(act) },
            LinearLayout.LayoutParams(0, -2, 1f))
        r.addView(TextView(act).apply {
            text = value + if (onClick != null) "  ›" else ""
            setTextColor(act.getColor(R.color.value)); textSize = 15f; gravity = Gravity.END; typeface = SiType.body(act)
        }, LinearLayout.LayoutParams(0, -2, 1.4f))
        list.addView(r)
        return r
    }

    private fun info(label: String, value: String) = row(label, value, null)

    private fun pick(label: String, value: String, options: List<String>, onPick: (Int) -> Unit) {
        row(label, value) {
            AlertDialog.Builder(act)
                .setTitle(label)
                .setItems(options.toTypedArray()) { d, i -> d.dismiss(); onPick(i); build() }
                .show()
        }
    }
}
