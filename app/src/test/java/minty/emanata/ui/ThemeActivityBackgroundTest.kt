package minty.emanata.ui

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.slider.Slider
import minty.emanata.R
import minty.emanata.testing.close
import minty.emanata.testing.closeRightAfter
import minty.emanata.testing.idleUntil
import minty.emanata.theme.BackgroundAdjust
import minty.emanata.theme.BackgroundAnchor
import minty.emanata.theme.BackgroundArt
import minty.emanata.theme.BackgroundFit
import minty.emanata.theme.BackgroundImage
import minty.emanata.theme.BackgroundImages
import minty.emanata.theme.LiveTheme
import minty.emanata.theme.ThemeBackground
import minty.emanata.theme.ThemeJson
import minty.emanata.theme.ThemePresets
import minty.emanata.theme.ThemeStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowToast
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** The Theme screen's Background image part: which image, how opaque, where; stored at once and shown in the previews. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ThemeActivityBackgroundTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val store = ThemeStore(context)

    @Before
    fun setUp() {
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        File(context.filesDir, BackgroundImages.DIR).deleteRecursively()
        LiveTheme.resetForTest()
    }

    @After
    fun tearDown() = LiveTheme.resetForTest()

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun open(): ThemeActivity = Robolectric.buildActivity(ThemeActivity::class.java).setup().get().also { idle() }

    private fun dialog() = ShadowDialog.getLatestDialog() as AlertDialog

    /** Taps the picker [button] and then [choice] in the list it opens. */
    private fun ThemeActivity.pick(button: Int, choice: String) {
        findViewById<View>(button).performClick()
        val list = dialog().listView
        val at = (0 until list.adapter.count).first { list.adapter.getItem(it).toString() == choice }
        shadowOf(list).performItemClick(at)
        idle()
    }

    private fun ThemeActivity.pane(id: Int) = findViewById<FrameLayout>(id).background as BackgroundDrawable

    private fun ThemeActivity.shown(id: Int) = findViewById<View>(id).isShown

    private fun png(width: Int = 90): ByteArray {
        val b = Bitmap.createBitmap(width, 60, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.MAGENTA) }
        return ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
    }

    /** Answers the file picker the screen has open with a file holding [bytes]. */
    private fun ThemeActivity.answer(bytes: ByteArray) = answer(bytes.inputStream())

    private fun ThemeActivity.answer(file: InputStream) {
        val asked = shadowOf(this).nextStartedActivityForResult
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, asked.intent.action)
        val uri = Uri.parse("content://test.files/picked")
        // A theme file is read by the screen, a picture by the app, which outlives it.
        for (reader in listOf(contentResolver, context.contentResolver)) shadowOf(reader).registerInputStream(uri, file)
        activityResultRegistry.dispatchResult(asked.requestCode, Activity.RESULT_OK, Intent().setData(uri))
    }

    @Test
    fun aLineTellsItFromTheReadersImageBackground() {
        val screen = open()
        assertTrue(screen.shown(R.id.theme_background_hint))
        val hint = screen.findViewById<TextView>(R.id.theme_background_hint).text.toString()
        assertEquals("Behind the library, and around pages when Image background is Theme", hint)
        // By the names that setting and its choice have in Settings.
        assertTrue(context.getString(R.string.pref_surround) in hint && context.getString(R.string.surround_theme) in hint)
    }

    @Test
    fun aBuiltInsBackgroundIsChosenPlacedAndReset() {
        val screen = open()
        assertEquals("Infinity", screen.findViewById<TextView>(R.id.theme_background_image).text.toString())
        assertFalse(screen.shown(R.id.theme_background_reset))
        screen.pick(R.id.theme_background_image, "Pumpkin")
        // The drawing as its own theme places it.
        assertEquals(ThemePresets.background(ThemePresets.PUMPKIN), store.background())
        assertEquals(store.background(), screen.pane(R.id.theme_preview_light).background)
        assertTrue(screen.shown(R.id.theme_background_reset))
        screen.pick(R.id.theme_background_fit, "Tile")
        screen.pick(R.id.theme_background_anchor, "Bottom right")
        val placed = store.background()!!
        assertEquals(BackgroundFit.TILE to BackgroundAnchor.BOTTOM_RIGHT, placed.fit to placed.anchor)
        assertEquals("Tile", screen.findViewById<TextView>(R.id.theme_background_fit).text.toString())
        // Still Infinity, no copy asked for.
        assertEquals(ThemePresets.INFINITY, store.currentId)
        screen.findViewById<View>(R.id.theme_background_reset).performClick()
        idle()
        assertEquals(ThemePresets.background(ThemePresets.INFINITY), store.background())
        assertFalse(screen.shown(R.id.theme_background_reset))
    }

    @Test
    fun aNewPlaceDropsTheAdjustmentMadeForTheOldOne() {
        store.setBackground(ThemePresets.INFINITY, store.background()!!.copy(adjust = BackgroundAdjust(0.5, 0.5, 2.0, 10.0)))
        open().pick(R.id.theme_background_fit, "Fit the screen")
        assertEquals(BackgroundAdjust.NONE, store.background()!!.adjust)
    }

    @Test
    fun noneLeavesTheThemesColorAlone() {
        val screen = open()
        screen.pick(R.id.theme_background_image, "None")
        assertNull(store.background())
        assertNull(screen.pane(R.id.theme_preview_dark).background)
        for (id in listOf(R.id.theme_background_opacity, R.id.theme_background_fit, R.id.theme_background_anchor, R.id.theme_background_adjust)) assertFalse(screen.shown(id))
        val pane = screen.findViewById<FrameLayout>(R.id.theme_preview_light)
        assertNull(pane.findViewById<View>(R.id.preview_mode).background)
        assertEquals(255, Color.alpha(pane.findViewById<MaterialCardView>(R.id.preview_card).cardBackgroundColor.defaultColor))
        // The theme's own is one tap away.
        assertTrue(screen.shown(R.id.theme_background_reset))
    }

    @Test
    fun opacityIsStoredAndClosesTheSurfacesUnderText() {
        store.setBackground(ThemePresets.INFINITY, store.background()!!.copy(opacity = 60))
        val screen = open()
        val pane = screen.findViewById<FrameLayout>(R.id.theme_preview_light)
        fun card() = Color.alpha(pane.findViewById<MaterialCardView>(R.id.preview_card).cardBackgroundColor.defaultColor)
        val before = card()
        assertTrue("$before", before < 255)
        val slider = screen.findViewById<Slider>(R.id.theme_background_opacity)
        assertEquals(60f, slider.value)
        slider.requestFocus()
        repeat(30) { slider.onKeyDown(KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT)) }
        assertEquals(90f, slider.value)
        assertEquals(90, store.background()!!.opacity)
        assertEquals("Opacity · 90%", screen.findViewById<TextView>(R.id.theme_background_opacity_label).text.toString())
        assertEquals(90, screen.pane(R.id.theme_preview_light).background!!.opacity)
        assertTrue("${card()} after $before", card() > before)
        assertNotNull(pane.findViewById<View>(R.id.preview_error).background)
        // A copy saved right after has it too.
        screen.findViewById<View>(R.id.theme_save_as).performClick()
        dialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        assertEquals(90, store.customs().single().background!!.opacity)
    }

    @Test
    fun aPictureIsAddedAsACopy() {
        val screen = open()
        screen.pick(R.id.theme_background_image, "Add a picture…")
        screen.answer(png())
        assertFalse(screen.findViewById<View>(R.id.theme_background_image).isEnabled)
        idleUntil("the picture added") { store.background()?.image is BackgroundImage.File && screen.background.adding == null }
        idle()
        val background = store.background()!!
        assertEquals(ThemeBackground(background.image, 25), background)
        assertNotNull(BackgroundImages(context).file((background.image as BackgroundImage.File).name))
        val button = screen.findViewById<MaterialButton>(R.id.theme_background_image)
        assertTrue(button.isEnabled)
        assertEquals("Your picture", button.text.toString())
    }

    /** [bytes], read only after [release]. */
    private class Slow(bytes: ByteArray) : FilterInputStream(bytes.inputStream()) {
        val release = CountDownLatch(1)

        override fun read(): Int = waiting { super.read() }

        override fun read(b: ByteArray, off: Int, len: Int): Int = waiting { super.read(b, off, len) }

        private fun waiting(read: () -> Int): Int {
            release.await(60, TimeUnit.SECONDS)
            return read()
        }
    }

    @Test
    fun aPictureBeingAddedOutlivesATurnOfTheDevice() {
        val controller = Robolectric.buildActivity(ThemeActivity::class.java).setup()
        idle()
        fun button() = controller.get().findViewById<MaterialButton>(R.id.theme_background_image)
        for ((bytes, shown) in listOf(png() to "Your picture", "not a picture".toByteArray() to "Infinity")) {
            store.setBackground(ThemePresets.INFINITY, ThemePresets.background(ThemePresets.INFINITY))
            controller.get().show()
            val file = Slow(bytes)
            controller.get().pick(R.id.theme_background_image, "Add a picture…")
            controller.get().answer(file)
            val before = controller.get()
            controller.recreate()
            idle()
            assertNotSame(before, controller.get())
            // The new screen waits for it too.
            assertFalse(button().isEnabled)
            assertEquals(context.getString(R.string.theme_background_adding), button().text.toString())
            file.release.countDown()
            idleUntil("the picture added or refused") { controller.get().background.adding == null }
            idle()
            assertTrue(button().isEnabled)
            assertEquals(shown, button().text.toString())
        }
        assertEquals(context.getString(R.string.theme_background_failed), ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun aPictureBeingAddedOutlivesTheScreenButGivesWayToALaterChoice() {
        for (later in listOf(false, true)) {
            val controller = Robolectric.buildActivity(ThemeActivity::class.java).setup()
            idle()
            val file = Slow(png(90 + if (later) 1 else 0))
            controller.get().pick(R.id.theme_background_image, "Add a picture…")
            controller.get().answer(file)
            val adding = controller.get().background.adding!!
            controller.close()
            if (later) store.setBackground(ThemePresets.INFINITY, null)
            file.release.countDown()
            idleUntil("the picture read") { adding.isCompleted }
            assertEquals(!later, store.background()?.image is BackgroundImage.File)
        }
    }

    /** Has a picture added with [meanwhile] done before it is read, and gives the background after. */
    private fun addedWhile(meanwhile: ThemeActivity.() -> Unit): ThemeBackground {
        store.setBackground(ThemePresets.INFINITY, ThemePresets.background(ThemePresets.INFINITY)!!.copy(opacity = 40))
        val controller = Robolectric.buildActivity(ThemeActivity::class.java).setup()
        idle()
        val screen = controller.get()
        val file = Slow(png())
        screen.pick(R.id.theme_background_image, "Add a picture…")
        screen.answer(file)
        screen.meanwhile()
        assertNotNull("read before the change", screen.background.adding)
        file.release.countDown()
        idleUntil("the picture read") { screen.background.adding == null }
        controller.close()
        return store.background()!!
    }

    @Test
    fun aPictureBeingAddedTakesThePlaceOfAnImageMovedMeanwhile() {
        val opacity = addedWhile {
            val slider = findViewById<Slider>(R.id.theme_background_opacity)
            slider.requestFocus()
            repeat(5) { slider.onKeyDown(KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT)) }
            assertEquals(45, store.background()!!.opacity)
        }
        // It comes at the opacity set meanwhile.
        assertEquals(ThemeBackground(opacity.image, 45), opacity)
        assertTrue("${opacity.image}", opacity.image is BackgroundImage.File)
        for ((button, choice) in listOf(R.id.theme_background_anchor to "Bottom right", R.id.theme_background_fit to "Tile")) {
            val image = addedWhile { pick(button, choice) }.image
            assertTrue("$choice: $image", image is BackgroundImage.File)
        }
    }

    @Test
    fun resetWhileAPictureIsAddedWins() {
        assertEquals(ThemePresets.background(ThemePresets.INFINITY), addedWhile { findViewById<View>(R.id.theme_background_reset).performClick() })
    }

    /** Opens the Theme screen and has it ask for a file to import. */
    private fun importing() = Robolectric.buildActivity(ThemeActivity::class.java).setup().also {
        idle()
        it.get().findViewById<View>(R.id.theme_import).performClick()
    }

    private fun shared(name: String) = ThemeJson.export(store.find(ThemePresets.INK)!!.copy(name = name, background = null), null).toByteArray()

    @Test
    fun aThemeIsImportedAndAppliedThoughTheScreenClosesAtOnce() {
        val controller = importing()
        assertNull(LiveTheme.colors)
        controller.closeRightAfter { controller.get().answer(shared("Shared")) }
        idleUntil("the theme applied") { LiveTheme.colors != null }
        assertEquals("Shared", store.current().name)
        assertEquals(store.colors(), LiveTheme.colors)
    }

    @Test
    fun aThemeChosenWhileAnotherIsImportedStaysChosen() {
        val controller = importing()
        val file = Slow(shared("Shared"))
        controller.get().answer(file)
        store.select(ThemePresets.PUMPKIN)
        file.release.countDown()
        idleUntil("the theme imported") { store.customs().isNotEmpty() }
        assertEquals(ThemePresets.PUMPKIN, store.currentId)
        controller.close()
    }

    @Test
    fun aThemeIsExportedThoughTheScreenClosesAtOnce() {
        val controller = Robolectric.buildActivity(ThemeActivity::class.java).setup()
        idle()
        val screen = controller.get()
        screen.findViewById<View>(R.id.theme_export).performClick()
        val asked = shadowOf(screen).nextStartedActivityForResult
        val uri = Uri.parse("content://test.files/Closed.json")
        val out = ByteArrayOutputStream()
        shadowOf(screen.contentResolver).registerOutputStream(uri, out)
        controller.closeRightAfter { screen.activityResultRegistry.dispatchResult(asked.requestCode, Activity.RESULT_OK, Intent().setData(uri)) }
        idleUntil("the theme written") { out.size() > 0 }
    }

    @Test
    fun whatIsNoPictureChangesNothing() {
        val screen = open()
        screen.pick(R.id.theme_background_image, "Add a picture…")
        screen.answer("not a picture".toByteArray())
        idleUntil("the picture refused") { screen.background.adding == null }
        idle()
        assertEquals(context.getString(R.string.theme_background_failed), ShadowToast.getTextOfLatestToast())
        assertEquals(ThemePresets.background(ThemePresets.INFINITY), store.background())
        assertTrue(screen.findViewById<View>(R.id.theme_background_image).isEnabled)
    }

    @Test
    fun aThemeFilesPictureIsKeptHere() {
        val images = BackgroundImages(context)
        val name = images.keep(png())!!
        val theme = store.find(ThemePresets.INK)!!.copy(name = "Shared", background = ThemeBackground(BackgroundImage.File(name), 50))
        val text = ThemeJson.export(theme, images.bytes(name))
        images.file(name)!!.delete()
        val screen = open()
        screen.findViewById<View>(R.id.theme_import).performClick()
        screen.answer(text.toByteArray())
        idleUntil("the theme imported") { store.customs().isNotEmpty() }
        assertEquals(theme.background, store.customs().single().background)
        assertNotNull(images.file(name))
    }

    @Test
    fun aThemeFileNamingAPictureItLacksComesWithoutOne() {
        val theme = store.find(ThemePresets.INK)!!.copy(name = "Shared", background = ThemeBackground(BackgroundImage.File("0".repeat(32)), 50))
        // Nothing in it, and a picture larger than any this app writes.
        for ((n, picture) in listOf(null, png(BackgroundImages.MAX_SIDE + 1)).withIndex()) {
            val screen = open()
            screen.findViewById<View>(R.id.theme_import).performClick()
            screen.answer(ThemeJson.export(theme, picture).toByteArray())
            idleUntil("the theme imported") { store.customs().size > n }
            assertNull(store.customs().last().background)
        }
    }

    @Test
    fun anExportHoldsThePicture() {
        val images = BackgroundImages(context)
        val name = images.keep(png())!!
        store.setBackground(ThemePresets.INFINITY, ThemeBackground(BackgroundImage.File(name)))
        val screen = open()
        screen.findViewById<View>(R.id.theme_export).performClick()
        val asked = shadowOf(screen).nextStartedActivityForResult
        val uri = Uri.parse("content://test.files/Infinity.json")
        val out = ByteArrayOutputStream()
        shadowOf(screen.contentResolver).registerOutputStream(uri, out)
        screen.activityResultRegistry.dispatchResult(asked.requestCode, Activity.RESULT_OK, Intent().setData(uri))
        idleUntil("the theme written") { ShadowToast.getTextOfLatestToast() == context.getString(R.string.theme_exported) }
        val picture = ThemeJson.picture(out.toString(Charsets.UTF_8.name()))!!
        assertTrue(images.bytes(name)!!.contentEquals(picture))
    }

    @Test
    fun adjustGoesToTheLibrary() {
        val screen = open()
        screen.findViewById<View>(R.id.theme_background_adjust).performClick()
        val intent = shadowOf(screen).nextStartedActivity
        assertEquals(ListActivity::class.java.name, intent.component!!.className)
        assertTrue(intent.flags and Intent.FLAG_ACTIVITY_CLEAR_TOP != 0)
        // Nothing to see at no opacity, so nothing to adjust.
        store.setBackground(ThemePresets.INFINITY, ThemeBackground(BackgroundImage.Art(BackgroundArt.INK), 0))
        assertFalse(open().findViewById<View>(R.id.theme_background_adjust).isEnabled)
    }

    @Test
    @Config(sdk = [29])
    fun adjustAsksBeforeClosingAnOpenBook() {
        // A book with no library under it stays open: the library opens above it.
        val file = File(context.filesDir, "Book.cbz")
        ZipOutputStream(file.outputStream()).use { z -> z.putNextEntry(ZipEntry("1.png")); z.write(png()) }
        val book = Robolectric.buildActivity(ViewerActivity::class.java, Intent().putExtra(ViewerActivity.EXTRA_PATH, file.path)).create()
        assertTrue(book.get().screensInTask().contains(book.get()))
        val screen = open()
        // The library asks for storage access of its own, so only its own start counts.
        fun went() = generateSequence { shadowOf(screen).nextStartedActivity }.toList().any { it.component?.className == ListActivity::class.java.name }
        screen.findViewById<View>(R.id.theme_background_adjust).performClick()
        assertTrue(went())
        val library = Robolectric.buildActivity(ListActivity::class.java).create()
        ShadowDialog.reset()
        screen.findViewById<View>(R.id.theme_background_adjust).performClick()
        assertFalse(went())
        dialog().getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        idle()
        assertFalse(went())
        screen.findViewById<View>(R.id.theme_background_adjust).performClick()
        dialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        assertTrue(went())
        // The book closed, nothing is asked.
        book.destroy()
        screen.findViewById<View>(R.id.theme_background_adjust).performClick()
        assertTrue(went())
        library.destroy()
    }
}
