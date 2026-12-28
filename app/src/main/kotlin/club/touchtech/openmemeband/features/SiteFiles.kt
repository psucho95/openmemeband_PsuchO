package club.touchtech.openmemeband.features

import club.touchtech.openmemeband.protocol.features.BandFilesFormat
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.zip.ZipInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Files from the face author's own site ([LOGIN_URL]), where the user signs in by hand in the app's
 * browser. The file is fetched with that page's own session, and nothing here signs in or stores it.
 */
object SiteFiles {
    /** Where signing in starts; the site's root answers 403 to everyone. */
    const val LOGIN_URL = "https://face.miwatch.de/login"
    private const val DOMAIN = "miwatch.de"
    private const val MAX_REDIRECTS = 5

    /** What went wrong with a file, for the screen to put in words. */
    enum class Problem { SIGN_IN, REFUSED, TOO_BIG, SEVERAL_FACES, NOT_A_FACE }

    class SiteFileException(val problem: Problem, val code: Int = 0) : Exception(problem.name)

    /** The site itself: https on [DOMAIN] or a host under it, on the usual port. */
    fun isSite(url: String?): Boolean {
        val u = runCatching { URI(url.orEmpty()) }.getOrNull() ?: return false
        val host = u.host?.lowercase() ?: return false
        return u.scheme.equals("https", ignoreCase = true) && (u.port == -1 || u.port == 443) && (host == DOMAIN || host.endsWith(".$DOMAIN"))
    }

    /** A sign-in page: the band's address, or the code from Telegram. */
    fun isLogin(url: String?): Boolean = isSite(url) && path(url).let { it == "/login" || it == "/login.php" }

    /** The page the site opens after signing in, worth coming back to. */
    fun isHome(url: String?): Boolean = isSite(url) && path(url).let { it == "/facemain" || it == "/facemain.php" }

    private fun path(url: String?): String = runCatching { URI(url.orEmpty()).path }.getOrNull().orEmpty().trimEnd('/').lowercase()

    /**
     * Downloads [url]. [cookies] gives the browser's cookies for one address, so each redirect gets
     * only its own. The answer is checked for a sign-in page, which means the session ran out.
     */
    suspend fun fetch(url: String, userAgent: String?, referer: String?, cookies: (String) -> String?, onProgress: (Float) -> Unit): ByteArray =
        withContext(Dispatchers.IO) {
            var at = url
            repeat(MAX_REDIRECTS + 1) {
                if (!at.startsWith("https://", ignoreCase = true)) throw SiteFileException(Problem.REFUSED)
                val conn = URL(at).openConnection() as HttpURLConnection
                val next = coroutineScope {
                    // Cancelling the install closes the connection, which ends a read that's waiting.
                    val closer = launch { try { awaitCancellation() } finally { conn.disconnect() } }
                    try {
                        conn.connectTimeout = 15_000
                        conn.readTimeout = 30_000
                        conn.instanceFollowRedirects = false
                        userAgent?.let { conn.setRequestProperty("User-Agent", it) }
                        if (referer != null && isSite(referer) && isSite(at)) conn.setRequestProperty("Referer", referer)
                        cookies(at)?.let { conn.setRequestProperty("Cookie", it) }
                        when (val code = conn.responseCode) {
                            HttpURLConnection.HTTP_OK -> {
                                if (conn.contentType.orEmpty().startsWith("text/html", ignoreCase = true)) throw SiteFileException(Problem.SIGN_IN)
                                val total = conn.contentLengthLong
                                return@coroutineScope Answer(conn.inputStream.use { read(it, total) { p -> ensureActive(); onProgress(p) } }, null)
                            }
                            301, 302, 303, 307, 308 -> Answer(null, conn.getHeaderField("Location")?.let { URL(URL(at), it).toString() })
                            401, 403 -> throw SiteFileException(Problem.SIGN_IN, code)
                            else -> throw SiteFileException(Problem.REFUSED, code)
                        }
                    } finally {
                        closer.cancel()
                        conn.disconnect()
                    }
                }
                next.data?.let { return@withContext it }
                at = next.location ?: throw SiteFileException(Problem.REFUSED)
            }
            throw IOException("Too many redirects")
        }

    private class Answer(val data: ByteArray?, val location: String?)

    /**
     * The face or band app in [data]: the file itself, or the only face inside a zip. Throws when
     * there is none, or when a zip holds several and there's no telling which one is meant.
     */
    fun unwrap(data: ByteArray): ByteArray {
        if (BandFilesFormat.face(data) != null) return data
        val zip = data.size > 4 && data[0] == 'P'.code.toByte() && data[1] == 'K'.code.toByte()
        if (!zip) throw SiteFileException(Problem.NOT_A_FACE)
        if (BandFilesFormat.app(data) != null) return data
        var found: ByteArray? = null
        var unpacked = 0L
        ZipInputStream(ByteArrayInputStream(data)).use { files ->
            while (true) {
                val entry = files.nextEntry ?: break
                if (entry.isDirectory) continue
                val one = read(files, -1) {}
                unpacked += one.size
                if (unpacked > 2L * BandFilesFormat.MAX_BYTES) throw SiteFileException(Problem.TOO_BIG)
                if (BandFilesFormat.face(one) == null) continue
                if (found != null) throw SiteFileException(Problem.SEVERAL_FACES)
                found = one
            }
        }
        return found ?: throw SiteFileException(Problem.NOT_A_FACE)
    }

    /** Reads to the end, capped at the size the band takes. */
    private fun read(input: InputStream, total: Long, onProgress: (Float) -> Unit): ByteArray {
        if (total > BandFilesFormat.MAX_BYTES) throw SiteFileException(Problem.TOO_BIG)
        val out = ByteArrayOutputStream()
        val buf = ByteArray(1 shl 16)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
            if (out.size() > BandFilesFormat.MAX_BYTES) throw SiteFileException(Problem.TOO_BIG)
            if (total > 0) onProgress(out.size().toFloat() / total)
        }
        return out.toByteArray()
    }
}
