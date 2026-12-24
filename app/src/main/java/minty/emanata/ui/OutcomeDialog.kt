package minty.emanata.ui

import android.app.Dialog
import android.os.Bundle
import androidx.appcompat.app.AlertDialog
import androidx.core.os.bundleOf
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.FragmentActivity
import minty.emanata.R

/** Tells what a file operation came to until OK is tapped; kept across a rotation, as the outcome is told only once. */
class OutcomeDialog : DialogFragment() {
    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val args = requireArguments()
        return Immersive.follow(
            AlertDialog.Builder(requireContext())
                .setTitle(args.getString(ARG_TITLE))
                .setMessage(args.getString(ARG_TEXT))
                .setPositiveButton(R.string.ok, null)
                .create()
        )
    }

    companion object {
        private const val TAG = "outcome"
        private const val ARG_TITLE = "title"
        private const val ARG_TEXT = "text"

        /** Characters kept of a text: a screen's saved state holds about 1 MB, and more ends the app. */
        internal const val TEXT_MAX = 50_000

        /** Shows [text], under [title] if any, over [activity] and any outcome told before; over a stopped one, once it is back. */
        fun show(activity: FragmentActivity, title: String?, text: String) {
            val kept = if (text.length <= TEXT_MAX) text else text.take(TEXT_MAX) + "…"
            val dialog = OutcomeDialog().apply { arguments = bundleOf(ARG_TITLE to title, ARG_TEXT to kept) }
            activity.supportFragmentManager.beginTransaction().add(dialog, TAG).commitNowAllowingStateLoss()
        }
    }
}
