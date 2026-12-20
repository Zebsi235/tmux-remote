package com.zebsi.tmuxremote

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager

/**
 * A "call" with the session on screen: the microphone keeps listening and replies keep being
 * spoken while the screen is off and the phone is in a pocket. This service is what lets Android
 * leave the microphone, the processor and the connection running; the talking itself is done by
 * [Call]. It shows a notification with "Hang up" for as long as it runs.
 */
class CallService : Service() {
    private var wake: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    @Suppress("DEPRECATION")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_HANG_UP) {
            Call.end()
            stopSelf()
            return START_NOT_STICKY
        }
        val n = note(this, intent?.getStringExtra("host"), intent?.getStringExtra("title") ?: "the session", "Listening. A pause sends, \"hang up\" ends the call.")
        hostId = intent?.getStringExtra("host")
        if (Build.VERSION.SDK_INT >= 30) startForeground(NOTE_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        else startForeground(NOTE_ID, n)
        if (wake == null) {
            // With a time limit as a safety net: a call left running does not drain the battery for ever.
            wake = (getSystemService(Context.POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "tmuxremote:call").apply { setReferenceCounted(false); acquire(4 * 60 * 60 * 1000L) }
            wifi = (applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager)
                .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "tmuxremote:call").apply { setReferenceCounted(false) }
            runCatching { wifi?.acquire() }
        }
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        CrashLog.note("call service: app swiped away, call goes on")
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        CrashLog.note("call service ended")
        runCatching { if (wake?.isHeld == true) wake?.release() }
        runCatching { if (wifi?.isHeld == true) wifi?.release() }
        super.onDestroy()
    }

    companion object {
        private const val ACTION_HANG_UP = "com.zebsi.tmuxremote.HANG_UP"
        private const val NOTE_ID = 2
        private var hostId: String? = null

        private fun note(ctx: Context, host: String?, title: String, text: String): Notification {
            val open = PendingIntent.getActivity(
                ctx, 3,
                Intent(ctx, TerminalActivity::class.java)
                    .putExtra("host", host)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val hangUp = PendingIntent.getService(
                ctx, 4, Intent(ctx, CallService::class.java).setAction(ACTION_HANG_UP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            return Notification.Builder(ctx, App.CH_CALL)
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle("On call: $title")
                .setContentText(text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(open)
                .addAction(Notification.Action.Builder(null, "Hang up", hangUp).build())
                .build()
        }

        /** Main thread: the notification says what the call is doing now (listening, speaking, reconnecting). */
        fun update(ctx: Context, title: String, text: String) {
            runCatching { ctx.getSystemService(android.app.NotificationManager::class.java).notify(NOTE_ID, note(ctx, hostId, title, text)) }
        }

        /** Must be called while the app is on screen (Android rule for the microphone). False when Android refuses. */
        fun start(ctx: Context, hostId: String, title: String): Boolean = try {
            this.hostId = hostId
            ctx.startForegroundService(Intent(ctx, CallService::class.java).putExtra("host", hostId).putExtra("title", title))
            true
        } catch (e: Exception) {
            CrashLog.note("call service refused: $e")
            false
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, CallService::class.java))
        }
    }
}
