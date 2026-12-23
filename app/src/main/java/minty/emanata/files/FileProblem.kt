package minty.emanata.files

import java.io.IOException

/** Why a file operation on [name] stopped, for the user to be told plainly. */
class FileProblem(val kind: Kind, val name: String) : IOException("$kind: $name") {
    enum class Kind {
        /** What it would replace is the item itself, or holds it. */
        HOLDS_SOURCE,

        /** A folder its copy would go into, reached another way. */
        INTO_ITSELF,

        /** A link: links are not copied. */
        LINK,

        /** Its source changed while it was copied. */
        CHANGED,

        /** Its copy read back differs from the source. */
        DIFFERS,

        /** Its copy is missing or shorter than the source. */
        INCOMPLETE,

        /** Gone by the time its operation's turn came. */
        GONE,

        /** Changed, or another item in its place, by the time its operation's turn came. */
        ALTERED,

        /** Not all it holds can be listed. */
        DAMAGED,

        /** The folder it is in, or was to go to, takes no changes. */
        READ_ONLY,

        /** The connection turned metered before its turn, and its operation moves more than may go unasked. */
        LARGE
    }

    companion object {
        /** A path in a failure's message: from a `/` up to `: ` or the end. */
        private val PATH = Regex("""/[^\n]*?(?=: |$)""")

        /** [text] with each path in it cut to its last name, for the user. */
        fun namesOnly(text: String): String = PATH.replace(text) { m -> m.value.trimEnd('/').substringAfterLast('/') }
    }
}
