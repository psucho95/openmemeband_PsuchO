package club.touchtech.openmemeband.protocol.features

/**
 * Finds out how large the pictures sent to the band app may be, and in what pieces. Nobody has
 * measured either on a Redmi Watch 6, so both follow what the watch confirms: quick answers allow
 * larger pictures, slow ones shrink them, and pictures that never arrive make the pieces smaller.
 */
public class PictureStream {
    /** Bytes of JPEG for the next picture. */
    public var maxBytes: Int = START_BYTES
        private set

    /** Characters of base64 in one message. */
    public val pieceChars: Int get() = PIECES[piece]

    public var delivered: Int = 0
        private set
    public var lost: Int = 0
        private set
    private var piece = 0
    private var lostInRow = 0
    private var everAtThisPiece = false

    public fun onShown(bytes: Int, tookMs: Long) {
        delivered++
        lostInRow = 0
        everAtThisPiece = true
        // Judged by the size that was sent: a small picture says little about a large one.
        val aim = (bytes * GOAL_MS / tookMs.coerceAtLeast(50)).toInt()
        maxBytes = ((maxBytes * 2L + aim.toLong()) / 3).toInt().coerceIn(MIN_BYTES, minOf(MAX_BYTES, maxBytes * 3 / 2))
    }

    public fun onLost() {
        lost++
        lostInRow++
        maxBytes = (maxBytes * 2 / 3).coerceAtLeast(MIN_BYTES)
        // A size that has worked is only doubted after more losses: the watch may just have been busy.
        if (lostInRow >= (if (everAtThisPiece) 4 else 2) && piece < PIECES.lastIndex) {
            piece++
            lostInRow = 0
            everAtThisPiece = false
        }
    }

    /** The pieces arrived but the watch couldn't show the picture: their size isn't to blame. */
    public fun onRefused() {
        lost++
        lostInRow = 0
    }

    public companion object {
        private val PIECES = listOf(1200, 480)
        private const val START_BYTES = 8_000
        private const val MIN_BYTES = 3_000
        private const val MAX_BYTES = 30_000

        /** A picture about this often is the aim: larger ones would only come more slowly. */
        private const val GOAL_MS = 1_300L

        /** The messages that carry [base64] as picture number [n]. */
        public fun messages(n: Int, base64: String, pieceChars: Int): List<String> {
            val parts = base64.chunked(pieceChars)
            return parts.mapIndexed { i, part -> """{"t":"mf","n":$n,"i":$i,"c":${parts.size},"b":"$part"}""" }
        }
    }
}
