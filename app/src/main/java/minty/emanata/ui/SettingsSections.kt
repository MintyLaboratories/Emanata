package minty.emanata.ui

import android.content.Context
import android.os.Build
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.util.AttributeSet
import android.view.View
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceGroup
import androidx.preference.PreferenceViewHolder
import com.google.android.material.color.MaterialColors
import minty.emanata.R
import minty.emanata.ai.AiStep
import minty.emanata.ai.ChainKind

/** A settings section with a larger header. */
open class SectionCategory @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) :
    PreferenceCategory(context, attrs) {
    init {
        layoutResource = R.layout.preference_section
    }

    override fun onBindViewHolder(holder: PreferenceViewHolder) {
        super.onBindViewHolder(holder)
        holder.findViewById(R.id.section_chevron)?.visibility = View.GONE
    }
}

/** A settings section whose settings fold away under its header, which a tap toggles; [onToggle] hears each. */
class CollapsibleCategory @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) :
    SectionCategory(context, attrs) {

    var collapsed = false
        set(value) {
            if (field == value) return
            field = value
            notifyChanged()
        }

    var onToggle: ((CollapsibleCategory) -> Unit)? = null

    init {
        isSelectable = true
    }

    /** Unlike other sections, the header takes taps. */
    override fun isEnabled(): Boolean = true

    override fun onClick() {
        collapsed = !collapsed
        onToggle?.invoke(this)
    }

    override fun onBindViewHolder(holder: PreferenceViewHolder) {
        super.onBindViewHolder(holder)
        holder.findViewById(R.id.section_chevron)?.apply {
            visibility = View.VISIBLE
            rotation = if (collapsed) 0f else 90f
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            holder.itemView.stateDescription = context.getString(if (collapsed) R.string.section_collapsed else R.string.section_expanded)
        }
    }
}

/**
 * A small heading within a section, over the settings after it up to the next heading or the
 * section's end; it shows while any of them does ([AdvancedSettings.apply]).
 */
open class SettingsHeading @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : Preference(context, attrs) {
    init {
        layoutResource = R.layout.preference_heading
        isPersistent = false
        isSelectable = false
    }

    override fun onBindViewHolder(holder: PreferenceViewHolder) {
        super.onBindViewHolder(holder)
        // A preference that can't be selected gets the plain title color: a heading keeps its own.
        (holder.findViewById(android.R.id.title) as? TextView)?.let { title ->
            title.setTextColor(MaterialColors.getColor(title, androidx.appcompat.R.attr.colorPrimary))
            title.alpha = if (isEnabled) 1f else DISABLED_ALPHA
        }
    }

    companion object {
        /** A disabled heading's title, as Material dims disabled text. */
        private const val DISABLED_ALPHA = 0.38f

        /** The heading [pref] stands under in its section; null for none. */
        fun over(pref: Preference): SettingsHeading? {
            val section = pref.parent ?: return null
            var heading: SettingsHeading? = null
            for (i in 0 until section.preferenceCount) {
                val at = section.getPreference(i)
                if (at === pref) return heading
                if (at is SettingsHeading) heading = at
            }
            return null
        }
    }
}

/**
 * Settings marked advanced in the settings XML with `<extra android:name="advanced"
 * android:value="true" />`: hidden while Keep it simple is on, otherwise shown with
 * their title in the theme's tertiary color, muted.
 */
object AdvancedSettings {
    const val EXTRA = "advanced"

    fun isAdvanced(pref: Preference): Boolean = pref.peekExtras()?.getBoolean(EXTRA) == true

    /** How far the tertiary color is muted: its opacity. */
    const val MUTED_ALPHA = 0.8f

    /** [title] in [color], muted. */
    fun styled(title: CharSequence, color: Int): CharSequence {
        val muted = ColorUtils.setAlphaComponent(color, (MUTED_ALPHA * 255).toInt())
        val out = SpannableStringBuilder(title)
        out.setSpan(ForegroundColorSpan(muted), 0, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        return out
    }

    /** True for the AI steps Keep it simple hides, as marked in the settings XML: Manga's Artifact removal, Everything else's Descreen. */
    fun aiStep(step: AiStep, kind: ChainKind): Boolean = when (kind) {
        ChainKind.MANGA -> step == AiStep.ARTIFACTS
        ChainKind.OTHER -> step == AiStep.DESCREEN
    }

    /**
     * Shows or hides every setting in [screen]'s sections: one in a [CollapsibleCategory.collapsed]
     * section is hidden, as is an advanced one while [simple]. A heading goes with the last setting
     * under it, and a section whose settings are all advanced is hidden whole while [simple].
     */
    fun apply(screen: PreferenceGroup, simple: Boolean) {
        for (i in 0 until screen.preferenceCount) {
            val section = screen.getPreference(i) as? PreferenceGroup ?: continue
            val collapsed = (section as? CollapsibleCategory)?.collapsed == true
            var heading: SettingsHeading? = null
            var headed = false
            var kept = false
            for (j in 0 until section.preferenceCount) {
                val pref = section.getPreference(j)
                if (pref is SettingsHeading) {
                    heading?.isVisible = headed
                    heading = pref
                    headed = false
                    continue
                }
                val keep = !(simple && isAdvanced(pref))
                kept = kept || keep
                pref.isVisible = keep && !collapsed
                headed = headed || pref.isVisible
            }
            heading?.isVisible = headed
            section.isVisible = kept
        }
    }

    /** Shows [pref] with its heading and section, though [apply] hid them. */
    fun show(pref: Preference) {
        pref.isVisible = true
        if (pref !is SettingsHeading) SettingsHeading.over(pref)?.isVisible = true
        pref.parent?.isVisible = true
    }
}
