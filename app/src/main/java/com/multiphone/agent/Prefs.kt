package com.multiphone.agent

import android.content.Context
import android.os.Build
import android.util.Base64
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/** Settings + credential storage (password is stored only as a salted PBKDF2 hash). */
object Prefs {
    private const val FILE = "agent"
    private const val ITER = 60000

    private fun sp(c: Context) = c.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    private fun hash(password: String, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(password.toCharArray(), salt, ITER, 256)
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
    }

    private fun randomPassword(): String {
        val alphabet = "abcdefghjkmnpqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        val r = SecureRandom()
        return (1..8).map { alphabet[r.nextInt(alphabet.length)] }.joinToString("")
    }

    /** Called at app start: creates device id and first-run credentials. */
    @Synchronized
    fun ensureInit(c: Context) {
        val p = sp(c)
        val e = p.edit()
        if (!p.contains("deviceId")) e.putString("deviceId", UUID.randomUUID().toString())
        if (!p.contains("username")) e.putString("username", "admin")
        if (!p.contains("port")) e.putInt("port", 8080)
        if (!p.contains("name")) e.putString("name", Build.MODEL ?: "Android")
        e.apply()
        if (!p.contains("pwHash")) {
            val pw = randomPassword()
            setPassword(c, pw)
            sp(c).edit().putString("firstPassword", pw).apply()
        }
    }

    fun deviceId(c: Context): String = sp(c).getString("deviceId", "") ?: ""
    fun username(c: Context): String = sp(c).getString("username", "admin") ?: "admin"
    fun port(c: Context): Int = sp(c).getInt("port", 8080)
    fun name(c: Context): String = sp(c).getString("name", Build.MODEL ?: "Android") ?: "Android"
    fun startOnBoot(c: Context): Boolean = sp(c).getBoolean("startOnBoot", false)
    fun firstPassword(c: Context): String? = sp(c).getString("firstPassword", null)

    fun setStartOnBoot(c: Context, v: Boolean) {
        sp(c).edit().putBoolean("startOnBoot", v).apply()
    }

    fun setSettings(c: Context, name: String, user: String, port: Int) {
        sp(c).edit().putString("name", name).putString("username", user).putInt("port", port).apply()
    }

    fun setPassword(c: Context, password: String) {
        val salt = ByteArray(16)
        SecureRandom().nextBytes(salt)
        val h = hash(password, salt)
        sp(c).edit()
            .putString("pwSalt", Base64.encodeToString(salt, Base64.NO_WRAP))
            .putString("pwHash", Base64.encodeToString(h, Base64.NO_WRAP))
            .remove("firstPassword")
            .apply()
    }

    fun verify(c: Context, user: String, password: String): Boolean {
        val p = sp(c)
        val saltB64 = p.getString("pwSalt", null) ?: return false
        val hashB64 = p.getString("pwHash", null) ?: return false
        val userOk = MessageDigest.isEqual(
            user.toByteArray(Charsets.UTF_8),
            username(c).toByteArray(Charsets.UTF_8)
        )
        val salt = Base64.decode(saltB64, Base64.NO_WRAP)
        val expected = Base64.decode(hashB64, Base64.NO_WRAP)
        val actual = hash(password, salt)
        val passOk = MessageDigest.isEqual(expected, actual)
        return userOk && passOk
    }
}
