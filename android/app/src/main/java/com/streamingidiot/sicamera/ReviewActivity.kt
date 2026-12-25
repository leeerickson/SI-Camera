@file:Suppress("UnsafeOptInUsageError")

package com.streamingidiot.sicamera

import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.text.SpannableStringBuilder
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import androidx.media3.ui.PlayerView
import com.google.android.material.slider.RangeSlider
import java.io.File
import java.util.Locale
import kotlin.concurrent.thread

/** Plays a clip, trims it losslessly, or exports it with one of the looks baked in (HDR kept). */
class ReviewActivity : AppCompatActivity() {
    private lateinit var uri: Uri
    private lateinit var player: ExoPlayer
    private lateinit var range: RangeSlider
    private lateinit var status: TextView
    private lateinit var lookRow: LinearLayout
    private var look = Look.NATURAL
    private var sky = false
    private var skyFrame = SkyFrame.UPRIGHT
    private var durationMs = 0L
    private val ui = Handler(Looper.getMainLooper())
    private var busy = false
    private lateinit var soundRow: LinearLayout
    private val prefs by lazy { getSharedPreferences("controls", MODE_PRIVATE) }
    private var fixer = FixerPreset.OFF
    /** The Audio Fixer in the player, so a preset can be heard before exporting. */
    private val previewFixer = FixerAudioProcessor(FixerPreset.OFF)
    private val dp by lazy { resources.displayMetrics.density }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        uri = intent.data ?: run { finish(); return }
        look = runCatching { Look.valueOf(intent.getStringExtra("look") ?: "NATURAL") }.getOrDefault(Look.NATURAL)
        sky = intent.getBooleanExtra("sky", false)
        // The clip's stored shape and rotation tell the sky filter where the top is.
        runCatching {
            android.media.MediaMetadataRetriever().apply {
                setDataSource(this@ReviewActivity, uri)
                val w = extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                val h = extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                val r = extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                skyFrame = SkyFrame(rawRotation = r, turnedRotation = 0, rawLandscape = w > h)
                release()
            }
        }
        fixer = FixerPreset.named(prefs.getString("fixer", null))
        previewFixer.preset = fixer
        val renderers = object : DefaultRenderersFactory(this) {
            override fun buildAudioSink(context: android.content.Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean): AudioSink =
                DefaultAudioSink.Builder(context).setAudioProcessors(arrayOf(previewFixer)).build()
        }
        player = ExoPlayer.Builder(this, renderers).build()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(getColor(R.color.ground))
            setPadding(px(16), px(16), px(16), px(20))
        }
        root.addView(TextView(this).apply {
            text = SpannableStringBuilder(SiType.wordmark(this@ReviewActivity)).append("   REVIEW"); textSize = 18f; typeface = SiType.title(this@ReviewActivity)
            setTextColor(getColor(R.color.label))
        })
        val pv = PlayerView(this).apply { this.player = this@ReviewActivity.player; setBackgroundColor(0xFF000000.toInt()) }
        root.addView(pv, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = px(10) })

        range = RangeSlider(this).apply {
            valueFrom = 0f; valueTo = 1f; values = listOf(0f, 1f)
            trackActiveTintList = android.content.res.ColorStateList.valueOf(getColor(R.color.gold))
            thumbTintList = android.content.res.ColorStateList.valueOf(0xFFFFFFFF.toInt())
            setLabelFormatter { v -> fmt(v.toLong()) }
            addOnChangeListener { s, v, fromUser ->
                if (fromUser) player.seekTo(v.toLong())
                status.text = "Trim ${fmt(s.values[0].toLong())} to ${fmt(s.values[1].toLong())} (${fmt((s.values[1] - s.values[0]).toLong())})"
            }
        }
        status = TextView(this).apply { setTextColor(getColor(R.color.value)); textSize = 13f; gravity = Gravity.CENTER }
        root.addView(range)
        root.addView(status)

        root.addView(TextView(this).apply {
            text = "LOOK"; setTextColor(getColor(R.color.cyan)); textSize = 12f; typeface = SiType.title(this@ReviewActivity)
            letterSpacing = 0.12f; setPadding(0, px(12), 0, px(6))
        })
        lookRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        root.addView(HorizontalScrollView(this).apply { addView(lookRow); isHorizontalScrollBarEnabled = false })
        drawLooks()

        root.addView(TextView(this).apply {
            text = "SOUND · SI AUDIO FIXER"; setTextColor(getColor(R.color.cyan)); textSize = 12f; typeface = SiType.title(this@ReviewActivity)
            letterSpacing = 0.12f; setPadding(0, px(12), 0, px(6))
        })
        soundRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        root.addView(HorizontalScrollView(this).apply { addView(soundRow); isHorizontalScrollBarEnabled = false })
        drawSound()

        root.addView(button("SAVE TRIM (NO QUALITY LOSS)", primary = true) { saveTrim() },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(16) })
        root.addView(button("EXPORT LOOK + SOUND (10-BIT HDR HEVC)", primary = false) { exportLook() },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(10) })
        root.addView(TextView(this).apply {
            text = "Trims copy the original frames, starting at the keyframe at or before the trim point. A look needs a new encode, made at a high bitrate and kept in HDR. The sound preset plays live here and goes into the export; the original clip is never changed."
            setTextColor(getColor(R.color.value)); textSize = 11f; gravity = Gravity.CENTER; setPadding(0, px(8), 0, 0)
        })
        setContentView(root)
        goImmersive()
        val pl = root.paddingLeft; val pt = root.paddingTop; val pr = root.paddingRight; val pb = root.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val cut = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
            val gest = insets.getInsets(WindowInsetsCompat.Type.mandatorySystemGestures())
            v.setPadding(pl + cut.left, pt + cut.top, pr + cut.right, pb + maxOf(cut.bottom, gest.bottom / 2))
            insets
        }

        applyPreviewLook()
        player.setMediaItem(MediaItem.fromUri(uri))
        player.repeatMode = Player.REPEAT_MODE_ONE
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY && durationMs == 0L) {
                    durationMs = player.duration.coerceAtLeast(1)
                    range.valueTo = durationMs.toFloat()
                    range.values = listOf(0f, durationMs.toFloat())
                }
            }
        })
        player.prepare()
        player.play()
        ui.post(object : Runnable {
            override fun run() {
                if (durationMs > 0 && player.currentPosition > range.values[1]) player.seekTo(range.values[0].toLong())
                ui.postDelayed(this, 100)
            }
        })
    }

    private fun goImmersive() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) goImmersive()
    }

    override fun onDestroy() {
        super.onDestroy()
        ui.removeCallbacksAndMessages(null)
        player.release()
    }

    private fun px(v: Int) = (v * dp).toInt()

    private fun fmt(ms: Long) = String.format(Locale.US, "%d:%02d.%d", ms / 60000, (ms / 1000) % 60, (ms / 100) % 10)

    private fun button(label: String, primary: Boolean, onClick: () -> Unit) = TextView(this).apply {
        text = label; gravity = Gravity.CENTER; textSize = 15f; typeface = SiType.semi(this@ReviewActivity)
        setTextColor(getColor(if (primary) R.color.navy_text else R.color.label))
        setBackgroundResource(if (primary) R.drawable.pill_on else R.drawable.pill_off)
        setPadding(0, px(13), 0, px(13))
        setOnClickListener { if (!busy) onClick() }
    }

    private fun drawLooks() {
        lookRow.removeAllViews()
        for (l in Look.entries) {
            val on = l == look
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundResource(if (on) R.drawable.card_on else R.drawable.card_off)
                setPadding(px(10), px(8), px(10), px(8))
                setOnClickListener { look = l; applyPreviewLook(); drawLooks() }
            }
            card.addView(TextView(this).apply {
                text = l.label; textSize = 14f; typeface = SiType.semi(this@ReviewActivity)
                setTextColor(getColor(if (on) R.color.navy_text else R.color.label))
            })
            card.addView(TextView(this).apply {
                text = l.blurb; textSize = 11f; maxLines = 2
                setTextColor(if (on) 0xCC14183C.toInt() else getColor(R.color.value))
            })
            lookRow.addView(card, LinearLayout.LayoutParams(px(160), px(70)).apply { marginEnd = px(8) })
        }
        // Sky filter: works with any look.
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(if (sky) R.drawable.card_on else R.drawable.card_off)
            setPadding(px(10), px(8), px(10), px(8))
            setOnClickListener { sky = !sky; applyPreviewLook(); drawLooks() }
        }
        card.addView(TextView(this).apply {
            text = if (sky) "Sky ✓" else "Sky"; textSize = 14f; typeface = SiType.semi(this@ReviewActivity)
            setTextColor(getColor(if (sky) R.color.navy_text else R.color.label))
        })
        card.addView(TextView(this).apply {
            text = "Tames bright skies, deeper blue. Adds to any look"; textSize = 11f; maxLines = 2
            setTextColor(if (sky) 0xCC14183C.toInt() else getColor(R.color.value))
        })
        lookRow.addView(card, LinearLayout.LayoutParams(px(160), px(70)).apply { marginEnd = px(8) })
    }

    private fun drawSound() {
        soundRow.removeAllViews()
        for (p in FixerPreset.ALL) {
            val on = p == fixer
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundResource(if (on) R.drawable.card_on else R.drawable.card_off)
                setPadding(px(10), px(8), px(10), px(8))
                setOnClickListener {
                    fixer = p; previewFixer.preset = p
                    prefs.edit().putString("fixer", p.name).apply()
                    drawSound()
                }
            }
            card.addView(TextView(this).apply {
                text = p.name; textSize = 14f; typeface = SiType.semi(this@ReviewActivity)
                setTextColor(getColor(if (on) R.color.navy_text else R.color.label))
            })
            card.addView(TextView(this).apply {
                text = p.about; textSize = 11f; maxLines = 2
                setTextColor(if (on) 0xCC14183C.toInt() else getColor(R.color.value))
            })
            soundRow.addView(card, LinearLayout.LayoutParams(px(150), px(64)).apply { marginEnd = px(8) })
        }
    }

    private val matte by lazy { Matte.density(Matte.level(this)) }
    private val graded get() = look != Look.NATURAL || sky || matte > 0f
    private val gradeName get() = listOfNotNull(look.label + (if (sky) " + Sky" else "") + (if (matte > 0f) " + Matte" else ""), fixer.name.takeIf { !fixer.off }).joinToString(" + ")

    private fun applyPreviewLook() {
        player.setVideoEffects(if (graded) listOf(LookEffect(look, sky, skyFrame, matte)) else emptyList())
    }

    private fun progressDialog(title: String): Pair<AlertDialog, TextView> {
        val tv = TextView(this).apply { setTextColor(getColor(R.color.text)); textSize = 15f; setPadding(px(24), px(16), px(24), px(8)); text = "0%" }
        val d = AlertDialog.Builder(this).setTitle(title).setView(tv).setCancelable(false).show()
        return d to tv
    }

    private fun saveTrim() {
        busy = true
        val (d, tv) = progressDialog("Saving trim…")
        val s = (range.values[0] * 1000).toLong(); val e = (range.values[1] * 1000).toLong()
        thread {
            val result = runCatching { Trimmer.trim(this, uri, s, e) { p -> ui.post { tv.text = "${(p * 100).toInt()}%" } } }
            ui.post {
                d.dismiss(); busy = false
                result.onSuccess { out -> Clips.add(this, out, "TRIM"); status.text = "Saved to Movies › SI Camera" }
                    .onFailure { status.text = "Trim failed: ${it.message}" }
            }
        }
    }

    private fun exportLook() {
        busy = true
        val (d, tv) = progressDialog("Exporting $gradeName…")
        val item = MediaItem.Builder().setUri(uri).setClippingConfiguration(
            MediaItem.ClippingConfiguration.Builder()
                .setStartPositionMs(range.values[0].toLong())
                .setEndPositionMs(range.values[1].toLong())
                .build()
        ).build()
        val audio = if (fixer.off) emptyList() else listOf(FixerAudioProcessor(fixer))
        val effects = Effects(audio, if (graded) listOf(LookEffect(look, sky, skyFrame, matte)) else emptyList())
        val edited = EditedMediaItem.Builder(item).setEffects(effects).build()
        val out = File(cacheDir, "export.mp4").also { it.delete() }
        val transformer = Transformer.Builder(this)
            .setVideoMimeType(MimeTypes.VIDEO_H265)
            .setEncoderFactory(
                DefaultEncoderFactory.Builder(this)
                    .setRequestedVideoEncoderSettings(VideoEncoderSettings.Builder().setBitrate(exportBitrate(this, uri)).build())
                    .build()
            )
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    d.dismiss(); busy = false
                    runCatching { Trimmer.importFile(this@ReviewActivity, out, look.name.lowercase() + (if (sky) "-sky" else "") + (if (matte > 0f) "-matte" else "") + (if (fixer.off) "" else "-fixed")) }
                        .onSuccess { u -> Clips.add(this@ReviewActivity, u, gradeName.uppercase()); status.text = "Saved to Movies › SI Camera" }
                        .onFailure { status.text = "Couldn't save: ${it.message}" }
                }
                override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                    d.dismiss(); busy = false
                    status.text = "Export failed: ${exportException.message}"
                }
            })
            .build()
        // Keep the clip HDR (10-bit HLG BT.2020): never tone-map down to SDR.
        val composition = Composition.Builder(EditedMediaItemSequence.Builder(edited).build())
            .setHdrMode(Composition.HDR_MODE_KEEP_HDR)
            .build()
        transformer.start(composition, out.absolutePath)
        val holder = ProgressHolder()
        ui.post(object : Runnable {
            override fun run() {
                if (!busy) return
                if (transformer.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE) tv.text = "${holder.progress}%"
                ui.postDelayed(this, 300)
            }
        })
    }
}

/** Recent recordings and exports, newest first (Uri, time, summary). */
object Clips {
    fun list(ctx: android.content.Context): List<Triple<Uri, Long, String>> {
        val raw = ctx.getSharedPreferences("clips", 0).getString("list", "") ?: ""
        return raw.split("\n").filter { it.isNotBlank() }.mapNotNull { line ->
            val p = line.split("|", limit = 3)
            if (p.size < 3) null else Triple(Uri.parse(p[0]), p[1].toLongOrNull() ?: 0L, p[2])
        }
    }

    fun add(ctx: android.content.Context, uri: Uri, summary: String) {
        val items = listOf(Triple(uri, System.currentTimeMillis(), summary)) + list(ctx)
        val text = items.take(30).joinToString("\n") { "${it.first}|${it.second}|${it.third.replace("|", "/")}" }
        ctx.getSharedPreferences("clips", 0).edit().putString("list", text).apply()
    }
}
