package minty.emanata.ui

import android.content.Context
import android.text.TextUtils
import android.view.LayoutInflater
import android.view.View
import android.view.autofill.AutofillManager
import android.widget.CheckBox
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.ViewModel
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import minty.emanata.R
import minty.emanata.net.AesGcmBox
import minty.emanata.util.AppDispatchers
import minty.emanata.util.Backup

/**
 * The password typed for a backup while its file is picked or the screen is made again: kept in
 * memory only, never with the screen's saved state, so it is gone when the app is stopped meanwhile.
 */
class BackupPassword : ViewModel() {
    private var typed: CharArray? = null

    /** Keeps [password] in place of the one before. */
    fun hold(password: CharArray?) {
        typed?.fill('\u0000')
        typed = password
    }

    /** The password kept, handed over: its taker wipes it. */
    fun take(): CharArray? = typed.also { typed = null }

    override fun onCleared() = hold(null)
}

/** The backup being restored while its password is asked for: in memory only, and kept while the screen is made again, as by turning the device. */
class LockedBackup : ViewModel() {
    /** Null when no password is to be asked for. */
    val content = MutableStateFlow<Backup.Content?>(null)
}

/** The dialogs that ask for a backup's password. */
object BackupDialogs {
    /**
     * Asks before an export, saying what stays readable in the file. With share passwords [saved], offers
     * a password that locks them and "Without passwords", and says where they work without one:
     * nowhere, unless this device can seal them ([sealable]). [export] gets whether they go along,
     * and the password typed, if any, to wipe once used. The field starts with [typed], which is wiped.
     */
    fun askExport(context: Context, saved: Boolean, sealable: Boolean, typed: CharArray? = null, export: (withPasswords: Boolean, password: CharArray?) -> Unit): AlertDialog {
        val form = LayoutInflater.from(context).inflate(R.layout.dialog_backup, null)
        form.findViewById<TextView>(R.id.dialog_message).setText(R.string.backup_readable)
        val layout = form.findViewById<TextInputLayout>(R.id.backup_password_layout)
        val field = form.findViewById<EditText>(R.id.backup_password)
        val without = form.findViewById<CheckBox>(R.id.dialog_check)
        val unlocked = context.getString(if (sealable) R.string.backup_password_hint else R.string.backup_password_hint_unsealable)
        layout.hint = context.getString(R.string.backup_password)
        layout.helperText = unlocked
        layout.visibility = if (saved) View.VISIBLE else View.GONE
        without.setText(R.string.backup_without_passwords)
        without.visibility = layout.visibility
        without.setOnCheckedChangeListener { _, checked ->
            layout.isEnabled = !checked
            layout.helperText = if (checked) context.getString(R.string.backup_without_passwords_hint) else unlocked
        }
        field.fill(typed)
        return AlertDialog.Builder(context)
            .setTitle(R.string.pref_backup)
            .setView(form)
            .setPositiveButton(R.string.backup_export) { _, _ ->
                dropAutofill(context)
                val password = if (saved && !without.isChecked) field.typed() else null
                export(!without.isChecked && (sealable || password != null), password)
            }
            .setNegativeButton(R.string.cancel) { _, _ -> dropAutofill(context) }
            .setOnCancelListener { dropAutofill(context) }
            .show()
    }

    /**
     * Asks for the password that opens [content]'s share passwords, again while it is wrong, then
     * calls [restore] with what opens them, or with null for Skip; or [cancel], to restore nothing.
     * The field starts with [typed], which is wiped.
     */
    fun askUnlock(context: Context, scope: CoroutineScope, content: Backup.Content, typed: CharArray? = null, cancel: () -> Unit, restore: (unlocked: AesGcmBox?) -> Unit): AlertDialog {
        val canceled = {
            dropAutofill(context)
            cancel()
        }
        val form = LayoutInflater.from(context).inflate(R.layout.dialog_backup, null)
        form.findViewById<TextView>(R.id.dialog_message).setText(R.string.backup_locked_msg)
        val layout = form.findViewById<TextInputLayout>(R.id.backup_password_layout)
        val field = form.findViewById<EditText>(R.id.backup_password)
        layout.hint = context.getString(R.string.share_password)
        val dialog = AlertDialog.Builder(context)
            .setTitle(R.string.backup_locked_title)
            .setView(form)
            .setPositiveButton(R.string.backup_unlock, null)
            .setNeutralButton(R.string.backup_unlock_skip) { _, _ ->
                dropAutofill(context)
                restore(null)
            }
            .setNegativeButton(R.string.cancel) { _, _ -> canceled() }
            .setOnCancelListener { canceled() }
            .show()
        val button = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        button.isEnabled = false
        field.doAfterTextChanged {
            layout.error = null
            button.isEnabled = !it.isNullOrEmpty()
        }
        field.fill(typed)
        button.setOnClickListener {
            val password = field.typed() ?: return@setOnClickListener
            button.isEnabled = false
            layout.isEnabled = false
            scope.launch {
                // Runs, and so wipes the password, even when the screen closes at once.
                val unlocked = withContext(NonCancellable + AppDispatchers.io) { content.unlock(password) }
                // Skipped or canceled meanwhile.
                if (!dialog.isShowing) return@launch
                if (unlocked != null) {
                    dropAutofill(context)
                    dialog.dismiss()
                    restore(unlocked)
                } else {
                    layout.isEnabled = true
                    button.isEnabled = true
                    layout.error = context.getString(R.string.backup_password_wrong)
                    field.requestFocus()
                }
            }
        }
        return dialog
    }

    /** The password typed in [dialog], one of these, to wipe once used; null when none is. */
    fun typedIn(dialog: AlertDialog): CharArray? = dialog.findViewById<EditText>(R.id.backup_password)?.typed()

    /** Puts [password] here, the cursor after it, and wipes it. */
    private fun EditText.fill(password: CharArray?) {
        if (password == null) return
        setText(password, 0, password.size)
        setSelection(text.length)
        password.fill('\u0000')
    }

    /** What is typed here, without a copy in a String, which could not be wiped; null when nothing is. */
    private fun EditText.typed(): CharArray? {
        val text = text ?: return null
        return if (text.isEmpty()) null else CharArray(text.length).also { TextUtils.getChars(text, 0, text.length, it, 0) }
    }

    /** Ends the autofill session before the dialog closes, so no password manager offers to save the password. */
    private fun dropAutofill(context: Context) {
        runCatching { context.getSystemService(AutofillManager::class.java)?.cancel() }
    }
}
