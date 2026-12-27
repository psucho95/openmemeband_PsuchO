package club.touchtech.openmemeband.screen

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Base64
import club.touchtech.openmemeband.BuildConfig
import club.touchtech.openmemeband.R
import club.touchtech.openmemeband.data.BandConnection
import club.touchtech.openmemeband.diagnostics.LogBook
import club.touchtech.openmemeband.features.BandAppLink
import club.touchtech.openmemeband.features.MapsNavigation
import club.touchtech.openmemeband.protocol.features.PictureStream
import club.touchtech.openmemeband.protocol.features.RouteGuard
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import rikka.shizuku.Shizuku

/**
 * Yandex Maps itself on the watch: the app runs on a hidden screen the size of the watch's
 * ([ShellScreen], through Shizuku), and its pictures go to Navigate's map page one at a time, each
 * once the watch has shown the one before. Touches come back the same way.
 */
class WatchScreen(
    private val context: Context,
    private val link: BandAppLink,
    private val connection: BandConnection,
    private val scope: CoroutineScope,
) : BandAppLink.Handler {
    enum class Stage { NO_SHIZUKU, NOT_RUNNING, NOT_ALLOWED, READY, STARTING, RUNNING }

    data class State(
        val stage: Stage = Stage.NO_SHIZUKU,
        val app: String = "",
        val density: Int = DENSITIES[1],
        /** How much of the hidden screen's bottom stays off the watch, in dp: Yandex keeps its panel there. */
        val below: Int = BELOW,
        val error: String? = null,
        /** On a trip the watch gets the map; when off, it gets Navigate's directions. */
        val auto: Boolean = false,
        /** Drags on the watch move the map. */
        val pan: Boolean = false,
        /** A Yandex app is guiding right now. */
        val trip: Boolean = false,
        /** The watch has the map page open. */
        val watching: Boolean = false,
        val pictures: Int = 0,
        val lost: Int = 0,
        val bytes: Int = 0,
        val transferMs: Long = 0,
        val showMs: Long = 0,
        val perSecond: Float = 0f,
        val picture: ByteArray? = null,
    )

    private val saved = context.getSharedPreferences("watch_screen", Context.MODE_PRIVATE)
    private val _state = MutableStateFlow(State(auto = saved.getBoolean("map_on_trip", false), pan = saved.getBoolean("pan", false), density = saved.getInt("density", DENSITIES[1]), below = saved.getInt("below", BELOW)))
    val state: StateFlow<State> = _state.asStateFlow()

    @Volatile private var service: IShellScreen? = null
    private var loop: Job? = null
    private var guard: Job? = null
    private var opener: Job? = null

    /** Opening and closing the hidden screen, one after the other. */
    private val doors = Dispatchers.IO.limitedParallelism(1)

    /** Stopped by hand or failed: not again before the next trip. */
    @Volatile private var skip = false

    /** The map went back to the phone because somebody opened it there: only a dark phone screen brings it back. */
    @Volatile private var yielded = false
    @Volatile private var triedAt = 0L
    @Volatile private var endedAt = 0L
    @Volatile private var changedAt = 0L

    /** The phone's page is open and wants the picture too. */
    @Volatile var preview = false
    private var number = 0

    @Volatile private var redraw = false
    @Volatile private var seenAt = 0L

    private val args = Shizuku.UserServiceArgs(ComponentName(BuildConfig.APPLICATION_ID, ShellScreen::class.java.name))
        .daemon(false).processNameSuffix("screen").debuggable(false).version(BuildConfig.VERSION_CODE)

    private val binding = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            if (binder == null || !binder.pingBinder()) return fail("Shizuku returned nothing")
            service = IShellScreen.Stub.asInterface(binder)
            if (_state.value.stage == Stage.STARTING) scope.launch(doors) { begin() }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
            if (_state.value.stage == Stage.RUNNING) fail("The hidden screen's process ended")
        }
    }

    init {
        link.register(MAP_APP, this)
        runCatching {
            Shizuku.addBinderReceivedListenerSticky { refresh() }
            Shizuku.addBinderDeadListener { stop() }
            Shizuku.addRequestPermissionResultListener { _, _ -> refresh() }
        }.onFailure { LogBook.w("Shizuku listeners failed", it) }
    }

    fun apps(): List<String> = APPS.filter { context.packageManager.getLaunchIntentForPackage(it) != null }

    /** Looks again at what's missing; the page calls it each time it's shown. */
    fun refresh() {
        val now = _state.value
        if (now.stage == Stage.STARTING || now.stage == Stage.RUNNING) return
        val stage = when {
            runCatching { context.packageManager.getPackageInfo(SHIZUKU, 0) }.isFailure -> Stage.NO_SHIZUKU
            !runCatching { Shizuku.pingBinder() }.getOrDefault(false) -> Stage.NOT_RUNNING
            runCatching { Shizuku.checkSelfPermission() }.getOrDefault(PackageManager.PERMISSION_DENIED) != PackageManager.PERMISSION_GRANTED -> Stage.NOT_ALLOWED
            else -> Stage.READY
        }
        _state.update { it.copy(stage = stage, app = it.app.ifEmpty { apps().firstOrNull().orEmpty() }) }
    }

    fun allow() {
        runCatching { Shizuku.requestPermission(1) }.onFailure { e -> _state.update { it.copy(error = e.message) } }
    }

    fun choose(app: String) = restartWith { it.copy(app = app) }

    fun density(dpi: Int) {
        saved.edit().putInt("density", dpi).apply()
        _state.update { it.copy(density = dpi) }
        reshape()
    }

    /** Moves the bottom panel further off the watch, or back. */
    fun below(by: Int) {
        val dp = (_state.value.below + by).coerceIn(0, BELOW_MOST)
        saved.edit().putInt("below", dp).apply()
        _state.update { it.copy(below = dp) }
        reshape()
    }

    private fun State.belowPx() = below * density / 160

    private fun reshape() {
        val s = service ?: return
        val now = _state.value
        if (now.stage != Stage.RUNNING) return
        scope.launch(doors) {
            runCatching { s.shape(now.belowPx(), now.density) }.onFailure { LogBook.w("Hidden screen: shape failed", it) }
            redraw = true
        }
    }

    /** A flick down on the panel at the bottom of the hidden screen folds it. */
    fun fold() {
        val now = _state.value
        val bottom = HEIGHT + now.belowPx()
        val grip = FOLD_FROM * now.density / 160
        touch { swipe(WIDTH / 2, bottom - grip, WIDTH / 2, bottom - 4, 120) }
    }

    fun auto(on: Boolean) {
        saved.edit().putBoolean("map_on_trip", on).apply()
        skip = false
        _state.update { it.copy(auto = on) }
    }

    fun pan(on: Boolean) {
        saved.edit().putBoolean("pan", on).apply()
        _state.update { it.copy(pan = on) }
        if (_state.value.stage == Stage.RUNNING) tell(true)
    }

    /** By hand from the phone's page. */
    fun startNow() {
        skip = false
        yielded = false
        start()
    }

    fun stopNow() {
        skip = true
        stop()
    }

    /** What a map app's trip notification does. True when the map takes the trip, so there are no directions for it. */
    fun onMap(app: String, news: MapsNavigation.MapNews): Boolean {
        if (app !in APPS) return false
        if (news == MapsNavigation.MapNews.GONE) {
            _state.update { it.copy(trip = false) }
            // While the map is on the hidden screen the guard decides whether that was the end.
            if (!busy()) tripOver()
            return false
        }
        if (!_state.value.trip) _state.update { it.copy(trip = true) }
        if (busy()) return true
        // A step in the notification means Yandex isn't in front on the phone: it was left, or the phone's screen is off.
        if (news != MapsNavigation.MapNews.STEP || !_state.value.auto || skip) return false
        if (yielded && context.getSystemService(PowerManager::class.java).isInteractive) return false
        val now = SystemClock.elapsedRealtime()
        if (endedAt > 0 && now - endedAt < FALSE_END_MS) {
            // The trip went on after all. Starting over would only end the same way, so directions take it from here.
            LogBook.w("Hidden screen: the trip wasn't over")
            skip = true
            return false
        }
        if (triedAt > 0 && now - triedAt < RETRY_MS || !connection.isReady || link.installed(MAP_APP) == null) return false
        triedAt = now
        yielded = false
        _state.update { it.copy(app = app) }
        start()
        return busy()
    }

    private fun busy() = _state.value.stage == Stage.STARTING || _state.value.stage == Stage.RUNNING

    private fun tripOver() {
        skip = false
        yielded = false
    }

    private fun restartWith(change: (State) -> State) {
        val running = _state.value.stage == Stage.RUNNING
        if (running) stop()
        _state.update(change)
        if (running) start()
    }

    fun start() {
        refresh()
        if (_state.value.stage != Stage.READY) return
        _state.update { State(stage = Stage.STARTING, app = it.app, density = it.density, below = it.below, auto = it.auto, pan = it.pan, trip = it.trip) }
        LogBook.i("Hidden screen: starting")
        if (service?.asBinder()?.pingBinder() == true) {
            scope.launch(doors) { begin() }
        } else {
            runCatching { Shizuku.bindUserService(args, binding) }.onFailure { fail(it.message ?: it.javaClass.simpleName) }
        }
        scope.launch {
            delay(START_TIMEOUT_MS)
            if (_state.value.stage == Stage.STARTING) fail("Shizuku didn't start the hidden screen")
        }
    }

    fun stop() {
        loop?.cancel()
        loop = null
        guard?.cancel()
        guard = null
        opener?.cancel()
        opener = null
        val was = _state.value.stage
        if (was == Stage.RUNNING || was == Stage.STARTING) {
            tell(false)
            val s = service
            scope.launch(doors) { runCatching { s?.stop() } }
            LogBook.i("Hidden screen: stopped after ${_state.value.pictures} pictures, ${_state.value.lost} lost")
            _state.update { it.copy(stage = Stage.READY, watching = false, picture = null) }
        }
        refresh()
    }

    private fun fail(why: String) {
        LogBook.w("Hidden screen: $why")
        skip = true
        stop()
        _state.update { it.copy(error = why) }
    }

    private fun begin() {
        val s = service ?: return fail("Shizuku's service is gone")
        val now = _state.value
        val component = context.packageManager.getLaunchIntentForPackage(now.app)?.component ?: return fail("No map app")
        val error = runCatching { s.start(WIDTH, HEIGHT, now.belowPx(), now.density, component.flattenToString()) }.getOrElse { it.message ?: it.javaClass.simpleName }
        if (error != null) return fail(error)
        _state.update { it.copy(stage = Stage.RUNNING) }
        tell(true)
        // One request isn't always enough, as with Navigate.
        opener = scope.launch {
            repeat(OPEN_TRIES) {
                if (_state.value.watching) return@launch
                link.open(MAP_APP)
                delay(OPEN_WAIT_MS)
            }
        }
        changedAt = SystemClock.elapsedRealtime()
        loop = scope.launch(Dispatchers.IO) { stream(s) }
        guard = scope.launch(Dispatchers.IO) { watch(s, now.app, now.trip) }
    }

    /** Gives the map back to the phone once the trip is over, it's opened there, or the watch is gone. */
    private suspend fun watch(s: IShellScreen, app: String, onRoute: Boolean) {
        val rules = RouteGuard(SystemClock.elapsedRealtime(), onRoute)
        var lookedAt = SystemClock.elapsedRealtime()
        var before = ""
        var checks = 0
        while (_state.value.stage == Stage.RUNNING) {
            delay(CHECK_MS)
            checks++
            if (checks == 1 && onRoute) fold()
            if (checks == 3) runCatching { s.views(app) }.onSuccess { LogBook.i("Hidden screen: views at ${_state.value.density} dpi, ${_state.value.below} dp below\n$it") }
            val seen = runCatching { s.look(app) }.getOrDefault("")
            val now = SystemClock.elapsedRealtime()
            val notice = _state.value.trip
            if ("$seen $notice" != before) {
                before = "$seen $notice"
                LogBook.i("Hidden screen: map is $seen, trip notification $notice")
            }
            if (_state.value.watching || preview) lookedAt = now
            val place = RouteGuard.Place.entries.firstOrNull { it.name == seen.removeSuffix("+") } ?: RouteGuard.Place.UNKNOWN
            val verdict = rules.check(now, notice, seen.endsWith("+"), place, now - changedAt)
            if (verdict == RouteGuard.Verdict.KEEP && now - lookedAt < NO_WATCH_MS) continue
            LogBook.i("Hidden screen: closing, $verdict")
            // Not from inside this job: stop() cancels it.
            scope.launch {
                when {
                    verdict == RouteGuard.Verdict.ENDED -> {
                        endedAt = now
                        tripOver()
                    }
                    // Closed on the watch: directions for the rest of the trip. Opened on the phone, or out of reach: back later.
                    verdict == RouteGuard.Verdict.KEEP && connection.isReady -> skip = true
                    else -> yielded = true
                }
                stop()
            }
            return
        }
    }

    /** The map page opens and closes with this. */
    private fun tell(on: Boolean) {
        link.send(MAP_APP, JSONObject().put("t", "map").put("on", if (on) 1 else 0).put("p", if (_state.value.pan) 1 else 0).toString())
    }

    private suspend fun stream(s: IShellScreen) {
        val pace = PictureStream()
        var previewAt = 0L
        var rough = false
        val times = ArrayDeque<Long>()
        flights.clear()
        while (_state.value.stage == Stage.RUNNING) {
            // The page says every 3 s that it's open; one that went quiet was closed or the watch is out of reach.
            if (_state.value.watching && SystemClock.elapsedRealtime() - seenAt > GONE_MS) _state.update { it.copy(watching = false) }
            val watching = _state.value.watching && connection.isReady
            val now = System.currentTimeMillis()
            if (!watching) flights.clear()
            // Nobody is looking: no pictures are taken at all.
            if (!watching && !preview) {
                changedAt = SystemClock.elapsedRealtime()
                delay(300)
                continue
            }
            // Without the watch the phone's page still shows what happens on the hidden screen.
            if (!watching && now - previewAt < PREVIEW_MS) {
                delay(300)
                continue
            }
            if (watching && flights.isNotEmpty()) {
                // One picture may be on its way while the watch still draws the one before.
                val last = flights.last()
                val ok = withTimeoutOrNull(LOST_MS) {
                    last.got.await()
                    if (flights.size > 1) flights.first().shown.await()
                    true
                }
                if (ok == null) {
                    flights.clear()
                    pace.onLost()
                    redraw = true
                    _state.update { it.copy(lost = pace.lost, error = context.getString(R.string.screen_no_answer)) }
                    LogBook.i("Hidden screen: no answer to ${last.bytes} bytes in pieces of ${pace.pieceChars}")
                    continue
                }
                while (flights.firstOrNull()?.shown?.isCompleted == true) {
                    val f = flights.removeFirst()
                    val answer = f.shown.await()
                    landed(f, answer, pace, times)
                    if (answer.optInt("ok") != 1) redraw = true
                }
            }
            val again = redraw || !watching
            redraw = false
            val moving = runCatching { s.frame(if (watching) pace.maxBytes else PREVIEW_BYTES, again, watching && pace.small) }.getOrElse {
                // A cancelled job isn't a failure of the screen.
                if (_state.value.stage == Stage.RUNNING) fail(it.message ?: it.javaClass.simpleName)
                return
            }
            // Nothing moves any more: one sharp picture instead of the last quick one.
            val sharp = moving.isEmpty() && watching && rough && System.currentTimeMillis() - previewAt > STILL_MS
            val picture = if (sharp) runCatching { s.frame(pace.sharpBytes, true, false) }.getOrDefault(ByteArray(0)) else moving
            if (picture.isEmpty()) {
                delay(if (watching) POLL_MS else 250)
                continue
            }
            previewAt = System.currentTimeMillis()
            if (!sharp && (!again || !watching)) changedAt = SystemClock.elapsedRealtime()
            if (!watching) {
                _state.update { it.copy(picture = picture) }
                continue
            }
            rough = !sharp
            val flight = Flight(++number, picture.size, System.currentTimeMillis())
            flights.addLast(flight)
            // Shown on the phone's page too, but not faster than anyone can see there.
            if (preview) _state.update { it.copy(picture = picture) }
            PictureStream.messages(flight.n, Base64.encodeToString(picture, Base64.NO_WRAP), pace.pieceChars).forEach { link.send(MAP_APP, it) }
        }
    }

    /** A picture sent to the watch: [got] when all of it has arrived, [shown] when it's on the screen or can't be. */
    private class Flight(val n: Int, val bytes: Int, val sentAt: Long) {
        val got = CompletableDeferred<Long>()
        val shown = CompletableDeferred<JSONObject>()
    }

    private val flights = java.util.concurrent.ConcurrentLinkedDeque<Flight>()

    private suspend fun landed(f: Flight, answer: JSONObject, pace: PictureStream, times: ArrayDeque<Long>) {
        val now = System.currentTimeMillis()
        val transfer = f.got.await() - f.sentAt
        val show = answer.optLong("w")
        val ok = answer.optInt("ok") == 1
        if (ok) pace.onShown(f.bytes, transfer, show) else pace.onRefused()
        times.addLast(now)
        while (times.first() < now - RATE_OVER_MS) times.removeFirst()
        _state.update {
            it.copy(
                error = if (ok) null else context.getString(R.string.screen_refused, answer.optString("e")),
                pictures = pace.delivered, lost = pace.lost, bytes = f.bytes, transferMs = transfer, showMs = show,
                perSecond = times.size * 1000f / RATE_OVER_MS,
            )
        }
        if (pace.delivered % 40 == 1 || !ok) {
            LogBook.i("Hidden screen: ${f.bytes} bytes in pieces of ${pace.pieceChars}, $transfer ms to arrive, ${times.size} in ${RATE_OVER_MS / 1000} s, $answer")
        }
    }

    override fun onConnected() = tell(_state.value.stage == Stage.RUNNING)

    override fun onMessage(payload: ByteArray) {
        val json = runCatching { JSONObject(payload.decodeToString()) }.getOrNull() ?: return
        when (json.optString("t")) {
            "hello" -> tell(_state.value.stage == Stage.RUNNING)
            "bye" -> if (busy()) stopNow()
            "mv" -> {
                val on = json.optInt("on") == 1
                seenAt = SystemClock.elapsedRealtime()
                if (on && json.optInt("f") == 1) redraw = true
                _state.update { it.copy(watching = on) }
            }
            // mg: all of it is there. ma: it's on the screen; the first map app only says that.
            "mg", "ma" -> flights.firstOrNull { it.n == json.optInt("n") }?.let {
                it.got.complete(System.currentTimeMillis())
                if (json.optString("t") == "ma") it.shown.complete(json)
            }
            "mt" -> touch {
                val x = json.optInt("x")
                val y = json.optInt("y")
                val held = json.optInt("d")
                if (held > 450) swipe(x, y, x, y, held.coerceAtMost(1_500)) else tap(x, y)
            }
            "ms" -> if (_state.value.pan) touch { swipe(json.optInt("x"), json.optInt("y"), json.optInt("x1"), json.optInt("y1"), json.optInt("d", 200).coerceIn(80, 1_000)) }
        }
    }

    private fun touch(what: IShellScreen.() -> Unit) {
        val s = service ?: return
        if (_state.value.stage != Stage.RUNNING) return
        scope.launch(Dispatchers.IO) { runCatching { s.what() }.onFailure { LogBook.w("Touch failed", it) } }
    }

    fun report(): List<String> = _state.value.let { listOf("Hidden screen: ${it.stage}, watching ${it.watching}, ${it.pictures} pictures, ${it.lost} lost, last ${it.bytes} bytes, ${it.transferMs} ms to arrive, ${it.showMs} ms to show, ${it.perSecond} a second${it.error?.let { e -> ", $e" } ?: ""}") }

    companion object {
        const val SHIZUKU = "moe.shizuku.privileged.api"
        private val APPS = listOf("ru.yandex.yandexmaps", "ru.yandex.yandexnavi")

        /** The Redmi Watch 6's screen, pixel for pixel. */
        private const val WIDTH = 432
        private const val HEIGHT = 514

        /** Dots per inch: more makes everything larger and shows less. */
        val DENSITIES = listOf(160, 200, 250)
        private const val BELOW = 120
        private const val BELOW_MOST = 360
        const val BELOW_STEP = 40
        private const val FOLD_FROM = 60
        private const val START_TIMEOUT_MS = 15_000L
        const val MAP_APP = "club.touchtech.openmemeband.map"
        private const val OPEN_TRIES = 4
        private const val OPEN_WAIT_MS = 6_000L
        private const val FALSE_END_MS = 90_000L
        private const val CHECK_MS = 5_000L
        private const val RETRY_MS = 30_000L
        private const val NO_WATCH_MS = 60_000L
        private const val GONE_MS = 20_000L
        private const val LOST_MS = 5_000L
        private const val POLL_MS = 40L
        private const val STILL_MS = 350L
        private const val RATE_OVER_MS = 5_000L
        private const val PREVIEW_MS = 1_500L
        private const val PREVIEW_BYTES = 40_000
    }
}
