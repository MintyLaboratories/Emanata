package minty.emanata.ui

import org.junit.Assert.assertEquals
import org.junit.Test

/** Settings search matches titles and summaries whatever the case and accents, titles first. */
class SettingsSearchFindTest {

    private fun entry(key: String, title: String, summary: String = "", options: String = "") =
        SettingEntry(key, title, summary, "Section A", advanced = false, options = options)

    private val entries = listOf(
        entry("a", "Pause background scans", "Folder facts wait"),
        entry("b", "Écran de veille"),
        entry("c", "Momentum scrolling", "Zoomed pages keep gliding after a FLICK"),
        entry("d", "Flick speed"),
        entry("e", "Page gap"),
        entry("f", "Wide pages", "Do nothing", listOf("Do nothing", "Change orientation", "Rotate image").joinToString("\n")),
        entry("g", "Rotate lock"),
    )

    private fun keys(query: String) = SettingsSearch.find(entries, query).map { it.key }

    @Test
    fun foldsCaseAccentsAndCompatibilityForms() {
        assertEquals("ecran", SettingsSearch.fold("ÉCRAN"))
        assertEquals("naive", SettingsSearch.fold("naïve"))
        assertEquals("fi", SettingsSearch.fold("ﬁ"))
        assertEquals("verschieben", SettingsSearch.fold("Ver\u00ADschieben"))
        assertEquals("wyl. zrodlo", SettingsSearch.fold("Wył. źródło"))
        assertEquals("grosse aendern", SettingsSearch.fold("GRÖßE aendern"))
        assertEquals("coup doeil", SettingsSearch.fold("Coup d’œil"))
        assertEquals("память гудзик інша", SettingsSearch.fold("Пам'ять ґудзик їнша"))
    }

    @Test
    fun matchesWithoutCaseOrAccents() {
        assertEquals(listOf("b"), keys("ecran"))
        assertEquals(listOf("b"), keys("ÉCRAN"))
        assertEquals(listOf("a"), keys("PAUSE"))
    }

    @Test
    fun anUmlautIsFoundPlainOrSpelledOut() {
        val german = listOf(entry("size", "Größe der Vorschaubilder"), entry("flow", "Neue Seiten", "Übergänge"))
        for (typed in listOf("Größe", "GRÖSSE", "grosse", "groesse", "größe")) {
            assertEquals(typed, listOf("size"), SettingsSearch.find(german, typed).map { it.key })
        }
        for (typed in listOf("übergänge", "ubergange", "uebergaenge", "neue ueber")) {
            assertEquals(typed, listOf("flow"), SettingsSearch.find(german, typed).map { it.key })
        }
    }

    @Test
    fun matchesSummariesAndListsTitleMatchesFirst() {
        assertEquals(listOf("d", "c"), keys("flick"))
        assertEquals(listOf("a"), keys("folder"))
    }

    @Test
    fun matchesAListsOptionsAfterTitles() {
        assertEquals(listOf("g", "f"), keys("rotate"))
        assertEquals(listOf("f"), keys("wide orientation"))
    }

    @Test
    fun everyWordMustMatchSomewhere() {
        assertEquals(listOf("c"), keys("momentum gliding"))
        assertEquals(emptyList<String>(), keys("momentum folder"))
        assertEquals(listOf("e"), keys("  gap   page "))
    }

    @Test
    fun aBlankQueryFindsNothing() {
        assertEquals(emptyList<String>(), keys(""))
        assertEquals(emptyList<String>(), keys("   "))
    }
}
