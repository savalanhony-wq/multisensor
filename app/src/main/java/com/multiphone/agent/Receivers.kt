package com.multiphone.agent

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import androidx.core.content.ContextCompat

/** Real-time incoming SMS -> forwarded to connected WebSocket clients. */
class SmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val msgs = Telephony.Sms.Intents.getMessagesFromIntent(intent) ?: return
        if (msgs.isEmpty()) return
        // multipart messages arrive as several PDUs from the same sender: join them
        val byAddress = LinkedHashMap<String, StringBuilder>()
        var ts = System.currentTimeMillis()
        for (m in msgs) {
            val addr = m.originatingAddress ?: "unknown"
            byAddress.getOrPut(addr) { StringBuilder() }.append(m.messageBody ?: "")
            ts = m.timestampMillis
        }
        val sub = intent.getIntExtra("subscription", -1)
            .takeIf { it >= 0 } ?: intent.getIntExtra("android.telephony.extra.SUBSCRIPTION_INDEX", -1)
        for ((addr, body) in byAddress) {
            Hub.broadcast(
                jsonOf(
                    "type" to "sms.received",
                    // the provider row id is not known yet when the broadcast fires; use the arrival time
                    "id" to System.currentTimeMillis(),
                    "address" to addr,
                    "body" to body.toString(),
                    "utcMs" to ts,
                    "subscriptionId" to sub
                )
            )
        }
    }
}

/** Restarts the (visible) foreground service after reboot, only if the user enabled the checkbox. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        if (!Prefs.startOnBoot(context)) return
        val i = Intent(context, ServerService::class.java).putExtra(ServerService.EXTRA_FROM_BOOT, true)
        try {
            ContextCompat.startForegroundService(context, i)
        } catch (_: Exception) {
        }
    }
}
