package minty.emanata.ui

import android.Manifest
import android.app.Activity
import android.app.Application
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Environment
import android.provider.MediaStore
import android.view.View
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import minty.emanata.R
import minty.emanata.data.Prefs
import minty.emanata.data.ResumeMode
import minty.emanata.reader.Fixtures
import minty.emanata.reader.TestImages
import minty.emanata.testing.closeRightAfter
import minty.emanata.testing.idleUntil
import minty.emanata.testing.withIoBusy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.fakes.RoboMenuItem
import org.robolectric.shadows.ShadowMediaScannerConnection
import org.robolectric.shadows.ShadowToast
import java.io.File
import java.io.IOException
import java.io.OutputStream

/** Save page and Crop page put pictures where galleries show them, on every Android version. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [27])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SavePictureTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var context: Application

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        context.getSharedPreferences("library", Context.MODE_PRIVATE).edit().clear().commit()
        Prefs(context).resumeMode = ResumeMode.NO
    }

    private fun allowFiles() =
        shadowOf(context).grantPermissions(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE)

    private fun folder(): File =
        @Suppress("DEPRECATION") File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "Emanata")

    private fun saved(): List<File> = folder().listFiles().orEmpty().toList()

    private fun toastShown(): String {
        idleUntil("a toast") { ShadowToast.getLatestToast() != null }
        return ShadowToast.getTextOfLatestToast()
    }

    private fun savePage(): ViewerActivity {
        val book = Fixtures.zip(File(tmp.newFolder(), "Book 01.cbz"), Fixtures.entry("1.png", TestImages.png(26, 40)))
        val intent = Intent(context, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_PATH, book.absolutePath)
        val viewer = Robolectric.buildActivity(ViewerActivity::class.java, intent).setup().get()
        val progress = viewer.findViewById<View>(R.id.viewer_progress)
        idleUntil("the book open") { progress.visibility != View.VISIBLE }
        ShadowToast.reset()
        viewer.onOptionsItemSelected(RoboMenuItem(R.id.menu_save_page))
        return viewer
    }

    private fun saveCrop(): CropActivity {
        val page = File(tmp.newFolder(), "page.png").apply { writeBytes(TestImages.png(26, 40)) }
        val intent = Intent(context, CropActivity::class.java).putExtra(CropActivity.EXTRA_PATH, page.absolutePath)
        val crop = Robolectric.buildActivity(CropActivity::class.java, intent).setup().get()
        val progress = crop.findViewById<View>(R.id.crop_progress)
        idleUntil("the page loaded") { progress.visibility != View.VISIBLE }
        crop.findViewById<View>(R.id.crop_save).performClick()
        return crop
    }

    /** The one picture saved is scanned for galleries. */
    private fun assertInGalleries(prefix: String) {
        val file = saved().single()
        assertTrue(file.name, file.name.startsWith(prefix) && file.name.endsWith(".png"))
        assertTrue(file.length() > 0)
        assertTrue(file.path in ShadowMediaScannerConnection.getSavedPaths())
    }

    @Test
    fun aPageGoesToPictures() {
        allowFiles()
        savePage()
        assertEquals("Saved to Pictures/Emanata", toastShown())
        assertInGalleries("Book_01_p1_")
    }

    @Test
    fun aCropGoesToPictures() {
        allowFiles()
        val crop = saveCrop()
        assertEquals("Saved to Pictures/Emanata", toastShown())
        assertInGalleries("crop_")
        assertTrue(crop.isFinishing)
    }

    @Test
    @Config(sdk = [29])
    fun aCropIsSavedThoughItsScreenClosesAtOnce() {
        val page = File(tmp.newFolder(), "page.png").apply { writeBytes(TestImages.png(26, 40)) }
        val intent = Intent(context, CropActivity::class.java).putExtra(CropActivity.EXTRA_PATH, page.absolutePath)
        val controller = Robolectric.buildActivity(CropActivity::class.java, intent).setup()
        val crop = controller.get()
        val progress = crop.findViewById<View>(R.id.crop_progress)
        idleUntil("the page loaded") { progress.visibility != View.VISIBLE }
        val resolver = shadowOf(context.contentResolver)
        val saved = resolver.insertStatements.size
        controller.closeRightAfter { crop.findViewById<View>(R.id.crop_save).performClick() }
        idleUntil("the crop saved") { resolver.insertStatements.size > saved }
    }

    @Test
    @Config(sdk = [29])
    fun aCropIsSavedOnceThoughSaveIsTappedTwice() {
        val page = File(tmp.newFolder(), "page.png").apply { writeBytes(TestImages.png(26, 40)) }
        val intent = Intent(context, CropActivity::class.java).putExtra(CropActivity.EXTRA_PATH, page.absolutePath)
        val crop = Robolectric.buildActivity(CropActivity::class.java, intent).setup().get()
        val progress = crop.findViewById<View>(R.id.crop_progress)
        idleUntil("the page loaded") { progress.visibility != View.VISIBLE }
        val resolver = shadowOf(context.contentResolver)
        val saved = resolver.insertStatements.size
        val save = crop.findViewById<View>(R.id.crop_save)
        withIoBusy { repeat(2) { save.performClick() } }
        idleUntil("the crop saved") { crop.isFinishing }
        // Nor while the screen goes.
        save.performClick()
        withIoBusy { }
        assertEquals(1, resolver.insertStatements.size - saved)
    }

    @Test
    @Config(sdk = [29])
    fun fromAndroid10BothGoThroughTheMediaStoreUnasked() {
        for ((save, prefix) in listOf<Pair<() -> Activity, String>>({ savePage() } to "Book_01_p1_", { saveCrop() } to "crop_")) {
            ShadowToast.reset()
            val screen = save()
            assertEquals("Saved to Pictures/Emanata", toastShown())
            assertEquals(null, shadowOf(screen).lastRequestedPermission)
            val values = shadowOf(context.contentResolver).insertStatements.last().contentValues
            assertEquals("Pictures/Emanata", values.getAsString("relative_path"))
            assertTrue(values.getAsString("_display_name").startsWith(prefix))
        }
    }

    @Test
    @Config(sdk = [29])
    fun fullStorageIsNamedAsTheReason() {
        for ((save, said) in listOf<Pair<() -> Activity, String>>({ savePage() } to "Couldn't save the page", { saveCrop() } to "Couldn't save the crop")) {
            for ((message, reason) in listOf("write failed: ENOSPC (No space left on device)" to ": Not enough free space", "write failed: EIO (I/O error)" to "")) {
                ShadowToast.reset()
                val resolver = shadowOf(context.contentResolver)
                val stopped = object : OutputStream() {
                    override fun write(b: Int) = throw IOException(message)
                }
                // The pictures inserted are numbered from 1.
                for (id in 1L..4L) resolver.registerOutputStream(ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id), stopped)
                save()
                assertEquals(said + reason, toastShown())
            }
        }
    }

    @Test
    fun withoutFileAccessItIsAskedForFirst() {
        for (granted in listOf(false, true)) {
            val viewer = savePage()
            val asked = shadowOf(viewer).lastRequestedPermission
            assertEquals(listOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), asked.requestedPermissions.toList())
            val answer = if (granted) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED
            if (granted) allowFiles()
            viewer.onRequestPermissionsResult(asked.requestCode, asked.requestedPermissions, intArrayOf(answer))
            assertEquals(if (granted) "Saved to Pictures/Emanata" else "Not saved: Emanata has no access to files", toastShown())
            assertEquals(if (granted) 1 else 0, saved().size)
        }
    }
}
