package minty.emanata.net

/**
 * Convert's "Write back to share" for books on a share: new books written beside the original
 * on the share, chosen per share and remembered ([Share.writeBack]). [why] says when the share
 * cannot be written, so the choice is shown turned off with that reason.
 */
object WriteBack {
    enum class Why {
        /** A folder another app serves: read only here ([DocFs]). */
        APP_FOLDER,

        /** Its password must be entered again: nothing signs in until then. */
        PASSWORD_LOST
    }

    /** Why new books cannot be written back to [share]; null when they can. */
    fun why(share: Share): Why? = when {
        share.kind == ShareKind.DOCUMENTS -> Why.APP_FOLDER
        share.passwordLost -> Why.PASSWORD_LOST
        else -> null
    }

    /** The id of the one share every path of [paths] is on; null when any is on the device, or they are on several. */
    fun shareOf(paths: List<String>): String? = paths.map { Remotes.idOf(it) }.distinct().singleOrNull()
}
