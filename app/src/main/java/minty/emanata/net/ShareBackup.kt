package minty.emanata.net

import android.annotation.SuppressLint
import android.content.Context
import android.provider.Settings
import org.json.JSONArray
import org.json.JSONObject
import java.nio.CharBuffer
import java.security.SecureRandom
import java.text.Normalizer
import java.util.Base64
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Network shares in a backup. Their passwords, and OPDS addresses beyond their server, are sealed (AES-GCM) with a key
 * derived (PBKDF2-HMAC-SHA256) from one of two secrets:
 * - a password typed for the backup: whoever knows it opens them, on any device ([unlock]);
 * - else the app's device ID, which stays the same after a reinstall on this device and
 *   differs on any other: restored here they work again.
 *
 * One that is not opened, or was left out of the backup, comes back lost: the share asks for
 * its password, or the catalog for its address, when it is opened.
 */
object ShareBackup {
    /** For the device ID's key: 64 random bits, not a password someone chose. */
    private const val ITERATIONS = 120_000

    /** For a typed password's key: what OWASP recommends for PBKDF2-HMAC-SHA256. The file states it, so it can be raised. */
    internal const val PASSWORD_ITERATIONS = 600_000

    /** Most iterations a backup may ask for, so a crafted one cannot stall a restore. */
    private const val MAX_ITERATIONS = 1_000_000
    private const val SALT_BYTES = 16
    private const val KEY_BITS = 256
    private const val CONTEXT = "emanata-share-passwords:"

    /** What sealed the secrets: [BY_PASSWORD], or absent for the device ID. */
    private const val SEALED_BY = "sealedBy"
    private const val BY_PASSWORD = "password"

    /** A known text sealed with a typed password's key: it opens only for the right password. */
    private const val CHECK = "check"
    private val CHECK_BOUND = "\u0000check".toByteArray(Charsets.UTF_8)

    /** Added to what a sealed address is bound to, so it never opens as a password. */
    private val FEED = "\u0000feed".toByteArray(Charsets.UTF_8)
    private val KINDS = mapOf(ShareKind.SMB to "smb", ShareKind.WEBDAV to "webdav", ShareKind.DOCUMENTS to "documents", ShareKind.ARCHIVE to "archive", ShareKind.OPDS to "opds")
    private val ID = Regex("[0-9A-Za-z]{1,32}")

    /** This app's device ID (Android's ANDROID_ID); null when the platform gives none. */
    @SuppressLint("HardwareIds")
    fun deviceId(context: Context): String? =
        runCatching { Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID) }.getOrNull()?.takeIf { it.isNotBlank() }

    /**
     * [shares] as a backup holds them; passwords sealed with [password] when one is given, else for
     * [deviceId], or left out [withPasswords] false or with neither.
     */
    fun export(shares: List<Share>, deviceId: String?, withPasswords: Boolean, password: CharArray? = null, random: SecureRandom = SecureRandom()): JSONObject {
        val salt = ByteArray(SALT_BYTES).also { random.nextBytes(it) }
        val typed = password?.takeIf { it.isNotEmpty() }
        val iterations = if (typed != null) PASSWORD_ITERATIONS else ITERATIONS
        val box = when {
            !withPasswords || shares.none { it.hasSecret } -> null
            typed != null -> boxOf(typed, salt, iterations)
            deviceId != null -> boxOf(secretOf(deviceId), salt, iterations)
            else -> null
        }
        val list = JSONArray()
        for (s in shares) {
            val o = JSONObject().put("id", s.id).put("name", s.name).put("user", s.user)
                .put("host", s.path.host).put("port", s.path.port).put("dir", s.path.dir).put("thumbnails", s.thumbnails).put("speed", s.speed.key)
                .put("writeBack", s.writeBack)
            when (val p = s.path) {
                is SharePath -> o.put("kind", "smb").put("share", p.share).put("encrypt", s.encrypt)
                is DavUrl -> o.put("kind", "webdav").put("secure", p.secure)
                // A folder from another app is reachable only through the access given on this device.
                is DocTree -> continue
                ArchiveAddress -> o.put("kind", "archive")
                is OpdsAddress -> {
                    o.put("kind", "opds").put("secure", p.secure)
                    if (box != null && p.feed != null) o.put("feed", sealed(box, p.feed, boundTo(s) + FEED))
                }
            }
            val had = s.password.isNotEmpty() || s.passwordLost
            o.put("hasPassword", had)
            if (box != null && s.password.isNotEmpty()) {
                o.put("password", sealed(box, s.password, boundTo(s)))
            }
            list.put(o)
        }
        return JSONObject().put("salt", Base64.getEncoder().encodeToString(salt)).put("iterations", iterations).put("list", list)
            .apply { if (box != null && typed != null) put(SEALED_BY, BY_PASSWORD).put(CHECK, sealed(box, CHECK, CHECK_BOUND)) }
    }

    private fun sealed(box: AesGcmBox, text: String, boundTo: ByteArray): String =
        Base64.getEncoder().encodeToString(box.seal(text.toByteArray(Charsets.UTF_8), boundTo))

    private fun byPassword(data: JSONObject) = data.optString(SEALED_BY) == BY_PASSWORD

    private fun saltOf(data: JSONObject): ByteArray? =
        runCatching { Base64.getDecoder().decode(data.optString("salt")) }.getOrNull()?.takeIf { it.isNotEmpty() }

    private fun iterationsOf(data: JSONObject): Int? = data.optInt("iterations").takeIf { it in 1..MAX_ITERATIONS }

    /** True when a typed password opens secrets in [data] ([unlock]); not when it holds none, or none could open them. */
    fun needsPassword(data: JSONObject): Boolean {
        if (!byPassword(data) || saltOf(data) == null || iterationsOf(data) == null || data.optString(CHECK).isEmpty()) return false
        val list = data.optJSONArray("list") ?: return false
        return (0 until list.length()).mapNotNull(list::optJSONObject).any { it.optString("password").isNotEmpty() || it.optString("feed").isNotEmpty() }
    }

    /** What opens the secrets in [data] with [password]; null when it is not the one they were sealed with. Blocking: takes a moment. */
    fun unlock(data: JSONObject, password: CharArray): AesGcmBox? {
        val salt = saltOf(data) ?: return null
        val iterations = iterationsOf(data) ?: return null
        if (password.isEmpty()) return null
        val box = boxOf(password, salt, iterations)
        return box.takeIf { runCatching { it.open(Base64.getDecoder().decode(data.optString(CHECK)), CHECK_BOUND) }.isSuccess }
    }

    /**
     * The shares [data] holds, passwords opened by [unlocked] when a typed password sealed them
     * ([unlock]), else for [deviceId]; one that cannot be opened (skipped, another device, or
     * left out) comes back lost. Malformed entries are skipped.
     */
    fun import(data: JSONObject, deviceId: String?, unlocked: AesGcmBox? = null): List<Share> {
        val list = data.optJSONArray("list") ?: return emptyList()
        // Derived only when a password is there to open: it takes a moment.
        val box: AesGcmBox? by lazy {
            val salt = saltOf(data)
            val iterations = iterationsOf(data)
            when {
                byPassword(data) -> unlocked
                deviceId == null || salt == null || iterations == null -> null
                else -> boxOf(secretOf(deviceId), salt, iterations)
            }
        }
        val out = ArrayList<Share>()
        for (i in 0 until list.length()) {
            val o = list.optJSONObject(i) ?: continue
            val id = o.optString("id").takeIf { ID.matches(it) } ?: continue
            val host = o.optString("host").takeIf { it.isNotBlank() } ?: continue
            val dir = o.optString("dir")
            val path: ShareAddress = when (o.optString("kind")) {
                "smb" -> {
                    val port = o.optInt("port", SharePath.DEFAULT_PORT).takeIf { it in 1..65535 } ?: continue
                    SharePath(host, port, o.optString("share").takeIf { it.isNotBlank() } ?: continue, dir)
                }
                "webdav" -> {
                    val secure = o.optBoolean("secure", true)
                    if (!secure && !DavUrl.isPrivate(host)) continue
                    DavUrl(secure, host, o.optInt("port", DavUrl.defaultPort(secure)).takeIf { it in 1..65535 } ?: continue, dir)
                }
                "archive" -> ArchiveAddress
                "opds" -> {
                    val secure = o.optBoolean("secure", true)
                    val port = o.optInt("port", DavUrl.defaultPort(secure)).takeIf { it in 1..65535 } ?: continue
                    val server = OpdsAddress(secure, host, port, "/")
                    if (server.url?.let(OpdsAddress::allowed) != true) continue
                    server.copy(feed = null)
                }
                else -> continue
            }
            // The Internet Archive has its own id, and nothing else has it.
            if ((path == ArchiveAddress) != (id == ArchiveAddress.ID)) continue
            val share = Share(id, o.optString("name").ifBlank { host }, path, o.optString("user"), "", thumbnails = o.optBoolean("thumbnails", true), speed = ShareSpeed.of(o.optString("speed", null)),
                writeBack = o.optBoolean("writeBack", false), encrypt = path is SharePath && o.optBoolean("encrypt", false))
            // Opens only for the server and user it was sealed for: one edited in the file gets none.
            fun opened(key: String, boundTo: ByteArray) = o.optString(key).takeIf { it.isNotEmpty() }?.let { s ->
                runCatching { box?.open(Base64.getDecoder().decode(s), boundTo)?.let { String(it, Charsets.UTF_8) } }.getOrNull()
            }
            val sealed = o.optString("password").takeIf { it.isNotEmpty() }
            val password = opened("password", boundTo(share))
            val address = if (path is OpdsAddress) path.copy(feed = opened("feed", boundTo(share) + FEED)?.takeIf { path.copy(feed = it).url != null }) else path
            val had = o.optBoolean("hasPassword", sealed != null)
            out += share.copy(path = address, password = password.orEmpty(), passwordLost = had && password == null)
        }
        return out
    }

    /**
     * [restored] as it replaces [local], the share with its id here: a password that works
     * here for the same server and user stays, so neither a backup without passwords nor
     * an older one undoes it; nor does one whose address was lost undo the address of the same server.
     * One lost here stays lost unless the backup has one: it may open again ([ShareStore.put]).
     */
    fun merged(restored: Share, local: Share?): Share {
        val lost = restored.path as? OpdsAddress
        if (local != null && lost != null && restored.addressLost && !local.addressLost && ShareForm.serverOf(local.path) == ShareForm.serverOf(lost)) {
            return withPassword(restored.copy(path = local.path), local)
        }
        return withPassword(restored, local)
    }

    private fun withPassword(restored: Share, local: Share?): Share {
        if (local == null || local.user != restored.user || ShareForm.serverOf(local.path) != ShareForm.serverOf(restored.path)) return restored
        return when {
            local.passwordLost -> if (restored.password.isEmpty()) restored.copy(passwordLost = true) else restored
            local.password.isEmpty() -> restored
            else -> restored.copy(password = local.password, passwordLost = false)
        }
    }

    /** What a sealed password is bound to: the share and the server and user it signs in to. */
    private fun boundTo(share: Share): ByteArray {
        val p = share.path
        val fields = listOf(
            share.id, KINDS.getValue(share.kind), p.host, p.port.toString(),
            (p as? SharePath)?.share.orEmpty(), share.user, ((p as? DavUrl)?.secure ?: (p as? OpdsAddress)?.secure ?: false).toString()
        )
        return fields.joinToString("\u0000").toByteArray(Charsets.UTF_8)
    }

    private fun secretOf(deviceId: String) = (CONTEXT + deviceId).toCharArray()

    private fun boxOf(secret: CharArray, salt: ByteArray, iterations: Int): AesGcmBox = keyOf(composed(secret), salt, iterations).let { k -> AesGcmBox { k } }

    /** [secret] with its accents composed: keyboards write "é" as one character or as two. */
    private fun composed(secret: CharArray): CharArray {
        val text = CharBuffer.wrap(secret)
        return if (Normalizer.isNormalized(text, Normalizer.Form.NFC)) secret else Normalizer.normalize(text, Normalizer.Form.NFC).toCharArray()
    }

    private fun keyOf(secret: CharArray, salt: ByteArray, iterations: Int): SecretKey {
        val spec = PBEKeySpec(secret, salt, iterations, KEY_BITS)
        val bytes = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        spec.clearPassword()
        return SecretKeySpec(bytes, "AES")
    }
}
