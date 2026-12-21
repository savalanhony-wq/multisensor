package com.multiphone.agent

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import java.io.IOException

/**
 * Visible foreground service hosting the HTTP/WebSocket server.
 * The notification is persistent and has a Stop action. It is never hidden.
 */
class ServerService : LifecycleService() {

    companion object {
        const val ACTION_STOP = "com.multiphone.agent.STOP"
        const val EXTRA_FROM_BOOT = "fromBoot"
        private const val CHANNEL = "server"
        private const val NOTIF_ID = 1

        @Volatile var running = false
        @Volatile var lastError: String? = null
        @Volatile var runningPort = 0

        fun start(ctx: Context) {
            ContextCompat.startForegroundService(ctx, Intent(ctx, ServerService::class.java))
        }

        fun stop(ctx: Context) {
            ctx.startService(Intent(ctx, ServerService::class.java).setAction(ACTION_STOP))
        }
    }

    private var server: AgentServer? = null
    private var core: Core? = null
    private var wake: PowerManager.WakeLock? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (intent?.action == ACTION_STOP) {
            // a service started with startForegroundService must still call startForeground in time
            if (!running) {
                try { goForeground(buildNotification("Stopping…"), fgTypes(true)) } catch (_: Exception) {}
            }
            stopSelf()
            return START_NOT_STICKY
        }
        if (running) return START_NOT_STICKY

        val port = Prefs.port(this)
        val ip = DeviceInfo.localIps().firstOrNull() ?: "0.0.0.0"
        val fromBoot = intent?.getBooleanExtra(EXTRA_FROM_BOOT, false) == true
        try {
            goForeground(buildNotification("Phone server running on $ip:$port"), fgTypes(fromBoot))
        } catch (e: Exception) {
            lastError = "cannot start foreground service: ${e.message}"
            stopSelf()
            return START_NOT_STICKY
        }

        try {
            val c = Core(applicationContext, this)
            val s = AgentServer(c, port)
            s.start(0, false) // 0 = no socket read timeout (WebSocket needs long-lived reads)
            c.start()
            core = c
            server = s
            running = true
            runningPort = port
            lastError = null
        } catch (e: IOException) {
            lastError = "cannot listen on port $port: ${e.message}"
            stopSelf()
            return START_NOT_STICKY
        } catch (e: Exception) {
            lastError = "start failed: ${e.message}"
            stopSelf()
            return START_NOT_STICKY
        }

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "phoneagent:server").also {
            it.setReferenceCounted(false)
            it.acquire()
        }
        return START_NOT_STICKY
    }

    private fun goForeground(n: Notification, types: Int) {
        ServiceCompat.startForeground(this, NOTIF_ID, n, types)
    }

    /** specialUse always; location/microphone/camera only if the user granted them (and not at boot). */
    private fun fgTypes(fromBoot: Boolean): Int {
        if (Build.VERSION.SDK_INT < 29) return 0
        var t = 0
        if (!fromBoot) {
            if (has(Manifest.permission.ACCESS_FINE_LOCATION) || has(Manifest.permission.ACCESS_COARSE_LOCATION)) {
                t = t or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            }
            if (has(Manifest.permission.RECORD_AUDIO)) t = t or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            if (has(Manifest.permission.CAMERA)) t = t or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        }
        if (Build.VERSION.SDK_INT >= 34) t = t or ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        return t
    }

    private fun has(p: String) = checkSelfPermission(p) == android.content.pm.PackageManager.PERMISSION_GRANTED

    private fun buildNotification(text: String): Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "Phone server", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, ServerService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("Phone Agent")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(Icon.createWithResource(this, R.drawable.ic_stat), "Stop", stop).build())
            .build()
    }

    override fun onBind(intent: Intent): IBinder? {
        super.onBind(intent)
        return null
    }

    override fun onDestroy() {
        try { server?.stop() } catch (_: Exception) {}
        try { core?.stop() } catch (_: Exception) {}
        try { if (wake?.isHeld == true) wake?.release() } catch (_: Exception) {}
        server = null
        core = null
        running = false
        runningPort = 0
        for (c in Hub.clients.toList()) {
            try { c.close(fi.iki.elonen.NanoWSD.WebSocketFrame.CloseCode.GoingAway, "server stopping", false) } catch (_: Exception) {}
        }
        Hub.clients.clear()
        super.onDestroy()
    }
}
