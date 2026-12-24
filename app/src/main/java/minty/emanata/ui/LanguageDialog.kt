package minty.emanata.ui

import android.app.Dialog
import android.os.Bundle
import androidx.appcompat.app.AlertDialog
import androidx.core.os.bundleOf
import androidx.preference.ListPreferenceDialogFragmentCompat
import minty.emanata.R
import minty.emanata.util.Languages

/** The Language setting's list, ending in a line that says what a machine translation's asterisk means. */
class LanguageDialog : ListPreferenceDialogFragmentCompat() {
    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val dialog = super.onCreateDialog(savedInstanceState) as AlertDialog
        if (Languages.shipped.none { it.machine }) return dialog
        // Made now: its list is there only then.
        dialog.create()
        dialog.listView.addFooterView(dialog.layoutInflater.inflate(R.layout.item_language_note, dialog.listView, false), null, false)
        return dialog
    }

    companion object {
        const val KEY = "pref_locale"
        const val TAG = "language"

        fun of() = LanguageDialog().apply { arguments = bundleOf("key" to KEY) }
    }
}
