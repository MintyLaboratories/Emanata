package minty.emanata.ui

import android.content.Context
import android.util.AttributeSet
import android.widget.CompoundButton
import android.widget.TextView
import androidx.preference.Preference
import androidx.preference.PreferenceViewHolder
import com.google.android.material.slider.Slider
import minty.emanata.R
import minty.emanata.data.Prefs

/** The Screen brightness setting: a [BrightnessControl] over [Prefs.screenBrightness], stored when a drag ends. */
class ScreenBrightnessPreference @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : Preference(context, attrs) {

    init {
        layoutResource = R.layout.preference_screen_brightness
        isSelectable = false
    }

    override fun onBindViewHolder(holder: PreferenceViewHolder) {
        super.onBindViewHolder(holder)
        val prefs = Prefs(context)
        BrightnessControl(
            holder.findViewById(android.R.id.title) as TextView,
            holder.findViewById(R.id.screen_brightness_auto) as CompoundButton,
            holder.findViewById(R.id.screen_brightness) as Slider
        ) { brightness, done -> if (done) prefs.screenBrightness = brightness }.show(prefs.screenBrightness)
    }
}
