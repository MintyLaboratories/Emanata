package minty.emanata.ui

import android.os.Bundle
import android.view.View
import android.widget.CheckBox
import android.widget.RadioButton
import android.widget.TextView
import androidx.annotation.VisibleForTesting
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import minty.emanata.R
import minty.emanata.data.Prefs
import minty.emanata.data.StorageRoots
import minty.emanata.net.MeteredStart
import minty.emanata.net.MeteredUse

/**
 * The first launch's questions, in [view] beside the first calibration
 * ([CalibrationScreenActivity]): the device's Location, whether AI model downloads ask, and
 * what may use a metered connection. Each answer is stored as it is given, and the library
 * opens at a Location picked ([Prefs.locationPicked]). The folder picker open over it comes
 * back, at its folder, on a screen made again with what [save] kept in [saved]. Nothing here
 * moves on its own: calibration is timing.
 */
class OnboardingForm(
    private val activity: AppCompatActivity,
    private val view: View,
    saved: Bundle?
) {
    private val prefs = Prefs(activity)

    /** The device's storage alone: its Location is never on another volume or a share. */
    private val device = StorageRoots.list(activity).first()

    private val folder: TextView = view.findViewById(R.id.onboarding_folder)
    private val meteredAsk: CheckBox = view.findViewById(R.id.onboarding_metered_ask)
    private val models = mapOf(true to R.id.onboarding_models_ask, false to R.id.onboarding_models_never)
    private val metered = mapOf(
        MeteredUse.NONE to R.id.onboarding_metered_none,
        MeteredUse.LIMITED to R.id.onboarding_metered_limited,
        MeteredUse.FULL to R.id.onboarding_metered_full
    )

    /** The folder picker last opened. */
    @VisibleForTesting
    var picker: FolderPicker? = null
        private set

    init {
        view.visibility = View.VISIBLE
        view.findViewById<TextView>(R.id.onboarding_location_hint).text = activity.getString(R.string.onboarding_location_hint, device.name)
        val asks = activity.resources.getStringArray(R.array.model_ask_entries)
        view.findViewById<View>(R.id.onboarding_choose).setOnClickListener { pick(prefs.locationStart(device.path)) }
        for ((ask, id) in models) radio(id).apply {
            text = asks[if (ask) 0 else 1]
            setOnClickListener { prefs.modelAsk = ask }
        }
        for ((use, id) in metered) radio(id).setOnClickListener {
            prefs.meteredUse = use
            show()
        }
        meteredAsk.setOnClickListener { prefs.meteredStart = if (meteredAsk.isChecked) MeteredStart.ASK else MeteredStart.ALLOW }
        show()
        saved?.getString(STATE_PICKER)?.let(::pick)
    }

    private fun radio(id: Int): RadioButton = view.findViewById(id)

    /** Shows the answers as stored. */
    fun show() {
        folder.text = FolderPicker.describe(activity, prefs.locationStart(device.path))
        radio(models.getValue(prefs.modelAsk)).isChecked = true
        prefs.meteredUse?.let { radio(metered.getValue(it)).isChecked = true }
        meteredAsk.isChecked = prefs.meteredStart == MeteredStart.ASK
        meteredAsk.isEnabled = !prefs.meteredNone
    }

    /** Browses the device from [path] for its Location, making a folder if wanted. */
    private fun pick(path: String) {
        picker?.browser?.close()
        picker = FolderPicker(activity, activity.lifecycleScope, forLocation = true, listRoots = { listOf(device) }) { picked ->
            prefs.setLocationStart(device.path, picked)
            prefs.locationPicked = true
            show()
        }.also { it.browseFrom(path) }
    }

    /** Keeps the open picker's folder in [out]. */
    fun save(out: Bundle) {
        val browser = picker?.browser?.takeIf { it.isOpen } ?: return
        out.putString(STATE_PICKER, browser.shown?.absolutePath ?: prefs.locationStart(device.path))
    }

    /** Closes the picker with its screen. */
    fun release() {
        picker?.browser?.close()
    }

    private companion object {
        const val STATE_PICKER = "onboarding_picker"
    }
}
