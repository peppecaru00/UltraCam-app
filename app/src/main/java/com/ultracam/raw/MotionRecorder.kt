package com.ultracam.raw

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import java.io.IOException
import java.util.Locale
import kotlin.math.roundToLong

private const val GRAVITY = 9.80665

/** What a sensor measured around or along the phone's axes. */
internal class Measured(val timeNs: Long, val x: Float, val y: Float, val z: Float)

/**
 * Records how the phone moves while a RAW clip is filmed, so that Gyroflow can steady the clip later. [axes] are the picture's, as
 * [com.ultracam.camera.pictureAxes] has them.
 */
internal class MotionRecorder(context: Context, private val axes: List<DoubleArray>) : SensorEventListener {
    private val manager = context.getSystemService(SensorManager::class.java)
    private val thread = HandlerThread("raw-motion").apply { start() }
    private val turns = mutableListOf<Measured>() // only touched by the thread until it has ended
    private val pushes = mutableListOf<Measured>()

    @Volatile private var startNs = 0L
    @Volatile private var readoutMs = 0.0

    init {
        // 200 times a second, the most there is without asking for a permission.
        for (type in listOf(Sensor.TYPE_GYROSCOPE, Sensor.TYPE_ACCELEROMETER)) manager.getDefaultSensor(type)?.let { manager.registerListener(this, it, 5000, Handler(thread.looper)) }
    }

    /** [timeNs] is the middle of the first picture, in elapsedRealtimeNanos time, and [readoutMs] how long the sensor takes from the first row of a picture to its last. */
    fun alignTo(timeNs: Long, readoutMs: Double) {
        this.readoutMs = readoutMs
        startNs = timeNs
    }

    /** Ends the recording. [stretch] is as in [WavRecorder.finish]. Null when there is nothing to tell. */
    fun finish(stretch: Double): String? {
        manager.unregisterListener(this)
        thread.quitSafely()
        thread.join()
        return if (startNs == 0L) null else motionLog(turns, pushes, startNs, stretch, readoutMs, axes, Build.MANUFACTURER, Build.MODEL)
    }

    override fun onSensorChanged(event: SensorEvent) {
        (if (event.sensor.type == Sensor.TYPE_GYROSCOPE) turns else pushes) += Measured(event.timestamp, event.values[0], event.values[1], event.values[2])
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}

/**
 * A .gcsv file, as https://docs.gyroflow.xyz/app/technical-details/gcsv-format describes it: every one of the [turns], with the [pushes] at the same moment.
 * Time 0 is [startNs], and Gyroflow takes the first line for it. Null without [turns].
 */
internal fun motionLog(turns: List<Measured>, pushes: List<Measured>, startNs: Long, stretch: Double, readoutMs: Double, axes: List<DoubleArray>, maker: String, model: String): String? {
    if (turns.isEmpty()) return null
    val out = StringBuilder("GYROFLOW IMU LOG\nversion,1.3\nid,${model.replace(',', ' ')}\norientation,${orientation(axes)}\nnote,UltraCam\nvendor,${maker.replace(',', ' ')}\n")
    if (readoutMs > 0) out.append("frame_readout_time,%.3f\nframe_readout_direction,0\n".format(Locale.ROOT, readoutMs))
    out.append("tscale,0.000001\ngscale,1\nascale,1\n").append(if (pushes.isEmpty()) "t,gx,gy,gz\n" else "t,gx,gy,gz,ax,ay,az\n")
    val turn = Follower(turns)
    val push = pushes.takeIf { it.isNotEmpty() }?.let(::Follower)
    for (timeNs in sequenceOf(startNs) + turns.asSequence().map { it.timeNs }.filter { it > startNs }) {
        out.append(((timeNs - startNs) * stretch / 1000).roundToLong())
        for (v in turn.at(timeNs)) out.append(",%.5f".format(Locale.ROOT, v))
        if (push != null) for (v in push.at(timeNs)) out.append(",%.4f".format(Locale.ROOT, v / GRAVITY))
        out.append('\n')
    }
    return out.toString()
}

/** What [log] says from so many [seconds] on, for a clip that starts there. */
internal fun motionFrom(log: String, seconds: Double): String {
    val startUs = (seconds * 1e6).roundToLong()
    if (startUs == 0L) return log
    val lines = log.lines().filter { it.isNotEmpty() }
    val rows = lines.indexOfFirst { it.startsWith("t,") } + 1
    fun time(line: String) = line.substringBefore(',').toLongOrNull() ?: throw IOException("The clip's motion data is damaged.")
    // The last line before the start stands for the start itself.
    val first = lines.indexOfLast { it[0].isDigit() && time(it) <= startUs }.coerceAtLeast(rows)
    return (lines.take(rows) + lines.drop(first).map { "${(time(it) - startUs).coerceAtLeast(0)},${it.substringAfter(',')}" }).joinToString("\n", postfix = "\n")
}

/** Into the folder of a CinemaDNG clip, under the name that Gyroflow looks for. */
internal fun writeMotion(context: Context, clip: String, log: String) =
    context.contentResolver.openOutputStream(ClipFolder.create(context, "$clip.gcsv", clip = clip))!!.use { it.write(log.toByteArray()) }

/** Gyroflow wants to know which of the phone's axes points up in the picture, which one left and which one back to the camera; small letters point the other way. */
private fun orientation(axes: List<DoubleArray>) = listOf(axes[1], axes[0], axes[2]).joinToString("") { axis ->
    val most = axis.indices.maxBy { kotlin.math.abs(axis[it]) }
    "xyz"[most].let { if (axis[most] < 0) it.uppercase() else "$it" } // [axes] point down, right and into the picture
}

/** What was measured at a moment, from the two measurements around it. Moments have to come in turn. */
private class Follower(private val all: List<Measured>) {
    private var next = 0

    fun at(timeNs: Long): DoubleArray {
        while (next < all.lastIndex && all[next].timeNs < timeNs) next++
        val after = all[next]
        val before = all[(next - 1).coerceAtLeast(0)]
        val part = if (after.timeNs == before.timeNs) 1.0 else ((timeNs - before.timeNs).toDouble() / (after.timeNs - before.timeNs)).coerceIn(0.0, 1.0)
        fun mix(from: Float, to: Float) = from + (to - from) * part
        return doubleArrayOf(mix(before.x, after.x), mix(before.y, after.y), mix(before.z, after.z))
    }
}
