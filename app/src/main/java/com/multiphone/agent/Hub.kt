package com.multiphone.agent

import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArraySet

/** Registry of connected WebSocket clients + broadcast helpers. */
object Hub {
    val clients = CopyOnWriteArraySet<WsClient>()

    fun broadcast(msg: JSONObject) {
        val s = msg.toString()
        for (c in clients) c.sendText(s)
    }

    fun broadcastTo(filter: (WsClient) -> Boolean, msg: JSONObject) {
        val s = msg.toString()
        for (c in clients) if (filter(c)) c.sendText(s)
    }

    fun broadcastBinary(filter: (WsClient) -> Boolean, data: ByteArray) {
        for (c in clients) if (filter(c)) c.sendBytes(data)
    }
}
