package com.multiphone.agent

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.HandlerThread
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner

/** Holds every controller; lives as long as ServerService. */
class Core(val ctx: Context, val owner: LifecycleOwner) {

    val device = DeviceInfo(ctx)
    val sensors = SensorStreamer(ctx)
    val location = LocationStreamer(ctx)
    val telephony = TelephonyController(ctx)
    val media = MediaController(ctx)
    val audio = AudioStreamer()
    val camera = CameraSnapshot(ctx)

    private val thread = HandlerThread("core-periodic").also { it.start() }
    private val handler = Handler(thread.looper)
    private var periodicRunning = false
    private var lastBatteryPush = 0L
    private var lastNetworkPush = 0L
    private var lastPing = 0L

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) {
            // pushed on change to everybody (protocol: "battery also pushed on change")
            Hub.broadcast(device.battery().put("type", "battery"))
        }
    }

    private val periodic = object : Runnable {
        override fun run() {
            val now = System.currentTimeMillis()
            var anyAlive = false
            val bat = Hub.clients.filter { it.wantsBattery }
            if (bat.isNotEmpty()) {
                anyAlive = true
                val iv = bat.minOf { it.batteryIntervalMs }
                if (now - lastBatteryPush >= iv) {
                    lastBatteryPush = now
                    val msg = device.battery().put("type", "battery").toString()
                    bat.forEach { it.sendText(msg) }
                }
            }
            val net = Hub.clients.filter { it.wantsNetwork }
            if (net.isNotEmpty()) {
                anyAlive = true
                val iv = net.minOf { it.networkIntervalMs }
                if (now - lastNetworkPush >= iv) {
                    lastNetworkPush = now
                    val msg = device.network().put("type", "network").toString()
                    net.forEach { it.sendText(msg) }
                }
            }
            // keep the WebSocket alive (NanoWSD sockets are read with a timeout)
            if (now - lastPing >= 3000L) {
                lastPing = now
                for (c in Hub.clients) {
                    try { c.ping(ByteArray(0)) } catch (_: Exception) {}
                }
            }
            if (Hub.clients.isNotEmpty() || anyAlive) {
                handler.postDelayed(this, 500L)
            } else {
                periodicRunning = false
            }
        }
    }

    fun schedulePeriodic() {
        synchronized(this) {
            if (!periodicRunning) {
                periodicRunning = true
                handler.post(periodic)
            }
        }
    }

    fun start() {
        ContextCompat.registerReceiver(
            ctx, batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED), ContextCompat.RECEIVER_EXPORTED
        )
        telephony.register()
        schedulePeriodic()
    }

    fun releaseClient(c: WsClient) {
        sensors.removeClient(c)
        c.wantsLocation = false
        c.wantsMic = false
        location.stopIfUnused()
        audio.stopMicIfUnused()
    }

    fun stop() {
        try { ctx.unregisterReceiver(batteryReceiver) } catch (_: Exception) {}
        telephony.unregister()
        sensors.shutdown()
        location.shutdown()
        audio.shutdown()
        media.shutdown()
        handler.removeCallbacksAndMessages(null)
        thread.quitSafely()
    }
}
