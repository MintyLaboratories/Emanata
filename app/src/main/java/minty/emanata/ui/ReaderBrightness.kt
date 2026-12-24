package minty.emanata.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Resources
import android.provider.Settings
import android.view.Window
import android.view.WindowManager
import android.widget.CompoundButton
import android.widget.TextView
import com.google.android.material.slider.Slider
import minty.emanata.R
import minty.emanata.data.ScreenBrightness

/**
 * Screen brightness of the reader and the screens it opens on its pages (the Pages grid, Crop page),
 * asked for by each window for itself: the system's setting is only read, and every other screen has it.
 * Dialogs and sheets ask for nothing, so the system keeps the brightness of the window behind them.
 */
object ReaderBrightness {
    /** The top of Android's brightness setting, which starts at 1; some devices have a longer scale ([systemMax]). */
    private const val SYSTEM_MAX = 255

    /** Shows [window] at [brightness]. */
    fun apply(window: Window, brightness: ScreenBrightness) {
        val level = brightness.level ?: WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        val attributes = window.attributes
        if (attributes.screenBrightness == level) return
        attributes.screenBrightness = level
        window.attributes = attributes
    }

    /** The system's brightness now, in percent; null when it doesn't say. Adaptive brightness keeps the setting up to date from Android 9 on. */
    fun ofSystem(context: Context): Int? =
        runCatching { Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS) }.getOrNull()
            ?.let { ofSetting(it, systemMax()) }

    /** The system's [setting], of 1 to [max], in percent; null past [max], where its scale isn't known. */
    internal fun ofSetting(setting: Int, max: Int): Int? =
        if (setting > max) null else ScreenBrightness.percentOf((setting - 1) / (max - 1f))

    /** The top of this device's brightness setting: [SYSTEM_MAX], or its own when larger. */
    private fun systemMax(): Int {
        val res = Resources.getSystem()
        @SuppressLint("DiscouragedApi")
        val id = res.getIdentifier("config_screenBrightnessSettingMaximum", "integer", "android")
        val own = if (id == 0) null else runCatching { res.getInteger(id) }.getOrNull()
        return maxOf(SYSTEM_MAX, own ?: 0)
    }
}

/**
 * The Screen brightness control of the reader sheet and of Settings: [label] with the percentage, the
 * [auto] switch, and the [slider], whose every use turns Auto off. [onChange] hears each new brightness,
 * done once a drag ends, or at once for a key or a screen reader's step.
 */
class BrightnessControl(
    private val label: TextView,
    private val auto: CompoundButton,
    private val slider: Slider,
    private val onChange: (brightness: ScreenBrightness, done: Boolean) -> Unit
) {
    private var shown = ScreenBrightness()
    private var syncing = false
    private var sliding = false

    init {
        slider.clearOnChangeListeners()
        slider.clearOnSliderTouchListeners()
        slider.setLabelFormatter { percentText(it.toInt()) }
        slider.addOnChangeListener { _, value, fromUser ->
            if (fromUser) pick(ScreenBrightness(auto = false, percent = value.toInt()), done = !sliding)
        }
        slider.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: Slider) {
                sliding = true
            }

            override fun onStopTrackingTouch(slider: Slider) {
                sliding = false
                pick(shown.copy(auto = false), done = true)
            }
        })
        auto.setOnCheckedChangeListener { _, checked -> if (!syncing) pick(shown.copy(auto = checked), done = true) }
    }

    private fun pick(brightness: ScreenBrightness, done: Boolean) {
        show(brightness)
        onChange(brightness, done)
    }

    /** Shows [brightness]; Auto keeps the percentage it goes back to on the slider alone. */
    fun show(brightness: ScreenBrightness) {
        shown = brightness
        syncing = true
        auto.isChecked = brightness.auto
        syncing = false
        slider.value = brightness.percent.toFloat()
        val name = label.context.getString(R.string.screen_brightness)
        label.text = if (brightness.auto) name else name + DetailText.SEPARATOR + percentText(brightness.percent)
    }

    private fun percentText(percent: Int) = label.context.getString(R.string.screen_brightness_percent, percent)
}
