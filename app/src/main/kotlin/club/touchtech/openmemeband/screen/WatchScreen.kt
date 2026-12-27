package club.touchtech.openmemeband.screen

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.SystemClock
import android.util.Base64
import club.touchtech.openmemeband.BuildConfig
import club.touchtech.openmemeband.R
import club.touchtech.openmemeband.data.BandConnection
import club.touchtech.openmemeband.diagnostics.LogBook
import club.touchtech.openmemeband.features.BandAppLink
import club.touchtech.openmemeband.features.MapsNavigation
import club.touchtech.openmemeband.protocol.features.PictureStream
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
) {
    enum class Stage { NO_SHIZUKU, NOT_RUNNING, NOT_ALLOWED, READY, STARTING, RUNNING }

    data class State(
        val stage: Stage = Stage.NO_SHIZUKU,
        val app: String = "",
        val density: Int = DENSITIES[1],
        val error: String? = null,
        /** The watch has the map page open. */
        val watching: Boolean = false,
        val pictures: Int = 0,
        val lost: Int = 0,
        val bytes: Int = 0,
        val tookMs: Long = 0,
        val picture: ByteArray? = null,
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    @Volatile private var service: IShellScreen? = null
    private var loop: Job? = null
    private var number = 0

    @Volatile private var waiting: Pair<Int, CompletableDeferred<JSONObject>>? = null
    @Volatile private var redraw = false
    @Volatile private var seenAt = 0L

    private val args = Shizuku.UserServiceArgs(ComponentName(BuildConfig.APPLICATION_ID, ShellScreen::class.java.name))
        .daemon(false).processNameSuffix("screen").debuggable(false).version(BuildConfig.VERSION_CODE)

    private val binding = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            if (binder == null || !binder.pingBinder()) return fail("Shizuku returned nothing")
            service = IShellScreen.Stub.asInterface(binder)
            if (_state.value.stage == Stage.STARTING) scope.launch(Dispatchers.IO) { begin() }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
            if (_state.value.stage == Stage.RUNNING) fail("The hidden screen's process ended")
        }
    }

    init {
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

    fun density(dpi: Int) = restartWith { it.copy(density = dpi) }

    private fun restartWith(change: (State) -> State) {
        val running = _state.value.stage == Stage.RUNNING
        if (running) stop()
        _state.update(change)
        if (running) start()
    }

    fun start() {
        refresh()
        if (_state.value.stage != Stage.READY) return
        _state.update { State(stage = Stage.STARTING, app = it.app, density = it.density) }
        LogBook.i("Hidden screen: starting")
        if (service?.asBinder()?.pingBinder() == true) {
            scope.launch(Dispatchers.IO) { begin() }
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
        waiting = null
        val was = _state.value.stage
        if (was == Stage.RUNNING || was == Stage.STARTING) {
            tell(false)
            val s = service
            scope.launch(Dispatchers.IO) { runCatching { s?.stop() } }
            LogBook.i("Hidden screen: stopped after ${_state.value.pictures} pictures, ${_state.value.lost} lost")
            _state.update { it.copy(stage = Stage.READY, watching = false, picture = null) }
        }
        refresh()
    }

    private fun fail(why: String) {
        LogBook.w("Hidden screen: $why")
        stop()
        _state.update { it.copy(error = why) }
    }

    private fun begin() {
        val s = service ?: return fail("Shizuku's service is gone")
        val now = _state.value
        val component = context.packageManager.getLaunchIntentForPackage(now.app)?.component ?: return fail("No map app")
        val error = runCatching { s.start(WIDTH, HEIGHT, now.density, component.flattenToString()) }.getOrElse { it.message ?: it.javaClass.simpleName }
        if (error != null) return fail(error)
        _state.update { it.copy(stage = Stage.RUNNING) }
        tell(true)
        link.open(MapsNavigation.NAV_APP)
        loop = scope.launch(Dispatchers.IO) { stream(s) }
    }

    /** The map page opens and closes with this. */
    private fun tell(on: Boolean) {
        link.send(MapsNavigation.NAV_APP, JSONObject().put("t", "map").put("on", if (on) 1 else 0).toString())
    }

    private suspend fun stream(s: IShellScreen) {
        val pace = PictureStream()
        var previewAt = 0L
        while (_state.value.stage == Stage.RUNNING) {
            // The page says every 3 s that it's open; one that went quiet was closed or the watch is out of reach.
            if (_state.value.watching && SystemClock.elapsedRealtime() - seenAt > GONE_MS) _state.update { it.copy(watching = false) }
            val watching = _state.value.watching && connection.isReady
            val now = System.currentTimeMillis()
            // Without the watch the phone's page still shows what happens on the hidden screen.
            if (!watching && now - previewAt < PREVIEW_MS) {
                delay(300)
                continue
            }
            val again = redraw || !watching
            redraw = false
            val picture = runCatching { s.frame(if (watching) pace.maxBytes else PREVIEW_BYTES, again) }.getOrElse {
                // A cancelled job isn't a failure of the screen.
                if (_state.value.stage == Stage.RUNNING) fail(it.message ?: it.javaClass.simpleName)
                return
            }
            if (picture.isEmpty()) {
                delay(250)
                continue
            }
            previewAt = now
            if (!watching) {
                _state.update { it.copy(picture = picture) }
                continue
            }
            val n = ++number
            val shown = CompletableDeferred<JSONObject>()
            waiting = n to shown
            val body = Base64.encodeToString(picture, Base64.NO_WRAP)
            PictureStream.messages(n, body, pace.pieceChars).forEach { link.send(MapsNavigation.NAV_APP, it) }
            val answer = withTimeoutOrNull(LOST_MS) { shown.await() }
            val arrived = answer?.optInt("ok") == 1
            val took = System.currentTimeMillis() - now
            if (arrived) {
                pace.onShown(picture.size, took)
            } else {
                if (answer != null) pace.onRefused() else pace.onLost()
                redraw = true
            }
            val error = when {
                arrived -> null
                answer != null -> context.getString(R.string.screen_refused, answer.optString("e"))
                else -> context.getString(R.string.screen_no_answer)
            }
            _state.update { it.copy(error = error, pictures = pace.delivered, lost = pace.lost, bytes = picture.size, tookMs = took, picture = picture) }
            if (pace.delivered % 20 == 1 || !arrived) {
                // From the watch: ms to write and show it, l when it never said "shown", e when it can't draw it.
                LogBook.i("Hidden screen: ${picture.size} bytes in pieces of ${pace.pieceChars}, ${if (arrived) "$took ms" else if (answer != null) "refused" else "lost"} ${answer ?: ""}")
            }
        }
    }

    /** Navigate's messages about the map page. False when it's none of ours. */
    fun onMessage(json: JSONObject): Boolean {
        when (json.optString("t")) {
            "hello" -> {
                if (_state.value.stage == Stage.RUNNING) tell(true)
                return false
            }
            "mv" -> {
                val on = json.optInt("on") == 1
                seenAt = SystemClock.elapsedRealtime()
                if (on && json.optInt("f") == 1) redraw = true
                _state.update { it.copy(watching = on) }
            }
            "ma" -> waiting?.let { (n, shown) -> if (json.optInt("n") == n) shown.complete(json) }
            "mt" -> touch { tap(json.optInt("x"), json.optInt("y")) }
            "ms" -> touch { swipe(json.optInt("x"), json.optInt("y"), json.optInt("x1"), json.optInt("y1"), json.optInt("d", 200).coerceIn(80, 1_000)) }
            else -> return false
        }
        return true
    }

    private fun touch(what: IShellScreen.() -> Unit) {
        val s = service ?: return
        if (_state.value.stage != Stage.RUNNING) return
        scope.launch(Dispatchers.IO) { runCatching { s.what() }.onFailure { LogBook.w("Touch failed", it) } }
    }

    fun report(): List<String> = _state.value.let { listOf("Hidden screen: ${it.stage}, watching ${it.watching}, ${it.pictures} pictures, ${it.lost} lost, last ${it.bytes} bytes in ${it.tookMs} ms${it.error?.let { e -> ", $e" } ?: ""}") }

    companion object {
        const val SHIZUKU = "moe.shizuku.privileged.api"
        private val APPS = listOf("ru.yandex.yandexmaps", "ru.yandex.yandexnavi")

        /** The Redmi Watch 6's screen, pixel for pixel. */
        private const val WIDTH = 432
        private const val HEIGHT = 514

        /** Dots per inch: more makes everything larger and shows less. */
        val DENSITIES = listOf(160, 200, 250)
        private const val START_TIMEOUT_MS = 15_000L
        private const val GONE_MS = 20_000L
        private const val LOST_MS = 9_000L
        private const val PREVIEW_MS = 1_500L
        private const val PREVIEW_BYTES = 40_000
    }
}
