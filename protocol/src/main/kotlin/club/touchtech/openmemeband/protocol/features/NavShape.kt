package club.touchtech.openmemeband.protocol.features

/**
 * A turn arrow as rectangles, for a band app that draws with blocks: far finer than the 32 x 32 grid
 * and still few blocks, since rows with the same run are merged. Each rectangle is x, y, width and
 * height in pixels, two base-36 digits each.
 */
public object NavShape {
    /** More blocks than this make the band slow, so a busy picture gets coarser ones. */
    public const val MAX_RECTS: Int = 110
    private const val DIGITS = 2

    /** [alpha] is a [size] x [size] picture, 0-255 per pixel; [cell] is the finest block, in pixels. */
    public fun rects(alpha: IntArray, size: Int, cell: Int): String {
        require(alpha.size == size * size)
        var step = cell
        while (true) {
            val found = trace(alpha, size, step)
            if (found.size <= MAX_RECTS || step * 2 > size / 8) return found.joinToString("") { r -> r.joinToString("") { it.toString(36).padStart(DIGITS, '0') } }
            step *= 2
        }
    }

    /** The rectangles in [text], as x, y, width, height. Empty when it isn't one. */
    public fun parse(text: String): List<IntArray> {
        if (text.length % (DIGITS * 4) != 0) return emptyList()
        val numbers = text.chunked(DIGITS).map { it.toIntOrNull(36) ?: return emptyList() }
        return numbers.chunked(4).map { it.toIntArray() }
    }

    private fun trace(alpha: IntArray, size: Int, step: Int): List<IntArray> {
        val cells = size / step
        val out = ArrayList<IntArray>()
        var open = HashMap<Int, IntArray>()
        for (cy in 0 until cells) {
            val next = HashMap<Int, IntArray>()
            var cx = 0
            while (cx < cells) {
                if (!isOn(alpha, size, step, cx, cy)) {
                    cx++
                    continue
                }
                val start = cx
                while (cx < cells && isOn(alpha, size, step, cx, cy)) cx++
                val key = start * size + cx
                val rect = open[key] ?: intArrayOf(start * step, cy * step, (cx - start) * step, 0).also { out.add(it) }
                rect[3] += step
                next[key] = rect
            }
            open = next
        }
        return out
    }

    private fun isOn(alpha: IntArray, size: Int, step: Int, cx: Int, cy: Int): Boolean {
        var sum = 0
        for (y in cy * step until (cy + 1) * step) for (x in cx * step until (cx + 1) * step) sum += alpha[y * size + x]
        return sum > 127 * step * step
    }
}
