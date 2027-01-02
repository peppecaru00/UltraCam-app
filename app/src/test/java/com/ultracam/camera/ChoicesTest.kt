package com.ultracam.camera

import android.hardware.camera2.CameraMetadata
import com.ultracam.CameraSettings
import com.ultracam.Aid
import com.ultracam.Codec
import com.ultracam.Curve
import com.ultracam.FocusArea
import com.ultracam.Follow
import com.ultracam.FrameSize
import com.ultracam.LOOK_NONE
import com.ultracam.LOOK_REC709
import com.ultracam.Lens
import com.ultracam.Microphones
import com.ultracam.RawCompression
import com.ultracam.Spot
import com.ultracam.raw.Calibration
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt
import org.junit.Assert.assertArrayEquals
import com.ultracam.Stabilization
import com.ultracam.WhiteBalance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChoicesTest {
    private val uhd = FrameSize(3840, 2160)
    private val hd = FrameSize(1920, 1080)
    private val rawFull = FrameSize(4096, 3072)
    private val rawWide = FrameSize(4096, 2304)
    private val main = Lens("2", 24, false)

    private val info = LensInfo(
        modes = mapOf(
            Codec.H264 to mapOf(uhd to listOf(24, 30), hd to listOf(24, 30, 60)),
            Codec.RAW to mapOf(rawFull to listOf(24, 30), rawWide to listOf(24, 30)),
        ),
        isoRange = 50..6400,
        shutterRangeNs = 10_000L..4 * NS_PER_SECOND,
        nearestFocus = 10f,
        movesLens = true,
        movesPicture = true,
    )
    private val settings = CameraSettings(main, Codec.H264, uhd, 30)

    private fun candidate(id: String, mm: Int, front: Boolean = false, logical: Boolean = false, listed: Boolean = true) =
        LensCandidate(Lens(id, mm, front), logical, listed)

    @Test
    fun `single lenses replace the logical camera and are sorted with the front last`() {
        val lenses = pickLenses(
            listOf(
                candidate("0", 23, logical = true), candidate("1", 24, front = true), candidate("2", 24, listed = false),
                candidate("3", 14, listed = false), candidate("4", 72), candidate("5", 239),
            )
        )
        assertEquals(listOf("3", "2", "4", "5", "1"), lenses.map { it.cameraId })
        assertEquals("2", closestLens(lenses, 24, front = false)?.cameraId)
        assertEquals("1", closestLens(lenses, 72, front = true)?.cameraId)
    }

    @Test
    fun `the logical camera returns when its single lens can't be opened`() {
        assertEquals(listOf("0"), pickLenses(listOf(candidate("0", 24, logical = true))).map { it.cameraId })
        assertEquals("1", closestLens(listOf(Lens("1", 24, true)), 24, front = false)?.cameraId)
        assertNull(closestLens(emptyList(), 24, front = false))
    }

    @Test
    fun `focal length is converted by the sensor diagonal`() {
        assertEquals(50, equivalentMm(50f, 36f, 24f))
        assertEquals(24, equivalentMm(5.5f, 8f, 6f))
    }

    @Test
    fun `wide raw crop keeps the full width and a height that is a multiple of 8`() {
        assertEquals(listOf(rawFull, rawWide), rawSizes(rawFull))
        assertEquals(FrameSize(4080, 2288), rawSizes(FrameSize(4080, 3064))[1])
        assertEquals(1, rawSizes(FrameSize(4096, 2304)).size)
    }

    @Test fun `ProRes is only offered as fast as the processor packs it`() {
        val uhd = FrameSize(3840, 2160)
        fun fastest(codec: Codec, size: FrameSize) = listOf(24, 25, 30, 50, 60, 120).last { packsInTime(codec, size, it) }
        assertEquals(listOf(60, 60, 30, 30, 30), listOf(Codec.PRORES_LT, Codec.PRORES, Codec.PRORES_HQ, Codec.PRORES_4444, Codec.PRORES_RAW).map { fastest(it, uhd) })
        assertEquals(listOf(30, 30, 24), listOf(Codec.PRORES_LT, Codec.PRORES_HQ, Codec.PRORES_4444).map { fastest(it, FrameSize(4080, 2552)) })
        assertTrue(Codec.PRORES_RAW.isRaw && !Codec.PRORES_HQ.isRaw && Codec.PRORES_LT.isLog)
    }

    @Test
    fun `frame rates respect the camera and the encoder`() {
        val fixed = listOf(15, 24, 30, 60)
        assertEquals(listOf(24, 25, 30), usableRates(fixed, 33_333_334))
        assertEquals(listOf(24, 25), usableRates(fixed, 40_000_000))
        assertEquals(listOf(24, 25, 30, 50, 60), usableRates(fixed, 0))
        assertEquals(listOf(24, 25, 30), usableRates(fixed, 0) { it <= 30 })
        assertEquals(listOf(24), usableRates(listOf(24), 0)) // a camera that ends below them can't do the European ones
    }

    @Test
    fun `invalid settings move to the nearest valid ones`() {
        val hd60 = settings.copy(size = hd, fps = 60)
        assertEquals(hd60, info.settle(hd60))
        assertEquals(30, info.settle(hd60.copy(size = uhd)).fps)
        val raw = info.settle(hd60.copy(codec = Codec.RAW))
        assertEquals(rawWide to 30, raw.size to raw.fps)
        assertEquals(rawFull, info.settle(settings.copy(codec = Codec.RAW, size = FrameSize(4080, 3064))).size)
        assertEquals(Codec.H264, info.settle(settings.copy(codec = Codec.HEVC10)).codec)
    }

    @Test
    fun `manual values are kept within the lens and the frame duration`() {
        val s = info.settle(settings.copy(size = hd, fps = 60, iso = 12800, shutterNs = NS_PER_SECOND / 24, focus = 20f))
        assertEquals(6400, s.iso)
        assertEquals(NS_PER_SECOND / 60, s.shutterNs)
        assertEquals(10f, s.focus)
        assertNull(info.copy(nearestFocus = 0f).settle(s).focus)
        val caps = info.caps(s)
        assertEquals(NS_PER_SECOND / 60, caps.shutterRangeNs.last)
        assertEquals(listOf(24, 30, 60), caps.frameRates)
    }

    @Test
    fun `automatic exposure opens the shutter like a film camera before it raises the ISO`() {
        val lens = info.copy(isoRange = 100..6400, develops = true, sensor = FrameSize(4096, 3072), sensorModes = { _, _, _ -> SensorMode(1, 3072, 12, highestIso = 1600) })
        fun at(iso: Int, seconds: Double, s: CameraSettings = settings) = lens.exposure(s, Exposure(iso, (seconds * NS_PER_SECOND).toLong()).light, flickerHz = 100)
        fun Exposure.parts() = iso to (NS_PER_SECOND / shutterNs).toInt()
        assertEquals(800 to 1000, at(800, 1 / 1000.0).parts()) // the sun
        assertEquals(1200 to 100, at(800, 1.5 / 100).parts()) // whole flickers of a lamp only
        assertEquals(1600 to 50, at(1600, 1 / 50.0).parts())
        assertEquals(800 * 3 to 33, at(2400, 0.03).parts())
        assertEquals(25_600 to 33, at(25_600, 5.0).parts()) // the end
        assertEquals(600 to 100, at(600, 1 / 100.0).parts()) // rather a lower ISO than flicker
        assertEquals(400 to 100_000, at(400, 1 / 100_000.0).parts())
        assertEquals(1600 to 100, at(1600, 1 / 100.0, settings.copy(fps = 60)).parts())
        // The same light, whatever part of it is set by hand.
        assertEquals(400 to 25, at(1600, 1 / 100.0, settings.copy(iso = 400, fps = 24)).parts())
        assertEquals(1600 to 200, at(800, 1 / 100.0, settings.copy(shutterNs = 5_000_000)).parts())
        assertEquals(100 to 50, at(400, 1 / 200.0, settings.copy(iso = 100)).parts()) // lower only by hand
        assertEquals(500 to 100, at(9, 1.0, settings.copy(iso = 500, shutterNs = 10_000_000)).parts())
        // Where nothing is bright, more light and less gain. White paper is 1.
        fun lit(seconds: Double, brightest: Double) = lens.exposure(settings, Exposure(800, (seconds * NS_PER_SECOND).toLong()).light, 100, brightest = brightest).parts()
        assertEquals(listOf(800 to 1000, 205 to 256, 103 to 128, 100 to 125), listOf(100.0, 2.0, 1.0, 0.3).map { lit(1 / 1000.0, it) })
        assertEquals(400 to 50, lit(1 / 100.0, 1.0)) // no longer than a film camera's for that
        // In dim light it opens sooner when nothing moves, and light that wavers doesn't close it again at once.
        fun dim(iso: Int, calm: Boolean, before: Long = 0) = lens.exposure(settings, Exposure(iso, 20_000_000).light, 100, calm = calm, before = before).parts().second
        assertEquals(listOf(50, 33, 50, 33), listOf(dim(1100, true), dim(1300, true), dim(2300, false), dim(2500, false)))
        assertEquals(listOf(33, 50, 33, 50), listOf(dim(1100, true, 30_000_000), dim(800, true, 30_000_000), dim(2300, false, 30_000_000), dim(1600, false, 30_000_000)))
        // It never goes further than there is light to collect, or for the night than the noise allows.
        val range = lens.lightRange(settings)
        assertEquals(12_800 * 10 / 9 to 33, lens.exposure(settings, range.endInclusive, 100).parts()) // three flickers instead of a whole frame
        assertEquals(400 to 100_000, lens.exposure(settings, range.start, 100).parts())
    }

    @Test
    fun `the sensor gets a lower ISO than the picture, because highlights need the room`() {
        val wide = info.copy(isoRange = 100..6400, develops = true, sensor = FrameSize(4096, 3072))
        val two = wide.copy(sensorModes = { _, _, _ -> SensorMode(1, 3072, 12, highestIso = 1600) })
        assertEquals(listOf(100, 100, 160, 200, 200, 400, 800, 3200), listOf(100, 200, 320, 400, 800, 1600, 3200, 12_800).map { wide.sensorIso(settings, it) })
        assertEquals(listOf(100, 100, 800, 1600, 1600), listOf(100, 400, 3200, 6400, 25_600).map { two.sensorIso(settings, it) })
        val spare = wide.copy(sensorModes = { _, _, _ -> SensorMode(1, 3072, 12, highestIso = 1600, spare = 2f) })
        assertEquals(listOf(100, 100, 400, 1600), listOf(400, 800, 3200, 25_600).map { spare.sensorIso(settings, it) })
        val more = wide.copy(sensorModes = { _, _, _ -> SensorMode(1, 3072, 12, highestIso = 1600, lowestIso = 200, spare = 0.5f) })
        assertEquals(listOf(200, 400, 1600, 1600), listOf(400, 800, 3200, 25_600).map { more.sensorIso(settings, it) })
        val base = wide.copy(sensorModes = { _, _, _ -> SensorMode(1, 3072, 12, highestIso = 1600, lowestIso = 200) })
        assertEquals(200, base.caps(settings).isoRange.first)
        // The least noise is where the highlights are just complete, and once more where the sensor's own noise falls.
        assertEquals(listOf(listOf(800), listOf(400), listOf(400), listOf(400)), listOf(wide, two, spare, more).map { it.caps(settings).bestIsos })
        assertEquals(listOf(200), wide.copy(logIso = 2).caps(settings).bestIsos)
        assertEquals(listOf(800, 2000), wide.copy(cleanIso = 500).caps(settings).bestIsos)
        assertEquals(listOf(400), wide.copy(cleanIso = 500, sensorModes = { _, _, _ -> SensorMode(1, 3072, 12, highestIso = 200) }).caps(settings).bestIsos) // never gets there
        val waits = wide.copy(cleanIso = 500, sensorModes = { _, _, _ -> SensorMode(1, 3072, 12, highestIso = 1600, waitsAt = 200) })
        assertEquals(listOf(100, 160, 200, 200, 575, 800, 1600), listOf(400, 640, 800, 1900, 2000, 3200, 12_800).map { waits.sensorIso(settings, it) })
        assertEquals(listOf(200, 1150, 1150, 1600), listOf(1900, 2000, 3200, 12_800).map { waits.sensorIso(settings, it, kept = 2f) }) // the driver halves it
        assertEquals(listOf(400, 2000), waits.caps(settings).bestIsos)
        assertEquals(listOf(200, 200, 400), listOf(400, 800, 1600).map { base.sensorIso(settings, it) }) // the camera would shorten the exposure below its base
        assertEquals(listOf(true to true, false to true), listOf(true, false).map { on -> base.caps(settings.copy(dualGain = on)).run { dualGain to offersDualGain } })
        assertEquals(800, info.sensorIso(settings, 800)) // the camera's own picture can't be made brighter afterwards
        // Highlights that aren't there need no room: a wall in the evening, white paper, a lamp.
        fun LensInfo.lit(s: CameraSettings = settings) = listOf(0.2, 1.0, 50.0).map { sensorIso(s, 1600, brightest = it) }
        assertEquals(listOf(1600, 1560, 400), wide.lit())
        assertEquals(listOf(1600, 1560, 200), spare.lit())
        val byHand = settings.copy(iso = 1600)
        assertEquals(listOf(200, 200, 200), spare.lit(byHand.copy(codec = Codec.HEVC10, curve = Curve.LOGC3))) // by hand it stays as it is in log
        for (rec709 in listOf(byHand.copy(codec = Codec.HEVC8), byHand.copy(codec = Codec.HEVC10, curve = Curve.REC709))) assertEquals(spare.lit(), spare.lit(rec709))
        assertEquals(listOf(200, 1600), listOf(4.0, 0.5).map { waits.sensorIso(settings, 1600, kept = 1.5f, brightest = it) }) // all the way or not at all
    }

    @Test
    fun `preview has the shape of the clip`() {
        val available = listOf(uhd, FrameSize(1920, 1440), FrameSize(1440, 1080), hd, FrameSize(1280, 720), FrameSize(640, 480))
        assertEquals(hd, previewSizeFor(uhd, available))
        assertEquals(FrameSize(1440, 1080), previewSizeFor(FrameSize(4080, 3064), available))
        assertEquals(hd, previewSizeFor(FrameSize(4080, 2288), available))
        assertNull(previewSizeFor(uhd, listOf(uhd)))
        // A small preview in nearly the right shape is worse than a sharp one.
        assertEquals(hd, previewSizeFor(FrameSize(4080, 2552), available + FrameSize(720, 480)))
    }

    @Test
    fun `the encoder starts more coarsely in dim light`() {
        assertEquals(listOf(18, 26, 34), listOf(3.1e-5, 2e-4, 5e-3).map { startQp(it, 25) })
        assertEquals(listOf(22, 30, 34), listOf(3.1e-5, 2e-4, 5e-3).map { startQp(it, 60) })
        assertEquals(18, startQp(1e-7, 30))
        assertEquals(startQp(2e-4, 30), startQp(null, 30))
    }

    @Test
    fun `data rate and time left`() {
        assertEquals(180_000_000, videoBitrate(Codec.HEVC10, uhd, 30))
        assertEquals(180_000_000, videoBitrate(Codec.HEVC10, uhd, 60)) // The encoder can't do more.
        assertEquals(300_000_000, videoBitrate(Codec.H264, uhd, 60))
        assertEquals(1_200_000_000, videoBitrate(Codec.APV, uhd, 60))
        assertEquals(36_000_000, videoBitrate(Codec.HEVC10, hd, 24))
        assertEquals(4096L * 3072 * 10 / 8 * 30, bytesPerSecond(Codec.RAW, rawFull, 30))
        assertEquals(4096L * 3072 * 12 / 8 * 30 * 7 / 10, bytesPerSecond(Codec.UCRAW, rawFull, 30, rawBits = 12))
        for (level in RawCompression.entries.filter { !it.exact }) {
            assertEquals(codedBitrate(level, rawFull, 30, 14) / 8, bytesPerSecond(Codec.UCRAW, rawFull, 30, rawBits = 14, level))
        }
        val levels = COMPRESSIONS.map { bytesPerSecond(Codec.UCRAW, rawFull, 60, rawBits = 10, it) }
        assertEquals(levels.sortedDescending(), levels)
        assertEquals(10, secondsLeft(2_000_000_000, 100_000_000))
        assertEquals(0, secondsLeft(500_000_000, 100_000_000))
    }

    @Test
    fun `clips are upright for every way to hold the phone`() {
        assertEquals(listOf(90, 180, 270, 0), listOf(0, 90, 180, 270).map { clipRotation(90, it, front = false) })
        assertEquals(listOf(270, 180, 90, 0), listOf(0, 90, 180, 270).map { clipRotation(270, it, front = true) })
    }

    @Test
    fun `gaps between frames count as dropped`() {
        assertEquals(0, droppedBetween(0, 33_333, 30))
        assertEquals(0, droppedBetween(0, 45_000, 30))
        assertEquals(2, droppedBetween(0, 100_000, 30))
    }

    @Test fun `every lens has the noise that was measured`() {
        fun electrons(lens: String, two: Boolean, gain: Double) = sensorNoise("CPH2841", lens, two, gain)!!.let { (shot, floor) -> 1 / shot to sqrt(floor) / shot }
        assertEquals(6750.0, electrons("2", true, 800.0).first, 1e-6)
        for ((lens, two, gain, read) in listOf(listOf("2", true, 800.0, 2.7), listOf("2", true, 50.0, 8.2), listOf("5", true, 449.0, 6.3), listOf("5", true, 500.0, 1.8), listOf("3", false, 12_800.0, 1.7)))
            assertEquals(read as Double, electrons(lens as String, two as Boolean, gain as Double).second, 0.02)
        assertEquals(4.0, electrons("2", true, 326.0).second, 0.1) // between two of them
        assertNull(sensorNoise("CPH2841", "9", true, 100.0))
        assertNull(sensorNoise("SM-S938B", "2", true, 100.0)) // Android's numbers have to do
    }

    @Test fun `noise can be left in, and is where nothing can be done about it`() {
        val clip = settings.copy(fps = 60, noiseReduction = 3, stabilization = Stabilization.STRONG)
        val lens = info.copy(develops = true, sensor = rawFull, movesLens = true, feelsTurns = true)
        fun levels(on: LensInfo, s: CameraSettings) = on.caps(s).run { noiseReductions to noiseReduction }
        assertEquals((0..3).toList() to 3, levels(lens, clip.copy(fps = 30)))
        assertEquals(0, lens.noiseReduction(clip.copy(fps = 30, noiseReduction = 0)))
        for (fps in listOf(50, 60)) for (level in Stabilization.entries) assertEquals((0..3).toList() to 3, levels(lens, clip.copy(fps = fps, stabilization = level)))
        // Open gate is too much at 60, and so is all that is read for a steadied 4K clip: that one is made from fewer lines.
        assertEquals(listOf(2, 1, 0), listOf(30, 50, 60).map { effort(rawFull, it) })
        // the viewfinder leaves the clip its time
        assertEquals(listOf(2, 0, 0), listOf(viewEffort(FrameSize(3840, 2160), 30), viewEffort(FrameSize(3840, 2160), 60), viewEffort(rawFull, 30)))
        assertEquals(listOf(rawFull, FrameSize(4096, 2592)), listOf(50, 60).map { developedSize(rawFull, 3072, clip.size, moves = true, it) })
        assertEquals(rawFull, developedSize(rawFull, 3072, rawFull, moves = true, 60))
        assertEquals(emptyList<Int>() to 0, levels(lens, clip.copy(codec = Codec.RAW, size = rawFull)))
        assertEquals(listOf(0, 1) to 1, levels(lens.copy(develops = false), clip))
    }

    @Test fun `DCG tall is only there where two gains reach 60 fps`() {
        assertEquals(FrameSize(4080, 2552), tallSize("CPH2841", "2", FrameSize(4080, 3064)))
        assertEquals(FrameSize(4096, 2560), tallSize("CPH2841", "4", rawFull))
        for (id in listOf("1", "3", "5")) assertNull(tallSize("CPH2841", id, rawFull))
        assertNull(tallSize("Pixel 9", "2", rawFull))
    }

    @Test fun `without PRO the camera decides, and clips play everywhere`() {
        val lens = info.copy(modes = Codec.entries.associateWith { mapOf(uhd to listOf(30, 60)) }, develops = true, sensor = FrameSize(4096, 3072), sensorModes = { _, _, _ -> SensorMode(1, 3072, 12, highestIso = 1600) })
        val pro = settings.copy(codec = Codec.APV, size = uhd, fps = 60, iso = 800, shutterNs = 5_000_000, focus = 1f, area = FocusArea.SPOT, whiteBalance = WhiteBalance.CLOUDY, curve = Curve.LOGC3, look = "My look.cube", aids = setOf(Aid.PEAKING, Aid.GRID), dualGain = false, noiseReduction = 0)
        val normal = lens.settle(pro.copy(pro = false))
        assertEquals(
            CameraSettings(pro.lens, Codec.HEVC8, uhd, 60, stabilization = pro.stabilization, curve = Curve.REC709, aids = setOf(Aid.GRID), noiseReduction = 0, pro = false), normal,
        )
        val caps = lens.caps(normal)
        assertEquals(listOf(Codec.H264, Codec.HEVC8), caps.codecs)
        // Each has its own, and without PRO it is the cleanest to begin with.
        assertEquals(listOf(3, 1, 0), listOf(normal, normal.copy(noiseReductionNormal = 1), normal.copy(pro = true, noiseReductionNormal = 1)).map(lens::noiseReduction))
        assertEquals(listOf(true, false, true, true), listOf(caps.dualGain, caps.offersDualGain, caps.curves.isEmpty(), caps.noiseReductions == (0..3).toList()))
        assertEquals(pro, lens.settle(pro))
    }

    @Test fun `without PRO every lens has the sizes of the main one, so the zoom can go from one to the other`() {
        val open = FrameSize(4080, 3064)
        val main = info.copy(modes = mapOf(Codec.HEVC8 to mapOf(uhd to listOf(30, 60, 120), open to listOf(24, 30))), develops = true, sensor = FrameSize(4080, 3064))
        val wide = info.copy(modes = mapOf(Codec.HEVC8 to mapOf(uhd to listOf(30, 60), rawFull to listOf(24, 30))), develops = true, sensor = rawFull, feelsTurns = true, movesLens = false).withSizesOf(main)
        val s = settings.copy(codec = Codec.HEVC8, size = open, pro = false)
        assertEquals(listOf(open, open), listOf(main, wide).map { it.settle(s).size })
        assertEquals(listOf(open, open).map { it.width / 2 }, listOf(main, wide).map { it.previewSize(s)!!.width })
        assertEquals("its own with PRO", rawFull, wide.settle(s.copy(size = rawFull, pro = true)).size)
        assertEquals("a rate it hasn't got", 60, wide.settle(s.copy(size = uhd, fps = 120)).fps)
        assertEquals(listOf(true, false, false), listOf(s, s.copy(pro = true), s.copy(lens = Lens("1", 24, true))).map(main::zooms))
        // A steadied clip shows less of what the lens sees, which counts as magnified.
        assertEquals(1.1, main.covered(s.copy(size = uhd)) / wide.covered(s.copy(size = uhd, stabilization = Stabilization.MEDIUM)), 0.08)
    }

    @Test fun `the viewfinder of developed clips is developed from RAW and has their shape`() {
        val tall = FrameSize(4080, 2552)
        val lens = info.copy(develops = true, sensor = FrameSize(4080, 3064), feelsTurns = true, movesLens = true, previews = listOf(hd, FrameSize(1440, 1080)))
        fun size(clip: FrameSize, stabilization: Stabilization = Stabilization.OPTICAL) = lens.previewSize(settings.copy(size = clip, stabilization = stabilization))
        assertEquals(listOf(hd, FrameSize(2040, 1528), FrameSize(2040, 1272)), listOf(uhd, FrameSize(4080, 3064), tall).map(::size))
        assertEquals(listOf(FrameSize(1920, 1200), FrameSize(1848, 1160), FrameSize(1696, 1056)), Stabilization.entries.drop(2).map { size(tall, it) })
        assertEquals(hd, lens.previewSize(settings.copy(codec = Codec.RAW, size = tall)))
        // At 120 fps there is no time to look for movement.
        val fast = lens.copy(modes = mapOf(Codec.HEVC10 to mapOf(uhd to listOf(60, 120), hd to listOf(60, 120))))
        assertEquals(listOf(true, false), listOf(60, 120).map { Stabilization.STRONG in fast.caps(settings.copy(codec = Codec.HEVC10, fps = it)).stabilizations })
        // Nor for a fine viewfinder. The whole width is in view, also where the clip itself is made from two by two pixels.
        assertEquals(listOf(FrameSize(960, 536), FrameSize(960, 536)), listOf(uhd, hd).map { fast.previewSize(settings.copy(codec = Codec.HEVC10, size = it, fps = 120, stabilization = Stabilization.OPTICAL)) })
    }

    @Test fun `settings survive a restart unless the lens is gone or the text is old`() {
        val all = CameraSettings(main, Codec.APV, rawFull, 60, 400, 5_000_000, 1.5f, WhiteBalance.CLOUDY, Stabilization.STRONG,
            Curve.LOGC3, "My look.cube", -1.5f, 3200, 7, follow = Follow.HEAD, setOf(Aid.FALSE_COLOUR, Aid.GRID), RawCompression.SMALL, dualGain = false, noiseReduction = 0, area = FocusArea.SPOT, spot = Spot(0.3f, 0.7f), noiseReductionNormal = 1, isoSmooth = true, microphones = Microphones.TOP, burn = true)
        for (s in listOf(all, settings)) assertEquals(s, settingsFrom(s.toText(), listOf(main), main))
        val other = Lens("5", 230, false)
        assertEquals(all.copy(lens = other), settingsFrom(all.toText(), listOf(other), other))
        // From before there were such settings:
        assertEquals(all.copy(compression = RawCompression.LOSSLESS, dualGain = true, noiseReduction = 2, area = FocusArea.AUTO, spot = Spot(0.5f, 0.5f), noiseReductionNormal = 3, isoSmooth = false, microphones = Microphones.STEREO, burn = false), settingsFrom(all.toText().split(";").take(17).joinToString(";"), listOf(main), main))
        // What an older version had and this one doesn't is left out.
        assertEquals(all.copy(curve = Curve.OLOG2), settingsFrom(all.toText().replace("LOGC3", "HLG").replace("GRID", "GRID,ZEBRA,HISTOGRAM"), listOf(main), main))
        for (text in listOf(null, "", "2;PRORES;3840;2160;30", "2;H264")) assertNull(settingsFrom(text, listOf(main), main))
    }

    @Test fun `only UCRAW can be compressed, with loss only by a phone with the encoder, and densely only when there is time`() {
        val lens = info.copy(modes = info.modes + (Codec.UCRAW to mapOf(rawFull to listOf(30, 60))), packs = true)
        val small = settings.copy(codec = Codec.UCRAW, size = rawFull, fps = 30, compression = RawCompression.SMALL)
        assertEquals(RawCompression.SMALL to COMPRESSIONS, lens.caps(small).run { compression to compressions })
        assertEquals(RawCompression.SMALL to COMPRESSIONS - RawCompression.DENSE, lens.caps(small.copy(fps = 60)).run { compression to compressions })
        assertEquals(RawCompression.LOSSLESS to listOf(RawCompression.LOSSLESS, RawCompression.DENSE), lens.copy(packs = false).caps(small).run { compression to compressions })
        assertEquals(RawCompression.LOSSLESS, lens.caps(small.copy(compression = RawCompression.LOSSLESS)).compression)
        for (caps in listOf(lens.copy(packs = false).caps(small.copy(fps = 60)), lens.caps(settings.copy(compression = RawCompression.SMALL)))) {
            assertEquals(RawCompression.LOSSLESS to emptyList<RawCompression>(), caps.run { compression to compressions })
        }
        assertEquals(RawCompression.SMALL, lens.settle(small.copy(codec = Codec.H264)).compression) // remembered
    }

    @Test fun `every clip but RAW is steadied in three levels, and optical needs a lens that moves`() {
        val lens = info.copy(modes = info.modes + (Codec.APV to mapOf(uhd to listOf(30))), develops = true, movesPicture = false, feelsTurns = true)
        val stiff = lens.copy(movesLens = false)
        fun LensInfo.used(codec: Codec = Codec.APV) = Stabilization.entries.map { stabilization(settings.copy(codec = codec, stabilization = it)) }
        assertEquals(Stabilization.entries, lens.caps(settings.copy(codec = Codec.APV)).stabilizations)
        assertEquals(Stabilization.entries, lens.used())
        assertEquals(Stabilization.entries - Stabilization.OPTICAL, stiff.caps(settings.copy(codec = Codec.APV)).stabilizations)
        assertEquals(Stabilization.entries.map { if (it == Stabilization.OPTICAL) Stabilization.MEDIUM else it }, stiff.used())
        val lensOnly = listOf(Stabilization.OFF) + List(4) { Stabilization.OPTICAL }
        assertEquals(lensOnly, lens.used(Codec.RAW))
        // Where the camera makes the clip there is one level or none.
        assertEquals(lensOnly, lens.copy(develops = false).used(Codec.H264))
        assertEquals(listOf(Stabilization.OFF, Stabilization.OPTICAL, Stabilization.MEDIUM), lens.copy(develops = false, movesPicture = true).caps(settings).stabilizations)
    }

    @Test fun `every level that steadies the picture holds a wide lens still`() {
        val lens = info.copy(develops = true, feelsTurns = true, movesLens = true)
        fun held(on: LensInfo, mm: Int) = Stabilization.entries.filter { on.holdsLens(settings.copy(lens = settings.lens.copy(equivalentMm = mm), stabilization = it)) }
        assertEquals(Stabilization.entries - Stabilization.OPTICAL, held(lens, 23))
        assertEquals(listOf(Stabilization.OFF), held(lens, 69))
        assertEquals(listOf(Stabilization.OFF), held(lens.copy(feelsTurns = false), 23))
    }

    @Test fun `focus follows only what the camera can find`() {
        assertEquals(emptyList<Follow>(), follows(null, false))
        assertEquals(listOf(Follow.OFF, Follow.HEAD), follows(null, true))
        assertEquals(Follow.entries, follows(CameraMetadata.STATISTICS_FACE_DETECT_MODE_FULL, true))
        val lens = info.copy(follows = follows(CameraMetadata.STATISTICS_FACE_DETECT_MODE_FULL, false))
        assertEquals(listOf(Follow.OFF, Follow.EYES, Follow.FACE, Follow.FACE), Follow.entries.map { lens.follow(settings.copy(follow = it)) })
        assertEquals(listOf(Follow.OFF, Follow.FACE, Follow.FACE, Follow.FACE), Follow.entries.map { lens.copy(follows = follows(CameraMetadata.STATISTICS_FACE_DETECT_MODE_SIMPLE, false)).follow(settings.copy(follow = it)) })
        assertEquals(Follow.OFF, info.follow(settings))
        assertEquals(Follow.HEAD, lens.settle(settings.copy(follow = Follow.HEAD)).follow) // remembered
    }

    @Test fun `focus that stays in one place follows nobody, and by hand or on a lens without focus it is nowhere`() {
        val lens = info.copy(follows = Follow.entries)
        val centre = lens.settle(settings.copy(area = FocusArea.CENTRE))
        assertEquals(listOf(FocusArea.CENTRE, Follow.OFF, emptyList<Follow>()), lens.caps(centre).run { listOf(area, follow, follows) })
        for ((other, s) in listOf(lens to centre.copy(focus = 2f), lens.copy(nearestFocus = 0f) to centre, lens to centre.copy(area = FocusArea.AUTO))) {
            assertEquals(listOf(FocusArea.AUTO, Follow.EYES, Follow.entries), other.caps(s).run { listOf(area, follow, follows) })
            assertEquals(s.area, other.settle(s).area) // remembered
        }
    }

    @Test fun `the names of older versions still mean something`() {
        val text = settings.toText()
        // Following faces was a switch.
        for ((old, new) in listOf("true" to Follow.EYES, "false" to Follow.OFF)) {
            val before = text.split(";").toMutableList().also { it[15] = old }.joinToString(";")
            assertEquals(settings.copy(follow = new), settingsFrom(before, listOf(settings.lens), settings.lens))
        }
        assertEquals(Stabilization.MEDIUM, settingsFrom(text.replace(";${settings.stabilization};", ";HYBRID;"), listOf(settings.lens), settings.lens)?.stabilization)
    }

    @Test fun `ISO counts like OPPO's in every clip we develop`() {
        val lens = info.copy(modes = info.modes + (Codec.APV to mapOf(uhd to listOf(30))), isoRange = 100..6400, develops = true)
        val wanted = settings.copy(iso = 50)
        for (codec in Codec.entries.filter { it in lens.modes }) assertEquals(100..25_600, lens.caps(lens.settle(wanted.copy(codec = codec))).isoRange)
        assertEquals(100..12_800, lens.copy(logIso = 2).caps(wanted).isoRange)
        assertEquals(100, lens.settle(wanted).iso)
        assertEquals(400, lens.exposure(lens.settle(settings), 0.0, 100).iso) // by itself it keeps the highlights
    }

    @Test fun `every curve gives its published values and turns back into the same light`() {
        assertEquals(0.391007, Curve.LOGC3.code(0.18), 1e-6) // ARRI: 400 of 1023
        assertEquals(0.092809, Curve.LOGC3.code(0.0), 1e-9)
        assertEquals(0.149658, Curve.LOGC3.code(0.010591), 1e-6) // where its two halves meet
        for (curve in Curve.entries) for (light in listOf(0.001, 0.0059, 0.0075, 0.0105, 0.0107, 0.18, 1.0, 3.5, 11.0)) {
            assertEquals("$curve $light", light, curve.light(curve.code(light)), light * 0.05)
        }
    }

    @Test fun `log is for 10 bits and remembered while another codec is selected`() {
        val lens = info.copy(modes = info.modes + (Codec.APV to mapOf(uhd to listOf(30))), develops = true)
        val logC = settings.copy(codec = Codec.APV, curve = Curve.LOGC3)
        assertEquals(Curve.LOGC3 to Curve.entries, lens.caps(logC).run { curve to curves })
        val h264 = lens.settle(logC.copy(codec = Codec.H264))
        assertEquals(null to emptyList<Curve>(), lens.caps(h264).run { curve to curves })
        assertEquals(Curve.LOGC3, h264.curve)
        val flat = logC.copy(curve = Curve.REC709)
        assertEquals(null, lens.caps(flat).curve)
        // The camera makes the Rec.709 look; any other look and false colour need the log picture.
        fun shown(s: CameraSettings) = lens.caps(s).run { viewCurve to hasLook }
        assertEquals(listOf(Curve.REC709 to true, Curve.REC709 to false, Curve.REC709 to false), listOf(logC, h264, flat).map(::shown))
        assertEquals(listOf(Curve.LOGC3 to true, Curve.REC709 to false, Curve.REC709 to false), listOf(logC, h264, flat).map { shown(it.copy(look = "My look.cube")) })
        assertEquals(listOf(Curve.LOGC3 to true, Curve.OLOG2 to false, Curve.OLOG2 to false), listOf(logC, h264, flat).map { shown(it.copy(aids = setOf(Aid.FALSE_COLOUR))) })
        assertEquals(listOf(Curve.LOGC3, Curve.OLOG2, Curve.OLOG2), listOf(logC, h264, flat).map(lens::developed))
        assertNull(lens.copy(develops = false).caps(h264).viewCurve)
    }

    @Test fun `a look goes into the clip only when that is switched on and there is one, and the clip is in Rec709 then`() {
        val lens = info.copy(modes = Codec.entries.associateWith { mapOf(uhd to listOf(30)) }, develops = true)
        val film = settings.copy(codec = Codec.HEVC10, curve = Curve.LOGC3, look = "My look.cube", burn = true)
        fun burnt(s: CameraSettings) = lens.settle(s).let { lens.caps(it).burnt to lens.label(it) }
        assertEquals("My look.cube" to null, burnt(film))
        assertEquals(LOOK_REC709 to null, burnt(film.copy(look = LOOK_REC709)))
        for (s in listOf(film.copy(burn = false), film.copy(look = LOOK_NONE))) assertEquals(null to Curve.LOGC3, burnt(s))
        // These have no log picture that a look could be made from.
        for (s in listOf(film.copy(curve = Curve.REC709), film.copy(codec = Codec.UCRAW), film.copy(codec = Codec.HEVC8), film.copy(pro = false))) assertEquals(null to null, burnt(s))
        assertEquals("what it is developed in stays", Curve.LOGC3, lens.developed(film))
    }

    @Test fun `highlights beyond the end of O-Log2 bend instead of being cut off`() {
        assertEquals(Curve.OLOG2.code(8.0), Curve.OLOG2.record(8.0), 1e-9)
        val codes = listOf(7.9, 8.0, 8.1, 12.0, 16.0, 24.0, 31.0).map(Curve.OLOG2::record)
        assertEquals(codes.distinct().sorted(), codes)
        assertTrue(codes.last() < 1)
        assertEquals(Curve.LOGC3.code(31.0), Curve.LOGC3.record(31.0), 0.0)
    }

    @Test fun `the Rec709 look rises steadily and puts grey and white where a screen expects them`() {
        assertEquals(0.0, rec709(0.0), 0.0)
        assertEquals(0.42, rec709(0.18), 0.01)
        assertEquals(0.79, rec709(1.0), 0.01)
        assertEquals(1.0, rec709(BRIGHTEST), 1e-9)
        val curve = List(200) { rec709(it / 10.0) }
        assertEquals(curve.sorted(), curve)
    }

    @Test fun `automatic exposure is made brighter or darker only without PRO`() {
        val lens = info.copy(evRange = -3f..3f)
        val both = listOf(false, true).map { lens.settle(settings.copy(ev = -9f, pro = it)) }
        assertEquals(listOf(-3f, 0f), both.map { it.ev })
        assertEquals(listOf(-3f..3f, 0f..0f), both.map { lens.caps(it).evRange })
    }

    @Test fun `every clip is made from RAW where the phone can`() {
        val lens = info.copy(develops = true)
        assertEquals(listOf(true, false, true), listOf(lens.usesRaw(settings), info.usesRaw(settings), info.usesRaw(settings.copy(codec = Codec.RAW))))
    }

    @Test fun `UCRAW is filmed like CinemaDNG`() {
        val both = info.copy(modes = info.modes + (Codec.UCRAW to info.modes.getValue(Codec.RAW)), develops = true)
        val wanted = settings.copy(size = rawWide, stabilization = Stabilization.STRONG, curve = Curve.OLOG2)
        val (raw, ucraw) = listOf(Codec.RAW, Codec.UCRAW).map { both.settle(wanted.copy(codec = it)) }
        assertEquals(raw.copy(codec = Codec.UCRAW), ucraw)
        assertEquals(rawWide, ucraw.size)
        assertEquals(both.caps(raw).copy(compressions = listOf(RawCompression.LOSSLESS, RawCompression.DENSE)), both.caps(ucraw))
        assertEquals(true, both.usesRaw(ucraw))
    }

    @Test fun `two gains are used where the sensor has them for the size and the rate`() {
        fun mode(id: String, height: Int, fps: Int) = sensorMode("CPH2841", id, height, fps)?.mode
        assertEquals(listOf(27, 27, null), listOf(mode("2", 2288, 24), mode("2", 2160, 60), mode("2", 3064, 30)))
        assertEquals(listOf(23, null), listOf(mode("4", 2304, 60), mode("4", 3072, 30)))
        assertEquals(listOf(14, 6, null), listOf(mode("5", 2160, 30), mode("5", 3072, 30), mode("5", 2160, 60)))
        assertNull(mode("3", 2160, 30))
        assertEquals(12, mode("1", 2304, 30))
        assertNull(sensorMode("CPH2841", "1", 2160, 30, developed = true))
        assertNull(sensorMode("Pixel 9", "2", 2160, 30))
        // 120 fps has one gain, and is only for clips we develop.
        val fast = listOf("1", "2", "3", "4", "5").map { sensorMode("CPH2841", it, 2160, 120, developed = true) }
        assertEquals(listOf(null, 40, null, 31, null), fast.map { it?.mode })
        assertTrue(fast.filterNotNull().none { it.twoGains })
        assertNull(sensorMode("CPH2841", "2", 2160, 120))
    }

    @Test fun `a developed clip uses the whole width for open gate and the same middle for 4K and 1080p`() {
        val sensors = listOf(FrameSize(4080, 3064), FrameSize(4096, 3072))
        assertEquals(listOf(1, 1), sensors.map { developedScale(it, it) })
        assertEquals(listOf(1, 1), sensors.map { developedScale(it, uhd) })
        assertEquals(listOf(2, 2), sensors.map { developedScale(it, hd) })
    }

    @Test fun `the camera's own matrix is used unless it is empty`() {
        fun diagonal(v: Int) = IntArray(18) { if (it % 2 == 1) 128 else if (it % 8 == 0) v else 0 }
        assertNull(toBt2020(diagonal(128)))
        assertArrayEquals(floatArrayOf(0.6274f, 0.3293f, 0.0433f), toBt2020(diagonal(256))!!.copyOf(3), 0.0001f)
    }

    @Test fun `sensor colours become BT2020 as the DNG specification says`() {
        // The main lens's calibration and the neutral of a real picture; the result was calculated separately in Python.
        fun fractions(vararg v: Int) = IntArray(18) { if (it % 2 == 0) v[it / 2] else 10_000 }
        val daylight = Calibration(
            21, fractions(7958, -2931, -599, -4103, 12298, 1517, -1629, 3132, 4958),
            fractions(9922, 0, 0, 0, 10000, 0, 0, 0, 10156),
        )
        val tungsten = Calibration(
            17, fractions(10717, -4897, 361, -4242, 13889, 2471, -1003, 2620, 6874),
            fractions(9922, 0, 0, 0, 10000, 0, 0, 0, 10078),
        )
        val matrix = toBt2020(listOf(daylight, tungsten), doubleArrayOf(0.4755859, 1.0, 0.4560547))
        val wanted = floatArrayOf(0.8745f, 0.3219f, -0.1964f, -0.1057f, 1.3042f, -0.1986f, 0.1120f, -0.9057f, 1.7936f)
        assertArrayEquals(wanted, matrix, 0.0005f)
        assertEquals(3f, matrix.sum(), 0.0001f)
    }

    @Test fun `white in the log picture lies where the last colour fills the sensor`() {
        assertEquals(1.5625f, room(doubleArrayOf(0.46, 1.0, 0.64))) // blue, in daylight
        assertEquals(1f, room(doubleArrayOf(1.0, 0.9, 0.3)))
        // What O-Log2 bends at the top stays below 1, and has to be found there.
        assertEquals(Curve.OLOG2.record(SENSOR_WHITE * 8).toFloat(), info.caps(settings, 8f, Curve.OLOG2).clipCode, 0f)
    }

    @Test fun `the log curve gives the values in OPPO's white paper`() {
        val halfCode = 0.5 / 1023
        assertEquals(0.486829841, oLog2(0.177773433), halfCode)
        assertEquals(0.58015879, oLog2(0.38964844), halfCode)
        assertEquals(1.0, oLog2(12.0), halfCode)
        val curve = toneCurve(BRIGHTEST, Curve.OLOG2::code)
        assertEquals(listOf(0f, 1f), listOf(curve[0], curve[curve.size - 2]))
        assertEquals(true, (3 until curve.size step 2).all { curve[it] >= curve[it - 2] && curve[it] <= 1f })
    }

    @Test fun `a RAW picture tells how much of it the sensor can't hold`() {
        // 256 x 128 pixels, so eight places are looked at. In the second and the last one a single colour is full.
        val wide = ByteBuffer.allocate(256 * 128 * 2).order(ByteOrder.nativeOrder())
        for (i in 0 until 256 * 128) wide.putShort(i * 2, (800 shl 4).toShort())
        for (at in listOf(65, 65 * 256 + 192)) wide.putShort(at * 2, (900 shl 4).toShort())
        assertEquals(2 / 8f, highlights(wide, 512, packed = false, 256, 128, 14).full)
        assertEquals(836 / 959f, highlights(wide, 512, packed = false, 256, 128, 14).top) // where the brightest place is
        val packed = ByteBuffer.allocate(320 * 128)
        packed.put(65 / 4 * 5 + 65 % 4, (900 shr 2).toByte())
        assertEquals(1 / 8f, highlights(packed, 320, packed = true, 256, 128, 10).full)
    }

    @Test fun `the camera brightens the viewfinder only as far as its curve can't`() {
        assertEquals(listOf(100, 100, 200, 3199), listOf(1, 8, 16, 1000).map { viewBoost(SENSOR_WHITE * it, SENSOR_WHITE * 8, 3199) })
        assertEquals(100, viewBoost(SENSOR_WHITE * 64, SENSOR_WHITE, 100)) // phones that can't
        // What the finished Rec.709 picture loses above is hardly to be seen.
        assertEquals(true, rec709(viewPeak(Curve.REC709, LOOK_REC709)) > 0.95)
    }
}
