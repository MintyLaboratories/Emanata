package minty.emanata.net

import android.content.Context
import android.util.Base64
import minty.emanata.catalog.CatalogStore
import minty.emanata.data.BookIds
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.util.UUID

/**
 * The network shares and folders from other apps the user added, in the order added, kept in their own
 * preferences file; passwords and OPDS addresses are sealed by [box] (the Android Keystore) and
 * never stored in the clear. Each change tells [Remotes], which drops what it held.
 */
class ShareStore(context: Context, private val box: SecretBox = defaultBox) {
    private val files = context.applicationContext.filesDir
    private val sp = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** Every share; a password or an OPDS address that cannot be opened any more (keystore reset) reads as empty and lost. */
    fun all(): List<Share> {
        val arr = try {
            JSONArray(sp.getString(KEY_LIST, "[]") ?: "[]")
        } catch (e: JSONException) {
            JSONArray()
        }
        val out = ArrayList<Share>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id").takeIf { it.isNotEmpty() } ?: continue
            val path = when (o.optString(KEY_KIND)) {
                KIND_WEBDAV -> {
                    val secure = o.optBoolean(KEY_SECURE, true)
                    DavUrl(secure, o.optString("host"), o.optInt("port", DavUrl.defaultPort(secure)), o.optString("dir"))
                }
                KIND_ARCHIVE -> ArchiveAddress
                KIND_OPDS -> {
                    val secure = o.optBoolean(KEY_SECURE, true)
                    OpdsAddress(secure, o.optString("host"), o.optInt("port", DavUrl.defaultPort(secure)), unseal(o.optString(KEY_FEED))?.takeIf { it.isNotEmpty() })
                }
                KIND_DOCUMENTS -> DocTree(o.optString(KEY_URI).takeIf { it.isNotEmpty() } ?: continue)
                else -> SharePath(o.optString("host"), o.optInt("port", SharePath.DEFAULT_PORT), o.optString("share"), o.optString("dir"))
            }
            val password = unseal(o.optString("secret"))
            val lost = password == null || o.optBoolean(KEY_LOST)
            out.add(
                Share(
                    id, o.optString("name"), path, o.optString("user"), password.orEmpty(),
                    passwordLost = lost, thumbnails = o.optBoolean(KEY_THUMBNAILS, true), speed = ShareSpeed.of(o.optString(KEY_SPEED, null)),
                    writeBack = o.optBoolean(KEY_WRITE_BACK, false), encrypt = o.optBoolean(KEY_ENCRYPT, false)
                )
            )
        }
        return out
    }

    fun get(id: String): Share? = all().firstOrNull { it.id == id }

    /** Adds [share], or replaces the one with its id in place. What is kept of a catalog's books goes when it becomes another one ([another]). */
    fun put(share: Share) {
        synchronized(LOCK) {
            val list = all().toMutableList()
            val at = list.indexOfFirst { it.id == share.id }
            if (at >= 0 && another(list[at].path, share.path)) {
                dropBooks(share.id)
                // Another server's books may have the same paths.
                BookIds.removed(Remotes.rootOf(share.id))
            }
            if (at >= 0) list[at] = share else list.add(share)
            write(list)
        }
        Remotes.changed(share.id)
    }

    /**
     * True when OPDS catalog [now] is not [was] at a new address: on another host, or by another scheme
     * or port with another first feed, as of two servers on one host. A server that only moved to
     * HTTPS or another port keeps its feed's path, and one giving a new key its scheme and port.
     */
    private fun another(was: ShareAddress, now: ShareAddress): Boolean {
        if (was !is OpdsAddress) return false
        if (now !is OpdsAddress || !was.host.equals(now.host, ignoreCase = true)) return true
        return ShareForm.serverOf(was) != ShareForm.serverOf(now) && was.feed != null && now.feed != null && was.feed != now.feed
    }

    fun remove(id: String) {
        synchronized(LOCK) { write(all().filterNot { it.id == id }) }
        dropBooks(id)
        Remotes.changed(id)
    }

    private fun dropBooks(id: String) {
        if (id.isNotEmpty() && id.all { it.isLetterOrDigit() }) CatalogStore.dirIn(files, id).deleteRecursively()
    }

    private fun write(list: List<Share>) {
        val arr = JSONArray()
        for (s in list) {
            arr.put(
                JSONObject()
                    .put("id", s.id).put("name", s.name)
                    .put("host", s.path.host).put("port", s.path.port).put("dir", s.path.dir)
                    .apply {
                        when (val p = s.path) {
                            is SharePath -> put("share", p.share)
                            is DavUrl -> put(KEY_KIND, KIND_WEBDAV).put(KEY_SECURE, p.secure)
                            is DocTree -> put(KEY_KIND, KIND_DOCUMENTS).put(KEY_URI, p.uri)
                            ArchiveAddress -> put(KEY_KIND, KIND_ARCHIVE)
                            is OpdsAddress -> put(KEY_KIND, KIND_OPDS).put(KEY_SECURE, p.secure).put(KEY_FEED, seal(p.feed.orEmpty()))
                        }
                    }
                    .put("user", s.user).put("secret", seal(s.password))
                    .apply { if (s.passwordLost) put(KEY_LOST, true) }
                    .apply { if (!s.thumbnails) put(KEY_THUMBNAILS, false) }
                    .apply { if (s.speed != ShareSpeed.AUTO) put(KEY_SPEED, s.speed.key) }
                    .apply { if (s.writeBack) put(KEY_WRITE_BACK, true) }
                    .apply { if (s.encrypt) put(KEY_ENCRYPT, true) }
            )
        }
        sp.edit().putString(KEY_LIST, arr.toString()).commit()
    }

    private fun seal(password: String): String =
        if (password.isEmpty()) "" else Base64.encodeToString(box.seal(password.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)

    /** The password [secret] seals; null when it cannot be opened. */
    private fun unseal(secret: String): String? =
        if (secret.isEmpty()) "" else runCatching { String(box.open(Base64.decode(secret, Base64.NO_WRAP)), Charsets.UTF_8) }.getOrNull()

    companion object {
        private const val FILE = "shares"
        private const val KEY_LIST = "list"
        private const val KEY_LOST = "lost"
        private const val KEY_THUMBNAILS = "thumbnails"
        private const val KEY_SPEED = "speed"
        private const val KEY_WRITE_BACK = "writeBack"
        private const val KEY_ENCRYPT = "encrypt"

        /** How a share is reached: one of the kinds below, or absent for SMB. */
        private const val KEY_KIND = "kind"
        private const val KIND_WEBDAV = "webdav"
        private const val KIND_DOCUMENTS = "documents"
        private const val KIND_ARCHIVE = "archive"
        private const val KIND_OPDS = "opds"

        /** An OPDS catalog's path and query, sealed. */
        private const val KEY_FEED = "feed"

        /** The tree a [DocTree] share reads. */
        private const val KEY_URI = "uri"
        private const val KEY_SECURE = "secure"
        private val LOCK = Any()

        /** How passwords are sealed; tests stand in a key the JVM has. */
        @Volatile
        var defaultBox: SecretBox = AesGcmBox(KeystoreKey::get)

        /** A new id, unique among shares in practice: it names the share's root path, so it never changes. */
        fun newId(): String = UUID.randomUUID().toString().replace("-", "").take(ID_CHARS)

        private const val ID_CHARS = 12
    }
}
