package minty.emanata.data

import android.content.Context
import minty.emanata.files.Transfer

/**
 * Has the covers of the folders above what one operation changes forgotten by [forget] ([Thumbs.forgetAbove]),
 * which looks through every cover kept: as the operation first changes something in a folder, and, where it
 * changed more there, once more as it ends, for a cover made of it meanwhile.
 */
class CoversAbove(private val forget: (paths: List<String>) -> Unit) {
    constructor(context: Context) : this({ paths -> Thumbs.forgetAbove(context, *paths.toTypedArray()) })

    /** A path changed in each folder, by the folder. */
    private val seen = HashMap<String, String>()

    /** The folders changed since their covers were forgotten. */
    private val again = HashSet<String>()

    /** The items at [paths] were put there or taken away. Blocking. */
    fun changed(vararg paths: String) {
        val new = paths.filter { path ->
            val folder = Transfer.parentOf(path)
            (seen.putIfAbsent(folder, path) == null).also { if (!it) again += folder }
        }
        if (new.isNotEmpty()) forget(new)
    }

    /** The operation changes nothing more. Blocking. */
    fun ended() {
        if (again.isNotEmpty()) forget(again.map(seen::getValue))
        again.clear()
    }
}
