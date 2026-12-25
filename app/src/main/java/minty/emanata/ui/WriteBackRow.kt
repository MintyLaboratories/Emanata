package minty.emanata.ui

import android.util.Log
import android.view.View
import android.widget.TextView
import androidx.core.view.isVisible
import com.google.android.material.checkbox.MaterialCheckBox
import minty.emanata.R
import minty.emanata.net.Remotes
import minty.emanata.net.ShareStore
import minty.emanata.net.WriteBack

/**
 * A Convert sheet's "Write back to share" row ([view] from `dialog_compact`) for the books, or
 * folders to pack, among [paths] on shares, one box for all their shares: checked when each was last confirmed so
 * ([minty.emanata.net.Share.writeBack], off for a new one); turned off with the reason when none
 * can be written ([WriteBack.why]). Below it, that new files not written back go into [savedIn].
 * Gone with nothing on shares. [changed] hears the box change.
 */
class WriteBackRow(
    view: View,
    paths: List<String>,
    private val shares: ShareStore,
    savedIn: String = "",
    /** Says where new files go, in %1$s: of books, or of folders packed. */
    savedText: Int = R.string.convert_saved_in,
    private val changed: () -> Unit = {}
) {
    private val box = view.findViewById<MaterialCheckBox>(R.id.convert_write_back)
    private val reason = view.findViewById<TextView>(R.id.convert_write_back_why)
    private val saved = view.findViewById<TextView>(R.id.convert_saved_in)

    /** The shares they are on, read once: each read opens every share's password. */
    private val found = paths.mapNotNullTo(LinkedHashSet()) { Remotes.idOf(it) }.let { ids -> if (ids.isEmpty()) emptyList() else shares.all().filter { it.id in ids } }

    private val writable = found.filter { WriteBack.why(it) == null }

    init {
        box.isVisible = found.isNotEmpty()
        box.isEnabled = writable.isNotEmpty()
        box.isChecked = writable.isNotEmpty() && writable.all { it.writeBack }
        val why = found.firstNotNullOfOrNull(WriteBack::why)
        reason.isVisible = why != null
        reason.text = why?.let { view.context.getString(textOf(it)) }
        saved.text = view.context.getString(savedText, savedIn)
        show()
        box.setOnCheckedChangeListener { _, _ ->
            show()
            changed()
        }
    }

    /** Tells where new files go while any does not go back. */
    private fun show() {
        saved.isVisible = found.isNotEmpty() && writeBack().size < found.size
    }

    /** The ids of the shares new files go back to as the box is now. */
    fun writeBack(): Set<String> = if (box.isEnabled && box.isChecked) writable.mapTo(LinkedHashSet()) { it.id } else emptySet()

    /** [writeBack], the box kept as the choice of each share it could be chosen for; it counts now also where it cannot be stored. */
    fun confirm(): Set<String> {
        for (share in writable) if (share.writeBack != box.isChecked) {
            runCatching { shares.put(share.copy(writeBack = box.isChecked)) }.onFailure { Log.w(TAG, "Keeping the choice failed", it) }
        }
        return writeBack()
    }

    companion object {
        private const val TAG = "WriteBackRow"

        /** Why a share cannot be written, as the user reads it. */
        fun textOf(why: WriteBack.Why): Int = when (why) {
            WriteBack.Why.APP_FOLDER -> R.string.write_back_why_app_folder
            WriteBack.Why.CATALOG -> R.string.write_back_why_catalog
            WriteBack.Why.PASSWORD_LOST -> R.string.write_back_why_password
        }
    }
}
