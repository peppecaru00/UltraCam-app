package com.ultracam.raw

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.experimental.or
import kotlin.math.log2
import kotlin.math.roundToInt

// Everything in a CinemaDNG frame before the pixels. Tag numbers and types follow the DNG 1.4 and CinemaDNG 1.1
// specifications. No Android types here, so the PC tests build the same headers as the phone.

/** The pixels start here: whole memory pages, well above the 1.5 KB the tags need and the 4 KB of the lens shading. */
internal const val DNG_HEADER_BYTES = 8192

/** Matrices are row by row, as numerator and denominator pairs; null when the phone does not give one. */
internal class Calibration(val illuminant: Int, val color: IntArray, val camera: IntArray?)

/**
 * How much brighter each part of the picture has to get, because lenses darken towards the corners. [gains] has rows
 * of points from edge to edge of what the sensor reads, each for red, green in even rows, green in odd rows and blue.
 */
internal class Shading(val columns: Int, val rows: Int, val gains: FloatArray)

/** What stays the same for the whole clip. */
internal class ClipInfo(
    val width: Int,
    val height: Int,
    val fps: Int,
    val orientation: Int,
    val cfa: ByteArray,
    val make: String,
    val model: String,
    val dateTime: String,
    val calibrations: List<Calibration>,
    val bits: Int = 10,
    /** Rows the sensor reads; the clip is cut from their middle. */
    val sensorRows: Int = height,
) {
    /** Which column of the first row is green. */
    val firstGreen get() = cfa.indexOf(1)
    /** [cfa] as a number that [cfaPattern] knows. */
    val pattern get() = (0..3).first { cfaPattern(it).contentEquals(cfa) }
}

/** What can change with every frame; null when the camera did not report it. */
internal class FrameInfo(
    val number: Int,
    val black: FloatArray,
    val white: Int,
    val neutral: IntArray? = null,
    /** How many times brighter an editor has to show it. */
    val lift: Float = 1f,
    val iso: Int? = null,
    val exposureNs: Long? = null,
    val aperture: Float? = null,
    val focalLength: Float? = null,
    /** From balanced sensor colours to XYZ for D50, as pairs. */
    val forward: IntArray? = null,
    val shading: Shading? = null,
    /** The variance of a value x between 0 and 1 is the first times x plus the second. */
    val noise: Pair<Double, Double>? = null,
)

// shortcut: the whole picture counts as active area, use the sensor's active array if a phone sends masked border pixels.
internal fun dngHeader(clip: ClipInfo, frame: FrameInfo): ByteArray {
    val exif = listOfNotNull(
        frame.exposureNs?.let { rationals(33434, (it / 100).toInt(), 10_000_000) },
        frame.aperture?.let { rationals(33437, (it * 100).roundToInt(), 100) },
        frame.iso?.let { shorts(34855, it.coerceAtMost(65535)) },
        Entry(36864, 7, 4, "0230".toByteArray()), // ExifVersion
        ascii(36867, clip.dateTime),
        frame.focalLength?.let { rationals(37386, (it * 100).roundToInt(), 100) },
    )
    val main = mutableListOf(
        longs(254, 0), // NewSubfileType: main image
        longs(256, clip.width),
        longs(257, clip.height),
        shorts(258, clip.bits), // BitsPerSample
        shorts(259, 1), // Compression: none
        shorts(262, 32803), // PhotometricInterpretation: colour filter array
        ascii(271, clip.make),
        ascii(272, clip.model),
        longs(273, DNG_HEADER_BYTES), // StripOffsets
        shorts(274, clip.orientation),
        shorts(277, 1), // SamplesPerPixel
        longs(278, clip.height), // RowsPerStrip
        longs(279, clip.width * clip.bits / 8 * clip.height), // StripByteCounts
        rationals(282, 72, 1), // XResolution
        rationals(283, 72, 1), // YResolution
        shorts(284, 1), // PlanarConfiguration
        shorts(296, 2), // ResolutionUnit: inch
        ascii(305, "UltraCam"),
        ascii(306, clip.dateTime),
        shorts(33421, 2, 2), // CFARepeatPatternDim
        bytes(33422, *clip.cfa),
        bytes(50706, 1, 4, 0, 0), // DNGVersion
        bytes(50707, 1, 1, 0, 0), // DNGBackwardVersion
        ascii(50708, "${clip.make} ${clip.model}"), // UniqueCameraModel
        bytes(50710, 0, 1, 2), // CFAPlaneColor: red, green, blue
        shorts(50711, 1), // CFALayout: rectangular
        shorts(50713, 2, 2), // BlackLevelRepeatDim
        rationals(50714, *IntArray(8) { if (it % 2 == 0) (frame.black[it / 2] * 1000).roundToInt() else 1000 }),
        longs(50717, frame.white),
        longs(50719, 0, 0), // DefaultCropOrigin
        longs(50720, clip.width, clip.height), // DefaultCropSize
        signedRationals(50730, (log2(frame.lift) * 1000).roundToInt(), 1000), // BaselineExposure
        longs(50829, 0, 0, clip.height, clip.width), // ActiveArea
        bytes(51043, *timeCode(frame.number, clip.fps)),
        signedRationals(51044, clip.fps, 1), // FrameRate
    )
    frame.neutral?.let { main += rationals(50728, *it) } // AsShotNeutral
    frame.noise?.let { (shot, floor) -> main += Entry(51041, 12, 2, data(16) { putDouble(shot).putDouble(floor) }) } // NoiseProfile, the same for all colours
    // Android lists daylight first. The DNG specification allows either order, but some readers interpolate only with
    // the warmer light (lower temperature) first, which is what Adobe's own code sorts to.
    clip.calibrations.sortedBy { kelvin(it.illuminant) }.forEachIndexed { i, light ->
        main += shorts(50778 + i, light.illuminant) // CalibrationIlluminant1, 2
        main += signedRationals(50721 + i, *light.color) // ColorMatrix1, 2
        light.camera?.let { main += signedRationals(50723 + i, *it) } // CameraCalibration1, 2
        frame.forward?.let { main += signedRationals(50964 + i, *it) } // ForwardMatrix1, 2
    }
    // shortcut: a map with more points than this phone's 221 may not fit and is left out, make the header bigger then.
    frame.shading?.takeIf { it.columns > 1 && it.rows > 1 && it.gains.size <= 1200 }?.let { main += gainMaps(clip, it) }
    main += longs(34665, 8 + directoryBytes(main) + 12) // ExifIFD follows this directory, which grows by this entry
    main.sortBy { it.tag }

    val out = ByteBuffer.allocate(DNG_HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN)
    out.put('I'.code.toByte()).put('I'.code.toByte()).putShort(42).putInt(8)
    out.putDirectory(main)
    out.putDirectory(exif)
    return out.array()
}

/**
 * SMPTE time code counted from the start of the clip, like the WAV file. Above 30 fps the format has no room for the
 * frame number, so it counts pairs and flags the second frame of each.
 */
internal fun timeCode(frame: Int, fps: Int): ByteArray {
    val seconds = frame / fps
    val inSecond = frame % fps
    val pairs = fps > 30
    val code = ByteArray(8)
    code[0] = bcd(if (pairs) inSecond / 2 else inSecond)
    code[1] = bcd(seconds % 60)
    code[2] = bcd(seconds / 60 % 60)
    code[3] = bcd(seconds / 3600 % 24)
    if (pairs && inSecond % 2 == 1) {
        val flagged = if (fps == 50) 3 else 1
        code[flagged] = code[flagged] or 0x80.toByte()
    }
    return code
}

private fun bcd(value: Int) = (value / 10 * 16 + value % 10).toByte()

/** Colour filter layout from SENSOR_INFO_COLOR_FILTER_ARRANGEMENT as DNG colours: 0 red, 1 green, 2 blue. */
internal fun cfaPattern(arrangement: Int?): ByteArray = when (arrangement) {
    0 -> byteArrayOf(0, 1, 1, 2)
    1 -> byteArrayOf(1, 0, 2, 1)
    2 -> byteArrayOf(1, 2, 0, 1)
    3 -> byteArrayOf(2, 1, 1, 0)
    else -> throw IOException("This lens can't record RAW: its colour filter isn't supported")
}

/** TIFF Orientation for a clockwise turn. */
internal fun orientation(rotationDegrees: Int) = when (rotationDegrees) {
    90 -> 6
    180 -> 3
    270 -> 8
    else -> 1
}

/** Colour temperature of an EXIF light source. */
internal fun kelvin(illuminant: Int) = when (illuminant) {
    3, 17 -> 2850
    24 -> 3200
    15 -> 3450
    2, 14 -> 4150
    13, 23 -> 5000
    10, 19, 21 -> 6500
    12 -> 6430
    11, 22 -> 7500
    else -> 5500
}

/** OpcodeList2 with one GainMap for each of the four places of the colour filter. Its numbers are always big-endian. */
private fun gainMaps(clip: ClipInfo, map: Shading): Entry {
    val parameters = 76 + map.gains.size // a quarter of the gains, four bytes each
    val list = ByteBuffer.allocate(4 + 4 * (16 + parameters)).putInt(4)
    for (place in 0..3) {
        val row = place / 2
        val gain = when (clip.cfa[place].toInt()) {
            0 -> 0
            2 -> 3
            else -> 1 + row
        }
        list.putInt(9).putInt(0x01030000).putInt(1).putInt(parameters) // GainMap, since DNG 1.3, may be ignored
        list.putInt(row).putInt(place % 2).putInt(clip.height).putInt(clip.width) // top, left, bottom, right
        list.putInt(0).putInt(1).putInt(2).putInt(2) // the only plane, every second row and column
        list.putInt(map.rows).putInt(map.columns)
        // Distance of the points, then where the first one is, all in heights and widths of the clip.
        list.putDouble(clip.sensorRows / (map.rows - 1.0) / clip.height).putDouble(1 / (map.columns - 1.0))
        list.putDouble(-cropTop(clip.sensorRows, clip.height).toDouble() / clip.height).putDouble(0.0)
        list.putInt(1)
        for (point in 0 until map.rows * map.columns) list.putFloat(map.gains[point * 4 + gain])
    }
    return Entry(51009, 7, list.capacity(), list.array())
}

private class Entry(val tag: Int, val type: Int, val count: Int, val data: ByteArray) {
    /** Values up to four bytes sit in the entry itself; longer ones follow the directory, on an even offset. */
    val outside get() = if (data.size > 4) data.size + 1 and -2 else 0
}

private fun data(bytes: Int, fill: ByteBuffer.() -> Unit) =
    ByteBuffer.allocate(bytes).order(ByteOrder.LITTLE_ENDIAN).apply(fill).array()

private fun bytes(tag: Int, vararg values: Byte) = Entry(tag, 1, values.size, values)
private fun ascii(tag: Int, text: String) = (text + "\u0000").toByteArray(Charsets.US_ASCII).let { Entry(tag, 2, it.size, it) }
private fun shorts(tag: Int, vararg values: Int) =
    Entry(tag, 3, values.size, data(values.size * 2) { values.forEach { putShort(it.toShort()) } })
private fun longs(tag: Int, vararg values: Int) = Entry(tag, 4, values.size, data(values.size * 4) { values.forEach { putInt(it) } })
private fun rationals(tag: Int, vararg pairs: Int) =
    Entry(tag, 5, pairs.size / 2, data(pairs.size * 4) { pairs.forEach { putInt(it) } })
private fun signedRationals(tag: Int, vararg pairs: Int) =
    Entry(tag, 10, pairs.size / 2, data(pairs.size * 4) { pairs.forEach { putInt(it) } })

private fun directoryBytes(entries: List<Entry>) = 2 + entries.size * 12 + 4 + entries.sumOf { it.outside }

private fun ByteBuffer.putDirectory(entries: List<Entry>) {
    var outside = position() + 2 + entries.size * 12 + 4
    putShort(entries.size.toShort())
    for (entry in entries) {
        putShort(entry.tag.toShort()).putShort(entry.type.toShort()).putInt(entry.count)
        if (entry.outside == 0) {
            put(entry.data.copyOf(4))
        } else {
            putInt(outside)
            entry.data.copyInto(array(), outside)
            outside += entry.outside
        }
    }
    putInt(0) // no next directory
    position(outside)
}
