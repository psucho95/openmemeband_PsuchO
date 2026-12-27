package club.touchtech.openmemeband.protocol.features

/**
 * Tells how near the next turn is in time rather than in metres: 50 m is plenty on foot, but only a
 * few seconds in a car. The speed comes from how fast the distance to the turn shrinks, so no
 * location permission is needed.
 */
public class TurnAhead {
    public enum class Level { FAR, SOON, NOW }

    /** Off: every turn is announced as on foot, whatever the speed. The watch has a switch for it. */
    public var early: Boolean = true

    private var text: String? = null
    private var last = -1.0
    private var level = Level.FAR
    private var refMetres = -1.0
    private var refAt = 0L

    /** Metres per second; a walker's until the trip shows otherwise. */
    public var speed: Double = WALKING
        private set

    /** From this distance the turn is announced. */
    public val soonMetres: Double get() = if (!early) SOON_MIN else (speed * SOON_SECONDS).coerceIn(SOON_MIN, SOON_MAX)

    /** From this distance it's "now". */
    public val nowMetres: Double get() = if (!early) NOW_MIN else (speed * NOW_SECONDS).coerceIn(NOW_MIN, NOW_MAX)

    /** [metres] to the turn described by [instruction], or a negative number when unknown. */
    public fun update(metres: Double, instruction: String, nowMs: Long): Level {
        // The same words again can be another turn: then the distance jumps up.
        val another = instruction != text || (metres >= 0 && last >= 0 && metres > last + maxOf(JUMP, last))
        text = instruction
        last = metres
        if (another) {
            level = Level.FAR
            refMetres = -1.0
        }
        if (metres < 0) return Level.FAR
        measure(metres, nowMs)
        val seen = when {
            metres <= nowMetres -> Level.NOW
            metres <= soonMetres -> Level.SOON
            else -> Level.FAR
        }
        // Braking shortens the distances, but a turn once announced stays so.
        if (seen > level) level = seen
        return level
    }

    public fun reset() {
        text = null
        last = -1.0
        level = Level.FAR
        refMetres = -1.0
        speed = WALKING
    }

    private fun measure(metres: Double, nowMs: Long) {
        val since = nowMs - refAt
        when {
            refMetres < 0 || metres > refMetres -> mark(metres, nowMs)
            // Updates held back by the system arrive in a burst: too short a time tells nothing.
            metres < refMetres -> if (since >= MIN_WINDOW_MS) {
                learn((refMetres - metres) * 1000 / since)
                mark(metres, nowMs)
            }
            // Far away the distance is rounded to 100 m and may stand still for a while.
            since >= STANDING_MS && metres < COARSE -> {
                learn(0.0)
                mark(metres, nowMs)
            }
        }
    }

    private fun mark(metres: Double, nowMs: Long) {
        refMetres = metres
        refAt = nowMs
    }

    private fun learn(measured: Double) {
        speed = speed * (1 - WEIGHT) + measured.coerceAtMost(MAX_SPEED) * WEIGHT
    }

    private companion object {
        const val WALKING = 1.4
        const val MAX_SPEED = 45.0
        const val WEIGHT = 0.6
        const val MIN_WINDOW_MS = 3_000L
        const val STANDING_MS = 10_000L
        const val COARSE = 1_000.0
        const val JUMP = 60.0
        const val SOON_SECONDS = 12.0
        const val SOON_MIN = 50.0
        const val SOON_MAX = 300.0
        const val NOW_SECONDS = 2.0
        const val NOW_MIN = 10.0
        const val NOW_MAX = 30.0
    }
}
