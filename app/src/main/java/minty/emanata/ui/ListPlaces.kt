package minty.emanata.ui

import androidx.lifecycle.ViewModel
import java.io.File

/**
 * Where the library's lists ([ListActivity]) were left, kept across a recreate: each tab comes back there,
 * Browse also in a folder gone back up to; another folder starts at its top.
 */
class ListPlaces : ViewModel() {
    /** A list of the library: tab [tab]'s, for Browse that of folder [dir]. */
    data class Shown(val tab: Int, val dir: String?)

    /**
     * The first row shown: its item's [key] and the next one's ([RowChanges.keyOf]; null for a header), its [position],
     * where it starts below the list's top ([offset]) out of its [height], the [order] the list was in, and the [look] rows had, which
     * their heights go by.
     */
    data class Place(val key: String?, val next: String?, val position: Int, val offset: Int, val order: Any?, val height: Int = 1, val look: Any? = null) {
        /** True at the top of the list, which stays at its top whatever comes there. */
        val isTop: Boolean get() = position == 0 && offset >= 0

        /**
         * The position now of what this is the place of, as [find] tells of items by their keys (-1 for one gone), the first being at [first]:
         * its item's; the next one's when that is gone, or the one before that when it alone went to the front, as a book just read does in History;
         * the same position without either. A header stays the row before the next item while one [isHeader] there.
         */
        fun positionNow(first: Int, isHeader: (position: Int) -> Boolean, find: (key: String) -> Int): Int {
            val now = key?.let(find) ?: -1
            val after = next?.let(find) ?: -1
            return when {
                now >= 0 && (now != first || position <= first || after <= now + 1) -> now
                now >= 0 -> after - 1
                key == null && after > 0 && isHeader(after - 1) -> after - 1
                after >= 0 -> after
                else -> position
            }
        }
    }

    /** The lists left: of folders, only the one left last and those above it. */
    private val left = HashMap<Shown, Place>()

    /** Where the list about to show starts; null once it does. */
    private var next: Place? = null

    /** The list shown as its screen stopped, and where. */
    private var stopped: Pair<Shown, Place>? = null

    /** True while the list shown is not yet the one switched to. */
    val waits: Boolean get() = next != null

    /**
     * List [from] is left for [to]. It was [at], null when that is not worth coming back to; not looked
     * at while the list before it still shows.
     */
    fun switch(from: Shown, to: Shown, at: Place?) {
        if (next == null) {
            if (at != null) left[from] = at else left.remove(from)
        }
        if (to.dir != null) left.keys.retainAll { it.dir == null || File(to.dir).startsWith(File(it.dir)) }
        next = left[to] ?: TOP
    }

    /** Where the list shown now starts, told once; null when it stays where it is. */
    fun take(): Place? = next.also { next = null }

    /** The screen stops with list [shown] [at] a place, null when that is not worth coming back to. */
    fun stop(shown: Shown, at: Place?) {
        stopped = if (at == null || waits) null else shown to at
    }

    /** Where list [shown] was as the screen before this one stopped, told once; null when it was another list. */
    fun back(shown: Shown): Place? = stopped?.takeIf { it.first == shown }?.second.also { stopped = null }

    companion object {
        val TOP = Place(null, null, 0, 0, null)
    }
}
