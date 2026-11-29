package be.mygod.vpnhotspot.xray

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
import androidx.core.content.ContextCompat
import be.mygod.vpnhotspot.App.Companion.app
import be.mygod.vpnhotspot.R

/** Keeps Routify alive in the background while the proxy is on, with a visible notification. */
class XrayService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        pending = false
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Routify connection", NotificationManager.IMPORTANCE_LOW))
        val open = packageManager.getLaunchIntentForPackage(packageName)?.let {
  PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }
        val n = Notification.Builder(this, CHANNEL)
  .setContentTitle("Routify is on")
  .setContentText("Routify is running in the background. Tap to open.")
  .setSmallIcon(R.drawable.ic_route)
  .setOngoing(true)
  .setContentIntent(open)
  .build()
        if (Build.VERSION.SDK_INT >= 34) startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(ID, n)
        return START_NOT_STICKY
    }

    companion object {
        private const val CHANNEL = "routify_connection"
        private const val ID = 1701
        @Volatile private var generation = 0
        @Volatile private var pending = false
        private val handler by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }
        fun start() {
            generation++
            pending = true
            ContextCompat.startForegroundService(app, Intent(app, XrayService::class.java))
            // If Android never delivers the start, do not block a later stop forever.
            handler.postDelayed({ pending = false }, 5000)
        }
        /** Stopping right after start would crash Android's "must call startForeground" check, so a stop that comes too early waits. */
        fun stop() {
            if (!pending) { app.stopService(Intent(app, XrayService::class.java)); return }
            val g = generation
            handler.postDelayed({ if (g == generation) app.stopService(Intent(app, XrayService::class.java)) }, 2000)
        }
    }
}
