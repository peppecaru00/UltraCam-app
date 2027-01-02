package com.ultracam.clips

import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.hardware.HardwareBuffer
import com.ultracam.Curve
import com.ultracam.FrameSize
import com.ultracam.LOOK_NONE
import com.ultracam.camera.Layout
import com.ultracam.camera.Matrix
import com.ultracam.camera.NativeDeveloper
import com.ultracam.camera.developerValues
import com.ultracam.camera.fromForward
import com.ultracam.camera.greyPoint
import com.ultracam.camera.SENSOR_WHITE
import com.ultracam.camera.toBt2020
import com.ultracam.camera.toWideGamut
import com.ultracam.look.Luts
import com.ultracam.look.lookTable
import com.ultracam.raw.DngFacts
import com.ultracam.raw.Shading
import java.io.IOException
import java.nio.ByteBuffer
import kotlin.math.pow

/** Every corner as bright as the middle. */
private val EVEN = Shading(2, 2, FloatArray(16) { 1f })

private const val DAYLIGHT = 5500

/** Null for a clip without a look. */
internal fun tableFor(luts: Luts, settings: ExportSettings) = if (settings.look == LOOK_NONE) null
else lookTable(luts, settings.look, settings.curve) ?: throw IOException(
    if (settings.look in luts.curves.value) "The LUT ${settings.look} isn't made for the curve of this clip." else "The look ${settings.look} isn't in the app any more.",
)

/** Returns when the newest picture of the developer [native] is in [into], with null, or what went wrong. */
internal fun stored(native: Long, into: HardwareBuffer) = NativeDeveloper.store(native, 0, into, null) ?: if (NativeDeveloper.reached(native, NativeDeveloper.mark(native))) null else "the graphics chip refused a picture"

/** Develops the recorded RAW pictures of one clip, of which [first] is one. Only one at a time. */
internal class FrameDeveloper(first: DngFacts, private val settings: ExportSettings, private val layout: Layout, luts: Luts, scale: Int) : AutoCloseable {
    /** Of the developed picture before it is turned. */
    val width = first.width / scale and -2
    val height = first.height / scale and -2
    private val turn = if (layout == Layout.RGBA) first.rotation / 90 else 0
    private val native: Long

    private var neutral: DoubleArray? = null
    private var forward: IntArray? = null
    private var matrix = FloatArray(0)

    init {
        val red = first.cfa.indexOf(0)
        native = try {
            NativeDeveloper.create(FrameSize(width, height), FrameSize(width, height), scale, red % 2, red / 2, settings.curve, layout, turn, table = tableFor(luts, settings))
        } catch (e: IllegalStateException) {
            throw IOException("This phone can't develop RAW pictures.", e)
        }
    }

    /** [pixels] has RAW16 rows without gaps. Returns when [into] is complete. */
    fun develop(pixels: ByteBuffer, about: DngFacts, into: HardwareBuffer) {
        val grey = settings.kelvin?.takeIf { about.calibrations.isNotEmpty() }?.let { greyPoint(about.calibrations, it, settings.tint) }
            ?: about.neutral
            ?: if (about.calibrations.isEmpty()) DoubleArray(3) { 1.0 } else greyPoint(about.calibrations, DAYLIGHT, 0)
        if (matrix.isEmpty() || !grey.contentEquals(neutral) || !about.forward.contentEquals(forward)) {
            neutral = grey
            forward = about.forward
            val wide = about.forward?.let(::fromForward)
                ?: if (about.calibrations.isEmpty()) Matrix(DoubleArray(9) { if (it % 4 == 0) 1.0 else 0.0 }).balanced() else toBt2020(about.calibrations, grey)
            matrix = if (settings.curve == Curve.LOGC3) toWideGamut(wide) else wide
        }
        // RAW clips are exposed like any other, so without the room for highlights that log clips get.
        val peak = SENSOR_WHITE.toFloat() * about.lift * 2f.pow(settings.ev)
        val shading = about.shading ?: EVEN
        val problem = NativeDeveloper.develop(
            native, null, pixels, about.width, 0, 0, developerValues(about.black, about.white.toFloat(), grey, matrix, peak, about.noise?.first?.toFloat() ?: 0f, about.noise?.second?.toFloat() ?: 0f),
            shading.columns, shading.rows, shading.gains, about.top, about.sensorRows, about.width, about.height,
        ) ?: stored(native, into)
        if (problem != null) throw IOException("A picture couldn't be developed: $problem.")
    }

    /** A picture buffer for [Layout.RGBA] and the bitmap that shows what is in it. */
    fun screenPicture(): Pair<HardwareBuffer, Bitmap> {
        val sideways = turn % 2 == 1
        val buffer = HardwareBuffer.create(
            if (sideways) height else width, if (sideways) width else height, layout.format, 1,
            // The CPU never writes, but this keeps the rows plain for the graphics chip's other interface.
            HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE or HardwareBuffer.USAGE_CPU_READ_RARELY or HardwareBuffer.USAGE_CPU_WRITE_RARELY,
        )
        return buffer to checkNotNull(Bitmap.wrapHardwareBuffer(buffer, ColorSpace.get(ColorSpace.Named.SRGB)))
    }

    override fun close() = NativeDeveloper.destroy(native)
}
