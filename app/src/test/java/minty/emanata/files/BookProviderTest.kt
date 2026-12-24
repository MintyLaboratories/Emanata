package minty.emanata.files

import android.app.Application
import android.content.pm.ProviderInfo
import android.net.Uri
import android.provider.OpenableColumns
import androidx.test.core.app.ApplicationProvider
import minty.emanata.net.FakeRemoteFs
import minty.emanata.net.Remotes
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BookProviderTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var context: Application
    private lateinit var provider: BookProvider

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        val info = ProviderInfo().apply {
            authority = BookUris.authority(context.packageName)
            grantUriPermissions = true
        }
        provider = Robolectric.buildContentProvider(BookProvider::class.java).create(info).get()
    }

    @After
    fun tearDown() {
        Remotes.serve(emptyList()) { throw AssertionError("no shares") }
    }

    private fun uri(path: String) = BookUris.of(context, path)

    @Test
    fun urisStandForThePathIssuedAndEndInTheName() {
        for (path in listOf("/storage/books/Ünïcode set/Vol 1 #2 (draft).cbz", "/net/s1/a/b.cbr", "/x/a%20b?.pdf", "/x/tab\tand\nline.cbz")) {
            val uri = uri(path)
            assertEquals("content", uri.scheme)
            assertEquals(BookUris.authority(context.packageName), uri.authority)
            assertEquals(listOf(path.substringAfterLast('/')), uri.pathSegments.drop(1))
            assertEquals(path, BookUris.pathOf(context, Uri.parse(uri.toString())))
            // The same book keeps its URI.
            assertEquals(uri, uri(path))
        }
        val authority = BookUris.authority(context.packageName)
        assertNull(BookUris.pathOf(context, Uri.parse("content://$authority/not*a*key/x.cbz")))
        assertNull(BookUris.pathOf(context, Uri.parse("content://$authority/AAAAAAAAAAAAAAAAAAAAAA/x.cbz")))
        assertNull(BookUris.pathOf(context, Uri.parse("content://$authority")))
        assertNull(BookUris.pathOf(context, Uri.parse("content://other.books/${uri("/x/a.cbz").pathSegments[0]}/a.cbz")))
    }

    @Test
    fun aUriTellsNothingOfTheFolders() {
        val path = "/storage/books/Private folder/Sub/a.cbz"
        val text = uri(path).path!!
        for (part in listOf("storage", "books", "Private", "Sub")) assertFalse(part, text.contains(part))
        val key = uri(path).pathSegments[0]
        assertFalse(text.contains(java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(path.toByteArray()).take(8)))
        assertEquals(22, key.length)
        assertFalse(key == uri("/storage/books/Private folder/Sub/b.cbz").pathSegments[0])
    }

    @Test
    fun theKeysOfTheLatestActionsAreKeptAndStillOpenFromANewProcess() {
        val first = uri("/b/0.cbz")
        repeat(SharedKeys.MAX_ACTIONS) { uri("/b/${it + 1}.cbz") }
        assertNull(BookUris.pathOf(context, first))
        val latest = uri("/b/${SharedKeys.MAX_ACTIONS}.cbz")
        // Read back from disk, as another process or a restarted app would.
        assertEquals("/b/${SharedKeys.MAX_ACTIONS}.cbz", SharedKeys(File(context.filesDir, SharedKeys.FILE)).pathOf(latest.pathSegments[0]))
        // Sharing an old book again keeps it as the latest.
        val again = uri("/b/1.cbz")
        repeat(SharedKeys.MAX_ACTIONS - 1) { uri("/c/$it.cbz") }
        assertEquals("/b/1.cbz", BookUris.pathOf(context, again))
    }

    @Test
    fun allBooksSharedAtOnceStayTogether() {
        val many = (0 until 30).map { "/many/$it.cbz" }
        val uris = BookUris.all(context, many)
        assertEquals(many.map { it.substringAfterLast('/') }, uris.map { it.lastPathSegment })
        repeat(SharedKeys.MAX_ACTIONS - 1) { uri("/one/$it.cbz") }
        assertEquals(many, uris.map { BookUris.pathOf(context, it) })
        // One action more and the 30 go together.
        uri("/one/last.cbz")
        assertEquals(List<String?>(30) { null }, uris.map { BookUris.pathOf(context, it) })
    }

    @Test
    fun anOpenKeyIsNeverDropped() {
        val keys = SharedKeys(File(context.filesDir, "keys-test"))
        val open = keys.issue("/b/open.cbz")
        repeat(SharedKeys.MAX_ACTIONS + 5) { keys.issue("/b/$it.cbz", open = setOf(open)) }
        assertEquals("/b/open.cbz", keys.pathOf(open))
        // Let go, it goes with the next share.
        keys.issue("/b/next.cbz")
        assertNull(keys.pathOf(open))
    }

    @Test
    fun keysExpireAWeekAfterTheyWereLastHandedOut() {
        val file = File(context.filesDir, "keys-week")
        val day = SharedKeys.LIFE_MS / 7
        var now = 1_000 * day
        val keys = SharedKeys(file) { now }
        val again = keys.issue("/b/again.cbz")
        val once = keys.issue("/b/once.cbz")
        val open = keys.issue("/b/open.cbz")
        now += 6 * day
        assertEquals("/b/once.cbz", keys.pathOf(once))
        assertEquals("handed out again as it was", again, keys.issue("/b/again.cbz", setOf(open)))
        now += day
        assertNull(keys.pathOf(once))
        assertNull(keys.pathOf(open))
        assertEquals("open now", "/b/open.cbz", keys.pathOf(open, setOf(open)))
        assertEquals("/b/again.cbz", keys.pathOf(again))
        // Gone from the disk too, but for the one open.
        keys.dropExpired(setOf(open))
        assertEquals(listOf(open, again), file.readLines().map { it.substringBefore('\t') })
        // Shared anew, a book whose link expired has another.
        val fresh = keys.issue("/b/open.cbz", setOf(open))
        assertFalse(fresh == open)
        assertEquals("/b/open.cbz", keys.pathOf(fresh))
        assertEquals("a clock set back a little", "/b/open.cbz", SharedKeys(file) { now - day }.pathOf(fresh))
        now += 6 * day
        keys.issue("/b/next.cbz")
        assertEquals("the expired go with the next share", 2, file.readLines().size)
    }

    @Test
    fun anExpiredUriOpensNothing() {
        val book = File(tmp.root, "a.cbz").apply { writeBytes(ByteArray(3)) }
        val uri = uri(book.absolutePath)
        assertEquals("application/vnd.comicbook+zip", provider.getType(uri))
        val file = File(context.filesDir, SharedKeys.FILE)
        val line = file.readLines().single().split('\t')
        file.writeText((line.dropLast(1) + (line.last().toLong() - SharedKeys.LIFE_MS)).joinToString("\t") + "\n")
        assertNull(provider.getType(uri))
        assertNull(provider.query(uri, null, null, null, null))
        assertThrows(FileNotFoundException::class.java) { provider.openFile(uri, "r") }
        BookUris.dropExpired(context)
        assertEquals(0L, file.length())
    }

    @Test
    fun theUrisOfAShareGoWithItOpenOrNot() {
        val gone = listOf("/net/s1/a.cbz", "/net/s1/Series/b.cbz").map(::uri)
        val stay = listOf("/net/s10/a.cbz", "/books/a.cbz").associateBy(::uri)
        BookUris.forgetShare(context, "s1")
        for (uri in gone) assertNull(BookUris.pathOf(context, uri))
        for ((uri, path) in stay) assertEquals(path, BookUris.pathOf(context, uri))
    }

    @Test
    fun aLineThatIsNoKeyIsSkipped() {
        val file = File(context.filesDir, "keys-odd")
        val key = SharedKeys(file).issue("/b/a.cbz")
        val line = file.readText()
        file.writeText("AAAAAAAAAAAAAAAAAAAAAA\tL2E\nAAAAAAAAAAAAAAAAAAAAAB\tL2E\tx\tlong ago\n$line")
        assertNull(SharedKeys(file).pathOf("AAAAAAAAAAAAAAAAAAAAAA"))
        assertNull(SharedKeys(file).pathOf("AAAAAAAAAAAAAAAAAAAAAB"))
        assertEquals("/b/a.cbz", SharedKeys(file).pathOf(key))
    }

    @Test
    fun typesFollowTheExtension() {
        assertEquals("application/vnd.comicbook+zip", BookUris.mimeOf("a.CBZ"))
        assertEquals("application/vnd.comicbook-rar", BookUris.mimeOf("a.cbr"))
        assertEquals("application/pdf", BookUris.mimeOf("a.pdf"))
        assertEquals("image/jpeg", BookUris.mimeOf("a.jpeg"))
        assertEquals("application/octet-stream", BookUris.mimeOf("a"))
        assertEquals("application/x-cb7", provider.getType(uri("/b/a.cb7")))
    }

    @Test
    fun aDeviceFileIsNamedSizedAndReadAsItIs() {
        val bytes = ByteArray(70_000) { (it * 13).toByte() }
        val book = File(tmp.root, "One shot.cbz").apply { writeBytes(bytes) }
        val cursor = provider.query(uri(book.absolutePath), null, null, null, null)!!
        cursor.use {
            it.moveToFirst()
            assertEquals("One shot.cbz", it.getString(it.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)))
            assertEquals(70_000L, it.getLong(it.getColumnIndexOrThrow(OpenableColumns.SIZE)))
        }
        val read = provider.openFile(uri(book.absolutePath), "r").use { FileInputStream(it.fileDescriptor).readBytes() }
        assertArrayEquals(bytes, read)
    }

    @Test
    fun onlyTheColumnsAskedFor() {
        val book = File(tmp.root, "a.cbz").apply { writeBytes(ByteArray(3)) }
        provider.query(uri(book.absolutePath), arrayOf(OpenableColumns.SIZE, "_data"), null, null, null)!!.use {
            assertEquals(listOf(OpenableColumns.SIZE), it.columnNames.toList())
        }
    }

    @Test(expected = SecurityException::class)
    fun neverWritten() {
        val book = File(tmp.root, "a.cbz").apply { writeBytes(ByteArray(3)) }
        provider.openFile(uri(book.absolutePath), "rw")
    }

    @Test(expected = java.io.FileNotFoundException::class)
    fun aMissingFileIsNotFound() {
        provider.openFile(uri(File(tmp.root, "gone.cbz").absolutePath), "r")
    }

    @Test
    fun aShareFileIsSizedAsItsListingFoundIt() {
        val dir = tmp.newFolder("share")
        File(dir, "far.cbz").writeBytes(ByteArray(1234))
        val fake = FakeRemoteFs(dir)
        Remotes.serve(listOf(FakeRemoteFs.share())) { fake }
        Remotes.list("/net/s1")
        val asked = fake.attempts
        provider.query(uri("/net/s1/far.cbz"), null, null, null, null)!!.use {
            it.moveToFirst()
            assertEquals("far.cbz", it.getString(0))
            assertEquals(1234L, it.getLong(1))
        }
        // Known from the listing: the share is not asked again.
        assertEquals(asked, fake.attempts)
    }

    @Test
    fun aForgottenStatIsAskedOfTheShareAgain() {
        val dir = tmp.newFolder("share")
        val file = File(dir, "far.cbz").apply { writeBytes(ByteArray(1234)) }
        val fake = FakeRemoteFs(dir)
        Remotes.serve(listOf(FakeRemoteFs.share())) { fake }
        Remotes.list("/net/s1")
        file.writeBytes(ByteArray(2000))
        Remotes.forgetStat("/net/s1/far.cbz")
        provider.query(uri("/net/s1/far.cbz"), arrayOf(OpenableColumns.SIZE), null, null, null)!!.use {
            it.moveToFirst()
            assertEquals(2000L, it.getLong(0))
        }
    }
}
