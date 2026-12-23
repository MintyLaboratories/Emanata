package minty.emanata.ui

import android.content.res.ColorStateList
import android.net.Uri
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.graphics.ColorUtils
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import com.google.android.material.slider.Slider
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import minty.emanata.R
import minty.emanata.theme.BackgroundAdjust
import minty.emanata.theme.BackgroundAnchor
import minty.emanata.theme.BackgroundArt
import minty.emanata.theme.BackgroundFit
import minty.emanata.theme.BackgroundImage
import minty.emanata.theme.BackgroundImages
import minty.emanata.theme.BackgroundRenderer
import minty.emanata.theme.ThemeBackground
import minty.emanata.theme.ThemePresets
import minty.emanata.theme.ThemeStore
import minty.emanata.util.AppDispatchers

/**
 * The Theme screen's Background image part: which image lies behind the library, how opaque and where, for
 * the chosen theme, built-ins included; and the image behind the two previews. Made with the activity, as
 * it registers for the picture picker.
 */
class BackgroundSection(private val activity: ThemeActivity) {
    private val store by lazy { ThemeStore(activity) }
    private var dialog: AlertDialog? = null

    /** One preview pane: its background, and the views over it that let it through by its opacity. */
    private class Pane(val drawable: BackgroundDrawable, val colors: VeilColors, val card: MaterialCardView, val cardColor: Int, val loose: List<TextView>)

    private val panes = ArrayList<Pane>()

    /** The picture being added; tests wait for it. */
    internal var adding: Job? = null
        private set

    private val picker = activity.registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let(::add) }

    /** The chosen theme's background as stored. */
    private val stored: ThemeBackground? get() = store.background()

    /** Fills the section for the theme chosen now. */
    fun show() {
        val now = stored
        val image = view<MaterialButton>(R.id.theme_background_image)
        image.text = ThemeText.background(activity, now?.image)
        image.isEnabled = adding?.isActive != true
        image.setOnClickListener { chooseImage() }
        listOf(R.id.theme_background_opacity_label, R.id.theme_background_opacity, R.id.theme_background_fit_label, R.id.theme_background_fit, R.id.theme_background_anchor_label, R.id.theme_background_anchor)
            .forEach { view<View>(it).isVisible = now != null }
        view<View>(R.id.theme_background_adjust).apply {
            isVisible = now != null
            isEnabled = now != null && now.opacity > 0
            setOnClickListener { adjust() }
        }
        view<View>(R.id.theme_background_reset).apply {
            isVisible = store.currentId in ThemePresets.ORDER && now != ThemePresets.background(store.currentId)
            setOnClickListener { change(ThemePresets.background(store.currentId)) }
        }
        if (now == null) return
        showOpacity(now)
        view<MaterialButton>(R.id.theme_background_fit).apply {
            text = ThemeText.fit(activity, now.fit)
            setOnClickListener {
                choose(R.string.theme_background_fit, BackgroundFit.entries, now.fit, { ThemeText.fit(activity, it) }) { fit ->
                    change(stored?.copy(fit = fit, adjust = BackgroundAdjust.NONE))
                }
            }
        }
        view<MaterialButton>(R.id.theme_background_anchor).apply {
            text = ThemeText.anchor(activity, now.anchor)
            setOnClickListener {
                choose(R.string.theme_background_anchor, BackgroundAnchor.entries, now.anchor, { ThemeText.anchor(activity, it) }) { anchor ->
                    change(stored?.copy(anchor = anchor, adjust = BackgroundAdjust.NONE))
                }
            }
        }
    }

    /** Goes to the library's editor, asking first when that closes a book open under this screen. */
    private fun adjust() {
        val go = { activity.startActivity(LibraryBackground.adjustIntent(activity)) }
        val screens = activity.screensInTask()
        if (screens.none { it is ViewerActivity } || screens.none { it is ListActivity }) return go()
        dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.background_adjust_book_title)
            .setMessage(R.string.background_adjust_book_msg)
            .setPositiveButton(R.string.background_adjust_book_close) { _, _ -> go() }
            .setNegativeButton(R.string.cancel, null)
            .showKeepingFullscreen()
    }

    private fun showOpacity(now: ThemeBackground) {
        val label = view<TextView>(R.id.theme_background_opacity_label)
        fun name(opacity: Int) {
            label.text = activity.getString(R.string.theme_background_opacity, opacity)
        }
        name(now.opacity)
        view<Slider>(R.id.theme_background_opacity).apply {
            clearOnChangeListeners()
            clearOnSliderTouchListeners()
            value = now.opacity.toFloat()
            addOnChangeListener { slider, value, fromUser ->
                if (!fromUser) return@addOnChangeListener
                name(value.toInt())
                val next = stored?.copy(opacity = value.toInt()) ?: return@addOnChangeListener
                panes.forEach { it.show(next) }
                // A drag stores where it ends; a key or a screen reader's step ends at once.
                if (!slider.isPressed) store(next)
            }
            addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
                override fun onStartTrackingTouch(slider: Slider) = Unit

                override fun onStopTrackingTouch(slider: Slider) {
                    stored?.copy(opacity = slider.value.toInt())?.let(::store)
                }
            })
        }
    }

    private fun store(next: ThemeBackground) {
        store.setBackground(store.currentId, next)
        view<View>(R.id.theme_background_adjust).isEnabled = next.opacity > 0
        view<View>(R.id.theme_background_reset).isVisible = store.currentId in ThemePresets.ORDER && next != ThemePresets.background(store.currentId)
    }

    private fun chooseImage() {
        val now = stored
        // None, the app's drawings, the picture there is, and another one.
        val own = (now?.image as? BackgroundImage.File)
        val images = listOf<BackgroundImage?>(null) + BackgroundArt.entries.map { BackgroundImage.Art(it) } + listOfNotNull(own)
        val names = images.map { ThemeText.background(activity, it) } + activity.getString(R.string.theme_background_add)
        dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.theme_background)
            .setSingleChoiceItems(names.toTypedArray(), images.indexOf(now?.image)) { dialog, which ->
                dialog.dismiss()
                val image = images.getOrNull(which)
                when {
                    which == images.size -> picker.launch(TYPES)
                    image == now?.image -> Unit
                    image == null -> change(null)
                    else -> change(of(image))
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .showKeepingFullscreen()
    }

    /** [image] as the theme it was drawn for shows it, a picture over the whole screen; at the opacity set now. */
    private fun of(image: BackgroundImage): ThemeBackground {
        val made = ThemePresets.ORDER.mapNotNull(ThemePresets::background).firstOrNull { it.image == image } ?: ThemeBackground(image)
        return made.copy(opacity = opacity(stored) ?: made.opacity)
    }

    /** The opacity a new image takes over; null where it would not show. */
    private fun opacity(background: ThemeBackground?): Int? = background?.opacity?.takeIf { it > 0 }

    /** Keeps a copy of the picture at [uri] and shows it behind the theme chosen when it was picked. */
    private fun add(uri: Uri) {
        val id = store.currentId
        adding = activity.lifecycleScope.launch {
            val name = withContext(AppDispatchers.io) {
                runCatching { activity.contentResolver.openInputStream(uri)?.use(BackgroundImages(activity)::keep) }.getOrNull()
            }
            adding = null
            if (name == null) {
                Toast.makeText(activity, R.string.theme_background_failed, Toast.LENGTH_LONG).show()
            } else {
                val image = BackgroundImage.File(name)
                store.setBackground(id, ThemeBackground(image, opacity(store.background(id)) ?: ThemeBackground.DEFAULT_OPACITY))
            }
            activity.show()
        }
        view<MaterialButton>(R.id.theme_background_image).apply {
            isEnabled = false
            setText(R.string.theme_background_adding)
        }
    }

    private fun change(next: ThemeBackground?) {
        store.setBackground(store.currentId, next)
        activity.show()
    }

    private fun <T> choose(title: Int, values: List<T>, now: T, name: (T) -> String, onPicked: (T) -> Unit) {
        dialog = AlertDialog.Builder(activity)
            .setTitle(title)
            .setSingleChoiceItems(values.map(name).toTypedArray(), values.indexOf(now)) { dialog, which ->
                dialog.dismiss()
                if (values[which] != now) onPicked(values[which])
            }
            .setNegativeButton(R.string.cancel, null)
            .showKeepingFullscreen()
    }

    fun dismiss() {
        dialog?.dismiss()
        dialog = null
    }

    // ---------------------------------------------------------------- previews

    /** Forgets the panes of the previews shown before. */
    fun clearPanes() = panes.clear()

    /** Lays the background behind [preview], the content of [frame] in one mode, as the library shows it. */
    fun addPane(frame: FrameLayout, preview: View, dark: Boolean) {
        val base = MaterialColors.getColor(preview, android.R.attr.colorBackground)
        val drawable = BackgroundDrawable(base, dark, BackgroundRenderer(activity), activity.lifecycleScope)
        preview.background = null
        frame.background = drawable
        val card = preview.findViewById<MaterialCardView>(R.id.preview_card)
        val loose = listOf(R.id.preview_mode, R.id.preview_error, R.id.preview_advanced).map { preview.findViewById<TextView>(it) }
        val pane = Pane(drawable, VeilColors(preview), card, card.cardBackgroundColor.defaultColor, loose)
        panes += pane
        pane.show(stored)
    }

    private fun Pane.show(background: ThemeBackground?) {
        drawable.background = background
        val opacity = background?.opacity ?: 0
        card.setCardBackgroundColor(ColorStateList.valueOf(ColorUtils.setAlphaComponent(cardColor, colors.cardAlpha(opacity))))
        for (text in loose) text.background = colors.veil(text.context, opacity, listOf(text.currentTextColor))
    }

    private fun <T : View> view(id: Int): T = activity.findViewById(id)

    private companion object {
        /** What the picker offers: the pictures [BackgroundImages] takes; JPEG XL often has no type of its own. */
        val TYPES = arrayOf("image/jpeg", "image/png", "image/webp", "image/avif", "image/jxl", "application/octet-stream")
    }
}
