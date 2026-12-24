package minty.emanata.ui

import androidx.lifecycle.ViewModel
import java.io.File

/**
 * Where the library's list ([ListActivity]) starts once another folder or tab shows, kept across
 * a recreate: at its top, or for a folder gone back up to, or back to from another tab, where it was left.
 */
class ListPlaces : ViewModel() {
    /** The first item shown: its [path], null for a header, its [position], and where its row starts below the list's top ([offset]). */
    data class Place(val path: String?, val position: Int, val offset: Int)

    /** The folder left last and those above it, by path. */
    private val left = HashMap<String, Place>()

    /** Where the list about to show starts; null once it does. */
    private var next: Place? = null

    /**
     * Folder [from], null for another tab, is left for folder [to], null for another tab. Its list was
     * [at], null when that is not worth coming back to; not looked at while the list still shows the one before it.
     */
    fun switch(from: String?, to: String?, at: Place?) {
        if (from != null && next == null) {
            if (at != null) left[from] = at else left.remove(from)
        }
        if (to != null) left.keys.retainAll { File(to).startsWith(File(it)) }
        next = to?.let(left::get) ?: TOP
    }

    /** Where the list shown now starts, told once; null when it stays where it is. */
    fun take(): Place? = next.also { next = null }

    private companion object {
        val TOP = Place(null, 0, 0)
    }
}
