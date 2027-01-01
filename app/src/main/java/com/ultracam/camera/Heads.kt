package com.ultracam.camera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.graphics.Rect
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.OrientationEventListener
import android.view.PixelCopy
import android.view.Surface
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Environment
import com.google.ai.edge.litert.TensorBuffer
import com.ultracam.FrameSize
import com.ultracam.Spot
import com.ultracam.ui.quarterTurn
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** The network's picture is a square, whatever the shape of the viewfinder. */
private const val SIDE = 640

/** For each place the network gives out middle and size and then how certain it is of each of 34 things. A head is one from any side. */
private const val NUMBERS = 4 + 34
private const val HEAD = 4 + 7
private const val FACE = 4 + 16
private const val EYE = 4 + 17

/**
 * The network misses heads that nearly fill its picture, so it looks a second time at a smaller one. On the PC it found 90 of 90 heads in
 * both together, from a quarter of the picture's width up to closer than the whole, and 81 in the first alone.
 */
private const val SMALLER = 0.6f

/** Heads are far above it even when they are small, dark or seen from behind. */
private const val CERTAIN = 0.5f

/** From close up an eye has 0.5 even in profile and far away, and the back of a head less than 0.1. */
private const val CERTAIN_EYE = 0.35f

/**
 * Whoever is followed is looked at from close up, this many heads wide. There the network found both eyes in faces 20 pixels wide, and in the
 * whole picture only from 90 on.
 */
private const val ROOM = 1.7f

/** Whoever is followed is looked at as often as the camera tells of faces, less often on a warm phone and on a hot one. */
private const val LOOK_EVERY_MS = 25L
private const val LOOK_EVERY_MS_WARM = 60L
private const val LOOK_EVERY_MS_HOT = 200L

/** So often there is a look at everyone, who otherwise go by the camera's faces and by how they moved. It is what costs power with nobody there. */
private const val ALL_EVERY_MS = 160L

/** Someone's head, and their face and eyes if they show them, in the viewfinder from 0 to 1 or on the sensor. [close] when only they were looked at. */
internal data class FoundHead(val area: Area, val face: Area? = null, val eyes: List<Point> = emptyList(), val close: Boolean = false) {
    fun moved(by: Point) = FoundHead(area.moved(by), face?.moved(by), eyes.map { Point(it.x + by.x, it.y + by.y) }, close)
}

private val ALL = Area(0f, 0f, 1f, 1f)

/** One picture for the network: the part [from] of the viewfinder, put [into] this part of its square, both from 0 to 1. */
internal class Look(val from: Area, val into: Area)

/** Where in the viewfinder lies what is at [x], [y] of its upright picture, all 0..1, while the phone is [held] so many degrees clockwise from portrait. */
internal fun fromUpright(x: Float, y: Float, held: Int) = when (held) {
    90 -> Spot(y, 1 - x)
    180 -> Spot(1 - x, 1 - y)
    270 -> Spot(1 - y, x)
    else -> Spot(x, y)
}

/** Puts [pixels] upright, because the network doesn't recognise heads that lie on their side, as red, green and blue from 0 to 1. */
internal fun upright(pixels: IntArray, side: Int, held: Int, into: FloatArray) {
    var to = 0
    for (y in 0 until side) {
        var from = when (held) {
            90 -> (side - 1) * side + y
            180 -> (side - 1 - y) * side + side - 1
            270 -> side - 1 - y
            else -> y * side
        }
        val step = when (held) { 90 -> -side; 180 -> -1; 270 -> side; else -> 1 }
        for (x in 0 until side) {
            val pixel = pixels[from]
            into[to++] = (pixel shr 16 and 255) / 255f
            into[to++] = (pixel shr 8 and 255) / 255f
            into[to++] = (pixel and 255) / 255f
            from += step
        }
    }
}

/** Where in the network's square, 0..1, the smaller picture lies when it is [shape] times as wide as high. */
internal fun smallerPart(shape: Float) = Area(0f, 0f, SMALLER * min(1f, shape), SMALLER * min(1f, 1 / shape)).run { moved(Point((1 - width) / 2, (1 - height) / 2)) }

/** Puts the picture [whole], a square of [side], into [part] of another one, each pixel the mean of those it takes the place of. Around it is grey. */
internal fun shrink(whole: FloatArray, side: Int, part: Area, into: FloatArray) {
    into.fill(0.45f)
    val left = (part.left * side).toInt()
    val top = (part.top * side).toInt()
    val width = (part.width * side).toInt()
    val height = (part.height * side).toInt()
    for (y in 0 until height) for (x in 0 until width) {
        val firstRow = y * side / height
        val nextRow = (y + 1) * side / height
        val firstColumn = x * side / width
        val nextColumn = (x + 1) * side / width
        var red = 0f
        var green = 0f
        var blue = 0f
        for (row in firstRow until nextRow) for (column in firstColumn until nextColumn) {
            val from = (row * side + column) * 3
            red += whole[from]
            green += whole[from + 1]
            blue += whole[from + 2]
        }
        val count = (nextRow - firstRow) * (nextColumn - firstColumn)
        val to = ((top + y) * side + left + x) * 3
        into[to] = red / count
        into[to + 1] = green / count
        into[to + 2] = blue / count
    }
}

/** What of a viewfinder, [shape] times as wide as high, shows [head] from close up. Null when there isn't enough around it, and the smaller picture is better, or when it is out of the picture. */
internal fun closeUp(head: Area, shape: Float): Area? {
    if (head.width <= 0 || head.height <= 0) return null
    val height = max(head.width * shape, head.height) * ROOM
    val width = height / shape
    if (width > 1 || height > 1) return null
    val left = (head.middle.x - width / 2).coerceIn(0f, 1 - width)
    val top = (head.middle.y - height / 2).coerceIn(0f, 1 - height)
    return Area(left, top, left + width, top + height)
}

/** Everyone in the viewfinder, from what the network gives [out] for each look: one number after the other for all places, then the next number for all. */
internal fun heads(out: List<Pair<FloatArray, Look>>, held: Int): List<FoundHead> {
    /** The best first. It finds each several times, so those that share more than [alike] are the same. */
    fun all(kind: Int, least: Float, alike: Float) = out.flatMap { (numbers, look) ->
        val places = numbers.size / NUMBERS
        (0 until places).filter { numbers[kind * places + it] >= least }.map { i ->
            val (x, y, width, height) = List(4) { numbers[it * places + i] / SIDE }
            fun corner(x: Float, y: Float) = fromUpright((x - look.into.left) / look.into.width, (y - look.into.top) / look.into.height, held)
                .let { Point(look.from.left + it.x * look.from.width, look.from.top + it.y * look.from.height) }
            val a = corner(x - width / 2, y - height / 2)
            val b = corner(x + width / 2, y + height / 2)
            numbers[kind * places + i] to Area(min(a.x, b.x), min(a.y, b.y), max(a.x, b.x), max(a.y, b.y))
        }
    }.sortedByDescending { it.first }.fold(emptyList<Area>()) { found, (_, area) -> if (found.none { it.overlap(area) > alike }) found + area else found }

    val heads = all(HEAD, CERTAIN, 0.5f)
    val faces = all(FACE, CERTAIN, 0.5f).groupBy { face -> heads.filter { face.middle in it }.maxByOrNull { it.overlap(face) } }
    val eyes = all(EYE, CERTAIN_EYE, 0f).map { it.middle }
    return heads.map { head ->
        val face = faces[head]?.first()
        FoundHead(head, face, eyes.filter { face != null && it in face }.take(2))
    }
}

/** The share of both together that both have in common. */
private fun Area.overlap(other: Area): Float {
    val common = (min(right, other.right) - max(left, other.left)).coerceAtLeast(0f) * (min(bottom, other.bottom) - max(top, other.top)).coerceAtLeast(0f)
    return common / (width * height + other.width * other.height - common)
}

/**
 * Finds heads, faces and eyes in the viewfinder, also of people who turn away, where the camera finds nobody. The network is YOLOv9, see assets/heads.txt.
 * It runs on the neural processor, which has nothing else to do, and is translated for the one of this phone, so on another it doesn't work.
 * [works] says whether it can, or that it can't any more, on a thread of its own.
 */
internal class HeadFinder(context: Context, private val works: (Boolean) -> Unit) : AutoCloseable {
    private val thread = HandlerThread("heads", Process.THREAD_PRIORITY_DEFAULT).apply { start() }
    private val handler = Handler(thread.looper)
    private val power = context.getSystemService(PowerManager::class.java)
    private val orientation = object : OrientationEventListener(context) {
        override fun onOrientationChanged(degrees: Int) {
            if (degrees != ORIENTATION_UNKNOWN) held = quarterTurn(held, degrees)
        }
    }
    @Volatile private var held = 0
    @Volatile private var nextMs = Long.MAX_VALUE
    private var allMs = 0L

    private var environment: Environment? = null
    private var model: CompiledModel? = null
    private var input = emptyList<TensorBuffer>()
    private var output = emptyList<TensorBuffer>()
    private val bitmap by lazy { Bitmap.createBitmap(SIDE, SIDE, Bitmap.Config.ARGB_8888, false, ColorSpace.get(ColorSpace.Named.SRGB)) }
    private val pixels by lazy { IntArray(SIDE * SIDE) }
    private val colours by lazy { FloatArray(SIDE * SIDE * 3) }
    private val smaller by lazy { FloatArray(SIDE * SIDE * 3) }

    init {
        handler.post {
            guarded {
                environment = Environment.create(mapOf(Environment.Option.DispatchLibraryDir to context.applicationInfo.nativeLibraryDir))
                val options = CompiledModel.Options(Accelerator.NPU).apply {
                    qualcommOptions = CompiledModel.QualcommOptions(CompiledModel.QualcommOptions.LogLevel.ERROR, htpPerformanceMode = CompiledModel.QualcommOptions.HtpPerformanceMode.BALANCED)
                }
                model = CompiledModel.create(context.assets, "heads.tflite", options, environment).also {
                    input = it.createInputBuffers()
                    output = it.createOutputBuffers()
                }
                nextMs = 0
                works(true)
            }
        }
    }

    /** While there is a viewfinder. */
    fun listen(on: Boolean) = if (on) orientation.enable() else orientation.disable()

    /**
     * [then] gets those found, whether that was a look at one alone and when the picture was taken, on this thread. The head [followed] is looked at from close up, and only now and
     * then everyone. [picture] is the upright viewfinder's size. Skipped while the last picture isn't done.
     */
    fun look(surface: Surface, picture: FrameSize, followed: Area?, then: (List<FoundHead>, Boolean, Long) -> Unit) {
        val takenMs = SystemClock.elapsedRealtime()
        if (takenMs < nextMs) return
        nextMs = Long.MAX_VALUE
        val close = followed != null && takenMs - allMs < ALL_EVERY_MS
        val shape = picture.width.toFloat() / picture.height
        val part = followed?.takeIf { close }?.let { closeUp(it, shape) }
        val from = (part ?: ALL).run { Rect((left * picture.width).roundToInt(), (top * picture.height).roundToInt(), (right * picture.width).roundToInt(), (bottom * picture.height).roundToInt()) }
        try {
            PixelCopy.request(surface, from, bitmap, { result ->
                guarded {
                    if (result == PixelCopy.SUCCESS) then(find(shape, part, whole = !close, smaller = followed == null || close && part == null).map { it.copy(close = close) }, close, takenMs)
                    if (!close) allMs = takenMs
                    val status = power.currentThermalStatus
                    nextMs = takenMs + when {
                        status >= PowerManager.THERMAL_STATUS_SEVERE -> LOOK_EVERY_MS_HOT
                        followed == null -> ALL_EVERY_MS
                        status >= PowerManager.THERMAL_STATUS_MODERATE -> LOOK_EVERY_MS_WARM
                        else -> LOOK_EVERY_MS
                    }
                }
            }, handler)
        } catch (e: IllegalArgumentException) {
            nextMs = 0 // the interface has just taken the surface away
            Log.w("HeadFinder", "surface", e)
        }
    }

    /** In the picture that was copied, which is only [part] of the viewfinder or else all of it, looked at as a [whole], [smaller] or both. */
    private fun find(shape: Float, part: Area?, whole: Boolean, smaller: Boolean): List<FoundHead> {
        val held = held
        bitmap.getPixels(pixels, 0, SIDE, 0, 0, SIDE, SIDE)
        upright(pixels, SIDE, held, colours)
        return heads(listOfNotNull(
            (colours to Look(part ?: ALL, ALL)).takeIf { whole || part != null },
            if (smaller) smallerPart(if (held % 180 == 0) shape else 1 / shape).let { shrink(colours, SIDE, it, this.smaller); this.smaller to Look(ALL, it) } else null,
        ).map { (picture, look) ->
            input[0].writeFloat(picture)
            model!!.run(input, output)
            output[0].readFloat() to look
        }, held)
    }

    /** Without it focus still has the camera's faces. */
    private fun guarded(block: () -> Unit) = try {
        block()
    } catch (e: Throwable) { // also when its library is missing
        Log.e("HeadFinder", "heads", e)
        nextMs = Long.MAX_VALUE
        works(false)
    }

    override fun close() {
        listen(false)
        nextMs = Long.MAX_VALUE
        handler.post {
            (input + output).forEach { it.close() }
            model?.close()
            environment?.close()
        }
        thread.quitSafely()
    }
}
