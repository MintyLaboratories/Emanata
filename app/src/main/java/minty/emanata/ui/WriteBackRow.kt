package minty.emanata.ui

import android.view.View
import android.widget.TextView
import androidx.core.view.isVisible
import com.google.android.material.checkbox.MaterialCheckBox
import minty.emanata.R
import minty.emanata.net.ShareStore
import minty.emanata.net.WriteBack

/**
 * A Convert sheet's "Write back to share" row ([view] from `dialog_compact`) for books at [paths]
 * on one share: checked as last confirmed for that share ([minty.emanata.net.Share.writeBack]),
 * off for a new one; turned off with the reason when the share cannot be written
 * ([WriteBack.why]); gone for books on the device or on several shares.
 */
class WriteBackRow(view: View, paths: List<String>, private val shares: ShareStore) {
    private val box = view.findViewById<MaterialCheckBox>(R.id.convert_write_back)
    private val reason = view.findViewById<TextView>(R.id.convert_write_back_why)
    private val id = WriteBack.shareOf(paths)
    private val why = id?.let(shares::get)?.let(WriteBack::why)

    init {
        val share = id?.let(shares::get)
        box.isVisible = share != null
        box.isEnabled = share != null && why == null
        box.isChecked = box.isEnabled && share?.writeBack == true
        reason.isVisible = why != null
        reason.text = why?.let { view.context.getString(textOf(it)) }
    }

    /** Keeps the box's state as the share's choice where it could be chosen; true to write back. */
    fun confirm(): Boolean {
        if (!box.isVisible || !box.isEnabled) return false
        val now = id?.let(shares::get) ?: return false
        if (now.writeBack != box.isChecked) shares.put(now.copy(writeBack = box.isChecked))
        return box.isChecked
    }

    private fun textOf(why: WriteBack.Why): Int = when (why) {
        WriteBack.Why.APP_FOLDER -> R.string.write_back_why_app_folder
        WriteBack.Why.PASSWORD_LOST -> R.string.write_back_why_password
    }
}
