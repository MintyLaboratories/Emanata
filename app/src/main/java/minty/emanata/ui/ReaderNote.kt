package minty.emanata.ui

import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityManager
import android.widget.Button
import android.widget.TextView
import androidx.annotation.StringRes
import com.google.android.material.color.MaterialColors
import minty.emanata.R

/**
 * The reader's one bar with buttons, over the page: [view] (viewer_note), which keeps its touches
 * from the page. It goes once a button is tapped or [SHOW_MS] pass (longer where the system's
 * accessibility settings ask for it), a time that starts over once nothing covers the reader
 * ([hold]); another shown meanwhile takes its place. [onGone] runs each time it goes and leaves the
 * place free. Main thread only.
 */
internal class ReaderNote(private val view: View, private val onGone: () -> Unit = {}) {
    /** A button named [label], doing [onTap]. */
    class Action(@param:StringRes val label: Int, val onTap: () -> Unit)

    private val message: TextView = view.findViewById(R.id.viewer_note_text)
    private val buttons: ViewGroup = view.findViewById(R.id.viewer_note_buttons)
    private val handler = Handler(Looper.getMainLooper())
    private val timeout = Runnable(::dismiss)

    /** True from [show] until the bar goes; its view may still fade out after. */
    var shown = false
        private set

    private var held = false

    /** Whether the bar shown still has a point ([show]). */
    private var holds: () -> Boolean = { true }

    /** Shows [text] with [actions]' buttons in their order; the bar goes once what covered the reader does if [holds] is false by then. */
    fun show(text: CharSequence, actions: List<Action>, holds: () -> Boolean = { true }) {
        shown = true
        this.holds = holds
        buttons.removeAllViews()
        for (a in actions) buttons.addView(button(a))
        view.animate().cancel()
        view.alpha = 1f
        view.visibility = View.VISIBLE
        // Once visible, so it is read out.
        message.text = text
        startTime()
    }

    /** While [on] (a dialog, a menu or another screen has the focus), the bar stays: its time starts over after, if it still [holds]. */
    fun hold(on: Boolean) {
        held = on
        if (!shown) return
        if (on || holds()) startTime() else dismiss()
    }

    private fun startTime() {
        handler.removeCallbacks(timeout)
        if (!held) handler.postDelayed(timeout, showMs())
    }

    /** Takes the bar away unanswered; nothing while none shows. */
    fun dismiss() {
        if (!shown) return
        hide()
        onGone()
    }

    /** The buttons take the accent the reader's theme has now; their own themes were made from the one before. */
    fun recolor() {
        val accent = MaterialColors.getColor(view, R.attr.colorReaderAccent)
        for (i in 0 until buttons.childCount) (buttons.getChildAt(i) as Button).setTextColor(accent)
    }

    /** Ends the bar with its reader. */
    fun release() {
        shown = false
        handler.removeCallbacks(timeout)
        view.animate().cancel()
    }

    private fun hide() {
        shown = false
        handler.removeCallbacks(timeout)
        view.animate().alpha(0f).setDuration(FADE_MS).withEndAction { view.visibility = View.GONE }.start()
    }

    private fun button(a: Action): View =
        (LayoutInflater.from(buttons.context).inflate(R.layout.item_note_button, buttons, false) as Button).apply {
            setText(a.label)
            setOnClickListener {
                // Fading out, it no longer answers.
                if (!shown) return@setOnClickListener
                hide()
                a.onTap()
                if (!shown) onGone()
            }
        }

    private fun showMs(): Long {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return SHOW_MS
        val system = view.context.getSystemService(AccessibilityManager::class.java) ?: return SHOW_MS
        return system.getRecommendedTimeoutMillis(SHOW_MS.toInt(), AccessibilityManager.FLAG_CONTENT_TEXT or AccessibilityManager.FLAG_CONTENT_CONTROLS).toLong()
    }

    companion object {
        /** How long the bar shows unanswered. */
        const val SHOW_MS = 8_000L

        private const val FADE_MS = 150L
    }
}
