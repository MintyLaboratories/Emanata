package minty.emanata.ui

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.AppCompatActivity
import androidx.core.graphics.ColorUtils
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import minty.emanata.theme.BackgroundAdjust
import minty.emanata.theme.BackgroundRenderer
import minty.emanata.theme.BackgroundVeil
import minty.emanata.theme.ThemeBackground
import minty.emanata.theme.ThemeStore

/**
 * The chosen theme's image behind the library: the window's background, under the list. Text keeps its
 * contrast over it ([BackgroundVeil]): cards let the image through as far as theirs allows ([cards] takes
 * their alpha), and what sits on no card, section headers and the empty list's note, gets a veil of the
 * surface color; the status bar's icons get that color whole. Also moves the image by hand over the library ([adjust]).
 */
class LibraryBackground(
    private val activity: AppCompatActivity,
    private val recycler: RecyclerView,
    private val loose: List<View>,
    private val cards: (Int) -> Unit,
) {
    private val store = ThemeStore(activity)
    private val colors = VeilColors(recycler)
    internal val drawable = BackgroundDrawable(colors.surface, isDark(activity), BackgroundRenderer(activity), activity.lifecycleScope)
    private var overlay: BackgroundAdjustOverlay? = null

    /** The theme the open editor adjusts. */
    private var adjusting: String? = null

    /** The veil's alpha under text on no card; 0 for none. */
    internal var veil = 0
        private set

    init {
        activity.window.setBackgroundDrawable(drawable)
        recycler.addItemDecoration(SectionVeils())
    }

    /** Shows the chosen theme's background as stored now. */
    fun update() {
        if (overlay == null) show(store.background())
    }

    private fun show(background: ThemeBackground?) {
        drawable.background = background
        val opacity = background?.opacity ?: 0
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) activity.window.isNavigationBarContrastEnforced = opacity > 0
        // The clock and icons sit on the theme's surface, as without an image.
        @Suppress("DEPRECATION")
        activity.window.statusBarColor = if (opacity > 0) colors.surface else Color.TRANSPARENT
        cards(colors.cardAlpha(opacity))
        veil = colors.veilAlpha(opacity)
        for (view in loose) view.background = colors.veil(view.context, opacity)
        recycler.invalidate()
    }

    /** Opens the editor when [intent] asks for it ([adjustIntent]). */
    fun handle(intent: Intent) {
        if (!intent.getBooleanExtra(EXTRA_ADJUST, false)) return
        intent.removeExtra(EXTRA_ADJUST)
        adjust(null)
    }

    /** Lays the editor over the library, going on from [from] where given. */
    private fun adjust(from: BackgroundAdjust?) {
        if (overlay != null) return
        update()
        val background = drawable.background ?: return
        adjusting = store.currentId
        if (from != null) drawable.background = background.copy(adjust = from.snapped())
        val content = activity.findViewById<ViewGroup>(android.R.id.content)
        content.getChildAt(0).importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        overlay = BackgroundAdjustOverlay(activity, drawable, from ?: background.adjust, ::done, ::cancelAdjust).also(content::addView)
        drawable.hold()
    }

    private fun done(adjust: BackgroundAdjust) {
        val moved = drawable.background?.image
        // A picture added meanwhile lies where it was put, not where the one shown here was moved.
        adjusting?.let { id -> store.placeBackground(id) { if (it.image == moved) it.copy(adjust = adjust) else it } }
        close()
    }

    /** Closes the editor, the image back where it was; false when it was not open. */
    fun cancelAdjust(): Boolean {
        if (overlay == null) return false
        close()
        return true
    }

    private fun close() {
        val content = activity.findViewById<ViewGroup>(android.R.id.content)
        overlay?.let(content::removeView)
        overlay = null
        adjusting = null
        content.getChildAt(0).importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        update()
        drawable.release()
    }

    fun save(out: Bundle) {
        val adjust = overlay?.adjust ?: return
        out.putDoubleArray(STATE_ADJUST, doubleArrayOf(adjust.dx, adjust.dy, adjust.scale, adjust.angle))
    }

    fun restore(state: Bundle) {
        val (dx, dy, scale, angle) = state.getDoubleArray(STATE_ADJUST)?.takeIf { it.size == 4 } ?: return
        adjust(BackgroundAdjust(dx, dy, scale, angle))
    }

    /** Draws the veil under the list's rows that are no cards. */
    private inner class SectionVeils : RecyclerView.ItemDecoration() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val box = RectF()

        override fun onDraw(c: Canvas, parent: RecyclerView, state: RecyclerView.State) {
            if (veil == 0) return
            val density = parent.resources.displayMetrics.density
            for (i in 0 until parent.childCount) {
                val row = parent.getChildAt(i)
                if (row is MaterialCardView) continue
                box.set(row.x + VEIL_INSET_DP * density, row.y, row.x + row.width - VEIL_INSET_DP * density, row.y + row.height)
                paint.color = ColorUtils.setAlphaComponent(colors.surface, (veil * row.alpha).toInt())
                c.drawRoundRect(box, VEIL_CORNER_DP * density, VEIL_CORNER_DP * density, paint)
            }
        }
    }

    companion object {
        private const val EXTRA_ADJUST = "adjust_background"
        private const val STATE_ADJUST = "background_adjust"
        private const val VEIL_INSET_DP = 4
        internal const val VEIL_CORNER_DP = 12

        /** Goes to the library, closing the screens over it, and opens the editor there. */
        fun adjustIntent(context: Context): Intent = Intent(context, ListActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(EXTRA_ADJUST, true)

        fun isDark(context: Context): Boolean =
            context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    }
}

/** The theme roles, as [view]'s theme has them, that decide how far a background image may show through. */
class VeilColors(view: View) {
    private fun role(view: View, attr: Int) = MaterialColors.getColor(view, attr)

    val surface = role(view, com.google.android.material.R.attr.colorSurface)
    private val card = role(view, com.google.android.material.R.attr.colorSurfaceContainerLow)
    private val cardTexts = listOf(com.google.android.material.R.attr.colorOnSurface, com.google.android.material.R.attr.colorOnSurfaceVariant).map { role(view, it) }
    private val looseTexts = cardTexts + role(view, androidx.appcompat.R.attr.colorPrimary)

    /** The alpha of cards over an image at [opacity] percent. */
    fun cardAlpha(opacity: Int): Int =
        if (opacity <= 0) 255 else BackgroundVeil.alpha(card, surface, cardTexts, opacity, BackgroundVeil.CARD_MIN)

    /** The alpha of the veil under text on no card, in the surface's color, [more] text colors considered; 0 for none. */
    fun veilAlpha(opacity: Int, more: List<Int> = emptyList()): Int =
        if (opacity <= 0) 0 else BackgroundVeil.alpha(surface, surface, looseTexts + more, opacity)

    /** That veil as a view's background; null for none. */
    fun veil(context: Context, opacity: Int, more: List<Int> = emptyList()): GradientDrawable? {
        val alpha = veilAlpha(opacity, more)
        if (alpha == 0) return null
        return GradientDrawable().apply {
            cornerRadius = LibraryBackground.VEIL_CORNER_DP * context.resources.displayMetrics.density
            color = ColorStateList.valueOf(ColorUtils.setAlphaComponent(surface, alpha))
        }
    }
}
