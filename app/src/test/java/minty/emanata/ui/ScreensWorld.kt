package minty.emanata.ui

import android.Manifest
import android.animation.ValueAnimator
import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Environment
import androidx.appcompat.app.AppCompatDelegate
import androidx.preference.PreferenceManager
import minty.emanata.net.CatalogAddress
import minty.emanata.catalog.ArchiveOrg
import minty.emanata.catalog.CatalogShare
import minty.emanata.catalog.Catalogs
import minty.emanata.catalog.FakeArchive
import minty.emanata.data.BookIds
import minty.emanata.data.Bookmark
import minty.emanata.data.HistoryItem
import minty.emanata.data.Library
import minty.emanata.data.Prefs
import minty.emanata.files.FileClipboard
import minty.emanata.files.FileWork
import minty.emanata.net.AesGcmBox
import minty.emanata.net.FakeRemoteFs
import minty.emanata.net.FakeWeb
import minty.emanata.net.Remotes
import minty.emanata.net.ShareStore
import minty.emanata.net.SiteIcons
import minty.emanata.reader.Fixtures
import minty.emanata.testing.FakeCalibration
import minty.emanata.testing.allFilesAccess
import minty.emanata.testing.ref
import minty.emanata.theme.LiveTheme
import minty.emanata.util.Locales
import okhttp3.OkHttpClient
import org.robolectric.Shadows.shadowOf

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

import javax.crypto.spec.SecretKeySpec
import kotlin.random.Random

/** What the app finds as it is walked at random: books on the device and on a share, a catalog, and what the library keeps of them. No request leaves the machine. */
internal class ScreensWorld(val context: Application, private val dir: File) {
    val prefs = Prefs(context)
    val library = Library(context)
    val device: File = Environment.getExternalStorageDirectory()
    private val web = FakeWeb()
    private val archive = FakeArchive(web)
    private val shared = File(dir, "share")
    lateinit var fs: FakeRemoteFs
        private set

    init {
        // Animations are off, as the user may have them: a title that glides on and on would be waited for without end.
        animations(0f)
        shadowOf(context).grantPermissions(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE, Manifest.permission.POST_NOTIFICATIONS)
        allFilesAccess(context, true)
        archive.collection("shelf-a", "Shelf A", items = 3)
        for (n in 1..7) archive.listed("item-$n", "Item $n", inside = listOf("comics", "shelf-a"))
        ShareStore.defaultBox = AesGcmBox { SecretKeySpec(ByteArray(32) { it.toByte() }, "AES") }
        SiteIcons.client = { OFFLINE }
        // A preset picked has the screens made again, as ever, in the app's own colors: Robolectric fails where the ones laid change under a screen.
        LiveTheme::class.java.getDeclaredField("registeredIn").apply { isAccessible = true }.set(LiveTheme, null)
        Catalogs.maker = { ArchiveOrg(web.https("archive.org"), web.client, name = it.name) }
    }

    /** A book of [count] pages under [folder]. */
    private fun book(folder: File, name: String, count: Int, wide: Int = -1): File {
        folder.mkdirs()
        val salt = name.hashCode()
        val pages = List(count) { Fixtures.entry("p%03d.png".format(it + 1), page(it, salt, it == wide)) }
        return Fixtures.zip(File(folder, name), *pages.toTypedArray(), Fixtures.entry("salt.txt", (folder.path + name).toByteArray()))
    }

    private fun page(n: Int, salt: Int, wide: Boolean): ByteArray {
        val color = Color.rgb(40 + n * 23 % 200, 60 + (salt and 63), 200 - n * 17 % 150)
        val (w, h) = if (wide) 90 to 60 else 60 to 90
        return PAGES.getOrPut(Triple(w, h, color)) {
            val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
            ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        }
    }

    private fun animations(scale: Float) = ValueAnimator::class.java.getMethod("setDurationScale", Float::class.javaPrimitiveType).invoke(null, scale)

    val shelf = File(device, "Shelves")

    /** Books to open directly, as from the library. */
    lateinit var books: List<File>
        private set

    /** Puts everything back as each walk finds it, a little different by [r]. */
    fun reset(r: Random) {
        written.clear()
        FileWork.reset()
        FileClipboard.clear()
        CalibrationScreenActivity.control = FakeCalibration(calibrated = true)
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        for (name in listOf("ui", "library", "favorite_kinds", "shares")) context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        Locales.apply(context, "")
        AppCompatDelegate.setDefaultNightMode(prefs.nightMode)
        LiveTheme.reload(context, remakeShown = false)
        device.listFiles().orEmpty().forEach { it.deleteRecursively() }
        shared.deleteRecursively()

        val series = File(shelf, "Harbor Light")
        books = listOf(
            book(shelf, "Zorp Tales 01.cbz", 6), book(shelf, "Zorp Tales 02.cbz", 3, wide = 1), book(shelf, "Quiet Pier.cbz", 1)
        ) + List(9) { book(series, "Harbor Light - %03d.cbz".format(it + 1), 2) }
        val loose = File(shelf, "Loose pages").apply { mkdirs() }
        for (n in 1..3) File(loose, "%02d.png".format(n)).writeBytes(page(n, 7, false))
        File(device, "Empty").mkdirs()
        File(shelf, "Zorp Tales 01 (copy).cbz").writeBytes(books[0].readBytes())
        book(File(shared, "Series"), "001.cbz", 3)
        book(File(shared, "Series"), "002.cbz", 2)
        book(shared, "Loose.cbz", 2)

        fs = FakeRemoteFs(shared)
        val shares = ShareStore(context)
        if (r.nextInt(3) > 0) shares.put(FakeRemoteFs.share())
        if (r.nextInt(3) > 0) shares.put(CatalogShare.share().copy(name = "Old books"))
        Remotes.init(context)
        Remotes.connector = { (it.path as? CatalogAddress)?.let { at -> Catalogs.connect(it, at, context.filesDir) } ?: fs }

        BookIds.init(context)
        for ((i, b) in books.take(5).withIndex()) {
            val at = ref(b)
            library.seen(at)
            if (i != 3) library.addHistory(HistoryItem(b.absolutePath, b.name, i % 2, 6 - i, 1_700_000_000_000 + i * 86_400_000L, at.id))
            if (i % 2 == 0) library.addBookmark(Bookmark(b.absolutePath, b.name, 0, "", 1_700_000_000_000 + i, at.id))
            if (i < 2) library.setFavorite(at, true)
        }
        library.setRead(ref(books[4]), true)
        library.toggleFavoriteFolder(series.absolutePath)
        // Gone since it was read.
        val gone = book(shelf, "Gone.cbz", 2)
        library.addHistory(HistoryItem(gone.absolutePath, gone.name, 0, 2, 1_600_000_000_000, ref(gone).id))
        library.setFavorite(ref(gone), true)
        gone.delete()
        library.addReading(300, 40)

        prefs.onboarded = r.nextInt(6) > 0
        prefs.keepSimple = r.nextInt(3) == 0
        prefs.lastPath = (if (r.nextInt(3) == 0) series else shelf).absolutePath
        prefs.volumeKeys = r.nextBoolean()
        prefs.leftHanded = r.nextInt(4) == 0
    }

    /** The document another app hands back for [mime]: a picture, or what the app had written last; null where it has none. */
    fun document(mime: String): Uri? {
        if (!mime.startsWith("image/")) return written.lastOrNull { it.length() > 0 }?.let(Uri::fromFile)
        val file = File(dir, "picked.png")
        if (!file.exists()) file.writeBytes(page(3, 5, true))
        return Uri.fromFile(file)
    }

    /** The documents written in this walk, backups and themes. */
    private val written = ArrayList<File>()

    /** Where another app has a new document written. */
    fun newDocument(): Uri = Uri.fromFile(File(dir, "written-${written.size}.json").apply { writeText("") }.also { written += it })

    fun close() {
        animations(1f)
        Catalogs.maker = MAKER
        SiteIcons.client = ICONS
        CalibrationScreenActivity.control = CONTROL
        Remotes.serve(emptyList()) { throw AssertionError("no shares") }
        FileWork.reset()
        FileClipboard.clear()
        web.close()
    }

    companion object {
        private val PAGES = HashMap<Triple<Int, Int, Int>, ByteArray>()
        private val MAKER = Catalogs.maker
        private val ICONS = SiteIcons.client
        private val CONTROL = CalibrationScreenActivity.control

        /** Refuses every request before it leaves the machine. */
        private val OFFLINE: OkHttpClient = OkHttpClient.Builder().addInterceptor { throw IOException("offline in tests") }.build()
    }
}
