package club.touchtech.openmemeband.features

import android.app.Notification
import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import club.touchtech.openmemeband.diagnostics.LogBook

/**
 * Presses a map app's own "end the trip" button in its notification. Google Maps has it as an
 * ordinary action; Yandex draws it in its own layout ("Завершить маршрут"), so that layout is
 * inflated and the button in it clicked. Call on the main thread.
 */
object EndTrip {
    private val WORDS = listOf("завершить", "закончить", "остановить", "прекратить", "exit", "end", "stop", "finish")

    /** True when there was such a button and it was pressed; whether the trip ended shows later. */
    fun press(context: Context, n: Notification): Boolean {
        n.actions?.firstOrNull { ends(it.title) }?.let { action ->
            LogBook.i("Ending the trip: action button")
            return runCatching { action.actionIntent.send() }.onFailure { LogBook.w("Ending the trip failed", it) }.isSuccess
        }
        @Suppress("DEPRECATION")
        for (layout in listOfNotNull(n.bigContentView, n.contentView)) {
            val button = runCatching { find(layout.apply(context, FrameLayout(context))) }.onFailure { LogBook.w("Ending the trip: layout failed", it) }.getOrNull() ?: continue
            LogBook.i("Ending the trip: button in the layout")
            return runCatching { button.performClick() }.onFailure { LogBook.w("Ending the trip failed", it) }.getOrDefault(false)
        }
        return false
    }

    private fun ends(text: CharSequence?): Boolean {
        val first = text?.toString()?.trim()?.lowercase()?.substringBefore(' ') ?: return false
        return first in WORDS
    }

    /** The view to click: the text itself or the nearest one around it that takes clicks. */
    private fun find(view: View): View? {
        if (view.visibility != View.VISIBLE) return null
        if (view is TextView && ends(view.text)) {
            var v: View? = view
            while (v != null && !v.hasOnClickListeners()) v = v.parent as? View
            return v
        }
        if (view is ViewGroup) for (i in 0 until view.childCount) find(view.getChildAt(i))?.let { return it }
        return null
    }
}
