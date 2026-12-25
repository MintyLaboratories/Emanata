package minty.emanata.ui

import android.os.Bundle
import androidx.core.os.bundleOf
import androidx.preference.ListPreferenceDialogFragmentCompat

/** A list setting's choices, read from the setting each time the dialog is made: what it saves would show in the language it was opened in. */
open class ChoiceDialog : ListPreferenceDialogFragmentCompat() {
    override fun onCreate(savedInstanceState: Bundle?) = super.onCreate(null)

    companion object {
        const val TAG = "choice"

        /** The choices of the [androidx.preference.ListPreference] keyed [key]. */
        fun of(key: String) = ChoiceDialog().apply { arguments = bundleOf("key" to key) }
    }
}
