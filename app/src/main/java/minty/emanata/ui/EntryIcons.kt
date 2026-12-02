package minty.emanata.ui

import android.content.Context
import com.google.android.material.color.MaterialColors
import minty.emanata.R
import minty.emanata.data.BookEntry
import minty.emanata.data.EntryType

/** The type icon a library entry shows while it has no cover, and its tint. */
object EntryIcons {
    fun iconFor(item: BookEntry): Int = when {
        item.isDir -> R.drawable.ic_folder
        item.type == EntryType.PDF -> R.drawable.ic_picture_as_pdf
        item.type == EntryType.ARCHIVE -> R.drawable.ic_auto_stories
        item.type == EntryType.IMAGE -> R.drawable.ic_image
        else -> R.drawable.ic_file
    }

    /** The theme role [item]'s icon is tinted with. */
    fun tintRoleFor(item: BookEntry): Int = when {
        item.isDir -> R.attr.colorIconFolder
        item.type == EntryType.PDF -> R.attr.colorIconPdf
        item.type == EntryType.ARCHIVE -> R.attr.colorIconArchive
        item.type == EntryType.IMAGE -> R.attr.colorIconImage
        else -> com.google.android.material.R.attr.colorOnSurfaceVariant
    }

    fun tintFor(context: Context, item: BookEntry): Int = MaterialColors.getColor(context, tintRoleFor(item), "EntryIcons")
}
