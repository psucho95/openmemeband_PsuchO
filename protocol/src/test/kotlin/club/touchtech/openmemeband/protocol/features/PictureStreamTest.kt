package club.touchtech.openmemeband.protocol.features

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PictureStreamTest {
    @Test
    fun `settles at the size a link carries in the wanted time`() {
        val s = PictureStream()
        // 30 kB a second.
        repeat(60) { s.onShown(s.maxBytes, s.maxBytes / 30L, 100) }
        assertTrue(s.maxBytes in 8_000..10_000, "${s.maxBytes}")
        assertTrue(s.sharpBytes in 24_000..26_000, "${s.sharpBytes}")
        repeat(60) { s.onShown(s.maxBytes, s.maxBytes / 5L, 100) }
        assertEquals(2_500, s.maxBytes)
        assertTrue(s.small)
        assertEquals(8_000, s.sharpBytes)
    }

    @Test
    fun `tries larger pieces once, and goes back when they don't arrive`() {
        val s = PictureStream()
        assertEquals(1200, s.pieceChars)
        repeat(12) { s.onShown(4_000, 200, 200) }
        assertEquals(3000, s.pieceChars)
        s.onLost()
        assertEquals(1200, s.pieceChars)
        repeat(30) { s.onShown(4_000, 200, 200) }
        assertEquals(1200, s.pieceChars)
    }

    @Test
    fun `pieces get smaller while nothing arrives, and stay once something does`() {
        val s = PictureStream()
        repeat(5) { s.onRefused() }
        assertEquals(1200, s.pieceChars)
        repeat(2) { s.onLost() }
        assertEquals(480, s.pieceChars)
        repeat(20) { s.onLost() }
        assertEquals(480, s.pieceChars)
    }

    @Test
    fun `messages carry the whole picture`() {
        val text = "abcdefghij"
        val m = PictureStream.messages(7, text, 4)
        assertEquals(3, m.size)
        assertEquals("""{"t":"mf","n":7,"i":2,"c":3,"b":"ij"}""", m.last())
    }
}
