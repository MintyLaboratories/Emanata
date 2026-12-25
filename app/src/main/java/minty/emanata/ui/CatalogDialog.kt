package minty.emanata.ui

import android.annotation.SuppressLint
import android.app.Dialog
import android.content.DialogInterface
import android.os.Bundle
import android.util.Log
import android.view.View
import android.view.autofill.AutofillManager
import android.widget.CompoundButton
import android.widget.EditText
import androidx.appcompat.app.AlertDialog
import androidx.core.os.bundleOf
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import minty.emanata.R
import minty.emanata.net.OpdsAddress
import minty.emanata.net.Share
import minty.emanata.net.ShareForm
import minty.emanata.net.ShareKind
import minty.emanata.net.SharePath
import minty.emanata.net.ShareSpeed
import minty.emanata.net.ShareStore
import minty.emanata.util.AppDispatchers

/**
 * The form that adds an OPDS catalog, or edits one: name, address, user, password, and whether
 * covers are loaded. The address may hold a personal key, so an edit never shows the one stored:
 * it names the server, and a blank address keeps it. Saving stores the catalog as a share, its
 * address and password sealed, off the main thread, asks nothing of it, and tells the activity
 * ([LocationSheet.Host] or [Host]).
 */
class CatalogDialog : DialogFragment() {
    /** An activity showing the catalog itself. */
    interface Host {
        /** The catalog was edited. */
        fun onCatalogSaved()
    }

    private lateinit var form: View

    /** Set once "Clear password" was tapped. */
    private var clearing = false

    @SuppressLint("InflateParams") // A dialog's content has no parent yet.
    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val context = requireContext()
        val store = ShareStore(context)
        val previous = previous(store)
        clearing = savedInstanceState?.getBoolean(STATE_CLEARING) == true
        form = layoutInflater.inflate(R.layout.dialog_catalog, null)
        if (savedInstanceState == null && previous != null) {
            field(R.id.catalog_name).setText(previous.name)
            field(R.id.catalog_user).setText(previous.user)
            form.findViewById<CompoundButton>(R.id.catalog_thumbnails).isChecked = previous.thumbnails
        }
        field(R.id.catalog_address).doAfterTextChanged { showAddressHint(previous) }
        field(R.id.catalog_password).doAfterTextChanged { showAddressHint(previous) }
        showAddressHint(previous)
        if (previous != null) showPassword(previous)
        val dialog = AlertDialog.Builder(context)
            .setTitle(if (previous == null) R.string.opds_add_title else R.string.opds_edit_title)
            .setView(form)
            .setPositiveButton(R.string.save, null)
            .setNegativeButton(R.string.cancel) { _, _ -> dropAutofill() }
            .create()
        // Saving checks first, and a bad address keeps the form open.
        dialog.setOnShowListener {
            val button = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            button.setOnClickListener { save(store, button) }
        }
        return dialog
    }

    private fun previous(store: ShareStore): Share? = arguments?.getString(ARG_ID)?.let { store.get(it) }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_CLEARING, clearing)
    }

    override fun onCancel(dialog: DialogInterface) {
        dropAutofill()
        super.onCancel(dialog)
    }

    /** Ends the autofill session before the form closes, so no password manager offers to save what was typed. */
    private fun dropAutofill() {
        runCatching { context?.getSystemService(AutofillManager::class.java)?.cancel() }
    }

    private fun field(id: Int): EditText = form.findViewById(id)

    private fun text(id: Int): String = field(id).text?.toString().orEmpty()

    /**
     * The address's example, the server kept while it is blank, or one warning for one over plain
     * http ([httpWarning]), for the server kept too.
     */
    private fun showAddressHint(previous: Share?) {
        val typed = text(R.id.catalog_address)
        val address = (OpdsAddress.parse(typed) as? OpdsAddress.Parsed.Valid)?.address
        val password = text(R.id.catalog_password).isNotEmpty() || !clearing && previous != null && isStored(previous)
        val kept = (previous?.path as? OpdsAddress)?.takeIf { typed.isBlank() && !previous.addressLost }
        form.findViewById<TextInputLayout>(R.id.catalog_address_layout).helperText = when {
            address?.secure == false -> getString(httpWarning(address, password))
            typed.isBlank() && previous != null -> listOfNotNull(
                getString(if (previous.addressLost) R.string.opds_address_lost else R.string.opds_address_keep, previous.path.toString()),
                kept?.takeIf { !it.secure }?.let { getString(httpWarning(it, password)) }
            ).joinToString("\n")
            else -> getString(R.string.opds_address_hint)
        }
    }

    /** What [address], over plain http, is warned of: that the [password], when there is one, else that what may be a key in it can be read. */
    private fun httpWarning(address: OpdsAddress, password: Boolean): Int =
        if (!password && address.secrets.isNotEmpty()) R.string.opds_http_address_warning else ShareDialog.httpWarning(password)

    /** True when a password is saved for [previous], readable or not. */
    private fun isStored(previous: Share): Boolean = previous.password.isNotEmpty() || previous.passwordLost

    /** What is stored of [previous]'s password, and "Clear password" while there is one to clear. */
    private fun showPassword(previous: Share) {
        val stored = isStored(previous)
        val clear = form.findViewById<View>(R.id.catalog_password_clear)
        clear.isVisible = stored && !clearing
        clear.setOnClickListener {
            clearing = true
            field(R.id.catalog_password).text = null
            showPassword(previous)
            showAddressHint(previous)
        }
        form.findViewById<TextInputLayout>(R.id.catalog_password_layout).helperText = getString(
            when {
                clearing && stored -> R.string.share_password_cleared
                previous.passwordLost -> R.string.share_password_lost
                stored -> R.string.share_password_keep
                else -> R.string.share_password_none
            }
        )
    }

    /** Stores the catalog the form describes and closes the form; shows why instead when it cannot. */
    private fun save(store: ShareStore, button: View) {
        val addressLayout = form.findViewById<TextInputLayout>(R.id.catalog_address_layout)
        val passwordLayout = form.findViewById<TextInputLayout>(R.id.catalog_password_layout)
        val result = ShareForm.build(
            text(R.id.catalog_name), text(R.id.catalog_address), text(R.id.catalog_user), text(R.id.catalog_password), previous(store), ShareKind.OPDS,
            // Kept as fast: what each request waits is hidden by reading ahead.
            thumbnails = form.findViewById<CompoundButton>(R.id.catalog_thumbnails).isChecked, speed = ShareSpeed.FAST, clearPassword = clearing
        )
        when (result) {
            is ShareForm.Result.Invalid -> {
                val onPassword = result.problem == SharePath.Problem.PASSWORD_AGAIN
                addressLayout.error = if (onPassword) null else getString(problemText(result.problem))
                passwordLayout.error = if (onPassword) getString(R.string.share_problem_password_again) else null
            }
            is ShareForm.Result.Ok -> {
                addressLayout.error = null
                passwordLayout.error = null
                button.isEnabled = false
                lifecycleScope.launch {
                    // Finishes even when the form goes meanwhile: the catalog is stored or not, never half.
                    val stored = withContext(NonCancellable + AppDispatchers.io) { runCatching { store.put(result.share) } }
                    button.isEnabled = true
                    stored.onSuccess {
                        (activity as? LocationSheet.Host)?.onSharesChanged()
                        (activity as? Host)?.onCatalogSaved()
                        dropAutofill()
                        dismissAllowingStateLoss()
                    }.onFailure {
                        Log.w(TAG, "Storing the catalog failed", it)
                        passwordLayout.error = getString(ShareDialog.notSaved(it))
                    }
                }
            }
        }
    }

    companion object {
        private const val TAG = "catalog"
        private const val ARG_ID = "id"
        private const val STATE_CLEARING = "clearing"

        /** Opens the form over [activity]: a new catalog, or the one with share [id]. */
        fun show(activity: FragmentActivity, id: String?) {
            val fm = activity.supportFragmentManager
            if (fm.isStateSaved) return
            (fm.findFragmentByTag(TAG) as? DialogFragment)?.dismiss()
            CatalogDialog().apply { arguments = bundleOf(ARG_ID to id) }.show(fm, TAG)
        }

        /** The form open over [activity]; null when none is. */
        fun find(activity: FragmentActivity): CatalogDialog? = activity.supportFragmentManager.findFragmentByTag(TAG) as? CatalogDialog

        private fun problemText(problem: SharePath.Problem): Int = when (problem) {
            SharePath.Problem.EMPTY -> R.string.opds_problem_empty
            SharePath.Problem.INSECURE -> R.string.opds_problem_insecure
            else -> R.string.opds_problem_address
        }
    }
}
