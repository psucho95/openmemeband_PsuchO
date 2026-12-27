package club.touchtech.openmemeband.protocol.features

import club.touchtech.openmemeband.protocol.features.TurnAhead.Level
import kotlin.math.ceil
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TurnAheadTest {
    private var now = 0L

    /** Goes [from] metres to a turn at [speed] m/s with an update a second, rounded as Yandex does; returns where each level began. */
    private fun TurnAhead.drive(from: Int, speed: Double, instruction: String = "Поверните направо"): Map<Level, Double> {
        val began = LinkedHashMap<Level, Double>()
        var left = from.toDouble()
        while (left > 0) {
            val step = if (left > 1000) 100 else if (left > 300) 10 else 5
            val shown = ceil(left / step) * step
            began.putIfAbsent(update(shown, instruction, now), shown)
            left -= speed
            now += 1_000
        }
        return began
    }

    @Test
    fun `on foot a turn is announced at 50 m and is now at 10`() {
        val began = TurnAhead().drive(300, 1.4)
        assertEquals(50.0, began[Level.SOON])
        assertEquals(10.0, began[Level.NOW])
    }

    @Test
    fun `in town by car it's announced 150 to 200 m ahead`() {
        val began = TurnAhead().drive(900, 14.0)
        assertTrue(began.getValue(Level.SOON) in 140.0..200.0, "$began")
        assertTrue(began.getValue(Level.NOW) in 15.0..30.0, "$began")
    }

    @Test
    fun `switched off, a car gets no earlier warning than a walker`() {
        val began = TurnAhead().apply { early = false }.drive(900, 14.0)
        assertTrue(began.getValue(Level.SOON) <= 50.0, "$began")
    }

    @Test
    fun `on a motorway not earlier than 300 m`() {
        assertTrue(TurnAhead().drive(5000, 33.0).getValue(Level.SOON) in 260.0..300.0)
    }

    @Test
    fun `two equal turns in a row are both announced`() {
        val ahead = TurnAhead()
        ahead.drive(600, 14.0)
        assertTrue(ahead.drive(600, 14.0).keys.containsAll(Level.entries))
    }

    @Test
    fun `braking doesn't take the announcement back`() {
        val ahead = TurnAhead()
        for (m in 400 downTo 120 step 14) ahead.update(m.toDouble(), "Поверните налево", now).also { now += 1_000 }
        repeat(60) {
            assertEquals(Level.SOON, ahead.update(118.0, "Поверните налево", now))
            now += 1_000
        }
        assertTrue(ahead.speed < 1, "${ahead.speed}")
    }

    @Test
    fun `updates that arrive in a burst don't look like speed`() {
        val ahead = TurnAhead()
        for (m in 400 downTo 200 step 5) {
            assertEquals(Level.FAR, ahead.update(m.toDouble(), "Поверните налево", now))
            now += 40
        }
        assertEquals(1.4, ahead.speed)
    }

    @Test
    fun `unknown distance is never close`() {
        assertEquals(Level.FAR, TurnAhead().update(-1.0, "Поверните налево", 0))
    }
}
