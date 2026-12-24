package minty.emanata.ui

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.text.TextRunShaper
import android.os.Environment
import android.os.Looper
import android.util.TypedValue
import android.view.ContextThemeWrapper
import android.view.Display
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.TextView
import androidx.annotation.FontRes
import androidx.annotation.StyleRes
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.res.ResourcesCompat
import androidx.core.view.descendants
import androidx.preference.ListPreference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.snackbar.Snackbar
import minty.emanata.R
import minty.emanata.data.Prefs
import minty.emanata.data.ToolbarButton
import minty.emanata.reader.Fixtures
import minty.emanata.reader.TestImages
import minty.emanata.testing.Texts
import minty.emanata.testing.idleUntil
import minty.emanata.theme.UiFont
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowDisplayManager
import java.io.File
import java.text.Normalizer
import kotlin.math.abs

/** The app's font: narrow on phones until one is picked, in every text the app shows, and applied without a restart. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class UiFontTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val prefs get() = Prefs(context)

    @get:Rule
    val tmp = TemporaryFolder()

    @Before
    fun setUp() {
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        for (name in listOf("ui", "library")) context.getSharedPreferences(name, 0).edit().clear().commit()
    }

    @After
    fun tearDown() = AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun display(qualifiers: String) = ShadowDisplayManager.changeDisplay(Display.DEFAULT_DISPLAY, qualifiers)

    private fun about(font: UiFont): ThemedActivity {
        prefs.uiFont = font
        return Robolectric.buildActivity(AboutActivity::class.java).setup().get()
    }

    // ------------------------------------------------------------------ telling fonts apart

    private fun width(typeface: Typeface?, text: String = SAMPLE): Float =
        Paint().apply { this.typeface = typeface; textSize = 200f; isLinearText = true }.measureText(text)

    private fun font(@FontRes id: Int, style: Int = Typeface.NORMAL): Typeface = Typeface.create(ResourcesCompat.getFont(context, id), style)

    /** How wide [SAMPLE] runs in the narrow font at each weight the app uses. */
    private val narrowWidths by lazy {
        listOf(R.font.narrow, R.font.narrow_medium).flatMap { id -> listOf(Typeface.NORMAL, Typeface.BOLD).map { width(font(id, it)) } }
    }

    private fun narrow(typeface: Typeface?) = width(typeface).let { w -> narrowWidths.any { abs(it - w) < 0.5f } }

    private fun monospaced(typeface: Typeface?) = abs(width(typeface, "iiii") - width(typeface, "MMMM")) < 0.5f

    private fun View.texts(): List<TextView> = listOfNotNull(this as? TextView) + ((this as? ViewGroup)?.descendants?.filterIsInstance<TextView>()?.toList().orEmpty())

    private fun TextView.name() = (if (id != View.NO_ID) runCatching { resources.getResourceEntryName(id) }.getOrNull() else null) ?: "$javaClass \"$text\""

    /** The texts under [root] in another font than the narrow one, monospaced ones aside. */
    private fun strays(root: View): List<String> = root.texts().filterNot { narrow(it.typeface) || monospaced(it.typeface) }.map { it.name() }

    @Test
    fun theNarrowFontIsNarrowAtEveryWeight() {
        val regular = width(font(R.font.narrow))
        val medium = width(font(R.font.narrow_medium))
        val bold = width(font(R.font.narrow, Typeface.BOLD))
        assertEquals("three weights", 3, setOf(regular, medium, bold).size)
        assertEquals(bold, width(font(R.font.narrow_medium, Typeface.BOLD)), 0.5f)
        assertEquals(UiFont.NARROW.width, regular / width(Typeface.DEFAULT), 0.02f)
        assertFalse(narrow(Typeface.DEFAULT) || narrow(Typeface.DEFAULT_BOLD) || narrow(Typeface.MONOSPACE))
    }

    @Test
    @Config(sdk = [27, 34])
    fun plainTextViewsShowEveryWeight() {
        val activity = about(UiFont.NARROW)
        fun shown(@StyleRes appearance: Int, bold: Boolean = false) =
            width(TextView(activity).apply { setTextAppearance(appearance); if (bold) setTypeface(typeface, Typeface.BOLD) }.typeface)
        val body = R.style.TextAppearance_Material3_BodyMedium
        val label = R.style.TextAppearance_Material3_LabelLarge
        val weights = listOf(R.font.roboto_condensed_regular, R.font.roboto_condensed_medium, R.font.roboto_condensed_bold).map { width(font(it)) }
        assertEquals("three weights", 3, weights.toSet().size)
        assertEquals(weights + weights[2], listOf(shown(body), shown(label), shown(body, bold = true), shown(label, bold = true)))
    }

    /** Every accented Latin letter, pinyin's and Vietnamese ones among them, and Cyrillic: none shows in the wider system font. */
    @Test
    fun accentedLatinAndCyrillicLettersAreNarrowToo() {
        val letters = (('\u00C0'..'\u024F') + ('\u0400'..'\u045F') + ('\u1E00'..'\u1EFF')).map { it.toString() } - listOf("×", "÷")
        for ((id, family) in listOf(R.font.narrow to "sans-serif", R.font.narrow_medium to "sans-serif-medium")) {
            val system = Typeface.create(family, Typeface.NORMAL)
            // Thin letters such as í lose the least, about 5 %.
            assertEquals(family, emptyList<String>(), letters.filter { width(font(id), it) > 0.98f * width(system, it) })
        }
        val greek = "Ελληνικά"
        assertTrue(width(font(R.font.narrow), greek) < 0.95f * width(Typeface.DEFAULT, greek))
    }

    /** Names spelled with a letter and its accent apart, as some systems store them, look like the others. */
    @Test
    fun accentsApartFromTheirLetterAreNarrowToo() {
        for (name in listOf("Müller", "Čapek", "Ōkami", "Façade", "Ångström", "Żółw", "Lǎo Lǐ", "Ngược đường", "ṣaḥīḥ", "Йод ёж")) {
            val apart = Normalizer.normalize(name, Normalizer.Form.NFD)
            assertNotEquals(name, apart)
            for (id in listOf(R.font.narrow, R.font.narrow_medium)) for (style in listOf(Typeface.NORMAL, Typeface.BOLD)) {
                assertEquals(name, width(font(id, style), name), width(font(id, style), apart), 0.5f)
            }
        }
    }

    /** The languages shipped, letter by letter, in each weight: the narrow font's own, but Hangul, kana and Han the system's, and nowhere a box. */
    @Test
    fun everyLetterOfTheShippedLanguagesShows() {
        val symbols = "→⋮".map { it.toString() }
        val wrong = ArrayList<String>()
        for (folder in File("src/main/res").listFiles { f -> f.name.startsWith("values-") && File(f, "strings.xml").exists() }!!) {
            val letters = Texts.of(folder).all.values.flatMap { it.forms.values }.joinToString("").codePoints().toArray().distinct().map { String(Character.toChars(it)) }.filter { it.isNotBlank() }
            assertTrue("${folder.name}: ${letters.size}", letters.size > 50)
            for ((weight, face) in listOf("regular" to font(R.font.narrow), "medium" to font(R.font.narrow_medium), "bold" to font(R.font.narrow, Typeface.BOLD))) {
                val paint = Paint().apply { typeface = face; textSize = 20f }
                for (letter in letters) {
                    val shaped = TextRunShaper.shapeTextRun(letter, 0, letter.length, 0, letter.length, 0f, 0f, false, paint)
                    val glyphs = 0 until shaped.glyphCount()
                    if (glyphs.isEmpty() || glyphs.any { shaped.getGlyphId(it) == 0 }) wrong += "${folder.name}: $letter has no glyph in $weight"
                    val eastAsian = Character.UnicodeScript.of(letter.codePointAt(0)) in EAST_ASIAN || letter[0] in '\u3000'..'\u30FF' || letter[0] in '\uFF00'..'\uFFEF'
                    // The system's fonts are files; the app's own is read from its resources.
                    if (!eastAsian && letter !in symbols && glyphs.any { shaped.getFont(it).file != null }) wrong += "${folder.name}: $letter is not narrow in $weight"
                }
            }
        }
        assertEquals(wrong.joinToString("\n"), 0, wrong.size)
    }

    // ------------------------------------------------------------------ which font

    @Test
    fun phonesStartNarrowAndTabletsWithTheSystemFont() {
        for (phone in listOf("w411dp-h914dp-xxhdpi", "w914dp-h411dp-xxhdpi", "w599dp-h900dp-xhdpi")) {
            display(phone)
            assertEquals(phone, UiFont.NARROW, UiFont.of(context))
        }
        for (tablet in listOf("w600dp-h960dp-xhdpi", "w1480dp-h924dp-hdpi")) {
            display(tablet)
            assertEquals(tablet, UiFont.SYSTEM, UiFont.of(context))
        }
        assertNull("the default is not stored", prefs.uiFont)
    }

    @Test
    fun aNarrowWindowOnATabletKeepsTheTabletsFont() {
        // Sets the display too, so the tablet's comes after the window's configuration.
        RuntimeEnvironment.setQualifiers("w400dp-h800dp-mdpi")
        display("w1280dp-h800dp-mdpi")
        assertTrue(Compact.of(context.resources))
        assertEquals(UiFont.SYSTEM, UiFont.of(context))
        assertEquals(UiFont.SYSTEM, Robolectric.buildActivity(AboutActivity::class.java).setup().get().uiFont)
    }

    @Test
    fun aPickHoldsOnAnyScreenAndAnUnknownOneIsNone() {
        display("w1280dp-h800dp-mdpi")
        prefs.uiFont = UiFont.NARROW
        assertEquals(UiFont.NARROW, UiFont.of(context))
        display("w411dp-h914dp-xxhdpi")
        prefs.uiFont = UiFont.SYSTEM
        assertEquals(UiFont.SYSTEM, UiFont.of(context))
        PreferenceManager.getDefaultSharedPreferences(context).edit().putString(Prefs.KEY_UI_FONT, "wide").commit()
        assertEquals(UiFont.NARROW, UiFont.of(context))
    }

    // ------------------------------------------------------------------ the setting

    private fun ActivityController<SettingsActivity>.row(): ListPreference =
        (get().supportFragmentManager.findFragmentById(R.id.settings_container) as PreferenceFragmentCompat).findPreference(Prefs.KEY_UI_FONT)!!

    /** Opens the Font row's list and picks [font] in it. */
    private fun ActivityController<SettingsActivity>.pick(font: UiFont) {
        row().performClick()
        idle()
        val list = (ShadowDialog.getLatestDialog() as AlertDialog).listView
        assertEquals("the shown choice is marked", row().findIndexOfValue(UiFont.of(context).key), list.checkedItemPosition)
        val at = row().findIndexOfValue(font.key)
        list.performItemClick(list.getChildAt(at), at, list.adapter.getItemId(at))
        idle()
    }

    @Test
    fun aPickInSettingsAppliesAtOnceAndToTheScreensBehind() {
        display("w411dp-h914dp-xxhdpi")
        val behind = Robolectric.buildActivity(AboutActivity::class.java).setup()
        val old = behind.get()
        behind.pause().stop()
        val settings = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        idle()
        assertEquals("narrow", settings.row().value)
        assertEquals("Narrow", settings.row().summary.toString())
        assertNull("opening Settings picks nothing", prefs.uiFont)
        val before = settings.get()
        settings.pick(UiFont.SYSTEM)
        assertEquals(UiFont.SYSTEM, prefs.uiFont)
        assertNotSame(before, settings.get())
        assertEquals(UiFont.SYSTEM, settings.get().uiFont)
        assertEquals("System", settings.row().summary.toString())
        assertTrue(settings.get().window.decorView.texts().none { narrow(it.typeface) })
        settings.pause()
        behind.start().resume()
        idle()
        assertNotSame(old, behind.get())
        assertEquals(UiFont.SYSTEM, behind.get().uiFont)
    }

    @Test
    fun pickingTheDefaultKeepsItOnAnyScreen() {
        display("w411dp-h914dp-xxhdpi")
        val settings = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        idle()
        val before = settings.get()
        settings.pick(UiFont.NARROW)
        assertSame("nothing to change", before, settings.get())
        display("w1280dp-h800dp-mdpi")
        assertEquals(UiFont.NARROW, UiFont.of(context))
    }

    // ------------------------------------------------------------------ every text

    @Test
    fun everyLayoutsTextIsNarrow() {
        val activity = about(UiFont.NARROW)
        val strays = ArrayList<String>()
        val mono = ArrayList<String>()
        var texts = 0
        for (field in R.layout::class.java.fields) {
            val root = FrameLayout(activity)
            try {
                // A dialog's title takes its style from the dialog's theme.
                val on = if (field.name == "abc_alert_dialog_title_material") ContextThemeWrapper(activity, R.style.ThemeOverlay_Emanata_Dialog_Alert) else activity
                activity.layoutInflater.cloneInContext(on).inflate(field.getInt(null), root, true)
            } catch (e: Exception) {
                strays += "${field.name} not inflated: $e"
                continue
            }
            texts += root.texts().size
            strays += strays(root).map { "${field.name}/$it" }
            repeat(root.texts().count { monospaced(it.typeface) }) { mono += field.name }
        }
        assertEquals(emptyList<String>(), strays)
        assertTrue("$texts", texts > 200)
        assertEquals("license texts and color codes only", listOf("color_picker_dialog", "dialog_notice", "item_theme_key", "item_theme_key"), mono.sorted())
    }

    @Test
    fun withTheSystemFontNoLayoutsTextIsNarrow() {
        val activity = about(UiFont.SYSTEM)
        for (field in R.layout::class.java.fields) {
            val root = FrameLayout(activity).also { activity.layoutInflater.inflate(field.getInt(null), it, true) }
            assertEquals(field.name, emptyList<String>(), root.texts().filter { narrow(it.typeface) }.map { it.name() })
        }
    }

    @Test
    fun menusListsAndSettingsOfTheLibrariesAreNarrow() {
        val activity = about(UiFont.NARROW)
        val layouts = listOf(
            androidx.appcompat.R.layout.abc_popup_menu_item_layout,
            androidx.appcompat.R.layout.abc_popup_menu_header_item_layout,
            androidx.appcompat.R.layout.abc_cascading_menu_item_layout,
            androidx.appcompat.R.layout.abc_list_menu_item_layout,
            androidx.appcompat.R.layout.abc_action_menu_item_layout,
            androidx.appcompat.R.layout.select_dialog_item_material,
            androidx.appcompat.R.layout.select_dialog_singlechoice_material,
            androidx.appcompat.R.layout.select_dialog_multichoice_material,
            android.R.layout.simple_spinner_dropdown_item,
            android.R.layout.simple_list_item_1,
            android.R.layout.simple_list_item_checked,
            androidx.preference.R.layout.preference_material,
            androidx.preference.R.layout.preference_category_material,
            androidx.preference.R.layout.preference_widget_seekbar_material,
            androidx.preference.R.layout.preference_dialog_edittext,
            androidx.preference.R.layout.expand_button,
        )
        // As the settings list inflates its rows, over the screen's own theme.
        val inflater = activity.layoutInflater.cloneInContext(ContextThemeWrapper(activity, androidx.preference.R.style.PreferenceThemeOverlay))
        val strays = layouts.flatMap { layout ->
            val root = FrameLayout(activity).also { inflater.inflate(layout, it, true) }
            assertTrue(activity.resources.getResourceEntryName(layout), root.texts().isNotEmpty())
            strays(root).map { "${activity.resources.getResourceEntryName(layout)}/$it" }
        }
        assertEquals(emptyList<String>(), strays)
    }

    @Test
    fun dialogsAndSnackbarsAreNarrow() {
        val activity = about(UiFont.NARROW)
        val dialogs = listOf(
            AlertDialog.Builder(activity).setTitle("Title").setMessage("Message").setPositiveButton("Yes", null).setNegativeButton("No", null).setNeutralButton("Later", null),
            AlertDialog.Builder(activity).setTitle("Title").setItems(arrayOf("One", "Two"), null),
            AlertDialog.Builder(activity).setTitle("Title").setSingleChoiceItems(arrayOf("One", "Two"), 0, null),
            AlertDialog.Builder(activity).setTitle("Title").setMultiChoiceItems(arrayOf("One", "Two"), null, null),
            AlertDialog.Builder(activity).setView(EditText(activity).apply { hint = "Name" }),
            AlertDialog.Builder(activity).setView(TextView(activity).apply { text = "Bold"; setTypeface(typeface, Typeface.BOLD) }),
        ).map { it.create() } + SortDialog.create(activity, prefs, Prefs.TAB_BROWSE)
        for ((i, dialog) in dialogs.withIndex()) {
            dialog.show()
            idle()
            val root = dialog.window!!.decorView
            assertTrue("dialog $i", root.texts().isNotEmpty())
            assertEquals("dialog $i", emptyList<String>(), strays(root))
            dialog.dismiss()
        }
        val bar = Snackbar.make(activity.findViewById(android.R.id.content), "Saved", Snackbar.LENGTH_LONG).setAction("Show") {}
        assertTrue(bar.view.texts().size >= 2)
        assertEquals(emptyList<String>(), strays(bar.view))
    }

    @Test
    fun wholeScreensAreNarrow() {
        shadowOf(context).grantPermissions(Manifest.permission.READ_EXTERNAL_STORAGE)
        display("w411dp-h914dp-xhdpi")
        RuntimeEnvironment.setQualifiers("w411dp-h914dp-xhdpi")
        for (screen in listOf(SettingsActivity::class.java, AboutActivity::class.java, ThemeActivity::class.java, ModelsActivity::class.java)) {
            val controller = Robolectric.buildActivity(screen).setup()
            idle()
            val root = controller.get().window.decorView
            assertTrue(screen.simpleName, root.texts().size > 3)
            assertEquals(screen.simpleName, emptyList<String>(), strays(root))
            controller.pause().stop().destroy()
        }
    }

    private fun library(font: UiFont): ActivityController<ListActivity> {
        prefs.uiFont = font
        return Robolectric.buildActivity(ListActivity::class.java).setup().also { c ->
            idleUntil("the library screen quiet") {
                c.get().run { listJob?.isCompleted == true && listOf(classifyJob, factsJob, presenceJob, moreLook).none { it?.isCompleted == false } }
            }
            idle()
        }
    }

    @Test
    @Config(sdk = [29])
    fun theLibraryIsNarrowAndItsTitleMeasuredSo() {
        shadowOf(context).grantPermissions(Manifest.permission.READ_EXTERNAL_STORAGE)
        display("w360dp-h780dp-xhdpi")
        RuntimeEnvironment.setQualifiers("w360dp-h780dp-xhdpi")
        // Too long for one line at full size in the system font only.
        val dir = File(Environment.getExternalStorageDirectory(), "Harbor Lighthouse").apply { mkdirs() }
        for (n in 1..6) File(dir, "Harbor $n.cbz").createNewFile()
        prefs.lastPath = dir.absolutePath
        val sizes = UiFont.entries.associateWith { font ->
            val controller = library(font)
            val root = controller.get().window.decorView
            assertTrue(root.texts().size > 5)
            if (font == UiFont.NARROW) assertEquals(emptyList<String>(), strays(root))
            else assertTrue(root.texts().none { narrow(it.typeface) })
            val toolbar = controller.get().findViewById<MaterialToolbar>(R.id.toolbar)
            val title = toolbar.texts().first { it.text.toString() == toolbar.title.toString() }
            controller.pause().stop().destroy()
            awaitLeftoverWork()
            title.lineCount to title.textSize
        }
        val (system, narrow) = sizes.getValue(UiFont.SYSTEM) to sizes.getValue(UiFont.NARROW)
        assertTrue("$sizes", narrow.first < system.first || narrow.first == system.first && narrow.second > system.second)
    }

    @Test
    fun aTitleTakesTheRoomItsFontNeeds() {
        // Four buttons and ⋮: Sort and Filter part once a title of about 18 letters fits beside them.
        val all = ToolbarButton.entries.toList()
        assertTrue(ToolbarRoom.sharesSortAndFilter(all, 435, UiFont.SYSTEM.width))
        assertTrue(ToolbarRoom.sharesSortAndFilter(all, 416, UiFont.NARROW.width))
        assertFalse(ToolbarRoom.sharesSortAndFilter(all, 417, UiFont.NARROW.width))
    }

    @Test
    fun namesInTheListsAreMeasuredNarrow() {
        // Dense enough that glyph widths rounded to pixels do not matter.
        RuntimeEnvironment.setQualifiers("w411dp-h914dp-xxxhdpi")
        val details = UiFont.entries.map { TitleView(about(it)).measureDetail("1234 pages") }
        assertEquals(UiFont.NARROW.width, details[1] / details[0], 0.03f)
        val labels = UiFont.entries.map { font ->
            AiSizeSlider(about(font)).run { layout(0, 0, 1400, 400); labelSpan(100).let { it.endInclusive - it.start } }
        }
        assertEquals(UiFont.NARROW.width, labels[1] / labels[0], 0.03f)
    }

    private fun drawn(what: Drawable): Bitmap = Bitmap.createBitmap(500, 700, Bitmap.Config.ARGB_8888).also {
        what.setBounds(0, 0, 500, 700)
        what.draw(Canvas(it))
    }

    @Test
    fun textDrawnByCodeIsNarrow() {
        val (system, narrow) = UiFont.entries.map(::about)
        assertEquals(Typeface.DEFAULT, UiFont.typeface(system))
        assertEquals(Typeface.DEFAULT, UiFont.typeface(context))
        assertTrue(narrow(UiFont.typeface(narrow)) && narrow(UiFont.typeface(narrow, bold = true)))
        assertTrue(UiFont.typeface(narrow, bold = true).isBold)
        val made = listOf<(Context) -> Drawable>({ LetterIcon(it, "Harbor") }, { ErrorPageDrawable(it, "", "", "Reason") }, { ErrorPageDrawable(it, "", "Name", "") }, { ErrorPageDrawable(it, "Title", "", "") })
        for ((i, make) in made.withIndex()) {
            assertTrue("$i drawn alike twice", drawn(make(narrow)).sameAs(drawn(make(narrow))))
            assertFalse("$i", drawn(make(narrow)).sameAs(drawn(make(system))))
        }
        val grids = listOf(system, narrow).map { a ->
            Bitmap.createBitmap(900, 1200, Bitmap.Config.ARGB_8888).also { GridPicker(a).run { layout(0, 0, 900, 1200); draw(Canvas(it)) } }
        }
        assertFalse(grids[0].sameAs(grids[1]))
    }

    // ------------------------------------------------------------------ the reader

    private fun ThemedActivity.themeFont(): Int = TypedValue().also { assertTrue(theme.resolveAttribute(R.attr.uiFont, it, true)) }.resourceId

    @Test
    fun theReadersOwnTextIsNarrowThroughADayNightChangeAndKeepsItsFontWhileOpen() {
        prefs.uiFont = UiFont.NARROW
        val book = Fixtures.zip(File(tmp.newFolder(), "Sample v01.cbz"), *(0 until 3).map { Fixtures.entry("p$it.png", TestImages.png(40, 60)) }.toTypedArray())
        val reader = Robolectric.buildActivity(ViewerActivity::class.java, Intent(context, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_PATH, book.absolutePath))
            .setup().windowFocusChanged(true)
        idleUntil("the book open") { reader.get().findViewById<View>(R.id.viewer_progress).visibility != View.VISIBLE && reader.get().openSettled() }
        val shown = reader.get()
        assertEquals(emptyList<String>(), strays(shown.window.decorView))
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_YES)
        idle()
        assertSame(shown, reader.get())
        assertEquals(Configuration.UI_MODE_NIGHT_YES, shown.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK)
        assertEquals(R.font.narrow, shown.themeFont())
        // Another font picked meanwhile: the open book stays as it is.
        reader.pause()
        prefs.uiFont = UiFont.SYSTEM
        reader.resume()
        idle()
        assertSame(shown, reader.get())
        assertEquals(R.font.narrow, shown.themeFont())
    }

    // ------------------------------------------------------------------ new code

    @Test
    fun noStyleLayoutOrCodeNamesASystemFont() {
        val allowed = setOf("monospace", "?attr/uiFont", "?attr/uiFontMedium")
        val family = Regex("""(?:fontFamily">|fontFamily=")([^<"]+)""")
        val named = File("src/main/res").walk().filter { it.extension == "xml" }
            .flatMap { f -> family.findAll(f.readText()).map { f.name to it.groupValues[1] } }.filter { it.second !in allowed }.toList()
        assertEquals(emptyList<Pair<String, String>>(), named)
        val system = Regex("""Typeface\.(DEFAULT|SANS_SERIF|SERIF|create|defaultFromStyle)|setTypeface\(null""")
        val code = File("src/main/java").walk().filter { it.extension == "kt" && it.name != "UiFont.kt" && system.containsMatchIn(it.readText()) }.map { it.name }.toList()
        assertEquals(emptyList<String>(), code)
    }

    private companion object {
        val EAST_ASIAN = setOf(Character.UnicodeScript.HANGUL, Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA, Character.UnicodeScript.HAN)

        const val SAMPLE = "Hamburgefonstiv 0123"
    }
}
