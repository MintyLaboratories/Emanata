package minty.emanata.util

import android.app.Application
import android.content.Context
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import minty.emanata.data.BookId
import minty.emanata.data.BookRef
import minty.emanata.data.FolderLayout
import minty.emanata.data.Library
import minty.emanata.data.Likeness
import minty.emanata.data.LikenessStore
import minty.emanata.data.Prefs
import minty.emanata.data.SortKey
import minty.emanata.data.SortLevel
import minty.emanata.data.TabSort
import minty.emanata.net.AesGcmBox
import minty.emanata.net.OpdsAddress
import minty.emanata.net.Share
import minty.emanata.net.ShareBackup
import minty.emanata.net.SecretBox
import minty.emanata.net.SharePath
import minty.emanata.net.ShareStore
import minty.emanata.testing.whileNotStored
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import javax.crypto.spec.SecretKeySpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BackupTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("library", Context.MODE_PRIVATE).edit().clear().commit()
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
    }

    private fun backup(app: String) = JSONObject()
        .put("app", app)
        .put("version", 1)
        .put("library", JSONObject().put("favorites", org.json.JSONArray().put("/books/attic")))
        .put("prefs", JSONObject().put("pref_sort", "date"))
        .toString()

    @Test
    fun theLikenessOfBooksWithDataRoundTrips() {
        val store = LikenessStore(context)
        store.clear()
        val kept = BookRef(BookId(0x1a), "/books/kept.cbz")
        Library(context).setRead(kept, true)
        val like = Likeness.of(null, listOf("p01.jpg", "p02.jpg"), "kept.cbz")
        store.put(kept.id, like, "kept.cbz", time = 5)
        // Opened once, nothing kept: no copy of it can take anything over.
        store.put(BookId(0x2b), Likeness.of(null, listOf("x.jpg"), "other.cbz"), "other.cbz", time = 6)
        val json = Backup.export(context)
        assertEquals(1, JSONObject(json).getJSONArray("likeness").length())

        store.clear()
        context.getSharedPreferences("library", Context.MODE_PRIVATE).edit().clear().commit()
        assertTrue(Backup.import(context, json))
        assertEquals(LikenessStore.Row(kept.id, like, "kept.cbz", 5), store.get(kept.id))
        assertNull(store.get(BookId(0x2b)))
    }

    @Test
    fun aBackupOfManyLongBooksIsNeverTooLargeToRestore() {
        val store = LikenessStore(context)
        store.clear()
        val books = (1L..2300).map { BookRef(BookId(it), "/books/$it.cbz") }
        Library(context).setReadMany(books, true)
        val stems = List(200) { "a long name of a page as scanners give them, volume 01 - p%03d".format(it) }
        for (b in books) store.put(b.id, Likeness(false, "print", stems), "a.cbz", time = b.id.value)
        val json = Backup.export(context)
        store.clear()
        assertTrue("${json.length} bytes", json.toByteArray().size <= Backup.MAX_BYTES)
        assertTrue(Backup.import(context, json))
        assertEquals("the latest opened are kept", stems, store.get(BookId(2300))!!.likeness.stems)
        store.clear()
    }

    @Test
    fun malformedLikenessRowsAreSkipped() {
        val store = LikenessStore(context)
        store.clear()
        val rows = org.json.JSONArray()
            .put(JSONObject().put("id", "zz").put("print", "p").put("strong", true).put("stems", org.json.JSONArray()).put("name", "a").put("time", 1))
            .put(JSONObject().put("id", BookId(0x3c).hex).put("print", "p").put("strong", "yes").put("stems", org.json.JSONArray()).put("name", "a").put("time", 1))
            .put(JSONObject().put("id", BookId(0x4d).hex).put("print", "p").put("strong", false).put("stems", org.json.JSONArray().put("a\nb")).put("name", "a").put("time", 1))
        assertTrue(Backup.import(context, JSONObject(backup("Emanata")).put("likeness", rows).toString()))
        assertNull(store.get(BookId(0x3c)))
        assertNull(store.get(BookId(0x4d)))
    }

    @Test
    fun exportIsNamedEmanata() {
        assertEquals("Emanata", JSONObject(Backup.export(context)).getString("app"))
    }

    @Test
    fun restoresOwnAndUpstreamBackups() {
        for (app in listOf("Emanata", "ComicReader")) {
            setUp()
            assertTrue(app, Backup.import(context, backup(app)))
            assertEquals(listOf("/books/attic"), Library(context).favorites())
        }
    }

    @Test
    fun upstreamSettingsAreReadIntoTodaysOnlyFromUpstream() {
        assertTrue(Backup.import(context, backup("ComicReader")))
        // Upstream's single sort moved to Browse: "date" ascending is oldest added first.
        assertEquals(SortLevel(SortKey.ADDED, flipped = true), Prefs(context).sort(Prefs.TAB_BROWSE).by)
        setUp()
        assertTrue(Backup.import(context, backup("Emanata")))
        assertEquals(TabSort.defaultFor(Prefs.TAB_BROWSE), Prefs(context).sort(Prefs.TAB_BROWSE))
    }

    private fun withPrefs(app: String, prefs: JSONObject) = JSONObject(backup(app)).put("prefs", prefs).toString()

    @Test
    fun upstreamOnlySettingsInOwnBackupsAreNotConverted() {
        val fresh = Prefs(context)
        val defaults = listOf(fresh.tapZones, fresh.defaultAdjustments, fresh.pageMode, fresh.readingDir, fresh.autoCrop)
        val own = JSONObject()
            .put("pref_tap_zones", false)
            .put("pref_brightness", 50)
            .put("pref_page_mode", "longstrip")
            .put("pref_locale", "en")
        assertTrue(Backup.import(context, withPrefs("Emanata", own)))
        val prefs = Prefs(context)
        assertEquals(defaults, listOf(prefs.tapZones, prefs.defaultAdjustments, prefs.pageMode, prefs.readingDir, prefs.autoCrop))
        assertEquals("en", PreferenceManager.getDefaultSharedPreferences(context).getString("pref_locale", null))
        setUp()
        // The same values from upstream are converted.
        assertTrue(Backup.import(context, withPrefs("ComicReader", own)))
        val upstream = Prefs(context)
        assertEquals("en-US", upstream.localeTag)
        assertEquals(-50, upstream.defaultAdjustments.brightness)
        assertFalse(upstream.autoCrop)
    }

    @Test
    fun upstreamSortAndColumnsStoreOnlyThemselves() {
        val upstream = JSONObject().put("pref_sort", "size").put("pref_grid", true).put("pref_grid_columns", "4")
        assertTrue(Backup.import(context, withPrefs("ComicReader", upstream)))
        val stored = PreferenceManager.getDefaultSharedPreferences(context).all.keys
        for (tab in listOf(Prefs.TAB_BROWSE, Prefs.TAB_FAVORITES)) {
            assertTrue(stored.containsAll(listOf("pref_sort_${tab}_by", "pref_view_${tab}_columns")))
            assertFalse(tab, stored.any { it in setOf("pref_sort_${tab}_then", "pref_sort_${tab}_folders_first", "pref_view_${tab}_rows") })
            assertEquals(4, Prefs(context).view(tab).columns)
        }
    }

    @Test
    fun aRestoreReplacesTheSettingsAndTakesNoValueOfAnotherType() {
        val prefs = Prefs(context)
        prefs.themePreset = "ink"
        prefs.nightFilter = true
        assertTrue(Backup.import(context, withPrefs("Emanata", JSONObject().put("pref_theme", true).put("pref_page_spacing", "8").put("pref_pure_black", true))))
        assertEquals(mapOf("pref_pure_black" to true), PreferenceManager.getDefaultSharedPreferences(context).all)
        assertEquals("system", prefs.theme)
        assertEquals(0, prefs.pageSpacing)
    }

    @Test
    fun aBackupNestedTooDeepIsNone() {
        fun nested(depth: Int) = JSONObject(backup("Emanata")).toString().dropLast(1) + ",\"x\":" + "[".repeat(depth) + "]".repeat(depth) + "}"
        assertNull(Backup.read(nested(64)))
        assertTrue(Backup.read(nested(63)) != null)
        val text = JSONObject(backup("Emanata")).put("note", "\"" + "[".repeat(100) + "\\").toString()
        assertTrue("brackets in a text", Backup.read(text) != null)
    }

    /** Android reads such a number as an infinite one, and throws when it is written again. */
    @Test
    fun aBackupWithANumberNoJsonHasRestoresNothing() {
        val odd = listOf("\"series\":{},\"odd\":[1e999]", "\"page_counts\":{\"${BookId(0x1a).hex}\":1e999}")
        for (app in listOf("Emanata", "ComicReader")) for (row in odd) {
            val json = "{\"app\":\"$app\",\"version\":1,\"library\":{\"favorites\":[\"/books/attic\"],$row},\"prefs\":{\"pref_volume_keys\":true}}"
            assertFalse(Backup.import(context, json))
            assertFalse("a setting of $app stored with $row", Prefs(context).volumeKeys)
            assertTrue(Library(context).favorites().isEmpty())
        }
    }

    @Test
    fun rejectsOtherApps() {
        assertFalse(Backup.import(context, backup("SomethingElse")))
        assertTrue(Library(context).favorites().isEmpty())
    }

    @Test
    fun upstreamFolderLayoutsAreSortedAgainstTheRestoredDefaults() {
        fun upstream(fit: String) = JSONObject().put("mode", "paged").put("dir", "rtl").put("fit", fit).put("two", false)
        val json = JSONObject()
            .put("app", "ComicReader")
            .put("version", 1)
            .put("library", JSONObject().put("series", JSONObject().put("/books/a", upstream("width")).put("/books/b", upstream("height"))))
            .put("prefs", JSONObject().put("pref_fit", "width"))
            .toString()
        assertTrue(Backup.import(context, json))
        val library = Library(context)
        assertEquals(FolderLayout.Direction("rtl"), library.folderLayout("/books/a"))
        assertTrue(library.folderLayout("/books/b") is FolderLayout.Frozen)
        assertTrue(JSONObject(context.getSharedPreferences("library", Context.MODE_PRIVATE).getString("series", "{}")!!).getJSONObject("/books/b").has("all"))
    }

    @Test
    fun aFavoriteFolderNamedLikeABookIsRestored() {
        val folders = listOf("/books/Volume 1.cbz", "/books/attic")
        folders.reversed().forEach { Library(context).toggleFavoriteFolder(it) }
        val json = Backup.export(context)
        setUp()
        assertTrue(Backup.import(context, json))
        assertEquals(folders, Library(context).favorites())
    }

    @Test
    fun aTypedPasswordBringsSharesToAnotherDeviceAndReadingStoresNothing() {
        val before = ShareStore.defaultBox
        ShareStore.defaultBox = AesGcmBox { SecretKeySpec(ByteArray(32) { it.toByte() }, "AES") }
        try {
            val shares = context.getSharedPreferences("shares", Context.MODE_PRIVATE)
            shares.edit().clear().commit()
            val share = Share("a1b2c3", "Share A", SharePath("nas.local", 445, "books", ""), "user", "pw")
            ShareStore(context).put(share)
            Prefs(context).volumeKeys = true
            val json = Backup.export(context, deviceId = "device-1", password = "zebra".toCharArray())
            assertFalse(json.contains("zebra"))

            shares.edit().clear().commit()
            Prefs(context).volumeKeys = false
            val content = Backup.read(json)!!
            assertTrue(content.needsPassword)
            val typed = listOf("wrong", "zebra").map(String::toCharArray)
            assertNull(content.unlock(typed[0]))
            val unlocked = content.unlock(typed[1])
            for (password in typed) assertTrue("the password wiped", password.all { it == '\u0000' })
            assertFalse("nothing stored yet", Prefs(context).volumeKeys)
            assertTrue(ShareStore(context).all().isEmpty())

            Backup.restore(context, content, deviceId = "device-2", unlocked = unlocked)
            assertTrue(Prefs(context).volumeKeys)
            assertEquals(listOf(share), ShareStore(context).all())
        } finally {
            ShareStore.defaultBox = before
        }
    }

    @Test
    fun theSharesAreOpenedBeforeAnythingIsStored() {
        val share = Share("a1b2c3", "Share A", SharePath("nas.local", 445, "books", ""), "user", "pw")
        val shares = ShareBackup.export(listOf(share), null, withPasswords = true, password = "zebra".toCharArray())
        val content = Backup.read(JSONObject(backup("Emanata")).put("prefs", JSONObject().put("pref_volume_keys", true)).put("shares", shares).toString())!!
        val stored = ArrayList<Boolean>()
        val opening = AesGcmBox {
            stored += Prefs(context).volumeKeys || Library(context).favorites().isNotEmpty()
            SecretKeySpec(ByteArray(32), "AES")
        }
        Backup.restore(context, content, unlocked = opening)
        assertEquals("stored when the password was opened", listOf(false), stored)
        assertTrue(Prefs(context).volumeKeys)
    }

    @Test
    fun sharesRoundTripWithPasswordsSealedForThisDevice() {
        val before = ShareStore.defaultBox
        ShareStore.defaultBox = AesGcmBox { SecretKeySpec(ByteArray(32) { it.toByte() }, "AES") }
        try {
            val shares = context.getSharedPreferences("shares", Context.MODE_PRIVATE)
            shares.edit().clear().commit()
            val share = Share("a1b2c3", "Share A", SharePath("nas.local", 445, "books", ""), "user", "pw")
            ShareStore(context).put(share)
            val sealed = Backup.export(context, deviceId = "device-1")
            val bare = Backup.export(context, withPasswords = false, deviceId = "device-1")
            assertFalse(sealed.contains("\"pw\""))

            shares.edit().clear().commit()
            assertTrue(Backup.import(context, sealed, deviceId = "device-1"))
            assertEquals(listOf(share), ShareStore(context).all())

            shares.edit().clear().commit()
            assertTrue(Backup.import(context, bare, deviceId = "device-1"))
            assertEquals(listOf(share.copy(password = "", passwordLost = true)), ShareStore(context).all())

            // A working password here outlives a backup without passwords, or an older one.
            ShareStore(context).put(share.copy(password = "pw-new"))
            assertTrue(Backup.import(context, bare, deviceId = "device-1"))
            assertEquals(listOf(share.copy(password = "pw-new")), ShareStore(context).all())
            assertTrue(Backup.import(context, sealed, deviceId = "device-1"))
            assertEquals(listOf(share.copy(password = "pw-new")), ShareStore(context).all())
        } finally {
            ShareStore.defaultBox = before
        }
    }

    @Test
    fun aRestoreTellsThatThereWasNoRoomForSettingsOrTheLibrary() {
        Prefs(context).volumeKeys = true
        val content = Backup.read(Backup.export(context))!!
        for (name in listOf("library", "${context.packageName}_preferences")) {
            // Something to store in each.
            Prefs(context).volumeKeys = false
            assertFalse(name, whileNotStored(context, name) { Backup.restore(context, content) })
            assertTrue(name, Prefs(context).volumeKeys)
            assertTrue(name, Backup.restore(context, content))
        }
    }

    @Test
    fun aRestoreTellsThatThereWasNoRoomForAShareAndKeepsTheRest() {
        val before = ShareStore.defaultBox
        val box = AesGcmBox { SecretKeySpec(ByteArray(32) { it.toByte() }, "AES") }
        ShareStore.defaultBox = box
        try {
            val shares = context.getSharedPreferences("shares", Context.MODE_PRIVATE)
            shares.edit().clear().commit()
            val a = Share("a1b2c3", "Share A", SharePath("nas.local", 445, "books", ""), "user", "pw")
            val b = Share("b2c3d4", "Share B", SharePath("nas.local", 445, "comics", ""), "", "")
            for (s in listOf(a, b)) ShareStore(context).put(s)
            Prefs(context).volumeKeys = true
            val content = Backup.read(Backup.export(context, deviceId = "device-1"))!!
            fun restored(): Boolean {
                shares.edit().clear().commit()
                Prefs(context).volumeKeys = false
                return Backup.restore(context, content, deviceId = "device-1").also { assertTrue(Prefs(context).volumeKeys) }
            }
            assertTrue(restored())
            assertEquals(listOf(a, b), ShareStore(context).all())
            shares.edit().clear().commit()
            assertFalse(whileNotStored(context, "shares", ::restored))
            assertEquals(emptyList<Share>(), ShareStore(context).all())
            // Free space has nothing to do with a password that cannot be sealed here.
            ShareStore.defaultBox = object : SecretBox by box {
                override fun seal(plain: ByteArray): ByteArray = error("busy")
            }
            assertTrue(restored())
            assertEquals(listOf(b), ShareStore(context).all())
        } finally {
            ShareStore.defaultBox = before
        }
    }

    /** The keystore may fail for a moment, as while the system updates. */
    @Test
    fun aRestoreWhileSecretsCannotBeOpenedKeepsThoseHere() {
        val before = ShareStore.defaultBox
        val box = AesGcmBox { SecretKeySpec(ByteArray(32) { it.toByte() }, "AES") }
        var down = false
        ShareStore.defaultBox = object : SecretBox {
            override fun seal(plain: ByteArray) = box.seal(plain)

            override fun open(sealed: ByteArray) = if (down) error("busy") else box.open(sealed)
        }
        try {
            context.getSharedPreferences("shares", Context.MODE_PRIVATE).edit().clear().commit()
            val share = Share("a1b2c3", "Share A", SharePath("nas.local", 445, "books", ""), "user", "pw")
            val opds = Share("c1", "Books", OpdsAddress(true, "books.example", 443, "/opds/key"), "ann", "pw-o")
            val store = ShareStore(context)
            // Before a password was set for it, too.
            store.put(share.copy(password = ""))
            val older = Backup.export(context, deviceId = "device-1")
            for (s in listOf(share, opds)) store.put(s)
            val backups = listOf(older, Backup.export(context, withPasswords = false), Backup.export(context, deviceId = "elsewhere"))
            for (json in backups) {
                down = true
                assertTrue(Backup.import(context, json, deviceId = "device-1"))
                down = false
                assertEquals(listOf(share, opds), store.all())
            }
        } finally {
            ShareStore.defaultBox = before
        }
    }
}
