package com.ultracam.camera

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.util.Log
import kotlin.math.exp
import kotlin.math.hypot

private const val TAG = "Ambient"

/** How much the colour sensor counts at most. It sees the light without the picture, the camera knows what in the picture is grey, and each can be fooled. */
private const val MOST = 0.5

/** The light goes most of the way to a new colour in this time. */
private const val PACE_NS = 1e9

/** The colour of light, in [u] and [v] of CIE 1960, and how far it can be believed, 0..1. */
internal class Sensed(val u: Double, val v: Double, val trust: Double)

/** Of light at [x] and [y] in CIE 1931, [lux] bright. Null when that is no light at all, as the sensor says in the dark. */
internal fun sensed(x: Double, y: Double, lux: Double): Sensed? {
    if (!(lux > 0) || x !in 0.2..0.6 || y !in 0.2..0.6) return null
    val sum = -2 * x + 12 * y + 3
    val u = 4 * x / sum
    val v = 6 * y / sum
    val (glowU, glowV) = glow(temperature(x, y).coerceIn(1500.0, 15_000.0))
    // Lamps and the sky are close to the colours of glowing bodies. What isn't comes from something coloured in front of the phone.
    val off = hypot(u - glowU, v - glowV)
    return Sensed(u, v, lux / (lux + 5) * ((0.03 - off) / 0.02).coerceIn(0.0, 1.0))
}

/** The colour sensor beside the lenses on the phone's back, if it has one we know. */
internal class ColourSensor(context: Context, private val handler: Handler) : SensorEventListener {
    private val manager = context.getSystemService(SensorManager::class.java)
    private val sensor = manager.getSensorList(Sensor.TYPE_ALL).firstOrNull { it.stringType == "qti.sensor.rgb_rear" }
    val exists get() = sensor != null
    @Volatile var seen: Sensed? = null
        private set
    private var told = false

    fun start() {
        told = false
        sensor?.let { manager.registerListener(this, it, 100_000, handler) }
    }

    fun stop() {
        manager.unregisterListener(this)
        seen = null
    }

    /** Temperature, red, green, blue, infrared, all light, a ratio, x, y, lux. */
    override fun onSensorChanged(event: SensorEvent) {
        val values = event.values
        if (values.size < 10) return
        seen = sensed(values[7].toDouble(), values[8].toDouble(), values[9].toDouble())
        if (seen != null && !told) Log.i(TAG, "colour sensor: ${values[0].toInt()} K, ${values[9]} lux").also { told = true }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}

/** One light for all lenses, so that grey stays grey from one to the next: what the camera makes of its picture together with what the colour sensor sees. */
internal class Ambient(private val seen: () -> Sensed?) {
    /** In u and v of CIE 1960. Null until the first picture. */
    var light: DoubleArray? = null
        private set
    private var sinceNs = 0L

    /** [camera] is the light that the camera sees at [timeNs]. */
    fun follow(camera: DoubleArray, timeNs: Long) {
        val seen = seen()
        val share = (seen?.trust ?: 0.0) * MOST
        val goal = if (seen == null) camera else doubleArrayOf(camera[0] + (seen.u - camera[0]) * share, camera[1] + (seen.v - camera[1]) * share)
        val pace = 1 - exp(-(timeNs - sinceNs).coerceAtLeast(0) / PACE_NS)
        light = light?.let { DoubleArray(2) { i -> it[i] + (goal[i] - it[i]) * pace } } ?: goal
        sinceNs = timeNs
    }
}
