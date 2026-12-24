package com.streamingidiot.sicamera

import android.view.Choreographer
import kotlin.math.abs

/**
 * Moves zoom toward where the slider points on a critically damped spring, one step
 * per display frame. It starts from rest (ease in), settles without overshoot (ease out),
 * and a top speed keeps even a fast flick of the slider a smooth, steady glide.
 * Positions are slider units, 0..1 (log zoom for the high-res path, linear zoom for CameraX).
 */
class ZoomGlide(private val apply: (Float) -> Unit) : Choreographer.FrameCallback {
    var pos = 0f; private set
    private var vel = 0f
    private var target = 0f
    private var lastNs = 0L
    var running = false; private set
    /** When the last glide landed; the camera reports zoom a few frames late. */
    var landedAt = 0L; private set
    /** Still moving, or landed so recently that the camera's zoom reports are out of date. */
    val busy get() = running || android.os.SystemClock.uptimeMillis() - landedAt < 600

    /** Glide to [t]. */
    fun to(t: Float) {
        target = t.coerceIn(0f, 1f)
        if (!running) { running = true; lastNs = 0L; Choreographer.getInstance().postFrameCallback(this) }
    }

    /** Snap with no motion, for when zoom changed some other way (pinch, a new lens). */
    fun jump(v: Float) {
        if (running) { Choreographer.getInstance().removeFrameCallback(this); running = false }
        pos = v.coerceIn(0f, 1f); target = pos; vel = 0f
    }

    override fun doFrame(ns: Long) {
        if (!running) return
        val dt = if (lastNs == 0L) 1f / 60f else ((ns - lastNs) / 1e9f).coerceIn(0.001f, 0.05f)
        lastNs = ns
        // Two half steps keep the spring steady on slow frames.
        repeat(2) {
            val h = dt / 2
            val a = W * W * (target - pos) - 2f * W * vel
            vel = (vel + a * h).coerceIn(-MAX_SPEED, MAX_SPEED)
            pos += vel * h
        }
        if (abs(target - pos) < 0.0006f && abs(vel) < 0.01f) {
            pos = target; vel = 0f; running = false
            landedAt = android.os.SystemClock.uptimeMillis()
            apply(pos)
            return
        }
        apply(pos)
        Choreographer.getInstance().postFrameCallback(this)
    }

    private companion object {
        /** Spring rate: settles in about 0.6 s. */
        const val W = 8f
        /** Top speed in slider widths per second. */
        const val MAX_SPEED = 1.2f
    }
}

/** True when the camera can apply zoom changes ahead of the request queue (Android 14+). */
fun zoomOverrideOk(chars: android.hardware.camera2.CameraCharacteristics): Boolean {
    if (android.os.Build.VERSION.SDK_INT < 34) return false
    val modes = chars.get(android.hardware.camera2.CameraCharacteristics.CONTROL_AVAILABLE_SETTINGS_OVERRIDES) ?: return false
    return modes.contains(android.hardware.camera2.CameraMetadata.CONTROL_SETTINGS_OVERRIDE_ZOOM)
}
