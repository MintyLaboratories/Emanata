package minty.emanata.util

import android.icu.util.ULocale
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.RelativeSizeSpan
import minty.emanata.BuildConfig
import java.util.Locale

/**
 * A language the app can be in: [name] is its own name for itself and [word] its word for "Language".
 * [mark] stands beside the name of an English, to tell them apart; [machine]: translated by machine.
 */
data class Language(val tag: String, val name: String, val word: String, val mark: String? = null, val machine: Boolean = false)

/** The languages planned, and those this build ships: English and one per `res/values-<language>` folder. */
object Languages {
    /** The Language setting's value for the device's own language. */
    const val SYSTEM = "system"

    /** In the order the setting lists them. */
    val known = listOf(
        Language("en-US", "English (Simplified)", "Language", mark = "en-US"),
        // A script code left to private use: Android takes a text only for its own script, so the other Englishes
        // never get these, and a text missing here shows in plain English.
        Language("en-Qaaa", "English (Pirate)", "Language", mark = "\u2620"),
        Language("es", "Español", "Idioma", machine = true),
        Language("fr", "Français", "Langue", machine = true),
        Language("de", "Deutsch", "Sprache", machine = true),
        Language("pl", "Polski", "Język"),
        Language("uk", "Українська", "Мова", machine = true),
        Language("ko", "한국어", "언어", machine = true),
        Language("ja", "日本語", "言語", machine = true),
        Language("zh-CN", "简体中文", "语言", machine = true)
    )

    /** The languages of this build. */
    val shipped: List<Language> = of(BuildConfig.LANGUAGES.split(','))

    fun of(tags: List<String>): List<Language> = known.filter { it.tag in tags }

    /** The one of [languages] that [locale] asks for: its own tag, else its language and script in any region; null for none. */
    fun matching(locale: Locale, languages: List<Language> = shipped): Language? =
        languages.firstOrNull { it.tag == locale.toLanguageTag() } ?: languages.firstOrNull { written(Locale.forLanguageTag(it.tag)) == written(locale) }

    /** [locale]'s language and the script it is written in, the usual one unless it names another. */
    private fun written(locale: Locale): Pair<String, String> = ULocale.addLikelySubtags(ULocale.forLocale(locale)).let { it.language to it.script }

    /** [language] as the setting lists it: "English (Simplified)   en-US" with the mark smaller, "Deutsch*" for a machine translation. */
    fun label(language: Language): CharSequence {
        val name = if (language.machine) language.name + MACHINE else language.name
        val mark = language.mark ?: return name
        return SpannableStringBuilder(name).append(GAP).append(mark, RelativeSizeSpan(MARK_SCALE), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    /** The setting's title: "Language" in each of [languages], so it is found from any of them. */
    fun title(languages: List<Language> = shipped): String = languages.map { it.word }.distinct().joinToString(" · ")

    private const val MACHINE = "*"
    private const val GAP = "\u00A0\u00A0\u00A0"
    private const val MARK_SCALE = 0.8f
}
