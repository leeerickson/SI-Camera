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
) {
    val summary: String
        get() = "${if (width >= 7680) "8K" else if (width >= 3840) "4K" else "${min(width, height)}p"} · $fps · ${hdr.short}"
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
        override fun run() { grabFrame(); ui.postDelayed(this, 160) }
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
        basePad = intArrayOf(b.topPanel.paddingTop, b.bottomPanel.paddingBottom, b.topPanel.paddingStart, b.bottomPanel.paddingEnd)
        portraitRoot.clone(b.root)
        portraitBottom.clone(b.bottomPanel)
        ViewCompat.setOnApplyWindowInsetsListener(b.root) { _, insets ->
            lastInsets = insets
            padForInsets()
            insets
        }
        b.timer.text = "00:00:00"

        b.record.setOnClickListener { it.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS); toggleRecording() }
        b.settings.setOnClickListener { if (recording == null) SettingsSheet(this).show() }
        b.summary.setOnClickListener { if (recording == null) SettingsSheet(this).show() }
        setupFocusGestures()
        watchThermal()
        setupControls()
        if (isLandscape) applyOrientationLayout()
        b.hires.addOnLayoutChangeListener { _, l, t, r, bt, ol, ot, or, ob ->
            if (r - l != or - ol || bt - t != ob - ot) hiRes?.fitPreview()
        }

        val need = arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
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
        t.setSpan(StyleSpan(android.graphics.Typeface.BOLD), caption.length + 1, t.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        return t
    }

    override fun onResume() {
        super.onResume()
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
        val cam = currentCam() ?: return
        choice.save(this)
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
                for (f in fpsList) attempts += Attempt(q, h, f, st)
            }
        }
        // Anything at all, best first, so the camera always starts.
        for (q in allQualities(cam)) for (h in allHdrs) if (q in qualityOptions(cam, h)) attempts += Attempt(q, h, 30, false)
        bindLog.clear()
        for (a in attempts.distinct()) {
            if (tryBind(p, cam, a.q, a.hdr, a.fps, a.stab)) { explainTradeOffs(a); return }
        }
        toast("This camera wouldn't start with any setting.", long = true)
    }

    // ---------------------------------------------------------------- 8K

    private fun start8K(p: ProcessCameraProvider, cam: Cam) {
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
                ui.post { Clips.add(this@MainActivity, uri, active?.summary ?: "8K"); toast("Saved to Movies › SI Camera"); refreshStorage() }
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
        b.zoom.label = "1.0×"; b.zoom.value = 0f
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
        lockRotation(false)
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        b.record.setBackgroundResource(R.drawable.record_idle)
        b.record.contentDescription = "Record"
        b.timer.setBackgroundResource(R.drawable.rec_badge)
        b.timer.text = "00:00:00"
        b.audioMeter.progress = 0
        setControlsEnabled(true)
        ui.postDelayed({ startMic() }, 600)   // let the 8K recorder let go of the mic first
    }

    private data class Attempt(val q: QualityInfo, val hdr: HdrMode, val fps: Int, val stab: Boolean)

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
    private fun tryBind(p: ProcessCameraProvider, cam: Cam, q: QualityInfo, hdr: HdrMode, fps: Int, wantStab: Boolean): Boolean {
        val caps = capabilities(cam)
        val bps = targetBitrate(q.w, q.h, fps, hdr.key != "sdr", choice.bitrate)
        val recorder = Recorder.Builder()
            .setQualitySelector(QualitySelector.from(q.quality))
            .setTargetVideoEncodingBitRate(bps)
            .build()
        val stab = wantStab && caps.isStabilizationSupported
        val vc = VideoCapture.Builder(recorder)
            .setDynamicRange(hdr.range)
            .setTargetFrameRate(Range(fps, fps))
            .setMirrorMode(MirrorMode.MIRROR_MODE_OFF)
            .apply { if (stab) setVideoStabilizationEnabled(true) }
            .build()
        val previewBuilder = Preview.Builder()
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
            val effect = makeLookEffect()
            lookUnavailable = false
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
            videoCapture = vc
            val res = vc.resolutionInfo?.resolution
            val w = res?.let { max(it.width, it.height) } ?: q.w
            val h = res?.let { min(it.width, it.height) } ?: q.h
            active = Active(cam, q, hdr, fps, w, h, bps, stab)
            focusLocked = false
            readSensorRanges(cam)
            updateSkyFrame()
            b.overlay.videoW = w; b.overlay.videoH = h; b.overlay.invalidate()
            camera?.cameraInfo?.zoomState?.removeObservers(this)
            camera?.cameraInfo?.zoomState?.observe(this) { z ->
                b.zoom.label = String.format(Locale.US, "%.1f×", z.zoomRatio)
                b.zoom.value = z.linearZoom
            }
            applyControls()
            refreshHud()
            true
        } catch (e: Exception) {
            bindLog += "${q.label} · ${hdr.short} · $fps fps${if (stab) " · stabilized" else ""}: ${e.message ?: e.javaClass.simpleName}"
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
        hiRes?.let { h ->
            if (h.recording) { h.stopRecording(); hiResStopped() }
            else { mic.stop(); h.startRecording(clipRotation(active?.cam?.id ?: "0")); hiResStarted() }
            return
        }
        recording?.let { it.stop(); return }
        val vc = videoCapture ?: return
        mic.stop()   // hand the microphone to the recorder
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
                lockRotation(true)
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                b.record.setBackgroundResource(R.drawable.record_live)
                b.record.contentDescription = "Stop recording"
                b.timer.setBackgroundResource(R.drawable.rec_badge_live)
                setControlsEnabled(false)
            }
            is VideoRecordEvent.Status -> {
                val s = TimeUnit.NANOSECONDS.toSeconds(ev.recordingStats.recordedDurationNanos)
                b.timer.text = String.format(Locale.US, "● REC  %02d:%02d:%02d", s / 3600, (s / 60) % 60, s % 60)
                val amp = ev.recordingStats.audioStats.audioAmplitude
                b.vu.push(MicMeter.dbfs(amp.toFloat()))
            }
            is VideoRecordEvent.Finalize -> {
                recording = null
                lockRotation(false)
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                b.record.setBackgroundResource(R.drawable.record_idle)
                b.record.contentDescription = "Record"
                b.timer.setBackgroundResource(R.drawable.rec_badge)
                b.timer.text = "00:00:00"
                b.audioMeter.progress = 0
                setControlsEnabled(true)
                startMic()
                if (ev.hasError() && ev.error != VideoRecordEvent.Finalize.ERROR_SOURCE_INACTIVE) {
                    toast("Recording stopped: ${ev.cause?.message ?: "error ${ev.error}"}", long = true)
                } else {
                    Clips.add(this, ev.outputResults.outputUri, active?.summary ?: "CLIP")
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
        b.clips.isEnabled = on
        b.clips.alpha = if (on) 1f else 0.4f
        for (i in 0 until b.lenses.childCount) b.lenses.getChildAt(i).isEnabled = on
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
                if (abs(vy) < abs(vx) * 1.5f || abs(vy) < 900) return false
                setControlsHidden(vy < 0)
                return true
            }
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
        refreshModeChips()
        if (lock) toast(if (focusMode == FocusMode.TAP_LOCK) "Focus and exposure locked. Tap again to unlock." else "Focus and exposure locked. Tap anywhere to unlock.")
    }

    private fun unlockFocus() {
        camera?.cameraControl?.cancelFocusAndMetering()
        focusLocked = false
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
        if (focusLocked) { camera?.cameraControl?.cancelFocusAndMetering(); focusLocked = false }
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
        b.summary.text = a.summary.replace(" · ", "  ") + "\n${a.bitrate / 1_000_000} Mb/s" + (if (focusLocked) "  LOCK" else "")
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
                val gap = (8 * resources.displayMetrics.density).toInt()
                val lp = android.widget.LinearLayout.LayoutParams(-2, -2).apply { if (isLandscape) bottomMargin = gap else marginEnd = gap }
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
        val left = when {
            mins >= 600 -> "10h+"
            mins >= 60 -> String.format(Locale.US, "%dh %02dm", (mins / 60).toInt(), (mins % 60).toInt())
            else -> "${mins.toInt()} min"
        }
        val batt = (getSystemService(BATTERY_SERVICE) as BatteryManager).getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        b.minutes.text = if (batt in 0..100) "$left\n▮ $batt%" else left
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
        b.zoom.onChange = { v ->
            val h = hiRes
            if (h != null) {
                val lo = h.zoomRange.lower; val hi = h.zoomRange.upper
                h.zoomRatio = (lo * Math.pow((hi / lo).toDouble(), v.toDouble())).toFloat()
                b.zoom.label = String.format(Locale.US, "%.1f×", h.zoomRatio)
                h.repeat()
            } else camera?.cameraControl?.setLinearZoom(v)
        }
        b.zoom.onReset = {
            val h = hiRes
            if (h != null) {
                h.zoomRatio = 1f; b.zoom.label = "1.0×"
                val lo = h.zoomRange.lower; val hi = h.zoomRange.upper
                b.zoom.value = if (hi > lo) (Math.log((1f / lo).toDouble()) / Math.log((hi / lo).toDouble())).toFloat() else 0f
                h.repeat()
            } else camera?.cameraControl?.setZoomRatio(1f)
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
        b.clips.setOnClickListener { showClips() }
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
            h.awbMode = wb.mode; h.awbLock = wb == Wb.LOCK
            h.evIndex = Math.round(h.evRange.lower + expValue * (h.evRange.upper - h.evRange.lower))
            h.focusDiopters = if (focusMode == FocusMode.MANUAL) focusDiopters else null
            h.profile = profile
            h.repeat()
            return
        }
        val cam = camera ?: return
        val fps = active?.fps ?: 30
        val o = CaptureRequestOptions.Builder()
        o.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE, wb.mode)
        o.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_LOCK, wb == Wb.LOCK)
        val iso = isoRange; val exp = expRange
        if (expMode == ExpMode.AUTO || iso == null || exp == null) {
            o.setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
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
        })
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
        val lookName = if (liveLook == Look.NATURAL) "OFF" else liveLook.label.uppercase()
        b.lookMode.text = when {
            lookUnavailable && graded -> cell("LOOK ⚠ NOT LIVE", lookName, R.color.warn)
            bakeLook && liveLook != Look.NATURAL -> cell("LOOK ● BAKED", lookName, R.color.accent1)
            else -> cell("LOOK", lookName, if (liveLook == Look.NATURAL) R.color.label else R.color.accent1)
        }
        b.sky.text = cell("SKY", if (sky) "ON" else "OFF", if (sky) R.color.accent1 else R.color.label)
        val on = listOf(b.overlay.center, b.overlay.thirds, b.overlay.safe, b.overlay.level).count { it } +
            listOf(assists.zebra > 0, assists.falseColour, assists.peaking, assists.scope > 0, assists.desqueeze > 1f).count { it }
        b.guides.text = cell("ASSIST", if (on == 0) "OFF" else "$on ON")
        b.exposure.value = expValue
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

    private val graded get() = liveLook != Look.NATURAL || sky

    /** Camera buffers come in the sensor's orientation; the screen is portrait. */
    private fun updateSkyFrame() {
        val info = camera?.cameraInfo ?: return
        val sensor = info.sensorRotationDegrees
        val front = info.lensFacing == CameraSelector.LENS_FACING_FRONT
        skyFrame.rawRotation = if (front) (sensor + deviceDeg) % 360 else (sensor - deviceDeg + 360) % 360
        skyFrame.turnedRotation = (360 - relDeg) % 360
    }

    private fun makeLookEffect(): Media3Effect? {
        if (!graded) return null
        val targets = if (bakeLook) CameraEffect.PREVIEW or CameraEffect.VIDEO_CAPTURE else CameraEffect.PREVIEW
        return Media3Effect(this, targets, ContextCompat.getMainExecutor(this)) { t ->
            lookUnavailable = true; refreshModeChips()
            toast("Live look stopped: ${t.message}", long = true)
        }.also { it.setEffects(listOf(LookEffect(liveLook, sky, skyFrame))) }
    }

    private fun setSky(on: Boolean) = setGrade(liveLook, bakeLook, on)
    private fun setLook(look: Look, bake: Boolean) = setGrade(look, bake, sky)

    private fun setGrade(look: Look, bake: Boolean, skyOn: Boolean) {
        val wasGraded = graded
        val bakeChanged = bake != bakeLook
        liveLook = look; bakeLook = bake; sky = skyOn
        val rebind = bakeChanged || wasGraded != graded || (graded && lookEffect == null)
        prefs.edit().putString("look", look.name).putBoolean("bakeLook", bake).putBoolean("sky", skyOn).apply()
        if (rebind) bindBest() else lookEffect?.setEffects(listOf(LookEffect(look, skyOn, skyFrame)))
        refreshModeChips()
        refreshHud()
        if (lookUnavailable && graded) toast("Showing this look live would lower the resolution, so the preview stays clean at full quality. The look is still applied when you export from Clips.", long = true)
    }

    private fun showLooks() {
        val looks = Look.entries
        val items = looks.map { "${it.label}: ${it.blurb}" } + listOf(
            if (bakeLook) "✓ Record with the look (on)" else "Record with the look (off: recording stays clean)")
        AlertDialog.Builder(this).setTitle("Look")
            .setSingleChoiceItems(items.toTypedArray(), looks.indexOf(liveLook)) { d, i ->
                d.dismiss()
                if (i < looks.size) setLook(looks[i], bakeLook) else setLook(liveLook, !bakeLook)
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
     * Portrait keeps the inflated layout: info across the top, transport across the bottom.
     * Landscape moves the info and buttons into a column on the left and the record controls
     * into a column on the right, so the frame stays clear in the middle.
     */
    private fun applyOrientationLayout() {
        val land = isLandscape
        cellWeights   // remember portrait weights before anything changes
        val vis = (0 until b.root.childCount).map { b.root.getChildAt(it) }.associateWith { it.visibility }
        val bvis = (0 until b.bottomPanel.childCount).map { b.bottomPanel.getChildAt(it) }.associateWith { it.visibility }
        if (!land) {
            portraitRoot.applyTo(b.root)
            portraitBottom.applyTo(b.bottomPanel)
        } else {
            val P = ConstraintSet.PARENT_ID
            val cs = ConstraintSet().apply { clone(portraitRoot) }
            fun column(id: Int, w: Int, start: Boolean) {
                cs.clear(id)
                cs.constrainWidth(id, w); cs.constrainHeight(id, ConstraintSet.MATCH_CONSTRAINT)
                cs.connect(id, ConstraintSet.TOP, P, ConstraintSet.TOP); cs.connect(id, ConstraintSet.BOTTOM, P, ConstraintSet.BOTTOM)
                if (start) cs.connect(id, ConstraintSet.START, P, ConstraintSet.START) else cs.connect(id, ConstraintSet.END, P, ConstraintSet.END)
            }
            column(R.id.topPanel, dp(138), true)
            column(R.id.bottomPanel, dp(196), false)
            cs.clear(R.id.exposure)
            cs.constrainWidth(R.id.exposure, dp(44)); cs.constrainHeight(R.id.exposure, dp(240))
            cs.connect(R.id.exposure, ConstraintSet.END, R.id.bottomPanel, ConstraintSet.START, dp(2))
            cs.centerVertically(R.id.exposure, P)
            cs.clear(R.id.focus)
            cs.constrainWidth(R.id.focus, dp(44)); cs.constrainHeight(R.id.focus, dp(240))
            cs.connect(R.id.focus, ConstraintSet.START, R.id.topPanel, ConstraintSet.END, dp(2))
            cs.centerVertically(R.id.focus, P)
            cs.clear(R.id.scope)
            cs.constrainWidth(R.id.scope, dp(124)); cs.constrainHeight(R.id.scope, dp(68))
            cs.connect(R.id.scope, ConstraintSet.START, R.id.topPanel, ConstraintSet.END, dp(52))
            cs.connect(R.id.scope, ConstraintSet.BOTTOM, P, ConstraintSet.BOTTOM, dp(10))
            cs.clear(R.id.toast)
            cs.constrainWidth(R.id.toast, ConstraintSet.WRAP_CONTENT); cs.constrainHeight(R.id.toast, ConstraintSet.WRAP_CONTENT)
            cs.connect(R.id.toast, ConstraintSet.START, R.id.topPanel, ConstraintSet.END, dp(50))
            cs.connect(R.id.toast, ConstraintSet.END, R.id.bottomPanel, ConstraintSet.START, dp(50))
            cs.connect(R.id.toast, ConstraintSet.BOTTOM, P, ConstraintSet.BOTTOM, dp(14))
            cs.applyTo(b.root)

            val bs = ConstraintSet().apply { clone(portraitBottom) }
            for (id in listOf(R.id.record, R.id.clips, R.id.settings, R.id.lenses, R.id.zoom)) bs.clear(id)
            bs.constrainWidth(R.id.record, dp(78)); bs.constrainHeight(R.id.record, dp(78))
            bs.connect(R.id.record, ConstraintSet.END, P, ConstraintSet.END, dp(14))
            bs.centerVertically(R.id.record, P)
            for ((id, above) in listOf(R.id.clips to true, R.id.settings to false)) {
                bs.constrainWidth(id, dp(52)); bs.constrainHeight(id, dp(52))
                bs.connect(id, ConstraintSet.START, R.id.record, ConstraintSet.START)
                bs.connect(id, ConstraintSet.END, R.id.record, ConstraintSet.END)
                if (above) bs.connect(id, ConstraintSet.BOTTOM, R.id.record, ConstraintSet.TOP, dp(26))
                else bs.connect(id, ConstraintSet.TOP, R.id.record, ConstraintSet.BOTTOM, dp(26))
            }
            bs.constrainWidth(R.id.lenses, ConstraintSet.WRAP_CONTENT); bs.constrainHeight(R.id.lenses, ConstraintSet.WRAP_CONTENT)
            bs.connect(R.id.lenses, ConstraintSet.END, R.id.record, ConstraintSet.START, dp(12))
            bs.centerVertically(R.id.lenses, P)
            bs.constrainWidth(R.id.zoom, dp(44)); bs.constrainHeight(R.id.zoom, dp(220))
            bs.connect(R.id.zoom, ConstraintSet.END, R.id.lenses, ConstraintSet.START, dp(4))
            bs.centerVertically(R.id.zoom, P)
            bs.applyTo(b.bottomPanel)
        }
        vis.forEach { (v, s) -> v.visibility = s }
        bvis.forEach { (v, s) -> v.visibility = s }

        // Inside the panels.
        b.infoRow.orientation = if (land) android.widget.LinearLayout.VERTICAL else android.widget.LinearLayout.HORIZONTAL
        for (v in listOf(b.summary, b.minutes)) {
            v.layoutParams = (v.layoutParams as android.widget.LinearLayout.LayoutParams).apply {
                width = if (land) -1 else 0; weight = if (land) 0f else 1f
                topMargin = if (land) dp(6) else 0
            }
            v.gravity = if (land) android.view.Gravity.CENTER else if (v === b.minutes) android.view.Gravity.END else android.view.Gravity.START
        }
        b.timer.layoutParams = (b.timer.layoutParams as android.widget.LinearLayout.LayoutParams).apply { topMargin = if (land) dp(6) else 0 }
        b.quick.orientation = if (land) android.widget.LinearLayout.VERTICAL else android.widget.LinearLayout.HORIZONTAL
        b.quick.layoutParams = (b.quick.layoutParams as android.widget.LinearLayout.LayoutParams).apply {
            height = if (land) 0 else -2; weight = if (land) 1f else 0f
        }
        for (i in 0 until b.quick.childCount) {
            val c = b.quick.getChildAt(i)
            c.layoutParams = (c.layoutParams as android.widget.LinearLayout.LayoutParams).apply {
                if (land) { width = -1; height = 0; weight = 1f; topMargin = dp(2); bottomMargin = dp(2) }
                else { width = 0; height = dp(46); weight = cellWeights[i]; topMargin = 0; bottomMargin = 0 }
            }
        }
        b.lenses.orientation = if (land) android.widget.LinearLayout.VERTICAL else android.widget.LinearLayout.HORIZONTAL
        b.zoom.vertical = land
        b.topPanel.setBackgroundResource(if (land) R.drawable.scrim_side else R.drawable.scrim_top)
        b.bottomPanel.setBackgroundResource(if (land) R.drawable.scrim_side else R.drawable.scrim_bottom)
        padForInsets()
        refreshHud()
    }

    /** Room for the camera cutout and the gesture edge, wherever they are now. */
    private fun padForInsets() {
        val ins = lastInsets
        val cut = ins?.getInsets(WindowInsetsCompat.Type.displayCutout()) ?: androidx.core.graphics.Insets.NONE
        val gest = ins?.getInsets(WindowInsetsCompat.Type.mandatorySystemGestures()) ?: androidx.core.graphics.Insets.NONE
        if (isLandscape) {
            b.topPanel.updatePadding(left = basePad[2] + cut.left, top = basePad[0] + cut.top)
            b.bottomPanel.updatePadding(right = basePad[3] + maxOf(cut.right, gest.right / 2), bottom = basePad[1])
        } else {
            b.topPanel.updatePadding(left = basePad[2], top = basePad[0] + cut.top)
            b.bottomPanel.updatePadding(right = basePad[3], bottom = basePad[1] + maxOf(cut.bottom, gest.bottom / 2))
        }
    }

    /** Swipe up for a clean viewfinder; swipe down brings the controls back. Recording keeps
     *  working from the volume keys while they're hidden. */
    private fun setControlsHidden(hide: Boolean) {
        if (hide == controlsHidden) return
        controlsHidden = hide
        val views = listOf(b.topPanel, b.bottomPanel, b.exposure, b.focus, b.scope)
        for (v in views) {
            if (hide) v.animate().alpha(0f).setDuration(180).withEndAction { v.visibility = View.INVISIBLE }.start()
            else if (v !== b.focus || focusMode == FocusMode.MANUAL) if (v !== b.scope || assists.scope > 0) {
                v.visibility = View.VISIBLE; v.alpha = 0f; v.animate().alpha(1f).setDuration(180).start()
            }
        }
        if (hide) toast("Swipe down to bring the controls back. The volume keys still record.")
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
        val landscape = relDeg == 90 || relDeg == 270
        for (v in listOf(b.preview, b.hires, b.assist, b.overlay)) {
            v.scaleX = if (landscape) 1f / f else 1f
            v.scaleY = if (landscape) 1f else 1f / f
        }
    }

    /** Copies a small frame from the viewfinder and works out the aids off the main thread. */
    private fun grabFrame() {
        val needIso = expMode == ExpMode.S180A && hiRes == null && camera != null
        if ((!assists.needsPixels && !needIso) || analysing) return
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
            val full = b.preview.bitmap ?: return
            val w = 400; val h = max(1, full.height * w / full.width)
            val vr = b.overlay.videoRect()
            val k = w.toFloat() / full.width
            video = Rect((vr.left * k).toInt(), (vr.top * k).toInt(), (vr.right * k).toInt(), (vr.bottom * k).toInt())
            src = Bitmap.createScaledBitmap(full, w, h, true)
            if (src !== full) full.recycle()
            dest = null
        }
        analysing = true
        val a = assists
        val phase = zebraPhase++
        val orient = relDeg
        assistExec.execute {
            val f = runCatching { AssistMath.analyse(src, a, video, phase, orient) }.getOrNull()
            src.recycle()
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
