package minty.emanata.net

/**
 * A folder another app serves through Android's document layer: [uri] is the tree the
 * user picked in the system's folder picker (`content://authority/tree/id`). It has no
 * host, port or folder of its own: the app serving it decides what is inside.
 */
data class DocTree(val uri: String) : ShareAddress {
    override val host: String get() = ""
    override val port: Int get() = 0
    override val dir: String get() = ""

    override fun toString(): String = uri
}
