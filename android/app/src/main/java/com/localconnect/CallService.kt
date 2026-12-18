package com.localconnect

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
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

/** Tracks whether any Activity is visible (used to decide if an incoming call needs a notification). */
object AppVisibility {
    @Volatile var startedActivities = 0
    val foreground get() = startedActivities > 0
}

/**
 * Foreground service that keeps the process (signaling server / socket / call) alive while the app
 * is backgrounded. Two modes:
 *   session -> connectedDevice type   (server running or client connected, no call)
 *   call    -> camera|microphone|connectedDevice (Android only lets background apps keep using the
 *              camera/mic while such a service is running)
 */
class CallService : Service() {

    companion object {
        private const val TAG = "LocalConnect"
        private const val CH_SESSION = "lc_session"
        private const val CH_INCOMING = "lc_incoming"
        private const val ID_FG = 4101
        private const val ID_INCOMING = 4102
        private const val EXTRA_MODE = "mode"
        private const val EXTRA_TEXT = "text"
        const val ACTION_END_CALL = "com.localconnect.END_CALL"

        fun apply(ctx: Context, mode: String, text: String) {
            val i = Intent(ctx, CallService::class.java).putExtra(EXTRA_MODE, mode).putExtra(EXTRA_TEXT, text)
            try {
                if (mode == "stop") ctx.stopService(i) else ContextCompat.startForegroundService(ctx, i)
            } catch (e: Exception) {
                // e.g. ForegroundServiceStartNotAllowedException when upgrading from the background.
                Log.w(TAG, "Could not update foreground service ($mode): ${e.message}")
            }
        }

        private fun ensureChannels(ctx: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val nm = ctx.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(CH_SESSION, "Session", NotificationManager.IMPORTANCE_LOW))
            nm.createNotificationChannel(NotificationChannel(CH_INCOMING, "Incoming calls", NotificationManager.IMPORTANCE_HIGH))
        }

        private fun openAppIntent(ctx: Context): PendingIntent {
            val launch = Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            return PendingIntent.getActivity(ctx, 0, launch, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        }

        fun showIncoming(ctx: Context) {
            if (AppVisibility.foreground) return // the in-app incoming-call screen is already visible
            ensureChannels(ctx)
            val n = NotificationCompat.Builder(ctx, CH_INCOMING)
                .setSmallIcon(android.R.drawable.stat_sys_phone_call)
                .setContentTitle("Incoming video call")
                .setContentText("Tap to answer")
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setContentIntent(openAppIntent(ctx))
                .setFullScreenIntent(openAppIntent(ctx), true)
                .setAutoCancel(true)
                .build()
            try {
                if (NotificationManagerCompat.from(ctx).areNotificationsEnabled()) {
                    NotificationManagerCompat.from(ctx).notify(ID_INCOMING, n)
                }
            } catch (_: SecurityException) {
            }
        }

        fun cancelIncoming(ctx: Context) {
            NotificationManagerCompat.from(ctx).cancel(ID_INCOMING)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_END_CALL) {
            CallController.get(this).post {
                CallController.get(this).endCall(object : Reply {
                    override fun ok(value: Any?) {}
                    override fun fail(code: String, message: String) {}
                })
            }
        }
        val mode = intent?.getStringExtra(EXTRA_MODE) ?: "session"
        val text = intent?.getStringExtra(EXTRA_TEXT) ?: "LocalConnect"
        if (mode == "stop") {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        ensureChannels(this)
        val b = NotificationCompat.Builder(this, CH_SESSION)
            .setSmallIcon(android.R.drawable.stat_sys_phone_call)
            .setContentTitle("LocalConnect")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(openAppIntent(this))
        if (mode == "call") {
            val endIntent = Intent(this, CallService::class.java).setAction(ACTION_END_CALL)
            b.addAction(0, "End call", PendingIntent.getService(this, 1, endIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
        }
        val notification: Notification = b.build()

        val connected = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0
        val full = if (Build.VERSION.SDK_INT >= 29) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or connected
        } else 0
        try {
            ServiceCompat.startForeground(this, ID_FG, notification, if (mode == "call") full else connected)
        } catch (e: Exception) {
            Log.w(TAG, "startForeground($mode) failed: ${e.message}")
            try {
                ServiceCompat.startForeground(this, ID_FG, notification, connected)
            } catch (e2: Exception) {
                Log.w(TAG, "startForeground fallback failed: ${e2.message}")
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }
}
