package com.streamingidiot.sicamera

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Rect
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import java.util.concurrent.Executors
import android.content.Intent
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.widget.PopupMenu
import androidx.appcompat.app.AlertDialog
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.CaptureRequestOptions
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
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.os.BatteryManager
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.updatePadding
import android.util.Range
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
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
import androidx.camera.core.CameraEffect
import androidx.camera.core.UseCaseGroup
import androidx.constraintlayout.widget.ConstraintSet
import android.content.res.Configuration
import android.content.pm.ActivityInfo
import androidx.camera.media3.effect.Media3Effect
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.MirrorMode
import androidx.camera.core.Preview
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import android.net.Uri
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
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.max
import kotlin.math.min

/** One camera CameraX can open, with a short badge for the lens row. */
data class Cam(val id: String, val info: CameraInfo, val front: Boolean, val equivMm: Double, var badge: String = "")

/** What is set on the camera right now. */
data class Active(
    val cam: Cam, val quality: QualityInfo, val hdr: HdrMode, val fps: Int,
    val width: Int, val height: Int, val bitrate: Int, val stabilized: Boolean,
    /** Set in photo mode: the still format's short name (the rest describes the viewfinder). */
    val photo: String? = null,
) {
    val megapixels: Int get() = Math.round(width.toLong() * height / 1_000_000.0).toInt()
    val summary: String
        get() = if (photo != null) "PHOTO · ${megapixels} MP · $photo"
        else "${if (width >= 7680) "8K" else if (width >= 3840) "4K" else "${min(width, height)}p"} · $fps · ${hdr.short}"
    val megabytesPerMinute: Double get() = (bitrate + 320_000) / 8.0 * 60 / 1_000_000
}

class MainActivity : AppCompatActivity() {
    private lateinit var b: ActivityMainBinding
    private var provider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    /** Eases zoom toward the slider so even a fast slide moves smoothly. */
    private val zoomGlide = ZoomGlide { v ->
        val h = hiRes
        if (h != null) {
            val lo = h.zoomRange.lower; val hi = h.zoomRange.upper
            h.zoomRatio = (lo * Math.pow((hi / lo).toDouble(), v.toDouble())).toFloat()
            b.zoom.label = String.format(Locale.US, "%.1f×", h.zoomRatio)
            h.repeat()
        } else camera?.cameraControl?.setLinearZoom(v)
    }
    private var videoCapture: VideoCapture<Recorder>? = null
    private var imageCapture: ImageCapture? = null
    /** Stills instead of video: same lenses, exposure, focus, white balance and looks. */
    var photoMode = false; private set
    private var lastPhoto: Uri? = null
    private var lastTimerSec = -1L
    private var shooting = false
    private var recording: Recording? = null
    private val ui = Handler(Looper.getMainLooper())

    var cams: List<Cam> = emptyList(); private set
    var choice = Choice(); private set
    var active: Active? = null; private set
    private var focusLocked = false
    /** Exposure held by a tap lock (auto exposure only). */
    private var aeLocked = false
    /** Exposure held only because a take is running (Settings › Exposure during a take). */
    private var aeLockedForTake = false
    /** The camera combination now bound, to mark it if it claims HDR but writes SDR. */
    private var boundCombo = ""
    val lockExposureOnRecord get() = prefs.getBoolean("recAeLock", false)
    fun setLockExposureOnRecord(on: Boolean) = prefs.edit().putBoolean("recAeLock", on).apply()

    /** Holds auto exposure for the length of a take, when that's chosen. */
    private fun takeStarted() {
        if (lockExposureOnRecord && expMode == ExpMode.AUTO && !aeLocked) { aeLocked = true; aeLockedForTake = true; pushOptions() }
    }
    private fun takeEnded() {
        if (aeLockedForTake) { aeLockedForTake = false; if (!focusLocked) { aeLocked = false; pushOptions() } }
    }

    // Live look on the viewfinder (and optionally baked into the recording).
    private var liveLook = Look.NATURAL
    private var sky = false
    private var hiRes: HiResRecorder? = null
    private var hiResTick: Runnable? = null
    private val mic = MicMeter { db -> b.vu.push(db) }

    /** Meters the mic whenever nothing is recording (a recorder then meters itself). */
    private fun startMic() {
        if (recording != null || hiRes?.recording == true) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
        mic.start()
    }
    /** Where "up" is for the live graduated sky filter; kept current as the phone turns. */
    private val skyFrame = SkyFrame(rawRotation = 90, turnedRotation = 0, rawLandscape = true)
    private var deviceDeg = 0
    private var bakeLook = false
    private var lookEffect: Media3Effect? = null
    private var lookUnavailable = false

    // Live controls: exposure mode + slider, white balance, guides, level.
    enum class ExpMode(val label: String, val short: String) {
        AUTO("Auto (slider = brightness)", "AUTO"),
        NATIVE("Native ISO (slider = shutter)", "NATIVE ISO"),
        S180("180° shutter, manual ISO (slider = ISO)", "180°"),
        S180A("180° shutter lock, auto ISO (slider = brightness)", "180° A"),
    }
    enum class FocusMode(val label: String, val short: String) {
        AUTO("Auto (tap to focus, hold to lock)", "AUTO"),
        TAP_LOCK("Tap to lock focus and exposure", "TAP LOCK"),
        MANUAL("Manual (slider on the left, smooth pull)", "MANUAL"),
    }
    enum class Wb(val label: String, val short: String, val mode: Int) {
        AUTO("Auto", "AUTO", CaptureRequest.CONTROL_AWB_MODE_AUTO),
        LOCK("Lock current", "LOCK", CaptureRequest.CONTROL_AWB_MODE_AUTO),
        DAYLIGHT("Daylight (~5500K)", "DAYLIGHT", CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT),
        CLOUDY("Cloudy (~6500K)", "CLOUDY", CaptureRequest.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT),
        SHADE("Shade (~7500K)", "SHADE", CaptureRequest.CONTROL_AWB_MODE_SHADE),
        TUNGSTEN("Tungsten (~3200K)", "TUNGSTEN", CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT),
        FLUORESCENT("Fluorescent (~4000K)", "FLUOR", CaptureRequest.CONTROL_AWB_MODE_FLUORESCENT),
    }
    private val prefs by lazy { getSharedPreferences("controls", MODE_PRIVATE) }
    private var expMode = ExpMode.AUTO
    private var expValue = 0.5f
    private var wb = Wb.AUTO
    private var isoRange: Range<Int>? = null
    private var expRange: Range<Long>? = null
    private var manualSensor = false
    @Volatile private var isoNow = 0
    @Volatile private var shutterNs = 0L
    private var lastReadout = 0L
    private var lastEvIndex = Int.MIN_VALUE

    // Focus: mode, manual distance (0 = infinity, 1 = nearest) and the eased pull toward it.
    private var focusMode = FocusMode.AUTO
    private var minFocusDiopters = 0f
    private var focusCalibrated = false
    private var focusTarget = 0f
    private var focusNow = 0f
    private val focusPull = object : Runnable {
        override fun run() {
            val d = focusTarget - focusNow
            focusNow = if (abs(d) < 0.002f) focusTarget else focusNow + d * 0.16f
            pushOptions()
            refreshFocusLabel()
            if (focusNow != focusTarget) ui.postDelayed(this, 33)
        }
    }
    private val focusDiopters get() = minFocusDiopters * focusNow * focusNow

    // Exposure aids, read from a small copy of the viewfinder a few times a second.
    private var assists = Assists()
    private val assistExec = Executors.newSingleThreadExecutor()
    @Volatile private var analysing = false
    private var zebraPhase = 0
    private var autoIso = 0
    private var cameraChars: CameraCharacteristics? = null
    private val grabber = object : Runnable {
        override fun run() { grabFrame(); ui.postDelayed(this, 200) }
    }

    // Swipe-up clean view, and the two layouts (portrait as inflated, landscape built from it).
    private var controlsHidden = false
    private var previewUseCase: Preview? = null
    private val portraitRoot = ConstraintSet()
    private val portraitBottom = ConstraintSet()
    private var basePad = IntArray(4)
    private var lastInsets: WindowInsetsCompat? = null
    /** How far the screen itself is turned (0, 90, 270), as Surface rotation degrees. */
    private val dispDeg: Int
        @Suppress("DEPRECATION") get() = windowManager.defaultDisplay.rotation * 90
    /** The phone's turn relative to the screen: 0 when the screen has turned with it. */
    private val relDeg get() = ((deviceDeg - dispDeg) % 360 + 360) % 360

    // Microphone choice (applies to the meter and 8K; CameraX follows Android's routing).
    private val audio by lazy { getSystemService(AudioManager::class.java) }
    private var micDevice: AudioDeviceInfo? = null
    private val sensors by lazy { getSystemService(SensorManager::class.java) }
    private val gravity = object : SensorEventListener {
        override fun onSensorChanged(e: SensorEvent) {
            val a = Math.toDegrees(kotlin.math.atan2(e.values[0].toDouble(), e.values[1].toDouble()))
            var r = a % 90.0
            if (r > 45) r -= 90.0 else if (r < -45) r += 90.0
            b.overlay.roll = -r
        }
        override fun onAccuracyChanged(s: Sensor?, a: Int) {}
    }

    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
        if (res[Manifest.permission.CAMERA] == true) startCamera()
        else toast("SI Camera needs the camera. Allow it in Settings › Apps › SI Camera.", long = true)
        startMic()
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
                // A little stickiness so holding the phone near 45° doesn't flip back and forth.
                if (rot * 90 != deviceDeg) {
                    val centre = (360 - rot * 90) % 360   // listener degrees run the other way
                    val off = abs(((deg - centre + 540) % 360) - 180)
                    if (off > 32) return
                }
                // Recorded files carry the phone's orientation, so landscape clips play landscape.
                if (recording == null) videoCapture?.targetRotation = rot
                if (!shooting) imageCapture?.targetRotation = rot
                val turned = deviceDeg != rot * 90
                deviceDeg = rot * 90
                updateSkyFrame()
                if (turned && assists.desqueeze > 1f) applyDesqueeze()
                if (turned) followPhone()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)
        choice = Choice.load(this)
        goImmersive()
        basePad = intArrayOf(b.topPanel.paddingTop, b.bottomPanel.paddingBottom, b.topPanel.paddingStart, b.bottomPanel.paddingEnd, b.topPanel.paddingBottom, b.bottomPanel.paddingTop)
        portraitRoot.clone(b.root)
        portraitBottom.clone(b.bottomPanel)
        ViewCompat.setOnApplyWindowInsetsListener(b.root) { _, insets ->
            lastInsets = insets
            padForInsets()
            insets
        }
        b.timer.text = "00:00:00"

        b.record.setOnClickListener { it.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS); toggleRecording() }
        // The button dips the moment it's touched, so a press always feels answered.
        b.record.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> v.animate().scaleX(0.88f).scaleY(0.88f).setDuration(70).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
            }
            false
        }
        b.settings.setOnClickListener { if (recording == null) SettingsSheet(this).show() }
        // The setting cells stay tucked away until you want them: tap the top line to show them,
        // and they fold away again a few seconds after you stop using them.
        b.summary.setOnClickListener { setQuickShown(!quickShown) }
        b.minutes.setOnClickListener { setQuickShown(!quickShown) }
        b.quick.visibility = View.GONE
        setupFocusGestures()
        watchThermal()
        setupControls()
        Baker.onStatus = { msg -> ui.post { toast(msg, long = true) } }
        if (isLandscape) applyOrientationLayout()
        b.hires.addOnLayoutChangeListener { _, l, t, r, bt, ol, ot, or, ob ->
            if (r - l != or - ol || bt - t != ob - ot) hiRes?.fitPreview()
        }

        val need = arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        if (savedInstanceState == null) askTitle()
        if (need.all { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }) startCamera()
        else permissions.launch(need)

        ui.post(object : Runnable {
            override fun run() { refreshStorage(); ui.postDelayed(this, 10_000) }
        })
    }

    /** Either volume key starts and stops recording, like a camera's shutter button. */
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_CAMERA) {
            if (event.repeatCount == 0) { b.record.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS); toggleRecording() }
            return true
        }
        return super.onKeyDown(keyCode, event)
    }
    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean =
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_CAMERA) true
        else super.onKeyUp(keyCode, event)

    /** Full screen: hide the status and navigation bars; a swipe from the edge shows them briefly. */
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

    /** Two-line HUD cell: small grey caption over a bold white value. */
    private fun cell(caption: String, value: String, valueColor: Int = R.color.label): CharSequence {
        val t = SpannableString("$caption\n$value")
        t.setSpan(RelativeSizeSpan(0.72f), 0, caption.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        t.setSpan(ForegroundColorSpan(getColor(R.color.value)), 0, caption.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        t.setSpan(ForegroundColorSpan(getColor(valueColor)), caption.length + 1, t.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        // Caps caption in Bai Jamjuree, value in Inter SemiBold (the house type).
        t.setSpan(android.text.style.TypefaceSpan(SiType.title(this)), 0, caption.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        t.setSpan(android.text.style.TypefaceSpan(SiType.semi(this)), caption.length + 1, t.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        return t
    }

    override fun onResume() {
        super.onResume()
        // A camera shouldn't doze off while you're framing a shot.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (choice.quality == Q8K.name && hiRes == null && provider != null) bindBest()
        startMic()
        ui.removeCallbacks(grabber); ui.post(grabber)
        orientation.enable()
        sensors?.getDefaultSensor(Sensor.TYPE_GRAVITY)?.let { sensors?.registerListener(gravity, it, SensorManager.SENSOR_DELAY_UI) }
    }
    override fun onPause() {
        super.onPause()
        orientation.disable()
        sensors?.unregisterListener(gravity)
        mic.stop()
        ui.removeCallbacks(grabber)
        recording?.stop()
        if (hiRes != null) { if (hiRes!!.recording) hiResStopped(); stop8K() }
    }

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
            val ext = androidx.camera.extensions.ExtensionsManager.getInstanceAsync(this, p)
            ext.addListener({
                extensions = runCatching { ext.get() }.getOrNull()
                bindBest()
            }, ContextCompat.getMainExecutor(this))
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

    /** Every resolution this lens records in any colour mode, best first. */
    fun allQualities(cam: Cam): List<QualityInfo> {
        val got = hdrOptions(cam).flatMap { qualityOptions(cam, it) }.toSet()
        return QUALITIES.filter { it in got }
    }

    /** What went wrong on the last bindBest, for Settings. */
    val bindLog = mutableListOf<String>()

    fun fpsOptions(cam: Cam): List<Int> {
        val ranges = cam.info.supportedFrameRateRanges
        return listOf(60, 50, 48, 30, 25, 24).filter { f -> ranges.any { it.lower <= f && it.upper >= f } }
    }

    /** Tries the best combinations in order (resolution, then HDR, then frame rate) until the
     *  camera accepts one. Phones often allow 4K HDR or 4K60 but not both at once. */
    fun bindBest() {
        val p = provider ?: return
        rebinding = true
        try { bindBestInner(p) } finally { rebinding = false }
    }

    private fun bindBestInner(p: ProcessCameraProvider) {
        val cam = currentCam() ?: return
        choice.save(this)
        if (photoMode) { stop8K(); bindPhoto(p, cam); return }
        if (choice.quality == Q8K.name) {
            if (HiResRecorder.supports8K(this, cam.id)) { start8K(p, cam); return }
            toast("This lens can't record 8K from another camera app, so it's using the best CameraX size.", long = true)
        }
        stop8K()
        val hdrs = hdrOptions(cam).let { all ->
            val want = all.firstOrNull { it.key == choice.hdr }
            if (want != null) listOf(want) + all.filter { it.key == "sdr" && it !== want } else all
        }
        val fpsList = fpsOptions(cam).let { all ->
            val want = choice.fps?.takeIf { it in all }
            (if (want != null) listOf(want) else all.filter { it <= 60 }.take(1)) + listOf(30).filter { it in all && it != want }
        }.distinct().ifEmpty { listOf(30) }
        // A chosen resolution comes first; to get it, any HDR mode the lens has may be used.
        val allHdrs = (hdrs + hdrOptions(cam)).distinct()
        val stabs = if (choice.stabilization) listOf(true, false) else listOf(false)
        val attempts = mutableListOf<Attempt>()
        val wanted = QUALITIES.filter { choice.quality == null || it.name == choice.quality }
        for (q in wanted) {
            for (st in stabs) for (h in (if (choice.quality != null) allHdrs else hdrs)) {
                if (q !in qualityOptions(cam, h)) continue
                // Steady first: the camera's newer preview stabilization (smooth in both the
                // viewfinder and the file), then the older video-only kind.
                for (f in fpsList) { if (st) attempts += Attempt(q, h, f, true, smooth = true); attempts += Attempt(q, h, f, st) }
            }
        }
        // Anything at all, best first, so the camera always starts.
        for (q in allQualities(cam)) for (h in allHdrs) if (q in qualityOptions(cam, h)) attempts += Attempt(q, h, 30, false)
        bindLog.clear()
        // What worked last time for this lens and these settings goes first: starting and
        // switching lenses then takes one try instead of several.
        val memKey = "lastBind:${cam.id}:${choice.quality}:${choice.hdr}:${choice.fps}:${choice.stabilization}"
        val remembered = prefs.getString(memKey, null)
        val ordered = attempts.distinct().let { all ->
            val hit = all.firstOrNull { attemptKey(it) == remembered }
            if (hit != null) listOf(hit) + (all - hit) else all
        }
        for (a in ordered) {
            if (tryBind(p, cam, a.q, a.hdr, a.fps, a.stab, a.smooth)) {
                prefs.edit().putString(memKey, attemptKey(a)).apply()
                explainTradeOffs(a); return
            }
        }
        toast("This camera wouldn't start with any setting.", long = true)
    }

    // ---------------------------------------------------------------- Photos

    /** Still formats this lens offers, best first: key to label. */
    fun photoFormats(cam: Cam): List<Pair<String, String>> {
        val f = runCatching { ImageCapture.getImageCaptureCapabilities(cam.info).supportedOutputFormats }.getOrDefault(emptySet())
        return listOfNotNull(
            ("uhdr" to "Ultra HDR JPEG (HDR gain map)").takeIf { ImageCapture.OUTPUT_FORMAT_JPEG_ULTRA_HDR in f },
            ("raw" to "RAW (DNG) + JPEG").takeIf { ImageCapture.OUTPUT_FORMAT_RAW_JPEG in f },
            "jpeg" to "JPEG (quality 100)",
            ("night" to "Night (several frames merged, for low light)").takeIf { nightAvailable(cam) },
        )
    }
    /**
     * The largest still sizes this lens reports to apps, to show in Settings: the normal list,
     * the slower high-resolution list (CameraX uses it when asked for the most pixels, as photo
     * mode does) and the full-sensor mode some phones offer. Samsung keeps its 200 MP and
     * 50 MP modes for its own camera app, so most lenses top out at the normal size.
     */
    @OptIn(ExperimentalCamera2Interop::class)
    fun photoSizesReport(cam: Cam): String {
        val ch = runCatching { Camera2CameraInfo.from(cam.info) }.getOrNull() ?: return "unknown"
        fun mp(z: android.util.Size?) = z?.let { "${it.width}×${it.height} (${Math.round(it.width.toLong() * it.height / 1e6)} MP)" } ?: "none"
        fun best(a: Array<android.util.Size>?) = a?.maxByOrNull { it.width.toLong() * it.height }
        val map = ch.getCameraCharacteristic(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val normal = best(map?.getOutputSizes(android.graphics.ImageFormat.JPEG))
        val high = best(map?.getHighResolutionOutputSizes(android.graphics.ImageFormat.JPEG))
        val full = if (Build.VERSION.SDK_INT >= 31) best(ch.getCameraCharacteristic(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION)
            ?.getOutputSizes(android.graphics.ImageFormat.JPEG)) else null
        val sensor = ch.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
        return "normal ${mp(normal)}, high-res ${mp(high)}, full-sensor mode ${mp(full)}, sensor ${mp(sensor?.let { android.util.Size(it.width, it.height) })}"
    }
    /** The phone maker's own photo modes, shared with apps through CameraX (Samsung shares Night). */
    private var extensions: androidx.camera.extensions.ExtensionsManager? = null
    fun nightAvailable(cam: Cam) = runCatching {
        extensions?.isExtensionAvailable(cam.info.cameraSelector, androidx.camera.extensions.ExtensionMode.NIGHT) == true
    }.getOrDefault(false)
    /** Night mode runs the maker's own processing, so the live look and manual controls are set aside. */
    private var nightOn = false

    val photoFormat get() = prefs.getString("photoFormat", "best") ?: "best"
    fun setPhotoFormat(key: String) { prefs.edit().putString("photoFormat", key).apply(); if (key == "night") toast("Night merges several frames for clean low-light shots. Hold still for a moment. The live look and manual exposure are off in this mode; a baked look is still applied.", long = true); if (photoMode) bindBest() }

    fun setPhotoMode(on: Boolean) {
        if (on == photoMode) return
        photoMode = on
        prefs.edit().putBoolean("photo", on).apply()
        b.root.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        refreshModeSwitch()
        bindBest()
    }

    private fun refreshModeSwitch() {
        val on = getColor(R.color.accent1); val off = getColor(R.color.value)
        val t = SpannableString("VIDEO    PHOTO")
        t.setSpan(ForegroundColorSpan(if (photoMode) off else on), 0, 5, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        t.setSpan(ForegroundColorSpan(if (photoMode) on else off), 9, 14, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        b.mode.text = t
        b.record.setBackgroundResource(if (photoMode) R.drawable.shutter_idle else R.drawable.record_idle)
        b.record.contentDescription = if (photoMode) "Take a photo" else "Record"
        b.clips.text = if (photoMode) "PHOTOS" else "CLIPS"
    }

    fun showPhotoFormats() {
        val cam = currentCam() ?: return
        val all = photoFormats(cam)
        val items = listOf("best" to "Best (${all.first().second})") + all
        AlertDialog.Builder(this).setTitle("Photo format")
            .setSingleChoiceItems(items.map { it.second }.toTypedArray(), items.indexOfFirst { it.first == photoFormat }.coerceAtLeast(0)) { d, i ->
                d.dismiss(); setPhotoFormat(items[i].first)
            }.show()
    }

    /**
     * Photo mode: the biggest still the lens gives (its full-resolution mode where it has one),
     * captured for quality rather than speed, JPEG quality 100, Ultra HDR or RAW when chosen.
     * The 4:3 viewfinder shows the whole photo. Exposure, focus, white balance, profile and
     * the live look all carry over, since they're set on the camera, not on the recorder.
     */
    @OptIn(ExperimentalCamera2Interop::class)
    private fun bindPhoto(p: ProcessCameraProvider, cam: Cam) {
        val formats = photoFormats(cam).map { it.first }
        val want = photoFormat.takeIf { it in formats } ?: formats.first()
        val order = (listOf(want) + formats).distinct()
        bindLog.clear()
        for (fmt in order) for (full in listOf(true, false)) {
            if (tryBindPhoto(p, cam, fmt, full)) {
                if (fmt != want) toast("${photoFormats(cam).first { it.first == want }.second} didn't start on this lens, so it's ${photoFormats(cam).first { it.first == fmt }.second}.", long = true)
                return
            }
        }
        toast("Photo mode wouldn't start on this lens.", long = true)
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun tryBindPhoto(p: ProcessCameraProvider, cam: Cam, fmt: String, fullRes: Boolean): Boolean {
        val selector = ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
            .setResolutionStrategy(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY)
            .apply { if (fullRes) setAllowedResolutionMode(ResolutionSelector.PREFER_HIGHER_RESOLUTION_OVER_CAPTURE_RATE) }
            .build()
        val night = fmt == "night"
        val ext = extensions
        if (night && ext == null) return false
        val selector2 = if (night) ext!!.getExtensionEnabledCameraSelector(cam.info.cameraSelector, androidx.camera.extensions.ExtensionMode.NIGHT)
            else cam.info.cameraSelector
        val ic = ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
            .setJpegQuality(100)
            .setResolutionSelector(selector)
            .setTargetRotation(deviceDeg / 90)
            .setOutputFormat(when (fmt) {
                "night" -> ImageCapture.OUTPUT_FORMAT_JPEG
                "uhdr" -> ImageCapture.OUTPUT_FORMAT_JPEG_ULTRA_HDR
                "raw" -> ImageCapture.OUTPUT_FORMAT_RAW_JPEG
                else -> ImageCapture.OUTPUT_FORMAT_JPEG
            })
            .build()
        val previewBuilder = Preview.Builder().setResolutionSelector(
            ResolutionSelector.Builder().setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY).build()
        )
        if (!night) Camera2Interop.Extender(previewBuilder).setSessionCaptureCallback(object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                isoNow = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0
                shutterNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L
                val now = System.currentTimeMillis()
                if (now - lastReadout > 250) { lastReadout = now; ui.post { refreshReadout() } }
            }
        })
        val preview = previewBuilder.build().also {
            it.surfaceProvider = b.preview.surfaceProvider
            it.targetRotation = dispDeg / 90
        }
        previewUseCase = preview
        fun bindWith(effect: Media3Effect?) {
            val group = UseCaseGroup.Builder().addUseCase(preview).addUseCase(ic)
            effect?.let { group.addEffect(it) }
            p.unbindAll()
            camera = p.bindToLifecycle(this, selector2, group.build())
        }
        return try {
            lookEffect?.close(); lookEffect = null
            nightOn = night
            // Effects can't run alongside the maker's night processing.
            val effect = if (night) null else makeLookEffect()
            lookUnavailable = false
            try { bindWith(effect); lookEffect = effect } catch (e: Exception) {
                if (effect == null) throw e
                effect.close(); bindWith(null); lookUnavailable = true
            }
            imageCapture = ic
            videoCapture = null
            val res = ic.resolutionInfo?.resolution
            val w = res?.let { max(it.width, it.height) } ?: 4000
            val h = res?.let { min(it.width, it.height) } ?: 3000
            val label = when (fmt) { "uhdr" -> "ULTRA HDR"; "raw" -> "RAW + JPEG"; "night" -> "NIGHT"; else -> "JPEG 100" }
            active = Active(cam, QUALITIES.first(), HDR_MODES.last(), 30, w, h, 0, false, photo = label)
            focusLocked = false; aeLocked = false
            readSensorRanges(cam)
            updateSkyFrame()
            b.overlay.videoW = w; b.overlay.videoH = h; b.overlay.invalidate()
            camera?.cameraInfo?.zoomState?.removeObservers(this)
            camera?.cameraInfo?.zoomState?.observe(this) { z ->
                b.zoom.label = String.format(Locale.US, "%.1f×", z.zoomRatio)
                if (!zoomGlide.busy) { b.zoom.value = z.linearZoom; zoomGlide.jump(z.linearZoom) }
            }
            applyControls()
            refreshHud()
            refreshModeChips()
            true
        } catch (e: Exception) {
            bindLog += "Photo $fmt${if (fullRes) " full-res" else ""}: ${e.message ?: e.javaClass.simpleName}"
            false
        }
    }

    private fun photoOptions(name: String, mime: String): ImageCapture.OutputFileOptions {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, mime)
            put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/SI Camera")
        }
        return ImageCapture.OutputFileOptions.Builder(contentResolver, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values).build()
    }

    private fun takePhoto() {
        val ic = imageCapture ?: return
        if (shooting) return
        shooting = true
        val name = ClipName.make(this)
        val raw = ic.outputFormat == ImageCapture.OUTPUT_FORMAT_RAW_JPEG
        b.record.setBackgroundResource(R.drawable.shutter_busy)
        val look = liveLook; val skyOn = sky; val m = matte; val bake = bakeLook && graded
        val cb = object : ImageCapture.OnImageSavedCallback {
            var left = if (raw) 2 else 1
            override fun onCaptureStarted() {
                flashPicture()
            }
            override fun onImageSaved(out: ImageCapture.OutputFileResults) {
                val uri = out.savedUri
                val isRaw = uri != null && contentResolver.getType(uri)?.contains("dng") == true
                if (uri != null && !isRaw) {
                    lastPhoto = uri
                    if (bake) PhotoGrader.enqueue(this@MainActivity, PhotoGrader.Job(uri, name, look, skyOn, m))
                }
                if (--left == 0) done(if (raw) "Saved RAW + JPEG to Pictures › SI Camera" else "Saved to Pictures › SI Camera")
            }
            override fun onError(e: ImageCaptureException) {
                left = 0
                done("Photo failed: ${e.message ?: "error ${e.imageCaptureError}"}")
            }
            fun done(msg: String) {
                shooting = false
                b.record.setBackgroundResource(R.drawable.shutter_idle)
                toast(msg)
                refreshStorage()
            }
        }
        val exec = ContextCompat.getMainExecutor(this)
        if (raw) ic.takePicture(photoOptions(name, "image/x-adobe-dng"), photoOptions(name, "image/jpeg"), exec, cb)
        else ic.takePicture(photoOptions(name, "image/jpeg"), exec, cb)
    }

    /** A quick dark blink over the picture so you know a photo was taken (no sound). */
    private fun flashPicture() {
        val v = View(this).apply { setBackgroundColor(0xFF000000.toInt()); alpha = 0f }
        b.root.addView(v, androidx.constraintlayout.widget.ConstraintLayout.LayoutParams(b.preview.width, b.preview.height))
        v.x = b.preview.x; v.y = b.preview.y
        v.animate().alpha(0.75f).setDuration(60).withEndAction {
            v.animate().alpha(0f).setDuration(160).withEndAction { b.root.removeView(v) }.start()
        }.start()
    }

    private fun showLastPhoto() {
        val u = lastPhoto
        val i = if (u != null) Intent(Intent.ACTION_VIEW).setDataAndType(u, "image/*").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            else Intent(Intent.ACTION_VIEW, MediaStore.Images.Media.EXTERNAL_CONTENT_URI)
        runCatching { startActivity(i) }.onFailure { toast("Photos are in Pictures › SI Camera.") }
    }

    // ---------------------------------------------------------------- 8K

    private fun start8K(p: ProcessCameraProvider, cam: Cam) {
        nightOn = false
        stop8K()
        p.unbindAll(); camera = null; videoCapture = null
        lookEffect?.close(); lookEffect = null
        lookUnavailable = graded
        b.preview.visibility = View.INVISIBLE
        b.hires.visibility = View.VISIBLE
        val fps = choice.fps?.takeIf { it in listOf(24, 25, 30) } ?: 30
        val bps = targetBitrate(Q8K.w, Q8K.h, fps, false, choice.bitrate).coerceAtMost(300_000_000)
        hiRes = HiResRecorder(this, cam.id, HiResRecorder.SIZE_8K, fps, bps, b.hires, object : HiResRecorder.Listener {
            override fun onReady() { ui.post { applyControls() } }
            override fun onReadout(iso: Int, shutterNs: Long) {
                isoNow = iso; this@MainActivity.shutterNs = shutterNs
                ui.post { refreshReadout() }
            }
            override fun onError(msg: String) { ui.post { hiResStopped(); toast(msg, long = true) } }
            override fun onSaved(uri: android.net.Uri) {
                ui.post { Clips.add(this@MainActivity, uri, active?.summary ?: "8K"); toast("Saved to Movies › SI Camera"); refreshStorage()
                    if (bakeLook && graded) Baker.enqueue(this@MainActivity, uri, liveLook, sky, active?.summary ?: "8K") }
            }
        }).also {
            it.profile = Profile.of(choice.profile)
            it.mic = micDevice
            if (focusMode == FocusMode.MANUAL) it.focusDiopters = focusDiopters
            it.start()
        }
        cameraChars = runCatching { getSystemService(android.hardware.camera2.CameraManager::class.java).getCameraCharacteristics(cam.id) }.getOrNull()
        readFocusRange()
        active = Active(cam, Q8K, HDR_MODES.last(), fps, Q8K.w, Q8K.h, bps, false)
        b.overlay.videoW = Q8K.w; b.overlay.videoH = Q8K.h; b.overlay.invalidate()
        b.zoom.label = "1.0×"; b.zoom.value = 0f; zoomGlide.jump(0f)
        refreshModeChips()
        refreshHud()
        val off = mutableListOf("HDR")
        if (graded) off += "live look and sky"
        if (choice.stabilization) off += "stabilization"
        if ((choice.fps ?: 60) > 30) off += "60 fps"
        toast("8K on. Turned off for it: ${off.joinToString(", ")}.", long = true)
    }

    private fun stop8K() {
        hiRes?.close(); hiRes = null
        hiResTick?.let { ui.removeCallbacks(it) }; hiResTick = null
        b.hires.visibility = View.GONE
        b.preview.visibility = View.VISIBLE
    }

    private fun clipRotation(camId: String): Int {
        val chars = getSystemService(android.hardware.camera2.CameraManager::class.java).getCameraCharacteristics(camId)
        val sensor = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val front = chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
        return if (front) (sensor + deviceDeg) % 360 else (sensor - deviceDeg + 360) % 360
    }

    private fun hiResStarted() {
        takeStarted()
        lockRotation(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        b.record.setBackgroundResource(R.drawable.record_live)
        b.record.contentDescription = "Stop recording"
        b.timer.setBackgroundResource(R.drawable.rec_badge_live)
        setControlsEnabled(false)
        val tick = object : Runnable {
            override fun run() {
                val h = hiRes ?: return
                val s = h.elapsedMs / 1000
                b.timer.text = String.format(Locale.US, "● REC  %02d:%02d:%02d", s / 3600, (s / 60) % 60, s % 60)
                b.vu.push(MicMeter.dbfs(h.amplitude / 32767f))
                ui.postDelayed(this, 100)
            }
        }
        hiResTick = tick
        ui.post(tick)
    }

    private fun hiResStopped() {
        hiResTick?.let { ui.removeCallbacks(it) }; hiResTick = null
        takeEnded()
        lockRotation(false)
        b.record.setBackgroundResource(R.drawable.record_idle)
        b.record.contentDescription = "Record"
        b.timer.setBackgroundResource(R.drawable.rec_badge)
        b.timer.text = "00:00:00"
        b.audioMeter.progress = 0
        setControlsEnabled(true)
        ui.postDelayed({ startMic() }, 600)   // let the 8K recorder let go of the mic first
    }

    private fun attemptKey(a: Attempt) = "${a.q.name}|${a.hdr.key}|${a.fps}|${a.stab}|${a.smooth}"

    private data class Attempt(val q: QualityInfo, val hdr: HdrMode, val fps: Int, val stab: Boolean, val smooth: Boolean = false)

    /** Says what had to give so the chosen resolution could record. */
    private fun explainTradeOffs(a: Attempt) {
        val wantQ = choice.quality?.let { n -> QUALITIES.firstOrNull { it.name == n } } ?: currentCam()?.let { allQualities(it).firstOrNull() }
        val off = mutableListOf<String>()
        if (choice.stabilization && !a.stab) off += "stabilization"
        choice.hdr?.let { k -> if (k != a.hdr.key) off += HDR_MODES.firstOrNull { it.key == k }?.short ?: k }
        choice.fps?.let { f -> if (f != a.fps) off += "$f fps" }
        if (lookUnavailable && graded) off += "live look"
        val name = if (a.q.w >= 3840) "4K" else "${a.q.h}p"
        when {
            wantQ != null && QUALITIES.indexOf(a.q) > QUALITIES.indexOf(wantQ) ->
                toast("${wantQ.label} wouldn't start on this lens, so it's recording $name. Details are in Settings.", long = true)
            off.isNotEmpty() -> toast("$name on. Turned off for it: ${off.joinToString(", ")}.", long = true)
        }
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun tryBind(p: ProcessCameraProvider, cam: Cam, q: QualityInfo, hdr: HdrMode, fps: Int, wantStab: Boolean, smooth: Boolean = false): Boolean {
        val caps = capabilities(cam)
        val bps = targetBitrate(q.w, q.h, fps, hdr.key != "sdr", choice.bitrate)
        val recorder = Recorder.Builder()
            .setQualitySelector(QualitySelector.from(q.quality))
            .setTargetVideoEncodingBitRate(bps)
            .build()
        // Combinations that claimed HDR but wrote a normal (SDR) file on this phone: skip them,
        // or run them without the live look if the look was the only difference.
        val comboKey = "${cam.id}|${q.name}|${hdr.key}|$fps|$wantStab|$smooth"
        // Never leave a recorder from an earlier bind in place: it can't record once unbound.
        videoCapture = null
        val hdrBad = hdr.key != "sdr" && prefs.getBoolean("fakeHdr:$comboKey", false)
        val hdrBadWithLook = hdr.key != "sdr" && prefs.getBoolean("fakeHdr:$comboKey|fx", false)
        if (hdrBad) { bindLog += "${q.label} · ${hdr.short} · $fps fps: skipped, wrote SDR last time"; return false }
        val smoothStab = wantStab && smooth && runCatching { Preview.getPreviewCapabilities(cam.info).isStabilizationSupported }.getOrDefault(false)
        if (wantStab && smooth && !smoothStab) return false
        val stab = wantStab && !smoothStab && caps.isStabilizationSupported
        val vc = VideoCapture.Builder(recorder)
            .setDynamicRange(hdr.range)
            .setTargetFrameRate(Range(fps, fps))
            .setMirrorMode(MirrorMode.MIRROR_MODE_OFF)
            .apply { if (stab) setVideoStabilizationEnabled(true) }
            .build()
        // CameraX previews default to 4:3; ask for the video's own 16:9 so the viewfinder shows
        // exactly the recorded frame (same shape, same field of view).
        val previewBuilder = Preview.Builder().setResolutionSelector(
            androidx.camera.core.resolutionselector.ResolutionSelector.Builder()
                .setAspectRatioStrategy(androidx.camera.core.resolutionselector.AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
                .build()
        ).apply { if (smoothStab) setPreviewStabilizationEnabled(true) }
        Camera2Interop.Extender(previewBuilder).setSessionCaptureCallback(object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                isoNow = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0
                shutterNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L
                val now = System.currentTimeMillis()
                if (now - lastReadout > 250) { lastReadout = now; ui.post { refreshReadout() } }
            }
        })
        val preview = previewBuilder.build().also {
            it.surfaceProvider = b.preview.surfaceProvider
            it.targetRotation = dispDeg / 90
        }
        previewUseCase = preview
        fun bindWith(effect: Media3Effect?) {
            val group = UseCaseGroup.Builder().addUseCase(preview).addUseCase(vc)
            effect?.let { group.addEffect(it) }
            p.unbindAll()
            camera = p.bindToLifecycle(this, cam.info.cameraSelector, group.build())
        }
        return try {
            lookEffect?.close(); lookEffect = null
            nightOn = false
            val effect = if (hdrBadWithLook) null else makeLookEffect()
            lookUnavailable = hdrBadWithLook && graded
            try {
                bindWith(effect)
                lookEffect = effect
                // A live look can make CameraX share one stream between preview and video,
                // which caps the video size (often to 1080p). Quality wins: drop the live look.
                val got = vc.resolutionInfo?.resolution
                if (effect != null && got != null && max(got.width, got.height) < q.w * 0.95) {
                    effect.close(); lookEffect = null
                    bindWith(null)
                    lookUnavailable = true
                    ui.post { toast("Live look is off so you keep full ${if (q.w >= 3840) "4K" else "${q.h}p"}. It's applied when you export from Clips.", long = true) }
                }
            } catch (e: Exception) {
                if (effect == null) throw e
                // The phone can't run the look with this format: keep the quality, drop the live look.
                effect.close()
                bindWith(null)
                lookUnavailable = true
            }
            // A bind that quietly came up smaller than asked (a shared stream, a stabilization
            // limit) isn't what was chosen: try the next combination instead of settling.
            val gotRes = vc.resolutionInfo?.resolution
            if (gotRes != null && max(gotRes.width, gotRes.height) < q.w * 0.95) {
                bindLog += "${q.label} · ${hdr.short} · $fps fps: came up at ${gotRes.width}×${gotRes.height}"
                return false
            }
            videoCapture = vc
            imageCapture = null
            boundCombo = comboKey + if (lookEffect != null) "|fx" else ""
            val res = vc.resolutionInfo?.resolution
            val w = res?.let { max(it.width, it.height) } ?: q.w
            val h = res?.let { min(it.width, it.height) } ?: q.h
            active = Active(cam, q, hdr, fps, w, h, bps, stab || smoothStab)
            focusLocked = false; aeLocked = false
            readSensorRanges(cam)
            updateSkyFrame()
            b.overlay.videoW = w; b.overlay.videoH = h; b.overlay.invalidate()
            camera?.cameraInfo?.zoomState?.removeObservers(this)
            camera?.cameraInfo?.zoomState?.observe(this) { z ->
                b.zoom.label = String.format(Locale.US, "%.1f×", z.zoomRatio)
                if (!zoomGlide.busy) { b.zoom.value = z.linearZoom; zoomGlide.jump(z.linearZoom) }
            }
            applyControls()
            refreshHud()
            true
        } catch (e: Exception) {
            bindLog += "${q.label} · ${hdr.short} · $fps fps${if (smoothStab) " · smooth stabilization" else if (stab) " · stabilized" else ""}: ${e.message ?: e.javaClass.simpleName}"
            false
        }
    }

    fun applyChoice(c: Choice) {
        val onlyProfile = c.copy(profile = choice.profile) == choice
        choice = c
        if (onlyProfile) { c.save(this); applyControls(); return }
        bindBest()
    }

    // ---------------------------------------------------------------- Recording

    @SuppressLint("MissingPermission")
    private fun toggleRecording() {
        if (photoMode) { takePhoto(); return }
        // A double tap shouldn't start and instantly stop a take.
        val now = android.os.SystemClock.uptimeMillis()
        if (now - lastToggleMs < 600) return
        lastToggleMs = now
        hiRes?.let { h ->
            if (h.recording) { h.stopRecording(); hiResStopped() }
            else { mic.stop(); h.startRecording(clipRotation(active?.cam?.id ?: "0")); hiResStarted() }
            return
        }
        recording?.let {
            it.stop()
            // Safety net: if the camera never confirms the stop, free the button anyway.
            ui.postDelayed(stopWatchdog, 4000)
            return
        }
        if (rebinding) { toast("One moment, the camera is switching settings."); return }
        val vc = videoCapture ?: run { toast("Camera is restarting. Try again in a second."); bindBest(); return }
        mic.stop()   // hand the microphone to the recorder
        val name = ClipName.make(this)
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
        val rec = pending.start(ContextCompat.getMainExecutor(this)) { ev -> onRecordEvent(ev) }
        recording = rec
        // Safety net: a take the camera never starts would leave the button stuck on "stop".
        ui.postDelayed({
            if (recording === rec && !takeLive) {
                rec.close(); recording = null
                resetRecordUi()
                toast("The camera didn't start recording, so it's restarting. Press record again.", long = true)
                bindBest()
            }
        }, 4000)
    }

    private var lastToggleMs = 0L
    /** True between the camera's Start and Finalize for the current take. */
    private var takeLive = false
    /** True while bindBest is swapping use cases; record waits for it. */
    private var rebinding = false
    private val stopWatchdog = Runnable {
        val r = recording ?: return@Runnable
        r.close(); recording = null; takeLive = false
        takeEnded(); resetRecordUi()
        toast("The camera was slow to finish that take. It should still be in Clips.", long = true)
        refreshStorage()
    }

    /** Puts the record button and controls back to ready. */
    private fun resetRecordUi() {
        lockRotation(false)
        b.record.setBackgroundResource(R.drawable.record_idle)
        b.record.contentDescription = "Record"
        b.timer.setBackgroundResource(R.drawable.rec_badge)
        b.timer.text = "00:00:00"
        b.audioMeter.progress = 0
        setControlsEnabled(true)
        startMic()
    }

    private fun onRecordEvent(ev: VideoRecordEvent) {
        when (ev) {
            is VideoRecordEvent.Start -> {
                takeLive = true
                lastTimerSec = -1
                takeStarted()
                setQuickShown(false)
                lockRotation(true)
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                b.record.setBackgroundResource(R.drawable.record_live)
                b.record.contentDescription = "Stop recording"
                b.timer.setBackgroundResource(R.drawable.rec_badge_live)
                setControlsEnabled(false)
            }
            is VideoRecordEvent.Status -> {
                val s = TimeUnit.NANOSECONDS.toSeconds(ev.recordingStats.recordedDurationNanos)
                // Only when the second changes: each text change costs a layout pass.
                if (s != lastTimerSec) {
                    lastTimerSec = s
                    b.timer.text = String.format(Locale.US, "● REC  %02d:%02d:%02d", s / 3600, (s / 60) % 60, s % 60)
                }
                val amp = ev.recordingStats.audioStats.audioAmplitude
                b.vu.push(MicMeter.dbfs(amp.toFloat()))
            }
            is VideoRecordEvent.Finalize -> {
                ui.removeCallbacks(stopWatchdog)
                takeLive = false
                // A late finish from a take the safety net already closed: just keep the file.
                if (recording == null) {
                    if (!ev.hasError() || ev.outputResults.outputUri != android.net.Uri.EMPTY) Clips.add(this, ev.outputResults.outputUri, active?.summary ?: "CLIP")
                    return
                }
                recording = null
                takeEnded()
                lockRotation(false)
                b.record.setBackgroundResource(R.drawable.record_idle)
                b.record.contentDescription = "Record"
                b.timer.setBackgroundResource(R.drawable.rec_badge)
                b.timer.text = "00:00:00"
                b.audioMeter.progress = 0
                setControlsEnabled(true)
                startMic()
                // Some stops still leave a good file: full storage, a size or time limit, or the
                // camera going away (a call, the app closing). Keep those and say why it ended.
                val keeps = ev.error in setOf(VideoRecordEvent.Finalize.ERROR_NONE, VideoRecordEvent.Finalize.ERROR_SOURCE_INACTIVE,
                    VideoRecordEvent.Finalize.ERROR_INSUFFICIENT_STORAGE, VideoRecordEvent.Finalize.ERROR_FILE_SIZE_LIMIT_REACHED,
                    VideoRecordEvent.Finalize.ERROR_DURATION_LIMIT_REACHED) && ev.outputResults.outputUri != android.net.Uri.EMPTY
                if (!keeps) {
                    toast("Recording stopped: ${ev.cause?.message ?: "error ${ev.error}"}", long = true)
                } else {
                    if (ev.error == VideoRecordEvent.Finalize.ERROR_INSUFFICIENT_STORAGE) toast("Storage is full, so the clip ended there. It's saved.", long = true)
                    Clips.add(this, ev.outputResults.outputUri, active?.summary ?: "CLIP")
                    checkHdr(ev.outputResults.outputUri)
                    if (ev.error != VideoRecordEvent.Finalize.ERROR_INSUFFICIENT_STORAGE) toast("Saved to Movies › SI Camera")
                    if (bakeLook && graded) Baker.enqueue(this, ev.outputResults.outputUri, liveLook, sky, active?.summary ?: "CLIP")
                }
                refreshStorage()
            }
            else -> {}
        }
    }

    /**
     * Reads the saved file back to see whether it really is HDR (10-bit with an HLG or PQ
     * transfer). If the camera claimed HDR but wrote a normal file, say so, mark that
     * combination, and rebind so the next take uses one that truly records HDR.
     */
    private fun checkHdr(uri: android.net.Uri) {
        val a = active ?: return
        if (a.hdr.key == "sdr" || a.photo != null) return
        val combo = boundCombo
        Thread {
            val got = fileColour(uri)
            ui.post {
                when {
                    got == null -> {}
                    got.hdr -> toast("Saved · ${got.label} confirmed")
                    else -> {
                        prefs.edit().putBoolean("fakeHdr:$combo", true).apply()
                        toast("That take came out ${got.label}, not HDR. This phone won't give real HDR with these settings, so the next take uses a combination that does.", long = true)
                        if (recording == null) bindBest()
                    }
                }
            }
        }.start()
    }

    private class FileColour(val hdr: Boolean, val label: String)

    private fun fileColour(uri: android.net.Uri): FileColour? = runCatching {
        val ex = android.media.MediaExtractor()
        try {
            ex.setDataSource(this, uri, null)
            for (i in 0 until ex.trackCount) {
                val f = ex.getTrackFormat(i)
                val mime = f.getString(android.media.MediaFormat.KEY_MIME) ?: continue
                if (!mime.startsWith("video/")) continue
                val transfer = if (f.containsKey(android.media.MediaFormat.KEY_COLOR_TRANSFER)) f.getInteger(android.media.MediaFormat.KEY_COLOR_TRANSFER) else -1
                val profile = if (f.containsKey(android.media.MediaFormat.KEY_PROFILE)) f.getInteger(android.media.MediaFormat.KEY_PROFILE) else -1
                val tenBit = mime == android.media.MediaFormat.MIMETYPE_VIDEO_HEVC &&
                    profile in setOf(android.media.MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10,
                        android.media.MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10,
                        android.media.MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus) ||
                    mime == android.media.MediaFormat.MIMETYPE_VIDEO_DOLBY_VISION
                return@runCatching when (transfer) {
                    android.media.MediaFormat.COLOR_TRANSFER_HLG -> FileColour(true, "HDR HLG${if (tenBit) " 10-bit" else ""}")
                    android.media.MediaFormat.COLOR_TRANSFER_ST2084 -> FileColour(true, "HDR10 (PQ)${if (tenBit) " 10-bit" else ""}")
                    -1 -> if (tenBit) FileColour(true, "10-bit HDR") else FileColour(false, "normal 8-bit video (SDR)")
                    else -> FileColour(false, "normal video (SDR)")
                }
            }
            null
        } finally { ex.release() }
    }.getOrNull()

    private fun setControlsEnabled(on: Boolean) {
        b.settings.isEnabled = on
        b.settings.alpha = if (on) 1f else 0.4f
        b.clips.isEnabled = on
        b.clips.alpha = if (on) 1f else 0.4f
        for (i in 0 until b.lenses.childCount) b.lenses.getChildAt(i).isEnabled = on
        b.mode.isEnabled = on
        b.mode.alpha = if (on) 1f else 0.4f
    }

    // ---------------------------------------------------------------- Focus

    @SuppressLint("ClickableViewAccessibility")
    private fun setupFocusGestures() {
        val detector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true
            override fun onSingleTapUp(e: MotionEvent): Boolean {
                when (focusMode) {
                    FocusMode.MANUAL -> toast("Manual focus: drag the slider on the left. Change it with the FOCUS button.")
                    FocusMode.TAP_LOCK -> if (focusLocked) unlockFocus() else focus(e.x, e.y, lock = true)
                    FocusMode.AUTO -> focus(e.x, e.y, lock = false)
                }
                return true
            }
            override fun onLongPress(e: MotionEvent) { if (focusMode != FocusMode.MANUAL) focus(e.x, e.y, lock = true) }
            override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
                // The screen turns with the phone, so "up" is the screen's up.
                if (abs(vx) > abs(vy) * 1.5f && abs(vx) > 900) {
                    // Sideways swipe: photo ↔ video, like most camera apps.
                    if (recording == null && hiRes?.recording != true) setPhotoMode(!photoMode)
                    return true
                }
                if (abs(vy) < abs(vx) * 1.5f || abs(vy) < 900) return false
                setControlsHidden(vy < 0)
                return true
            }
        })
        // Pinch to zoom, as in any camera app; the zoom slider follows.
        val pinch = android.view.ScaleGestureDetector(this, object : android.view.ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: android.view.ScaleGestureDetector): Boolean {
                val h = hiRes
                if (h != null) {
                    h.zoomRatio = (h.zoomRatio * d.scaleFactor).coerceIn(h.zoomRange.lower, h.zoomRange.upper)
                    b.zoom.label = String.format(Locale.US, "%.1f×", h.zoomRatio)
                    val lo = h.zoomRange.lower; val hi = h.zoomRange.upper
                    if (hi > lo) b.zoom.value = (Math.log((h.zoomRatio / lo).toDouble()) / Math.log((hi / lo).toDouble())).toFloat()
                    zoomGlide.jump(b.zoom.value)
                    h.repeat()
                } else {
                    val z = camera?.cameraInfo?.zoomState?.value ?: return true
                    if (zoomGlide.running) zoomGlide.jump(z.linearZoom)
                    camera?.cameraControl?.setZoomRatio((z.zoomRatio * d.scaleFactor).coerceIn(z.minZoomRatio, z.maxZoomRatio))
                }
                return true
            }
        })
        b.preview.setOnTouchListener { _, e ->
            pinch.onTouchEvent(e)
            if (pinch.isInProgress || e.pointerCount > 1) true else detector.onTouchEvent(e)
        }
    }

    private fun focus(x: Float, y: Float, lock: Boolean) {
        val cam = camera ?: return
        val point = b.preview.meteringPointFactory.createPoint(x, y)
        val action = FocusMeteringAction.Builder(point).apply { if (lock) disableAutoCancel() }.build()
        aeLocked = false; pushOptions()
        val f = cam.cameraControl.startFocusAndMetering(action)
        focusLocked = lock
        // Lock exposure once the camera has metered the tapped spot.
        if (lock) f.addListener({ if (focusLocked) { aeLocked = true; pushOptions() } }, ContextCompat.getMainExecutor(this))
        b.focusRing.apply {
            translationX = b.preview.left + x - width / 2f; translationY = b.preview.top + y - height / 2f
            background.setTint(getColor(if (lock) R.color.gold else R.color.cyan))
            visibility = View.VISIBLE
        }
        ui.removeCallbacksAndMessages("ring")
        ui.postDelayed({ b.focusRing.visibility = View.GONE }, "ring", 1200)
        refreshHud()
        refreshModeChips()
        if (lock) toast(if (focusMode == FocusMode.TAP_LOCK) "Focus and exposure locked. Tap again to unlock." else "Focus and exposure locked. Tap anywhere to unlock.")
    }

    private fun unlockFocus() {
        camera?.cameraControl?.cancelFocusAndMetering()
        focusLocked = false
        if (aeLocked && !aeLockedForTake) { aeLocked = false; pushOptions() }
        refreshHud()
        refreshModeChips()
        toast("Focus unlocked.")
    }

    private fun readFocusRange() {
        val ch = cameraChars
        minFocusDiopters = ch?.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        focusCalibrated = ch?.get(CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION) !=
            CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_UNCALIBRATED
        val caps = ch?.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
        if (CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR !in caps) minFocusDiopters = 0f
        if (minFocusDiopters <= 0f && focusMode == FocusMode.MANUAL) focusMode = FocusMode.AUTO
        b.focus.visibility = if (focusMode == FocusMode.MANUAL) View.VISIBLE else View.GONE
    }

    private fun setFocusMode(m: FocusMode) {
        if (m == FocusMode.MANUAL && minFocusDiopters <= 0f) { toast("This lens doesn't allow manual focus."); return }
        if (focusLocked) { camera?.cameraControl?.cancelFocusAndMetering(); focusLocked = false; aeLocked = false; pushOptions() }
        focusMode = m
        prefs.edit().putString("focus", m.name).apply()
        b.focus.visibility = if (m == FocusMode.MANUAL) View.VISIBLE else View.GONE
        b.focus.value = focusTarget
        refreshFocusLabel()
        applyControls()
        refreshHud()
    }

    private fun refreshFocusLabel() {
        val d = focusDiopters
        b.focus.label = when {
            d < 0.02f -> "∞"
            !focusCalibrated -> "${Math.round(focusNow * 100)}%"
            1 / d >= 10 -> "${Math.round(1 / d)}m"
            1 / d >= 1 -> String.format(Locale.US, "%.1fm", 1 / d)
            else -> "${Math.round(100 / d)}cm"
        }
    }

    // ---------------------------------------------------------------- HUD

    fun refreshHud() {
        val a = active ?: return
        // One slim line; the chevron says the setting cells are tucked away under it.
        b.summary.text = (if (a.photo != null) "PHOTO  ${a.megapixels} MP  ${a.photo}" else a.summary.replace(" · ", "  ")) +
            (if (focusLocked) "  LOCK" else "") + if (quickShown) "  ▴" else "  ▾"
        b.timer.text = if (a.photo != null) "● PHOTO" else if (recording == null && hiRes?.recording != true) "00:00:00" else b.timer.text
        b.lenses.removeAllViews()
        if (cams.size > 1) {
            for (c in cams) {
                val on = c.id == a.cam.id
                val tv = TextView(this).apply {
                    text = c.badge
                    textSize = 10f
                    typeface = SiType.semi(this@MainActivity)
                    setTextColor(getColor(if (on) R.color.navy_text else R.color.label))
                    setBackgroundResource(if (on) R.drawable.pill_on else R.drawable.pill_off)
                    val px = (8 * resources.displayMetrics.density).toInt()
                    setPadding(px, px * 2 / 3, px, px * 2 / 3)
                    setOnClickListener { if (recording == null) applyChoice(choice.copy(cameraId = c.id, quality = null, fps = null)) }
                }
                val gap = (8 * resources.displayMetrics.density).toInt()
                val lp = android.widget.LinearLayout.LayoutParams(-2, -2).apply { marginEnd = gap * 3 / 4 }
                b.lenses.addView(tv, lp)
            }
        }
        refreshStorage()
    }

    private fun refreshStorage() {
        val a = active ?: return
        val free = StatFs(Environment.getExternalStorageDirectory().path).availableBytes.toDouble()
        b.minutes.visibility = View.VISIBLE
        if (a.photo != null) {
            // Rough size per still: about 0.45 bytes a pixel for JPEG 100, 2 a pixel with RAW.
            val per = a.width.toDouble() * a.height * (if (a.photo.contains("RAW")) 2.45 else 0.45)
            val n = (free / per).toLong()
            val batt = (getSystemService(BATTERY_SERVICE) as BatteryManager).getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            val left = if (n >= 10_000) "9999+" else "$n"
            b.minutes.text = if (batt in 0..100) "$left shots · $batt%" else "$left shots"
            b.minutes.setTextColor(getColor(when { n < 20 -> R.color.error; n < 100 -> R.color.warn; else -> R.color.value }))
            return
        }
        val mins = free / 1_000_000 / a.megabytesPerMinute
        val left = when {
            mins >= 600 -> "10h+"
            mins >= 60 -> String.format(Locale.US, "%dh %02dm", (mins / 60).toInt(), (mins % 60).toInt())
            else -> "${mins.toInt()} min"
        }
        val batt = (getSystemService(BATTERY_SERVICE) as BatteryManager).getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        b.minutes.text = if (batt in 0..100) "$left · $batt%" else left
        b.minutes.setTextColor(getColor(when { mins < 5 -> R.color.error; mins < 20 -> R.color.warn; else -> R.color.value }))
    }

    private fun watchThermal() {
        val pm = getSystemService(PowerManager::class.java) ?: return
        pm.addThermalStatusListener(ContextCompat.getMainExecutor(this)) { status ->
            if (status >= PowerManager.THERMAL_STATUS_SEVERE) toast("The phone is too hot: it may lower quality or stop recording.", long = true)
            else if (status >= PowerManager.THERMAL_STATUS_MODERATE) toast("The phone is getting hot.")
        }
    }

    // ---------------------------------------------------------------- Live controls

    private fun setupControls() {
        expMode = runCatching { ExpMode.valueOf(prefs.getString("exp", "AUTO")!!) }.getOrDefault(ExpMode.AUTO)
        wb = runCatching { Wb.valueOf(prefs.getString("wb", "AUTO")!!) }.getOrDefault(Wb.AUTO)
        b.overlay.center = prefs.getBoolean("ovCenter", true)
        b.overlay.thirds = prefs.getBoolean("ovThirds", true)
        b.overlay.safe = prefs.getBoolean("ovSafe", false)
        b.overlay.level = prefs.getBoolean("ovLevel", true)

        b.exposure.vertical = true
        b.exposure.onChange = { v -> expValue = v; applyControls() }
        b.exposure.onReset = { expValue = 0.5f; b.exposure.value = 0.5f; applyControls() }
        b.zoom.vertical = false
        // The slider sets where zoom is heading; zoomGlide eases the lens there.
        b.zoom.onChange = { v -> zoomGlide.to(v) }
        b.zoom.onReset = {
            val h = hiRes
            val t = if (h != null) {
                val lo = h.zoomRange.lower; val hi = h.zoomRange.upper
                if (hi > lo) (Math.log((1f / lo).toDouble()) / Math.log((hi / lo).toDouble())).toFloat() else 0f
            } else {
                val z = camera?.cameraInfo?.zoomState?.value
                if (z != null && z.maxZoomRatio > z.minZoomRatio)
                    ((1f / z.minZoomRatio - 1f) / (1f / z.minZoomRatio - 1f / z.maxZoomRatio)).coerceIn(0f, 1f) else 0f
            }
            b.zoom.value = t
            zoomGlide.to(t)
        }

        b.expMode.setOnClickListener {
            val modes = ExpMode.entries
            AlertDialog.Builder(this).setTitle("Exposure")
                .setSingleChoiceItems(modes.map { it.label }.toTypedArray(), modes.indexOf(expMode)) { d, i ->
                    d.dismiss()
                    if (modes[i] != ExpMode.AUTO && !manualSensor) { toast("This camera doesn't allow manual ISO and shutter."); return@setSingleChoiceItems }
                    setExpMode(modes[i])
                }.show()
        }
        b.wbMode.setOnClickListener {
            val all = Wb.entries
            AlertDialog.Builder(this).setTitle("White balance")
                .setSingleChoiceItems(all.map { it.label }.toTypedArray(), all.indexOf(wb)) { d, i ->
                    d.dismiss(); wb = all[i]; prefs.edit().putString("wb", wb.name).apply(); applyControls()
                }.show()
        }
        b.guides.setOnClickListener { showAssists() }
        b.resMode.setOnClickListener { showResolutions() }
        // Long press on the top line opens Settings, as a tap used to.
        b.summary.setOnLongClickListener { if (recording == null && hiRes?.recording != true) SettingsSheet(this).show(); true }
        assists = Assists(
            zebra = prefs.getInt("zebra", 0), falseColour = prefs.getBoolean("falseColour", false),
            peaking = prefs.getBoolean("peaking", false), scope = prefs.getInt("scope", 0),
            desqueeze = prefs.getFloat("desqueeze", 1f),
        )
        b.scope.mode = assists.scope
        applyDesqueeze()
        focusMode = runCatching { FocusMode.valueOf(prefs.getString("focus", "AUTO")!!) }.getOrDefault(FocusMode.AUTO)
        focusTarget = prefs.getFloat("focusPos", 0f); focusNow = focusTarget
        b.focus.vertical = true
        b.focus.value = focusTarget
        b.focus.onChange = { v ->
            focusTarget = v
            prefs.edit().putFloat("focusPos", v).apply()
            ui.removeCallbacks(focusPull); ui.post(focusPull)
        }
        b.focus.onReset = { b.focus.value = 0f; b.focus.onChange?.invoke(0f) }
        refreshFocusLabel()
        b.focusMode.setOnClickListener {
            val modes = FocusMode.entries
            AlertDialog.Builder(this).setTitle("Focus")
                .setSingleChoiceItems(modes.map { it.label }.toTypedArray(), modes.indexOf(focusMode)) { d, i ->
                    d.dismiss(); setFocusMode(modes[i])
                }.show()
        }
        b.vu.setOnClickListener { if (recording == null && hiRes?.recording != true) showMics() }
        restoreMic()
        b.clips.setOnClickListener { if (photoMode) showLastPhoto() else showClips() }
        photoMode = prefs.getBoolean("photo", false)
        b.mode.setOnClickListener { if (recording == null && hiRes?.recording != true) setPhotoMode(!photoMode) }
        b.mode.setOnLongClickListener { if (photoMode) { showPhotoFormats(); true } else false }
        refreshModeSwitch()
        PhotoGrader.onStatus = { msg -> toast(msg) }
        // Finish any graded copies Android cut short last time.
        JobStore.resume(this)
        // 48 dp tap areas for the small cells and buttons, without making them look bigger.
        TouchTargets.install(b.topPanel) { (0 until b.quick.childCount).map { b.quick.getChildAt(it) } + listOf(b.summary, b.vu) }
        TouchTargets.install(b.bottomPanel) { listOf(b.clips, b.settings, b.mode) + (0 until b.lenses.childCount).map { b.lenses.getChildAt(it) } }
        liveLook = runCatching { Look.valueOf(prefs.getString("look", "NATURAL")!!) }.getOrDefault(Look.NATURAL)
        bakeLook = prefs.getBoolean("bakeLook", false)
        sky = prefs.getBoolean("sky", false)
        b.lookMode.setOnClickListener { if (recording == null) showLooks() }
        b.sky.setOnClickListener {
            if (recording != null) return@setOnClickListener
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            setSky(!sky)
        }
        b.readout.setOnClickListener { b.expMode.performClick() }
        refreshModeChips()
    }

    private fun setExpMode(m: ExpMode) {
        // Carry the current brightness into the new mode so the picture doesn't jump.
        val iso = isoRange; val exp = expRange; val fps = active?.fps ?: 30
        if (iso != null && exp != null && isoNow > 0 && shutterNs > 0) {
            val maxExp = minOf(exp.upper, 1_000_000_000L / fps)
            when (m) {
                ExpMode.NATIVE -> expValue = logPos(shutterNs.toDouble() * isoNow / iso.lower, exp.lower.toDouble(), maxExp.toDouble())
                ExpMode.S180 -> expValue = logPos(isoNow.toDouble() * shutterNs / (1e9 / (2 * fps)), iso.lower.toDouble(), iso.upper.toDouble())
                ExpMode.S180A -> { expValue = 0.5f; autoIso = (isoNow.toDouble() * shutterNs / (1e9 / (2 * fps))).toInt().coerceIn(iso.lower, iso.upper) }
                ExpMode.AUTO -> expValue = 0.5f
            }
        } else expValue = 0.5f
        expMode = m
        prefs.edit().putString("exp", m.name).apply()
        b.exposure.value = expValue
        applyControls()
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun readSensorRanges(cam: Cam) {
        val c2 = Camera2CameraInfo.from(cam.info)
        isoRange = c2.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        expRange = c2.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        val caps = c2.getCameraCharacteristic(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
        manualSensor = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR) && isoRange != null && expRange != null
        if (!manualSensor && expMode != ExpMode.AUTO) { expMode = ExpMode.AUTO; expValue = 0.5f }
        cameraChars = runCatching { getSystemService(android.hardware.camera2.CameraManager::class.java).getCameraCharacteristics(cam.id) }.getOrNull()
        lastEvIndex = Int.MIN_VALUE
        autoIso = 0
        readFocusRange()
    }

    private fun applyControls() {
        pushOptions()
        refreshModeChips()
        refreshReadout()
    }

    /** Sends exposure, white balance, focus and profile to the camera. Cheap enough to call
     *  every frame of a focus pull. */
    @OptIn(ExperimentalCamera2Interop::class)
    private fun pushOptions() {
        val profile = Profile.of(choice.profile)
        hiRes?.let { h ->
            // 8K runs auto exposure with the slider as exposure compensation.
            h.awbMode = wb.mode; h.awbLock = wb == Wb.LOCK; h.aeLock = aeLocked
            h.evIndex = Math.round(h.evRange.lower + expValue * (h.evRange.upper - h.evRange.lower))
            h.focusDiopters = if (focusMode == FocusMode.MANUAL) focusDiopters else null
            h.profile = profile
            h.repeat()
            return
        }
        val cam = camera ?: return
        if (nightOn) return   // the maker's night processing sets exposure itself
        val fps = active?.fps ?: 30
        val o = CaptureRequestOptions.Builder()
        o.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE, wb.mode)
        o.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_LOCK, wb == Wb.LOCK)
        val iso = isoRange; val exp = expRange
        if (expMode == ExpMode.AUTO || iso == null || exp == null) {
            o.setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            // A tap lock really holds exposure, so brightness doesn't pump as the scene changes.
            o.setCaptureRequestOption(CaptureRequest.CONTROL_AE_LOCK, aeLocked)
            val st = cam.cameraInfo.exposureState
            if (st.isExposureCompensationSupported) {
                val r = st.exposureCompensationRange
                val idx = Math.round(r.lower + expValue * (r.upper - r.lower))
                if (idx != lastEvIndex) { lastEvIndex = idx; cam.cameraControl.setExposureCompensationIndex(idx) }
            }
        } else {
            val frame = 1_000_000_000L / fps
            val maxExp = minOf(exp.upper, frame)
            o.setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            o.setCaptureRequestOption(CaptureRequest.SENSOR_FRAME_DURATION, frame)
            when (expMode) {
                ExpMode.NATIVE -> {
                    o.setCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY, iso.lower)
                    o.setCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME, logLerp(exp.lower.toDouble(), maxExp.toDouble(), expValue).toLong())
                }
                ExpMode.S180A -> {
                    o.setCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME, (frame / 2).coerceIn(exp.lower, maxExp))
                    if (autoIso <= 0) autoIso = (isoNow.takeIf { it > 0 } ?: iso.lower)
                    o.setCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY, autoIso.coerceIn(iso.lower, iso.upper))
                }
                else -> {
                    o.setCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME, (frame / 2).coerceIn(exp.lower, maxExp))
                    o.setCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY, logLerp(iso.lower.toDouble(), iso.upper.toDouble(), expValue).toInt())
                }
            }
        }
        if (focusMode == FocusMode.MANUAL && minFocusDiopters > 0f) {
            o.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            o.setCaptureRequestOption(CaptureRequest.LENS_FOCUS_DISTANCE, focusDiopters)
        }
        val ch = cameraChars
        if (ch != null) applyProfile(profile, { k -> ch.get(k) }, sdr = active?.hdr?.key == "sdr", out = object : ReqSetter {
            override fun <T : Any> set(key: CaptureRequest.Key<T>, value: T) { o.setCaptureRequestOption(key, value) }
        }, still = imageCapture != null)
        // Android 14+: apply each zoom step in the very next frame, with crop, lens choice and
        // 3A moving together. Without it a zoom in motion can show frames from mixed settings.
        if (ch != null && zoomOverrideOk(ch))
            o.setCaptureRequestOption(CaptureRequest.CONTROL_SETTINGS_OVERRIDE, CaptureRequest.CONTROL_SETTINGS_OVERRIDE_ZOOM)
        Camera2CameraControl.from(cam.cameraControl).setCaptureRequestOptions(o.build())
    }

    /** 180° lock with auto ISO: nudges ISO so the centre-weighted level meets the slider's target. */
    private fun autoIsoStep(meanLinear: Float) {
        if (expMode != ExpMode.S180A || hiRes != null || !manualSensor) return
        val iso = isoRange ?: return
        val target = 0.18f * 2f.pow((expValue - 0.5f) * 4f)
        val cur = if (autoIso > 0) autoIso else isoNow.takeIf { it > 0 } ?: return
        val ratio = (target / max(meanLinear, 1e-4f)).coerceIn(0.5f, 2f)
        val next = (cur * ratio.pow(0.6f)).toInt().coerceIn(iso.lower, iso.upper)
        if (abs(next - cur) > cur * 0.04f) { autoIso = next; pushOptions() }
    }

    private fun refreshModeChips() {
        refreshExpCell()
        b.focusMode.text = cell("FOCUS", if (focusLocked && focusMode != FocusMode.MANUAL) "LOCKED" else focusMode.short,
            if (focusMode == FocusMode.MANUAL || focusLocked) R.color.accent1 else R.color.label)
        b.wbMode.text = cell("WHITE BAL", wb.short)
        val lookName = (if (liveLook == Look.NATURAL) (if (matte > 0f) "" else "OFF") else liveLook.label.uppercase()) +
            (if (matte > 0f) (if (liveLook == Look.NATURAL) "MATTE" else " +M") else "")
        b.lookMode.text = when {
            lookUnavailable && graded -> cell("LOOK ⚠ NOT LIVE", lookName, R.color.warn)
            bakeLook && (liveLook != Look.NATURAL || matte > 0f) -> cell("LOOK ● BAKED", lookName, R.color.accent1)
            else -> cell("LOOK", lookName, if (liveLook == Look.NATURAL && matte <= 0f) R.color.label else R.color.accent1)
        }
        b.sky.text = cell("SKY", if (sky) "ON" else "OFF", if (sky) R.color.accent1 else R.color.label)
        val on = listOf(b.overlay.center, b.overlay.thirds, b.overlay.safe, b.overlay.level).count { it } +
            listOf(assists.zebra > 0, assists.falseColour, assists.peaking, assists.scope > 0, assists.desqueeze > 1f).count { it }
        b.guides.text = cell("ASSIST", if (on == 0) "OFF" else "$on ON")
        val a = active
        b.resMode.text = when {
            a == null -> cell("RES", "…")
            a.photo != null -> cell("PHOTO", "${a.megapixels} MP")
            else -> cell("RES", "${if (a.width >= 7680) "8K" else if (a.width >= 3840) "4K" else "${min(a.width, a.height)}p"} ${a.fps}",
                if (a.width >= 3840) R.color.accent1 else R.color.label)
        }
        b.exposure.value = expValue
    }

    /** Resolution straight from the camera screen: every size this lens records, best first. */
    private fun showResolutions() {
        if (recording != null || hiRes?.recording == true) return
        if (photoMode) { showPhotoFormats(); return }
        val cam = currentCam() ?: return
        val qs = (if (HiResRecorder.supports8K(this, cam.id)) listOf(Q8K) else emptyList()) + allQualities(cam)
        val items = listOf("Best") + qs.map { it.label }
        val now = choice.quality?.let { n -> qs.indexOfFirst { it.name == n } + 1 } ?: 0
        AlertDialog.Builder(this).setTitle("Resolution")
            .setSingleChoiceItems(items.toTypedArray(), now) { d, i ->
                d.dismiss(); applyChoice(choice.copy(quality = if (i == 0) null else qs[i - 1].name))
            }.setNeutralButton("More settings") { _, _ -> SettingsSheet(this).show() }.show()
    }

    private fun refreshReadout() {
        refreshExpCell()
        b.exposure.label = when (expMode) {
            ExpMode.AUTO -> {
                val st = camera?.cameraInfo?.exposureState
                if (st != null && st.isExposureCompensationSupported) {
                    val ev = st.exposureCompensationIndex * st.exposureCompensationStep.toFloat()
                    String.format(Locale.US, "EV %+.1f", ev)
                } else "EV"
            }
            ExpMode.NATIVE -> if (shutterNs > 0) "1/${Math.round(1e9 / shutterNs)}" else "SHUTTER"
            ExpMode.S180 -> "ISO $isoNow"
            ExpMode.S180A -> String.format(Locale.US, "EV %+.1f", (expValue - 0.5f) * 4f)
        }
    }

    /** One cell for exposure: the mode on top, live ISO and shutter underneath. */
    private fun refreshExpCell() {
        val live = if (isoNow > 0 && shutterNs > 0) "$isoNow 1/${Math.round(1e9 / shutterNs)}" else "--"
        b.expMode.text = cell("EXP · ${expMode.short}", live, if (expMode == ExpMode.AUTO) R.color.label else R.color.accent1)
    }

    private val matte get() = Matte.density(Matte.level(this))
    private val graded get() = liveLook != Look.NATURAL || sky || matte > 0f

    /** Camera buffers come in the sensor's orientation; the screen is portrait. */
    private fun updateSkyFrame() {
        val info = camera?.cameraInfo ?: return
        val sensor = info.sensorRotationDegrees
        val front = info.lensFacing == CameraSelector.LENS_FACING_FRONT
        skyFrame.rawRotation = if (front) (sensor + deviceDeg) % 360 else (sensor - deviceDeg + 360) % 360
        // Turned frames come upright for the phone held upright (the camera's rotation, not the
        // screen's), so the turn that matters is the phone's own, whichever way the screen faces.
        skyFrame.turnedRotation = (360 - deviceDeg) % 360
    }

    private fun makeLookEffect(): Media3Effect? {
        if (!graded) return null
        // Viewfinder only: a live effect on the recording isn't reliable on phones (and can cost
        // resolution). "Record with the look" grades each clip right after it's saved (Baker).
        val targets = CameraEffect.PREVIEW
        return Media3Effect(this, targets, ContextCompat.getMainExecutor(this)) { t ->
            lookUnavailable = true; refreshModeChips()
            toast("Live look stopped: ${t.message}", long = true)
        }.also { it.setEffects(listOf(LookEffect(liveLook, sky, skyFrame, matte))) }
    }

    private fun setSky(on: Boolean) = setGrade(liveLook, bakeLook, on)

    /** Matte border: 0 off, 1 soft, 2 deep. Shared with Clips and export. */
    fun setMatte(level: Int) {
        val was = graded
        Matte.setLevel(this, level)
        if (was != graded || (graded && lookEffect == null)) bindBest()
        else lookEffect?.setEffects(listOf(LookEffect(liveLook, sky, skyFrame, matte)))
        refreshModeChips()
        if (level > 0 && !bakeLook) toast("Matte ${Matte.LABELS[level]} shows live. Turn on \"Record with the look\" in LOOK to put it in clips and photos too.", long = true)
    }
    private fun setLook(look: Look, bake: Boolean) = setGrade(look, bake, sky)

    private fun setGrade(look: Look, bake: Boolean, skyOn: Boolean) {
        val wasGraded = graded
        val bakeChanged = bake != bakeLook
        liveLook = look; bakeLook = bake; sky = skyOn
        val rebind = wasGraded != graded || (graded && lookEffect == null)
        prefs.edit().putString("look", look.name).putBoolean("bakeLook", bake).putBoolean("sky", skyOn).apply()
        if (rebind) bindBest() else lookEffect?.setEffects(listOf(LookEffect(look, skyOn, skyFrame, matte)))
        refreshModeChips()
        refreshHud()
        if (lookUnavailable && graded) toast("Showing this look live would lower the resolution, so the preview stays clean at full quality. The look is still applied when you export from Clips.", long = true)
    }

    private fun showLooks() {
        val looks = Look.entries
        val ml = Matte.level(this)
        val items = looks.map { "${it.label}: ${it.blurb}" } + listOf(
            if (bakeLook) "✓ Record with the look, sky and matte (on: each clip and photo also gets a graded copy)" else "Record with the look, sky and matte (off: clips and photos stay clean)",
            "Matte border: ${Matte.LABELS[ml]} (tap for ${Matte.LABELS[(ml + 1) % 3]})")
        AlertDialog.Builder(this).setTitle("Look")
            .setSingleChoiceItems(items.toTypedArray(), looks.indexOf(liveLook)) { d, i ->
                d.dismiss()
                when {
                    i < looks.size -> setLook(looks[i], bakeLook)
                    i == looks.size -> setLook(liveLook, !bakeLook)
                    else -> setMatte((ml + 1) % 3)
                }
            }.show()
    }

    // ---------------------------------------------------------------- Orientation

    private val isLandscape get() = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        previewUseCase?.targetRotation = dispDeg / 90
        applyOrientationLayout()
        updateSkyFrame()
        if (assists.desqueeze > 1f) applyDesqueeze()
        b.assist.show(null)
        // The direct-to-screen viewfinder keeps its old shape across a turn the activity handles
        // itself, which stretches the picture. Once the new layout is in, give the camera a
        // fresh surface so it's drawn the right shape and way up again.
        if (b.preview.implementationMode == androidx.camera.view.PreviewView.ImplementationMode.PERFORMANCE) {
            b.preview.post {
                val p = previewUseCase ?: return@post
                p.surfaceProvider = null
                p.surfaceProvider = b.preview.surfaceProvider
            }
        }
    }

    /** The screen follows the phone between takes; during a take it stays put. */
    private var rotationLocked = false

    private fun lockRotation(lock: Boolean) {
        rotationLocked = lock
        if (!lock) followPhone()
    }

    /** Turns the screen to match the phone from our own sensor reading, so it works even with
     *  the phone's auto-rotate switched off (as many people keep it). Upside down is ignored. */
    private fun followPhone() {
        if (rotationLocked || recording != null || hiRes?.recording == true) return
        val want = when (deviceDeg) {
            90 -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            270 -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE
            180 -> return
            else -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
        if (requestedOrientation != want) requestedOrientation = want
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private val cellWeights by lazy { (0 until b.quick.childCount).map { (b.quick.getChildAt(it).layoutParams as android.widget.LinearLayout.LayoutParams).weight } }

    /**
     * The menus stay along the top and bottom of the screen the way it's being held. Landscape
     * uses slimmer bars: the info strip gets thinner and the record controls go into one row
     * (clips, lenses, record, zoom, settings), so the middle of the frame stays clear.
     */
    private fun applyOrientationLayout() {
        val land = isLandscape
        cellWeights
        val vis = (0 until b.root.childCount).map { b.root.getChildAt(it) }.associateWith { it.visibility }
        val bvis = (0 until b.bottomPanel.childCount).map { b.bottomPanel.getChildAt(it) }.associateWith { it.visibility }
        if (!land) {
            portraitRoot.applyTo(b.root)
            portraitBottom.applyTo(b.bottomPanel)
        } else {
            val P = ConstraintSet.PARENT_ID
            val cs = ConstraintSet().apply { clone(portraitRoot) }
            cs.constrainHeight(R.id.exposure, dp(180))
            cs.constrainHeight(R.id.focus, dp(180))
            cs.applyTo(b.root)

            val bs = ConstraintSet().apply { clone(portraitBottom) }
            for (id in listOf(R.id.record, R.id.clips, R.id.settings, R.id.lenses, R.id.zoom, R.id.mode)) bs.clear(id)
            bs.constrainWidth(R.id.record, dp(58)); bs.constrainHeight(R.id.record, dp(58))
            bs.centerHorizontally(R.id.record, P)
            bs.connect(R.id.record, ConstraintSet.TOP, P, ConstraintSet.TOP)
            // The VIDEO / PHOTO switch sits just under the shutter.
            bs.constrainWidth(R.id.mode, ConstraintSet.WRAP_CONTENT); bs.constrainHeight(R.id.mode, ConstraintSet.WRAP_CONTENT)
            bs.centerHorizontally(R.id.mode, P)
            bs.connect(R.id.mode, ConstraintSet.TOP, R.id.record, ConstraintSet.BOTTOM, dp(2))
            fun beside(id: Int, w: Int, h: Int, anchor: Int, leftOf: Boolean) {
                bs.constrainWidth(id, w); bs.constrainHeight(id, h)
                if (leftOf) bs.connect(id, ConstraintSet.END, anchor, ConstraintSet.START, dp(22))
                else bs.connect(id, ConstraintSet.START, anchor, ConstraintSet.END, dp(22))
                bs.connect(id, ConstraintSet.TOP, R.id.record, ConstraintSet.TOP)
                bs.connect(id, ConstraintSet.BOTTOM, R.id.record, ConstraintSet.BOTTOM)
            }
            beside(R.id.lenses, ConstraintSet.WRAP_CONTENT, ConstraintSet.WRAP_CONTENT, R.id.record, true)
            beside(R.id.clips, dp(34), dp(34), R.id.lenses, true)
            beside(R.id.zoom, dp(220), dp(44), R.id.record, false)
            beside(R.id.settings, dp(34), dp(34), R.id.zoom, false)
            bs.applyTo(b.bottomPanel)
        }
        vis.forEach { (v, st) -> v.visibility = st }
        bvis.forEach { (v, st) -> v.visibility = st }

        // Slimmer strips in landscape.
        b.vu.layoutParams = (b.vu.layoutParams as android.widget.LinearLayout.LayoutParams).apply {
            height = dp(if (land) 5 else 6); topMargin = dp(if (land) 2 else 3)
        }
        b.divider.visibility = View.GONE
        b.quick.visibility = if (quickShown) View.VISIBLE else View.GONE
        for (i in 0 until b.quick.childCount) {
            val c = b.quick.getChildAt(i)
            c.layoutParams = (c.layoutParams as android.widget.LinearLayout.LayoutParams).apply { height = dp(if (land) 30 else 36) }
        }
        padForInsets()
        refreshHud()
        if (controlsHidden) {
            for (v in bottomExtras()) v.visibility = View.INVISIBLE
            pictureToBottom()
        }
    }

    /** Room for the camera cutout and the gesture edge, wherever they are now. */
    private fun padForInsets() {
        val ins = lastInsets
        val cut = ins?.getInsets(WindowInsetsCompat.Type.displayCutout()) ?: androidx.core.graphics.Insets.NONE
        val gest = ins?.getInsets(WindowInsetsCompat.Type.mandatorySystemGestures()) ?: androidx.core.graphics.Insets.NONE
        val side = dp(12)
        if (isLandscape) {
            b.topPanel.setPadding(side + cut.left, dp(3) + cut.top, side + cut.right, dp(4))
            b.bottomPanel.setPadding(cut.left, dp(5), cut.right, dp(5) + maxOf(cut.bottom, gest.bottom / 2))
        } else {
            b.topPanel.setPadding(basePad[2], basePad[0] + cut.top, basePad[2], basePad[4])
            b.bottomPanel.setPadding(0, basePad[5], 0, basePad[1] + maxOf(cut.bottom, gest.bottom / 2))
        }
    }

    /** Asks once per launch what today's clips are; every file is named with it. */
    fun askTitle(after: (() -> Unit)? = null) {
        val field = android.widget.EditText(this).apply {
            setText(ClipName.title(this@MainActivity)); setSelection(text.length)
            hint = "e.g. Recital, Interview, B-roll"
            isSingleLine = true
            typeface = SiType.body(this@MainActivity)
        }
        val pad = dp(20)
        val box = android.widget.FrameLayout(this).apply { setPadding(pad, dp(8), pad, 0); addView(field) }
        AlertDialog.Builder(this).setTitle("Title for these clips")
            .setMessage("Clips are named with it, then the date and time, like \"Recital 2026-12-21 14-30-05\".")
            .setView(box)
            .setPositiveButton("Start") { _, _ -> ClipName.setTitle(this, field.text.toString()); goImmersive(); after?.invoke() }
            .setNegativeButton("No title") { _, _ -> ClipName.setTitle(this, ""); goImmersive(); after?.invoke() }
            .show()
    }

    /** Swipe up for a clean viewfinder; swipe down brings the controls back. Recording keeps
     *  working from the volume keys while they're hidden. */
    private fun setControlsHidden(hide: Boolean) {
        if (hide == controlsHidden) return
        controlsHidden = hide
        // Everything goes except brightness, zoom and the shutter / record button. The top
        // strip goes away entirely and the bottom one turns see-through, so the picture fills
        // the screen behind the three controls that stay.
        val fade = listOf(b.topPanel, b.focus, b.scope) + bottomExtras()
        for (v in fade) {
            val gone = if (v === b.topPanel) View.GONE else View.INVISIBLE
            if (hide) v.animate().alpha(0f).setDuration(180).withEndAction { v.visibility = gone }.start()
            else if (v !== b.focus || focusMode == FocusMode.MANUAL) if (v !== b.scope || assists.scope > 0) {
                v.visibility = View.VISIBLE; v.alpha = 0f; v.animate().alpha(1f).setDuration(180).start()
            }
        }
        if (hide) {
            b.bottomPanel.background = null
            ui.postDelayed({ if (controlsHidden) pictureToBottom() }, 190)
            toast("Swipe down to bring the controls back.")
        } else {
            b.bottomPanel.setBackgroundResource(R.drawable.scrim_bottom)
            applyOrientationLayout()
        }
    }

    /** Bottom-strip controls that hide with the rest: all but zoom and the shutter. */
    private fun bottomExtras() = (0 until b.bottomPanel.childCount).map { b.bottomPanel.getChildAt(it) }
        .filter { it !== b.zoom && it !== b.record && it !== b.audioMeter }

    /** While hidden, the picture runs to the bottom edge, under the see-through bottom strip. */
    private fun pictureToBottom() {
        val cs = ConstraintSet().apply { clone(b.root) }
        for (id in listOf(R.id.preview, R.id.hires, R.id.assist, R.id.overlay)) {
            cs.connect(id, ConstraintSet.BOTTOM, ConstraintSet.PARENT_ID, ConstraintSet.BOTTOM)
        }
        val vis = (0 until b.root.childCount).map { b.root.getChildAt(it) }.associateWith { it.visibility }
        cs.applyTo(b.root)
        vis.forEach { (v, st) -> v.visibility = st }
    }

    // ---------------------------------------------------------------- Assists

    /** Guides and exposure aids in one list, so the screen only shows what's switched on. */
    private fun showAssists() {
        val labels = arrayOf(
            "Centre mark", "Rule of thirds", "Safe areas", "Level",
            "Zebras at 95% (clipping)", "Zebras at 70% (skin)", "False colour",
            "Focus peaking", "Histogram", "Waveform",
        )
        fun state() = booleanArrayOf(
            b.overlay.center, b.overlay.thirds, b.overlay.safe, b.overlay.level,
            assists.zebra == 95, assists.zebra == 70, assists.falseColour,
            assists.peaking, assists.scope == 1, assists.scope == 2,
        )
        val dlg = AlertDialog.Builder(this).setTitle("Assist")
            .setMultiChoiceItems(labels, state()) { d, i, on ->
                when (i) {
                    0 -> b.overlay.center = on
                    1 -> b.overlay.thirds = on
                    2 -> b.overlay.safe = on
                    3 -> b.overlay.level = on
                    4 -> assists = assists.copy(zebra = if (on) 95 else 0)
                    5 -> assists = assists.copy(zebra = if (on) 70 else 0)
                    6 -> assists = assists.copy(falseColour = on)
                    7 -> assists = assists.copy(peaking = on)
                    8 -> assists = assists.copy(scope = if (on) 1 else 0)
                    9 -> assists = assists.copy(scope = if (on) 2 else 0)
                }
                // Zebra levels and the two scopes are either/or: keep the ticks honest.
                val lv = (d as AlertDialog).listView
                state().forEachIndexed { k, v -> lv.setItemChecked(k, v) }
                saveAssists()
            }
            .setNeutralButton("Anamorphic") { _, _ -> showDesqueeze() }
            .setPositiveButton("Done", null)
            .create()
        dlg.show()
    }

    private fun showDesqueeze() {
        val factors = listOf(1f, 1.33f, 1.5f, 1.8f, 2f)
        val labels = listOf("Off") + factors.drop(1).map { "${it}× desqueeze" }
        AlertDialog.Builder(this).setTitle("Anamorphic preview")
            .setSingleChoiceItems(labels.toTypedArray(), factors.indexOf(assists.desqueeze).coerceAtLeast(0)) { d, i ->
                d.dismiss()
                assists = assists.copy(desqueeze = factors[i])
                saveAssists()
                if (i > 0) toast("Preview desqueezed ${factors[i]}×. The clip itself is recorded unsqueezed, as the lens made it.", long = true)
            }.show()
    }

    private fun saveAssists() {
        prefs.edit()
            .putBoolean("ovCenter", b.overlay.center).putBoolean("ovThirds", b.overlay.thirds)
            .putBoolean("ovSafe", b.overlay.safe).putBoolean("ovLevel", b.overlay.level)
            .putInt("zebra", assists.zebra).putBoolean("falseColour", assists.falseColour)
            .putBoolean("peaking", assists.peaking).putInt("scope", assists.scope)
            .putFloat("desqueeze", assists.desqueeze).apply()
        b.overlay.invalidate()
        b.scope.mode = assists.scope
        if (!assists.needsPixels) b.assist.show(null)
        applyDesqueeze()
        refreshModeChips()
    }

    /** An anamorphic lens squeezes the width; the preview narrows the height to match, so the
     *  whole frame still fits. The video's width runs along the screen's long side. */
    private fun applyDesqueeze() {
        val f = assists.desqueeze.coerceAtLeast(1f)
        // The viewfinder draws straight to the screen (smooth, untouched by anything else the
        // app is doing). Only the anamorphic stretch needs the slower kind of view that can be
        // squeezed, so it switches over just for that.
        val mode = if (f > 1f) androidx.camera.view.PreviewView.ImplementationMode.COMPATIBLE
            else androidx.camera.view.PreviewView.ImplementationMode.PERFORMANCE
        if (b.preview.implementationMode != mode && recording == null) {
            b.preview.implementationMode = mode
            if (camera != null) bindBest()
        }
        val landscape = relDeg == 90 || relDeg == 270
        for (v in listOf(b.preview, b.hires, b.assist, b.overlay)) {
            v.scaleX = if (landscape) 1f / f else 1f
            v.scaleY = if (landscape) 1f else 1f / f
        }
    }

    /** Copies a small frame from the viewfinder and works out the aids off the main thread. */
    /** The row of setting cells: hidden while shooting, back with a tap on the top line. */
    private var quickShown = false
    private val foldQuick = Runnable { setQuickShown(false) }
    private fun setQuickShown(show: Boolean) {
        ui.removeCallbacks(foldQuick)
        if (show) ui.postDelayed(foldQuick, 6000)
        if (show == quickShown) return
        quickShown = show
        b.quick.visibility = if (show) View.VISIBLE else View.GONE
        if (show) { b.quick.alpha = 0f; b.quick.animate().alpha(1f).setDuration(150).start() }
        refreshHud()
    }

    /** Touches always come first: the assist grab waits while a finger is on the screen. */
    private var touching = false
    private var lastTouchMs = 0L
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        touching = ev.actionMasked != MotionEvent.ACTION_UP && ev.actionMasked != MotionEvent.ACTION_CANCEL
        lastTouchMs = android.os.SystemClock.uptimeMillis()
        // Using the cells keeps them open; they fold six seconds after the last touch.
        if (quickShown) { ui.removeCallbacks(foldQuick); if (!touching) ui.postDelayed(foldQuick, 6000) }
        return super.dispatchTouchEvent(ev)
    }

    private fun grabFrame() {
        val needIso = expMode == ExpMode.S180A && hiRes == null && camera != null
        if ((!assists.needsPixels && !needIso) || analysing) return
        if (touching || android.os.SystemClock.uptimeMillis() - lastTouchMs < 350) return
        val hi = hiRes
        val src: Bitmap
        val video: Rect
        val dest: android.graphics.RectF?
        if (hi != null) {
            if (!b.hires.isAvailable) return
            // The texture's picture, upright, squeezed into the bitmap: all of it is video.
            val raw = b.hires.getBitmap(270, 480) ?: return
            // The texture is upright for the phone held upright; turn it the way the screen is.
            src = if (dispDeg == 0) raw else Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height,
                android.graphics.Matrix().apply { postRotate(-dispDeg.toFloat()) }, false).also { if (it !== raw) raw.recycle() }
            video = Rect(0, 0, src.width, src.height)
            dest = b.overlay.videoRect()
        } else {
            // The grab itself has to be on the main thread; shrinking it happens in the background.
            val full = b.preview.bitmap ?: return
            val w = 400
            val vr = b.overlay.videoRect()
            val k = w.toFloat() / full.width
            video = Rect((vr.left * k).toInt(), (vr.top * k).toInt(), (vr.right * k).toInt(), (vr.bottom * k).toInt())
            src = full
            dest = null
        }
        analysing = true
        val a = assists
        val phase = zebraPhase++
        val orient = relDeg
        assistExec.execute {
            val small = if (hi == null && src.width > 400) Bitmap.createScaledBitmap(src, 400, max(1, src.height * 400 / src.width), true).also { if (it !== src) src.recycle() } else src
            val f = runCatching { AssistMath.analyse(small, a, video, phase, orient) }.getOrNull()
            small.recycle()
            ui.post {
                analysing = false
                if (f == null) return@post
                if (assists.zebra > 0 || assists.falseColour || assists.peaking) b.assist.show(f.overlay, dest) else { f.overlay?.recycle(); b.assist.show(null) }
                if (assists.scope > 0) b.scope.show(f)
                autoIsoStep(f.meanLinear)
            }
        }
    }

    // ---------------------------------------------------------------- Microphone

    private fun inputMics(): List<AudioDeviceInfo> {
        val ok = mutableSetOf(AudioDeviceInfo.TYPE_BUILTIN_MIC, AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
        if (Build.VERSION.SDK_INT >= 31) ok += AudioDeviceInfo.TYPE_BLE_HEADSET
        return audio.getDevices(AudioManager.GET_DEVICES_INPUTS).filter { it.type in ok }.distinctBy { it.type to it.productName.toString() }
    }

    private fun micName(d: AudioDeviceInfo?): String = when (d?.type) {
        null -> "Automatic (Android picks; a USB-C mic wins when plugged in)"
        AudioDeviceInfo.TYPE_BUILTIN_MIC -> "Phone's microphones"
        AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET -> "USB-C: ${d.productName}"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Wired: ${d.productName}"
        else -> "Bluetooth: ${d.productName} (call quality)"
    }

    private fun micTag(d: AudioDeviceInfo?): String = when (d?.type) {
        null -> "AUD"
        AudioDeviceInfo.TYPE_BUILTIN_MIC -> "INT"
        AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET -> "USB"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "EXT"
        else -> "BT"
    }

    private fun showMics() {
        val mics = listOf<AudioDeviceInfo?>(null) + inputMics()
        AlertDialog.Builder(this).setTitle("Microphone")
            .setSingleChoiceItems(mics.map { micName(it) }.toTypedArray(), mics.indexOfFirst { it?.id == micDevice?.id }.coerceAtLeast(0)) { d, i ->
                d.dismiss()
                setMic(mics[i])
                prefs.edit().putInt("micType", mics[i]?.type ?: 0).apply()
            }
            .show()
        toast("Android doesn't let apps set mic gain: use the mic's own gain and watch the meter. 4K clips follow Android's mic routing; the meter and 8K use your pick.", long = true)
    }

    private fun setMic(d: AudioDeviceInfo?) {
        micDevice = d
        b.vu.caption = micTag(d)
        if (Build.VERSION.SDK_INT >= 31) {
            val bt = d != null && (d.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || d.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
            runCatching {
                if (bt) audio.availableCommunicationDevices.firstOrNull { it.productName == d!!.productName }?.let { audio.setCommunicationDevice(it) }
                else audio.clearCommunicationDevice()
            }
        }
        hiRes?.mic = d
        mic.switchTo(d)
    }

    private fun restoreMic() {
        val t = prefs.getInt("micType", 0)
        val d = if (t == 0) null else inputMics().firstOrNull { it.type == t }
        micDevice = d
        mic.preferred = d
        b.vu.caption = micTag(d)
    }

    private fun showClips() {
        val clips = Clips.list(this)
        if (clips.isEmpty()) { toast("Clips you record show up here for trimming and looks."); return }
        val fmt = SimpleDateFormat("d MMM HH:mm", Locale.getDefault())
        AlertDialog.Builder(this).setTitle("Clips")
            .setItems(clips.map { "${it.third}\n${fmt.format(Date(it.second))}" }.toTypedArray()) { _, i ->
                startActivity(Intent(this, ReviewActivity::class.java).setData(clips[i].first).putExtra("look", liveLook.name).putExtra("sky", sky))
            }.show()
    }

    fun toast(msg: String, long: Boolean = false) {
        b.toast.text = msg
        b.toast.visibility = View.VISIBLE
        ui.removeCallbacksAndMessages("toast")
        ui.postDelayed({ b.toast.visibility = View.GONE }, "toast", if (long) 6000 else 3500)
    }
}

private fun logPos(v: Double, lo: Double, hi: Double): Float =
    if (hi <= lo || lo <= 0) 0.5f else ((Math.log(v.coerceIn(lo, hi)) - Math.log(lo)) / (Math.log(hi) - Math.log(lo))).toFloat()

private fun logLerp(lo: Double, hi: Double, t: Float): Double =
    if (hi <= lo || lo <= 0) lo else Math.exp(Math.log(lo) + t.coerceIn(0f, 1f) * (Math.log(hi) - Math.log(lo)))
