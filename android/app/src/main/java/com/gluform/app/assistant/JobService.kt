package com.gluform.app.assistant

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import com.gluform.app.Diagnostics
import com.gluform.app.MainActivity
import com.gluform.app.R

/**
 * Tells Android that the owner started a paid job, so it keeps the app's network and processor
 * time while another app is in front. It holds no job data. Saved jobs are the real protection
 * if Android still ends the app.
 */
class JobService : Service() {
    private var wake: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        instance = this
        // Always enter the foreground first. Android ends apps that skip it, even for a stop.
        runCatching {
            val n = progress(this,text)
            if (Build.VERSION.SDK_INT >= 29) startForeground(WORKING,n,ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            else startForeground(WORKING,n)
        }.onFailure { Diagnostics.event("ai.service","foreground=false reason=${it.javaClass.simpleName}") }
        if (intent?.action == STOP) AssistantController.get(this).stop()
        if (!wanted) { end(); return START_NOT_STICKY }
        if (wake == null) wake = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"gluform:ai-job").apply { setReferenceCounted(false); acquire(6 * 3_600_000L) }
        Diagnostics.event("ai.service","foreground=true")
        return START_NOT_STICKY
    }

    private fun end() {
        runCatching { wake?.takeIf { it.isHeld }?.release() }
        wake = null
        @Suppress("DEPRECATION") stopForeground(true)
        stopSelf()
    }

    /** Android 15 and later allow six hours a day. Checked work is already saved. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        Diagnostics.event("ai.service","timeout=true")
        AssistantController.get(this).stop()
        wanted = false
        end()
    }

    override fun onDestroy() {
        runCatching { wake?.takeIf { it.isHeld }?.release() }
        if (instance === this) instance = null
        super.onDestroy()
    }

    companion object {
        private const val WORKING = 41
        private const val RESULT = 42
        private const val STOP = "com.gluform.app.STOP_JOB"
        private var instance: JobService? = null
        private var wanted = false
        private var text = ""

        private fun manager(c: Context) = c.getSystemService(NotificationManager::class.java)
        private fun channels(c: Context) {
            manager(c).createNotificationChannel(NotificationChannel("ai-working","AI job in progress",NotificationManager.IMPORTANCE_LOW))
            manager(c).createNotificationChannel(NotificationChannel("ai-result","AI job finished or needs you",NotificationManager.IMPORTANCE_DEFAULT))
        }
        private fun open(c: Context) = PendingIntent.getActivity(c,1,
            Intent(c,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP).putExtra("assistant",true),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

        private fun progress(c: Context, line: String): Notification {
            channels(c)
            val stop = PendingIntent.getService(c,2,Intent(c,JobService::class.java).setAction(STOP),PendingIntent.FLAG_IMMUTABLE)
            return Notification.Builder(c,"ai-working").setSmallIcon(R.drawable.ic_job).setContentTitle("Working on your part")
                .setContentText(line).setContentIntent(open(c)).setOngoing(true).setOnlyAlertOnce(true)
                .addAction(Notification.Action.Builder(null,"Stop and keep work",stop).build())
                .also { if (Build.VERSION.SDK_INT >= 31) it.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE) }
                .build()
        }

        fun start(c: Context, line: String) {
            wanted = true
            text = line
            runCatching { manager(c).cancel(RESULT) }
            runCatching { c.startForegroundService(Intent(c,JobService::class.java)) }
                .onFailure { Diagnostics.event("ai.service","started=false reason=${it.javaClass.simpleName}") }
        }

        fun update(c: Context, line: String) {
            if (!wanted || line == text) return
            text = line
            if (instance != null) runCatching { manager(c).notify(WORKING,progress(c,line)) }
        }

        /** Safe even if Android has not delivered the start yet. */
        fun stop() {
            wanted = false
            instance?.end()
        }

        fun result(c: Context, title: String, line: String) {
            channels(c)
            runCatching { manager(c).notify(RESULT,Notification.Builder(c,"ai-result").setSmallIcon(R.drawable.ic_job)
                .setContentTitle(title).setContentText(line).setStyle(Notification.BigTextStyle().bigText(line))
                .setContentIntent(open(c)).setAutoCancel(true).build()) }
        }
    }
}
