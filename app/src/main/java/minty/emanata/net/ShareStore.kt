package minty.emanata.net

import android.content.Context
import android.util.Base64
import minty.emanata.catalog.CatalogStore
import minty.emanata.data.BookIds
import minty.emanata.data.LocationSpace
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.util.UUID

/**
 * The network shares and folders from other apps the user added, in the order added, kept in their own
 * preferences file; passwords and OPDS addresses are sealed by [box] (the Android Keystore) and
 * never stored in the clear. Each change tells [Remotes], which drops what it held.
 */
class ShareStore(context: Context, private val box: SecretBox = defaultBox) {
    private val app = context.applicationContext
    private val files = app.filesDir
    private val sp = app.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** The list could not be written to the device's storage, as with no space left. */
    class NotStored : IOException("The shares could not be stored")

    /** Every share; a password or an OPDS address that cannot be opened any more (keystore reset) reads as empty and lost, and [unopened] is told. */
    fun all(unopened: () -> Unit = {}): List<Share> = rows().mapNotNull { shareOf(it, unopened) }

    /** The shares as stored, each with its ID. */
    private fun rows(): List<JSONObject> {
        val arr = try {
            JSONArray(sp.getString(KEY_LIST, "[]") ?: "[]")
        } catch (e: JSONException) {
            JSONArray()
        }
        return (0 until arr.length()).mapNotNull(arr::optJSONObject).filter { idOf(it).isNotEmpty() }
    }

    private fun idOf(row: JSONObject): String = row.optString("id")

    /** The share row [o] stores, [unopened] told of each secret that cannot be opened; null for one of no use. */
    private fun shareOf(o: JSONObject, unopened: () -> Unit = {}): Share? {
        fun opened(key: String): String? = unseal(o.optString(key)).also { if (it == null) unopened() }
        val path = when (o.optString(KEY_KIND)) {
            KIND_WEBDAV -> {
                val secure = o.optBoolean(KEY_SECURE, true)
                DavUrl(secure, o.optString("host"), o.optInt("port", DavUrl.defaultPort(secure)), o.optString("dir"))
            }
            KIND_ARCHIVE -> ArchiveAddress
            KIND_OPDS -> {
                val secure = o.optBoolean(KEY_SECURE, true)
                OpdsAddress(secure, o.optString("host"), o.optInt("port", DavUrl.defaultPort(secure)), opened(KEY_FEED)?.takeIf { it.isNotEmpty() })
            }
            KIND_DOCUMENTS -> DocTree(o.optString(KEY_URI).takeIf { it.isNotEmpty() } ?: return null)
            else -> SharePath(o.optString("host"), o.optInt("port", SharePath.DEFAULT_PORT), o.optString("share"), o.optString("dir"))
        }
        val password = opened(KEY_SECRET)
        val lost = password == null || o.optBoolean(KEY_LOST)
        return Share(
            idOf(o), o.optString("name"), path, o.optString("user"), password.orEmpty(),
            passwordLost = lost, thumbnails = o.optBoolean(KEY_THUMBNAILS, true), speed = ShareSpeed.of(o.optString(KEY_SPEED, null)),
            writeBack = o.optBoolean(KEY_WRITE_BACK, false), encrypt = o.optBoolean(KEY_ENCRYPT, false)
        )
    }

    fun get(id: String): Share? = all().firstOrNull { it.id == id }

    /**
     * Adds [share], or replaces the one with its id in place; the others stay as stored, also while their
     * secrets cannot be opened, as does what [share] itself lost ([keepLost]). What is kept of a catalog's
     * books goes when it becomes another one ([another]), and the free space told of the share ([LocationSpace]) in any case. Throws, changing nothing: [NotStored], or what sealing its secrets failed with.
     */
    fun put(share: Share) {
        synchronized(LOCK) {
            val list = rows().toMutableList()
            val at = list.indexOfFirst { idOf(it) == share.id }
            val row = rowOf(share)
            val before = list.getOrNull(at)?.let { shareOf(it) }
            if (before != null) keepLost(row, share, list[at], before)
            if (at >= 0) list[at] = row else list.add(row)
            write(list)
            if (before != null && another(before.path, share.path)) {
                dropBooks(share.id)
                // Another server's books may have the same paths.
                BookIds.removed(Remotes.rootOf(share.id))
            }
        }
        LocationSpace(app).remove(Remotes.rootOf(share.id))
        Remotes.changed(share.id)
    }

    /**
     * Leaves in [row], which stores [now], the password and address [now] lost as [stored] has them sealed
     * for the same server, the password for the same user too: they may open again. [stored] reads as [was].
     */
    private fun keepLost(row: JSONObject, now: Share, stored: JSONObject, was: Share) {
        if (ShareForm.serverOf(was.path) != ShareForm.serverOf(now.path)) return
        if (now.addressLost) row.put(KEY_FEED, stored.optString(KEY_FEED))
        val secret = stored.optString(KEY_SECRET)
        if (now.passwordLost && was.user == now.user && secret.isNotEmpty()) {
            row.put(KEY_SECRET, secret)
            row.remove(KEY_LOST)
        }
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

    /** Removes share [id]. Throws, changing nothing, when that cannot be stored. */
    fun remove(id: String) {
        synchronized(LOCK) { write(rows().filterNot { idOf(it) == id }) }
        dropBooks(id)
        Remotes.changed(id)
    }

    private fun dropBooks(id: String) {
        if (id.isNotEmpty() && id.all { it.isLetterOrDigit() }) CatalogStore.dirIn(files, id).deleteRecursively()
    }

    /** [s] as stored, its secrets sealed. */
    private fun rowOf(s: Share): JSONObject = JSONObject()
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
        .put("user", s.user).put(KEY_SECRET, seal(s.password))
        .apply { if (s.passwordLost) put(KEY_LOST, true) }
        .apply { if (!s.thumbnails) put(KEY_THUMBNAILS, false) }
        .apply { if (s.speed != ShareSpeed.AUTO) put(KEY_SPEED, s.speed.key) }
        .apply { if (s.writeBack) put(KEY_WRITE_BACK, true) }
        .apply { if (s.encrypt) put(KEY_ENCRYPT, true) }

    /** Stores [rows] on disk; throws [NotStored] when that fails, the list staying as it was. */
    private fun write(rows: List<JSONObject>) {
        val before = sp.getString(KEY_LIST, null)
        if (sp.edit().putString(KEY_LIST, JSONArray(rows).toString()).commit()) return
        // A failed commit still changes what is read until the app ends.
        sp.edit().putString(KEY_LIST, before).apply()
        throw NotStored()
    }

    private fun seal(password: String): String =
        if (password.isEmpty()) "" else Base64.encodeToString(box.seal(password.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)

    /** The password [secret] seals; null when it cannot be opened. */
    private fun unseal(secret: String): String? =
        if (secret.isEmpty()) "" else runCatching { String(box.open(Base64.decode(secret, Base64.NO_WRAP)), Charsets.UTF_8) }.getOrNull()

    companion object {
        private const val FILE = "shares"
        private const val KEY_LIST = "list"
        private const val KEY_SECRET = "secret"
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
