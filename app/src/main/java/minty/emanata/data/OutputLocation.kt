package minty.emanata.data

import android.os.Environment
import minty.emanata.files.FileProblem
import java.io.File

/**
 * Where new books go that cannot go beside the books they are made from: folder [FOLDER]
 * in the folder chosen ([Prefs.outputLocation]), by default where the device's storage opens
 * ([Prefs.locationStart]). On the device, an SD card or a USB drive, never on a share.
 */
object OutputLocation {
    /** The folder's name on storage; lists show it as [minty.emanata.R.string.converted_folder]. */
    const val FOLDER = "!Converted"

    /** Folder [dir] for new books, there or not; [fellBack] when it is not where the user chose, which is gone or read-only. */
    data class Place(val dir: File, val fellBack: Boolean)

    /** Where new books go now; nothing is made. [device] is the top of the device's storage. */
    fun place(prefs: Prefs, device: File = Environment.getExternalStorageDirectory()): Place {
        val chosen = prefs.outputLocation?.let(::File)
        if (chosen != null && takesFiles(chosen)) return Place(File(chosen, FOLDER), fellBack = false)
        return Place(File(start(prefs, device), FOLDER), fellBack = chosen != null)
    }

    /** [place], its folder made: called as the first book is written there. Fails when it cannot be. */
    fun make(prefs: Prefs, device: File = Environment.getExternalStorageDirectory()): Place {
        val place = place(prefs, device)
        if (made(place.dir)) return place
        val instead = Place(File(start(prefs, device), FOLDER), fellBack = true)
        if (instead.dir != place.dir && made(instead.dir)) return instead
        throw FileProblem(FileProblem.Kind.NOT_MADE, place.dir.name)
    }

    /** True when new files can be written into folder [dir]. */
    fun takesFiles(dir: File): Boolean = dir.isDirectory && dir.canWrite()

    /** Where the device's storage opens, else its top [device]. */
    internal fun start(prefs: Prefs, device: File): File = File(prefs.locationStart(device.path)).takeIf(::takesFiles) ?: device

    private fun made(dir: File): Boolean = dir.isDirectory || dir.mkdir() || dir.isDirectory
}
