package com.ultracam.camera

import android.hardware.camera2.CameraMetadata
import com.ultracam.Face
import com.ultracam.Follow
import com.ultracam.Sharpness
import com.ultracam.Target
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

/** [eyes] is empty when the camera only finds the face, [id] negative when it doesn't tell faces apart. */
internal data class FoundFace(val area: Area, val eyes: List<Point>, val id: Int)

/** A head is about so many times as large as its face. */
private const val HEAD_SIZE = 1.4f

/** Someone in the picture. From behind there is no [face], and as long as nobody looks for heads its place is guessed from the face. */
internal class Person(val face: Area?, val eyes: List<Point>, head: Area?, val id: Int) {
    val head = head ?: face!!.scaled(HEAD_SIZE)
    val middle = this.head.middle

    /** The longer side, because a face gets narrower when it turns away. */
    val size = max(this.head.width, this.head.height)
}

/** The [faces] that the camera found, with the [heads] around them, and heads whose face it can't see. */
internal fun people(faces: List<FoundFace>, heads: List<FoundHead>): List<Person> {
    val left = heads.toMutableList()
    return faces.map { face ->
        val head = left.filter { face.area.middle in it.area }.minByOrNull { it.area.middle.distance(face.area.middle) }?.also(left::remove)
        // The network knows better how large a face is and where the eyes are, but only from close up it looks as often as the camera.
        val seen = head?.face?.middle?.let { if (head.close) head else head.moved(Point(face.area.middle.x - it.x, face.area.middle.y - it.y)) }
        Person(seen?.face ?: face.area, seen?.eyes?.ifEmpty { null } ?: face.eyes, head?.area, face.id)
    } + left.map { Person(it.face, it.eyes, it.area, -1) }
}

/** After a touch the camera goes on reporting the old sharpness for a few frames. */
private const val STARTS_WITHIN_MS = 400L

/** Freeze focus and exposure then, even if the camera still isn't satisfied. */
private const val LOCK_AFTER_MS = 2_000L

/** Someone who turns away for a moment isn't lost, and whoever was touched is waited for longer. */
private const val LOST_AFTER_MS = 1_000L
private const val TOUCHED_LOST_AFTER_MS = 3_000L

/** Somebody hidden for longer than this isn't expected to have gone on walking. */
private const val WALKS_ON_MS = 500L

/** Heads are looked for less often than the camera tells of faces, and a hot phone takes its time. */
private const val HEADS_LAST_MS = 600L

/** So long whoever was seen from close up stays as they were seen there, because in the whole picture they are a little larger or smaller. */
private const val CLOSE_LASTS_MS = 250L

/** Eyes that blink aren't gone. */
private const val EYE_LASTS_MS = 500L

/** The camera's places shake by up to a percent of the picture, which is much for an eye. So long focus takes to go along with someone. */
private const val STEADY_MS = 160f

/** Decides what focus and light are measured on: the touched spot or person, or else the nearest person. */
internal class Focus {
    private class Touch(var at: Point, val onFace: Boolean, val lock: Boolean, val sinceMs: Long) {
        var searched = false
        var sharpness = Sharpness.SEARCHING
        var locked = false
    }

    /** The way to an eye from the middle of its face, in widths and heights of the face. */
    private class Eye(val way: Point, val touched: Boolean, val seenMs: Long)

    var follow = Follow.EYES

    /** Where focus stays while nothing is touched, whatever is there, instead of going to people. */
    var area: Point? = null
    private var areaSharpness = Sharpness.SEARCHING

    /** In a narrower area nothing may have contrast. */
    var least = 0f
    private var touch: Touch? = null
    /** With their [speed], in pixels a millisecond, or null when they were found only once so far, which may be a mistake. */
    private class Head(val found: FoundHead, val speed: Point?, val takenMs: Long)

    private var heads = emptyList<Head>()

    /** When there was a face last. */
    private var facesMs = -LOST_AFTER_MS - 1
    private var people = emptyList<Person>()
    private var followed: Person? = null

    /** Whether the followed one has shown a face. */
    private var faced = false
    private var eye: Eye? = null
    private var aim = Point(0f, 0f)
    private var seenMs = 0L

    /** Of the followed person, in pixels a millisecond. */
    private var speed = Point(0f, 0f)

    /** Changes with every touch, to tell the camera's answers to it from earlier ones. */
    var number = 0
        private set
    val touched get() = touch != null
    val locked get() = touch?.locked == true
    fun touchedSince(ms: Long) = touch.let { it != null && it.sinceMs >= ms }

    /** Null goes back to automatic. Whoever is within [reach] is touched too, because a finger can't hit a small face. */
    fun touch(at: Point?, lock: Boolean, nowMs: Long, reach: Float = 0f) {
        number++
        val person = at?.let { people.filter { at in it.head || it.middle.distance(at) < reach }.minByOrNull { it.middle.distance(at) } }
        begin(person, nowMs)
        val face = person?.face
        if (face != null) {
            val near = person.eyes.minByOrNull { it.distance(at) }?.takeIf { it.distance(at) < min(face.width, face.height) * 0.2f }
            eye = near?.let { Eye(way(face, it), true, nowMs) }
            look(person, nowMs)
        }
        if (person != null) aim = sharp(person).middle
        touch = at?.let { Touch(if (person != null) aim else it, person != null, lock, nowMs) }
    }

    private fun begin(person: Person?, nowMs: Long) {
        followed = person
        faced = person?.face != null
        eye = null
        speed = Point(0f, 0f)
        seenMs = nowMs
    }

    /** The camera started anew and has forgotten what it was focused on. */
    fun restart(nowMs: Long) {
        number++
        people = emptyList()
        heads = emptyList()
        // Its faces get other numbers now, so a touched one can't be recognised.
        touch = touch?.takeIf { !it.onFace || it.lock }?.let { Touch(it.at, false, it.lock, nowMs) }
        followed = null
    }

    /** Whom [HeadFinder] should look at from close up. */
    val followedHead get() = followed?.head

    /**
     * What [HeadFinder] found, also of those that show no face, in a picture of [takenMs], which is a while ago. It counts from the camera's
     * next one on. After a look at [close] alone the others are still there.
     */
    fun onHeads(found: List<FoundHead>, takenMs: Long, close: Area? = null) {
        fun Head.ms() = (takenMs - this.takenMs).coerceAtLeast(1)
        fun Head.wasClose() = this.found.close && ms() < CLOSE_LASTS_MS
        val left = heads.filter { it.ms() < HEADS_LAST_MS }.toMutableList()
        heads = found.map { head ->
            val at = head.area.middle
            val last = left.minByOrNull { it.found.area.middle.distance(at) }?.takeIf { it.found.area.middle.distance(at) < head.area.width }?.also(left::remove)
            if (last == null) return@map Head(head, null, takenMs)
            if (close == null && last.wasClose()) return@map last
            val ms = last.ms().toFloat()
            val now = last.found.area.middle.let { Point((at.x - it.x) / ms, (at.y - it.y) / ms) }
            // Partly the speed before, because the places shake, the more the shorter the time between them.
            val share = ms / (ms + 100)
            Head(head, last.speed?.let { Point(it.x + (now.x - it.x) * share, it.y + (now.y - it.y) * share) } ?: now, takenMs)
        } + left.filter { if (close == null) it.wasClose() else it.found.area.middle !in close }
    }

    /** Where the heads are by now. */
    private fun headsNow(nowMs: Long) = heads.filter { nowMs - it.takenMs < HEADS_LAST_MS }
        .mapNotNull { head -> head.speed?.let { head.found.moved(Point(it.x * (nowMs - head.takenMs), it.y * (nowMs - head.takenMs))) } }

    fun onFaces(found: List<FoundFace>, nowMs: Long) {
        val before = people
        val last = followed
        val heads = if (area == null) headsNow(nowMs) else emptyList()
        if (found.isNotEmpty() || heads.any { it.face != null }) facesMs = nowMs
        // Something else is taken for a head more often than for a face, so where there are or were faces a head alone is only whoever has turned away.
        val faces = nowMs - facesMs <= LOST_AFTER_MS || last != null && faced
        people = people(found, heads).filter { it.face != null || follow == Follow.HEAD || !faces || last != null && it.middle.distance(last.middle) < last.size }
        val touch = touch
        if (touch?.locked == true) return
        val same = last?.let { again(it, before, nowMs) }
        val nearest = people.maxByOrNull { it.size }
        val ms = (nowMs - seenMs).coerceAtLeast(1)
        when {
            touch != null && !touch.onFace -> followed = null
            // The nearest one, but two people at about the same distance mustn't pull the focus back and forth.
            same != null && (touch != null || nearest!!.size < same.size * 1.25f) -> {
                speed = Point((speed.x + (same.middle.x - last.middle.x) / ms) / 2, (speed.y + (same.middle.y - last.middle.y) / ms) / 2)
                followed = same
                faced = faced || same.face != null
                seenMs = nowMs
            }
            same == null && last != null && nowMs - seenMs < (if (touch != null) TOUCHED_LOST_AFTER_MS else LOST_AFTER_MS) -> return
            touch != null -> {
                this.touch = null
                followed = null
            }
            else -> begin(nearest, nowMs)
        }
        followed?.let {
            look(it, nowMs)
            val sharp = sharp(it)
            val way = Point(sharp.middle.x - aim.x, sharp.middle.y - aim.y)
            val far = aim.distance(sharp.middle) / sharp.width
            // Who is new or suddenly far away is caught up with at once, and nobody runs out of the area.
            val share = if (it !== same || far > 1) 1f else max(1 - exp(-ms / STEADY_MS), 1 - 0.25f / far)
            aim = Point(aim.x + way.x * share, aim.y + way.y * share)
            touch?.at = aim
        }
    }

    /**
     * [last] in the new picture: by the camera's number, or else who is where they should be by now and about as large. Not somebody who was
     * [before] next to them, or focus would go along with whoever walks past in front.
     */
    private fun again(last: Person, before: List<Person>, nowMs: Long): Person? {
        people.find { it.id >= 0 && it.id == last.id }?.let { return it }
        val ms = min(nowMs - seenMs, WALKS_ON_MS)
        val expected = Point(last.middle.x + speed.x * ms, last.middle.y + speed.y * ms)
        val hidden = last !in before
        val left = people.toMutableList()
        for (other in before) if (other !== last) {
            val now = left.find { it.id >= 0 && it.id == other.id }
                ?: left.minByOrNull { it.middle.distance(other.middle) }?.takeIf { it.middle.distance(other.middle) < if (hidden) other.size else it.middle.distance(expected) }
            left.remove(now)
        }
        return left.filter { it.middle.distance(expected) < last.size && it.size / last.size in 0.6f..1.7f }.minByOrNull { it.middle.distance(expected) }
    }

    private fun way(face: Area, eye: Point) = face.middle.let { Point((eye.x - it.x) / face.width, (eye.y - it.y) / face.height) }

    /**
     * Chooses the nearer eye of [person]. When a head turns, that is the one closer to the middle of the face. From the front both are the
     * same, so it has to be clearly nearer to take over from the other, and never from one that was touched.
     */
    private fun look(person: Person, nowMs: Long) {
        val face = person.face ?: return
        val ways = person.eyes.map { way(face, it) }
        val last = eye
        val same = last?.let { ways.minByOrNull { way -> way.distance(it.way) } }?.takeIf { it.distance(last.way) < 0.25f }
        val blinks = last != null && nowMs - last.seenMs < EYE_LASTS_MS // or the other eye alone would take over at once
        val between = if (ways.size < 2) Point(0f, 0f) else Point(ways[1].x - ways[0].x, ways[1].y - ways[0].y)
        fun aside(way: Point) = abs(way.x * between.x + way.y * between.y) / between.distance(Point(0f, 0f)).coerceAtLeast(0.01f)
        val nearer = ways.minByOrNull(::aside)
        eye = when {
            nearer == null || same == null && blinks -> last.takeIf { blinks }
            same == null || !last.touched && aside(nearer) < aside(same) - 0.15f -> Eye(nearer, false, nowMs)
            else -> Eye(same, last.touched, nowMs)
        }
    }

    /** The eye that has to be sharp. Around that of someone far away there would be more background than face. */
    private fun eye(face: Area) = eye?.way?.takeIf { follow == Follow.EYES && least <= min(face.width, face.height) * 0.6f }
        ?.let { Point(face.middle.x + it.x * face.width, face.middle.y + it.y * face.height) }

    /** What of [person] has to be sharp: only the coarser while the finer can't be seen. Focus is on [aim], which goes along with its middle. */
    private fun sharp(person: Person): Area {
        val face = person.face
        if (face == null || follow == Follow.HEAD) return square(person.head.middle, min(person.head.width, person.head.height) * 0.6f)
        return eye(face)?.let { square(it, min(face.width, face.height) * 0.3f) } ?: square(face.middle, min(face.width, face.height) * 0.6f)
    }

    private fun square(middle: Point, width: Float) = (max(width, least) / 2).let { Area(middle.x - it, middle.y - it, middle.x + it, middle.y + it) }

    /**
     * [afState] is null when focus is set by hand, [number] is that of the request the camera answers.
     * True when focus and exposure have to be frozen now.
     */
    fun onState(number: Int, afState: Int?, lightSettled: Boolean, nowMs: Long): Boolean {
        val now = when (afState) {
            CameraMetadata.CONTROL_AF_STATE_PASSIVE_FOCUSED, CameraMetadata.CONTROL_AF_STATE_FOCUSED_LOCKED -> Sharpness.SHARP
            CameraMetadata.CONTROL_AF_STATE_PASSIVE_UNFOCUSED, CameraMetadata.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED -> Sharpness.BLURRED
            else -> Sharpness.SEARCHING
        }
        areaSharpness = now
        val touch = touch ?: return false
        if (number != this.number) return false
        val waited = nowMs - touch.sinceMs
        if (!touch.locked && afState != null) {
            if (now == Sharpness.SEARCHING) touch.searched = true
            if (touch.searched || waited > STARTS_WITHIN_MS) touch.sharpness = now
        }
        val focused = afState == null || touch.sharpness == Sharpness.SHARP
        if (!touch.lock || touch.locked || !(focused && lightSettled && waited > STARTS_WITHIN_MS) && waited < LOCK_AFTER_MS) return false
        touch.locked = true
        return true
    }

    /** Null leaves the choice to the camera. */
    fun focusArea(view: Viewfinder): Area? = followed?.let { person -> view.around(aim, 0.05f).run { scaled(sharp(person).width / width) } } ?: (touch?.at ?: area)?.let { view.around(it, 0.07f) }

    /** What was touched, the only thing that has to be exposed well. */
    fun lightArea(view: Viewfinder): Area? = touch?.let { touch -> followed?.run { face ?: head }?.scaled(0.8f) ?: view.around(touch.at, 0.1f) }

    /** Where a face's skin is. */
    val face get() = followed?.face?.scaled(0.8f)

    fun faces(view: Viewfinder): List<Face> = people.map { person ->
        // As large from behind as from the front, so that the box stays the same when someone turns around.
        val area = if (follow == Follow.HEAD) person.head else person.face ?: person.head.scaled(1 / HEAD_SIZE)
        val (topLeft, bottomRight) = view.toScreen(area)
        val eye = if (person === followed) person.face?.let(::eye) else null
        Face(topLeft, bottomRight, view.toScreen(if (person === followed) aim else area.middle), person === followed, eye?.let(view::toScreen))
    }

    fun target(view: Viewfinder, byHand: Boolean): Target? =
        touch?.let { Target(view.toScreen(it.at), it.sharpness.takeUnless { byHand }, it.locked) } ?: area?.let { Target(view.toScreen(it), areaSharpness, locked = false, stays = true) }
}

/** Whether focus has to be sent there again: not for every pixel a face moves. */
internal fun movedFrom(old: Area?, new: Area?) =
    if (old == null || new == null) old != new
    else old.middle.distance(new.middle) > max(old.width, new.width) / 4 || new.width / old.width !in 0.7f..1.4f
