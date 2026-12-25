package minty.emanata.data

import java.text.Normalizer
import java.util.Locale

/** The [names] in a folder on a share as its listing gave them, asked instead of the share for each item. */
class ListedNames(private val names: Set<String>) {
    private val folded by lazy { names.mapTo(HashSet(), ::fold) }

    /**
     * Whether an item called [name] is there; null when only one spelled otherwise is, in another case or its
     * accents in another form: the share itself may take the one for the other.
     */
    fun has(name: String): Boolean? = when {
        name in names -> true
        fold(name) in folded -> null
        else -> false
    }

    private fun fold(name: String) = Normalizer.normalize(name, Normalizer.Form.NFC).lowercase(Locale.ROOT)
}
