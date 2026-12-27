package club.touchtech.openmemeband.protocol.features

import club.touchtech.openmemeband.protocol.features.RouteGuard.Place
import club.touchtech.openmemeband.protocol.features.RouteGuard.Verdict
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RouteGuardTest {
    private fun RouteGuard.at(s: Int, notice: Boolean = false, service: Boolean = false, place: Place = Place.HERE, still: Int = 0) =
        check(s * 1000L, notice, service, place, still * 1000L)

    @Test
    fun `ends once the notification has gone for good`() {
        val g = RouteGuard(0, true)
        for (s in 0..600 step 6) assertEquals(Verdict.KEEP, g.at(s, notice = true))
        assertEquals(Verdict.KEEP, g.at(606))
        assertEquals(Verdict.ENDED, g.at(613))
    }

    @Test
    fun `a notification that goes because of the move doesn't end the trip`() {
        val g = RouteGuard(0, true)
        g.at(1, notice = true)
        for (s in 6..900 step 6) assertEquals(Verdict.KEEP, g.at(s, still = 30))
        assertEquals(Verdict.ENDED, g.at(1000, still = 181))
    }

    @Test
    fun `the service alone keeps it, and its end ends it`() {
        val g = RouteGuard(0, true)
        for (s in 0..300 step 6) assertEquals(Verdict.KEEP, g.at(s, service = true, still = 400))
        assertEquals(Verdict.ENDED, g.at(315))
    }

    @Test
    fun `opened on the phone, closed, or started by hand`() {
        val never = RouteGuard(0, true)
        for (s in 0..60 step 5) assertEquals(Verdict.KEEP, never.at(s, notice = true, place = Place.GONE))
        val g = RouteGuard(0, true)
        g.at(1, notice = true)
        assertEquals(Verdict.KEEP, g.at(6, notice = true, place = Place.ELSEWHERE))
        assertEquals(Verdict.MOVED, g.at(12, notice = true, place = Place.ELSEWHERE))
        val h = RouteGuard(0, false)
        assertEquals(Verdict.KEEP, h.at(900, still = 800))
        h.at(906, place = Place.GONE)
        assertEquals(Verdict.ENDED, h.at(912, place = Place.GONE))
    }

    @Test
    fun `reads the task list`() {
        val s = """
            RootTask id=1 bounds=[0,0][1440,3200] displayId=0 userId=0
              taskId=1: com.miui.home/com.miui.home.launcher.Launcher bounds=[0,0][1440,3200] userId=0 visible=true
            RootTask id=88 bounds=[0,0][432,514] displayId=7 userId=0
              taskId=88: ru.yandex.yandexmaps/ru.yandex.yandexmaps.app.MapActivity bounds=[0,0][432,514] userId=0 visible=true
        """.trimIndent()
        assertEquals(Place.HERE, RouteGuard.place(s, "ru.yandex.yandexmaps", 7))
        assertEquals(Place.ELSEWHERE, RouteGuard.place(s, "ru.yandex.yandexmaps", 8))
        assertEquals(Place.GONE, RouteGuard.place(s, "ru.yandex.yandexnavi", 7))
        assertEquals(Place.UNKNOWN, RouteGuard.place("", "x", 7))
        assertTrue(RouteGuard.hasForegroundService("  isForeground=true foregroundId=2"))
    }
}
