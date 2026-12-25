@file:Suppress("UnsafeOptInUsageError")

package com.streamingidiot.sicamera

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.media.ExifInterface
import android.net.Uri
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES20
import android.opengl.GLES30
import android.opengl.GLUtils
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/**
 * Puts the look, sky and matte into a photo with the very same shader the video uses, on the
 * GPU, in strips so even a 50 MP picture fits in memory. The saved photo is never touched: the
 * graded one is a second JPEG (quality 100) next to it, with the original's orientation and
 * camera details, and its Ultra HDR gain map when it had one. One photo at a time.
 */
object PhotoGrader {
    data class Job(val uri: Uri, val name: String, val look: Look, val sky: Boolean, val matte: Float) {
        val line get() = JobStore.line("photo", uri, look, sky, matte, name)
    }

    private val queue = ArrayDeque<Job>()
    private var running = false
    private val main = Handler(Looper.getMainLooper())
    var onStatus: ((String) -> Unit)? = null

    fun enqueue(ctx: Context, job: Job) {
        JobStore.add(ctx.applicationContext, job.line)
        queue.addLast(job)
        if (!running) next(ctx.applicationContext)
    }

    private fun next(ctx: Context) {
        val job = queue.removeFirstOrNull() ?: run { running = false; return }
        running = true
        kotlin.concurrent.thread(name = "photo-grade") {
            val result = runCatching { grade(ctx, job) }
            main.post {
                result.onSuccess { onStatus?.invoke("Photo saved with ${describe(job)} (the clean one is kept too)") }
                    .onFailure { e ->
                        onStatus?.invoke(if (e is OutOfMemoryError) "This photo is too big to grade on the phone; the clean one is saved."
                            else "Couldn't grade the photo: ${e.message}. The clean one is saved.")
                    }
                JobStore.done(ctx, job.line)
                next(ctx)
            }
        }
    }

    fun describe(j: Job) = listOfNotNull(
        j.look.label.takeIf { j.look != Look.NATURAL }, "Sky".takeIf { j.sky }, "Matte".takeIf { j.matte > 0f },
    ).joinToString(" + ")

    private fun suffix(j: Job) = listOfNotNull(
        j.look.name.lowercase().takeIf { j.look != Look.NATURAL }, "sky".takeIf { j.sky }, "matte".takeIf { j.matte > 0f },
    ).joinToString("-")

    private fun grade(ctx: Context, job: Job) {
        val cr = ctx.contentResolver
        val exif = cr.openInputStream(job.uri)!!.use { ExifInterface(it) }
        val rotation = when (exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90
            ExifInterface.ORIENTATION_ROTATE_180 -> 180
            ExifInterface.ORIENTATION_ROTATE_270 -> 270
            else -> 0
        }
        val opts = BitmapFactory.Options().apply { inMutable = true; inPreferredConfig = Bitmap.Config.ARGB_8888 }
        val bmp = cr.openInputStream(job.uri)!!.use { BitmapFactory.decodeStream(it, null, opts) } ?: error("couldn't read the photo")
        try {
            // Which way is up in the stored picture (texture y runs down the bitmap here).
            val up = when (rotation) {
                90 -> floatArrayOf(-1f, 0f)    // the stored left edge is the top of the world
                180 -> floatArrayOf(0f, 1f)
                270 -> floatArrayOf(1f, 0f)
                else -> floatArrayOf(0f, -1f)
            }
            Gpu().use { it.run(bmp, job, up) }
            val tmp = File(ctx.cacheDir, "grade.jpg")
            tmp.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 100, it) }   // keeps a gain map (Android 14+)
            copyExif(exif, tmp)
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, job.name + " " + suffix(job))
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/SI Camera")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val out = cr.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: error("couldn't make the file")
            cr.openOutputStream(out)!!.use { o -> tmp.inputStream().use { it.copyTo(o) } }
            cr.update(out, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
            tmp.delete()
        } finally {
            bmp.recycle()
        }
    }

    private val EXIF_TAGS = listOf(
        ExifInterface.TAG_ORIENTATION, ExifInterface.TAG_MAKE, ExifInterface.TAG_MODEL, ExifInterface.TAG_DATETIME,
        ExifInterface.TAG_DATETIME_ORIGINAL, ExifInterface.TAG_DATETIME_DIGITIZED, ExifInterface.TAG_OFFSET_TIME_ORIGINAL,
        ExifInterface.TAG_EXPOSURE_TIME, ExifInterface.TAG_F_NUMBER, ExifInterface.TAG_ISO_SPEED_RATINGS,
        ExifInterface.TAG_FOCAL_LENGTH, ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, ExifInterface.TAG_WHITE_BALANCE,
        ExifInterface.TAG_EXPOSURE_BIAS_VALUE, ExifInterface.TAG_FLASH,
        ExifInterface.TAG_GPS_LATITUDE, ExifInterface.TAG_GPS_LATITUDE_REF, ExifInterface.TAG_GPS_LONGITUDE,
        ExifInterface.TAG_GPS_LONGITUDE_REF, ExifInterface.TAG_GPS_ALTITUDE, ExifInterface.TAG_GPS_ALTITUDE_REF,
    )

    private fun copyExif(from: ExifInterface, file: File) {
        runCatching {
            val to = ExifInterface(file.absolutePath)
            for (t in EXIF_TAGS) from.getAttribute(t)?.let { to.setAttribute(t, it) }
            to.setAttribute(ExifInterface.TAG_SOFTWARE, "SI Camera")
            to.saveAttributes()
        }
    }

    /** A small off-screen GL ES 3 context that runs [LookShader] over a bitmap, strip by strip. */
    private class Gpu : AutoCloseable {
        private val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        private val context: android.opengl.EGLContext
        private val surface: android.opengl.EGLSurface

        init {
            val v = IntArray(2)
            check(EGL14.eglInitialize(display, v, 0, v, 1)) { "no EGL" }
            val cfgs = arrayOfNulls<EGLConfig>(1); val n = IntArray(1)
            val attrs = intArrayOf(
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, 0x40 /* EGL_OPENGL_ES3_BIT_KHR */, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_NONE,
            )
            check(EGL14.eglChooseConfig(display, attrs, 0, cfgs, 0, 1, n, 0) && n[0] > 0) { "no GL config" }
            context = EGL14.eglCreateContext(display, cfgs[0], EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
            check(context != EGL14.EGL_NO_CONTEXT) { "no GL context" }
            surface = EGL14.eglCreatePbufferSurface(display, cfgs[0], intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
            check(EGL14.eglMakeCurrent(display, surface, surface, context)) { "GL context won't start" }
        }

        fun run(bmp: Bitmap, job: Job, up: FloatArray) {
            val w = bmp.width; val h = bmp.height
            val maxTex = IntArray(1).also { GLES20.glGetIntegerv(GLES20.GL_MAX_TEXTURE_SIZE, it, 0) }[0]
            check(w <= maxTex) { "picture wider than the GPU allows ($w px)" }
            val scale = min(w, h) / 1080f
            val margin = ceil(4 * 1.5 * scale).toInt() + 4     // the Film softening reaches this far
            val strip = max(256, min(1024, maxTex - 2 * margin))

            val program = GlProgram(LookShader.VERTEX, LookShader.FRAGMENT)
            program.setBufferAttribute("aFramePosition", GlUtil.getNormalizedCoordinateBounds(), GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE)
            val tex = IntArray(2); GLES20.glGenTextures(2, tex, 0)
            val fbo = IntArray(1); GLES20.glGenFramebuffers(1, fbo, 0)
            val out = ByteBuffer.allocateDirect(w * strip * 4).order(ByteOrder.nativeOrder())
            var pending: Pair<Int, Bitmap>? = null   // a graded strip waits until its rows aren't needed as input
            val canvas = Canvas(bmp)
            try {
                var y0 = 0
                while (y0 < h) {
                    val y1 = min(h, y0 + strip)
                    val ys = max(0, y0 - margin); val ye = min(h, y1 + margin)
                    val src = Bitmap.createBitmap(bmp, 0, ys, w, ye - ys)
                    pending?.let { (py, pb) -> canvas.drawBitmap(pb, 0f, py.toFloat(), null); pb.recycle() }
                    pending = null

                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex[0])
                    for ((k, v) in listOf(GLES20.GL_TEXTURE_MIN_FILTER to GLES20.GL_LINEAR, GLES20.GL_TEXTURE_MAG_FILTER to GLES20.GL_LINEAR,
                        GLES20.GL_TEXTURE_WRAP_S to GLES20.GL_CLAMP_TO_EDGE, GLES20.GL_TEXTURE_WRAP_T to GLES20.GL_CLAMP_TO_EDGE))
                        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, k, v)
                    GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, src, 0)
                    src.recycle()

                    val sh = ye - ys
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex[1])
                    GLES30.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, sh, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
                    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo[0])
                    GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, tex[1], 0)
                    GLES20.glViewport(0, 0, w, sh)

                    program.use()
                    program.setSamplerTexIdUniform("uTexSampler", tex[0], 0)
                    program.setIntUniform("uLook", job.look.ordinal)
                    program.setIntUniform("uHdr", 0)
                    program.setIntUniform("uSky", if (job.sky) 1 else 0)
                    program.setFloatsUniform("uTexel", floatArrayOf(1f / w, 1f / sh))
                    program.setFloatUniform("uScale", scale)
                    program.setFloatsUniform("uUp", up)
                    program.setFloatUniform("uMatte", job.matte)
                    program.setFloatUniform("uAspect", w.toFloat() / h)
                    program.setFloatsUniform("uRegion", floatArrayOf(0f, ys.toFloat() / h, 1f, sh.toFloat() / h))
                    program.bindAttributesAndUniforms()
                    GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

                    // Texture row r = bitmap row ys + r, and the framebuffer keeps that order.
                    out.clear()
                    GLES20.glReadPixels(0, y0 - ys, w, y1 - y0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, out)
                    val err = GLES20.glGetError()
                    check(err == GLES20.GL_NO_ERROR) { "GPU error $err" }
                    out.rewind()
                    val graded = Bitmap.createBitmap(w, y1 - y0, Bitmap.Config.ARGB_8888)
                    graded.copyPixelsFromBuffer(out)
                    pending = y0 to graded
                    y0 = y1
                }
                pending?.let { (py, pb) -> canvas.drawBitmap(pb, 0f, py.toFloat(), null); pb.recycle() }
            } finally {
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
                GLES20.glDeleteFramebuffers(1, fbo, 0)
                GLES20.glDeleteTextures(2, tex, 0)
                program.delete()
            }
        }

        override fun close() {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(display, surface)
            EGL14.eglDestroyContext(display, context)
            EGL14.eglReleaseThread()
        }
    }
}
