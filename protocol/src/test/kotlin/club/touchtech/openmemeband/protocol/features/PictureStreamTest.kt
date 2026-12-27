package club.touchtech.openmemeband.protocol.features

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PictureStreamTest {
    @Test
    fun `settles at the size a link carries in about the wanted time`() {
        val s = PictureStream()
        // 12 kB a second and 200 ms of overhead.
        repeat(40) { s.onShown(s.maxBytes, 200 + s.maxBytes / 12L) }
        assertTrue(s.maxBytes in 11_000..16_000, "${s.maxBytes}")
        repeat(40) { s.onShown(s.maxBytes, 200 + s.maxBytes / 2L) }
        assertEquals(3_000, s.maxBytes)
    }

    @Test
    fun `pieces get smaller while nothing arrives, and stay once something does`() {
        val s = PictureStream()
        assertEquals(1200, s.pieceChars)
        repeat(5) { s.onRefused() }
        assertEquals(1200, s.pieceChars)
        s.onShown(3_000, 900)
        repeat(3) { s.onLost() }
        assertEquals(1200, s.pieceChars)
        repeat(6) { s.onLost() }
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
