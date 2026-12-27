package club.touchtech.openmemeband.features

import android.app.Notification
import android.content.Context
import android.graphics.drawable.Drawable
import android.service.notification.StatusBarNotification
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import club.touchtech.openmemeband.diagnostics.LogBook
import club.touchtech.openmemeband.protocol.features.NavNotice

/**
 * Reads the navigation notifications of map apps other than Google Maps. Yandex draws its own layout
 * (RemoteViews), so the layout is inflated here and its visible texts and pictures collected; the
 * parsing itself is [NavNotice]. Must run on the main thread, where the listener's callbacks arrive.
 */
object MoreMaps {
    class Reading(
        val notice: NavNotice,
        val arrow: Drawable?,
        /** The turn after this one; Yandex shows it when the two are close together. */
        val next: Drawable?,
    )

    /** Package names; an app's variants (a suffix after a dot) count too. */
    private val PACKAGES = listOf(
        "ru.yandex.yandexnavi",
        "ru.yandex.yandexmaps",
        "ru.dublgis",
        "com.mapswithme",
        "app.organicmaps",
        "app.comaps",
        "net.osmand",
    )

    /** Where Yandex puts the turn arrow: one of the two is visible. */
    private val ARROW_IDS = listOf("primaryIconTinted", "primaryIcon")

    private val NEXT_IDS = listOf("secondaryIconTinted", "secondaryIcon")

    fun handles(packageName: String): Boolean = PACKAGES.any { packageName == it || packageName.startsWith("$it.") }

    /** The step in [sbn], or null when it has none. */
    fun read(context: Context, sbn: StatusBarNotification): Reading? {
        val n = sbn.notification
        fun extra(key: String) = n.extras.getCharSequence(key)?.toString().orEmpty()

        val byId = LinkedHashMap<String, String>()
        val all = ArrayList<String>()
        val pictures = LinkedHashMap<String, Drawable>()

        @Suppress("DEPRECATION")
        val layout = n.bigContentView ?: n.contentView
        if (layout != null) {
            runCatching { collect(layout.apply(context, FrameLayout(context)), byId, all, pictures) }
                .onFailure { LogBook.w("Navigation layout failed", it) }
        }
        val notice = NavNotice.parse(
            NavNotice.Source(
                packageName = sbn.packageName,
                title = extra(Notification.EXTRA_TITLE),
                text = extra(Notification.EXTRA_TEXT),
                subText = extra(Notification.EXTRA_SUB_TEXT),
                chip = extra("android.shortCriticalText"),
                byId = byId,
                all = all,
            ),
        ) ?: return null
        val arrow = ARROW_IDS.firstNotNullOfOrNull { pictures[it] }
            ?: pictures.values.filter(::squarish).maxByOrNull { it.intrinsicWidth * it.intrinsicHeight }
            ?: n.getLargeIcon()?.loadDrawable(context)
        return Reading(notice, arrow, NEXT_IDS.firstNotNullOfOrNull { pictures[it] })
    }

    private fun squarish(d: Drawable): Boolean {
        val w = d.intrinsicWidth
        val h = d.intrinsicHeight
        return w >= 16 && h >= 16 && w <= h * 2 && h <= w * 2
    }

    private fun collect(view: View, byId: MutableMap<String, String>, all: MutableList<String>, pictures: MutableMap<String, Drawable>) {
        if (view.visibility != View.VISIBLE) return
        val id = if (view.id == View.NO_ID) "" else runCatching { view.resources.getResourceEntryName(view.id) }.getOrDefault("")
        when (view) {
            is TextView -> view.text?.toString()?.takeIf { it.isNotBlank() }?.let {
                all.add(it)
                if (id.isNotEmpty()) byId[id] = it
            }
            is ImageView -> view.drawable?.let { pictures[id.ifEmpty { "#${pictures.size}" }] = it }
            is ViewGroup -> for (i in 0 until view.childCount) collect(view.getChildAt(i), byId, all, pictures)
        }
    }
}
