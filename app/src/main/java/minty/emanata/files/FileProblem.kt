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

        /** An operation before its delete, which was to copy, move or convert it, did not finish. */
        KEPT,

        /** An operation before its delete, which was to convert it, had nothing to do. */
        NEEDLESS,

        /** A write into it stopped midway, and it could not be put back as it was yet. */
        UNRESTORED,

        /** Not all it holds can be listed. */
        DAMAGED,

        /** The folder it is in, or was to go to, takes no changes. */
        READ_ONLY,

        /** The connection turned metered before its turn, and its operation moves more than may go unasked. */
        LARGE,

        /** A file of an archive is not what the archive says it holds. */
        BROKEN,

        /** It could not be read, and nothing says why; so for the three below. */
        NOT_READ,
        NOT_MADE,
        NOT_RENAMED,
        NOT_DELETED
    }
}

/** This device cannot make JPEG XL images. */
class NoJpegXl : IOException("JPEG XL is not available")
