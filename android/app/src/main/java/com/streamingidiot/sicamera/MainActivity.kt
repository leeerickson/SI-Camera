package com.streamingidiot.sicamera

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.LinearGradient
import android.graphics.Shader
import android.hardware.camera2.CameraCharacteristics
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.StatFs
import android.provider.MediaStore
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.util.Range
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.OrientationEventListener
import android.view.Surface
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.MirrorMode
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.core.content.ContextCompat
import com.streamingidiot.sicamera.databinding.ActivityMainBinding
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/** One camera CameraX can open, with a short badge for the lens row. */
data class Cam(val id: String, val info: CameraInfo, val front: Boolean, val equivMm: Double, var badge: String = "")

/** What is set on the camera right now. */
data class Active(
    val cam: Cam, val quality: QualityInfo, val hdr: HdrMode, val fps: Int,
    val width: Int, val height: Int, val bitrate: Int, val stabilized: Boolean,
) {
    val summary: String
        get() = "${if (width >= 3840) "4K" else "${min(width, height)}p"} · $fps · ${hdr.short}"
    val megabytesPerMinute: Double get() = (bitrate + 320_000) / 8.0 * 60 / 1_000_000
}

class MainActivity : AppCompatActivity() {
    private lateinit var b: ActivityMainBinding
    private var provider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var recording: Recording? = null
    private val ui = Handler(Looper.getMainLooper())

    var cams: List<Cam> = emptyList(); private set
    var choice = Choice(); private set
    var active: Active? = null; private set
    private var focusLocked = false

    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
        if (res[Manifest.permission.CAMERA] == true) startCamera()
        else toast("SI Camera needs the camera. Allow it in Settings › Apps › SI Camera.", long = true)
    }

    private val orientation by lazy {
        object : OrientationEventListener(this) {
            override fun onOrientationChanged(deg: Int) {
                if (deg == ORIENTATION_UNKNOWN) return
                val rot = when (deg) {
                    in 45..134 -> Surface.ROTATION_270
                    in 135..224 -> Surface.ROTATION_180
                    in 225..314 -> Surface.ROTATION_90
                    else -> Surface.ROTATION_0
                }
                // Recorded files carry the phone's orientation, so landscape clips play landscape.
                if (recording == null) videoCapture?.targetRotation = rot
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)
        choice = Choice.load(this)
        drawWordmark()

        b.record.setOnClickListener { toggleRecording() }
        b.settings.setOnClickListener { if (recording == null) SettingsSheet(this).show() }
        b.summary.setOnClickListener { if (recording == null) SettingsSheet(this).show() }
        setupFocusGestures()
        watchThermal()

        val need = arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        if (need.all { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }) startCamera()
        else permissions.launch(need)

        ui.post(object : Runnable {
            override fun run() { refreshStorage(); ui.postDelayed(this, 10_000) }
        })
    }

    override fun onResume() { super.onResume(); orientation.enable() }
    override fun onPause() { super.onPause(); orientation.disable(); recording?.stop() }

    // ---------------------------------------------------------------- Cameras

    @OptIn(ExperimentalCamera2Interop::class)
    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val p = future.get()
            provider = p
            cams = p.availableCameraInfos.mapNotNull { info ->
                val c2 = Camera2CameraInfo.from(info)
                val focal = c2.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.minOrNull()
                val size = c2.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
                val equiv = if (focal != null && size != null) focal * 43.27 / hypot(size.width.toDouble(), size.height.toDouble()) else 26.0
                if (info.lensFacing == CameraSelector.LENS_FACING_EXTERNAL) null
                else Cam(c2.cameraId, info, info.lensFacing == CameraSelector.LENS_FACING_FRONT, equiv)
            }.sortedWith(compareBy({ it.front }, { it.equivMm }))
            val main = cams.firstOrNull { !it.front && it.info == defaultBackInfo() } ?: cams.firstOrNull { !it.front }
            cams.forEach { c ->
                c.badge = when {
                    c.front -> "SELFIE"
                    main == null || c === main -> "1×"
                    else -> {
                        val r = c.equivMm / main.equivMm
                        if (r < 1) String.format(Locale.US, "%.1f×", r) else "${Math.round(r)}×"
                    }
                }
            }
            if (cams.isEmpty()) { b.summary.text = "NO CAMERA"; return@addListener }
            bindBest()
        }, ContextCompat.getMainExecutor(this))
    }

    private fun defaultBackInfo(): CameraInfo? =
        provider?.availableCameraInfos?.firstOrNull { CameraSelector.DEFAULT_BACK_CAMERA.filter(listOf(it)).isNotEmpty() }

    fun currentCam(): Cam? = cams.firstOrNull { it.id == choice.cameraId }
        ?: cams.firstOrNull { it.badge == "1×" } ?: cams.firstOrNull()

    fun capabilities(cam: Cam) = Recorder.getVideoCapabilities(cam.info)

    /** HDR modes this camera can record, best first. */
    fun hdrOptions(cam: Cam): List<HdrMode> {
        val ranges = capabilities(cam).supportedDynamicRanges
        return HDR_MODES.filter { it.range in ranges }
    }

    fun qualityOptions(cam: Cam, hdr: HdrMode): List<QualityInfo> {
        val qs = capabilities(cam).getSupportedQualities(hdr.range)
        return QUALITIES.filter { it.quality in qs }
    }

    fun fpsOptions(cam: Cam): List<Int> {
        val ranges = cam.info.supportedFrameRateRanges
        return listOf(60, 50, 48, 30, 25, 24).filter { f -> ranges.any { it.lower <= f && it.upper >= f } }
    }

    /** Tries the best combinations in order (resolution, then HDR, then frame rate) until the
     *  camera accepts one. Phones often allow 4K HDR or 4K60 but not both at once. */
    fun bindBest() {
        val p = provider ?: return
        val cam = currentCam() ?: return
        choice.save(this)
        val hdrs = hdrOptions(cam).let { all ->
            val want = all.firstOrNull { it.key == choice.hdr }
            if (want != null) listOf(want) + all.filter { it.key == "sdr" && it !== want } else all
        }
        val fpsList = fpsOptions(cam).let { all ->
            val want = choice.fps?.takeIf { it in all }
            (if (want != null) listOf(want) else all.filter { it <= 60 }.take(1)) + listOf(30).filter { it in all && it != want }
        }.distinct().ifEmpty { listOf(30) }
        val attempts = mutableListOf<Triple<QualityInfo, HdrMode, Int>>()
        for (q in QUALITIES.filter { choice.quality == null || it.name == choice.quality }) {
            for (h in hdrs) {
                if (q !in qualityOptions(cam, h)) continue
                for (f in fpsList) attempts += Triple(q, h, f)
            }
        }
        if (attempts.isEmpty()) {   // a manual resolution not offered with this HDR: fall back to anything
            for (h in hdrs) for (q in qualityOptions(cam, h)) attempts += Triple(q, h, 30)
        }
        for ((q, h, f) in attempts) {
            if (tryBind(p, cam, q, h, f)) return
        }
        toast("This camera wouldn't start with any setting.", long = true)
    }

    private fun tryBind(p: ProcessCameraProvider, cam: Cam, q: QualityInfo, hdr: HdrMode, fps: Int): Boolean {
        val caps = capabilities(cam)
        val bps = targetBitrate(q.w, q.h, fps, hdr.key != "sdr", choice.bitrate)
        val recorder = Recorder.Builder()
            .setQualitySelector(QualitySelector.from(q.quality))
            .setTargetVideoEncodingBitRate(bps)
            .build()
        val stab = choice.stabilization && caps.isStabilizationSupported
        val vc = VideoCapture.Builder(recorder)
            .setDynamicRange(hdr.range)
            .setTargetFrameRate(Range(fps, fps))
            .setMirrorMode(MirrorMode.MIRROR_MODE_OFF)
            .apply { if (stab) setVideoStabilizationEnabled(true) }
            .build()
        val preview = Preview.Builder().build().also { it.surfaceProvider = b.preview.surfaceProvider }
        return try {
            p.unbindAll()
            camera = p.bindToLifecycle(this, cam.info.cameraSelector, preview, vc)
            videoCapture = vc
            val res = vc.resolutionInfo?.resolution
            val w = res?.let { max(it.width, it.height) } ?: q.w
            val h = res?.let { min(it.width, it.height) } ?: q.h
            active = Active(cam, q, hdr, fps, w, h, bps, stab)
            focusLocked = false
            refreshHud()
            true
        } catch (e: Exception) {
            false
        }
    }

    fun applyChoice(c: Choice) {
        choice = c
        bindBest()
    }

    // ---------------------------------------------------------------- Recording

    @SuppressLint("MissingPermission")
    private fun toggleRecording() {
        recording?.let { it.stop(); return }
        val vc = videoCapture ?: return
        val name = "SI_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/SI Camera")
        }
        val out = MediaStoreOutputOptions.Builder(contentResolver, MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
            .setContentValues(values).build()
        var pending = vc.output.prepareRecording(this, out)
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            pending = pending.withAudioEnabled()
        }
        recording = pending.start(ContextCompat.getMainExecutor(this)) { ev -> onRecordEvent(ev) }
    }

    private fun onRecordEvent(ev: VideoRecordEvent) {
        when (ev) {
            is VideoRecordEvent.Start -> {
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                b.record.setBackgroundResource(R.drawable.record_live)
                b.record.contentDescription = "Stop recording"
                b.timer.visibility = View.VISIBLE
                setControlsEnabled(false)
            }
            is VideoRecordEvent.Status -> {
                val s = TimeUnit.NANOSECONDS.toSeconds(ev.recordingStats.recordedDurationNanos)
                b.timer.text = String.format(Locale.US, "● %02d:%02d:%02d", s / 3600, (s / 60) % 60, s % 60)
                b.timer.setTextColor(getColor(R.color.live))
                val amp = ev.recordingStats.audioStats.audioAmplitude
                b.audioMeter.progress = (amp * 100).toInt().coerceIn(0, 100)
            }
            is VideoRecordEvent.Finalize -> {
                recording = null
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                b.record.setBackgroundResource(R.drawable.record_idle)
                b.record.contentDescription = "Record"
                b.timer.visibility = View.GONE
                b.audioMeter.progress = 0
                setControlsEnabled(true)
                if (ev.hasError() && ev.error != VideoRecordEvent.Finalize.ERROR_SOURCE_INACTIVE) {
                    toast("Recording stopped: ${ev.cause?.message ?: "error ${ev.error}"}", long = true)
                } else {
                    toast("Saved to Movies › SI Camera")
                }
                refreshStorage()
            }
            else -> {}
        }
    }

    private fun setControlsEnabled(on: Boolean) {
        b.settings.isEnabled = on
        b.settings.alpha = if (on) 1f else 0.4f
        for (i in 0 until b.lenses.childCount) b.lenses.getChildAt(i).isEnabled = on
    }

    // ---------------------------------------------------------------- Focus

    @SuppressLint("ClickableViewAccessibility")
    private fun setupFocusGestures() {
        val detector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true
            override fun onSingleTapUp(e: MotionEvent): Boolean { focus(e.x, e.y, lock = false); return true }
            override fun onLongPress(e: MotionEvent) { focus(e.x, e.y, lock = true) }
        })
        b.preview.setOnTouchListener { _, e -> detector.onTouchEvent(e) }
    }

    private fun focus(x: Float, y: Float, lock: Boolean) {
        val cam = camera ?: return
        val point = b.preview.meteringPointFactory.createPoint(x, y)
        val action = FocusMeteringAction.Builder(point).apply { if (lock) disableAutoCancel() }.build()
        cam.cameraControl.startFocusAndMetering(action)
        focusLocked = lock
        b.focusRing.apply {
            translationX = x - width / 2f; translationY = y - height / 2f
            background.setTint(getColor(if (lock) R.color.gold else R.color.cyan))
            visibility = View.VISIBLE
        }
        ui.removeCallbacksAndMessages("ring")
        ui.postDelayed({ b.focusRing.visibility = View.GONE }, "ring", 1200)
        refreshHud()
        if (lock) toast("Focus and exposure locked. Tap anywhere to unlock.")
    }

    // ---------------------------------------------------------------- HUD

    private fun drawWordmark() {
        val text = SpannableString("SI  CAMERA")
        text.setSpan(ForegroundColorSpan(getColor(R.color.label)), 0, 2, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        b.wordmark.text = text
        b.wordmark.post {
            val w = b.wordmark.paint.measureText("SI  CAMERA")
            b.wordmark.paint.shader = LinearGradient(b.wordmark.paint.measureText("SI  "), 0f, w, 0f,
                getColor(R.color.accent1), getColor(R.color.accent2), Shader.TileMode.CLAMP)
            b.wordmark.invalidate()
        }
    }

    fun refreshHud() {
        val a = active ?: return
        b.summary.text = a.summary + if (focusLocked) " · AE/AF LOCK" else ""
        b.rate.text = "${a.bitrate / 1_000_000} Mb/s\n→ MOVIES"
        b.lenses.removeAllViews()
        if (cams.size > 1) {
            for (c in cams) {
                val on = c.id == a.cam.id
                val tv = TextView(this).apply {
                    text = c.badge
                    textSize = 13f
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    setTextColor(getColor(if (on) R.color.navy_text else R.color.label))
                    setBackgroundResource(if (on) R.drawable.pill_on else R.drawable.pill_off)
                    val px = (12 * resources.displayMetrics.density).toInt()
                    setPadding(px, px * 2 / 3, px, px * 2 / 3)
                    setOnClickListener { if (recording == null) applyChoice(choice.copy(cameraId = c.id, quality = null, fps = null)) }
                }
                val lp = android.widget.LinearLayout.LayoutParams(-2, -2).apply { marginEnd = (8 * resources.displayMetrics.density).toInt() }
                b.lenses.addView(tv, lp)
            }
        }
        refreshStorage()
    }

    private fun refreshStorage() {
        val a = active ?: return
        val free = StatFs(Environment.getExternalStorageDirectory().path).availableBytes.toDouble()
        val mins = free / 1_000_000 / a.megabytesPerMinute
        b.minutes.visibility = View.VISIBLE
        b.minutes.text = when {
            mins >= 600 -> "10h+ LEFT"
            mins >= 60 -> String.format(Locale.US, "%dh %02dm LEFT", (mins / 60).toInt(), (mins % 60).toInt())
            else -> "${mins.toInt()} MIN LEFT"
        }
        b.minutes.setTextColor(getColor(when { mins < 5 -> R.color.error; mins < 20 -> R.color.warn; else -> R.color.value }))
    }

    private fun watchThermal() {
        val pm = getSystemService(PowerManager::class.java) ?: return
        pm.addThermalStatusListener(ContextCompat.getMainExecutor(this)) { status ->
            if (status >= PowerManager.THERMAL_STATUS_SEVERE) toast("The phone is too hot: it may lower quality or stop recording.", long = true)
            else if (status >= PowerManager.THERMAL_STATUS_MODERATE) toast("The phone is getting hot.")
        }
    }

    fun toast(msg: String, long: Boolean = false) {
        b.toast.text = msg
        b.toast.visibility = View.VISIBLE
        ui.removeCallbacksAndMessages("toast")
        ui.postDelayed({ b.toast.visibility = View.GONE }, "toast", if (long) 6000 else 3500)
    }
}
