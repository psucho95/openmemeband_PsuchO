package club.touchtech.openmemeband.protocol.features

/**
 * Decides when the map app on the hidden screen goes back to the phone: once its trip is over, or
 * once somebody opened it on the phone. A map app may take its notification away just because it's
 * in front, on whatever screen, so a notification that goes right after the move proves nothing;
 * then the app's foreground service, and last a picture that has stopped changing, decide.
 */
public class RouteGuard(private val startedAt: Long, private val onRoute: Boolean) {
    public enum class Place { HERE, ELSEWHERE, GONE, UNKNOWN }

    public enum class Verdict { KEEP, ENDED, MOVED }

    private var signalAt = -1L
    private var away = 0

    /** The app was seen on the hidden screen: until then, the task list may just read differently on this phone. */
    private var arrived = false

    /** [notice]: the trip's notification is up. [service]: the app has a foreground service. [stillMs]: how long the picture hasn't changed. */
    public fun check(now: Long, notice: Boolean, service: Boolean, place: Place, stillMs: Long): Verdict {
        if (place == Place.HERE) arrived = true
        away = if (place == Place.ELSEWHERE || place == Place.GONE) away + 1 else 0
        if (arrived && away >= AWAY_TIMES && now - startedAt > SETTLE_MS) return if (place == Place.GONE) Verdict.ENDED else Verdict.MOVED
        if (notice || service) {
            signalAt = now
            return Verdict.KEEP
        }
        // Started by hand with no trip: it stays until it's stopped by hand.
        if (signalAt < 0 && !onRoute) return Verdict.KEEP
        if (signalAt >= 0 && now - signalAt < QUIET_MS) return Verdict.KEEP
        val blind = signalAt < 0 || signalAt - startedAt < BLIND_MS
        return if (!blind || stillMs > STILL_MS) Verdict.ENDED else Verdict.KEEP
    }

    public companion object {
        private const val AWAY_TIMES = 2
        private const val SETTLE_MS = 8_000L
        private const val QUIET_MS = 12_000L
        private const val BLIND_MS = 15_000L
        private const val STILL_MS = 180_000L

        /** Where [app] is, from what `am stack list` prints, seen from the screen [display]. */
        public fun place(stacks: String, app: String, display: Int): Place {
            var on = -1
            var found = false
            var screens = false
            for (line in stacks.lines()) {
                DISPLAY.find(line)?.let {
                    on = it.groupValues[1].toInt()
                    screens = true
                }
                if ("$app/" in line) {
                    if (on == display) return Place.HERE
                    found = true
                }
            }
            return if (!screens) Place.UNKNOWN else if (found) Place.ELSEWHERE else Place.GONE
        }

        /** True when `dumpsys activity services` lists a foreground service. */
        public fun hasForegroundService(services: String): Boolean = "isForeground=true" in services

        private val DISPLAY = Regex("""displayId=(\d+)""")
    }
}
