package com.multiphone.agent

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.telephony.CellSignalStrength
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import org.json.JSONArray
import org.json.JSONObject
import java.net.Inet4Address
import java.net.NetworkInterface

/** Read-only device information: info, battery, network, SIMs, permissions. */
@Suppress("DEPRECATION")
class DeviceInfo(private val ctx: Context) {

    companion object {
        /** Permissions shown in /api/info and in the UI. */
        val ALL_PERMISSIONS: List<String> = buildList {
            add(Manifest.permission.CAMERA)
            add(Manifest.permission.RECORD_AUDIO)
            add(Manifest.permission.ACCESS_FINE_LOCATION)
            add(Manifest.permission.ACCESS_COARSE_LOCATION)
            add(Manifest.permission.READ_PHONE_STATE)
            add(Manifest.permission.READ_PHONE_NUMBERS)
            add(Manifest.permission.CALL_PHONE)
            add(Manifest.permission.ANSWER_PHONE_CALLS)
            add(Manifest.permission.READ_CALL_LOG)
            add(Manifest.permission.SEND_SMS)
            add(Manifest.permission.RECEIVE_SMS)
            add(Manifest.permission.READ_SMS)
            add(Manifest.permission.READ_CONTACTS)
            if (Build.VERSION.SDK_INT >= 29) add(Manifest.permission.ACTIVITY_RECOGNITION)
            add(Manifest.permission.BODY_SENSORS)
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
        }

        fun localIps(): List<String> {
            val out = ArrayList<String>()
            try {
                val en = NetworkInterface.getNetworkInterfaces()
                while (en != null && en.hasMoreElements()) {
                    val ni = en.nextElement()
                    if (!ni.isUp || ni.isLoopback) continue
                    for (a in ni.inetAddresses) {
                        if (a is Inet4Address && !a.isLoopbackAddress) out.add(a.hostAddress ?: continue)
                    }
                }
            } catch (_: Exception) {
            }
            return out
        }

        fun networkTypeName(t: Int): String = when (t) {
            TelephonyManager.NETWORK_TYPE_GPRS -> "GPRS"
            TelephonyManager.NETWORK_TYPE_EDGE -> "EDGE"
            TelephonyManager.NETWORK_TYPE_UMTS -> "UMTS"
            TelephonyManager.NETWORK_TYPE_HSDPA -> "HSDPA"
            TelephonyManager.NETWORK_TYPE_HSUPA -> "HSUPA"
            TelephonyManager.NETWORK_TYPE_HSPA -> "HSPA"
            TelephonyManager.NETWORK_TYPE_HSPAP -> "HSPA+"
            TelephonyManager.NETWORK_TYPE_LTE -> "LTE"
            TelephonyManager.NETWORK_TYPE_NR -> "5G NR"
            TelephonyManager.NETWORK_TYPE_CDMA -> "CDMA"
            TelephonyManager.NETWORK_TYPE_EVDO_0, TelephonyManager.NETWORK_TYPE_EVDO_A,
            TelephonyManager.NETWORK_TYPE_EVDO_B -> "EVDO"
            TelephonyManager.NETWORK_TYPE_GSM -> "GSM"
            TelephonyManager.NETWORK_TYPE_TD_SCDMA -> "TD-SCDMA"
            TelephonyManager.NETWORK_TYPE_IWLAN -> "IWLAN"
            else -> "unknown"
        }
    }

    fun permissionMap(): JSONObject {
        val o = JSONObject()
        for (p in ALL_PERMISSIONS) o.put(p.substringAfterLast('.'), ctx.has(p))
        return o
    }

    fun info(): JSONObject {
        val stat = StatFs(Environment.getDataDirectory().path)
        return jsonOf(
            "deviceId" to Prefs.deviceId(ctx),
            "name" to Prefs.name(ctx),
            "manufacturer" to Build.MANUFACTURER,
            "model" to Build.MODEL,
            "androidVersion" to Build.VERSION.RELEASE,
            "sdkInt" to Build.VERSION.SDK_INT,
            "agentVersion" to BuildConfigInfo.VERSION,
            "ip" to localIps().firstOrNull(),
            "network" to network(),
            "battery" to battery(),
            "storage" to jsonOf("totalBytes" to stat.totalBytes, "freeBytes" to stat.availableBytes),
            "permissions" to permissionMap()
        )
    }

    fun battery(): JSONObject {
        val i: Intent? = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = i?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = i?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val status = i?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val plugged = i?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        val health = i?.getIntExtra(BatteryManager.EXTRA_HEALTH, 0) ?: 0
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
        return jsonOf(
            "percent" to (if (level >= 0 && scale > 0) level * 100 / scale else -1),
            "charging" to charging,
            "plugged" to when (plugged) {
                BatteryManager.BATTERY_PLUGGED_AC -> "ac"
                BatteryManager.BATTERY_PLUGGED_USB -> "usb"
                BatteryManager.BATTERY_PLUGGED_WIRELESS -> "wireless"
                else -> "none"
            },
            "tempC" to ((i?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10.0),
            "voltageMv" to (i?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0) ?: 0),
            "health" to when (health) {
                BatteryManager.BATTERY_HEALTH_GOOD -> "good"
                BatteryManager.BATTERY_HEALTH_OVERHEAT -> "overheat"
                BatteryManager.BATTERY_HEALTH_DEAD -> "dead"
                BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> "over_voltage"
                BatteryManager.BATTERY_HEALTH_COLD -> "cold"
                else -> "unknown"
            },
            "utcMs" to System.currentTimeMillis()
        )
    }

    @SuppressLint("MissingPermission")
    fun network(): JSONObject {
        var type = "none"
        var ssid: String? = null
        var rssi: Int? = null
        var link: Int? = null
        try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val caps = cm.getNetworkCapabilities(cm.activeNetwork)
            if (caps != null) {
                type = when {
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "vpn"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
                    else -> "other"
                }
            }
        } catch (_: Exception) {
        }
        try {
            val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val wi = wm.connectionInfo
            if (wi != null && wi.networkId != -1) {
                // SSID is "<unknown ssid>" unless location permission is granted
                ssid = wi.ssid?.trim('"')
                rssi = wi.rssi
                link = wi.linkSpeed
            }
        } catch (_: Exception) {
        }
        val o = jsonOf("type" to type, "ssid" to ssid, "rssi" to rssi, "linkMbps" to link)
        o.put("cellular", cellular())
        return o
    }

    @SuppressLint("MissingPermission")
    private fun cellular(): JSONArray {
        val arr = JSONArray()
        if (!ctx.has(Manifest.permission.READ_PHONE_STATE)) return arr
        try {
            val tm = ctx.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
            val sims = sims()
            for (idx in 0 until sims.length()) {
                val s = sims.getJSONObject(idx)
                val subId = s.getInt("subscriptionId")
                val t = tm.createForSubscriptionId(subId)
                var dbm: Int? = null
                var level: Int? = null
                if (Build.VERSION.SDK_INT >= 29) {
                    val list: List<CellSignalStrength> = t.signalStrength?.cellSignalStrengths ?: emptyList()
                    val first = list.firstOrNull()
                    if (first != null) {
                        dbm = first.dbm
                        level = first.level
                    }
                }
                arr.put(
                    jsonOf(
                        "sim" to s.optInt("slot"),
                        "subscriptionId" to subId,
                        "networkType" to networkTypeName(try { t.dataNetworkType } catch (_: Exception) { 0 }),
                        "dbm" to dbm,
                        "level" to level,
                        "operator" to t.networkOperatorName
                    )
                )
            }
        } catch (_: Exception) {
        }
        return arr
    }

    @SuppressLint("MissingPermission")
    fun sims(): JSONArray {
        val arr = JSONArray()
        if (!ctx.has(Manifest.permission.READ_PHONE_STATE)) return arr
        try {
            val sm = ctx.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as SubscriptionManager
            val list = sm.activeSubscriptionInfoList ?: return arr
            val defSms = SubscriptionManager.getDefaultSmsSubscriptionId()
            val defVoice = SubscriptionManager.getDefaultVoiceSubscriptionId()
            val defData = SubscriptionManager.getDefaultDataSubscriptionId()
            for (info in list) {
                var number: String? = null
                try {
                    number = if (Build.VERSION.SDK_INT >= 33) {
                        if (ctx.has(Manifest.permission.READ_PHONE_NUMBERS)) sm.getPhoneNumber(info.subscriptionId) else null
                    } else {
                        info.number
                    }
                } catch (_: Exception) {
                }
                arr.put(
                    jsonOf(
                        "subscriptionId" to info.subscriptionId,
                        "slot" to info.simSlotIndex,
                        "carrier" to info.carrierName?.toString(),
                        "number" to number,
                        "countryIso" to info.countryIso,
                        "isDefaultSms" to (info.subscriptionId == defSms),
                        "isDefaultVoice" to (info.subscriptionId == defVoice),
                        "isDefaultData" to (info.subscriptionId == defData)
                    )
                )
            }
        } catch (_: SecurityException) {
        }
        return arr
    }
}
