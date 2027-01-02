package com.ultracam.raw

import com.ultracam.Microphones
import com.ultracam.camera.pictureAxes
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.ShortBuffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RawTest {
    @get:Rule val folder = TemporaryFolder()

    private val emitted = mutableListOf<String>()
    private val matcher = FrameMatcher<String, String>(maxWaiting = 2) { image, result -> emitted += "$image-$result" }

    @Test fun `pairs whichever side arrives first`() {
        matcher.image(10, "a")
        matcher.result(10, "A")
        matcher.result(20, "B")
        matcher.image(20, "b")
        assertEquals(listOf("a-A", "b-B"), emitted)
    }

    @Test fun `keeps capture order while a result is late`() {
        matcher.image(10, "a")
        matcher.image(20, "b")
        assertEquals(emptyList<String>(), emitted)
        matcher.result(10, "A")
        assertEquals(listOf("a-A"), emitted)
        matcher.result(20, "B")
        assertEquals(listOf("a-A", "b-B"), emitted)
    }

    @Test fun `results without a picture do not shift the pairs`() {
        matcher.result(10, "A")
        matcher.result(20, "B")
        matcher.result(30, "C")
        matcher.image(20, "b")
        matcher.image(30, "c")
        assertEquals(listOf("b-B", "c-C"), emitted)
    }

    @Test fun `a lost result is replaced by the one before it`() {
        matcher.image(10, "a")
        matcher.result(10, "A")
        matcher.image(20, "b")
        matcher.result(30, "C")
        matcher.image(30, "c")
        assertEquals(listOf("a-A", "b-A", "c-C"), emitted)
    }

    @Test fun `a lost first result is replaced by the next one`() {
        matcher.image(10, "a")
        matcher.result(20, "B")
        matcher.image(20, "b")
        assertEquals(listOf("a-B", "b-B"), emitted)
    }

    @Test fun `pictures do not wait for ever, and flush empties the queue`() {
        listOf("a", "b", "c").forEachIndexed { i, image -> matcher.image(10L + i, image) }
        assertEquals(listOf("a-null"), emitted)
        matcher.result(11, "B")
        matcher.image(13, "d")
        matcher.flush()
        assertEquals(listOf("a-null", "b-B", "c-B", "d-B"), emitted)
    }

    @Test fun `counts missing frames despite timing jitter`() {
        val gaps = GapCounter(fps = 60)
        val period = 1_000_000_000L / 60
        val steps = listOf(0L, period, 2 * period + 3_000_000, 3 * period - 2_000_000, 6 * period, 7 * period)
        assertEquals(listOf(0, 0, 0, 0, 2, 0), steps.map { gaps.missingBefore(5_000_000_000 + it) })
    }

    @Test fun `short gaps are filled while the disk keeps up`() {
        assertEquals(0, copiesFor(missing = 0, waiting = 1, capacity = 40))
        assertEquals(2, copiesFor(missing = 2, waiting = 20, capacity = 40))
        assertEquals(0, copiesFor(missing = 2, waiting = 21, capacity = 40))
        assertEquals(0, copiesFor(missing = 4, waiting = 1, capacity = 40))
    }

    @Test fun `sound is stretched to the speed the picture plays at`() {
        val gaps = GapCounter(fps = 60)
        val period = 1e9 / 59.749 // measured on one lens
        for (frame in (0..600) - setOf(100, 101, 300)) gaps.missingBefore(5_000_000_000 + (frame * period).toLong())
        assertEquals(59.749 / 60, gaps.stretch(), 1e-7)
        assertEquals(1.0, GapCounter(fps = 60).stretch(), 0.0)
    }

    @Test fun `crop is centred on an even row`() {
        assertEquals(0, cropTop(3072, 3072))
        assertEquals(384, cropTop(3072, 2304))
        assertEquals(456, cropTop(3072, 2160))
        assertEquals(8, cropTop(60, 42))
    }

    @Test fun `white level grows with the bits`() {
        assertEquals(listOf(1023, 4092, 16368), listOf(64f, 256.2f, 1023.8f).map { black -> rawWhite(FloatArray(4) { black }) })
    }

    @Test fun `numbering holes are closed after a write error`() {
        val file = { number: Int -> File(folder.root, "$number") }
        listOf(0, 1, 3, 4).forEach { file(it).writeText("$it") }
        closeNumberingGaps(6, file)
        assertEquals(listOf("0", "1", "2", "3"), folder.root.list()!!.sorted())
        assertEquals(listOf("0", "1", "3", "4"), (0..3).map { file(it).readText() })
    }

    @Test fun `sound starts with the first picture`() {
        // Sound frame 4800 was captured 100 ms after the picture started, so the picture starts at sound frame 0.
        assertEquals(0, framesToSkip(1_000_000_000, 4800, 1_100_000_000))
        assertEquals(9600, framesToSkip(1_300_000_000, 4800, 1_200_000_000))
        assertEquals(-2400, framesToSkip(1_000_000_000, 0, 1_050_000_000))
        assertEquals(-48_000, framesToSkip(0, 0, 3_600_000_000_000))

        val sound = ByteArray(12) { it.toByte() }
        assertArrayEquals(byteArrayOf(8, 9, 10, 11), align(sound, 2))
        assertArrayEquals(ByteArray(4) + sound, align(sound, -1))
        assertArrayEquals(sound, align(sound, 0))
        assertEquals(0, align(sound, 3).size)
    }

    @Test fun `motion starts with the first picture, at the speed the picture plays at`() {
        val turns = listOf(Measured(1_000, 1f, 0f, 0f), Measured(1_001_000, 3f, 0f, 0f), Measured(6_001_000, 5f, -1f, 0.5f))
        val pushes = listOf(Measured(3_501_000, 0f, 9.80665f, 0f))
        val back = pictureAxes(90, front = false)
        val log = motionLog(turns, pushes, startNs = 501_000, stretch = 1.002, readoutMs = 8.4321, back, "OPPO", "CPH,2841")!!
        val lines = log.lines()
        assertEquals(
            listOf(
                "GYROFLOW IMU LOG", "version,1.3", "id,CPH 2841", "orientation,XYZ", "note,UltraCam", "vendor,OPPO", "frame_readout_time,8.432", "frame_readout_direction,0",
                "tscale,0.000001", "gscale,1", "ascale,1", "t,gx,gy,gz,ax,ay,az",
            ),
            lines.take(12),
        )
        // Halfway between the first two measurements, then every one after that.
        assertEquals(listOf("0,2.00000,0.00000,0.00000,0.0000,1.0000,0.0000", "501,3.00000,0.00000,0.00000,0.0000,1.0000,0.0000", "5511,5.00000,-1.00000,0.50000,0.0000,1.0000,0.0000", ""), lines.drop(12))
        assertEquals(499 > log.indexOf("t,gx"), true) // Gyroflow looks for it only there
        assertEquals(log, motionFrom(log, 0.0))
        assertEquals(lines.take(12) + listOf("0,3.00000,0.00000,0.00000,0.0000,1.0000,0.0000", "4511,5.00000,-1.00000,0.50000,0.0000,1.0000,0.0000", ""), motionFrom(log, 0.001).lines())
        assertEquals(true, "orientation,Xyz\n" in motionLog(turns, emptyList(), 501_000, 1.0, 0.0, pictureAxes(270, front = true), "OPPO", "CPH2841")!!)
        assertEquals(null, motionLog(emptyList(), pushes, 501_000, 1.0, 0.0, back, "OPPO", "CPH2841"))
    }

    @Test fun `peak reads signed little-endian samples`() {
        // Left and right by themselves, and nothing of what was read earlier.
        assertEquals(listOf(0.5f, 1f), peaks(ShortBuffer.wrap(shortArrayOf(100, Short.MIN_VALUE, -0x4000, 7, 0x7FFF, 0x7FFF)), 4))
        assertEquals(listOf(0f, 0f), peaks(ShortBuffer.allocate(4), 0))
    }

    @Test fun `each microphone lands on the side it is on`() {
        fun heard(layout: Microphones, rotation: Int, front: Boolean = false) =
            shortArrayOf(1, 2, 1, 2, 9, 9).also { microphone(layout, rotation, front).place(ShortBuffer.wrap(it), 4) }.toList()
        val straight = listOf<Short>(1, 2, 1, 2, 9, 9)
        val turned = listOf<Short>(2, 1, 2, 1, 9, 9)
        for (layout in listOf(Microphones.STEREO, Microphones.RAW)) {
            assertEquals(listOf(straight, turned, straight, straight), listOf(0, 90, 180, 270).map { heard(layout, it) })
            assertEquals(listOf(straight, straight, straight, turned), listOf(0, 90, 180, 270).map { heard(layout, it, front = true) })
        }
        assertEquals(listOf<Short>(1, 1, 1, 1, 9, 9), heard(Microphones.TOP, 90))
        assertEquals(listOf<Short>(2, 2, 2, 2, 9, 9), heard(Microphones.BOTTOM, 0))
    }

    @Test fun `wav header`() {
        val header = ByteBuffer.wrap(wavHeader(192_000)).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(44, header.capacity())
        assertEquals(192_036, header.getInt(4))
        assertEquals(192_000, header.getInt(24) * header.getShort(32))
        assertEquals(192_000, header.getInt(40))
    }

    @Test fun `time code counts pairs above 30 fps`() {
        fun code(frame: Int, fps: Int) = timeCode(frame, fps).take(4).joinToString(" ") { "%02x".format(it) }
        assertEquals("23 59 00 00", code(24 * 59 + 23, 24))
        assertEquals("00 00 01 00", code(24 * 60, 24))
        assertEquals("29 00 00 00", code(58, 60))
        assertEquals("29 80 00 00", code(59, 60))
        assertEquals("24 00 00 80", code(49, 50))
        assertEquals("00 00 00 01", code(30 * 3600, 30))
    }

    /** check_dng.py puts pixels behind these headers and reads the files with rawpy, tifffile and exiftool. */
    @Test fun `headers for the DNG check`() {
        fun matrix(vararg values: Int) = IntArray(18) { if (it % 2 == 0) values[it / 2] else 10_000 }
        val daylight = Calibration(
            21,
            matrix(9152, -2885, -1034, -4527, 12_671, 2035, -1190, 2323, 5402),
            matrix(10_100, 0, 0, 0, 10_000, 0, 0, 0, 9900),
        )
        val tungsten = Calibration(
            17,
            matrix(12_311, -5521, -678, -3811, 12_403, 1571, -512, 1498, 5613),
            matrix(10_000, 0, 0, 0, 10_000, 0, 0, 0, 10_000),
        )
        // Point by point 1, 1.01, 1.02 and so on, each colour a whole number above the one before.
        val shading = Shading(17, 13, FloatArray(17 * 13 * 4) { 1f + it / 4 / 100f + it % 4 })
        val target = File("build/dng-check").apply { mkdirs() }
        for ((name, width, height, arrangement, bits) in listOf(
            listOf("small_full", 100, 60, 3, 10), listOf("small_crop", 100, 42, 3, 10), listOf("front_crop", 100, 42, 2, 10),
            listOf("sensor_full", 4096, 3072, 3, 10), listOf("sensor_crop", 4096, 2304, 3, 10),
            listOf("small_12", 100, 42, 3, 12), listOf("sensor_12", 4080, 2288, 3, 12), listOf("small_14", 100, 42, 3, 14), listOf("sensor_14", 4096, 2304, 3, 14),
        )) {
            val sensorRows = mapOf(100 to 60, 4096 to if (bits == 14) 2560 else 3072, 4080 to 2552).getValue(width as Int)
            val clip = ClipInfo(
                width, height as Int, 60, orientation(90), cfaPattern(arrangement as Int), "Maker", "Model 1",
                "2026:12:23 22:45:01", listOf(daylight, tungsten), bits as Int, sensorRows,
            )
            val frame = FrameInfo(
                61, floatArrayOf(64f, 64.25f, 64.5f, 64.75f), 1023 shl bits - 10, intArrayOf(512, 1000, 1, 1, 640, 1000),
                iso = 400, exposureNs = 8_333_333, aperture = 1.65f, focalLength = 6.86f,
                forward = matrix(7012, 1011, 1619, 2812, 7911, -723, 201, -2911, 10_961), shading = shading,
            )
            File(target, "$name.header").writeBytes(dngHeader(clip, frame))
        }
        // For check_ucraw2mov.py: what real clips say, with the maker's measurements only and with the camera's own matrix.
        val vignette = Shading(17, 13, FloatArray(17 * 13 * 4) { i -> 1 + ((i / 4 % 17 - 8) * (i / 4 % 17 - 8) + (i / 68 - 6) * (i / 68 - 6)) / 100f * (1 + i % 4 / 3 * 0.1f) })
        val film = ClipInfo(640, 360, 24, orientation(90), cfaPattern(3), "Maker", "Model 1", "2026:12:23 22:45:01", listOf(daylight, tungsten), 14, 480)
        for ((name, forward) in listOf("film_measured" to null, "film_forward" to matrix(7012, 1011, 1619, 2812, 7911, -723, 201, -2911, 10_961))) {
            val frame = FrameInfo(0, FloatArray(4) { 1024f }, 16383, intArrayOf(512, 1000, 1, 1, 640, 1000), lift = 4f, iso = 400, exposureNs = 8_333_333, forward = forward, shading = vignette, noise = 2e-4 to 2e-7)
            File(target, "$name.header").writeBytes(dngHeader(film, frame))
        }
        // A frame whose capture result never came must still open.
        val bare = ClipInfo(100, 60, 24, 1, cfaPattern(3), "Maker", "Model 1", "2026:12:23 22:45:01", listOf(daylight))
        File(target, "bare_full.header").writeBytes(dngHeader(bare, FrameInfo(0, FloatArray(4) { 64f }, 1023)))
    }
}
