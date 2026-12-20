package com.streamingidiot.sicamera

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Lossless trim: copies the original compressed frames between two times into a new file.
 *  The start moves back to the nearest keyframe at or before it, since frames before a
 *  keyframe can't be decoded on their own. */
object Trimmer {
    fun newVideoUri(ctx: Context, suffix: String): Uri? {
        val name = "SI_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + "_" + suffix
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/SI Camera")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        return ctx.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
    }

    fun publish(ctx: Context, uri: Uri) {
        ctx.contentResolver.update(uri, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
    }

    /** Copies [src] into a MediaStore file; returns the new Uri. */
    @SuppressLint("WrongConstant")
    fun trim(ctx: Context, src: Uri, startUs: Long, endUs: Long, onProgress: (Float) -> Unit): Uri {
        val out = newVideoUri(ctx, "trim") ?: error("Couldn't create the output file")
        val ex = MediaExtractor()
        try {
            ex.setDataSource(ctx, src, null)
            ctx.contentResolver.openFileDescriptor(out, "rw")!!.use { pfd ->
                val mux = MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                val map = HashMap<Int, Int>()
                var maxInput = 1 shl 20
                for (i in 0 until ex.trackCount) {
                    val f = ex.getTrackFormat(i)
                    val mime = f.getString(android.media.MediaFormat.KEY_MIME) ?: continue
                    if (!mime.startsWith("video/") && !mime.startsWith("audio/")) continue
                    ex.selectTrack(i)
                    map[i] = mux.addTrack(f)
                    if (f.containsKey(android.media.MediaFormat.KEY_MAX_INPUT_SIZE)) maxInput = maxOf(maxInput, f.getInteger(android.media.MediaFormat.KEY_MAX_INPUT_SIZE))
                }
                MediaMetadataRetriever().apply {
                    setDataSource(ctx, src)
                    extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull()?.let { mux.setOrientationHint(it) }
                    release()
                }
                mux.start()
                ex.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                val buf = ByteBuffer.allocate(maxOf(maxInput, 32 shl 20))
                val info = MediaCodec.BufferInfo()
                var first = -1L
                val active = map.keys.toMutableSet()
                while (true) {
                    val t = ex.sampleTime
                    if (t < 0) break
                    val track = ex.sampleTrackIndex
                    if (t > endUs) {
                        // This track is done; keep going until every track has passed the end.
                        ex.unselectTrack(track)
                        active.remove(track)
                        if (active.isEmpty()) break
                        continue
                    }
                    if (first < 0) first = t
                    info.offset = 0
                    info.size = ex.readSampleData(buf, 0)
                    info.presentationTimeUs = t - first
                    info.flags = if (ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                    map[track]?.let { mux.writeSampleData(it, buf, info) }
                    onProgress(((t - startUs).toFloat() / (endUs - startUs)).coerceIn(0f, 1f))
                    if (!ex.advance()) break
                }
                mux.stop(); mux.release()
            }
            publish(ctx, out)
            return out
        } catch (e: Exception) {
            ctx.contentResolver.delete(out, null, null)
            throw e
        } finally {
            ex.release()
        }
    }

    /** Moves a finished file (from Transformer) into Movies › SI Camera. */
    fun importFile(ctx: Context, file: File, suffix: String): Uri {
        val out = newVideoUri(ctx, suffix) ?: error("Couldn't create the output file")
        ctx.contentResolver.openOutputStream(out)!!.use { o -> file.inputStream().use { it.copyTo(o, 1 shl 20) } }
        publish(ctx, out)
        file.delete()
        return out
    }
}
