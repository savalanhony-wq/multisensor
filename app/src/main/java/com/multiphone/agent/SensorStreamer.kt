package com.multiphone.agent

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.TriggerEvent
import android.hardware.TriggerEventListener
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject

/**
 * Generic streaming of every sensor reported by SensorManager.getSensorList(TYPE_ALL).
 * Sensor id == index in that list (stable while the phone is running).
 */
class SensorStreamer(ctx: Context) {

    private val sm = ctx.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val sensors: List<Sensor> = sm.getSensorList(Sensor.TYPE_ALL)
    private val thread = HandlerThread("sensor-thread").also { it.start() }
    private val handler = Handler(thread.looper)

    /** client -> (sensor id -> requested rate Hz) */
    private val subs = HashMap<WsClient, Map<Int, Float>>()
    private val listeners = HashMap<Int, SensorEventListener>()
    private val triggers = HashMap<Int, TriggerEventListener>()
    private val registeredRate = HashMap<Int, Float>()

    private class Buf {
        val samples = ArrayList<JSONObject>()
        var seq = 0L
        var winStartNs = 0L
        var winCount = 0
        var rate = 0.0
    }

    private val bufs = HashMap<Int, Buf>()
    private val bootOffsetMs = System.currentTimeMillis() - SystemClock.elapsedRealtime()
    @Volatile private var flushing = false

    private val flush = object : Runnable {
        override fun run() {
            flushNow()
            if (flushing) handler.postDelayed(this, 100L)
        }
    }

    // ---------- descriptions ----------

    fun list(): JSONArray {
        val arr = JSONArray()
        sensors.forEachIndexed { i, s ->
            arr.put(
                jsonOf(
                    "id" to i,
                    "name" to s.name,
                    "vendor" to s.vendor,
                    "type" to s.type,
                    "typeName" to typeName(s),
                    "unit" to unitFor(s.type),
                    "maxRange" to s.maximumRange.toDouble(),
                    "resolution" to s.resolution.toDouble(),
                    "minDelayUs" to s.minDelay,
                    "powerMa" to s.power.toDouble(),
                    "channels" to channelsFor(s.type)
                )
            )
        }
        return arr
    }

    private fun typeName(s: Sensor): String {
        val st = s.stringType ?: return "type_${s.type}"
        return st.substringAfterLast('.')
    }

    private fun unitFor(type: Int): String = when (type) {
        Sensor.TYPE_ACCELEROMETER, Sensor.TYPE_ACCELEROMETER_UNCALIBRATED,
        Sensor.TYPE_GRAVITY, Sensor.TYPE_LINEAR_ACCELERATION -> "m/s2"
        Sensor.TYPE_GYROSCOPE, Sensor.TYPE_GYROSCOPE_UNCALIBRATED -> "rad/s"
        Sensor.TYPE_MAGNETIC_FIELD, Sensor.TYPE_MAGNETIC_FIELD_UNCALIBRATED -> "uT"
        Sensor.TYPE_LIGHT -> "lx"
        Sensor.TYPE_PROXIMITY -> "cm"
        Sensor.TYPE_PRESSURE -> "hPa"
        Sensor.TYPE_AMBIENT_TEMPERATURE -> "C"
        Sensor.TYPE_RELATIVE_HUMIDITY -> "%"
        Sensor.TYPE_HEART_RATE -> "bpm"
        Sensor.TYPE_STEP_COUNTER -> "steps"
        Sensor.TYPE_ORIENTATION -> "deg"
        else -> ""
    }

    private fun channelsFor(type: Int): Int = when (type) {
        Sensor.TYPE_ACCELEROMETER, Sensor.TYPE_GYROSCOPE, Sensor.TYPE_MAGNETIC_FIELD,
        Sensor.TYPE_GRAVITY, Sensor.TYPE_LINEAR_ACCELERATION, Sensor.TYPE_ORIENTATION -> 3
        Sensor.TYPE_ACCELEROMETER_UNCALIBRATED, Sensor.TYPE_GYROSCOPE_UNCALIBRATED,
        Sensor.TYPE_MAGNETIC_FIELD_UNCALIBRATED -> 6
        Sensor.TYPE_ROTATION_VECTOR, Sensor.TYPE_GAME_ROTATION_VECTOR,
        Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR -> 4
        else -> 1
    }

    // ---------- subscriptions ----------

    @Synchronized
    fun setSubscription(client: WsClient, map: Map<Int, Float>) {
        val valid = map.filterKeys { it in sensors.indices }
        if (valid.isEmpty()) subs.remove(client) else subs[client] = valid
        recompute()
    }

    @Synchronized
    fun removeClient(client: WsClient) {
        if (subs.remove(client) != null) recompute()
    }

    /** Make registered listeners match the union (max rate) of all client subscriptions. */
    private fun recompute() {
        val needed = HashMap<Int, Float>()
        for (m in subs.values) for ((id, r) in m) {
            val cur = needed[id]
            if (cur == null || r > cur) needed[id] = r
        }
        // unregister no-longer-needed or changed
        for (id in registeredRate.keys.toList()) {
            if (!needed.containsKey(id) || needed[id] != registeredRate[id]) unregister(id)
        }
        for ((id, rate) in needed) {
            if (!registeredRate.containsKey(id)) register(id, rate)
        }
        if (registeredRate.isNotEmpty() && !flushing) {
            flushing = true
            handler.postDelayed(flush, 100L)
        } else if (registeredRate.isEmpty()) {
            flushing = false
            handler.removeCallbacks(flush)
        }
    }

    private fun register(id: Int, rate: Float) {
        val s = sensors[id]
        synchronized(bufs) { bufs[id] = Buf() }
        registeredRate[id] = rate
        if (s.reportingMode == Sensor.REPORTING_MODE_ONE_SHOT) {
            val tl = object : TriggerEventListener() {
                override fun onTrigger(e: TriggerEvent) {
                    onEvent(id, e.timestamp, 0, e.values)
                    // one-shot sensors disarm after firing: re-arm while subscribed
                    if (registeredRate.containsKey(id)) sm.requestTriggerSensor(this, s)
                }
            }
            triggers[id] = tl
            sm.requestTriggerSensor(tl, s)
            return
        }
        val l = object : SensorEventListener {
            override fun onSensorChanged(e: SensorEvent) {
                onEvent(id, e.timestamp, e.accuracy, e.values)
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
        }
        listeners[id] = l
        val periodUs = if (rate > 0f) (1_000_000f / rate).toInt().coerceAtLeast(1) else SensorManager.SENSOR_DELAY_NORMAL
        val ok = sm.registerListener(l, s, periodUs, 0, handler)
        if (!ok) {
            listeners.remove(id)
            registeredRate.remove(id)
            synchronized(bufs) { bufs.remove(id) }
        }
    }

    private fun unregister(id: Int) {
        listeners.remove(id)?.let { sm.unregisterListener(it) }
        triggers.remove(id)?.let { sm.cancelTriggerSensor(it, sensors[id]) }
        registeredRate.remove(id)
        synchronized(bufs) { bufs.remove(id) }
    }

    // ---------- events ----------

    private fun onEvent(id: Int, tsNs: Long, acc: Int, values: FloatArray) {
        val b = synchronized(bufs) { bufs[id] } ?: return
        val v = JSONArray()
        for (x in values) v.put(if (x.isFinite()) x.toDouble() else 0.0)
        synchronized(b) {
            if (b.winStartNs == 0L) b.winStartNs = tsNs
            b.winCount++
            val dt = tsNs - b.winStartNs
            if (dt >= 1_000_000_000L) {
                b.rate = b.winCount * 1e9 / dt
                b.winStartNs = tsNs
                b.winCount = 0
            }
            b.seq++
            if (b.samples.size < 5000) {
                b.samples.add(
                    jsonOf(
                        "seq" to b.seq,
                        "utcMs" to (bootOffsetMs + tsNs / 1_000_000L),
                        "elapsedNs" to tsNs,
                        "acc" to acc,
                        "v" to v
                    )
                )
            }
        }
    }

    private fun flushNow() {
        val snapshot = synchronized(this) { HashMap(subs) }
        val ids = synchronized(bufs) { bufs.keys.toList() }
        for (id in ids) {
            val b = synchronized(bufs) { bufs[id] } ?: continue
            var out: List<JSONObject> = emptyList()
            var rate = 0.0
            synchronized(b) {
                if (b.samples.isNotEmpty()) {
                    out = ArrayList(b.samples)
                    b.samples.clear()
                    rate = b.rate
                }
            }
            if (out.isEmpty()) continue
            val s = sensors[id]
            val msg = jsonOf(
                "type" to "sensor",
                "id" to id,
                "name" to s.name,
                "typeName" to typeName(s),
                "unit" to unitFor(s.type),
                "rateActualHz" to rate,
                "batch" to JSONArray(out)
            ).toString()
            for ((c, m) in snapshot) if (m.containsKey(id)) c.sendText(msg)
        }
    }

    @Synchronized
    fun shutdown() {
        flushing = false
        handler.removeCallbacksAndMessages(null)
        for (id in registeredRate.keys.toList()) unregister(id)
        subs.clear()
        thread.quitSafely()
    }
}
