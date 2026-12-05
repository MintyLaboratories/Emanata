package minty.emanata.ui

import android.content.Context
import android.os.Build
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.util.AttributeSet
import android.view.View
import androidx.core.graphics.ColorUtils
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceGroup
import androidx.preference.PreferenceViewHolder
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
     * section is hidden, as is an advanced one while [simple].
     */
    fun apply(screen: PreferenceGroup, simple: Boolean) {
        for (i in 0 until screen.preferenceCount) {
            val section = screen.getPreference(i) as? PreferenceGroup ?: continue
            val collapsed = (section as? CollapsibleCategory)?.collapsed == true
            for (j in 0 until section.preferenceCount) {
                val pref = section.getPreference(j)
                pref.isVisible = !collapsed && !(simple && isAdvanced(pref))
            }
        }
    }
}
