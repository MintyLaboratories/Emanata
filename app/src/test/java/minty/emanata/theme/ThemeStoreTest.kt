package minty.emanata.theme

import android.app.Application
import androidx.appcompat.app.AppCompatDelegate
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import minty.emanata.data.Prefs
import minty.emanata.ui.ThemeText
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Stored presets, their JSON, and settings of the shape stored before presets existed. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ThemeStoreTest {

    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val sp get() = PreferenceManager.getDefaultSharedPreferences(context)

    @Before
    fun setUp() {
        sp.edit().clear().commit()
        LiveTheme.resetForTest()
    }

    @After
    fun tearDown() = LiveTheme.resetForTest()

    @Test
    fun settingsOfTodaysShapeReadAsInfinityWithTheirAppearance() {
        // The appearance and pure black as Settings stored them before presets, nothing about presets.
        sp.edit().putString("pref_theme", "dark").putBoolean("pref_pure_black", true).putBoolean("pref_keep_simple", false).putString("pref_locale", "system").commit()
        val store = ThemeStore(context)
        assertEquals(ThemePresets.INFINITY, store.current().id)
        assertNull(store.colors())
        assertTrue(store.customs().isEmpty())
        val prefs = Prefs(context)
        assertEquals(AppCompatDelegate.MODE_NIGHT_YES, prefs.nightMode)
        assertTrue(prefs.pureBlack)
        assertEquals("Infinity · Dark", ThemeText.summary(context))
        // Nothing is laid over the app's colors, and nothing was written.
        LiveTheme.reload(context)
        assertNull(LiveTheme.colors)
        assertEquals(setOf("pref_theme", "pref_pure_black", "pref_keep_simple", "pref_locale"), sp.all.keys)
    }

    @Test
    fun anUnknownChoiceReadsAsInfinity() {
        Prefs(context).themePreset = "custom-gone"
        assertEquals(ThemePresets.INFINITY, ThemeStore(context).current().id)
        assertNull(ThemeStore(context).colors())
    }

    @Test
    fun presetsAndTheChoiceGoInBackupsAndResetKeepsTheUsersOwn() {
        val store = ThemeStore(context)
        val copy = store.saveAs(store.find(ThemePresets.PUMPKIN)!!, "Autumn")
        val prefs = Prefs(context)
        val saved = prefs.exportAll()
        assertEquals(copy.id, saved[Prefs.KEY_THEME_PRESET])
        assertTrue(saved.containsKey(Prefs.KEY_THEME_CUSTOMS))
        sp.edit().clear().commit()
        prefs.importAll(saved)
        assertEquals(copy.copy(builtIn = false), ThemeStore(context).current())
        prefs.reset()
        assertEquals(ThemePresets.INFINITY, ThemeStore(context).current().id)
        assertEquals(listOf("Autumn"), ThemeStore(context).customs().map { it.name })
    }

    @Test
    fun saveAsRenameDeleteAndNames() {
        val store = ThemeStore(context)
        val a = store.saveAs(store.find(ThemePresets.INK)!!, "Mono")
        assertEquals(a.id, store.currentId)
        assertFalse(a.builtIn)
        assertEquals(ThemeDerivation.derive(store.find(ThemePresets.INK)!!), ThemeDerivation.derive(a))
        assertFalse(store.nameFree(" mono "))
        assertTrue(store.nameFree("Mono", except = a.id))
        store.rename(a.id, "Gray")
        assertEquals("Gray", store.current().name)
        val b = store.saveAs(store.current(), "Gray 2")
        store.select(a.id)
        store.delete(b.id)
        assertEquals(a.id, store.currentId)
        store.delete(a.id)
        assertEquals(ThemePresets.INFINITY, store.currentId)
        // Built-ins are never changed.
        store.update(store.find(ThemePresets.INK)!!.with(false, ThemeKey.PRIMARY, 0x123456))
        assertEquals(ThemePresets.handmade().single { it.id == ThemePresets.INK }, store.find(ThemePresets.INK))
    }

    @Test
    fun jsonRoundTripsEveryPresetAndItsFixedRoles() {
        val presets = ThemePresets.handmade() + ThemePresets.infinity(context)
        for (p in presets) {
            val back = ThemeJson.import(ThemeJson.export(p.copy(name = "N")), "x")!!
            assertEquals(p.id, p.copy(id = "x", name = "N", builtIn = false), back)
        }
        val stored = ThemeJson.readAll(ThemeJson.writeAll(presets.map { it.copy(builtIn = false) }))
        assertEquals(presets.map { it.id }, stored.map { it.id })
    }

    @Test
    fun aFileWithOneModeImportsAndTheOtherIsMade() {
        val ink = ThemePresets.handmade().single { it.id == ThemePresets.INK }
        val json = ThemeJson.write(ink.copy(name = "Half")).apply { remove("dark") }.toString()
        val half = ThemeJson.import(json, "h")!!
        assertNull(half.dark)
        val complete = half.complete()
        assertNotNull(complete.dark)
        assertTrue(Oklab.lch(complete.dark!![ThemeKey.NEUTRAL]).l < 0.2)
        // Saved, it keeps both modes.
        val saved = ThemeStore(context).add(half)
        assertNotNull(ThemeStore(context).find(saved.id)!!.dark)
    }

    @Test
    fun filesThatAreNotThemesAreRefused() {
        val good = JSONObject(ThemeJson.export(ThemePresets.handmade().first()))
        assertNull(ThemeJson.import("not json", "x"))
        assertNull(ThemeJson.import("{}", "x"))
        assertNull(ThemeJson.import(JSONObject(good.toString()).put("format", "other").toString(), "x"))
        assertNull(ThemeJson.import(JSONObject(good.toString()).put("version", 99).toString(), "x"))
        val missingKey = JSONObject(good.toString())
        missingKey.getJSONObject("light").getJSONObject("keys").remove("primary")
        assertNull(ThemeJson.import(missingKey.toString(), "x"))
        val badColor = JSONObject(good.toString())
        badColor.getJSONObject("dark").getJSONObject("keys").put("neutral", "#12345")
        assertNull(ThemeJson.import(badColor.toString(), "x"))
        assertNull(ThemeJson.import(JSONObject(good.toString()).apply { remove("light"); remove("dark") }.toString(), "x"))
    }

    @Test
    fun hexParsesSixOrThreeDigitsWithOrWithoutHash() {
        assertEquals(0xFF4F46E5.toInt(), ThemeJson.parseHex("#4f46e5"))
        assertEquals(0xFF4F46E5.toInt(), ThemeJson.parseHex(" 4F46E5 "))
        assertEquals(0xFFAABBCC.toInt(), ThemeJson.parseHex("#abc"))
        assertNull(ThemeJson.parseHex("#4F46E"))
        assertNull(ThemeJson.parseHex("GG0000"))
        assertNull(ThemeJson.parseHex("#804F46E5"))
        assertEquals("#4F46E5", ThemeJson.hex(0x804F46E5.toInt()))
    }

    @Test
    fun colorTableHoldsOneEntryPerRoleInEachConfiguration() {
        val bytes = LiveTheme.table(context, ThemeDerivation.derive(ThemePresets.handmade().first()))
        fun u16(at: Int) = (bytes[at].toInt() and 0xFF) or (bytes[at + 1].toInt() and 0xFF shl 8)
        fun u32(at: Int) = u16(at) or (u16(at + 2) shl 16)
        assertEquals(0x0002, u16(0))
        assertEquals(bytes.size, u32(4))
        assertEquals(1, u32(8))
        // Three type chunks (light, night, night from API 8), each with every role.
        var at = 12
        var types = 0
        val roles = ThemeRole.entries.size
        while (at < bytes.size) {
            val type = u16(at)
            val size = u32(at + 4)
            if (type == 0x0200) { at += u16(at + 2); continue }
            if (type == 0x0201) {
                types++
                val count = u32(at + 12)
                val offsets = (0 until count).map { u32(at + u16(at + 2) + 4 * it) }
                assertEquals(roles, offsets.count { it != -1 })
                val night = bytes[at + 20 + 29].toInt() and 0x30
                assertEquals(if (types == 1) 0 else 0x20, night)
            }
            at += size
        }
        assertEquals(3, types)
    }

    @Test
    fun systemTakesInfinitysErrorAndItsStatusColorsFollowTheAccents() {
        val system = ThemePresets.system(context)!!
        val shipped = ThemeResources.shipped(context)
        for (dark in listOf(false, true)) {
            val keys = system.palette(dark)
            assertEquals(shipped.of(dark).getValue(ThemeRole.ERROR), keys[ThemeKey.ERROR])
            assertEquals(keys[ThemeKey.SECONDARY], keys[ThemeKey.READ])
            assertEquals(keys[ThemeKey.PRIMARY], keys[ThemeKey.PROGRESS])
        }
    }
}
