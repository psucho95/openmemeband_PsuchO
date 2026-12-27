package club.touchtech.openmemeband.protocol.features

/** A made-up trip that shows what directions look like on the band, without going anywhere. */
public object NavDemo {
    public enum class Turn { RIGHT, LEFT, UTURN, FINISH }

    public class Step(
        public val turn: Turn,
        public val notice: NavNotice,
        /** Trip progress, 0-100. */
        public val progress: Int,
        /** The turn after this one, once this one is close. */
        public val next: Turn?,
        /** Fixed, as for a walker: the demo's own pace would count as a car's. */
        public val level: TurnAhead.Level,
    )

    /** How long each step stays. */
    public const val STEP_MS: Long = 1_500L

    private class Leg(val turn: Turn, val metres: Int, val ru: String, val en: String)

    private const val STRIDE = 15
    private const val NEXT_AT = 60
    private val LEGS = listOf(
        Leg(Turn.RIGHT, 150, "Поверните направо", "Turn right"),
        Leg(Turn.LEFT, 150, "Поверните налево на Садовую улицу", "Turn left onto Garden Street"),
        Leg(Turn.UTURN, 90, "Развернитесь", "Make a U-turn"),
        Leg(Turn.FINISH, 60, "Почти на месте", "Almost there"),
    )

    public fun steps(russian: Boolean): List<Step> {
        val total = LEGS.sumOf { it.metres }
        val unit = if (russian) "м" else "m"
        var before = 0
        return LEGS.flatMapIndexed { i, leg ->
            val start = before
            before += leg.metres
            (leg.metres downTo STRIDE step STRIDE).map { metres ->
                val left = total - start - (leg.metres - metres)
                Step(
                    leg.turn,
                    NavNotice("$metres $unit", if (russian) leg.ru else leg.en, listOf("$left $unit", if (russian) "демо" else "demo"), left.toDouble()),
                    NavNotice.progress(total.toDouble(), left.toDouble()),
                    LEGS.getOrNull(i + 1)?.turn?.takeIf { metres <= NEXT_AT },
                    when {
                        metres <= STRIDE -> TurnAhead.Level.NOW
                        metres <= 50 -> TurnAhead.Level.SOON
                        else -> TurnAhead.Level.FAR
                    },
                )
            }
        }
    }
}
