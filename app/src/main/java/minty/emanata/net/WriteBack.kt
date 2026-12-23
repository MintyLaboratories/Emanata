package minty.emanata.net

/**
 * Convert's "Write back to share" for books on a share: new books written beside the original
 * on the share, or in its place, chosen per share and remembered ([Share.writeBack]). [why] says when the share
 * cannot be written, so the choice is shown turned off with that reason.
 */
object WriteBack {
    enum class Why {
        /** A folder another app serves: read only here ([DocFs]). */
        APP_FOLDER,

        /** An online catalog. */
        CATALOG,

        /** Its password must be entered again: nothing signs in until then. */
        PASSWORD_LOST
    }

    /** Why new books cannot be written back to [share]; null when they can. */
    fun why(share: Share): Why? = when {
        share.kind == ShareKind.DOCUMENTS -> Why.APP_FOLDER
        share.kind.isCatalog -> Why.CATALOG
        share.passwordLost -> Why.PASSWORD_LOST
        else -> null
    }

    /** Why the book at [path] cannot be replaced where it is, by its share; null when it can, and off shares. */
    fun whyAt(path: String): Why? = Remotes.idOf(path)?.let(Remotes::share)?.let(::why)
}
