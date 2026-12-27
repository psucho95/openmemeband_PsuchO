package club.touchtech.openmemeband.protocol.features

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class NavShapeTest {
    private fun picture(size: Int, on: (Int, Int) -> Boolean) = IntArray(size * size) { if (on(it % size, it / size)) 255 else 0 }

    @Test
    fun `merges equal rows into one block`() {
        val text = NavShape.rects(picture(192) { x, y -> x in 80 until 112 && y in 40 until 190 }, 192, 2)
        assertEquals(listOf(listOf(80, 40, 32, 150)), NavShape.parse(text).map { it.toList() })
    }

    @Test
    fun `covers a triangle closely`() {
        val on = { x: Int, y: Int -> abs(x - 96) <= y / 2 }
        val rects = NavShape.parse(NavShape.rects(picture(192, on), 192, 2))
        val area = rects.sumOf { it[2] * it[3] }
        val real = picture(192, on).count { it > 0 }
        assertTrue(abs(area - real) < real / 25, "$area of $real")
        assertTrue(rects.size <= NavShape.MAX_RECTS)
    }

    @Test
    fun `a busy picture gets coarser blocks instead of hundreds`() {
        val text = NavShape.rects(picture(192) { x, y -> (x / 6 + y / 6) % 2 == 0 }, 192, 2)
        assertTrue(NavShape.parse(text).size < 800)
        assertTrue(NavShape.parse("zz").isEmpty())
        assertEquals("", NavShape.rects(IntArray(64 * 64), 64, 1))
    }
}
