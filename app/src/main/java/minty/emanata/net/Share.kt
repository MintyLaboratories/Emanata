package minty.emanata.net

/**
 * A network share the user added: browsed as a storage root at [root] under [name],
 * over SMB or WebDAV as its [path] says. On SMB, [user] may name a domain
 * (`DOMAIN\user`), and an empty one signs in anonymously or as a guest; on WebDAV, an
 * empty user and password sign in as no one.
 * An online catalog ([CatalogAddress]) is one too, its books in folders below [root].
 * [passwordLost] says the stored password can no longer be opened (the keystore was
 * reset, or the share came from another device): it is never signed in with until
 * entered again. Without [thumbnails], covers of its books are not made (for slow drives).
 * [speed] says whether it counts as slow ([ShareSpeeds]). [writeBack] is Convert's
 * "Write back to share" as last confirmed for its books ([WriteBack]); off for a new share.
 * With [encrypt], an SMB share is reached encrypted or not at all ([SmbFs]).
 */
data class Share(
    val id: String,
    val name: String,
    val path: ShareAddress,
    val user: String,
    val password: String,
    val passwordLost: Boolean = false,
    val thumbnails: Boolean = true,
    val speed: ShareSpeed = ShareSpeed.AUTO,
    val writeBack: Boolean = false,
    val encrypt: Boolean = false
) {
    val kind: ShareKind get() = when (path) {
        is DavUrl -> ShareKind.WEBDAV
        is DocTree -> ShareKind.DOCUMENTS
        is SharePath -> ShareKind.SMB
        ArchiveAddress -> ShareKind.ARCHIVE
        is OpdsAddress -> ShareKind.OPDS
    }

    /** True for a catalog whose address must be entered again ([OpdsAddress.feed]): it is not asked until then. */
    val addressLost: Boolean get() = path is OpdsAddress && path.feed == null

    /** True when a password or an address that may hold a key is kept for it. */
    val hasSecret: Boolean get() = password.isNotEmpty() || (path as? OpdsAddress)?.feed != null

    /** The share's top as the app's paths spell it. */
    val root: String get() = Remotes.rootOf(id)

    /** The domain [user] names before a `\`, or empty. */
    val domain: String get() = if ('\\' in user) user.substringBefore('\\') else ""

    /** [user] without its domain. */
    val account: String get() = user.substringAfter('\\')

    /** Hides the password from logs and crash reports. */
    override fun toString(): String = "Share(id=$id, name=$name, path=$path, user=$user)"
}

/** Whether a share counts as slow: as measured ([AUTO]), or as the user says. Stored by [key]. */
enum class ShareSpeed(val key: String) {
    AUTO("auto"), FAST("fast"), SLOW("slow");

    companion object {
        fun of(key: String?): ShareSpeed = entries.firstOrNull { it.key == key } ?: AUTO
    }
}
