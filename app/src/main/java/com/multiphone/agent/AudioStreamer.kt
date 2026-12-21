package com.multiphone.agent

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder

/**
 * Mic -> binary WebSocket frames (16-bit mono PCM), and binary frames -> AudioTrack.
 * Capturing is only possible while the foreground service (type microphone) is running.
 */
class AudioStreamer {

    private var record: AudioRecord? = null
    private var micThread: Thread? = null
    @Volatile private var micRunning = false
    private var micRate = 0

    private var track: AudioTrack? = null

    @SuppressLint("MissingPermission") // checked by the caller (WsClient) before calling
    @Synchronized
    fun startMic(rate: Int) {
        if (micRunning && rate == micRate) return
        stopMic()
        val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (min <= 0) throw IllegalArgumentException("unsupported sampleRate $rate")
        val frameBytes = (rate * 2 * 20 / 1000).coerceAtLeast(320) // 20 ms
        val rec = AudioRecord(
            MediaRecorder.AudioSource.MIC, rate, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT, maxOf(min, frameBytes * 4)
        )
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            throw IllegalStateException("microphone could not be opened (in use by another app?)")
        }
        record = rec
        micRate = rate
        micRunning = true
        rec.startRecording()
        micThread = Thread({
            val buf = ByteArray(frameBytes)
            while (micRunning) {
                val n = rec.read(buf, 0, buf.size)
                if (n > 0) {
                    val chunk = if (n == buf.size) buf.copyOf() else buf.copyOf(n)
                    Hub.broadcastBinary({ it.wantsMic }, chunk)
                } else if (n < 0) {
                    break
                }
            }
        }, "mic-thread").also { it.start() }
    }

    @Synchronized
    private fun stopMic() {
        micRunning = false
        try { micThread?.join(500) } catch (_: InterruptedException) {}
        micThread = null
        try { record?.stop() } catch (_: Exception) {}
        try { record?.release() } catch (_: Exception) {}
        record = null
        micRate = 0
    }

    @Synchronized
    fun stopMicIfUnused() {
        if (micRunning && Hub.clients.none { it.wantsMic }) stopMic()
    }

    @Synchronized
    fun startSpeaker(rate: Int) {
        stopSpeaker()
        val min = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (min <= 0) throw IllegalArgumentException("unsupported sampleRate $rate")
        val t = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(rate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(min * 4)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        t.play()
        track = t
    }

    @Synchronized
    fun stopSpeaker() {
        try { track?.stop() } catch (_: Exception) {}
        try { track?.release() } catch (_: Exception) {}
        track = null
    }

    fun playFrame(data: ByteArray) {
        val t = track ?: return
        try {
            t.write(data, 0, data.size)
        } catch (_: Exception) {
        }
    }

    fun shutdown() {
        stopMic()
        stopSpeaker()
    }
}
