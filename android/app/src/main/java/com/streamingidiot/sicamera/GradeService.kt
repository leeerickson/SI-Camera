package com.streamingidiot.sicamera

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import androidx.core.content.ContextCompat

/**
 * Keeps the app alive while graded copies (video looks and photo looks) are being made, so
 * Android doesn't close it half way when you leave the camera. It shows a quiet "Applying
 * looks" notification and stops itself as soon as both queues are empty.
 */
class GradeService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Applying looks", NotificationManager.IMPORTANCE_LOW))
        val n = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_gallery)
            .setContentTitle("SI Camera")
            .setContentText("Applying looks to your clips and photos…")
            .setOngoing(true)
            .build()
        val type = if (Build.VERSION.SDK_INT >= 35) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
            else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        runCatching { startForeground(1, n, type) }
        if (!JobStore.busy()) stopSelf()
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) { stopSelf() }

    companion object {
        private const val CHANNEL = "grading"
        fun start(ctx: Context) {
            runCatching { ContextCompat.startForegroundService(ctx, Intent(ctx, GradeService::class.java)) }
        }
        fun stop(ctx: Context) { ctx.stopService(Intent(ctx, GradeService::class.java)) }
    }
}

/**
 * The grading queue on disk: a job is written down when it's queued and crossed off when it's
 * finished (or has failed), so anything cut short by Android is picked up again at next launch.
 */
object JobStore {
    private const val PREFS = "grade_jobs"
    @Volatile private var resumed = false
    private var running = 0

    @Synchronized fun add(ctx: Context, line: String) {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        p.edit().putStringSet("jobs", (p.getStringSet("jobs", emptySet())!! + line)).commit()
        running++
        if (running == 1) GradeService.start(ctx)
    }

    @Synchronized fun done(ctx: Context, line: String) {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        p.edit().putStringSet("jobs", (p.getStringSet("jobs", emptySet())!! - line)).commit()
        running = (running - 1).coerceAtLeast(0)
        if (running == 0) GradeService.stop(ctx)
    }

    @Synchronized fun busy() = running > 0

    /** Once per app start: queue again whatever didn't finish last time. */
    fun resume(ctx: Context) {
        if (resumed) return
        resumed = true
        val lines = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getStringSet("jobs", emptySet())!!.toList()
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove("jobs").commit()
        for (l in lines) {
            val f = l.split('\u001F')
            runCatching {
                val look = Look.valueOf(f[2]); val sky = f[3] == "1"; val matte = f[4].toFloat()
                when (f[0]) {
                    "video" -> Baker.enqueue(ctx, Uri.parse(f[1]), look, sky, f[5], matte)
                    "photo" -> PhotoGrader.enqueue(ctx, PhotoGrader.Job(Uri.parse(f[1]), f[5], look, sky, matte))
                }
            }
        }
    }

    fun line(kind: String, uri: Uri, look: Look, sky: Boolean, matte: Float, text: String) =
        listOf(kind, uri.toString(), look.name, if (sky) "1" else "0", matte.toString(), text).joinToString("\u001F")
}
