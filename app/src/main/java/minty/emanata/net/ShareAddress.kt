package minty.emanata.net

/** Where a share lives: an SMB [SharePath], a WebDAV [DavUrl], a [DocTree] another app serves, or an online catalog ([CatalogAddress]). */
sealed interface ShareAddress {
    val host: String
    val port: Int

    /** The share's folder, `/`-separated, empty for its top. */
    val dir: String
}

/** How a share is reached; [DOCUMENTS] through another app ([DocTree]). */
enum class ShareKind {
    SMB, WEBDAV, DOCUMENTS, ARCHIVE, OPDS;

    /** True for an online catalog: browsed on its own screen, read only. */
    val isCatalog: Boolean get() = this == ARCHIVE || this == OPDS
}
