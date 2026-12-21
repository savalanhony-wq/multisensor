package com.multiphone.agent

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.Cursor
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.Telephony
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.telephony.SmsManager
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** Calls, SMS, call log, contacts. All methods throw PermissionDenied when a permission is missing. */
@Suppress("DEPRECATION")
class TelephonyController(private val ctx: Context) {

    companion object {
        const val ACTION_SMS_SENT = "com.multiphone.agent.SMS_SENT"
        const val ACTION_SMS_DELIVERED = "com.multiphone.agent.SMS_DELIVERED"
    }

    private val telecom = ctx.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
    private val audio = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    // ---------------- call state ----------------

    @Volatile private var state = "idle"
    @Volatile private var number: String? = null
    @Volatile private var callSubId: Int? = null

    fun callState(): JSONObject = jsonOf(
        "state" to state,
        "number" to number,
        "subscriptionId" to callSubId,
        "speaker" to audio.isSpeakerphoneOn,
        "muted" to audio.isMicrophoneMute
    )

    /**
     * ACTION_PHONE_STATE_CHANGED carries the state and (with READ_CALL_LOG on API 28+) the number.
     * The "subscription" extra is an undocumented-but-stable key set by the telephony stack; best effort.
     */
    private val phoneStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) {
            if (i == null) return
            val s = i.getStringExtra(TelephonyManager.EXTRA_STATE) ?: return
            val n = i.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER)
            val sub = i.getIntExtra("subscription", -1).takeIf { it >= 0 }
                ?: i.getIntExtra("android.telephony.extra.SUBSCRIPTION_INDEX", -1).takeIf { it >= 0 }
            state = when (s) {
                TelephonyManager.EXTRA_STATE_RINGING -> "ringing"
                TelephonyManager.EXTRA_STATE_OFFHOOK -> "offhook"
                else -> "idle"
            }
            if (!n.isNullOrEmpty()) number = n
            if (sub != null) callSubId = sub
            if (state == "idle") {
                number = null
                callSubId = null
            }
            Hub.broadcast(
                jsonOf("type" to "call.state", "state" to state, "number" to number, "subscriptionId" to callSubId)
            )
        }
    }

    private val smsStatusReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) {
            if (i == null) return
            val jobId = i.getIntExtra("job", -1)
            val job = jobs[jobId] ?: return
            val ok = resultCode == Activity.RESULT_OK
            if (i.action == ACTION_SMS_SENT) {
                if (!ok) {
                    if (!job.failed) {
                        job.failed = true
                        report(job, "failed", "sendError code $resultCode")
                    }
                } else if (job.sentCount.incrementAndGet() == job.parts && !job.failed) {
                    report(job, "sent", null)
                }
            } else if (i.action == ACTION_SMS_DELIVERED) {
                if (ok && job.deliveredCount.incrementAndGet() == job.parts) {
                    report(job, "delivered", null)
                    jobs.remove(jobId)
                } else if (!ok) {
                    report(job, "failed", "delivery failed")
                }
            }
        }
    }

    fun register() {
        ContextCompat.registerReceiver(
            ctx, phoneStateReceiver, IntentFilter(TelephonyManager.ACTION_PHONE_STATE_CHANGED),
            ContextCompat.RECEIVER_EXPORTED
        )
        val f = IntentFilter().apply {
            addAction(ACTION_SMS_SENT)
            addAction(ACTION_SMS_DELIVERED)
        }
        ContextCompat.registerReceiver(ctx, smsStatusReceiver, f, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    fun unregister() {
        try { ctx.unregisterReceiver(phoneStateReceiver) } catch (_: Exception) {}
        try { ctx.unregisterReceiver(smsStatusReceiver) } catch (_: Exception) {}
    }

    // ---------------- calls ----------------

    /**
     * Pick the PhoneAccountHandle that belongs to a subscription id.
     * API 30+: TelephonyManager.createForPhoneAccountHandle(handle).subscriptionId == subId (exact).
     * API 26-29: no public mapping, so we fall back to the order of call-capable accounts sorted by the
     * SIM slot of the requested subscription (works on virtually all dual-SIM phones).
     * Returns null if nothing matches -> Android uses the default/ask-every-time SIM.
     */
    @SuppressLint("MissingPermission")
    private fun phoneAccountFor(subId: Int): PhoneAccountHandle? {
        val handles: List<PhoneAccountHandle> = try {
            telecom.callCapablePhoneAccounts
        } catch (e: SecurityException) {
            throw PermissionDenied(Manifest.permission.READ_PHONE_STATE)
        }
        val tm = ctx.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
        if (Build.VERSION.SDK_INT >= 30) {
            for (h in handles) {
                try {
                    if (tm.createForPhoneAccountHandle(h)?.subscriptionId == subId) return h
                } catch (_: Exception) {
                }
            }
        }
        val sims = DeviceInfo(ctx).sims()
        var slot = -1
        for (i in 0 until sims.length()) {
            val o = sims.getJSONObject(i)
            if (o.getInt("subscriptionId") == subId) slot = o.getInt("slot")
        }
        if (slot >= 0 && slot < handles.size) return handles[slot]
        return null
    }

    @SuppressLint("MissingPermission")
    fun dial(number: String, subId: Int?) {
        if (number.isBlank()) throw BadRequest("number is required")
        ctx.need(Manifest.permission.CALL_PHONE)
        val extras = Bundle()
        if (subId != null && subId >= 0) {
            ctx.need(Manifest.permission.READ_PHONE_STATE)
            val h = phoneAccountFor(subId)
            if (h != null) extras.putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, h)
        }
        telecom.placeCall(Uri.fromParts("tel", number, null), extras)
    }

    @SuppressLint("MissingPermission")
    fun answer() {
        ctx.need(Manifest.permission.ANSWER_PHONE_CALLS)
        telecom.acceptRingingCall()
    }

    @SuppressLint("MissingPermission")
    fun end() {
        ctx.need(Manifest.permission.ANSWER_PHONE_CALLS)
        if (Build.VERSION.SDK_INT >= 28) {
            if (!telecom.endCall()) throw IllegalStateException("no active call to end")
        } else {
            throw UnsupportedOperationException("endCall needs Android 9+")
        }
    }

    /**
     * Best effort: a third-party app is not the in-call UI, so some ROMs ignore this.
     * Call audio itself can NOT be captured or injected by normal apps.
     */
    fun speaker(on: Boolean) {
        audio.mode = if (state == "idle") audio.mode else AudioManager.MODE_IN_CALL
        audio.isSpeakerphoneOn = on
    }

    fun mute(on: Boolean) {
        audio.isMicrophoneMute = on
    }

    fun callLog(limit: Int): JSONArray {
        ctx.need(Manifest.permission.READ_CALL_LOG)
        val arr = JSONArray()
        val proj = arrayOf(
            CallLog.Calls.NUMBER, CallLog.Calls.CACHED_NAME, CallLog.Calls.TYPE,
            CallLog.Calls.DURATION, CallLog.Calls.DATE, CallLog.Calls.PHONE_ACCOUNT_ID
        )
        ctx.contentResolver.query(CallLog.Calls.CONTENT_URI, proj, null, null, "date DESC")?.use { c ->
            var n = 0
            while (c.moveToNext() && n < limit) {
                val type = when (c.getInt(2)) {
                    CallLog.Calls.INCOMING_TYPE -> "incoming"
                    CallLog.Calls.OUTGOING_TYPE -> "outgoing"
                    CallLog.Calls.MISSED_TYPE -> "missed"
                    CallLog.Calls.REJECTED_TYPE -> "rejected"
                    else -> "other"
                }
                arr.put(
                    jsonOf(
                        "number" to c.getString(0),
                        "name" to c.getString(1),
                        "type" to type,
                        "durationSec" to c.getLong(3),
                        "utcMs" to c.getLong(4),
                        "subscriptionId" to (c.getString(5)?.toIntOrNull() ?: -1)
                    )
                )
                n++
            }
        }
        return arr
    }

    // ---------------- SMS ----------------

    private class SmsJob(val to: String, val subId: Int, val parts: Int) {
        val sentCount = AtomicInteger()
        val deliveredCount = AtomicInteger()
        @Volatile var failed = false
    }

    private val jobs = ConcurrentHashMap<Int, SmsJob>()
    private val jobSeq = AtomicInteger(1)

    private fun report(job: SmsJob, status: String, err: String?) {
        val o = jsonOf("type" to "sms.sent", "to" to job.to, "status" to status, "subscriptionId" to job.subId)
        if (err != null) o.put("error", err)
        Hub.broadcast(o)
    }

    @SuppressLint("MissingPermission")
    fun sendSms(to: String, text: String, subId: Int?): Int {
        if (to.isBlank() || text.isEmpty()) throw BadRequest("to and text are required")
        ctx.need(Manifest.permission.SEND_SMS)
        val mgr: SmsManager = if (subId != null && subId >= 0) {
            SmsManager.getSmsManagerForSubscriptionId(subId)
        } else if (Build.VERSION.SDK_INT >= 31) {
            ctx.getSystemService(SmsManager::class.java)
        } else {
            SmsManager.getDefault()
        }
        val parts = mgr.divideMessage(text)
        val id = jobSeq.getAndIncrement()
        jobs[id] = SmsJob(to, subId ?: -1, parts.size)
        val sent = ArrayList<PendingIntent>()
        val delivered = ArrayList<PendingIntent>()
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        for (k in parts.indices) {
            val si = Intent(ACTION_SMS_SENT).setPackage(ctx.packageName).putExtra("job", id)
            val di = Intent(ACTION_SMS_DELIVERED).setPackage(ctx.packageName).putExtra("job", id)
            sent.add(PendingIntent.getBroadcast(ctx, id * 1000 + k, si, flags))
            delivered.add(PendingIntent.getBroadcast(ctx, id * 1000 + 500 + k, di, flags))
        }
        mgr.sendMultipartTextMessage(to, null, parts, sent, delivered)
        return parts.size
    }

    fun readSms(box: String, limit: Int, before: Long?): JSONArray {
        ctx.need(Manifest.permission.READ_SMS)
        val uri: Uri = when (box) {
            "inbox" -> Telephony.Sms.Inbox.CONTENT_URI
            "sent" -> Telephony.Sms.Sent.CONTENT_URI
            else -> Telephony.Sms.CONTENT_URI
        }
        val proj = arrayOf("_id", "address", "body", "date", "type", "sub_id", "read")
        val sel = if (before != null) "date < ?" else null
        val args = if (before != null) arrayOf(before.toString()) else null
        val arr = JSONArray()
        ctx.contentResolver.query(uri, proj, sel, args, "date DESC")?.use { c ->
            var n = 0
            while (c.moveToNext() && n < limit) {
                val t = c.getInt(4)
                val tn = when (t) {
                    Telephony.Sms.MESSAGE_TYPE_INBOX -> "inbox"
                    Telephony.Sms.MESSAGE_TYPE_SENT -> "sent"
                    else -> continue
                }
                arr.put(
                    jsonOf(
                        "id" to c.getLong(0),
                        "address" to c.getString(1),
                        "body" to c.getString(2),
                        "utcMs" to c.getLong(3),
                        "type" to tn,
                        "subscriptionId" to c.getInt(5),
                        "read" to (c.getInt(6) == 1)
                    )
                )
                n++
            }
        }
        return arr
    }

    // ---------------- contacts ----------------

    fun contacts(q: String?, limit: Int): JSONArray {
        ctx.need(Manifest.permission.READ_CONTACTS)
        val proj = arrayOf(
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER
        )
        val sel = if (!q.isNullOrEmpty()) "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?" else null
        val args = if (!q.isNullOrEmpty()) arrayOf("%$q%") else null
        val map = LinkedHashMap<String, MutableList<String>>()
        ctx.contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI, proj, sel, args,
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " ASC"
        )?.use { c: Cursor ->
            while (c.moveToNext()) {
                val name = c.getString(0) ?: continue
                val num = c.getString(1) ?: continue
                if (!map.containsKey(name) && map.size >= limit) continue
                map.getOrPut(name) { ArrayList() }.let { if (!it.contains(num)) it.add(num) }
            }
        }
        val arr = JSONArray()
        for ((name, nums) in map) arr.put(jsonOf("name" to name, "numbers" to JSONArray(nums)))
        return arr
    }
}
