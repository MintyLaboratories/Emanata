package minty.emanata.net

/** Where a share lives: an SMB [SharePath], a WebDAV [DavUrl], or a [DocTree] another app serves. */
sealed interface ShareAddress {
    val host: String
    val port: Int

    /** The share's folder, `/`-separated, empty for its top. */
    val dir: String
}

/** How a share is reached; [DOCUMENTS] through another app ([DocTree]). */
enum class ShareKind { SMB, WEBDAV, DOCUMENTS }
