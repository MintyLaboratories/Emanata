package minty.emanata.net

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import minty.emanata.catalog.CatalogStore
import minty.emanata.data.BookIds
import minty.emanata.data.LocationSpace
import minty.emanata.testing.whileNotStored
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import javax.crypto.spec.SecretKeySpec

/** Shares and their sealed passwords; the JVM has no Android Keystore, so a fixed AES key stands in for its key. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ShareStoreTest {

    private lateinit var context: Context
    private val key = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
    private val box = AesGcmBox { key }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("shares", 0).edit().clear().commit()
    }

    @After
    fun tearDown() {
        Remotes.serve(emptyList()) { throw AssertionError("no shares") }
    }

    private fun share(id: String, name: String, password: String) =
        Share(id, name, SharePath("nas.local", 445, "books", "comics"), "WORKGROUP\\user", password)

    @Test
    fun sharesRoundTripWithTheirPasswords() {
        val store = ShareStore(context, box)
        store.put(share("a1", "Share A", "pw-a"))
        store.put(share("b2", "Share B", ""))
        val again = ShareStore(context, box)
        assertEquals(listOf(share("a1", "Share A", "pw-a"), share("b2", "Share B", "")), again.all())
        assertEquals("pw-a", again.get("a1")?.password)
    }

    @Test
    fun webDavSharesRoundTripBesideSmbOnes() {
        val store = ShareStore(context, box)
        val dav = Share("d3", "Share D", DavUrl(true, "nas.local", 8443, "dav/comics"), "user", "pw-d")
        val local = Share("d4", "Share E", DavUrl(false, "localhost", 8080, ""), "", "")
        store.put(share("a1", "Share A", "pw-a"))
        store.put(dav)
        store.put(local)
        assertEquals(listOf(share("a1", "Share A", "pw-a"), dav, local), ShareStore(context, box).all())
        assertEquals(ShareKind.WEBDAV, store.get("d3")!!.kind)
        assertEquals(ShareKind.SMB, store.get("a1")!!.kind)
    }

    @Test
    fun foldersOfOtherAppsRoundTripBesideShares() {
        val store = ShareStore(context, box)
        val docs = Share("e5", "Comics", DocTree("content://some.app.documents/tree/top%3AComics"), "", "")
        store.put(share("a1", "Share A", "pw-a"))
        store.put(docs)
        assertEquals(listOf(share("a1", "Share A", "pw-a"), docs), ShareStore(context, box).all())
        assertEquals(ShareKind.DOCUMENTS, store.get("e5")!!.kind)
    }

    @Test
    fun catalogsRoundTripTheirAddressSealed() {
        val store = ShareStore(context, box)
        val opds = Share("f6", "Books", OpdsAddress(false, "nas.lan", 8080, "/api/opds/personal-key-1?t=1"), "ann", "pw-o", speed = ShareSpeed.FAST)
        val archive = Share(ArchiveAddress.ID, "Internet Archive", ArchiveAddress, "", "", speed = ShareSpeed.FAST)
        store.put(opds)
        store.put(archive)
        assertEquals(listOf(opds, archive), ShareStore(context, box).all())
        assertEquals(listOf(ShareKind.OPDS, ShareKind.ARCHIVE), store.all().map { it.kind })
        assertFalse(context.getSharedPreferences("shares", 0).all.values.joinToString().contains("personal-key"))
        // Another key opens it no more: the address is to be entered again, the rest stays.
        val lost = ShareStore(context, AesGcmBox { SecretKeySpec(ByteArray(32) { 7 }, "AES") }).get("f6")!!
        assertTrue(lost.addressLost)
        assertEquals("Books" to "nas.lan", lost.name to lost.path.host)
        assertFalse(store.get(ArchiveAddress.ID)!!.addressLost)
    }

    @Test
    fun aCatalogMovedToAnotherHostForgetsItsBooks() {
        val store = ShareStore(context, box)
        val opds = Share("f6", "Books", OpdsAddress(true, "b.example", 443, "/opds"), "", "")
        store.put(opds)
        val kept = File(CatalogStore.dirIn(context.filesDir, "f6"), "a.json").apply {
            parentFile!!.mkdirs()
            writeText("{}")
        }
        BookIds.init(context)
        val book = Remotes.file("/net/f6/first/a.cbz") as RemoteFile
        val id = BookIds.ofCopy(book, 3, 1, File(context.cacheDir, "a.cbz").apply { writeText("abc") })
        store.put(opds.copy(name = "Comics", path = OpdsAddress(false, "b.example", 8080, "/opds")))
        assertTrue("the same server, reached another way", kept.exists())
        store.put(opds.copy(path = OpdsAddress(false, "b.example", 8080, "/opds/new-key")))
        assertTrue("the same server, with another key", kept.exists())
        assertEquals(id, BookIds.last(book.path))
        store.put(opds.copy(path = OpdsAddress(false, "b.example", 5000, "/other")))
        assertFalse("another server on the same host", kept.exists())
        assertNull("its book at the same path is another one", BookIds.last(book.path))
        kept.parentFile!!.mkdirs()
        kept.writeText("{}")
        store.put(opds.copy(path = OpdsAddress(false, "c.example", 5000, "/other")))
        assertFalse("another host", kept.exists())
        BookIds.close()
        store.remove("f6")
    }

    @Test
    fun removingACatalogForgetsItsBooks() {
        val store = ShareStore(context, box)
        store.put(Share("f6", "Books", OpdsAddress(true, "b.example", 443, "/"), "", ""))
        val (kept, other) = listOf("f6", "g7").map { id ->
            File(CatalogStore.dirIn(context.filesDir, id), "a.json").apply {
                parentFile!!.mkdirs()
                writeText("{}")
            }
        }
        store.remove("f6")
        assertFalse(kept.exists())
        assertTrue(other.exists())
    }

    /** The keystore may fail for a moment, as while the system updates. */
    private var down = false
    private val shaky = object : SecretBox {
        override fun seal(plain: ByteArray) = box.seal(plain)

        override fun open(sealed: ByteArray) = if (down) error("busy") else box.open(sealed)
    }
    private val opds = Share("f6", "Books", OpdsAddress(true, "b.example", 443, "/opds/key-1"), "ann", "pw-o")

    @Test
    fun changingAShareKeepsItsOwnSecretsThatCannotBeOpenedNow() {
        val store = ShareStore(context, shaky)
        val a = share("a1", "Share A", "pw-a")
        store.put(a)
        store.put(opds)
        down = true
        for (id in listOf("a1", "f6")) store.put(store.get(id)!!.copy(name = "New $id"))
        assertTrue("still lost for now", store.get("a1")!!.passwordLost && store.get("f6")!!.addressLost)
        down = false
        assertEquals(listOf(a.copy(name = "New a1"), opds.copy(name = "New f6")), store.all())
        // Another password typed, none, another user or another server: the one kept is not for them.
        down = true
        val lost = store.get("a1")!!
        store.put(lost.copy(password = "typed", passwordLost = false))
        down = false
        assertEquals("typed", store.get("a1")!!.password)
        for (now in listOf(lost.copy(passwordLost = false), lost.copy(user = "someone"), lost.copy(path = SharePath("nas2.local", 445, "books", "")))) {
            store.put(a)
            store.put(now)
            assertEquals(now, store.get("a1"))
        }
    }

    @Test
    fun whatCannotBeStoredThrowsAndChangesNothing() {
        val store = ShareStore(context, box)
        val a = share("a1", "Share A", "pw-a")
        store.put(a)
        store.put(opds)
        val kept = File(CatalogStore.dirIn(context.filesDir, "f6"), "a.json").apply {
            parentFile!!.mkdirs()
            writeText("{}")
        }
        val changes = listOf({ store.put(a.copy(name = "New")) }, { store.put(share("b2", "Share B", "")) }, { store.remove("f6") }, { store.put(opds.copy(path = OpdsAddress(true, "c.example", 443, "/"))) })
        whileNotStored(context, "shares") {
            for (change in changes) {
                assertTrue(runCatching(change).exceptionOrNull() is ShareStore.NotStored)
                assertEquals(listOf(a, opds), store.all())
            }
        }
        assertTrue("its books stay too", kept.exists())
        changes[0]()
        assertEquals(listOf(a.copy(name = "New"), opds), store.all())
    }

    @Test
    fun eachSecretThatCannotBeOpenedIsToldButNoneThatWasLostBefore() {
        val store = ShareStore(context, shaky)
        fun unopened(): Int {
            var n = 0
            store.all { n++ }
            return n
        }
        store.put(share("a1", "Share A", "pw-a"))
        store.put(share("b2", "Share B", ""))
        store.put(share("c3", "Share C", "").copy(passwordLost = true))
        assertEquals(0, unopened())
        down = true
        assertEquals(1, unopened())
        // Its address and its password.
        store.put(opds)
        assertEquals(3, unopened())
        down = false
        assertEquals(0, unopened())
    }

    @Test
    fun changingOneShareKeepsTheSecretsOfOthersThatCannotBeOpenedNow() {
        val store = ShareStore(context, shaky)
        val a = share("a1", "Share A", "pw-a")
        store.put(a)
        store.put(share("b2", "Share B", "pw-b"))
        store.put(opds)
        down = true
        assertTrue(store.get("a1")!!.passwordLost)
        store.put(Share(ArchiveAddress.ID, "Internet Archive", ArchiveAddress, "", ""))
        store.remove("b2")
        down = false
        assertEquals(listOf(a, opds), store.all().filter { it.path != ArchiveAddress })
    }

    @Test
    fun passwordsAreNeverStoredInTheClear() {
        ShareStore(context, box).put(share("a1", "Share A", "plain-secret"))
        val stored = context.getSharedPreferences("shares", 0).all.values.joinToString()
        assertFalse(stored.contains("plain-secret"))
        assertTrue(stored.contains("Share A"))
    }

    @Test
    fun anotherKeyCannotOpenThemAndTheyReadEmptyAndLost() {
        ShareStore(context, box).put(share("a1", "Share A", "pw-a"))
        ShareStore(context, box).put(share("b2", "Share B", ""))
        val other = ShareStore(context, AesGcmBox { SecretKeySpec(ByteArray(32) { 7 }, "AES") })
        assertEquals("", other.get("a1")?.password)
        assertTrue(other.get("a1")!!.passwordLost)
        assertEquals("Share A", other.get("a1")?.name)
        // No password is not a lost one.
        assertFalse(other.get("b2")!!.passwordLost)
        // Editing it without a new password keeps it lost; a new one ends that.
        val kept = (ShareForm.build("Share A", "nas.local/books", "user", "", other.get("a1")) as ShareForm.Result.Ok).share
        other.put(kept)
        assertTrue(ShareStore(context, box).get("a1")!!.passwordLost)
        val entered = (ShareForm.build("Share A", "nas.local/books", "user", "pw-new", other.get("a1")) as ShareForm.Result.Ok).share
        other.put(entered)
        assertFalse(other.get("a1")!!.passwordLost)
        assertEquals("pw-new", other.get("a1")?.password)
    }

    @Test
    fun editingReplacesInPlaceAndRemovingForgets() {
        val store = ShareStore(context, box)
        store.put(share("a1", "Share A", "pw"))
        store.put(share("b2", "Share B", "pw"))
        store.put(share("a1", "Share C", "pw2"))
        assertEquals(listOf("Share C", "Share B"), store.all().map { it.name })
        store.remove("a1")
        assertEquals(listOf("b2"), store.all().map { it.id })
        assertNull(store.get("a1"))
    }

    @Test
    fun editingForgetsTheFreeSpaceTold() {
        val store = ShareStore(context, box)
        val spaces = LocationSpace(context)
        for (id in listOf("a1", "b2")) {
            store.put(share(id, "Share", "pw"))
            spaces.put(Remotes.rootOf(id), 3, 8)
        }
        store.put(share("a1", "Share", "pw").copy(encrypt = true))
        assertNull(spaces.get(Remotes.rootOf("a1")))
        assertEquals(3L, spaces.get(Remotes.rootOf("b2"))?.free)
    }

    @Test
    fun aDamagedListReadsEmpty() {
        context.getSharedPreferences("shares", 0).edit().putString("list", "{not json").commit()
        assertEquals(emptyList<Share>(), ShareStore(context, box).all())
    }

    @Test
    fun changesReachTheSharesServed() {
        val store = ShareStore(context, box)
        Remotes.init(context)
        assertEquals(emptyList<Share>(), Remotes.shares())
        store.put(share("a1", "Share A", "pw"))
        assertEquals(listOf("Share A"), Remotes.shares().map { it.name })
        store.remove("a1")
        assertEquals(emptyList<Share>(), Remotes.shares())
    }

    @Test
    fun sealingUsesAFreshNonceAndDetectsTampering() {
        val plain = "pw".toByteArray()
        val a = box.seal(plain)
        val b = box.seal(plain)
        assertNotEquals(a.toList(), b.toList())
        assertArrayEquals(plain, box.open(a))
        a[a.size - 1] = (a[a.size - 1].toInt() xor 1).toByte()
        try {
            box.open(a)
            fail("tampered secret opened")
        } catch (e: Exception) {
            // Expected: the tag no longer matches.
        }
    }

    @Test
    fun alwaysEncryptingIsKeptPerShare() {
        val store = ShareStore(context, box)
        store.put(share("a1", "Share A", "pw").copy(encrypt = true))
        store.put(share("b2", "Share B", "pw"))
        assertEquals(listOf(true, false), ShareStore(context, box).all().map { it.encrypt })
    }

    @Test
    fun loadingThumbnailsIsKeptPerShare() {
        val store = ShareStore(context, box)
        store.put(share("a1", "Share A", "pw").copy(thumbnails = false))
        store.put(share("b2", "Share B", "pw"))
        assertEquals(listOf(false, true), ShareStore(context, box).all().map { it.thumbnails })
    }
}
