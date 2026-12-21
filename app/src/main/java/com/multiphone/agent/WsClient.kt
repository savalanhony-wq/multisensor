package com.multiphone.agent

import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoWSD
import org.json.JSONObject
import java.io.IOException

/** One connected control-center WebSocket. */
class WsClient(handshake: NanoHTTPD.IHTTPSession, private val core: Core) : NanoWSD.WebSocket(handshake) {

    @Volatile var wantsLocation = false
    @Volatile var wantsBattery = false
    @Volatile var wantsNetwork = false
    @Volatile var wantsMic = false
    @Volatile var batteryIntervalMs = 0L
    @Volatile var networkIntervalMs = 0L

    fun sendText(s: String) {
        try {
            send(s)
        } catch (e: IOException) {
            try { close(NanoWSD.WebSocketFrame.CloseCode.InternalServerError, "send failed", false) } catch (_: Exception) {}
        }
    }

    fun sendBytes(b: ByteArray) {
        try {
            send(b)
        } catch (e: IOException) {
            try { close(NanoWSD.WebSocketFrame.CloseCode.InternalServerError, "send failed", false) } catch (_: Exception) {}
        }
    }

    override fun onOpen() {
        Hub.clients.add(this)
        core.schedulePeriodic()
        sendText(
            jsonOf(
                "type" to "hello",
                "deviceId" to Prefs.deviceId(core.ctx),
                "name" to Prefs.name(core.ctx),
                "agentVersion" to BuildConfigInfo.VERSION
            ).toString()
        )
    }

    override fun onClose(code: NanoWSD.WebSocketFrame.CloseCode?, reason: String?, initiatedByRemote: Boolean) {
        Hub.clients.remove(this)
        core.releaseClient(this)
    }

    override fun onMessage(message: NanoWSD.WebSocketFrame) {
        try {
            if (message.opCode == NanoWSD.WebSocketFrame.OpCode.Binary) {
                core.audio.playFrame(message.binaryPayload)
                return
            }
            val text = message.textPayload ?: return
            handle(JSONObject(text))
        } catch (e: PermissionDenied) {
            sendText(jsonOf("type" to "error", "message" to "permission_denied: ${e.permission}").toString())
        } catch (e: Exception) {
            sendText(jsonOf("type" to "error", "message" to (e.message ?: e.javaClass.simpleName)).toString())
        }
    }

    private fun handle(m: JSONObject) {
        when (m.optString("type")) {
            "sensors.subscribe" -> {
                val arr = m.optJSONArray("sensors")
                val map = HashMap<Int, Float>()
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val o = arr.getJSONObject(i)
                        map[o.getInt("id")] = o.optDouble("rateHz", 0.0).toFloat()
                    }
                }
                core.sensors.setSubscription(this, map)
            }
            "location.start" -> {
                core.ctx.need(android.Manifest.permission.ACCESS_FINE_LOCATION)
                wantsLocation = true
                core.location.start(m.optLong("intervalMs", 1000L))
            }
            "location.stop" -> {
                wantsLocation = false
                core.location.stopIfUnused()
            }
            "battery.start" -> {
                batteryIntervalMs = m.optLong("intervalMs", 5000L).coerceAtLeast(500L)
                wantsBattery = true
                core.schedulePeriodic()
            }
            "battery.stop" -> wantsBattery = false
            "network.start" -> {
                networkIntervalMs = m.optLong("intervalMs", 2000L).coerceAtLeast(500L)
                wantsNetwork = true
                core.schedulePeriodic()
            }
            "network.stop" -> wantsNetwork = false
            "audio.start" -> {
                core.ctx.need(android.Manifest.permission.RECORD_AUDIO)
                wantsMic = true
                core.audio.startMic(m.optInt("sampleRate", 16000))
            }
            "audio.stop" -> {
                wantsMic = false
                core.audio.stopMicIfUnused()
            }
            "speaker.start" -> core.audio.startSpeaker(m.optInt("sampleRate", 16000))
            "speaker.stop" -> core.audio.stopSpeaker()
            "ping" -> sendText(
                jsonOf(
                    "type" to "pong",
                    "t" to m.opt("t"),
                    "utcMs" to System.currentTimeMillis(),
                    "elapsedNs" to android.os.SystemClock.elapsedRealtimeNanos()
                ).toString()
            )
        }
    }

    override fun onPong(pong: NanoWSD.WebSocketFrame?) {}

    override fun onException(exception: IOException?) {}
}

object BuildConfigInfo {
    const val VERSION = "1.0.0"
}
