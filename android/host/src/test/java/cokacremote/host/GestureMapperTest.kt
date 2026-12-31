package cokacremote.host

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GestureMapperTest {
    private var now = 1000L

    /** Plays what it is told as Android does: one stroke at a time, which goes on where the last one ended. */
    private inner class Screen : Finger {
        val strokes = mutableListOf<Stroke>()
        var done: ((Boolean) -> Unit)? = null
        var at: Spot? = null
        var cancelled = 0
        var thrownAway = 0 // Android cancels a finger that is down when another one comes.

        override fun play(stroke: Stroke, done: (Boolean) -> Unit) {
            assertEquals("one at a time", null, this.done)
            if (stroke.first) at?.let { thrownAway++ } else assertEquals("begins where the finger is", at, stroke.way.first())
            assertTrue("$stroke", stroke.ms in 1..200 && stroke.wait in 0..200 && stroke.way.isNotEmpty())
            // Android has nothing to do for a piece that stands still. It says that it failed, and leaves the finger down.
            if (!stroke.first && !stroke.last) assertTrue("moves: $stroke", stroke.way.first() != stroke.way.last())
            strokes += stroke
            this.done = done
        }

        override fun cancel() {
            cancelled++
            done = null
            at = null
        }

        /** The stroke has been played. */
        fun finish(whole: Boolean = true) {
            val stroke = strokes.last()
            now += stroke.wait + stroke.ms
            at = if (whole && !stroke.last) stroke.way.last() else null
            done.also { done = null }!!(whole)
        }

        fun finishAll() { while (done != null) finish() }
    }

    private val screen = Screen()
    private val hand = GestureMapper(screen, Size(1000, 600), slop = 8, margin = 48) { now }
    private fun spot(x: Int, y: Int) = Spot(x, y)

    // A press

    @Test fun `a finger comes down at once and is lifted when the button is`() {
        hand.press(spot(10, 20))
        assertEquals(listOf(Stroke(listOf(spot(10, 20)), 1, 0, first = true, last = false)), screen.strokes)
        screen.finish()
        now += 600
        assertEquals("a long press is a finger that stays, nothing more", 1, screen.strokes.size)
        hand.release(spot(10, 20))
        assertEquals(Stroke(listOf(spot(10, 20)), 1, 0, first = false, last = true), screen.strokes.last())
        screen.finish()
        assertEquals(null, screen.done)
    }

    @Test fun `a press that arrives in one go still lasts a moment`() {
        hand.press(spot(1, 1))
        hand.release(spot(1, 1))
        screen.finishAll()
        assertEquals(2, screen.strokes.size)
        assertTrue("${screen.strokes}", screen.strokes.sumOf { it.ms } >= 50)
    }

    @Test fun `two presses that arrive in one go are a double tap for Android`() {
        repeat(2) { hand.press(spot(1, 1)); hand.release(spot(1, 1)) }
        screen.finishAll()
        assertEquals(listOf(true, false, true, false), screen.strokes.map { it.first })
        // Android takes nothing below 40 ms and nothing above 300 ms for one.
        assertTrue("${screen.strokes}", screen.strokes[2].wait in 40..100)
    }

    // A drag

    @Test fun `moves are played together, in order, while the last ones are still under way`() {
        hand.press(spot(0, 0))
        screen.finish()
        hand.move(spot(5, 0))
        hand.move(spot(6, 0))
        hand.move(spot(6, 0))
        hand.move(spot(9, 3))
        assertEquals(listOf(spot(0, 0), spot(5, 0)), screen.strokes.last().way)
        screen.finish()
        assertEquals(listOf(spot(5, 0), spot(6, 0), spot(9, 3)), screen.strokes.last().way)
        screen.finish()
        assertEquals("nothing is played while the pointer rests", null, screen.done)
        hand.release(spot(9, 3))
        assertTrue(screen.strokes.last().last)
    }

    @Test fun `the finger is lifted on its way, so that a flick stays one`() {
        hand.press(spot(0, 0))
        hand.move(spot(50, 0))
        hand.move(spot(100, 0))
        hand.release(spot(120, 0))
        screen.finishAll()
        assertEquals(Stroke(listOf(spot(0, 0), spot(50, 0), spot(100, 0), spot(120, 0)), 33, 0, first = false, last = true), screen.strokes.last())
        assertEquals(2, screen.strokes.size)
    }

    @Test fun `a finger that rested before it was lifted throws nothing`() {
        for ((pause, way) in listOf(5L to listOf(spot(100, 0)), 200L to listOf(spot(100, 0), spot(100, 1)))) {
            hand.press(spot(0, 0))
            hand.move(spot(100, 0))
            screen.finish()
            screen.finish()
            now += pause
            hand.release(spot(100, 0))
            assertEquals("after $pause ms", way, screen.strokes.last().way)
            screen.finishAll()
        }
    }

    @Test fun `a drag that a slow network held up catches up, but not in one jump`() {
        hand.press(spot(0, 0))
        screen.finish()
        hand.move(spot(1, 0))
        screen.finish()
        now += 600
        hand.move(spot(2, 0)) // The first of many that arrive together.
        for (x in 3..60) hand.move(spot(x * 4, 0))
        screen.finish()
        assertEquals(150, screen.strokes.last().ms)
        assertEquals(spot(240, 0), screen.strokes.last().way.last())
        assertEquals("an even drag is played as it comes", 33, screen.strokes[1].ms)
    }

    @Test fun `moves without a press do nothing`() {
        hand.move(spot(1, 1))
        hand.release(spot(1, 1))
        assertEquals(emptyList<Stroke>(), screen.strokes)
    }

    // When it goes wrong

    @Test fun `a touch that Android ended is over until the next press`() {
        hand.press(spot(0, 0))
        screen.finish()
        hand.move(spot(5, 5))
        screen.finish(whole = false) // Someone touched the device itself.
        hand.move(spot(6, 6))
        hand.release(spot(6, 6))
        assertEquals(2, screen.strokes.size)
        assertEquals("to be sure that it is gone", 1, screen.cancelled)
        hand.press(spot(7, 7))
        assertEquals(Stroke(listOf(spot(7, 7)), 1, 0, first = true, last = false), screen.strokes.last().copy(wait = 0))
    }

    @Test fun `a press that waits is played even if Android ended the one before`() {
        hand.press(spot(0, 0))
        hand.release(spot(0, 0))
        hand.press(spot(9, 9))
        hand.release(spot(9, 9))
        screen.finish(whole = false)
        screen.finishAll()
        assertEquals(listOf(spot(0, 0), spot(9, 9), spot(9, 9)), screen.strokes.map { it.way.last() })
        assertTrue(screen.strokes.last().last)
    }

    @Test fun `letting go cancels a finger that is down, and what was still to come`() {
        hand.press(spot(0, 0))
        val late = screen.done!!
        hand.move(spot(5, 5))
        assertTrue(hand.isDown)
        hand.letGo()
        assertEquals(1, screen.cancelled)
        late(false) // Android tells of the stroke that was cancelled, too late to matter.
        hand.move(spot(6, 6))
        assertEquals(1, screen.strokes.size)
        assertTrue(!hand.isDown)
        hand.letGo()
        assertEquals("nothing left to cancel", 1, screen.cancelled)
        hand.press(spot(1, 1))
        assertTrue(screen.strokes.last().first)
        screen.finish()
        hand.letGo()
        assertEquals("a finger that rests", 2, screen.cancelled)
    }

    @Test fun `a flood does not pile up`() {
        hand.press(spot(0, 0))
        repeat(100_000) { hand.move(spot(it % 900, it % 500)) }
        hand.move(spot(3, 3))
        hand.release(spot(3, 3))
        repeat(100_000) { hand.press(spot(1, 1)); hand.release(spot(1, 1)); hand.scroll(spot(500, 300), 0f, 5000f) }
        screen.finishAll()
        assertTrue("${screen.strokes.size}", screen.strokes.size < 1000)
        assertTrue(screen.strokes.all { it.way.size < 1000 })
        assertEquals("the first press ends where it was let go", spot(3, 3), screen.strokes.first { it.last }.way.last())
        hand.rest()
        screen.finishAll()
        assertTrue("no finger stays down", !hand.isDown && screen.at == null)
    }

    // The wheel

    @Test fun `the wheel is a finger that moves the page as far as was asked`() {
        hand.scroll(spot(500, 300), 0f, 100f)
        screen.finishAll()
        assertEquals("up, for a page that goes down, and past what Android takes for a tap", spot(500, 300 - 108), screen.at)
        hand.scroll(spot(500, 300), 0f, 0.6f)
        hand.scroll(spot(500, 300), 0f, 0.6f)
        hand.scroll(spot(500, 300), 0f, -31.2f)
        screen.finishAll()
        assertEquals("the same finger, and no pixel is lost", spot(500, 300 - 108 + 30), screen.at)
        assertEquals(1, screen.strokes.count { it.first })
        assertTrue(hand.isDown)

        hand.rest()
        val end = screen.strokes.last()
        assertTrue("time for the app to see where it went: $end", end.way == listOf(spot(500, 222), spot(499, 222)) && end.ms > 80)
        screen.finishAll()
        assertEquals("a finger that is lifted would press what it is on, and throw the page", listOf(0, 1), listOf(screen.strokes.count { it.last }, screen.cancelled))
        assertTrue(!hand.isDown)
        hand.rest()
        assertEquals(null, screen.done)
    }

    @Test fun `sideways works as well`() {
        hand.scroll(spot(500, 300), -30f, 40f)
        screen.finishAll()
        val way = screen.at!!
        assertTrue("$way", way.x in 534..535 && way.y in 253..254) // 58 pixels along the same line.
    }

    @Test fun `a wheel that hardly turns is none`() {
        for (little in listOf(Float.MIN_VALUE, -1e-40f, 1e-20f, 0f)) {
            hand.scroll(spot(500, 300), little, 0f)
            hand.scroll(spot(500, 300), little, little)
        }
        assertEquals(emptyList<Stroke>(), screen.strokes)
    }

    @Test fun `it says when all that was asked is done`() {
        assertTrue(hand.isDone)
        hand.press(spot(1, 1))
        assertTrue(!hand.isDone)
        screen.finish()
        now += 1000
        assertTrue("a finger that only rests holds nothing up", hand.isDone)
        hand.release(spot(1, 1))
        screen.finish()
        assertTrue("the app still has to make of it what it will", !hand.isDone)
        now += 250
        assertTrue(hand.isDone)
    }

    @Test fun `at the edge the finger is put down again`() {
        hand.scroll(spot(500, 300), 0f, 700f)
        screen.finishAll()
        assertTrue(screen.strokes.all { stroke -> stroke.way.all { it.x in 0..999 && it.y in 0..599 } })
        assertEquals(3, screen.strokes.count { it.first })
        for ((before, next) in screen.strokes.zipWithNext()) if (next.first) assertTrue("$before", before.way.first().y == before.way.last().y && before.ms > 80)
        assertEquals(listOf(0, 2), listOf(screen.strokes.count { it.last }, screen.cancelled))
        // What each finger moved the page: all of its way but the slop.
        val moved = screen.strokes.sumOf { if (it.first) -8 else it.way.first().y - it.way.last().y }
        assertEquals(700, moved)
        hand.rest()
        screen.finishAll()
        assertTrue(!hand.isDown)
    }

    @Test fun `the wheel does not pull in what lives beyond the edges`() {
        for (corner in listOf(spot(0, 0), spot(999, 599))) {
            hand.scroll(corner, 0f, 5f)
            screen.finishAll()
            val start = screen.strokes.last { it.first }.way.first()
            assertTrue("$start", start.x in 48..951 && start.y in 48..551)
            hand.rest()
            screen.finishAll()
        }
    }

    @Test fun `a press and the wheel do not mix`() {
        hand.scroll(spot(500, 300), 0f, 50f)
        hand.press(spot(20, 20))
        hand.release(spot(20, 20))
        screen.finishAll()
        assertEquals("the wheel's finger has to go", listOf(1, 1), listOf(screen.thrownAway + screen.cancelled, screen.strokes.count { it.last }))
        assertEquals(spot(20, 20), screen.strokes.last().way.last())

        hand.press(spot(30, 30))
        hand.scroll(spot(500, 300), 0f, 50f)
        hand.rest()
        hand.release(spot(30, 30))
        screen.finishAll()
        assertEquals(spot(30, 30), screen.strokes.last().way.last())
        assertEquals(2, screen.strokes.count { it.last })
    }

    @Test fun `another size of the screen counts from then on`() {
        hand.press(spot(900, 500))
        screen.finish()
        hand.resize(Size(600, 1000))
        assertEquals("what was measured on the old one is no longer true", 1, screen.cancelled)
        hand.scroll(spot(599, 999), 0f, 1f)
        assertEquals(spot(551, 951), screen.strokes.last().way.first())
        hand.resize(Size(600, 1000))
        assertEquals("no change", 1, screen.cancelled)
    }
}
