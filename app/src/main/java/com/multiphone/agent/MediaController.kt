package com.multiphone.agent

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.speech.tts.TextToSpeech
import org.json.JSONArray

/** Flashlight, vibration, volume, text-to-speech. */
@Suppress("DEPRECATION")
class MediaController(private val ctx: Context) {

    private val cam = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    @Volatile private var ttsReady = false
    private var tts: TextToSpeech? = null

    init {
        tts = TextToSpeech(ctx) { status -> ttsReady = status == TextToSpeech.SUCCESS }
    }

    private fun torchCameraId(): String? {
        for (id in cam.cameraIdList) {
            val ch = cam.getCameraCharacteristics(id)
            val flash = ch.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            val facing = ch.get(CameraCharacteristics.LENS_FACING)
            if (flash && facing == CameraCharacteristics.LENS_FACING_BACK) return id
        }
        for (id in cam.cameraIdList) {
            if (cam.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true) return id
        }
        return null
    }

    fun flashlight(on: Boolean) {
        val id = torchCameraId() ?: throw UnsupportedOperationException("no flash on this device")
        cam.setTorchMode(id, on)
    }

    fun vibrate(ms: Long, pattern: JSONArray?) {
        val v: Vibrator = if (Build.VERSION.SDK_INT >= 31) {
            (ctx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
        } else {
            ctx.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        }
        if (pattern != null && pattern.length() > 0) {
            val p = LongArray(pattern.length()) { pattern.getLong(it) }
            v.vibrate(VibrationEffect.createWaveform(p, -1))
        } else {
            v.vibrate(VibrationEffect.createOneShot(ms.coerceIn(1L, 10_000L), VibrationEffect.DEFAULT_AMPLITUDE))
        }
    }

    fun volume(stream: String, levelPercent: Int) {
        val s = when (stream) {
            "music" -> AudioManager.STREAM_MUSIC
            "ring" -> AudioManager.STREAM_RING
            "call" -> AudioManager.STREAM_VOICE_CALL
            else -> throw BadRequest("stream must be music|ring|call")
        }
        val max = am.getStreamMaxVolume(s)
        val lvl = (levelPercent.coerceIn(0, 100) * max / 100.0).toInt()
        am.setStreamVolume(s, lvl, 0)
    }

    fun speak(text: String) {
        if (text.isBlank()) throw BadRequest("text is required")
        val t = tts
        if (t == null || !ttsReady) throw IllegalStateException("text-to-speech engine not ready")
        t.speak(text, TextToSpeech.QUEUE_ADD, null, "agent-${System.nanoTime()}")
    }

    fun shutdown() {
        try { tts?.stop(); tts?.shutdown() } catch (_: Exception) {}
        tts = null
    }
}
