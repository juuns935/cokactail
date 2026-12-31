package cokacremote.host

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

private const val MOMENT = 50L // Long enough for a tap, and between two that Android takes for a double tap.
private const val STILL = 40L // After that long without a move Android forgets how fast a finger was.
private const val SETTLE = 200L
private const val LEAST_SCROLL = 0.01f
private const val MOST_STEPS = 256
private const val MOST_GRIPS = 8

/** A pixel of the screen. */
internal data class Spot(val x: Int, val y: Int)

/**
 * One piece of a finger's way over the screen, from where the last one ended. The [first] piece
 * puts the finger down, after a [wait]. It stays down unless the piece is the [last]. Android
 * cancels a finger that is still down when another comes.
 */
internal data class Stroke(val way: List<Spot>, val ms: Long, val wait: Long, val first: Boolean, val last: Boolean)

internal interface Finger {
    /** Says later whether all of it was played: someone who touches the screen ends it. */
    fun play(stroke: Stroke, done: (Boolean) -> Unit)

    /** Takes the finger away in a way that presses nothing. */
    fun cancel()
}

/**
 * Makes touches from the mouse and the wheel of a viewer. Android wants to know beforehand how long
 * each piece of a touch takes. So what arrives while one is played makes up the next, which is
 * played for about as long as it took the viewer. Without Android, for the tests.
 *
 * [slop] is how far a finger moves before Android sees more than a tap, [margin] how near to an
 * edge a finger would pull in the notifications or go back.
 */
internal class GestureMapper(
    private val finger: Finger,
    private var size: Size,
    private val slop: Int,
    private val margin: Int,
    private val clock: () -> Long,
) {
    private enum class Kind { DOWN, MOVE, UP, REST, GONE }
    private class Step(val kind: Kind, val at: Spot)

    private val steps = ArrayDeque<Step>()
    private var pressed = false

    /** Where the finger of the wheel will be after all [steps]. */
    private var wheel: Pair<Float, Float>? = null

    // What Android plays.
    private var at: Spot? = null
    private var playing = false
    private var turn = 0
    private var downAt = 0L
    private var upAt = 0L
    private var movedAt: Long? = null
    private var sideways = false
    private var playedTo = 0L

    /** Whether all that was asked has been done, with time for the app to act on it. A finger may still rest. */
    val isDone get() = !playing && steps.isEmpty() && clock() - upAt >= SETTLE

    val isDown get() = at != null || playing || steps.isNotEmpty()

    fun press(at: Spot) {
        if (pressed) return
        if (steps.size >= MOST_STEPS) return
        wheel = null
        pressed = true
        add(Kind.DOWN, at)
    }

    fun move(to: Spot) {
        if (!pressed) return
        if (steps.size >= MOST_STEPS && steps.last().kind == Kind.MOVE) steps.removeLast()
        add(Kind.MOVE, to)
    }

    fun release(at: Spot) {
        if (!pressed) return
        pressed = false
        add(Kind.UP, at)
    }

    /** Moves what is at this place by so many pixels, as a finger would. It stays until [rest]. */
    fun scroll(at: Spot, dx: Float, dy: Float) {
        if (pressed || steps.size >= MOST_STEPS || hypot(dx, dy) < LEAST_SCROLL) return
        var x = -dx
        var y = -dy
        repeat(MOST_GRIPS) {
            val from = wheel ?: run {
                val start = Spot(at.x.coerceIn(inside(size.width)), at.y.coerceIn(inside(size.height)))
                add(Kind.DOWN, start)
                val more = 1 + slop / hypot(x, y)
                x *= more
                y *= more
                Pair(start.x.toFloat(), start.y.toFloat())
            }
            val part = minOf(1f, share(from.first, x, size.width - 1), share(from.second, y, size.height - 1))
            val to = Pair(from.first + x * part, from.second + y * part)
            val spot = Spot(to.first.roundToInt().coerceIn(0, size.width - 1), to.second.roundToInt().coerceIn(0, size.height - 1))
            add(Kind.MOVE, spot)
            wheel = to
            if (part == 1f) return
            rest() // At the edge. Another finger goes on.
            x *= 1 - part
            y *= 1 - part
        }
    }

    /**
     * The wheel has stopped. Its finger is taken away rather than lifted, or it would press the button
     * that it is on and throw the page. It rests first: an app may never see the last moves otherwise.
     */
    fun rest() {
        val (x, y) = wheel ?: return
        wheel = null
        val spot = Spot(x.roundToInt(), y.roundToInt())
        add(Kind.REST, spot)
        add(Kind.GONE, spot)
    }

    /** Ends everything at once. */
    fun letGo() {
        steps.clear()
        pressed = false
        wheel = null
        takeAway()
    }

    private fun takeAway() {
        turn++ // What Android still says about the last stroke is of no interest.
        if (at == null && !playing) return
        playing = false
        at = null
        upAt = clock()
        finger.cancel()
    }

    fun resize(to: Size) {
        if (to == size) return
        size = to
        letGo()
    }

    private fun inside(length: Int) = minOf(margin, length / 2)..maxOf(length - 1 - margin, length / 2)

    /** How much of the way there is room for. */
    private fun share(from: Float, by: Float, most: Int) = if (by > 0) (most - from) / by else if (by < 0) from / -by else 1f

    private fun add(kind: Kind, at: Spot) {
        steps += Step(kind, at)
        next()
    }

    private fun next() {
        if (playing) return
        val step = steps.removeFirstOrNull() ?: return
        val now = clock()
        when (step.kind) {
            Kind.DOWN -> {
                val wait = maxOf(0, upAt + MOMENT - now)
                downAt = now + wait
                playedTo = downAt
                movedAt = null
                play(Stroke(listOf(step.at), 1, wait, first = true, last = false))
            }
            // A pixel aside, as Android takes a piece that stands still for one that failed.
            Kind.REST -> play(Stroke(listOf(at!!, beside(at!!)), 2 * MOMENT, 0, first = false, last = false))
            Kind.GONE -> {
                takeAway()
                next()
            }
            else -> {
                val way = mutableListOf(at!!)
                var last = step
                if (last.at != way.last()) way += last.at
                var count = 1
                while (last.kind == Kind.MOVE && steps.firstOrNull()?.kind in setOf(Kind.MOVE, Kind.UP)) {
                    last = steps.removeFirst()
                    if (last.at != way.last()) way += last.at
                    count++
                }
                // How long it took the viewer, no more than a page that sends 60 moves each second.
                // Many at once were held up on their way: they are played twice as fast to catch up.
                playedTo = maxOf(playedTo, now - 300)
                val took = (now - playedTo).coerceIn(0, count * 16L)
                playedTo += took
                val lifts = last.kind == Kind.UP
                if (way.size > 1) play(Stroke(way, (took / 2).coerceIn(33, 150), 0, first = false, last = lifts))
                else if (lifts) {
                    if (now - (movedAt ?: now) > STILL) way += beside(way.last())
                    play(Stroke(way, maxOf(1, downAt + MOMENT - now), 0, first = false, last = true))
                } else next()
            }
        }
    }

    /**
     * Next to a finger that rests. What a finger moved flies on when it is lifted, unless Android has
     * seen it move again after [STILL]. Hence a pixel across the way, where it changes nothing.
     */
    private fun beside(at: Spot) = if (sideways) at.copy(y = if (at.y > 0) at.y - 1 else 1) else at.copy(x = if (at.x > 0) at.x - 1 else 1)

    private fun play(stroke: Stroke) {
        playing = true
        val mine = turn
        finger.play(stroke) { whole ->
            if (mine != turn) return@play
            playing = false
            at = if (whole && !stroke.last) stroke.way.last() else null
            if (at == null) upAt = clock()
            if (stroke.way.size > 1) {
                movedAt = clock()
                sideways = abs(stroke.way.last().x - stroke.way.first().x) > abs(stroke.way.last().y - stroke.way.first().y)
            }
            if (!whole) {
                finger.cancel() // Mostly it is gone already. Android does not say.
                while (steps.isNotEmpty() && steps.first().kind != Kind.DOWN) steps.removeFirst()
                if (steps.isEmpty()) {
                    pressed = false
                    wheel = null
                }
            }
            next()
        }
    }
}
