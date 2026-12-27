package club.touchtech.openmemeband.protocol.features

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NavNoticeTest {
    private val yandex = "ru.yandex.yandexmaps"

    /** Yandex Maps 32.3.0 on Android 16, from a recording of a walk. */
    private fun yandexStep(title: String, text: String, left: String? = null, at: String? = null, time: String? = null) = NavNotice.parse(
        NavNotice.Source(
            yandex,
            title = title,
            text = text,
            byId = buildMap {
                put("titleView", title)
                put("descriptionView", text)
                left?.let { put("remainingDistanceView", it) }
                at?.let { put("timeOfArrivalView", it) }
                time?.let { put("remainingTimeView", it) }
            },
            all = listOfNotNull(title, text, left, at, time, "Завершить маршрут"),
        ),
    )

    @Test
    fun `reads a Yandex step`() {
        assertEquals(
            NavNotice("255 м", "Идите прямо", listOf("550 м", "12:02", "8 мин"), 550.0),
            yandexStep("255 м", "Идите прямо", "550\u00a0м", "12:02", "8\u00a0мин"),
        )
    }

    @Test
    fun `reads Yandex's approach, where the distance is the second line`() {
        val notice = yandexStep("Почти на месте", "295 м")
        assertEquals(NavNotice("295 м", "Почти на месте", emptyList(), -1.0), notice)
        assertTrue(NavNotice.isApproach(notice!!.instruction))
    }

    @Test
    fun `skips Yandex's placeholder and a title without a distance`() {
        assertNull(NavNotice.parse(NavNotice.Source(yandex, title = "Навигатор запущен")))
        // The distance to the end of the trip isn't the turn's.
        assertNull(yandexStep("Маршрут перестраивается", "", "1,2 км", "12:02", "8 мин"))
    }

    @Test
    fun `reads other layouts`() {
        assertEquals(
            NavNotice("350 м", "поверните налево", emptyList(), -1.0),
            NavNotice.parse(NavNotice.Source("app.organicmaps", title = "Через 350 м поверните налево")),
        )
        assertEquals(
            NavNotice("300 m", "Main St", listOf("13 min", "4.6 km"), 4600.0),
            NavNotice.parse(NavNotice.Source("app.comaps", title = "300 m", text = "Main St", subText = "13 min · 4.6 km")),
        )
        assertEquals("1,4 км", NavNotice.parse(NavNotice.Source("ru.dublgis.dgismobile", title = "2ГИС", all = listOf("12 мин", "1,4 км", "Направо")))?.distance)
    }

    @Test
    fun `converts distances and leaves times and speeds alone`() {
        assertEquals(1200.0, NavNotice.metres("1,2 км"))
        assertEquals(1200.0, NavNotice.metres("1\u00a0200 м"))
        assertEquals(-1.0, NavNotice.metres("8 мин"))
        assertEquals(-1.0, NavNotice.metres("60 км/ч"))
        assertEquals(-1.0, NavNotice.metres("12:02"))
    }

    @Test
    fun `counts progress from the longest distance seen`() {
        assertEquals(0, NavNotice.progress(550.0, 550.0))
        assertEquals(82, NavNotice.progress(570.0, 100.0))
        assertEquals(-1, NavNotice.progress(-1.0, 100.0))
        assertEquals(-1, NavNotice.progress(550.0, -1.0))
    }

    @Test
    fun `turn vibration understands Russian`() {
        assertEquals(NavCue.LEFT, NavigationVibration.classifyText("Поверните налево на улицу Правды"))
        assertEquals(NavCue.RIGHT, NavigationVibration.classifyText("Держитесь правее"))
        assertEquals(NavCue.UTURN, NavigationVibration.classifyText("Развернитесь"))
        assertEquals(NavCue.STRAIGHT, NavigationVibration.classifyText("Идите прямо"))
        assertEquals(NavCue.STRAIGHT, NavigationVibration.classify("Почти на месте"))
        assertEquals(NavCue.ARRIVAL, NavigationVibration.classifyText("Вы на месте"))
        assertNull(NavigationVibration.classifyText("Прямой переулок"))
        assertTrue(NavigationVibration.isCloseDistance("50 м"))
        assertTrue(NavigationVibration.isCloseDistance("45\u00a0м"))
        assertFalse(NavigationVibration.isCloseDistance("55 м"))
        assertFalse(NavigationVibration.isCloseDistance("1,2 км"))
    }

    @Test
    fun `buzzes once per turn and once more close to it`() {
        val tracker = NavigationVibrationTracker()
        var now = 0L
        fun step(distance: String, instruction: String): NavCue? {
            now += 5_000
            return tracker.onStep(distance, instruction, null, null, now)
        }
        assertNull(step("255 м", "Идите прямо"))
        assertEquals(NavCue.RIGHT, step("120 м", "Поверните направо"))
        assertNull(step("70 м", "Поверните направо"))
        assertEquals(NavCue.RIGHT, step("45 м", "Поверните направо"))
        assertNull(step("20 м", "Поверните направо"))
    }

    @Test
    fun `demo trip counts down to the end and buzzes at every turn`() {
        val steps = NavDemo.steps(russian = true)
        assertEquals(NavDemo.Turn.entries.toList(), steps.map { it.turn }.distinct())
        assertEquals("150 м", steps.first().notice.distance)
        assertEquals(0, steps.first().progress)
        assertNull(steps.first().next)
        assertEquals(NavDemo.Turn.LEFT, steps.last { it.turn == NavDemo.Turn.RIGHT }.next)
        assertNull(steps.last().next)
        assertEquals("15 м", steps.last().notice.distance)
        assertTrue(steps.last().progress >= NavigationVibrationTracker.ARRIVAL_PROGRESS_THRESHOLD)
        assertTrue(steps.zipWithNext().all { (a, b) -> b.notice.metresLeft < a.notice.metresLeft })

        val tracker = NavigationVibrationTracker()
        val cues = steps.mapIndexedNotNull { i, s -> tracker.onStep(s.notice.distance, s.notice.instruction, null, null, i * NavDemo.STEP_MS, progress = s.progress) }
        assertEquals(listOf(NavCue.RIGHT, NavCue.LEFT, NavCue.LEFT, NavCue.UTURN, NavCue.UTURN, NavCue.STRAIGHT, NavCue.STRAIGHT), cues)
        assertEquals(NavCue.ARRIVAL, tracker.onEnded())
    }
}
