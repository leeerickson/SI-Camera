package com.streamingidiot.sicamera

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Range
import android.util.Size
import android.view.Surface
import android.view.TextureView
import androidx.core.content.ContextCompat
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 8K recording. CameraX tops out at 4K, so this drives Camera2 and MediaRecorder directly:
 * one capture session holds the preview and a persistent encoder surface, and each
 * recording gets a fresh MediaRecorder on that same surface. 8K runs without HDR, live
 * looks, stabilization or 60 fps, which phones don't offer at this size.
 */
class HiResRecorder(
    private val ctx: Context,
    private val camId: String,
    private val size: Size,
    private val fps: Int,
    private val bitrate: Int,
    private val view: TextureView,
    private val listener: Listener,
) {
    interface Listener {
        fun onReady()
        fun onReadout(iso: Int, shutterNs: Long)
        fun onError(msg: String)
        fun onSaved(uri: Uri)
    }

    private val thread = HandlerThread("hires").apply { start() }
    private val bg = Handler(thread.looper)
    private val manager = ctx.getSystemService(CameraManager::class.java)
    private val chars = manager.getCameraCharacteristics(camId)
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var previewSurface: Surface? = null
    private val encoderSurface: Surface = MediaCodec.createPersistentInputSurface()
    private var recorder: MediaRecorder? = null
    private var pfd: ParcelFileDescriptor? = null
    private var uri: Uri? = null
    private var probe: File? = null
    private var startedAt = 0L

    @Volatile var recording = false; private set
    val elapsedMs get() = if (recording) System.currentTimeMillis() - startedAt else 0L
    val amplitude get() = runCatching { recorder?.maxAmplitude ?: 0 }.getOrDefault(0)

    // Controls, applied to every request.
    var evIndex = 0
    var awbMode = CaptureRequest.CONTROL_AWB_MODE_AUTO
    var awbLock = false
    var zoomRatio = 1f
    /** Manual focus in diopters (0 = infinity); null keeps continuous autofocus. */
    var focusDiopters: Float? = null
    var profile = Profile.STANDARD
    var aeLock = false
    var mic: android.media.AudioDeviceInfo? = null

    val evRange: Range<Int> = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: Range(0, 0)
    val zoomRange: Range<Float> = if (Build.VERSION.SDK_INT >= 30)
        chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) ?: Range(1f, 1f) else Range(1f, 1f)

    fun start() {
        if (view.isAvailable) open() else view.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) = open()
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) = fitPreview()
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture) = true
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
        }
    }

    /** Shows the 16:9 preview whole and upright, with the screen in portrait or landscape. */
    fun fitPreview() {
        val w = view.width.toFloat(); val h = view.height.toFloat()
        if (w <= 0 || h <= 0) return
        @Suppress("DEPRECATION")
        val rot = view.display?.rotation ?: Surface.ROTATION_0
        val m = Matrix()
        if (rot == Surface.ROTATION_90 || rot == Surface.ROTATION_270) {
            // The texture is laid out for the upright phone (a tall 9:16 picture stretched to
            // the view). Turn it to the screen, then fit a 16:9 frame inside the view.
            m.postScale(h / w, w / h, w / 2, h / 2)
            m.postRotate(if (rot == Surface.ROTATION_90) -90f else 90f, w / 2, h / 2)
            val aspect = 16f / 9f
            val fw: Float; val fh: Float
            if (w / h > aspect) { fh = h; fw = h * aspect } else { fw = w; fh = w / aspect }
            m.postScale(fw / w, fh / h, w / 2, h / 2)
        } else {
            val aspect = 9f / 16f   // portrait view of a landscape frame
            if (w / h > aspect) m.setScale(h * aspect / w, 1f, w / 2, h / 2) else m.setScale(1f, w / aspect / h, w / 2, h / 2)
        }
        view.setTransform(m)
    }

    @SuppressLint("MissingPermission")
    private fun open() {
        fitPreview()
        try {
            // A first recorder configures the encoder surface so the session can include it.
            probe = File(ctx.cacheDir, "hires-probe.mp4")
            recorder = newRecorder(probe!!.absolutePath, null, audio = false, rotation = 0)
            manager.openCamera(camId, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) { device = d; createSession() }
                override fun onDisconnected(d: CameraDevice) { d.close(); device = null }
                override fun onError(d: CameraDevice, error: Int) { d.close(); device = null; listener.onError("8K camera error $error") }
            }, bg)
        } catch (e: Exception) {
            listener.onError("8K couldn't start: ${e.message}")
        }
    }

    private fun previewSize(): Size {
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
        return map.getOutputSizes(SurfaceTexture::class.java)
            .filter { it.width * 9 == it.height * 16 && it.width <= 1920 }
            .maxByOrNull { it.width } ?: Size(1920, 1080)
    }

    private fun createSession() {
        val d = device ?: return
        val ps = previewSize()
        val st = view.surfaceTexture ?: return
        st.setDefaultBufferSize(ps.width, ps.height)
        val preview = Surface(st).also { previewSurface = it }
        @Suppress("DEPRECATION")
        d.createCaptureSession(listOf(preview, encoderSurface), object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(s: CameraCaptureSession) {
                session = s
                // The probe recorder has done its job.
                recorder?.release(); recorder = null; probe?.delete()
                repeat()
                listener.onReady()
            }
            override fun onConfigureFailed(s: CameraCaptureSession) { listener.onError("This phone won't run 8K from another camera app.") }
        }, bg)
    }

    private val readout = object : CameraCaptureSession.CaptureCallback() {
        private var last = 0L
        override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, res: TotalCaptureResult) {
            val now = System.currentTimeMillis()
            if (now - last < 250) return
            last = now
            listener.onReadout(res.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0, res.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L)
        }
    }

    /** (Re)sends the repeating request: preview only, or preview and encoder while recording. */
    fun repeat() {
        val s = session ?: return
        val d = device ?: return
        runCatching {
            val req = d.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                addTarget(previewSurface!!)
                if (recording) addTarget(encoderSurface)
                set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                val fd = focusDiopters
                if (fd != null) {
                    set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                    set(CaptureRequest.LENS_FOCUS_DISTANCE, fd)
                } else set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                val b = this
                applyProfile(profile, { k -> chars.get(k) }, sdr = true, out = object : ReqSetter {
                    override fun <T : Any> set(key: CaptureRequest.Key<T>, value: T) = b.set(key, value)
                })
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(fps, fps))
                set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, evIndex.coerceIn(evRange.lower, evRange.upper))
                set(CaptureRequest.CONTROL_AWB_MODE, awbMode)
                set(CaptureRequest.CONTROL_AWB_LOCK, awbLock)
                set(CaptureRequest.CONTROL_AE_LOCK, aeLock)
                if (Build.VERSION.SDK_INT >= 30) set(CaptureRequest.CONTROL_ZOOM_RATIO, zoomRatio.coerceIn(zoomRange.lower, zoomRange.upper))
                if (zoomOverrideOk(chars)) set(CaptureRequest.CONTROL_SETTINGS_OVERRIDE, CaptureRequest.CONTROL_SETTINGS_OVERRIDE_ZOOM)
            }.build()
            s.setRepeatingRequest(req, readout, bg)
        }
    }

    private fun newRecorder(path: String?, fd: java.io.FileDescriptor?, audio: Boolean, rotation: Int): MediaRecorder {
        @Suppress("DEPRECATION")
        val r = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(ctx) else MediaRecorder()
        if (audio) { r.setAudioSource(MediaRecorder.AudioSource.CAMCORDER); mic?.let { r.setPreferredDevice(it) } }
        r.setVideoSource(MediaRecorder.VideoSource.SURFACE)
        r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
        if (fd != null) r.setOutputFile(fd) else r.setOutputFile(path)
        r.setVideoEncoder(MediaRecorder.VideoEncoder.HEVC)
        r.setVideoEncodingBitRate(bitrate)
        r.setVideoFrameRate(fps)
        r.setVideoSize(size.width, size.height)
        if (audio) {
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            r.setAudioSamplingRate(48_000)
            r.setAudioChannels(2)
            r.setAudioEncodingBitRate(320_000)
        }
        r.setOrientationHint(rotation)
        r.setInputSurface(encoderSurface)
        r.prepare()
        return r
    }

    /** Starts a recording into Movies/SI Camera. [rotation] is the clip's display rotation. */
    fun startRecording(rotation: Int) {
        if (recording || session == null) return
        bg.post {
            try {
                val name = ClipName.make(ctx, "8K")
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, name)
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/SI Camera")
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
                val u = ctx.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)!!
                uri = u
                pfd = ctx.contentResolver.openFileDescriptor(u, "rw")
                val audio = ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                recorder = newRecorder(null, pfd!!.fileDescriptor, audio, rotation)
                recording = true
                repeat()
                recorder!!.start()
                startedAt = System.currentTimeMillis()
            } catch (e: Exception) {
                recording = false
                repeat()
                cleanupFailed()
                listener.onError("8K recording failed: ${e.message}")
            }
        }
    }

    fun stopRecording() {
        if (!recording) return
        recording = false
        bg.post {
            repeat()
            val ok = runCatching { recorder?.stop() }.isSuccess
            recorder?.release(); recorder = null
            runCatching { pfd?.close() }; pfd = null
            val u = uri; uri = null
            if (u != null) {
                if (ok) {
                    ctx.contentResolver.update(u, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
                    listener.onSaved(u)
                } else {
                    ctx.contentResolver.delete(u, null, null)
                    listener.onError("8K recording was too short to save.")
                }
            }
        }
    }

    private fun cleanupFailed() {
        recorder?.release(); recorder = null
        runCatching { pfd?.close() }; pfd = null
        uri?.let { runCatching { ctx.contentResolver.delete(it, null, null) } }; uri = null
    }

    fun close() {
        if (recording) stopRecording()
        bg.post {
            runCatching { session?.close() }; session = null
            runCatching { device?.close() }; device = null
            recorder?.release(); recorder = null
            previewSurface?.release(); previewSurface = null
            encoderSurface.release()
            thread.quitSafely()
        }
        view.surfaceTextureListener = null
    }

    companion object {
        val SIZE_8K = Size(7680, 4320)

        /** True if this lens can stream 8K to an encoder and the phone has an 8K HEVC encoder. */
        fun supports8K(ctx: Context, camId: String): Boolean = runCatching {
            val chars = ctx.getSystemService(CameraManager::class.java).getCameraCharacteristics(camId)
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return false
            val camOk = map.getOutputSizes(MediaRecorder::class.java)?.any { it.width == 7680 && it.height == 4320 } == true
            val encOk = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { info ->
                info.isEncoder && info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, true) } &&
                    runCatching { info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_HEVC).videoCapabilities.isSizeSupported(7680, 4320) }.getOrDefault(false)
            }
            camOk && encOk
        }.getOrDefault(false)
    }
}
