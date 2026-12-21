package com.streamingidiot.sicamera

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max

/**
 * Listens to the microphone while the camera isn't recording, so the VU meter always shows
 * the level the next clip will get. It's stopped before a recording starts (the recorder
 * then reports levels itself) and started again afterwards.
 */
class MicMeter(private val onLevel: (Float) -> Unit) {
    @Volatile private var running = false
    /** The mic to listen to; null lets Android choose (it picks a plugged-in USB mic itself). */
    @Volatile var preferred: android.media.AudioDeviceInfo? = null
    private var worker: Thread? = null

    @SuppressLint("MissingPermission")
    fun start() {
        if (running) return
        running = true
        worker = thread(name = "mic-meter") {
            val rate = 48_000
            val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val rec = runCatching {
                AudioRecord(MediaRecorder.AudioSource.CAMCORDER, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, max(min, 4096) * 2)
            }.getOrNull()
            if (rec == null || rec.state != AudioRecord.STATE_INITIALIZED) { rec?.release(); running = false; return@thread }
            preferred?.let { rec.preferredDevice = it }
            val buf = ShortArray(rate / 25)   // 40 ms blocks
            runCatching {
                rec.startRecording()
                while (running) {
                    val n = rec.read(buf, 0, buf.size)
                    if (n <= 0) continue
                    var peak = 0
                    for (i in 0 until n) peak = max(peak, abs(buf[i].toInt()))
                    onLevel(dbfs(peak / 32768f))
                }
                rec.stop()
            }
            rec.release()
        }
    }

    /** Restarts on a different mic. */
    fun switchTo(dev: android.media.AudioDeviceInfo?) {
        preferred = dev
        if (running) { stop(); start() }
    }

    fun stop() {
        running = false
        worker?.join(300)
        worker = null
    }

    companion object {
        fun dbfs(linear: Float): Float = if (linear <= 1e-5f) -100f else (20 * log10(linear.toDouble())).toFloat()
    }
}
