package club.touchtech.openmemeband.screen

import android.annotation.SuppressLint
import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.hardware.input.InputManager
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.SystemClock
import android.view.InputDevice
import android.view.InputEvent
import android.view.MotionEvent
import android.view.Surface
import androidx.annotation.Keep
import androidx.annotation.RequiresApi
import club.touchtech.openmemeband.protocol.features.RouteGuard
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.system.exitProcess

/**
 * A second, invisible screen with a map app on it. Shizuku starts this class in a process of its own
 * that runs as the shell: ordinary apps may neither open another app on a virtual display nor keep
 * that display unlocked while the phone is locked. The display flags and the stand-in context follow
 * scrcpy (Genymobile, Apache-2.0), NewDisplayCapture and FakeContext.
 */
@Keep
@SuppressLint("PrivateApi", "BlockedPrivateApi", "DiscouragedPrivateApi")
class ShellScreen() : IShellScreen.Stub() {
    private var given: Context? = null

    /** Shizuku 13 and later hand over a context. */
    @Keep
    constructor(context: Context) : this() {
        given = context
    }

    private val worker = HandlerThread("screen").apply { start() }
    private val lock = Any()
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var image: Image? = null
    private var fresh = false
    private var lastSeen: IntArray? = null
    private var quality = 50
    private var smallQuality = 50
    private var wide = 0

    /** Height of the pictures; the screen itself is taller. */
    private var shown = 0
    private var activeAt = 0L

    override fun destroy() {
        stop()
        exitProcess(0)
    }

    private fun reader(width: Int, height: Int): ImageReader {
        val r = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3)
        r.setOnImageAvailableListener({ from ->
            synchronized(lock) {
                // A reader that has just been replaced may still have a picture of the old shape.
                if (reader != null && reader !== from) return@setOnImageAvailableListener
                val next = runCatching { from.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
                image?.close()
                image = next
                fresh = true
            }
        }, Handler(worker.looper))
        return r
    }

    override fun start(width: Int, height: Int, below: Int, dpi: Int, component: String): String? = runCatching {
        stop()
        wide = width
        shown = height
        val r = reader(width, height + below)
        val made = create(width, height + below, dpi, r.surface)
        synchronized(lock) {
            reader = r
            display = made
            lastSeen = null
        }
        val id = made.display.displayId
        keepAwake(id)
        val said = sh("/system/bin/am", "start", "--display", "$id", "-f", "0x10000000", "-a", "android.intent.action.MAIN", "-c", "android.intent.category.LAUNCHER", "-n", component)
        if ("Error" in said || "Exception" in said) said.trim().take(300) else null
    }.getOrElse { e ->
        stop()
        val why = generateSequence(e) { it.cause }.last()
        "${why.javaClass.simpleName}: ${why.message}"
    }

    override fun shape(below: Int, dpi: Int) {
        val r = synchronized(lock) { if (display == null) null else reader(wide, shown + below) } ?: return
        synchronized(lock) {
            image?.close()
            image = null
            fresh = false
            lastSeen = null
            val old = reader
            reader = r
            display?.resize(wide, shown + below, dpi)
            display?.surface = r.surface
            runCatching { old?.close() }
        }
    }

    override fun views(app: String): String = runCatching {
        sh("/system/bin/dumpsys", "activity", app).lineSequence()
            .mapNotNull { VIEW.find(it) }
            .filter { it.groupValues[3].startsWith("V") }
            .map { "${it.groupValues[1].length / 2}:${it.groupValues[2].substringAfterLast('.')} ${it.groupValues[4]} ${it.groupValues[5]}" }
            .filter { "app:id/" in it }
            .take(150).joinToString("\n")
    }.getOrElse { it.javaClass.simpleName }

    override fun stop() {
        synchronized(lock) {
            image?.close()
            image = null
            fresh = false
            runCatching { display?.release() }
            runCatching { reader?.close() }
            display = null
            reader = null
        }
    }

    override fun frame(maxBytes: Int, always: Boolean, small: Boolean): ByteArray {
        val id = synchronized(lock) { display?.display?.displayId } ?: return ByteArray(0)
        if (SystemClock.elapsedRealtime() - activeAt > AWAKE_EVERY_MS) keepAwake(id)
        val shot = synchronized(lock) {
            if (!fresh && !always) return ByteArray(0)
            val from = image ?: return ByteArray(0)
            fresh = false
            copy(from)
        }
        val seen = fingerprint(shot)
        // One place that clearly changed counts too: a button, a line of a list.
        val same = lastSeen?.let { old ->
            old.indices.sumOf { abs(old[it] - seen[it]) }.toDouble() / old.size < SAME && old.indices.none { abs(old[it] - seen[it]) > SPOT }
        } == true
        if (same && !always) return ByteArray(0).also { shot.recycle() }
        lastSeen = seen
        return encode(shot, maxBytes, small).also { shot.recycle() }
    }

    override fun look(app: String): String {
        val id = synchronized(lock) { display?.display?.displayId } ?: return RouteGuard.Place.UNKNOWN.name
        val place = runCatching { RouteGuard.place(sh("/system/bin/am", "stack", "list"), app, id) }.getOrDefault(RouteGuard.Place.UNKNOWN)
        val service = runCatching { RouteGuard.hasForegroundService(sh("/system/bin/dumpsys", "activity", "services", app)) }.getOrDefault(false)
        return place.name + if (service) "+" else ""
    }

    override fun tap(x: Int, y: Int) {
        if (!finger(x, y, x, y, 40)) input("tap", "$x", "$y")
    }

    override fun swipe(x0: Int, y0: Int, x1: Int, y1: Int, ms: Int) {
        if (!finger(x0, y0, x1, y1, ms)) input("swipe", "$x0", "$y0", "$x1", "$y1", "$ms")
    }

    private val inputManager by lazy { ShellContext(given ?: systemContext()).getSystemService(Context.INPUT_SERVICE) as InputManager }
    private val inject by lazy { InputManager::class.java.getMethod("injectInputEvent", InputEvent::class.java, Int::class.java) }
    private val setDisplay by lazy { InputEvent::class.java.getMethod("setDisplayId", Int::class.java) }

    /** Touches the hidden screen directly: the "input" command starts a process each time, which takes far longer than the touch. */
    @Synchronized
    private fun finger(x0: Int, y0: Int, x1: Int, y1: Int, ms: Int): Boolean = runCatching {
        val id = synchronized(lock) { display?.display?.displayId } ?: return true
        val down = SystemClock.uptimeMillis()
        fun send(action: Int, x: Float, y: Float): Boolean {
            val e = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, if (action == MotionEvent.ACTION_UP) 0f else 1f, 1f, 0, 1f, 1f, 0, 0)
            e.source = InputDevice.SOURCE_TOUCHSCREEN
            setDisplay.invoke(e, id)
            return (inject.invoke(inputManager, e, 0) as Boolean).also { e.recycle() }
        }
        if (!send(MotionEvent.ACTION_DOWN, x0.toFloat(), y0.toFloat())) return false
        while (true) {
            val part = ((SystemClock.uptimeMillis() - down).toFloat() / ms.coerceAtLeast(1)).coerceAtMost(1f)
            if (x0 != x1 || y0 != y1) send(MotionEvent.ACTION_MOVE, x0 + (x1 - x0) * part, y0 + (y1 - y0) * part)
            if (part >= 1f) break
            SystemClock.sleep(8)
        }
        send(MotionEvent.ACTION_UP, x1.toFloat(), y1.toFloat())
        true
    }.getOrDefault(false)

    private fun input(vararg what: String) {
        val id = synchronized(lock) { display?.display?.displayId } ?: return
        sh("/system/bin/input", "touchscreen", "-d", "$id", *what)
    }

    private fun copy(from: Image): Bitmap {
        val plane = from.planes[0]
        val across = plane.rowStride / plane.pixelStride
        val padded = Bitmap.createBitmap(across, from.height, Bitmap.Config.ARGB_8888)
        plane.buffer.rewind()
        padded.copyPixelsFromBuffer(plane.buffer)
        val high = shown.coerceAtMost(from.height)
        if (across == from.width && high == from.height) return padded
        return Bitmap.createBitmap(padded, 0, 0, from.width, high).also { padded.recycle() }
    }

    /** A coarse look at the picture: small changes such as antialiasing noise don't count as news. */
    private fun fingerprint(shot: Bitmap): IntArray {
        val small = Bitmap.createScaledBitmap(shot, LOOK_W, LOOK_H, true)
        val px = IntArray(LOOK_W * LOOK_H)
        small.getPixels(px, 0, LOOK_W, 0, 0, LOOK_W, LOOK_H)
        if (small !== shot) small.recycle()
        return IntArray(px.size) { ((px[it] shr 16 and 255) + (px[it] shr 8 and 255) * 2 + (px[it] and 255)) / 4 }
    }

    /** The best quality that fits: starts from the last one that did, and shrinks the picture when even the worst is too big. */
    private fun encode(shot: Bitmap, maxBytes: Int, small: Boolean): ByteArray {
        var picture = if (small) Bitmap.createScaledBitmap(shot, shot.width * 2 / 3, shot.height * 2 / 3, true) else shot
        var q = ((if (small) smallQuality else quality) + 8).coerceAtMost(BEST)
        while (true) {
            val out = ByteArrayOutputStream()
            picture.compress(Bitmap.CompressFormat.JPEG, q, out)
            if (out.size() <= maxBytes || (q <= WORST && picture.width < shot.width / 2)) {
                if (small) smallQuality = q else quality = q
                if (picture !== shot) picture.recycle()
                return out.toByteArray()
            }
            if (q > WORST) {
                q = (q - if (out.size() > maxBytes * 3 / 2) 16 else 7).coerceAtLeast(WORST)
            } else {
                val less = Bitmap.createScaledBitmap(picture, picture.width * 3 / 4, picture.height * 3 / 4, true)
                if (picture !== shot) picture.recycle()
                picture = less
                q = 40
            }
        }
    }

    private fun create(width: Int, height: Int, dpi: Int, surface: Surface): VirtualDisplay {
        val base = given ?: systemContext()
        val manager = DisplayManager::class.java.getDeclaredConstructor(Context::class.java)
            .apply { isAccessible = true }
            .newInstance(ShellContext(base))
        var flags = FLAG_PUBLIC or FLAG_PRESENTATION or FLAG_OWN_CONTENT or FLAG_TOUCH or FLAG_ROTATES
        if (Build.VERSION.SDK_INT >= 33) flags = flags or FLAG_TRUSTED or FLAG_OWN_GROUP or FLAG_ALWAYS_UNLOCKED or FLAG_NO_TOUCH_FEEDBACK
        if (Build.VERSION.SDK_INT >= 34) flags = flags or FLAG_OWN_FOCUS or FLAG_DEVICE_GROUP
        return checkNotNull(manager.createVirtualDisplay("watch", width, height, dpi, surface, flags)) { "no display" }
    }

    private fun systemContext(): Context {
        val c = Class.forName("android.app.ActivityThread")
        val thread = c.getMethod("currentActivityThread").invoke(null) ?: c.getMethod("systemMain").invoke(null)
        return c.getMethod("getSystemContext").invoke(thread) as Context
    }

    /** The hidden screen goes to sleep by itself like any other, so it's told somebody is there. */
    private fun keepAwake(id: Int) {
        activeAt = SystemClock.elapsedRealtime()
        runCatching {
            val binder = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, "power") as IBinder
            val power = Class.forName("android.os.IPowerManager\$Stub").getMethod("asInterface", IBinder::class.java).invoke(null, binder)!!
            val t = SystemClock.uptimeMillis()
            if (Build.VERSION.SDK_INT >= 31) {
                power.javaClass.getMethod("userActivity", Int::class.java, Long::class.java, Int::class.java, Int::class.java).invoke(power, id, t, 0, 0)
            } else {
                power.javaClass.getMethod("userActivity", Long::class.java, Int::class.java, Int::class.java).invoke(power, t, 0, 0)
            }
        }
    }

    private fun sh(vararg command: String): String {
        val p = ProcessBuilder(*command).redirectErrorStream(true).start()
        val said = p.inputStream.bufferedReader().readText()
        if (!p.waitFor(5, TimeUnit.SECONDS)) p.destroy()
        return said
    }

    /** The system checks that the caller's package belongs to its uid, and the shell's is com.android.shell. */
    private class ShellContext(base: Context) : ContextWrapper(base) {
        override fun getPackageName() = SHELL

        override fun getOpPackageName() = SHELL

        override fun getAttributionTag(): String? = null

        @RequiresApi(31)
        override fun getAttributionSource(): AttributionSource = AttributionSource.Builder(SHELL_UID).setPackageName(SHELL).build()

        override fun getDeviceId() = 0

        override fun getApplicationContext(): Context = this
    }

    private companion object {
        const val SHELL = "com.android.shell"
        const val SHELL_UID = 2000
        const val AWAKE_EVERY_MS = 5_000L
        const val LOOK_W = 36
        const val LOOK_H = 43
        const val SAME = 0.4
        const val SPOT = 14
        const val BEST = 75
        const val WORST = 22

        /** A line of a view tree: "    a.b.C{1f2 V.E...... ........ 0,10-432,514 #7f0a app:id/name}". */
        val VIEW = Regex("""^(\s*)([\w.$]+)\{\w+ (\S+) \S+ (-?\d+,-?\d+--?\d+,-?\d+)(.*)\}""")

        // Hidden constants of DisplayManager.
        const val FLAG_PUBLIC = 1
        const val FLAG_PRESENTATION = 1 shl 1
        const val FLAG_OWN_CONTENT = 1 shl 3
        const val FLAG_TOUCH = 1 shl 6
        const val FLAG_ROTATES = 1 shl 7
        const val FLAG_TRUSTED = 1 shl 10
        const val FLAG_OWN_GROUP = 1 shl 11
        const val FLAG_ALWAYS_UNLOCKED = 1 shl 12
        const val FLAG_NO_TOUCH_FEEDBACK = 1 shl 13
        const val FLAG_OWN_FOCUS = 1 shl 14
        const val FLAG_DEVICE_GROUP = 1 shl 15
    }
}
