package minty.emanata.ui

import minty.emanata.data.Prefs
import minty.emanata.files.FileProblem
import minty.emanata.files.FileSpaces
import minty.emanata.files.Transfer
import minty.emanata.net.NetPolicy
import minty.emanata.net.RemoteException
import minty.emanata.net.RemoteFile
import minty.emanata.net.Remotes

/**
 * Whether a queued operation may go on over the connection as it is by its turn, and at each of its
 * items: metered by then, it follows "Actions I start on metered connections" as the tap that
 * started it did ([NetPolicy.start]). A size the user was asked about and agreed to ([largeOk]) is
 * not asked about again; [weigh] gives the bytes the items from one on move.
 */
internal class MeteredTurn(private val prefs: Prefs, private val largeOk: Boolean, private val weigh: (first: Int) -> Long) {
    /** The bytes the items left moved when weighed; negative until then. */
    private var bytes = -1L

    /**
     * Fails when item [index], [name], between [paths] may not move now: as metered where such
     * actions are blocked, as large where the user would be asked first. Blocking: weighs what is
     * left the first time that matters.
     */
    fun check(index: Int, name: String, vararg paths: String) {
        if (paths.none(Remotes::overNetwork)) return
        val rules = prefs.netRules
        val start = NetPolicy.startNow(Long.MAX_VALUE, rules)
        if (start == NetPolicy.Start.BLOCK) throw RemoteException(RemoteException.Reason.METERED)
        if (start == NetPolicy.Start.RUN || largeOk) return
        if (bytes < 0) bytes = weigh(index)
        if (NetPolicy.startNow(bytes, rules) == NetPolicy.Start.ASK) throw FileProblem(FileProblem.Kind.LARGE, name)
    }

    companion object {
        /** How many times a book written back crosses its connection: fetched, uploaded, read back. */
        private const val WRITTEN_BACK_TRIPS = 3

        /**
         * The bytes converting the books, and folders to pack, at [paths] moves over the network: each
         * once, one on a share among [back] twice more, and once more where [again] says so. Blocking.
         */
        fun converting(paths: List<String>, back: Set<String>, again: (String) -> Boolean = { false }): Long =
            paths.filter(Remotes::overNetwork).sumOf { path -> weightOf(path) * ((if (Remotes.idOf(path) in back) WRITTEN_BACK_TRIPS else 1) + if (again(path)) 1 else 0) }

        /** The bytes pasting the items at [paths] into [targetDir] moves: none within one space, nor for one that cannot be looked at. Blocking. */
        fun pasting(paths: List<String>, targetDir: String): Long {
            val to = FileSpaces.of(targetDir)
            return paths.sumOf { path ->
                val from = FileSpaces.of(path)
                if (from.sameAs(to)) 0L
                else runCatching { from.stat(path)?.let { Transfer.bytesOf(from, path, it, ::weightOf) } }.getOrNull() ?: 0L
            }
        }

        /** The bytes fetching what is at [path] takes, asked of its share where not known ([RemoteFile.weight]): a book's, or those of the files right in a folder. Blocking. */
        fun weightOf(path: String): Long {
            val item = Remotes.file(path)
            val files = if (item.isDirectory) item.listFiles().orEmpty().asList() else listOf(item)
            return files.sumOf { if (it is RemoteFile) it.weight() else it.length() }
        }
    }
}
