package minty.emanata.ui

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Looper
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatDelegate
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.card.MaterialCardView
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import minty.emanata.R
import minty.emanata.data.Prefs
import minty.emanata.testing.assertTyping
import minty.emanata.testing.closeRightAfter
import minty.emanata.testing.idleUntil
import minty.emanata.theme.LiveTheme
import minty.emanata.theme.ThemeDerivation
import minty.emanata.theme.ThemeFade
import minty.emanata.theme.ThemeJson
import minty.emanata.theme.ThemeKey
import minty.emanata.theme.ThemePresets
import minty.emanata.theme.ThemeResources
import minty.emanata.theme.ThemeRole
import minty.emanata.theme.ThemeStore
import minty.emanata.ui.colorpicker.ColorPickerDialog
import minty.emanata.ui.colorpicker.HexSwatchView
import minty.emanata.ui.colorpicker.PickerColors
import minty.emanata.util.Backup
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowToast
import java.io.ByteArrayOutputStream
import java.time.Duration
import java.util.concurrent.CountDownLatch

/** The Theme screen: choosing a preset, previewing it, copying and editing one, all applied at once. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ThemeActivityTest {

    private val context = ApplicationProvider.getApplicationContext<Application>()

    @Before
    fun setUp() {
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        LiveTheme.resetForTest()
        forgetEarlierActivities()
    }

    /** Drops AppCompat's list of live activities, so a night mode change recreates only this test's screens, not ones earlier tests in this JVM left alive. */
    private fun forgetEarlierActivities() {
        val type = AppCompatDelegate::class.java
        val lock = type.getDeclaredField("sActivityDelegatesLock").apply { isAccessible = true }.get(null)!!
        val delegates = type.getDeclaredField("sActivityDelegates").apply { isAccessible = true }.get(null) as MutableSet<*>
        synchronized(lock) { delegates.clear() }
    }

    @After
    fun tearDown() {
        LiveTheme.resetForTest()
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun open(): ActivityController<ThemeActivity> = Robolectric.buildActivity(ThemeActivity::class.java).setup().also { idle() }

    private fun color(activity: Activity, attr: Int): Int {
        val value = TypedValue()
        assertTrue(activity.theme.resolveAttribute(attr, value, true))
        return value.data
    }

    private val primary = androidx.appcompat.R.attr.colorPrimary

    private fun rows(activity: Activity): List<MaterialCardView> {
        val list = activity.findViewById<LinearLayout>(R.id.theme_presets)
        return (0 until list.childCount).map { list.getChildAt(it) as MaterialCardView }
    }

    private fun row(activity: Activity, id: String) = rows(activity).single { it.tag == id }

    private fun keyRow(activity: Activity, key: ThemeKey): View = activity.findViewById<ViewGroup>(R.id.theme_keys).findViewWithTag(key.id)

    private fun latestDialog() = ShadowDialog.getLatestDialog() as AlertDialog

    @Test
    fun listsTheBuiltInsWithInfinityChosen() {
        val activity = open().get()
        val ids = rows(activity).map { it.tag }
        assertEquals(ThemePresets.ORDER, ids)
        assertEquals(listOf(ThemePresets.INFINITY), rows(activity).filter { it.isChecked }.map { it.tag })
        assertEquals("Infinity", row(activity, ThemePresets.INFINITY).findViewById<TextView>(R.id.preset_name).text.toString())
        // A built-in is read-only: no rename or delete, a hint to save a copy.
        assertFalse(activity.findViewById<View>(R.id.theme_rename).isShown)
        assertFalse(activity.findViewById<View>(R.id.theme_delete).isShown)
        assertTrue(activity.findViewById<View>(R.id.theme_read_only).isShown)
        assertTrue(activity.findViewById<View>(R.id.theme_save_as).isShown)
    }

    @Test
    fun previewShowsThePresetInLightAndDarkSideBySide() {
        Prefs(context).themePreset = ThemePresets.NEWSPRINT
        val activity = open().get()
        val colors = ThemeDerivation.derive(ThemeStore(context).current())
        fun background(id: Int) = (activity.findViewById<FrameLayout>(id).background as BackgroundDrawable).base
        assertEquals(colors.light.getValue(ThemeRole.BACKGROUND), background(R.id.theme_preview_light))
        assertEquals(colors.dark.getValue(ThemeRole.BACKGROUND), background(R.id.theme_preview_dark))
        fun pill(id: Int, light: Boolean) = ((activity.findViewById<FrameLayout>(if (light) R.id.theme_preview_light else R.id.theme_preview_dark)
            .findViewById<View>(id)).background as GradientDrawable).color!!.defaultColor
        assertEquals(colors.light.getValue(ThemeRole.READ), pill(R.id.preview_read, true))
        assertEquals(colors.dark.getValue(ThemeRole.PROGRESS), pill(R.id.preview_progress, false))
        // The preview's own text reads on it.
        val dark = activity.findViewById<FrameLayout>(R.id.theme_preview_dark)
        assertEquals(colors.dark.getValue(ThemeRole.ON_SURFACE), dark.findViewById<TextView>(R.id.preview_bar).currentTextColor)
    }

    @Test
    fun choosingAPresetAppliesItAtOnceBehindAFade() {
        val controller = open()
        // A frame laid out: the screen as shown is what fades.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
        val before = controller.get()
        assertTrue(before.window.decorView.width > 0)
        row(before, ThemePresets.PUMPKIN).performClick()
        idle()
        val after = controller.get()
        assertNotSame(before, after)
        assertEquals(ThemePresets.PUMPKIN, Prefs(context).themePreset)
        val pumpkin = ThemeDerivation.derive(ThemeStore(context).current())
        assertEquals(pumpkin.light.getValue(ThemeRole.PRIMARY), color(after, primary))
        assertEquals(listOf(ThemePresets.PUMPKIN), rows(after).filter { it.isChecked }.map { it.tag })
        // The old screen was kept and laid over the new one to fade out ([fadeLaysTheOldScreenOverTheNewAndRemovesIt]).
        assertFalse(ThemeFade.pending)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ThemeFade.FADE_MS * 3))
        assertNull(after.window.decorView.findViewWithTag<View>(ThemeFade.TAG))
        // Back to Infinity: the app's own colors again.
        row(after, ThemePresets.INFINITY).performClick()
        idle()
        assertEquals(ThemeResources.shipped(context).light.getValue(ThemeRole.PRIMARY), color(controller.get(), primary))
    }

    @Test
    fun fadeLaysTheOldScreenOverTheNewAndRemovesIt() {
        val first = open()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
        ThemeFade.capture(first.get())
        assertTrue(ThemeFade.pending)
        // Only the same kind of screen takes it.
        val other = Robolectric.buildActivity(AboutActivity::class.java).setup().get()
        ThemeFade.play(other)
        assertNull(other.window.decorView.findViewWithTag<View>(ThemeFade.TAG))
        val next = Robolectric.buildActivity(ThemeActivity::class.java).create().get()
        assertFalse(ThemeFade.pending)
        val cover = next.window.decorView.findViewWithTag<View>(ThemeFade.TAG)
        assertNotNull(cover)
        assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO, cover.importantForAccessibility)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ThemeFade.FADE_MS * 3))
        assertNull(next.window.decorView.findViewWithTag<View>(ThemeFade.TAG))
    }

    /**
     * Runs [test] with software drawing refused, as by a window showing hardware bitmaps, and
     * window copies handed to [copies] (the bitmap to fill and what to tell when done).
     */
    private fun withWindowCopies(copies: MutableList<Pair<android.graphics.Bitmap, (Boolean) -> Unit>>, test: () -> Unit) {
        val software = ThemeFade.draw
        val window = ThemeFade.copy
        ThemeFade.draw = { throw IllegalArgumentException("Software rendering doesn't support hardware bitmaps") }
        ThemeFade.copy = { _, into, done -> copies += into to done }
        try {
            test()
        } finally {
            ThemeFade.draw = software
            ThemeFade.copy = window
        }
    }

    private fun cover(activity: Activity): View? = activity.window.decorView.findViewWithTag(ThemeFade.TAG)

    @Test
    fun aScreenThatCannotBeDrawnInSoftwareFadesFromACopyOfTheWindowLandingAfterTheNewScreen() {
        val first = open()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
        val copies = ArrayList<Pair<android.graphics.Bitmap, (Boolean) -> Unit>>()
        withWindowCopies(copies) {
            ThemeFade.capture(first.get())
            val (into, done) = copies.single()
            assertEquals(first.get().window.decorView.width, into.width)
            assertTrue(ThemeFade.pending)
            // Made before the copy lands: it waits for it.
            val next = Robolectric.buildActivity(ThemeActivity::class.java).create().get()
            assertNull(cover(next))
            assertTrue(ThemeFade.pending)
            into.eraseColor(0xFF112233.toInt())
            done(true)
            val shown = cover(next) as android.widget.ImageView
            assertSame(into, (shown.drawable as android.graphics.drawable.BitmapDrawable).bitmap)
            assertFalse(ThemeFade.pending)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ThemeFade.FADE_MS * 3))
            assertNull(cover(next))
        }
    }

    @Test
    fun aWindowCopyLandingBeforeTheNewScreenIsLaidOverIt() {
        val first = open()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
        val copies = ArrayList<Pair<android.graphics.Bitmap, (Boolean) -> Unit>>()
        withWindowCopies(copies) {
            ThemeFade.capture(first.get())
            copies.single().second(true)
            assertTrue(ThemeFade.pending)
            val next = Robolectric.buildActivity(ThemeActivity::class.java).create().get()
            assertNotNull(cover(next))
            assertFalse(ThemeFade.pending)
        }
    }

    @Test
    fun aFailedWindowCopyLeavesNoCover() {
        val first = open()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
        val copies = ArrayList<Pair<android.graphics.Bitmap, (Boolean) -> Unit>>()
        withWindowCopies(copies) {
            // Failing after the new screen was made, and before it.
            ThemeFade.capture(first.get())
            val waiting = Robolectric.buildActivity(ThemeActivity::class.java).create().get()
            val (into, done) = copies.single()
            done(false)
            assertNull(cover(waiting))
            assertFalse(ThemeFade.pending)
            assertTrue(into.isRecycled)
            ThemeFade.capture(first.get())
            copies.last().second(false)
            assertFalse(ThemeFade.pending)
            assertNull(cover(Robolectric.buildActivity(ThemeActivity::class.java).create().get()))
            // One that never lands is let go of.
            ThemeFade.capture(first.get())
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ThemeFade.KEEP_MS + 100))
            assertFalse(ThemeFade.pending)
            copies.last().second(true)
            assertTrue(copies.last().first.isRecycled)
            assertNull(cover(Robolectric.buildActivity(ThemeActivity::class.java).create().get()))
        }
    }

    @Test
    fun aKeptScreenNoActivityTakesIsLetGo() {
        val first = open()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
        ThemeFade.capture(first.get())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ThemeFade.KEEP_MS - 100))
        assertTrue(ThemeFade.pending)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
        assertFalse(ThemeFade.pending)
        // A screen made later gets no stale cover.
        val next = Robolectric.buildActivity(ThemeActivity::class.java).create().get()
        assertNull(next.window.decorView.findViewWithTag<View>(ThemeFade.TAG))
    }

    @Test
    fun editingABuiltInOffersACopyThenItsKeyColorsChange() {
        val controller = open()
        keyRow(controller.get(), ThemeKey.PRIMARY).findViewById<MaterialButton>(R.id.key_light).performClick()
        val name = latestDialog()
        assertEquals("Infinity copy", name.findViewById<TextInputEditText>(R.id.theme_name_input)!!.text.toString())
        name.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        val copy = ThemeStore(context).current()
        assertFalse(copy.builtIn)
        assertEquals("Infinity copy", copy.name)
        // A copy of Infinity looks the same.
        assertEquals(ThemeResources.shipped(context).light.getValue(ThemeRole.PRIMARY), color(controller.get(), primary))
        val screen = controller.get()
        assertTrue(screen.findViewById<View>(R.id.theme_rename).isShown)
        assertFalse(screen.findViewById<View>(R.id.theme_read_only).isShown)

        val picker = openPicker(screen, ThemeKey.PRIMARY, dark = false)
        assertEquals("#4F46E5", pickerHex(picker).text.toString())
        pickerHex(picker).text = "0A7A3C"
        picker.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        val edited = ThemeStore(context).current()
        assertEquals(0xFF0A7A3C.toInt(), edited.palette(false)[ThemeKey.PRIMARY])
        val colors = ThemeDerivation.derive(edited)
        val now = controller.get()
        assertNotSame(screen, now)
        assertEquals(colors.light.getValue(ThemeRole.PRIMARY), color(now, primary))
        assertEquals("#0A7A3C", keyRow(now, ThemeKey.PRIMARY).findViewById<MaterialButton>(R.id.key_light).text.toString())
        // The picker closed with the old screen and is not brought back on the new one.
        assertFalse(picker.isShowing)
        assertNull(now.supportFragmentManager.findFragmentByTag(ColorPickerDialog.TAG))
    }

    /** Taps [key]'s light or [dark] button and returns the picker it opens. */
    private fun openPicker(activity: ThemeActivity, key: ThemeKey, dark: Boolean): AlertDialog {
        keyRow(activity, key).findViewById<MaterialButton>(if (dark) R.id.key_dark else R.id.key_light).performClick()
        idle()
        return shownPicker()!!
    }

    private fun shownPicker(): AlertDialog? =
        (ShadowDialog.getLatestDialog() as? AlertDialog)?.takeIf { it.isShowing && it.findViewById<View>(R.id.color_picker_hex) != null }

    private fun pickerHex(picker: AlertDialog) = picker.findViewById<TextView>(R.id.color_picker_hex)!!

    @Test
    fun thePickerOffersTheModesKeyColorsAndMeasuresContrastOnItsBackground() {
        val store = ThemeStore(context)
        val copy = store.saveAs(store.find(ThemePresets.PUMPKIN)!!, "Mine")
        val activity = open().get()
        val picker = openPicker(activity, ThemeKey.TERTIARY, dark = true)
        val keys = copy.palette(true)
        assertEquals(ThemeKey.entries.map { keys[it] }.distinct(), offered(picker))
        val background = ThemeDerivation.derive(copy).dark.getValue(ThemeRole.BACKGROUND)
        val ratio = PickerColors.contrast(keys[ThemeKey.TERTIARY], background)
        val badge = picker.findViewById<TextView>(R.id.color_picker_contrast)!!
        assertTrue(badge.isShown)
        assertTrue(badge.text.toString(), badge.text.contains(String.format(java.util.Locale.getDefault(), "%.1f", Math.floor(ratio * 10) / 10)))
        picker.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        idle()
        // The background itself has nothing to be measured against.
        val neutral = openPicker(activity, ThemeKey.NEUTRAL, dark = true)
        assertFalse(neutral.findViewById<TextView>(R.id.color_picker_contrast)!!.isShown)
    }

    private fun offered(picker: AlertDialog) = picker.findViewById<HexSwatchView>(R.id.color_picker_offered)!!.layout.cells.map { it.color }

    @Test
    fun theColorsPickedLastAreOfferedFirst() {
        val store = ThemeStore(context)
        store.saveAs(store.find(ThemePresets.PUMPKIN)!!, "Mine")
        val controller = open()
        val picks = (1..Prefs.RECENT_COLORS + 1).map { PickerColors.pack(it, 0x20, 0x30) }
        for (pick in picks) {
            val picker = openPicker(controller.get(), ThemeKey.ERROR, dark = false)
            pickerHex(picker).text = PickerColors.hex(pick)
            picker.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            idle()
        }
        // In either mode, each once, before the mode's own; the oldest dropped.
        val keys = store.current().palette(true).let { palette -> ThemeKey.entries.map { palette[it] }.distinct() }
        assertEquals(picks.reversed().take(Prefs.RECENT_COLORS) + keys, offered(openPicker(controller.get(), ThemeKey.FOLDER, dark = true)))
        val light = openPicker(controller.get(), ThemeKey.FOLDER, dark = false)
        assertEquals(1, offered(light).count { it == picks.last() })
        // Canceled, a color is not one picked.
        pickerHex(light).text = "#010203"
        light.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        idle()
        assertFalse(PickerColors.pack(1, 2, 3) in Prefs(context).recentColors)
    }

    @Test
    fun aPickerReplacedByAnotherKeysEditsTheSecondKey() {
        val store = ThemeStore(context)
        val copy = store.saveAs(store.find(ThemePresets.PUMPKIN)!!, "Mine")
        val activity = open().get()
        openPicker(activity, ThemeKey.ERROR, dark = false)
        val second = openPicker(activity, ThemeKey.FOLDER, dark = true)
        pickerHex(second).text = "#123456"
        second.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        val now = store.current()
        assertEquals(copy.palette(false), now.palette(false))
        assertEquals(0xFF123456.toInt(), now.palette(true)[ThemeKey.FOLDER])
    }

    @Test
    fun cancelingThePickerChangesNothing() {
        val store = ThemeStore(context)
        val copy = store.saveAs(store.find(ThemePresets.INK)!!, "Mine")
        val controller = open()
        val screen = controller.get()
        val picker = openPicker(screen, ThemeKey.ERROR, dark = false)
        pickerHex(picker).text = "#00FF00"
        picker.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        idle()
        fun unchanged() {
            val now = ThemeStore(context).current()
            assertEquals(copy.id, now.id)
            assertEquals(copy.palette(false), now.palette(false))
            assertEquals(copy.palette(true), now.palette(true))
        }
        assertFalse(picker.isShowing)
        assertSame(screen, controller.get())
        unchanged()
        // Back cancels too.
        val again = openPicker(screen, ThemeKey.ERROR, dark = false)
        pickerHex(again).text = "#00FF00"
        again.onBackPressed()
        idle()
        assertFalse(again.isShowing)
        assertSame(screen, controller.get())
        unchanged()
    }

    @Test
    fun aPickerOpenThroughRotationStillEditsItsKey() {
        val store = ThemeStore(context)
        val copy = store.saveAs(store.find(ThemePresets.NEWSPRINT)!!, "Mine")
        val controller = open()
        val picker = openPicker(controller.get(), ThemeKey.FOLDER, dark = true)
        // A short code, applied only on OK, survives as typed.
        pickerHex(picker).text = "#F0A"
        controller.recreate()
        idle()
        val restored = shownPicker()!!
        assertNotSame(picker, restored)
        assertEquals("#F0A", pickerHex(restored).text.toString())
        restored.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        val edited = ThemeStore(context).current()
        assertEquals(0xFFFF00AA.toInt(), edited.palette(true)[ThemeKey.FOLDER])
        assertEquals(copy.palette(false), edited.palette(false))
        assertEquals("#FF00AA", keyRow(controller.get(), ThemeKey.FOLDER).findViewById<MaterialButton>(R.id.key_dark).text.toString())
    }

    @Test
    fun namesMustBeGivenAndFree() {
        val store = ThemeStore(context)
        store.saveAs(store.find(ThemePresets.INK)!!, "Mine")
        store.select(ThemePresets.INFINITY)
        val activity = open().get()
        activity.findViewById<View>(R.id.theme_save_as).performClick()
        val dialog = latestDialog()
        val input = dialog.findViewById<TextInputEditText>(R.id.theme_name_input)!!
        val layout = dialog.findViewById<TextInputLayout>(R.id.theme_name_layout)!!
        dialog.assertTyping(input, selected = "Infinity copy")
        input.setText(" ")
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        assertEquals(context.getString(R.string.theme_name_empty), layout.error)
        input.setText("mine ")
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        assertEquals(context.getString(R.string.theme_name_taken), layout.error)
        assertTrue(dialog.isShowing)
        // A built-in's name is taken too.
        for (builtIn in listOf("ink", " Infinity", "SYSTEM")) {
            layout.error = null
            input.setText(builtIn)
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            assertEquals(builtIn, context.getString(R.string.theme_name_taken), layout.error)
        }
        input.setText("Other")
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        assertFalse(dialog.isShowing)
        assertEquals(listOf("Mine", "Other"), ThemeStore(context).customs().map { it.name })
    }

    @Test
    fun anImportNamedAsABuiltInGetsANameOfItsOwn() {
        val activity = open().get()
        activity.findViewById<View>(R.id.theme_import).performClick()
        val asked = shadowOf(activity).nextStartedActivityForResult
        val uri = Uri.parse("content://test.files/ink.json")
        val json = ThemeJson.export(ThemeStore(context).find(ThemePresets.PUMPKIN)!!.copy(name = "Ink"))
        shadowOf(activity.contentResolver).registerInputStream(uri, json.byteInputStream())
        activity.activityResultRegistry.dispatchResult(asked.requestCode, Activity.RESULT_OK, Intent().setData(uri))
        idleUntil("the theme imported") { ThemeStore(context).customs().isNotEmpty() }
        assertEquals(listOf("Ink (2)"), ThemeStore(context).customs().map { it.name })
    }

    @Test
    fun renameAndDeleteAChosenCopy() {
        val store = ThemeStore(context)
        val copy = store.saveAs(store.find(ThemePresets.ANAGLYPH)!!, "3D")
        val controller = open()
        controller.get().findViewById<View>(R.id.theme_rename).performClick()
        latestDialog().apply {
            findViewById<TextInputEditText>(R.id.theme_name_input)!!.setText("Glasses")
            getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        }
        idle()
        assertEquals("Glasses", ThemeStore(context).current().name)
        assertEquals("Glasses", row(controller.get(), copy.id).findViewById<TextView>(R.id.preset_name).text.toString())
        controller.get().findViewById<View>(R.id.theme_delete).performClick()
        latestDialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        assertEquals(ThemePresets.INFINITY, Prefs(context).themePreset)
        assertTrue(ThemeStore(context).customs().isEmpty())
        assertEquals(ThemePresets.ORDER, rows(controller.get()).map { it.tag })
    }

    @Test
    fun appearanceSetsTheNightMode() {
        val activity = open().get()
        val group = activity.findViewById<MaterialButtonToggleGroup>(R.id.theme_mode)
        assertEquals(R.id.theme_mode_system, group.checkedButtonId)
        activity.findViewById<MaterialButton>(R.id.theme_mode_dark).performClick()
        idle()
        assertEquals("dark", Prefs(context).theme)
        assertEquals(AppCompatDelegate.MODE_NIGHT_YES, AppCompatDelegate.getDefaultNightMode())
    }

    @Test
    fun exportAndImportAskForAFile() {
        val activity = open().get()
        activity.findViewById<View>(R.id.theme_export).performClick()
        val export = shadowOf(activity).nextStartedActivityForResult.intent
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, export.action)
        assertEquals("Infinity.json", export.getStringExtra(Intent.EXTRA_TITLE))
        activity.findViewById<View>(R.id.theme_import).performClick()
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, shadowOf(activity).nextStartedActivityForResult.intent.action)
    }

    @Test
    fun anExportFinishesAfterTheScreenIsMadeAgain() {
        Prefs(context).themePreset = ThemePresets.NEWSPRINT
        val controller = open()
        controller.get().findViewById<View>(R.id.theme_export).performClick()
        val asked = shadowOf(controller.get()).nextStartedActivityForResult
        // Turned or switched Dark/Light while the system's file picker was open.
        controller.recreate()
        idle()
        val activity = controller.get()
        val uri = Uri.parse("content://test.files/Newsprint.json")
        val out = ByteArrayOutputStream()
        shadowOf(activity.contentResolver).registerOutputStream(uri, out)
        activity.activityResultRegistry.dispatchResult(asked.requestCode, Activity.RESULT_OK, Intent().setData(uri))
        idleUntil("the theme written") { out.size() > 0 }
        val written = ThemeJson.import(out.toString(Charsets.UTF_8.name()), "x")!!
        assertEquals("Newsprint", written.name)
        assertEquals(ThemeStore(context).find(ThemePresets.NEWSPRINT)!!.palette(false)[ThemeKey.PRIMARY], written.palette(false)[ThemeKey.PRIMARY])
    }

    @Test
    fun aRestoredBackupsThemeAppliesThoughSettingsClosesAtOnce() {
        val prefs = Prefs(context)
        prefs.theme = "dark"
        prefs.themePreset = ThemePresets.NEWSPRINT
        val backup = Backup.export(context, false)
        prefs.theme = "light"
        prefs.themePreset = ThemePresets.INFINITY
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_NO)
        val controller = Robolectric.buildActivity(SettingsActivity::class.java).setup().also { idle() }
        val settings = controller.get()
        val restore = (settings.supportFragmentManager.findFragmentById(R.id.settings_container) as PreferenceFragmentCompat).findPreference<Preference>("pref_restore")!!
        restore.onPreferenceClickListener!!.onPreferenceClick(restore)
        idle()
        latestDialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        val asked = shadowOf(settings).nextStartedActivityForResult
        val uri = Uri.parse("content://test.files/backup.json")
        shadowOf(context.contentResolver).registerInputStream(uri, backup.byteInputStream())
        controller.closeRightAfter { settings.activityResultRegistry.dispatchResult(asked.requestCode, Activity.RESULT_OK, Intent().setData(uri)) }
        idleUntil("the theme applied") { LiveTheme.colors != null && AppCompatDelegate.getDefaultNightMode() == AppCompatDelegate.MODE_NIGHT_YES }
        assertEquals(ThemePresets.NEWSPRINT, prefs.themePreset)
    }

    @Test
    fun aDialogOpenWhileThePresetChangesClosesWithTheOldScreen() {
        val controller = open()
        val before = controller.get()
        before.findViewById<View>(R.id.theme_save_as).performClick()
        val dialog = latestDialog()
        assertTrue(dialog.isShowing)
        Prefs(context).themePreset = ThemePresets.INK
        LiveTheme.reload(context)
        idle()
        assertNotSame(before, controller.get())
        assertFalse(dialog.isShowing)
        assertEquals(listOf(ThemePresets.INK), rows(controller.get()).filter { it.isChecked }.map { it.tag })
    }

    @Test
    fun aPresetThatCannotBeAppliedLeavesTheScreenWorkingOnInfinity() {
        LiveTheme.tableOf = { _, _ -> throw java.io.IOException("no room") }
        val controller = open()
        row(controller.get(), ThemePresets.PUMPKIN).performClick()
        idle()
        assertEquals(context.getString(R.string.theme_apply_failed), ShadowToast.getTextOfLatestToast())
        val activity = controller.get()
        // Chosen and shown, its preview drawn without its colors; the app keeps its own.
        assertEquals(listOf(ThemePresets.PUMPKIN), rows(activity).filter { it.isChecked }.map { it.tag })
        assertEquals(ThemeResources.shipped(context).light.getValue(ThemeRole.PRIMARY), color(activity, primary))
        assertNotNull(activity.findViewById<FrameLayout>(R.id.theme_preview_light).getChildAt(0))
    }

    @Test
    fun hiddenScreensAreMadeAgainBeforeTheyShowAndTheReaderKindIsKept() {
        val settings = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        val old = settings.get()
        settings.pause().stop()
        val theme = open()
        row(theme.get(), ThemePresets.STRAWBERRY).performClick()
        // Still hidden: made again after a short wait, so changes in a row make it once.
        assertSame(old, settings.get())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(LiveTheme.hiddenDelayMs + 100))
        assertNotSame(old, settings.get())
        val strawberry = ThemeDerivation.derive(ThemeStore(context).current())
        assertEquals(strawberry.light.getValue(ThemeRole.PRIMARY), color(settings.get(), primary))
    }

    @Test
    fun settingsOpensTheScreenAndSummarizesIt() {
        Prefs(context).themePreset = ThemePresets.INK
        Prefs(context).theme = "dark"
        val settings = Robolectric.buildActivity(SettingsActivity::class.java).setup().get()
        val fragment = settings.supportFragmentManager.findFragmentById(R.id.settings_container) as PreferenceFragmentCompat
        val row = fragment.findPreference<ThemePreference>("pref_theme")!!
        assertEquals("Ink · Dark", row.summary.toString())
        row.performClick()
        assertEquals(ThemeActivity::class.java.name, shadowOf(settings).nextStartedActivity.component!!.className)
    }

    @Test
    fun settingsSearchFindsTheThemeByItsPresetsAndKeyColors() {
        val settings = Robolectric.buildActivity(SettingsActivity::class.java).setup().get()
        val fragment = settings.supportFragmentManager.findFragmentById(R.id.settings_container) as PreferenceFragmentCompat
        val index = SettingsSearch.index(fragment.preferenceScreen)
        for (query in listOf("strawberry", "anaglyph", "dark", "primary", "key colors", "appearance", "background image")) {
            assertEquals(query, listOf("pref_theme"), SettingsSearch.find(index, query).map { it.key }.filter { it == "pref_theme" })
        }
        assertEquals(RuntimeEnvironment.getApplication().getString(R.string.pref_theme), SettingsSearch.find(index, "strawberry").first().title.toString())
    }

    @Test
    fun anExportThatFailsSaysWhy() {
        val activity = open().get()
        activity.findViewById<View>(R.id.theme_export).performClick()
        val asked = shadowOf(activity).nextStartedActivityForResult
        val uri = Uri.parse("content://test.files/Infinity.json")
        shadowOf(activity.contentResolver).registerOutputStream(uri, object : OutputStream() {
            override fun write(b: Int) = throw IOException("write failed: ENOSPC (No space left on device)")
        })
        ShadowToast.reset()
        activity.activityResultRegistry.dispatchResult(asked.requestCode, Activity.RESULT_OK, Intent().setData(uri))
        idleUntil("the outcome told") { ShadowToast.getTextOfLatestToast() != null }
        assertEquals("Couldn't export the theme: Not enough free space", ShadowToast.getTextOfLatestToast())
    }

    /** As a backup's restore and export do. */
    @Test
    fun anExportOrImportThatFailsOnceTheScreenIsMadeAnewSaysSo() {
        for ((button, told) in listOf(R.id.theme_export to "Couldn't export the theme: Not enough free space", R.id.theme_import to context.getString(R.string.theme_import_failed))) {
            val controller = open()
            val activity = controller.get()
            activity.findViewById<View>(button).performClick()
            val asked = shadowOf(activity).nextStartedActivityForResult
            val uri = Uri.parse("content://test.files/Held $button.json")
            val reached = CountDownLatch(1)
            val go = CountDownLatch(1)
            fun hold() {
                reached.countDown()
                go.await()
            }
            shadowOf(activity.contentResolver).registerOutputStream(uri, object : OutputStream() {
                override fun write(b: Int) {
                    hold()
                    throw IOException("write failed: ENOSPC (No space left on device)")
                }
            })
            shadowOf(activity.contentResolver).registerInputStream(uri, object : InputStream() {
                override fun read(): Int {
                    hold()
                    throw IOException("read failed")
                }
            })
            ShadowToast.reset()
            activity.activityResultRegistry.dispatchResult(asked.requestCode, Activity.RESULT_OK, Intent().setData(uri))
            idleUntil("the file reached") { reached.count == 0L }
            controller.recreate()
            go.countDown()
            idleUntil("the failure told") { ShadowToast.getTextOfLatestToast() != null }
            assertEquals(told, ShadowToast.getTextOfLatestToast())
        }
    }

    @Test
    fun turningTheDeviceKeepsTheNameTyped() {
        val controller = open()
        fun input() = latestDialog().findViewById<TextInputEditText>(R.id.theme_name_input)!!
        fun typeAndTurn(button: Int, name: String) {
            controller.get().findViewById<View>(button).performClick()
            val before = latestDialog()
            input().setText(name)
            controller.recreate()
            idle()
            assertFalse(before.isShowing)
            assertNotSame(before, latestDialog())
            assertEquals(name, input().text.toString())
            latestDialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            idle()
            assertFalse(latestDialog().isShowing)
        }
        typeAndTurn(R.id.theme_save_as, "Mine")
        val mine = ThemeStore(context).current()
        assertEquals("Mine", mine.name)
        typeAndTurn(R.id.theme_rename, "Yours")
        assertEquals(listOf(mine.id to "Yours"), ThemeStore(context).customs().map { it.id to it.name })
        // Answered, it is not asked again.
        val last = latestDialog()
        controller.recreate()
        idle()
        assertSame(last, latestDialog())
    }
}
