package minty.emanata.ui

import android.app.Application
import android.content.Context
import android.util.TypedValue
import android.view.ContextThemeWrapper
import androidx.test.core.app.ApplicationProvider
import minty.emanata.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

private const val ANDROID = "http://schemas.android.com/apk/res/android"

/** Every color goes through a theme role: no literal colors in drawables, layouts, menus, styles or UI code. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ThemeRolesTest {

    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val res = File("src/main/res")

    /** Files whose colors are artwork, not chrome. */
    private val artwork = setOf("ic_launcher_background.xml", "ic_launcher_foreground.xml", "ic_launcher_monochrome.xml", "ic_tip_jar.xml")

    /** UI code drawing with literal colors on purpose, and why. */
    private val codeAllowed = mapOf(
        "Halftone.kt" to "a printed page's process inks",
        "TitleView.kt" to "alpha masks for the edge fades",
        "OperationStack.kt" to "darkens a role's color",
        "LetterIcon.kt" to "a fixed palette of dark colors under white letters (at least 4.5:1)"
    )

    /** Code naming color resources on purpose, and why. */
    private val colorResourcesAllowed = mapOf(
        "ThemeResources.kt" to "maps each theme role to the color resource a preset sets",
        "ThemePresets.kt" to "reads the wallpaper's colors (android.R.color.system_*) for the System preset"
    )

    private fun parse(file: File): Element {
        val text = file.readText().removePrefix("\uFEFF")
        return DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder()
            .parse(text.byteInputStream()).documentElement
    }

    private fun isLiteral(value: String): Boolean {
        val v = value.trim()
        // A file in res/color is scanned itself, so a reference to one is as good as what it holds.
        val scanned = v.startsWith("@color/") && File(res, "color/${v.removePrefix("@color/")}.xml").exists()
        return v.startsWith("#") || (v.startsWith("@color/") && !scanned) || (v.startsWith("@android:color/") && v != "@android:color/transparent")
    }

    private fun isWhite(value: String) = value.trim().uppercase() in setOf("#FFFFFFFF", "#FFFFFF", "#FFF", "@ANDROID:COLOR/WHITE")

    /** Literal colors in [file]; a white path in a vector tinted by a role is its tint mask. */
    private fun literals(file: File): List<String> {
        val root = parse(file)
        val mask = root.tagName == "vector" && root.getAttributeNS(ANDROID, "tint").startsWith("?attr/")
        val found = mutableListOf<String>()
        fun walk(e: Element) {
            val attrs = e.attributes
            for (i in 0 until attrs.length) {
                val a = attrs.item(i)
                val name = a.localName ?: a.nodeName
                if (mask && name in setOf("fillColor", "strokeColor") && isWhite(a.nodeValue)) continue
                if (isLiteral(a.nodeValue)) found += "${file.parentFile.name}/${file.name}: $name=${a.nodeValue}"
            }
            // Style items hold their value as text.
            if (e.tagName == "item" && isLiteral(e.textContent)) found += "${file.parentFile.name}/${file.name}: ${e.getAttribute("name")}=${e.textContent.trim()}"
            val children = e.childNodes
            for (i in 0 until children.length) (children.item(i) as? Element)?.let(::walk)
        }
        walk(root)
        return found
    }

    private fun resourceFiles(): List<File> {
        val dirs = res.listFiles()!!.filter { d ->
            listOf("drawable", "layout", "menu", "color", "xml", "mipmap").any { d.name == it || d.name.startsWith("$it-") }
        }
        val xml = dirs.flatMap { d -> d.listFiles()!!.filter { it.extension == "xml" && it.name !in artwork } }
        val styles = res.listFiles()!!.filter { it.name == "values" || it.name.startsWith("values-") }
            .map { File(it, "styles.xml") }.filter { it.exists() }
        return xml + styles
    }

    @Test
    fun resourcesUseThemeRolesOnly() {
        val files = resourceFiles()
        assertTrue("layouts and drawables are scanned", files.any { it.parentFile.name == "layout" } && files.any { it.parentFile.name == "drawable" })
        val found = files.flatMap(::literals)
        assertEquals("Hardcoded colors; use a theme role (?attr/...) or allowlist artwork in ThemeRolesTest", emptyList<String>(), found)
    }

    @Test
    fun uiCodeUsesThemeRolesOnly() {
        val literal = Regex("""R\.color\.|Color\.(WHITE|BLACK|RED|GREEN|BLUE|YELLOW|GRAY|DKGRAY|LTGRAY|CYAN|MAGENTA)\b|Color\.(rgb|argb|parseColor|valueOf)\(|(?<![0-9A-Fa-fx])0x[0-9A-Fa-f]{8}(?![0-9A-Fa-fL])""")
        val found = File("src/main/java/minty/emanata/ui").walk().filter { it.extension == "kt" && it.name !in codeAllowed }
            .flatMap { f -> f.readLines().withIndex().filter { literal.containsMatchIn(it.value) }.map { "${f.name}:${it.index + 1}: ${it.value.trim()}" } }
            .toList()
        val colorResources = File("src/main/java").walk().filter { it.extension == "kt" && it.name !in colorResourcesAllowed }
            .flatMap { f -> f.readLines().withIndex().filter { "R.color." in it.value }.map { "${f.name}:${it.index + 1}" } }
            .toList()
        assertEquals("Literal colors in UI code; resolve a theme role with MaterialColors.getColor", emptyList<String>(), found + colorResources)
    }

    /** Our own color roles, as declared in attrs.xml. */
    private fun roles(): List<Int> {
        val root = parse(File(res, "values/attrs.xml"))
        val attrs = root.getElementsByTagName("attr")
        val names = (0 until attrs.length).map { attrs.item(it) as Element }.filter { it.getAttribute("format") == "color" }.map { it.getAttribute("name") }
        assertTrue(names.size > 20)
        return names.map { name -> app.resources.getIdentifier(name, "attr", app.packageName).also { assertNotEquals(name, 0, it) } }
    }

    private fun colorOf(theme: Int, attr: Int): Int = colorOf(ContextThemeWrapper(app, theme), attr)

    private fun colorOf(context: Context, attr: Int): Int {
        val value = TypedValue()
        assertTrue(app.resources.getResourceEntryName(attr), context.theme.resolveAttribute(attr, value, true))
        assertTrue(app.resources.getResourceEntryName(attr), value.type in TypedValue.TYPE_FIRST_COLOR_INT..TypedValue.TYPE_LAST_COLOR_INT)
        return value.data
    }

    @Test
    fun everyRoleResolvesInLightAndDark() {
        fun themes() = listOf(
            ContextThemeWrapper(app, R.style.Theme_Emanata),
            ContextThemeWrapper(app, R.style.Theme_Emanata_Viewer),
            ContextThemeWrapper(ContextThemeWrapper(app, R.style.Theme_Emanata_Viewer), R.style.ThemeOverlay_Emanata_Reader)
        )
        val light = roles().associateWith { attr -> themes().map { colorOf(it, attr) } }
        RuntimeEnvironment.setQualifiers("+night")
        val dark = roles().associateWith { attr -> themes().map { colorOf(it, attr) } }
        // Library roles follow the mode; the reader stays dark in both.
        assertNotEquals(light.getValue(R.attr.colorIconFolder), dark.getValue(R.attr.colorIconFolder))
        assertEquals(light.getValue(R.attr.colorReaderBackground), dark.getValue(R.attr.colorReaderBackground))
    }

    @Test
    fun readerBarsTakeTheReaderRoles() {
        val reader = ContextThemeWrapper(ContextThemeWrapper(app, R.style.Theme_Emanata), R.style.ThemeOverlay_Emanata_Reader)
        val value = TypedValue()
        reader.theme.resolveAttribute(com.google.android.material.R.attr.colorOnSurface, value, true)
        assertEquals(colorOf(R.style.Theme_Emanata, R.attr.colorOnReader), value.data)
        reader.theme.resolveAttribute(androidx.appcompat.R.attr.colorPrimary, value, true)
        assertEquals(colorOf(R.style.Theme_Emanata, R.attr.colorReaderPrimary), value.data)
    }
}
