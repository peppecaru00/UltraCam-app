package com.ultracam.camera

import android.hardware.DataSpace
import android.hardware.HardwareBuffer
import android.media.Image
import android.media.ImageWriter
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.util.Log
import android.view.Surface
import com.ultracam.Curve
import com.ultracam.FrameSize
import com.ultracam.Lens
import com.ultracam.raw.Calibration
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.pow

private const val TAG = "Stage"

/** So many of the viewfinder's pictures can wait for the screen. */
private const val VIEWS = 3

/** So many of the encoder's pictures can be open at once. */
private const val WRITTEN = 4

/** So long the next lens may look for focus and light before it takes over as it is. */
private const val PATIENCE_NS = 900_000_000L

/** After so many looks without finding one lens' picture in the other's there is nothing to find, and nothing that could be seen to jump. */
private const val LOOKS = 6

/** What a [lens] needs to be zoomed. [covered]: how many RAW pixels its clip is wide without that. [ahead]: every lens holds back as many pictures as the one that needs most. [longer]: the one after it. */
internal class Zoomed(val lens: Lens, val covered: Double, val ahead: Int, val path: ZoomPath, val longer: ZoomLens?, val known: Known)

/** Gently while it [shows], or every small error would. */
private fun Likeness?.towards(like: Likeness, shows: Boolean) = if (this == null || !shows) like else this * 0.65f + like * 0.35f

/** How much further the clip's pictures lie from each other than the viewfinder's, which are steadied in another way. */
private class Fit {
    var more: Likeness? = null
    /** What is left of that from the lens before. */
    var rest = Likeness.SAME

    fun like(step: ZoomStep) = if (step.longer) rest * (step.away * (1 - step.near)) + (more ?: Likeness.SAME) * step.near else rest * step.away

    fun taken(longer: Boolean) {
        rest = if (longer) Likeness.SAME else more ?: Likeness.SAME
        more = null
    }
}

/**
 * Where what [RawDeveloper]s make goes: to the screen and to the encoder. With a [path] several lenses take turns here, each with its own developer. The
 * one that [lead]s decides when a picture is shown, and while they change the newest one of the [second] is laid over it. The clip runs behind the
 * viewfinder where it is steadied, so it goes through the same steps later, by the time a picture was taken.
 * Everything runs on [handler], one picture after the other: the graphics chip can't do two things at once anyway.
 */
internal class Stage(
    encoder: Surface?, private val packer: Packer?, val view: RawView?, private val size: FrameSize, private val fps: Int, private val curve: Curve, layout: Layout, label: Curve?,
    val path: ZoomPath?, colours: ColourSensor?,
) : AutoCloseable {
    /** What was shown when, and by whom. The rest is as in [Lean]. */
    private class Moment(val step: ZoomStep, val lead: RawDeveloper, val second: RawDeveloper?, val found: Likeness?, val now: Likeness, val longer: Double) {
        /** Where the lens in charge looks, and where the other one does, with so much [more] than in the viewfinder. */
        fun like(more: Likeness = Likeness.SAME) = (now + more).closer(step.zoom - longer)
        fun other(more: Likeness = Likeness.SAME) = if (step.longer) Likeness.SAME else ((found ?: Likeness.SAME) + more).closer(step.zoom - lead.own)
    }

    /** From then on the clip is made by [by]. */
    private class Turn(val fromNs: Long, val by: RawDeveloper, val longer: Boolean)

    private val thread = HandlerThread("develop", Process.THREAD_PRIORITY_VIDEO).apply { start() }
    val handler = Handler(thread.looper)
    private val writer = encoder?.let { pictureWriter(it, size, layout, label, WRITTEN) }
    private val views = view?.let {
        ImageWriter.Builder(it.surface).setWidthAndHeight(if (it.turn % 2 == 0) it.size.width else it.size.height, if (it.turn % 2 == 0) it.size.height else it.size.width)
            .setHardwareBufferFormat(Layout.RGBA.format).setDataSpace(DataSpace.DATASPACE_SRGB)
            .setUsage(HardwareBuffer.USAGE_CPU_WRITE_RARELY or HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE).setMaxImages(VIEWS).build()
            .apply { setOnImageReleasedListener({ freeViews++ }, handler) }
    }
    private var freeViews = VIEWS
    /**
     * Waits for the graphics chip and passes on what is finished, in turn. [handler] doesn't wait, because the chip has to have the next picture before it is done
     * with this one: it stood idle for 3 of the 16.7 ms that there are at 60 fps, and on a warm phone pictures were lost for want of them.
     */
    private val passing = Executors.newSingleThreadExecutor()
    /** For the pictures of the clip that aren't with the encoder yet. [writer] throws when it is asked for more than it has, and at the end of a clip all that were held back come at once. */
    private val onWay = Semaphore(WRITTEN - 1)
    /** Neither the viewfinder nor the clip may wait for it. */
    private val comparing = Executors.newSingleThreadExecutor()
    private var compares = false
    private val light = lightScale(curve)

    @Volatile lateinit var lead: RawDeveloper
    var second: RawDeveloper? = null
        private set
    /** Called once when the second lens covers all of the picture. [lead] has to be changed then. */
    var onCovered: () -> Unit = {}
    private var told = false
    private val screen = Lean()
    /** Where the longer one's picture of the two lenses lies in the other one's when both show what the longer one does by itself. Null until they were compared. */
    private var found: Likeness? = null
    private val clip = Fit()
    private val moments = ArrayDeque<Moment>()
    private val turns = ArrayDeque<Turn>()
    /** When the zoom first wanted the second lens, and how often it was looked for in vain. */
    private var sinceNs = 0L
    private var misses = 0
    /** How many stops more light the second lens needs than the one in charge to look like it, in red, green and blue. */
    private var tone = FloatArray(3)
    /** The same for what the lens in charge still has too much, which goes away with [ZoomStep.away]. */
    private var tint = FloatArray(3)
    private var tinted = 0.0
    private var tintedNs = 0L
    @Volatile var offset = 0.0
        private set
    private val ambient = colours?.let { Ambient(it::seen) }
    /** The lens whose camera judges the light, if not the one in charge: a camera that has just started needs seconds to see its colour. */
    private var judge: RawDeveloper? = null
    /** How much of the picture that the lens in charge has by itself is shown, in each direction. */
    @Volatile var part = 1f
        private set

    /** Whether the second lens will be seen soon. */
    val expects get() = path?.run { leaves || changes } == true

    /** The same as [found], or else what it was the last time. */
    private fun about(other: RawDeveloper): Likeness? {
        val (wide, long) = if (other.own > lead.own) lead to other else other to lead
        return found ?: known(wide, long.zoomed!!.lens)
    }

    private fun known(wide: RawDeveloper, long: Lens) = wide.zoomed!!.run { known[lens, long] }

    /** Does [what] once all that these [developers] were given so far is finished. */
    fun pass(vararg developers: Long, what: () -> Unit) {
        val marks = developers.map { if (it == 0L) 0 else NativeDeveloper.mark(it) }
        passing.execute {
            developers.forEachIndexed { i, developer -> if (developer != 0L && !NativeDeveloper.reached(developer, marks[i])) Log.e(TAG, "the graphics chip refused a picture") }
            try {
                what()
            } catch (e: IllegalStateException) {
                Log.e(TAG, "A picture is lost", e) // the encoder is gone; its recorder reports that
            }
        }
    }

    /** Waits until everything was passed on: nothing of a developer may be needed any more when it is closed. */
    fun settle() {
        runCatching { passing.submit {}.get(1, TimeUnit.SECONDS) }
    }

    private fun run(what: () -> Unit) {
        val done = CountDownLatch(1)
        if (handler.post { try { what() } finally { done.countDown() } }) done.await(2, TimeUnit.SECONDS)
    }

    // region Which lens

    /** A second lens runs from now on. It needs [stops] more light for the same picture, as far as its aperture tells. */
    fun joins(developer: RawDeveloper, stops: Double) = run {
        second = developer
        tone = FloatArray(3) { stops.toFloat() }
        offset = stops
        found = null
        clip.more = null
        misses = 0
        sinceNs = 0
        told = false
    }

    /** After this nothing of [developer] is needed any more, or soon after, when nobody [waits]. */
    fun leaves(developer: RawDeveloper, waits: Boolean = true) = if (waits) run { leave(developer) } else handler.post { leave(developer) }.let {}

    private fun leave(developer: RawDeveloper) {
        if (developer === second) second = null
        if (developer === judge) judge = null
        // What it still has to give to the clip.
        if (turns.any { it.by === developer }) developer.drain()
        turns.removeAll { it.by === developer }
        developer.gone = true
    }

    /** The second lens is in charge now, and the first one the second. */
    fun changes() = run {
        val path = path!!
        val next = second ?: return@run
        val before = lead
        val longer = next.own > before.own
        if (turns.isNotEmpty()) turns.addLast(Turn((moments.lastOrNull()?.step?.timeNs ?: 0) + NS_PER_SECOND / fps / 2, next, longer))
        path.taken()
        screen.taken(if (longer) Likeness.SAME else about(next) ?: Likeness.SAME, before.own)
        val (wide, long) = if (longer) before to next else next to before
        found?.let { wide.zoomed!!.known[wide.zoomed.lens, long.zoomed!!.lens] = it }
        found = null
        // What is left of the difference after its exposure has made up for the brightness.
        tint = next.stops.copyOf()
        tinted = 1.0
        tone = FloatArray(3) { -tone[it] }
        offset = -offset
        lead = next
        second = before
        if (judge == null) judge = before
        Log.i(TAG, "next lens: tone ${tint.joinToString()}, light ${ambient?.light?.joinToString()}, looks missed $misses")
        misses = 0
        sinceNs = 0
        told = false
    }

    /** How many stops brighter [developer] has to make its next picture, taken with this [light]. */
    fun stops(developer: RawDeveloper, light: Double): FloatArray? = when {
        path == null -> null
        developer === second && !lead.light.isNaN() -> FloatArray(3) { (tone[it] + lead.light - light).toFloat().coerceIn(-2f, 2f) + tint[it] * tinted.toFloat() }
        developer === lead && tinted > 0 -> FloatArray(3) { tint[it] * tinted.toFloat() }
        else -> null
    }

    /** What a grey surface looks like to [by]'s sensor. Its own camera said [own] with a picture taken at [timeNs], where [judges] is whether that may change the light. */
    fun grey(by: RawDeveloper, lights: List<Calibration>, own: DoubleArray, timeNs: Long, judges: Boolean): DoubleArray {
        if (ambient == null || lights.isEmpty()) return own
        if (judges && by === (judge ?: lead)) ambient.follow(lightOf(lights, own), timeNs)
        return ambient.light?.let { (u, v) -> greyPoint(lights, u, v) } ?: own
    }

    /** What is shown for the picture that the lens in charge took at [timeNs]. */
    fun next(timeNs: Long): ZoomStep {
        val path = path!!
        val other = second
        val seconds = if (tintedNs == 0L) 0.0 else ((timeNs - tintedNs) / 1e9).coerceIn(0.0, 0.1)
        tinted = (tinted - seconds / 1.5).coerceAtLeast(0.0)
        tintedNs = timeNs
        if (!path.leaves && !path.changes) sinceNs = 0 else if (sinceNs == 0L && other != null && other.viewed(timeNs)) sinceNs = timeNs
        val from = path.zoom
        val step = path.step(timeNs, lead.own, other?.own?.takeIf { path.covers || ready(other, timeNs) })
        val beyond = other?.takeIf { it.own > lead.own }
        val next = lead.zoomed!!.longer
        screen.step(from, step.zoom, lead.own, beyond?.own ?: next?.own, beyond?.let(::about) ?: next?.let { known(lead, it.lens) }, seconds)
        part = 2.0.pow(lead.own - step.zoom).toFloat()
        moments.addLast(Moment(step, lead, other, other?.let(::about), screen.now, screen.longer))
        while (moments.size > 64) moments.removeFirst()
        if (step.share >= 1 && !told) {
            told = true
            onCovered()
        }
        return step
    }

    /** Whether nothing would be seen to jump, or waiting longer wouldn't help. */
    private fun ready(other: RawDeveloper, timeNs: Long): Boolean {
        if (!other.viewed(timeNs)) return false
        if (sinceNs != 0L && timeNs - sinceNs > PATIENCE_NS) return true
        return other.sharp && (found != null || misses >= LOOKS) && abs(other.stops[1]) < 0.2f
    }

    // endregion

    // region Viewfinder

    /** Whether a picture can be shown. Waiting while all buffers are with the screen would lose pictures of the clip. */
    val shows get() = freeViews > 0

    /** The newest picture of the lens in charge. */
    fun show(timeNs: Long, plain: Boolean) {
        val moment = moments.lastOrNull()
        val other = second?.takeIf { it.viewed(timeNs) }
        if (moment != null && other != null) look(moment.step, other)
        if (!shows) return
        val picture = views!!.dequeueInputImage()
        freeViews--
        val problem = picture.hardwareBuffer!!.use { into ->
            lead.showView(into, moment?.step?.zoom, moment?.like() ?: Likeness.SAME, 1f, plain)
                ?: moment?.step?.share?.takeIf { it > 0 && other != null }?.let { lead.finish(lead.viewer) ?: other!!.showView(into, moment.step.zoom, moment.other(), it, plain) }
        }
        if (problem != null) Log.e(TAG, problem)
        picture.timestamp = timeNs
        pass(lead.viewer, other?.viewer ?: 0) { views.send(picture) }
    }

    /** Compares the two lenses, if both have a picture of the same moment: while the second one only waits, that is seldom. */
    private fun look(step: ZoomStep, other: RawDeveloper) {
        val lead = lead
        if (compares || abs(lead.viewedNs - other.viewedNs) > NS_PER_SECOND * 3 / 4 / fps) return
        val path = path!!
        val longer = other.own > lead.own
        val both = max(lead.own, other.own)
        val at = max(step.zoom, both)
        val here = lead.peekView(at, if (longer) Likeness.SAME else screen.now.closer(at - screen.longer)) ?: return
        val there = other.peekView(at, Likeness.SAME) ?: return
        val lights = lead.viewLight - other.viewLight
        // What was made brighter already.
        val made = FloatArray(3) { other.viewStops[it] - lead.viewStops[it] }
        val near = found?.closer(at - both)
        compares = true
        comparing.execute {
            val seen = compare(if (longer) here else there, if (longer) there else here, light, near)
            handler.post {
                compares = false
                if (this.lead !== lead || second !== other) return@post
                if (seen == null) {
                    misses++
                    if (!path.changes) found = null
                    return@post
                }
                misses = 0
                found = found.towards(seen.like.closer(both - at), path.changes)
                // Not the small steps, which would go on for ever.
                val now = FloatArray(3) { ((if (longer) seen.stops[it] else -seen.stops[it]) + made[it] - lights).toFloat() }
                tone = FloatArray(3) { tone[it] + (now[it] - tone[it]) * if (path.changes) 0.3f else 0.7f }
                if (abs(tone[1] - offset) > 0.05) offset = tone[1].toDouble()
            }
        }
    }

    // endregion

    // region Clip

    fun begins() = run {
        turns.clear()
        if (path != null) turns.addLast(Turn(0, lead, false))
        clip.more = null
        clip.rest = Likeness.SAME
        lead.restart()
        second?.restart()
    }

    /** Gives everything to the encoder that arrived. */
    fun ends() = run {
        for (turn in turns.toList()) turn.by.drain()
        lead.drain()
        settle()
        second?.restart()
        turns.clear()
        NativeDeveloper.tidy()
    }

    /** Whether the clip needs what [developer] took at [timeNs]: also a little of the next lens, to go over to it. */
    fun needs(developer: RawDeveloper, timeNs: Long): Boolean {
        val turn = turns.lastOrNull() ?: return path == null
        return turn.by === developer || timeNs < turn.fromNs && turns.any { it.by === developer } || developer === second && path!!.changes
    }

    /** The oldest picture that [by] held back, [back] ones before its newest. */
    fun give(by: RawDeveloper, back: Int, taken: Taken, warp: FloatArray?) {
        val due = Due(back, taken, warp)
        by.due = due
        if (path == null) return write(by, due, null)
        val turn = turns.lastOrNull { it.fromNs <= taken.timeNs }
        if (turn?.by !== by) return
        // Whoever was in charge before finishes first, or the encoder would get its pictures in the wrong order.
        while (turns.first() !== turn) {
            turns.first().by.drain(turns[1].fromNs)
            turns.removeFirst()
            clip.taken(turns.first().longer)
        }
        write(by, due, moments.lastOrNull { it.step.timeNs <= taken.timeNs && it.lead === by })
    }

    private fun write(by: RawDeveloper, due: Due, moment: Moment?) {
        val other = moment?.second?.takeIf { !it.gone && (moment.step.share > 0 || moment.step.near > 0) }
        val next = other?.due?.takeIf { abs(it.taken.timeNs - due.taken.timeNs) < NS_PER_SECOND * 5 / 2 / fps }
        // If neither is steadied the clip shows just what the viewfinder does.
        if (moment != null && next != null && (by.steadies || other.steadies)) {
            val longer = moment.step.longer
            val both = max(by.own(due.taken), other.own(next.taken))
            val at = max(moment.step.zoom, both)
            val seen = moment.found ?: Likeness.SAME
            val here = by.peekClip(due, at, if (longer) Likeness.SAME else (moment.now + clip.rest * moment.step.away).closer(at - moment.longer))
            val there = other.peekClip(next, at, Likeness.SAME)
            if (here != null && there != null) compare(if (longer) here else there, if (longer) there else here, light, (seen + (clip.more ?: Likeness.SAME)).closer(at - both))?.let {
                clip.more = clip.more.towards(it.like.closer(both - at) - seen, shows = moment.step.near > 0.05f || moment.step.share > 0.25f)
            }
        }
        val timestamp = due.taken.timeNs - by.clockDifference
        if (writer == null) {
            packer!!(by.native, due.back, timestamp, due.warp)?.let { Log.e(TAG, it) }
            return
        }
        onWay.acquire()
        val picture = try {
            writer.dequeueInputImage()
        } catch (e: IllegalStateException) {
            onWay.release()
            throw e
        }
        // The encoder may still be reading what was in it.
        picture.fence.use { if (it.isValid && !it.await(Duration.ofMillis(100))) Log.w(TAG, "the encoder is slow to give a picture back") }
        val problem = (picture.hardwareBuffer ?: return onWay.release()).use { into ->
            val step = moment?.step
            by.showClip(due, into, step?.zoom, if (step == null) Likeness.SAME else moment.like(clip.like(step)), 1f)
                ?: if (step != null && step.share > 0 && next != null) by.finish(by.native) ?: other.showClip(next, into, step.zoom, moment.other(clip.more ?: Likeness.SAME), step.share) else null
        }
        if (problem != null) {
            Log.e(TAG, problem)
            onWay.release()
            return picture.close()
        }
        picture.timestamp = timestamp
        pass(by.native, other?.native ?: 0) {
            try {
                writer.send(picture)
            } finally {
                onWay.release()
            }
        }
    }

    // endregion

    override fun close() {
        thread.quitSafely()
        thread.join()
        comparing.shutdown()
        passing.shutdown()
        passing.awaitTermination(1, TimeUnit.SECONDS)
        writer?.close()
        views?.close()
    }
}

/** When a picture was taken, and how long the lens was then, in RAW pixels. */
internal class Taken(val timeNs: Long, val focal: Double)

/** A picture of the clip that is ready, [back] ones before the newest its developer has. */
internal class Due(var back: Int, val taken: Taken, val warp: FloatArray?)
