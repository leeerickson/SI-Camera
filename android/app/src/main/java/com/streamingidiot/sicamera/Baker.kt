@file:Suppress("UnsafeOptInUsageError")

package com.streamingidiot.sicamera

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import java.io.File

/**
 * "Record with the look": once a clip is saved, a graded copy (look and sky) is made from it
 * at a high bitrate, kept in HDR, through the same path as Export in Clips. The phone's
 * encoder can't be relied on to take a live effect into the recording itself, so this is how
 * the look always ends up in a file. The clean original is kept too. One clip at a time.
 */
object Baker {
    private data class Job(val uri: Uri, val look: Look, val sky: Boolean, val label: String, val matte: Float) {
        val line get() = JobStore.line("video", uri, look, sky, matte, label)
    }
    private val queue = ArrayDeque<Job>()
    private var running = false
    private val main = Handler(Looper.getMainLooper())

    /** Called with a short status line for the camera screen. */
    var onStatus: ((String) -> Unit)? = null

    fun enqueue(ctx: Context, uri: Uri, look: Look, sky: Boolean, label: String, matte: Float = Matte.density(Matte.level(ctx))) {
        val job = Job(uri, look, sky, label, matte)
        JobStore.add(ctx.applicationContext, job.line)
        queue.addLast(job)
        if (!running) next(ctx.applicationContext)
    }

    private fun next(ctx: Context) {
        val job = queue.removeFirstOrNull() ?: run { running = false; return }
        running = true
        val name = listOfNotNull(job.look.label.takeIf { job.look != Look.NATURAL }, "Sky".takeIf { job.sky }, "Matte".takeIf { job.matte > 0f }).joinToString(" + ")
        onStatus?.invoke("Applying $name to the clip…")
        val frame = runCatching {
            android.media.MediaMetadataRetriever().run {
                setDataSource(ctx, job.uri)
                val w = extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                val h = extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                val r = extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                release()
                SkyFrame(rawRotation = r, turnedRotation = 0, rawLandscape = w > h)
            }
        }.getOrDefault(SkyFrame.UPRIGHT)
        val edited = EditedMediaItem.Builder(MediaItem.fromUri(job.uri))
            .setEffects(Effects(emptyList(), listOf(LookEffect(job.look, job.sky, frame, job.matte))))
            .build()
        val out = File(ctx.cacheDir, "bake.mp4").also { it.delete() }
        val transformer = Transformer.Builder(ctx)
            .setVideoMimeType(MimeTypes.VIDEO_H265)
            .setEncoderFactory(
                DefaultEncoderFactory.Builder(ctx)
                    .setRequestedVideoEncoderSettings(VideoEncoderSettings.Builder().setBitrate(exportBitrate(ctx, job.uri)).build())
                    .build()
            )
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    // Copying a 4K file takes a moment: off the main thread.
                    kotlin.concurrent.thread(name = "bake-save") {
                        runCatching { Trimmer.importFile(ctx, out, listOfNotNull(job.look.name.lowercase().takeIf { job.look != Look.NATURAL }, "sky".takeIf { job.sky }, "matte".takeIf { job.matte > 0f }).joinToString("-")) }
                            .onSuccess { u -> main.post { Clips.add(ctx, u, "${job.label} ${name.uppercase()}"); onStatus?.invoke("Saved with $name (the clean original is kept too)") } }
                            .onFailure { e -> main.post { onStatus?.invoke("Couldn't save the graded copy: ${e.message}") } }
                        out.delete()
                        main.post { JobStore.done(ctx, job.line); next(ctx) }
                    }
                }
                override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                    onStatus?.invoke("Couldn't apply the look: ${exportException.message}. The clip is saved clean; export it from Clips.")
                    main.post { JobStore.done(ctx, job.line); next(ctx) }
                }
            })
            .build()
        val composition = Composition.Builder(EditedMediaItemSequence.Builder(edited).build())
            .setHdrMode(Composition.HDR_MODE_KEEP_HDR)
            .build()
        try { transformer.start(composition, out.absolutePath) } catch (e: Exception) {
            onStatus?.invoke("Couldn't apply the look: ${e.message}. The clip is saved clean; export it from Clips.")
            JobStore.done(ctx, job.line); main.post { next(ctx) }
        }
    }
}

/** Bitrate for a re-encoded clip: HEVC at about 85% of the original's H.264 rate keeps the
 *  detail it was shot with (more for Extreme 4K60, less waste for 1080p). */
fun exportBitrate(ctx: android.content.Context, uri: android.net.Uri): Int {
    val src = runCatching {
        android.media.MediaMetadataRetriever().run {
            setDataSource(ctx, uri)
            val b = extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toLongOrNull()
            release(); b
        }
    }.getOrNull() ?: return 120_000_000
    return (src * 0.85).toLong().coerceIn(40_000_000L, 300_000_000L).toInt()
}
