package com.multiphone.agent

import android.content.Context
import android.content.pm.PackageManager
import org.json.JSONArray
import org.json.JSONObject

/** Thrown when an Android runtime permission is missing; mapped to HTTP 403. */
class PermissionDenied(val permission: String) : Exception("Missing permission $permission")

class BadRequest(msg: String) : Exception(msg)

fun Context.has(perm: String): Boolean =
    checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED

fun Context.need(perm: String) {
    if (!has(perm)) throw PermissionDenied(perm)
}

fun jsonOf(vararg pairs: Pair<String, Any?>): JSONObject {
    val o = JSONObject()
    for ((k, v) in pairs) {
        val clean: Any = when {
            v == null -> JSONObject.NULL
            v is Double && !v.isFinite() -> JSONObject.NULL
            v is Float && !v.isFinite() -> JSONObject.NULL
            else -> v
        }
        o.put(k, clean)
    }
    return o
}

fun JSONArray.toList(): List<JSONObject> = (0 until length()).map { getJSONObject(it) }
