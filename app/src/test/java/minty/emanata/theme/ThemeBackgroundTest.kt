package minty.emanata.theme

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import minty.emanata.data.Prefs
import minty.emanata.util.Backup
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64

/** Themes' backgrounds: what built-ins come with, what the user changes, and how both are stored, exported and backed up. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ThemeBackgroundTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val sp get() = PreferenceManager.getDefaultSharedPreferences(context)
    private val folder get() = File(context.filesDir, BackgroundImages.DIR)
    private lateinit var store: ThemeStore

    @Before
    fun setUp() {
        sp.edit().clear().commit()
        folder.deleteRecursively()
        LiveTheme.resetForTest()
        store = ThemeStore(context)
    }

    @After
    fun tearDown() = LiveTheme.resetForTest()

    private fun keepPicture(color: Int = Color.RED): BackgroundImage.File {
        val b = Bitmap.createBitmap(30, 20, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
        val png = ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        return BackgroundImage.File(BackgroundImages(context).keep(png)!!)
    }

    @Test
    fun builtInsComeWithTheirOwnDrawing() {
        for (id in ThemePresets.ORDER - ThemePresets.SYSTEM) {
            val b = store.find(id)!!.background!!
            assertEquals(id, (b.image as BackgroundImage.Art).art.id)
            assertEquals(if (id == ThemePresets.EMANATA) 12 else 25, b.opacity)
            assertEquals(b, store.background(id))
        }
        assertNull(store.find(ThemePresets.SYSTEM)!!.background)
        // An unknown choice shows Infinity, its background too.
        Prefs(context).themePreset = "custom-gone"
        assertEquals(ThemePresets.background(ThemePresets.INFINITY), store.background())
    }

    @Test
    fun aBuiltInsBackgroundChangesWithoutACopy() {
        val next = ThemePresets.background(ThemePresets.INK)!!.copy(opacity = 60, fit = BackgroundFit.TILE, adjust = BackgroundAdjust(0.25, -0.5, 1.5, 90.0))
        store.setBackground(ThemePresets.INK, next)
        assertTrue(store.customs().isEmpty())
        assertEquals(next, ThemeStore(context).background(ThemePresets.INK))
        assertEquals(next, store.all().single { it.id == ThemePresets.INK }.background)
        assertEquals(ThemePresets.background(ThemePresets.PUMPKIN), store.background(ThemePresets.PUMPKIN))
        // A copy takes it along; its colors are as before.
        val copy = store.saveAs(store.find(ThemePresets.INK)!!, "Mine")
        assertEquals(next, store.background(copy.id))
        assertEquals(ThemeDerivation.derive(ThemePresets.handmade().single { it.id == ThemePresets.INK }), store.colors())
        // Taken away, it stays away; the drawing it comes with leaves nothing stored.
        store.setBackground(ThemePresets.INK, null)
        assertNull(store.background(ThemePresets.INK))
        assertNull(store.find(ThemePresets.INK)!!.background)
        store.setBackground(ThemePresets.INK, ThemePresets.background(ThemePresets.INK))
        assertEquals("{}", Prefs(context).themeBackgrounds)
        assertEquals(ThemePresets.background(ThemePresets.INK), store.background(ThemePresets.INK))
    }

    @Test
    fun aBackgroundAskedForGivesWayToAnotherImageNotToAnotherPlace() {
        val mine = store.saveAs(store.find(ThemePresets.PUMPKIN)!!, "Mine")
        val asked = ThemeBackground(BackgroundImage.Art(BackgroundArt.NEWSPRINT))
        for (id in listOf(ThemePresets.INK, mine.id)) {
            val placed = store.askBackground(id)
            store.placeBackground(id) { it.copy(opacity = 61, anchor = BackgroundAnchor.TOP) }
            assertEquals(61 to BackgroundAnchor.TOP, store.background(id)!!.let { it.opacity to it.anchor })
            store.setBackground(id, asked, placed)
            assertEquals(asked, store.background(id))
            val replaced = store.askBackground(id)
            store.setBackground(id, null)
            store.setBackground(id, asked, replaced)
            assertNull(store.background(id))
            // None has no place to change.
            store.placeBackground(id) { it.copy(opacity = 62) }
            assertNull(store.background(id))
        }
    }

    @Test
    fun resetReturnsBuiltInsToTheirOwnAndKeepsTheUsersThemes() {
        val mine = store.saveAs(store.find(ThemePresets.PUMPKIN)!!, "Mine")
        store.setBackground(mine.id, null)
        store.setBackground(ThemePresets.INFINITY, null)
        Prefs(context).reset()
        assertEquals(ThemePresets.background(ThemePresets.INFINITY), store.background())
        assertNull(store.background(mine.id))
        assertEquals(1, store.customs().size)
    }

    @Test
    fun aBackgroundReadsBackAsWritten() {
        val all = listOf(
            ThemeBackground(BackgroundImage.Art(BackgroundArt.NEWSPRINT)),
            ThemeBackground(BackgroundImage.File("0123456789abcdef0123456789abcdef"), 7, BackgroundFit.ORIGINAL, BackgroundAnchor.TOP_RIGHT, BackgroundAdjust(-0.3, 0.7, 4.0, -45.5)),
        )
        for (b in all) assertEquals(b, ThemeBackground.of(JSONObject(b.toJson().toString())))
        for (fit in BackgroundFit.entries) for (anchor in BackgroundAnchor.entries) {
            val b = all[0].copy(fit = fit, anchor = anchor)
            assertEquals(b, ThemeBackground.of(b.toJson()))
        }
    }

    @Test
    fun aStrangersBackgroundIsBounded() {
        fun read(json: String) = ThemeBackground.of(JSONObject(json))
        for (image in listOf("file/../../shared_prefs/shares", "file/", "file/0123", "art/none", "https://example.com/a.png", "")) {
            assertNull(image, read(JSONObject().put("image", image).toString()))
        }
        assertNull(read("{}"))
        assertNull(ThemeBackground.of(null))
        val wild = read("""{"image":"art/ink","opacity":900,"fit":"huge","anchor":7,"adjust":{"dx":1e300,"dy":"x","scale":0,"angle":36000090}}""")!!
        assertEquals(ThemeBackground(BackgroundImage.Art(BackgroundArt.INK), 100, adjust = BackgroundAdjust(1.5, 0.0, 0.1, 90.0)), wild)
        // A theme with one it does not know is a theme without one.
        val theme = JSONObject(ThemeJson.export(store.find(ThemePresets.INK)!!)).put("background", JSONObject().put("image", "art/none"))
        assertNull(ThemeJson.import(theme.toString(), "x")!!.background)
    }

    @Test
    fun aThemeFileCarriesItsPicture() {
        val image = keepPicture()
        val bytes = BackgroundImages(context).bytes(image.name)!!
        val theme = store.find(ThemePresets.INK)!!.copy(name = "Mine", background = ThemeBackground(image, 40))
        val text = ThemeJson.export(theme, bytes)
        assertEquals(theme.background, ThemeJson.import(text, "x")!!.background)
        assertArrayEquals(bytes, ThemeJson.picture(text))
        assertNull(ThemeJson.picture(ThemeJson.export(theme)))
        assertNull(ThemeJson.picture(JSONObject(text).put("image_data", "not base64!").toString()))
        assertNull(ThemeJson.picture("no theme"))
    }

    @Test
    fun picturesAreThoseOfAnyTheme() {
        val a = keepPicture(Color.RED)
        val b = keepPicture(Color.BLUE)
        assertNotEquals(a, b)
        assertEquals(emptySet<String>(), store.pictures())
        store.setBackground(ThemePresets.INK, ThemeBackground(a))
        val mine = store.saveAs(store.find(ThemePresets.PUMPKIN)!!, "Mine")
        store.setBackground(mine.id, ThemeBackground(b))
        assertEquals(setOf(a.name, b.name), store.pictures())
        store.delete(mine.id)
        assertEquals(setOf(a.name), store.pictures())
    }

    @Test
    fun aBackupBringsThePicturesBack() {
        val image = keepPicture()
        val unused = keepPicture(Color.GREEN)
        store.setBackground(ThemePresets.INFINITY, ThemeBackground(image, 33, BackgroundFit.TILE))
        val bytes = BackgroundImages(context).bytes(image.name)!!
        val backup = Backup.export(context)
        sp.edit().clear().commit()
        folder.deleteRecursively()
        assertTrue(Backup.import(context, backup))
        assertEquals(ThemeBackground(image, 33, BackgroundFit.TILE), ThemeStore(context).background())
        assertArrayEquals(bytes, BackgroundImages(context).bytes(image.name))
        assertNull(BackgroundImages(context).file(unused.name))
        // What is no picture in it, or larger than any copy, is left out; the rest restores.
        val odd = JSONObject(backup)
        val large = Bitmap.createBitmap(BackgroundImages.MAX_SIDE + 1, 4, Bitmap.Config.ARGB_8888)
        val png = ByteArrayOutputStream().also { large.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        odd.getJSONArray("backgrounds").put("####").put(7).put("aGVsbG8=").put(Base64.getEncoder().encodeToString(png))
        folder.deleteRecursively()
        assertTrue(Backup.import(context, odd.toString()))
        assertEquals(listOf(image.name + ".webp"), folder.list()!!.toList())
    }
}
