package club.touchtech.openmemeband.features

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.graphics.drawable.toDrawable
import androidx.core.graphics.scale
import club.touchtech.openmemeband.data.BandConnection
import club.touchtech.openmemeband.diagnostics.LogBook
import club.touchtech.openmemeband.protocol.features.NavCue
import club.touchtech.openmemeband.protocol.features.NavDemo
import club.touchtech.openmemeband.protocol.features.NavNotice
import club.touchtech.openmemeband.protocol.features.NavShape
import club.touchtech.openmemeband.protocol.features.NavigationVibrationTracker
import club.touchtech.openmemeband.protocol.features.TurnAhead
import club.touchtech.openmemeband.protocol.features.Vibration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * Turn-by-turn directions on the band: the navigation notification of Google Maps, or of another
 * map app ([MoreMaps]: Yandex, 2GIS, MAPS.ME and its relatives), sent to our
 * Navigate band app, which keeps the screen on while directions run.
 *
 * Maps has two layouts (bandapp/README.md):
 * - live update (Android 16+, seen on a test phone): the distance to the next step is the
 *   status-bar chip text, the instruction is the title, the arrival line is the sub-text, and
 *   progress/progressMax is how far along the trip is;
 * - older: distance in the title, road in the text, "13 min · 4.6 km · 11:55 ETA" in the sub-text.
 *
 * Either way the turn itself is only in the large icon, which goes over as a 1-bit bitmap the band
 * app draws with blocks. Nothing from these notifications is logged: place names are private.
 */
class MapsNavigation(
    private val context: Context,
    private val link: BandAppLink,
    private val connection: BandConnection,
    private val scope: CoroutineScope,
    private val settings: () -> FeatureState,
) : BandAppLink.Handler {

    /** What the phone card shows. */
    data class Status(
        val active: Boolean = false,
        val bandAppInstalled: Boolean = false,
        /** What the band is showing, while directions or the demo run. */
        val shown: Shown? = null,
        val demo: Boolean = false,
    )

    /** One step as the band shows it. [arrow] is the picture as [NavShape] rectangles. */
    data class Shown(val distance: String, val text: String, val arrival: String, val progress: Int, val arrow: String?, val next: String? = null, val level: TurnAhead.Level = TurnAhead.Level.FAR)

    private data class Step(
        val distance: String,
        val text: String,
        val eta: List<String>,
        val progress: Int,
        val iconKey: String?,
        /** Traffic ahead for each of Navigate's progress dots ("" where it flows normally); null if Maps gives none. */
        val traffic: List<String>? = null,
        /** True for Android 16+ live-update notifications where [text] is a maneuver instruction rather than a road name. */
        val isInstruction: Boolean = true,
        /** The turn after this one, when the map app shows it. */
        val next: Icon? = null,
        val level: TurnAhead.Level = TurnAhead.Level.FAR,
    )

    /**
     * A turn picture. [grid] is what every Navigate understands and what turn detection reads;
     * [rects] and [smallRects] are finer outlines ([NavShape]) for the large and the corner arrow.
     */
    private data class Icon(val key: String, val grid: String, val rects: String, val smallRects: String)

    /** Pictures by key, with their smooth shape, to answer the band app's `pic`. */
    private val icons = java.util.concurrent.ConcurrentHashMap<String, Pair<Icon, Bitmap>>()

    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status.asStateFlow()

    private val lock = Any()
    private var step: Step? = null
    private var icon: Icon? = null

    @Volatile private var navKey: String? = null

    /** Icon key the band app has had in this session, so the arrow goes once per turn. */
    private var iconSentKey: String? = null
    private var nextSentKey: String? = null

    /** A turn buzz sent while the band app was closed: it's played when the app is back, if still fresh. */
    private var missedCue = ""
    private var missedCueAt = 0L
    private var pending: Job? = null
    private var dirty = false
    private var lastSentAt = 0L
    private var lastUpdateAt = 0L

    /** The longest distance to the destination seen this trip, for apps that don't give the progress. */
    private var metresAtStart = -1.0

    /** When the band app was last heard from: tells whether opening it worked. */
    @Volatile private var heardAt = 0L
    private var opening: Job? = null
    private var demo: Job? = null
    private var lastSentJson: String? = null
    private val vibrationTracker = NavigationVibrationTracker()
    private val ahead = TurnAhead()

    /** The language chosen on the watch (build 1006), for the demo; the phone's until it says. */
    @Volatile private var russian = java.util.Locale.getDefault().language == "ru"

    private val layoutsSeen = java.util.Collections.synchronizedSet(HashSet<String>())
    private var updates = 0
    private var sends = 0
    private var iconsSent = 0
    private var pictures = 0
    private var vibrations = 0
    private var opens = 0
    private var liveUpdateLayout = 0
    private var olderLayout = 0

    init {
        link.register(NAV_APP, this)
        scope.launch { watchForFreezes() }
    }

    private val main = Handler(Looper.getMainLooper())

    /** The map app is in front on the phone: its notification is up but shows no step. */
    @Volatile private var inFront = false

    private val _frozen = MutableStateFlow(0L)

    /** When the phone last kept this app from running for a while, or 0: directions come late then, or not at all. */
    val frozen: StateFlow<Long> = _frozen.asStateFlow()

    /** Uptime doesn't count the phone's own sleep, so a long gap means this app alone was stopped. */
    private suspend fun watchForFreezes() {
        while (true) {
            val before = SystemClock.uptimeMillis()
            delay(FREEZE_CHECK_MS)
            val gap = SystemClock.uptimeMillis() - before - FREEZE_CHECK_MS
            if (gap > FREEZE_MS) {
                _frozen.value = System.currentTimeMillis()
                LogBook.w("The phone froze this app for ${gap / 1000} s${if (navKey != null) " during a trip" else ""}")
                rescan()
            }
        }
    }

    /**
     * Reads the notifications that are up right now. A trip can start, or end, without us hearing of it:
     * while the app was frozen or updated, or before notification access was connected.
     */
    fun rescan() {
        main.post {
            val listener = BandNotificationListener.active
            if (listener == null) {
                LogBook.w("Notification access isn't connected: asking for it")
                runCatching { NotificationListenerService.requestRebind(ComponentName(context, BandNotificationListener::class.java)) }
                return@post
            }
            val up = runCatching { listener.activeNotifications }.getOrNull() ?: return@post
            val key = navKey
            if (key != null && key != DEMO_KEY && up.none { it.key == key }) finish(key)
            up.filter { it.packageName == MAPS || MoreMaps.handles(it.packageName) }
                .forEach { sbn -> runCatching { onPosted(sbn) }.onFailure { LogBook.w("Navigation update failed", it) } }
        }
    }

    private fun bandApp() = link.installed(NAV_APP)

    /** True if this was a Maps navigation notification (handled here, not forwarded). */
    fun onPosted(sbn: StatusBarNotification): Boolean {
        if (MoreMaps.handles(sbn.packageName)) return onOtherMap(sbn)
        if (sbn.packageName != MAPS) return false
        val n = sbn.notification
        val e = n.extras
        logLayout(sbn)
        val title = e.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty().trim()
        val text = e.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty().trim()
        val sub = e.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString().orEmpty().replace(' ', ' ').trim()
        val chip = e.getCharSequence(EXTRA_CHIP)?.toString().orEmpty().trim()
        val dotted = sub.split('·').map { it.trim() }.filter { it.isNotEmpty() }

        val isNav = n.category == Notification.CATEGORY_NAVIGATION || dotted.size >= 3
        if (!isNav || (title.isEmpty() && text.isEmpty())) return false
        if (!settings().navOn) return true // directions stay off the band (and out of the notification feed)

        lastStep = sbn
        val isInstruction = text.isEmpty()
        val parsed = if (isInstruction) {
            liveUpdateLayout++
            val (lead, rest) = leadingDistance(title)
            Triple(chip.ifEmpty { lead }, if (chip.isEmpty() && lead.isNotEmpty()) rest else title, listOfNotNull(sub.ifEmpty { null }))
        } else {
            olderLayout++
            Triple(title, text, if (dotted.size >= 2) dotted else listOfNotNull(sub.ifEmpty { null }))
        }
        val max = e.getInt(Notification.EXTRA_PROGRESS_MAX, 0)
        val progress = if (max > 0) (e.getInt(Notification.EXTRA_PROGRESS, 0) * 100 / max).coerceIn(0, 100) else -1

        val ic = runCatching { renderIcon(n) }.onFailure { LogBook.w("Navigation icon failed", it) }.getOrNull()
        val trafficData = runCatching { traffic(e) }.getOrNull()
        return onStep(sbn.key, { logProgressBar(e, n.actions?.size ?: 0) }, Step(parsed.first, parsed.second, parsed.third, progress, null, trafficData, isInstruction), ic)
    }

    /** Yandex, 2GIS, MAPS.ME and others ([MoreMaps]). True if it was a navigation notification. */
    private fun onOtherMap(sbn: StatusBarNotification): Boolean {
        if (!sbn.isOngoing) return false
        val reading = MoreMaps.read(context, sbn)
        logLayout(sbn)
        val isNav = reading != null || sbn.notification.category == Notification.CATEGORY_NAVIGATION
        if (!isNav) return false
        if (reading == null) inFront = true
        if (reading == null || !settings().navOn) return true
        lastStep = sbn
        val notice = reading.notice
        val ic = reading.arrow?.let { d -> runCatching { renderIcon(d) }.onFailure { LogBook.w("Navigation icon failed", it) }.getOrNull() }
        val next = reading.next?.let { d -> runCatching { renderIcon(d) }.getOrNull() }
        val approach = NavNotice.isApproach(notice.instruction)
        val left = if (approach) NavNotice.metres(notice.distance) else notice.metresLeft
        val progress = synchronized(lock) {
            if (navKey == null) metresAtStart = -1.0
            if (left > metresAtStart) metresAtStart = left
            NavNotice.progress(metresAtStart, left)
        }
        return onStep(sbn.key, {}, Step(notice.distance, notice.instruction, notice.arrival, progress, null, next = next), ic)
    }

    /** Takes over a parsed step: shows it on the phone card and sends it to the band. */
    private fun onStep(key: String, onStarting: () -> Unit, read: Step, ic: Icon?): Boolean {
        val now = System.currentTimeMillis()
        val installed = bandApp() != null
        val shown: Shown
        synchronized(lock) {
            // Real directions end the demo at once.
            if (navKey == DEMO_KEY && key != DEMO_KEY) {
                demo?.cancel()
                demo = null
                navKey = null
            }
            // Two apps navigating at once: the first one keeps the band until it goes quiet.
            if (navKey != null && navKey != key && now - lastUpdateAt < OTHER_APP_QUIET_MS) return true
            if (navKey != null && navKey != key) navKey = null
            // Nothing for so long: the end of the last trip was missed, this is another one.
            if (navKey == key && key != DEMO_KEY && now - lastUpdateAt > OLD_TRIP_MS) navKey = null
            lastUpdateAt = now
            if (ic != null) icon = ic
            if (navKey == null) ahead.reset()
            val level = if (key == DEMO_KEY) read.level else ahead.update(NavNotice.metres(read.distance), read.text, now)
            val next = read.copy(iconKey = ic?.key ?: icon?.key, level = level)
            updates++
            val starting = navKey == null
            if (starting) onStarting()
            navKey = key
            val left = inFront
            inFront = false
            // The map app was just left on the phone, as at the start of a trip: the band's turn, if it isn't on already.
            if (left && !starting && opening?.isActive != true && now - heardAt > QUIET_APP_MS) {
                LogBook.i("The map app was left: opening the band app")
                openLocked(now)
            }
            if (next == step) return true
            val turnNews = next.text != step?.text || next.level > (step?.level ?: TurnAhead.Level.FAR)
            step = next
            if (starting) {
                iconSentKey = null
                nextSentKey = null
                lastSentJson = null
                vibrationTracker.reset()
                LogBook.i("Navigation started")
                openLocked(now)
            } else if (turnNews && bandAppClosed(now)) {
                // Closed on the band meanwhile: bring it back for the turn.
                LogBook.i("The band app is closed: opening it for the turn")
                openLocked(now)
            }
            if (installed) scheduleLocked()
            shown = Shown(next.distance, next.text, next.eta.joinToString(" · "), next.progress, icon?.rects, next.next?.smallRects, next.level)
        }
        _status.value = Status(active = true, bandAppInstalled = installed, shown = shown, demo = key == DEMO_KEY)
        return true
    }

    /**
     * Opens Navigate for the trip that just started, so nobody has to open it on the band. One
     * request isn't enough: the band may be out of reach at that moment, or its app list not read
     * yet. Tries again until the app answers. An app closed on the band during the trip comes back
     * the same way at the next turn. Caller holds [lock].
     */
    private fun openLocked(startedAt: Long) {
        opening?.cancel()
        opening = scope.launch {
            var tries = 0
            while (tries < OPEN_TRIES && navKey != null && heardAt < startedAt) {
                val wanted = settings().navAutoOpen || navKey == DEMO_KEY
                if (wanted && connection.isReady && bandApp() != null && link.open(NAV_APP)) {
                    tries++
                    opens++
                    LogBook.i("Opening the band app, try $tries")
                    delay(OPEN_WAIT_MS)
                } else {
                    delay(OPEN_POLL_MS)
                }
            }
            // The band app list may have come after the first steps.
            synchronized(lock) { if (navKey != null && bandApp() != null) scheduleLocked() }
        }
    }

    /** True when Navigate has stopped saying it's there (`alive`, about every 9 s, since build 1003). Caller holds [lock]. */
    private fun bandAppClosed(now: Long): Boolean =
        opening?.isActive != true && heardAt > 0 && now - heardAt > ALIVE_MS && (bandApp()?.versionCode ?: 0) >= ALIVE_APP_MIN_VERSION

    /** Starts the demo trip, or stops it when it's running. Real directions are never interrupted. */
    fun toggleDemo() {
        synchronized(lock) {
            if (demo != null) {
                demo?.cancel()
                demo = null
            } else {
                if (navKey != null) return
                demo = scope.launch {
                    val ru = NavDemo.steps(russian = true)
                    val en = NavDemo.steps(russian = false)
                    for (i in ru.indices) {
                        val s = if (russian) ru[i] else en[i]
                        onStep(DEMO_KEY, {}, Step(s.notice.distance, s.notice.instruction, s.notice.arrival, s.progress, null, next = s.next?.let { renderIcon(demoArrow(it)) }, level = s.level), renderIcon(demoArrow(s.turn)))
                        delay(NavDemo.STEP_MS)
                    }
                    synchronized(lock) { demo = null }
                    finish(DEMO_KEY)
                }
                return
            }
        }
        finish(DEMO_KEY)
    }

    private fun demoArrow(turn: NavDemo.Turn): Drawable {
        val bmp = Bitmap.createBitmap(ICON_PX, ICON_PX, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.scale(ICON_PX / 144f, ICON_PX / 144f)
        val line = Path()
        val head = Path()
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            strokeWidth = 20f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            style = Paint.Style.STROKE
        }
        when (turn) {
            NavDemo.Turn.RIGHT, NavDemo.Turn.LEFT -> {
                if (turn == NavDemo.Turn.LEFT) canvas.scale(-1f, 1f, 72f, 0f)
                line.moveTo(40f, 130f)
                line.lineTo(40f, 56f)
                line.lineTo(90f, 56f)
                head.moveTo(88f, 20f)
                head.lineTo(134f, 56f)
                head.lineTo(88f, 92f)
            }
            NavDemo.Turn.UTURN -> {
                line.moveTo(104f, 130f)
                line.lineTo(104f, 50f)
                line.arcTo(RectF(40f, 18f, 104f, 82f), 0f, -180f)
                line.lineTo(40f, 86f)
                head.moveTo(6f, 84f)
                head.lineTo(40f, 130f)
                head.lineTo(74f, 84f)
            }
            NavDemo.Turn.FINISH -> {
                line.moveTo(36f, 134f)
                line.lineTo(36f, 16f)
                head.moveTo(36f, 14f)
                head.lineTo(126f, 46f)
                head.lineTo(36f, 80f)
            }
        }
        canvas.drawPath(line, paint)
        paint.style = Paint.Style.FILL
        head.close()
        canvas.drawPath(head, paint)
        return bmp.toDrawable(context.resources)
    }

    fun onRemoved(sbn: StatusBarNotification) {
        if (sbn.packageName != MAPS && !MoreMaps.handles(sbn.packageName)) return
        finish(sbn.key)
    }

    /** The last notification of this trip that showed a step: with the map app in front it has no button. */
    @Volatile private var lastStep: StatusBarNotification? = null

    /** The watch asks to end the trip: in the map app itself, so it's over on the phone too. */
    private fun endTrip() {
        val key = navKey
        if (key == DEMO_KEY) return toggleDemo()
        main.post {
            val now = runCatching { BandNotificationListener.active?.activeNotifications?.firstOrNull { it.key == key } }.getOrNull()
            val pressed = key != null && listOfNotNull(now, lastStep?.takeIf { it.key == key }).any { EndTrip.press(context, it.notification) }
            scope.launch {
                if (pressed) {
                    val until = System.currentTimeMillis() + END_WAIT_MS
                    while (navKey == key && System.currentTimeMillis() < until) delay(200)
                }
                if (!pressed || navKey == key) {
                    LogBook.w("Ending the trip from the band: ${if (pressed) "pressed, but it goes on" else "no button"}")
                    link.send(NAV_APP, JSONObject().put("t", "stopno").toString())
                }
            }
        }
    }

    /** The trip shown under [key] is over. */
    private fun finish(key: String) {
        val installed = bandApp() != null
        synchronized(lock) {
            if (key != navKey) return
            opening?.cancel()
            opening = null
            navKey = null
            step = null
            dirty = false
            pending?.cancel()
            pending = null
            LogBook.i("Navigation ended after $updates updates ($liveUpdateLayout live-update layout, $olderLayout older layout)")
            val canControlBandVib = bandAppSupportsVibrationControl()
            val cue = if (canControlBandVib) {
                vibrationTracker.onEnded()?.takeIf { settings().navVibration }
            } else {
                vibrationTracker.reset()
                null
            }
            if (installed) {
                val usePhoneVib = supportsCustomVibration()
                val endMsg = JSONObject().put("t", "end")
                if (canControlBandVib) endMsg.put("v", if (cue != null && !usePhoneVib) cue.code else "")
                if (link.send(NAV_APP, endMsg.toString()) && cue != null) {
                    if (usePhoneVib) {
                        if (connection.send(Vibration.play(cue.durationsMs), "navigation arrival vibration", quiet = true)) {
                            vibrations++
                        }
                    } else {
                        vibrations++
                    }
                }
            }
        }
        _status.value = Status(active = false, bandAppInstalled = installed)
    }

    override fun onConnected() {
        heardAt = System.currentTimeMillis()
        synchronized(lock) {
            iconSentKey = null
            nextSentKey = null
            lastSentJson = null
        }
        sendClock()
        sendNow(allowVibration = false)
    }

    /**
     * The phone's UTC offset and 12/24-hour setting, so Navigate's clock matches the phone's
     * without relying on the band app's own time zone.
     */
    private fun sendClock() {
        val offsetMin = java.util.TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 60_000
        val h24 = android.text.format.DateFormat.is24HourFormat(context)
        link.send(NAV_APP, JSONObject().put("t", "clock").put("o", offsetMin).put("h24", h24).toString())
    }

    override fun onMessage(payload: ByteArray) {
        // Navigate only sends its own state, never the directions back.
        heardAt = System.currentTimeMillis()
        val json = runCatching { JSONObject(payload.decodeToString()) }.getOrNull() ?: return
        when (json.optString("t")) {
            "set" -> applyWatchSettings(json)
            "hello" -> {
                applyWatchSettings(json)
                synchronized(lock) {
                    iconSentKey = null
                    nextSentKey = null
                    lastSentJson = null
                }
                sendClock()
                sendNow(allowVibration = false)
                if (navKey == null) rescan()
            }
            "pic" -> runCatching { sendPicture(json.optString("k"), json.optString("s")) }.onFailure { LogBook.w("Turn picture failed", it) }
            "stop" -> endTrip()
            "need" -> {
                synchronized(lock) {
                    iconSentKey = null
                    nextSentKey = null
                    lastSentJson = null
                }
                sendNow(allowVibration = false)
            }
        }
    }

    /** `early` and `lang` from the watch's own settings; older apps don't send them. */
    private fun applyWatchSettings(json: JSONObject) {
        if (json.has("early")) synchronized(lock) { ahead.early = json.optInt("early", 1) != 0 }
        if (json.has("lang")) russian = json.optString("lang") == "ru"
    }

    /** At most one send per [MIN_GAP_MS]; Maps re-posts the notification every second or so. Caller holds [lock]. */
    private fun scheduleLocked() {
        dirty = true
        if (pending?.isActive == true) return
        val wait = (lastSentAt + MIN_GAP_MS - System.currentTimeMillis()).coerceAtLeast(0)
        pending = scope.launch {
            delay(wait)
            runScheduledSend()
        }
    }

    private fun runScheduledSend() {
        sendNow(allowVibration = true)
        synchronized(lock) {
            pending = null
            if (dirty && navKey != null) scheduleLocked()
        }
    }

    private fun sendNow(allowVibration: Boolean = true) {
        synchronized(lock) {
            if (allowVibration) {
                dirty = false
                if (navKey == null) return
            }
            val s = step
            if (s == null) {
                link.send(NAV_APP, JSONObject().put("t", "idle").toString())
                return
            }
            val msg = JSONObject()
                .put("t", "nav")
                .put("d", s.distance)
                .put("i", s.text)
                .put("e", JSONArray(s.eta))
                .put("p", s.progress)
                .put("k", s.iconKey ?: "")
                .put("nk", s.next?.key ?: "")
                .put("c", s.level.ordinal)
            s.traffic?.let { msg.put("tc", JSONArray(it)) }
            val ic = icon
            val grid = ic?.takeIf { it.key == s.iconKey }?.grid
            val withIcon = grid != null && ic.key != iconSentKey
            val nextNow = s.next?.takeIf { it.key != nextSentKey }
            val core = msg.toString()
            val canControlBandVib = bandAppSupportsVibrationControl()
            val usePhoneVib = supportsCustomVibration()

            if (!allowVibration || !canControlBandVib) {
                val missed = missedCue.takeIf { System.currentTimeMillis() - missedCueAt < MISSED_CUE_MS }.orEmpty()
                if (!withIcon && nextNow == null && missed.isEmpty() && core == lastSentJson) return
                putPictures(msg, ic.takeIf { withIcon }, nextNow)
                if (canControlBandVib) msg.put("v", missed)
                if (link.send(NAV_APP, msg.toString())) {
                    sends++
                    lastSentAt = System.currentTimeMillis()
                    lastSentJson = core
                    missedCue = ""
                    nextNow?.let { nextSentKey = it.key }
                    if (withIcon) {
                        iconSentKey = ic.key
                        iconsSent++
                    }
                }
                return
            }

            val decision = vibrationTracker.evaluateStep(
                distance = s.distance,
                instruction = s.text,
                iconKey = s.iconKey,
                iconGrid = grid,
                nowMs = System.currentTimeMillis(),
                isInstruction = s.isInstruction,
                progress = s.progress,
                close = s.level != TurnAhead.Level.FAR,
            )
            if (decision.deferred) dirty = true
            val vibEnabled = settings().navVibration
            val cue = decision.cue?.takeIf { vibEnabled }
            val bandVibCode = if (cue != null && !usePhoneVib) cue.code else ""
            val needScreenSend = withIcon || nextNow != null || bandVibCode.isNotEmpty() || core != lastSentJson

            if (needScreenSend) {
                putPictures(msg, ic.takeIf { withIcon }, nextNow)
                msg.put("v", bandVibCode)
                if (!link.send(NAV_APP, msg.toString())) return
                nextNow?.let { nextSentKey = it.key }
                if (bandVibCode.isNotEmpty() && (opening?.isActive == true || bandAppClosed(System.currentTimeMillis()))) {
                    missedCue = bandVibCode
                    missedCueAt = System.currentTimeMillis()
                }
                sends++
                lastSentAt = System.currentTimeMillis()
                lastSentJson = core
                if (withIcon) {
                    iconSentKey = ic.key
                    iconsSent++
                }
            }

            if (cue != null) {
                if (usePhoneVib) {
                    if (connection.send(Vibration.play(cue.durationsMs), "navigation vibration", quiet = true)) {
                        vibrations++
                        vibrationTracker.commitStep(decision, vibrated = true)
                    }
                } else {
                    vibrations++
                    vibrationTracker.commitStep(decision, vibrated = true)
                }
            } else {
                vibrationTracker.commitStep(decision, vibrated = false)
            }
        }
    }

    /** Navigate for the Redmi Watch 6 draws finer outlines than the 32 x 32 grid others know. */
    private fun putPictures(msg: JSONObject, now: Icon?, next: Icon?) {
        val fine = (bandApp()?.versionCode ?: 0) >= FINE_APP_MIN_VERSION
        now?.let { if (fine) msg.put("r", it.rects) else msg.put("g", it.grid) }
        next?.let { if (fine) msg.put("nr", it.smallRects) else msg.put("ng", it.grid) }
    }

    /**
     * The band app asks for a smooth picture it hasn't saved yet: [key] in one of [PICTURE_STYLES].
     * It writes the PNG to a file and shows that; a data URI froze the Band 10.
     */
    private fun sendPicture(key: String, style: String) {
        val shape = icons[key]?.second ?: return
        val (color, size) = PICTURE_STYLES[style] ?: return
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply { colorFilter = PorterDuffColorFilter(color, PorterDuff.Mode.SRC_IN) }
        Canvas(bmp).drawBitmap(shape, null, RectF(0f, 0f, size.toFloat(), size.toFloat()), paint)
        val png = java.io.ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        bmp.recycle()
        val body = android.util.Base64.encodeToString(png, android.util.Base64.NO_WRAP)
        fun message(part: String) = JSONObject().put("t", "pic").put("k", key).put("s", style).put("b", part)
        val sent = if ((bandApp()?.versionCode ?: 0) >= PIECES_APP_MIN_VERSION) {
            val parts = body.chunked(PIECE_CHARS)
            parts.withIndex().all { (i, part) -> link.send(NAV_APP, message(part).put("i", i).put("c", parts.size).toString()) }
        } else {
            link.send(NAV_APP, message(body).toString())
        }
        if (sent) pictures++
    }

    /** Plays [cue] on the band right now so the user can feel each turn pattern from settings. */
    fun previewVibration(cue: NavCue): Boolean {
        if (!connection.isReady || !supportsCustomVibration()) return false
        return connection.send(Vibration.play(cue.durationsMs), "preview navigation vibration", quiet = true)
    }

    /** Only bands that explicitly advertise VIBRATE_MODE (0x800) use 2/59; others fall back to band-side vibrator. */
    private fun supportsCustomVibration(): Boolean =
        connection.capabilities.value?.vibrationPatterns == true

    /** Navigate >= 0.9.0 (build 14) honours the `v` field; older builds fire their own legacy short tick. */
    private fun bandAppSupportsVibrationControl(): Boolean =
        (bandApp()?.versionCode ?: 0) >= VIBRATION_APP_MIN_VERSION

    /**
     * The large icon as a [GRID]×[GRID] 1-bit picture ([GRID] rows of [GRID]/4 hex digits) and a
     * key. The band app draws it with blocks: a PNG sent as a data URI froze the band.
     */
    private fun renderIcon(n: Notification): Icon? {
        val drawable = n.getLargeIcon()?.loadDrawable(context) ?: return null
        return renderIcon(drawable)
    }

    /** [drawable] centred in the square, keeping its shape: Yandex's arrows are taller than wide. */
    private fun renderIcon(drawable: Drawable): Icon {
        val bmp = Bitmap.createBitmap(ICON_PX, ICON_PX, Bitmap.Config.ARGB_8888)
        val iw = drawable.intrinsicWidth.takeIf { it > 0 } ?: 1
        val ih = drawable.intrinsicHeight.takeIf { it > 0 } ?: 1
        val side = maxOf(iw, ih)
        val w = ICON_PX * iw / side
        val h = ICON_PX * ih / side
        drawable.setBounds((ICON_PX - w) / 2, (ICON_PX - h) / 2, (ICON_PX + w) / 2, (ICON_PX + h) / 2)
        drawable.draw(Canvas(bmp))
        val px = IntArray(ICON_PX * ICON_PX)
        bmp.getPixels(px, 0, ICON_PX, 0, 0, ICON_PX, ICON_PX)
        bmp.recycle()

        val grid = StringBuilder()
        val cell = ICON_PX / GRID
        for (gy in 0 until GRID) {
            var row = 0L
            for (gx in 0 until GRID) {
                var on = 0
                for (y in gy * cell until (gy + 1) * cell) for (x in gx * cell until (gx + 1) * cell) {
                    if (Color.alpha(px[y * ICON_PX + x]) > 127) on++
                }
                row = (row shl 1) or (if (on * 2 >= cell * cell) 1L else 0L)
            }
            grid.append(row.toString(16).padStart(GRID / 4, '0'))
        }
        val g = grid.toString()
        val key = Integer.toHexString(g.hashCode())
        icons[key]?.let { return it.first }
        val shape = smoothShape(drawable, w, h)
        val made = Icon(key, g, NavShape.rects(alphaOf(shape, PICTURE_PX), PICTURE_PX, 2), NavShape.rects(alphaOf(shape, SMALL_PX), SMALL_PX, 1))
        if (icons.size >= PICTURES_KEPT) icons.clear()
        icons[key] = made to shape
        return made
    }

    /** [drawable] large and smooth, with its empty margins cut off so the arrow fills the square. */
    private fun smoothShape(drawable: Drawable, w: Int, h: Int): Bitmap {
        val scale = 3
        val side = ICON_PX * scale
        val big = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
        drawable.setBounds((side - w * scale) / 2, (side - h * scale) / 2, (side + w * scale) / 2, (side + h * scale) / 2)
        drawable.draw(Canvas(big))
        val px = IntArray(side * side)
        big.getPixels(px, 0, side, 0, 0, side, side)
        var left = side
        var top = side
        var right = -1
        var bottom = -1
        for (y in 0 until side) {
            for (x in 0 until side) {
                if (Color.alpha(px[y * side + x]) > 40) {
                    left = minOf(left, x)
                    right = maxOf(right, x)
                    top = minOf(top, y)
                    bottom = maxOf(bottom, y)
                }
            }
        }
        if (right < 0) return big
        val out = Bitmap.createBitmap(PICTURE_PX, PICTURE_PX, Bitmap.Config.ARGB_8888)
        val room = PICTURE_PX - 2 * PICTURE_MARGIN
        val k = room.toFloat() / maxOf(right - left + 1, bottom - top + 1)
        val dw = (right - left + 1) * k
        val dh = (bottom - top + 1) * k
        val x = (PICTURE_PX - dw) / 2
        val y = (PICTURE_PX - dh) / 2
        Canvas(out).drawBitmap(big, Rect(left, top, right + 1, bottom + 1), RectF(x, y, x + dw, y + dh), Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
        big.recycle()
        return out
    }

    private fun alphaOf(shape: Bitmap, size: Int): IntArray {
        val scaled = if (shape.width == size) shape else shape.scale(size, size)
        val px = IntArray(size * size)
        scaled.getPixels(px, 0, size, 0, 0, size, size)
        if (scaled !== shape) scaled.recycle()
        return IntArray(px.size) { Color.alpha(px[it]) }
    }

    /** "300 m Turn left" → ("300 m", "Turn left"), for when the chip is empty. */
    private fun leadingDistance(s: String): Pair<String, String> {
        val m = LEADING_DISTANCE.find(s) ?: return "" to s
        return m.value.trim().trimEnd('·', '-', '–', ',').trim() to s.substring(m.range.last + 1).trim()
    }

    /**
     * The live update's progress bar is split into segments coloured by traffic (the user saw
     * yellow and red). For each of Navigate's [DOTS] progress dots: the colour of the segment
     * under it, or "" where it's the bar's usual colour (the one covering most of the trip).
     * Null when there are no segments or they're all one colour.
     */
    private fun traffic(e: android.os.Bundle): List<String>? {
        @Suppress("DEPRECATION")
        val list = e.get("android.progressSegments") as? List<*> ?: return null
        val segs = list.mapNotNull { item ->
            val b = item as? android.os.Bundle ?: return@mapNotNull null
            fun int(part: String): Int? = b.keySet().firstOrNull { it.contains(part, ignoreCase = true) }?.let { k ->
                @Suppress("DEPRECATION")
                b.get(k) as? Int
            }
            val length = int("length") ?: return@mapNotNull null
            val color = int("color") ?: return@mapNotNull null
            if (length > 0) length to color else null
        }
        if (segs.size < 2) return null
        val usual = segs.groupBy { it.second }.maxBy { (_, s) -> s.sumOf { it.first } }.key
        if (segs.all { it.second == usual }) return null
        val total = segs.sumOf { it.first }.toDouble()
        return List(DOTS) { i ->
            val at = (i + 0.5) / DOTS * total
            var end = 0.0
            val seg = segs.firstOrNull { end += it.first; at < end } ?: segs.last()
            if (seg.second == usual) "" else String.format(java.util.Locale.ROOT, "#%06x", seg.second and 0xffffff)
        }
    }

    /**
     * Once per trip: the shape of the live update's progress bar (Android 16 ProgressStyle), to
     * learn what Maps puts there. Only numbers: how many segments and points, their lengths,
     * positions and colours. Never places or text.
     */
    private fun logProgressBar(e: android.os.Bundle, actions: Int) {
        fun describe(key: String): String {
            @Suppress("DEPRECATION")
            val list = e.get(key) as? List<*> ?: return "none"
            val items = list.take(12).joinToString(",") { item ->
                val b = item as? android.os.Bundle ?: return@joinToString "?"
                b.keySet().sorted().joinToString("/") { k ->
                    @Suppress("DEPRECATION")
                    when (val v = b.get(k)) {
                        is Int -> if (k.contains("color", ignoreCase = true)) "$k=#" + Integer.toHexString(v) else "$k=$v"
                        is Number, is Boolean -> "$k=$v"
                        else -> k
                    }
                }
            }
            return "${list.size} [$items]"
        }
        val max = e.getInt(Notification.EXTRA_PROGRESS_MAX, 0)
        LogBook.i("Maps progress bar: max $max, segments ${describe("android.progressSegments")}, points ${describe("android.progressPoints")}, tracker icon ${e.containsKey("android.progressTrackerIcon")}, $actions actions")
    }

    /** Once per kind of Maps notification: its fields and their types, never values or text. */
    private fun logLayout(sbn: StatusBarNotification) {
        val n = sbn.notification
        val e = n.extras
        val fields = e.keySet().sorted().joinToString(" ") { k ->
            @Suppress("DEPRECATION")
            val v = e.get(k)
            if (v is CharSequence) "$k(${if (v.isEmpty()) "empty" else "text"})" else "$k:${v?.javaClass?.simpleName ?: "null"}"
        }
        val layout = "ongoing=${sbn.isOngoing} category=${n.category} channel=${n.channelId} $fields"
        if (layoutsSeen.add(layout)) LogBook.i("Maps notification layout: $layout")
    }

    fun onBandAppsChanged() {
        val had = _status.value.bandAppInstalled
        _status.value = _status.value.copy(bandAppInstalled = bandApp() != null)
        // It may have said hello before we could answer.
        if (!had && bandApp() != null && System.currentTimeMillis() - heardAt < ALIVE_MS) onConnected()
    }

    fun report(): List<String> = listOf(
        "Navigation: ${if (navKey != null) "active" else "idle"}, band app ${if (bandApp() != null) "installed" else "not installed"}, " +
            "$updates updates ($liveUpdateLayout live-update, $olderLayout older), $sends sent, $iconsSent arrows, $pictures pictures, $vibrations vibrations, $opens opens",
    )

    companion object {
        const val NAV_APP = "${BandAppLink.OUR_PREFIX}.nav"

        /** Navigate 0.9.0 (build 14): first band app build that honours the `v` vibration field. */
        const val VIBRATION_APP_MIN_VERSION = 14
        private const val MAPS = "com.google.android.apps.maps"

        /** Navigate's progress dots (bandapp/nav). */
        private const val DOTS = 15

        /** Notification.EXTRA_SHORT_CRITICAL_TEXT (API 36): the status-bar chip text. */
        private const val EXTRA_CHIP = "android.shortCriticalText"
        private const val MIN_GAP_MS = 1_500L

        /** Stands in for the notification's key while the demo runs. */
        private const val DEMO_KEY = "demo"

        private const val OPEN_TRIES = 4
        private const val END_WAIT_MS = 5_000L
        private const val FREEZE_CHECK_MS = 5_000L
        private const val FREEZE_MS = 10_000L
        private const val OLD_TRIP_MS = 600_000L

        /** The band app says `alive` about every 9 s. */
        private const val QUIET_APP_MS = 12_000L

        /** Navigate build 1003 (Redmi Watch 6): says `alive` while it's open. */
        private const val ALIVE_APP_MIN_VERSION = 1003
        /** Takes pictures in pieces of [PIECE_CHARS], a size known to arrive on a Redmi Watch 6. */
        private const val PIECES_APP_MIN_VERSION = 1011
        private const val PIECE_CHARS = 1200
        private const val ALIVE_MS = 20_000L

        /** Navigate build 1004: takes finer outlines and asks for pictures. */
        private const val FINE_APP_MIN_VERSION = 1004
        private const val PICTURE_PX = 192
        private const val PICTURE_MARGIN = 4
        private const val SMALL_PX = 64
        private const val PICTURES_KEPT = 40

        /** What Navigate asks for: the arrow in white, in green close to the turn, and the small one for the next turn. */
        private val PICTURE_STYLES = mapOf(
            "w" to (Color.WHITE to PICTURE_PX),
            "g" to (0xFF00C48C.toInt() to PICTURE_PX),
            "n" to (0xFFFFCF56.toInt() to SMALL_PX),
        )
        private const val MISSED_CUE_MS = 12_000L

        /** How long the band app gets to answer before it's opened again. */
        private const val OPEN_WAIT_MS = 8_000L

        /** How often to look whether the band is back, or its app list read. */
        private const val OPEN_POLL_MS = 3_000L

        /** How long an app must be silent before another one's directions may take the band over. */
        private const val OTHER_APP_QUIET_MS = 30_000L
        private const val ICON_PX = 96
        private const val GRID = 32
        private val LEADING_DISTANCE = Regex("""^\s*\d+(?:[.,]\d+)?\s*(?:m|km|ft|mi|yd|м|км)(?!\p{L})\s*[·,\-–]?""", RegexOption.IGNORE_CASE)
    }
}
