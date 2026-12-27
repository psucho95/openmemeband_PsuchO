package club.touchtech.openmemeband.protocol.features

import kotlin.math.roundToInt

/**
 * A step read from the navigation notification of an app other than Google Maps (Yandex Maps and
 * Navigator, 2GIS, MAPS.ME and its relatives). No Android here, so recorded notifications can be
 * replayed in unit tests; the app side collects the texts (`MoreMaps.kt`).
 */
public data class NavNotice(
    public val distance: String,
    public val instruction: String,
    public val arrival: List<String>,
    /** Distance left to the destination, or -1 when the app doesn't say. */
    public val metresLeft: Double,
) {
    /** What a notification says: the standard fields, then the visible texts of its own layout. */
    public class Source(
        public val packageName: String,
        public val title: String = "",
        public val text: String = "",
        public val subText: String = "",
        public val chip: String = "",
        /** Texts of a custom layout by view id. */
        public val byId: Map<String, String> = emptyMap(),
        /** All texts of a custom layout, top to bottom. */
        public val all: List<String> = emptyList(),
    )

    public companion object {
        private const val UNITS = """(км|м|km|mi|m|ft|yd|миль|мили|миля|фут[а-я]*)\.?(?![\p{L}\d/])"""
        private val LEADING_DISTANCE = Regex("""^\s*(?:через|in)?\s*(\d+(?: \d{3})*(?:[.,]\d+)?)\s*$UNITS""", RegexOption.IGNORE_CASE)
        private val SEPARATOR = Regex("""^[\s·,.:\-–—]+""")
        private val ONLY_TIME = Regex("""[\d:.,\s·]*(?:мин|min|ч|h|ETA)?\.?""")

        /** Null when there is no step in it, such as Yandex's "Навигатор запущен". */
        public fun parse(source: Source): NavNotice? {
            val texts = buildList {
                add(source.chip)
                add(source.title)
                add(source.text)
                add(source.byId["titleView"].orEmpty())
                add(source.byId["descriptionView"].orEmpty())
                // Yandex's layout also shows the distance to the end of the trip: never take that for the turn's.
                if (!source.packageName.startsWith("ru.yandex.")) addAll(source.all)
            }.map(::clean).filter { it.isNotEmpty() }.distinct()

            val lead = texts.firstOrNull { LEADING_DISTANCE.containsMatchIn(it) } ?: return null
            val match = LEADING_DISTANCE.find(lead) ?: return null
            val rest = lead.substring(match.range.last + 1).replace(SEPARATOR, "").trim()
            val instruction = when {
                rest.length > 1 && metres(rest) < 0 -> rest
                else -> texts.firstOrNull { it != lead && metres(it) < 0 && !ONLY_TIME.matches(it) }.orEmpty()
            }

            val shown = listOf("remainingDistanceView", "timeOfArrivalView", "remainingTimeView")
                .mapNotNull { source.byId[it] }.map(::clean).filter { it.isNotEmpty() }
            val arrival = shown.ifEmpty { source.subText.split('·', '•', '|').map(::clean).filter { it.isNotEmpty() } }
            return NavNotice(
                distance = "${match.groupValues[1]} ${match.groupValues[2]}",
                instruction = instruction,
                arrival = arrival,
                metresLeft = arrival.map(::metres).firstOrNull { it >= 0 } ?: -1.0,
            )
        }

        /** The distance [text] starts with, in metres, or -1. */
        public fun metres(text: String): Double {
            val m = LEADING_DISTANCE.find(clean(text)) ?: return -1.0
            val value = m.groupValues[1].replace(" ", "").replace(',', '.').toDoubleOrNull() ?: return -1.0
            val unit = m.groupValues[2].lowercase()
            return value * when {
                unit == "км" || unit == "km" -> 1000.0
                unit == "mi" || unit.startsWith("мил") -> 1609.34
                unit == "ft" || unit.startsWith("фут") -> 0.3048
                unit == "yd" -> 0.9144
                else -> 1.0
            }
        }

        /** Trip progress 0-100 from what was left at the start and what is left now, or -1. */
        public fun progress(metresAtStart: Double, metresLeft: Double): Int =
            if (metresAtStart <= 0 || metresLeft < 0) -1 else (100 - 100 * metresLeft / metresAtStart).roundToInt().coerceIn(0, 100)

        /** True for "Почти на месте": the distance beside it is the one to the destination. */
        public fun isApproach(instruction: String): Boolean =
            NavigationVibration.normalizeInstruction(instruction).let { it.startsWith("почти на месте") || it.startsWith("almost there") }

        private fun clean(s: String): String = s.replace('\u00a0', ' ').replace('\u202f', ' ').trim()
    }
}
