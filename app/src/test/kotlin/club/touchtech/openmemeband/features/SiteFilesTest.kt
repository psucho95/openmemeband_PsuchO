package club.touchtech.openmemeband.features

import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SiteFilesTest {
    private fun face(id: String) = ByteArray(0x100).also {
        it[0] = 0x5A
        it[1] = 0xA5.toByte()
        id.toByteArray().copyInto(it, 0x28)
        "Test".toByteArray().copyInto(it, 0x68)
    }

    private fun zip(vararg files: Pair<String, ByteArray>) = ByteArrayOutputStream().also { out ->
        ZipOutputStream(out).use { z ->
            files.forEach { (name, data) ->
                z.putNextEntry(ZipEntry(name))
                z.write(data)
                z.closeEntry()
            }
        }
    }.toByteArray()

    private fun problem(data: ByteArray): SiteFiles.Problem = assertFailsWith<SiteFiles.SiteFileException> { SiteFiles.unwrap(data) }.problem

    @Test
    fun `only the site's own https addresses count as the site`() {
        listOf("https://face.miwatch.de/", "https://miwatch.de/x", "https://FACE.miwatch.de:443/a?b=c").forEach { assertTrue(SiteFiles.isSite(it), it) }
        listOf(
            null, "", "http://face.miwatch.de/", "https://miwatch.de.evil.com/", "https://evilmiwatch.de/", "https://face.miwatch.de:8443/",
            "https://face.miwatch.de@evil.com/", "file:///sdcard/a", "javascript:alert(1)",
        ).forEach { assertFalse(SiteFiles.isSite(it), it.toString()) }
    }

    @Test
    fun `the sign-in pages and the page after them are told apart`() {
        listOf("https://face.miwatch.de/login", "https://face.miwatch.de/login?", "https://face.miwatch.de/login.php?step=code").forEach {
            assertTrue(SiteFiles.isLogin(it), it)
            assertFalse(SiteFiles.isHome(it), it)
        }
        assertTrue(SiteFiles.isHome("https://face.miwatch.de/facemain?AA:BB:CC:DD:EE:FF"))
        assertFalse(SiteFiles.isLogin("https://face.miwatch.de/facemain?AA:BB:CC:DD:EE:FF"))
        assertFalse(SiteFiles.isLogin("https://evil.com/login"))
    }

    @Test
    fun `a face comes back as it is, also out of a zip`() {
        val face = face("123456789")
        assertContentEquals(face, SiteFiles.unwrap(face))
        assertContentEquals(face, SiteFiles.unwrap(zip("preview.png" to ByteArray(50), "a/face.bin" to face)))
    }

    @Test
    fun `anything else is refused with its reason`() {
        assertEquals(SiteFiles.Problem.NOT_A_FACE, problem("<html>".toByteArray()))
        assertEquals(SiteFiles.Problem.NOT_A_FACE, problem(ByteArray(0)))
        assertEquals(SiteFiles.Problem.NOT_A_FACE, problem(zip("preview.png" to ByteArray(50))))
        assertEquals(SiteFiles.Problem.SEVERAL_FACES, problem(zip("a.bin" to face("111111111"), "b.bin" to face("222222222"))))
    }
}
