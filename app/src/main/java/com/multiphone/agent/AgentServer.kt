package com.multiphone.agent

import android.Manifest
import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoWSD
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

/** HTTP REST API + WebSocket (/ws) as described in docs/PROTOCOL.md. */
class AgentServer(private val core: Core, port: Int) : NanoWSD(port) {

    private object TooMany : NanoHTTPD.Response.IStatus {
        override fun getRequestStatus() = 429
        override fun getDescription() = "429 Too Many Requests"
    }

    private val tokens = ConcurrentHashMap<String, Long>()
    private class Fail(var count: Int = 0, var lockedUntil: Long = 0L)
    private val fails = ConcurrentHashMap<String, Fail>()
    private val rnd = SecureRandom()

    companion object {
        private const val TOKEN_TTL_MS = 24L * 3600 * 1000
        private const val MAX_FAILS = 5
        private const val LOCK_MS = 60_000L
    }

    // ------------------------------------------------------------------ helpers

    private fun json(status: NanoHTTPD.Response.IStatus, body: String): NanoHTTPD.Response =
        NanoHTTPD.newFixedLengthResponse(status, "application/json; charset=utf-8", body)

    private fun okJson(o: JSONObject = JSONObject().put("ok", true)) = json(NanoHTTPD.Response.Status.OK, o.toString())
    private fun okJson(a: JSONArray) = json(NanoHTTPD.Response.Status.OK, a.toString())

    private fun err(status: NanoHTTPD.Response.IStatus, code: String, msg: String) =
        json(status, jsonOf("ok" to false, "error" to code, "message" to msg).toString())

    private fun validToken(t: String?): Boolean {
        if (t == null) return false
        val exp = tokens[t] ?: return false
        if (exp < System.currentTimeMillis()) {
            tokens.remove(t)
            return false
        }
        return true
    }

    private fun bearer(session: NanoHTTPD.IHTTPSession): String? {
        val h = session.headers["authorization"] ?: return null
        return if (h.startsWith("Bearer ", true)) h.substring(7).trim() else null
    }

    private fun param(session: NanoHTTPD.IHTTPSession, name: String): String? =
        session.parameters[name]?.firstOrNull()

    private fun body(session: NanoHTTPD.IHTTPSession): JSONObject {
        val files = HashMap<String, String>()
        session.parseBody(files)
        val raw = files["postData"]
        if (raw.isNullOrBlank()) return JSONObject()
        return try {
            JSONObject(raw)
        } catch (e: Exception) {
            throw BadRequest("invalid JSON body")
        }
    }

    private fun isUpgrade(session: NanoHTTPD.IHTTPSession): Boolean =
        session.headers["upgrade"]?.equals("websocket", ignoreCase = true) == true

    // ------------------------------------------------------------------ entry points

    override fun openWebSocket(handshake: NanoHTTPD.IHTTPSession): NanoWSD.WebSocket = WsClient(handshake, core)

    override fun serve(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        if (isUpgrade(session)) {
            if (session.uri != "/ws") return err(NanoHTTPD.Response.Status.NOT_FOUND, "not_found", "use /ws")
            if (!validToken(param(session, "token"))) {
                return err(NanoHTTPD.Response.Status.UNAUTHORIZED, "unauthorized", "invalid token")
            }
            return super.serve(session)
        }
        return try {
            route(session)
        } catch (e: PermissionDenied) {
            err(NanoHTTPD.Response.Status.FORBIDDEN, "permission_denied", e.permission)
        } catch (e: SecurityException) {
            err(NanoHTTPD.Response.Status.FORBIDDEN, "permission_denied", e.message ?: "SecurityException")
        } catch (e: BadRequest) {
            err(NanoHTTPD.Response.Status.BAD_REQUEST, "bad_request", e.message ?: "bad request")
        } catch (e: org.json.JSONException) {
            err(NanoHTTPD.Response.Status.BAD_REQUEST, "bad_request", e.message ?: "bad json")
        } catch (e: UnsupportedOperationException) {
            err(NanoHTTPD.Response.Status.NOT_IMPLEMENTED, "unsupported", e.message ?: "unsupported")
        } catch (e: Exception) {
            err(NanoHTTPD.Response.Status.INTERNAL_ERROR, "internal", e.message ?: e.javaClass.simpleName)
        }
    }

    // ------------------------------------------------------------------ routing

    private fun route(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        val uri = session.uri.trimEnd('/').ifEmpty { "/" }
        val m = session.method

        if (uri == "/api/login" && m == NanoHTTPD.Method.POST) return login(session)

        if (!validToken(bearer(session))) {
            return err(NanoHTTPD.Response.Status.UNAUTHORIZED, "unauthorized", "missing or invalid bearer token")
        }

        val get = m == NanoHTTPD.Method.GET
        val post = m == NanoHTTPD.Method.POST
        val ctx = core.ctx

        return when {
            get && uri == "/api/info" -> okJson(core.device.info())
            get && uri == "/api/sensors" -> okJson(core.sensors.list())
            get && uri == "/api/battery" -> okJson(core.device.battery())
            get && uri == "/api/location" -> okJson(core.location.lastFix())
            get && uri == "/api/network" -> okJson(core.device.network())
            get && uri == "/api/sims" -> {
                ctx.need(Manifest.permission.READ_PHONE_STATE)
                okJson(core.device.sims())
            }
            get && uri == "/api/calls/state" -> okJson(core.telephony.callState())
            get && uri == "/api/calls/log" ->
                okJson(core.telephony.callLog((param(session, "limit") ?: "50").toIntOrNull() ?: 50))
            get && uri == "/api/sms" -> okJson(
                core.telephony.readSms(
                    param(session, "box") ?: "all",
                    (param(session, "limit") ?: "50").toIntOrNull() ?: 50,
                    param(session, "before")?.toLongOrNull()
                )
            )
            get && uri == "/api/contacts" -> okJson(
                core.telephony.contacts(param(session, "q"), (param(session, "limit") ?: "100").toIntOrNull() ?: 100)
            )
            get && uri == "/api/camera/snapshot" -> {
                val jpeg = core.camera.capture(
                    core.owner,
                    if (param(session, "facing") == "front") "front" else "back",
                    (param(session, "quality") ?: "80").toIntOrNull() ?: 80
                )
                NanoHTTPD.newFixedLengthResponse(
                    NanoHTTPD.Response.Status.OK, "image/jpeg", ByteArrayInputStream(jpeg), jpeg.size.toLong()
                )
            }

            post && uri == "/api/calls/dial" -> {
                val b = body(session)
                core.telephony.dial(b.optString("number"), if (b.has("subscriptionId")) b.getInt("subscriptionId") else null)
                okJson()
            }
            post && uri == "/api/calls/answer" -> { core.telephony.answer(); okJson() }
            post && uri == "/api/calls/end" -> { core.telephony.end(); okJson() }
            post && uri == "/api/calls/speaker" -> { core.telephony.speaker(body(session).getBoolean("on")); okJson() }
            post && uri == "/api/calls/mute" -> { core.telephony.mute(body(session).getBoolean("on")); okJson() }
            post && uri == "/api/sms/send" -> {
                val b = body(session)
                val parts = core.telephony.sendSms(
                    b.optString("to"), b.optString("text"), if (b.has("subscriptionId")) b.getInt("subscriptionId") else null
                )
                okJson(JSONObject().put("ok", true).put("parts", parts))
            }
            post && uri == "/api/flashlight" -> { core.media.flashlight(body(session).getBoolean("on")); okJson() }
            post && uri == "/api/vibrate" -> {
                val b = body(session)
                core.media.vibrate(b.optLong("ms", 300L), b.optJSONArray("pattern"))
                okJson()
            }
            post && uri == "/api/volume" -> {
                val b = body(session)
                core.media.volume(b.optString("stream", "music"), b.getInt("level"))
                okJson()
            }
            post && uri == "/api/tts" -> { core.media.speak(body(session).optString("text")); okJson() }
            else -> err(NanoHTTPD.Response.Status.NOT_FOUND, "not_found", "no route for ${m} $uri")
        }
    }

    private fun login(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        val ip = session.remoteIpAddress ?: "?"
        val now = System.currentTimeMillis()
        val f = fails.getOrPut(ip) { Fail() }
        if (f.lockedUntil > now) {
            return err(TooMany, "too_many_attempts", "locked for ${(f.lockedUntil - now) / 1000}s")
        }
        val b = body(session)
        val ok = Prefs.verify(core.ctx, b.optString("username"), b.optString("password"))
        if (!ok) {
            f.count++
            if (f.count >= MAX_FAILS) {
                f.lockedUntil = now + LOCK_MS
                f.count = 0
            }
            return err(NanoHTTPD.Response.Status.UNAUTHORIZED, "bad_credentials", "wrong username or password")
        }
        f.count = 0
        val raw = ByteArray(24)
        rnd.nextBytes(raw)
        val token = raw.joinToString("") { "%02x".format(it) }
        tokens[token] = now + TOKEN_TTL_MS
        // purge expired
        tokens.entries.removeIf { it.value < now }
        return okJson(JSONObject().put("token", token).put("expiresInSec", TOKEN_TTL_MS / 1000))
    }
}
