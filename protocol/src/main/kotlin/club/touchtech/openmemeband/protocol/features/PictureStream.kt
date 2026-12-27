package club.touchtech.openmemeband.protocol.features

/**
 * Finds out how large the pictures sent to the band app may be, and in what pieces, from what the
 * watch confirms. While the screen moves, small pictures go one after another, each about
 * [GOAL_MS] long; once it stands still, one sharp picture follows.
 */
public class PictureStream {
    /** Bytes of JPEG for the next picture while things move. */
    public var maxBytes: Int = START_BYTES
        private set

    /** Bytes for the sharp picture once they don't: about a second's worth. */
    public val sharpBytes: Int get() = (rate * SHARP_MS).toInt().coerceIn(maxBytes.coerceAtLeast(MIN_SHARP), MAX_BYTES)

    /** Too few bytes for the full size: a smaller picture stretched on the watch looks better, and is drawn faster. */
    public val small: Boolean get() = maxBytes < FULL_SIZE_FROM

    /** Characters of base64 in one message. */
    public val pieceChars: Int get() = PIECES[piece]

    public var delivered: Int = 0
        private set
    public var lost: Int = 0
        private set
    private var piece = 1
    private var lostInRow = 0
    private var goodInRow = 0
    private var everAtThisPiece = false
    private var largestFailed = false

    /** Bytes a millisecond. */
    private var rate = 5.0

    /** Arrived [transferMs] after it was sent, and took [showMs] to write and draw. The next one can come while this one is drawn, so the slower of the two counts. */
    public fun onShown(bytes: Int, transferMs: Long, showMs: Long) {
        delivered++
        lostInRow = 0
        goodInRow++
        everAtThisPiece = true
        val slow = maxOf(transferMs, showMs, 40)
        rate = (rate * 3 + bytes.toDouble() / transferMs.coerceAtLeast(40)) / 4
        val aim = (bytes * GOAL_MS / slow).toInt()
        maxBytes = ((maxBytes * 2L + aim) / 3).toInt().coerceIn(MIN_BYTES, minOf(MAX_MOVING, maxBytes * 3 / 2))
        // Fewer, larger messages cost the watch less, if it takes them.
        if (piece == 1 && !largestFailed && goodInRow >= TRY_LARGER_AFTER) {
            piece = 0
            everAtThisPiece = false
        }
    }

    public fun onLost() {
        lost++
        lostInRow++
        goodInRow = 0
        maxBytes = (maxBytes * 2 / 3).coerceAtLeast(MIN_BYTES)
        rate = rate * 2 / 3
        if (piece == 0 && !everAtThisPiece) {
            largestFailed = true
            piece = 1
            everAtThisPiece = true
            lostInRow = 0
            return
        }
        // A size that has worked is only doubted after more losses: the watch may just have been busy.
        if (lostInRow >= (if (everAtThisPiece) 4 else 2) && piece < PIECES.lastIndex) {
            if (piece == 0) largestFailed = true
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
        private val PIECES = listOf(3000, 1200, 480)
        private const val TRY_LARGER_AFTER = 12
        private const val START_BYTES = 5_000
        private const val MIN_BYTES = 2_500
        private const val MIN_SHARP = 8_000
        private const val MAX_MOVING = 16_000
        private const val MAX_BYTES = 26_000
        private const val FULL_SIZE_FROM = 9_000
        private const val GOAL_MS = 300L
        private const val SHARP_MS = 900

        /** The messages that carry [base64] as picture number [n]. */
        public fun messages(n: Int, base64: String, pieceChars: Int): List<String> {
            val parts = base64.chunked(pieceChars)
            return parts.mapIndexed { i, part -> """{"t":"mf","n":$n,"i":$i,"c":${parts.size},"b":"$part"}""" }
        }
    }
}
