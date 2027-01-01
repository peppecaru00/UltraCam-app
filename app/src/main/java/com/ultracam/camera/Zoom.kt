package com.ultracam.camera

import com.ultracam.FrameSize
import com.ultracam.Lens
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** So much further than the longest lens the picture can be magnified. */
private const val BEYOND = 2f

/** In octaves: a lens is left only when the zoom is this far below what it shows by itself, or a finger that trembles there would switch back and forth. */
private const val STAYS = 0.04

/**
 * A lens that the zoom goes through. [own] is how much it magnifies by itself, in octaves: its focal length in RAW pixels for every one of them that
 * the clip is wide. Everything here counts magnification like that, because it means the same for every lens.
 */
internal class ZoomLens(val lens: Lens, val own: Double)

/** From the millimetres on the slider to a magnification and the lens for it. At its own number every lens shows all it has, although those numbers are rounded. */
internal class ZoomScale(lenses: List<ZoomLens>) {
    val lenses = lenses.sortedBy { it.own }
    val range = this.lenses.first().lens.equivalentMm.toFloat()..this.lenses.last().lens.equivalentMm * BEYOND

    fun at(mm: Float): Double {
        val next = lenses.indexOfFirst { it.lens.equivalentMm >= mm }
        if (next < 0) return lenses.last().run { own + log2(mm / lens.equivalentMm) }
        if (next == 0) return lenses.first().own
        val (from, to) = lenses[next - 1] to lenses[next]
        val share = log2(mm / from.lens.equivalentMm) / log2(to.lens.equivalentMm.toFloat() / from.lens.equivalentMm)
        return from.own + (to.own - from.own) * share
    }

    /** The longest lens that shows all of it and that [fits], but the one [now] in charge for a little longer. */
    fun lensFor(at: Double, now: Lens, fits: (Lens) -> Boolean = { true }) =
        (lenses.lastOrNull { if (it.lens == now) it.own <= at + STAYS else it.own <= at + 1e-6 && fits(it.lens) } ?: lenses.first()).lens

    /** The lens next to [now], on the side the zoom goes to if there is one. */
    fun beside(now: Lens, longer: Boolean): Lens? {
        val at = lenses.indexOfFirst { it.lens == now }
        if (at < 0) return null
        return (lenses.getOrNull(if (longer) at + 1 else at - 1) ?: lenses.getOrNull(if (longer) at - 1 else at + 1))?.lens
    }
}

/**
 * What to show at one moment. [zoom] is the magnification. Before a longer lens takes over, what [Lean] doesn't know of the way to where that one looks is
 * made up for, [near] goes from 0 to 1, and after a wider one did it is given back: [away] goes from 1 to 0. The next lens covers a [share] of the picture.
 * [longer] is whether that is the longer one.
 */
internal class ZoomStep(val timeNs: Long, val zoom: Double, val near: Float, val away: Float, val share: Float, val longer: Boolean)

/** Starts and ends gently. */
private fun eased(at: Double) = (at * at * (3 - 2 * at)).toFloat()

/**
 * How the zoom and the change from one lens to the next go on from picture to picture. The lens in charge is magnified until the next one is ready, so a
 * finger never has to wait. A longer lens can't show what lies around its picture, so the wider one goes to it: first its picture moves onto the longer
 * one's, and then that fades in. The other way round the wider one appears where the longer one looks.
 */
internal class ZoomPath(start: Double, fps: Int) {
    private companion object {
        /** Of the spring that pulls the zoom to where the finger is: it follows a tenth of a second behind. */
        const val PULL = 20.0
        const val NEAR_SECONDS = 0.25
        const val AWAY_SECONDS = 0.6
        /** In octaves: so close to what the lens shows by itself, nothing is magnified, and every pixel stays as it is. */
        const val RESTS = 0.01
    }

    private val fadeSeconds = (if (fps > 30) 4.0 else 5.0) / fps
    /** Also set by whoever moves the slider, while the camera's thread is busy with starting a lens. */
    @Volatile var goal = start
    /** Whether another lens should take over. */
    var leaves = false
    var zoom = start
        private set
    private var speed = 0.0
    private var near = 0.0
    private var away = 0.0
    @Volatile private var share = 0.0
    private var longer = false
    private var lastNs = 0L

    /** Whether the next lens is on its way in. Once it can be seen there is no way back before it is all there. */
    val changes get() = near > 0 || share > 0
    val covers get() = share > 0

    /** For a picture of the lens in charge, which shows [own] by itself. [other] is the same for the next one, null until it can take over. */
    fun step(timeNs: Long, own: Double, other: Double?): ZoomStep {
        val seconds = if (lastNs == 0L) 0.0 else ((timeNs - lastNs) / 1e9).coerceIn(0.0, 0.1)
        lastNs = timeNs
        val hands = other != null && (leaves || share > 0)
        if (hands) longer = other!! > own
        var to = if (goal < own + RESTS) own else goal
        if (hands && longer) to = max(to, other!!)
        val way = zoom - to
        val turn = (speed + PULL * way) * seconds
        val left = exp(-PULL * seconds)
        zoom = to + (way + turn) * left
        speed = (speed - PULL * turn) * left
        if (zoom < own || to == own && zoom < own + 1e-3) {
            zoom = own
            speed = max(speed, 0.0)
        }
        away = (away - seconds / AWAY_SECONDS).coerceAtLeast(0.0)
        near = if (hands && longer) (near + seconds / NEAR_SECONDS).coerceAtMost(1.0) else (near - seconds / NEAR_SECONDS).coerceAtLeast(0.0)
        // The spring never quite arrives.
        val there = !longer || near >= 1 && zoom >= other!! - 0.004
        share = if (hands && (share > 0 || there)) (share + seconds / fadeSeconds).coerceAtMost(1.0) else if (other == null) 0.0 else share
        return ZoomStep(timeNs, zoom, eased(near), eased(away), share.toFloat(), longer)
    }

    /** The next lens is in charge now. */
    fun taken() {
        away = if (longer) 0.0 else 1.0
        near = 0.0
        share = 0.0
        leaves = false
    }
}

/** Where a longer lens' picture lies in a wider one's, in widths of the picture and from its middle: so much larger, turned (both as a share, so small ones only) and moved. */
internal data class Likeness(val grows: Float, val turns: Float, val x: Float, val y: Float) {
    /** Exactly [SAME] for nothing: a minus in front of a zero would make a difference. */
    operator fun times(share: Float) = if (share == 0f) SAME else Likeness(grows * share, turns * share, x * share, y * share)
    operator fun plus(o: Likeness) = Likeness(grows + o.grows, turns + o.turns, x + o.x, y + o.y)
    operator fun minus(o: Likeness) = this + o * -1f
    /** The same in a picture that is magnified by so many more octaves. */
    fun closer(octaves: Double) = 2.0.pow(octaves).toFloat().let { copy(x = x * it, y = y * it) }

    companion object {
        val SAME = Likeness(0f, 0f, 0f, 0f)
    }
}

/**
 * No two lenses look at exactly the same place. The wider one's picture goes over to where the longer one looks on the way from one lens' magnification to the
 * other's, and only while the zoom moves: a frame that shifts by itself is seen at once, one that is being zoomed anyway hides it.
 */
internal class Lean {
    /** How far the lens in charge looks to where the longer one does, when it shows what that one does by itself: [longer]. */
    var now = Likeness.SAME
        private set
    var longer = 0.0
        private set

    /** The zoom went [from] there [to] here, in [seconds]. The lens in charge shows [own] by itself, and the [next] longer one that. [there] is where its picture lies then, null while nobody knows. */
    fun step(from: Double, to: Double, own: Double, next: Double?, there: Likeness?, seconds: Double) {
        if (next != null) longer = next
        val before = min(from, longer); val after = min(to, longer)
        if (after < before) now *= ((after - own) / (before - own)).coerceIn(0.0, 1.0).toFloat()
        else if (next != null) there?.let {
            // At the end of the way there is no movement left to hide in, so the rest goes by time.
            val part = if (to > next - 0.004) 1 - exp(-20 * seconds) else (after - before) / (next - before)
            now += (it - now) * part.coerceIn(0.0, 0.4).toFloat()
        }
    }

    /** The next lens is in charge now. The one before showed [own] by itself and looked [there]; [Likeness.SAME] for a longer next one, which leans nowhere. */
    fun taken(there: Likeness, own: Double) {
        now = there
        longer = own
    }
}

/**
 * Where the lenses' pictures lie in each other, from one start of the app to the next. A lens needs half a second to start, and only then it can be compared:
 * a quick zoom would be over, and the frame would have to shift by itself.
 */
internal class Known(private val read: (String) -> String?, private val write: (String, String) -> Unit) {
    private fun key(wide: Lens, long: Lens) = "seen ${wide.cameraId} ${long.cameraId}"

    operator fun get(wide: Lens, long: Lens): Likeness? =
        read(key(wide, long))?.split(' ')?.mapNotNull { it.toFloatOrNull() }?.takeIf { it.size == 4 && it.all(Float::isFinite) }?.let { (a, b, c, d) -> Likeness(a, b, c, d) }

    operator fun set(wide: Lens, long: Lens, like: Likeness) = write(key(wide, long), like.run { "$grows $turns $x $y" })
}

/**
 * The matrices of [base] for a picture that is magnified [by] and then lies [like] another one's. They go from the middle of a pixel in [out] to its place in
 * what was developed, which is [whole]; without a [base] all of its width is shown. Null when every pixel stays as it is.
 */
internal fun zoomed(base: FloatArray?, out: FrameSize, whole: FrameSize, by: Double, like: Likeness): FloatArray? {
    if (base == null && out == whole && by < 1.0005 && like == Likeness.SAME) return null
    val k = 1 / max(by, 1.0)
    val middleX = out.width / 2.0; val middleY = out.height / 2.0
    val c = k * (1 + like.grows); val s = k * like.turns
    val zoom = doubleArrayOf(
        c, -s, middleX - c * middleX + s * middleY + k * like.x * out.width,
        s, c, middleY - s * middleX - c * middleY + k * like.y * out.width,
        0.0, 0.0, 1.0,
    )
    val scale = whole.width / out.width.toDouble()
    val from = base ?: floatArrayOf(
        scale.toFloat(), 0f, (whole.width / 2.0 - scale * middleX).toFloat(), 0f, scale.toFloat(), (whole.height / 2.0 - scale * middleY).toFloat(), 0f, 0f, 1f,
    )
    return FloatArray(from.size) { i ->
        val row = i / 3 * 3
        (from[row] * zoom[i % 3] + from[row + 1] * zoom[3 + i % 3] + from[row + 2] * zoom[6 + i % 3]).toFloat()
    }
}

/** What a lens shows, small enough to compare it with another one's in a few milliseconds: four bytes a pixel in a log curve, where twice the light is a step and not a factor. */
internal class Small(val rgba: ByteArray, val width: Int) {
    val height = rgba.size / 4 / width
    fun code(at: Int, colour: Int) = rgba[at * 4 + colour].toInt() and 255
    val luma = FloatArray(width * height) { (code(it, 0) + 2 * code(it, 1) + code(it, 2)) / 1020f }
}

/** How [wide] and [long] differ: where [long] lies in [wide], and how many stops brighter [wide] is in red, green and blue. */
internal class Compared(val like: Likeness, val stops: FloatArray)

/** Only what stands out from its surroundings, [reach] pixels around: brightness and shading differ between lenses, edges don't. */
private fun edges(luma: FloatArray, width: Int, reach: Int): FloatArray {
    val height = luma.size / width
    val sums = DoubleArray((width + 1) * (height + 1))
    for (y in 0 until height) {
        var row = 0.0
        for (x in 0 until width) {
            row += luma[y * width + x]
            sums[(y + 1) * (width + 1) + x + 1] = sums[y * (width + 1) + x + 1] + row
        }
    }
    return FloatArray(luma.size) { i ->
        val left = (i % width - reach).coerceAtLeast(0); val right = (i % width + reach + 1).coerceAtMost(width)
        val top = (i / width - reach).coerceAtLeast(0); val bottom = (i / width + reach + 1).coerceAtMost(height)
        val sum = sums[bottom * (width + 1) + right] - sums[top * (width + 1) + right] - sums[bottom * (width + 1) + left] + sums[top * (width + 1) + left]
        luma[i] - (sum / ((right - left) * (bottom - top))).toFloat()
    }
}

/** How alike [a] is at (x + dx, y + dy) to [b] at (x, y), -1..1, over the part of [b] from (left, top) up to (right, bottom) that both have. 0 when there is nothing to see. */
private fun alike(a: FloatArray, b: FloatArray, width: Int, left: Int, top: Int, right: Int, bottom: Int, dx: Int, dy: Int, least: Float): Float {
    val height = a.size / width
    var both = 0f; var first = 0f; var second = 0f; var count = 0
    for (y in max(top, -dy) until minOf(bottom, height - dy)) for (x in max(left, -dx) until minOf(right, width - dx)) {
        val p = a[(y + dy) * width + x + dx]; val q = b[y * width + x]
        both += p * q; first += p * p; second += q * q; count++
    }
    val enough = least * least * count
    return if (count == 0 || first < enough || second < enough || count * 2 < (right - left) * (bottom - top)) 0f else both / sqrt(first * second)
}

/** What noise alone makes of a small picture, and more in the dark. */
private const val VISIBLE = 0.004f

/** Lenses lie up to 3 cm apart, so what is near is seen from the side: this much of the picture's width in each direction. */
private const val FAR = 0.16f

/**
 * Finds [long] in [wide], which should show about the same. Starts from [near] if that is known. Null when there is too little to see in them, as in the
 * dark or on a white wall, or when they look too different. [light] is what a code stands for, as in [lightScale].
 */
internal fun compare(wide: Small, long: Small, light: DoubleArray, near: Likeness? = null): Compared? {
    val width = long.width; val height = long.height
    val w = width.toFloat()
    var start = near ?: Likeness.SAME
    if (near == null) {
        fun quarter(of: Small) = FloatArray(width / 4 * (height / 4)) { i ->
            var sum = 0f
            for (y in 0..3) for (x in 0..3) sum += of.luma[(i / (width / 4) * 4 + y) * width + i % (width / 4) * 4 + x]
            sum / 16
        }
        val across = width / 4
        val a = edges(quarter(wide), across, 4); val b = edges(quarter(long), across, 4)
        val far = (FAR * across).roundToInt()
        var best = 0f
        for (dy in -far..far) for (dx in -far..far) {
            val now = alike(a, b, across, 0, 0, across, height / 4, dx, dy, VISIBLE)
            if (now > best) { best = now; start = Likeness(0f, 0f, dx * 4 / w, dy * 4 / w) }
        }
        if (best < 0.5f) return null
    }

    val a = edges(wide.luma, width, 8); val b = edges(long.luma, width, 8)
    val around = if (near == null) 6 else 3
    class Pair(val x: Float, val y: Float, val toX: Float, val toY: Float)
    val pairs = mutableListOf<Pair>()
    for (row in 0 until 6) for (column in 0 until 10) {
        val x = ((column + 0.5f) * width / 10).toInt(); val y = ((row + 0.5f) * height / 6).toInt()
        val u = (x + 0.5f - width / 2f) / w; val v = (y + 0.5f - height / 2f) / w
        val shiftX = ((start.grows * u - start.turns * v + start.x) * w).roundToInt(); val shiftY = ((start.turns * u + start.grows * v + start.y) * w).roundToInt()
        fun at(dx: Int, dy: Int) = alike(a, b, width, max(x - 7, 0), max(y - 7, 0), minOf(x + 8, width), minOf(y + 8, height), shiftX + dx, shiftY + dy, VISIBLE)
        var best = 0f; var bestX = 0; var bestY = 0
        for (dy in -around..around) for (dx in -around..around) at(dx, dy).let { if (it > best) { best = it; bestX = dx; bestY = dy } }
        if (best < 0.75f || abs(bestX) == around || abs(bestY) == around) continue
        // Between pixels, where a parabola through the best one and its neighbours is highest.
        fun peak(before: Float, after: Float) = (before - after) / (2 * (before - 2 * best + after)).coerceAtMost(-1e-6f)
        val fineX = peak(at(bestX - 1, bestY), at(bestX + 1, bestY)).coerceIn(-0.5f, 0.5f); val fineY = peak(at(bestX, bestY - 1), at(bestX, bestY + 1)).coerceIn(-0.5f, 0.5f)
        pairs += Pair(u, v, u + (shiftX + bestX + fineX) / w, v + (shiftY + bestY + fineY) / w)
    }
    var like = start
    var kept = pairs.toList()
    // What moves by itself or lies at another distance than most is left out more and more.
    for (within in floatArrayOf(1f, 0.02f, 0.01f, 0.006f, 0.006f)) {
        val before = like
        kept = pairs.filter { hypot(it.x * (1 + before.grows) - it.y * before.turns + before.x - it.toX, it.x * before.turns + it.y * (1 + before.grows) + before.y - it.toY) < within }
        if (kept.size < 5) break
        val n = kept.size
        val x = kept.sumOf { it.x.toDouble() } / n; val y = kept.sumOf { it.y.toDouble() } / n
        val toX = kept.sumOf { it.toX.toDouble() } / n; val toY = kept.sumOf { it.toY.toDouble() } / n
        val spread = kept.sumOf { (it.x - x).pow(2) + (it.y - y).pow(2) }
        var grows = 0.0; var turns = 0.0
        // From a few places close together nobody can tell.
        if (n >= 8 && spread / n > 0.02) {
            grows = kept.sumOf { (it.x - x) * (it.toX - toX) + (it.y - y) * (it.toY - toY) } / spread - 1
            turns = kept.sumOf { (it.x - x) * (it.toY - toY) - (it.y - y) * (it.toX - toX) } / spread
            if (abs(grows) > 0.08 || abs(turns) > 0.06) { grows = 0.0; turns = 0.0 }
        }
        like = Likeness(grows.toFloat(), turns.toFloat(), (toX - (1 + grows) * x + turns * y).toFloat(), (toY - turns * x - (1 + grows) * y).toFloat())
    }
    if (kept.size < 5) {
        if (near != null) return compare(wide, long, light) // it isn't there any more
        like = start
    }

    // The same places in both, but for what is too dark or too bright to compare.
    val sums = DoubleArray(6)
    for (y in 2 until height step 4) for (x in 2 until width step 4) {
        val u = x - width / 2f; val v = y - height / 2f
        val toX = (width / 2f + (1 + like.grows) * u - like.turns * v + like.x * w).roundToInt(); val toY = (height / 2f + like.turns * u + (1 + like.grows) * v + like.y * w).roundToInt()
        if (toX !in 0 until width || toY !in 0 until height) continue
        val p = toY * width + toX; val q = y * width + x
        if (wide.luma[p] !in 0.12f..0.85f || long.luma[q] !in 0.12f..0.85f) continue
        for (c in 0..2) { sums[c] += light[wide.code(p, c)].coerceAtLeast(0.0); sums[3 + c] += light[long.code(q, c)].coerceAtLeast(0.0) }
    }
    return Compared(like, FloatArray(3) { if (sums[it] > 1e-6 && sums[3 + it] > 1e-6) log2(sums[it] / sums[3 + it]).toFloat().coerceIn(-3f, 3f) else 0f })
}
