package minty.emanata.util

import android.app.LocaleManager
import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.icu.text.MeasureFormat
import android.icu.util.Measure
import android.icu.util.MeasureUnit
import android.os.Build
import android.os.LocaleList
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import minty.emanata.R
import minty.emanata.data.Prefs
import java.math.RoundingMode
import java.text.NumberFormat
import java.util.Locale

/**
 * The app's language, and numbers and lists as it writes them. From Android 13 the system keeps the
 * language and offers it in its own settings too; before, [Prefs.localeTag] does and AppCompat applies it.
 */
object Locales {

    /** The Language setting's value now: [Languages.SYSTEM] or a shipped language's tag. A choice made in the system's settings is stored in [prefs], for backups. */
    fun chosen(context: Context, prefs: Prefs = Prefs(context)): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return known(prefs.localeTag)
        val list = context.getSystemService(LocaleManager::class.java).applicationLocales
        val tag = if (list.isEmpty) Languages.SYSTEM else Languages.matching(list[0])?.tag ?: Languages.SYSTEM
        if (prefs.localeTag != tag) prefs.localeTag = tag
        return tag
    }

    /**
     * Puts the app in the language of [tag] ([chosen]). Where that [changes] its texts, the system makes
     * the screens again, each as it shows (AppCompat makes all at once before Android 13). None may be
     * recreated beside that: one recreated while the system is about to make it again keeps the old language.
     */
    fun apply(context: Context, tag: String) {
        val locales = localesOf(tag)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.getSystemService(LocaleManager::class.java).applicationLocales = locales
        } else {
            AppCompatDelegate.setApplicationLocales(LocaleListCompat.wrap(locales))
        }
    }

    /** True when putting the app in the language of [tag] ([apply]) changes the locales its texts are looked up in: its own before the device's. */
    fun changes(context: Context, tag: String): Boolean {
        val device = ofDevice(context)
        val now = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) context.getSystemService(LocaleManager::class.java).applicationLocales
        else LocaleList.forLanguageTags(AppCompatDelegate.getApplicationLocales().toLanguageTags())
        return over(now, device) != over(localesOf(tag), device)
    }

    /** The app's [own] locales, then the [device]'s. */
    private fun over(own: LocaleList, device: LocaleList): List<Locale> = listOf(own, device).flatMap { l -> List(l.size()) { l[it] } }.distinct()

    /** The device's locales, whatever the app's. */
    private fun ofDevice(context: Context): LocaleList =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) context.getSystemService(LocaleManager::class.java).systemLocales
        else context.applicationContext.resources.configuration.locales

    /** [context] in the language of [tag], also before [apply] has put the app in it. */
    fun speaking(context: Context, tag: String): Context {
        val config = Configuration(context.resources.configuration)
        config.setLocales(LocaleList(*over(localesOf(tag), ofDevice(context)).toTypedArray()))
        return context.createConfigurationContext(config)
    }

    /** The app's own locales in the language of [tag]; none for the device's. */
    private fun localesOf(tag: String): LocaleList = LocaleList.forLanguageTags(known(tag).takeIf { it != Languages.SYSTEM }.orEmpty())

    /** At the app's start: applies the stored language where the system does not keep it, else takes over the system's. */
    fun start(context: Context, prefs: Prefs) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) chosen(context, prefs) else apply(context, prefs.localeTag)
    }

    private fun known(tag: String) = Languages.shipped.firstOrNull { it.tag == tag }?.tag ?: Languages.SYSTEM

    /** [context] in the app's language: before Android 13 only activities are, not services or the application. */
    fun localized(context: Context): Context {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return context
        val locales = AppCompatDelegate.getApplicationLocales()
        if (locales.isEmpty || of(context.resources) == locales[0]) return context
        val config = Configuration(context.resources.configuration)
        config.setLocales(LocaleList.forLanguageTags(locales.toLanguageTags()))
        return context.createConfigurationContext(config)
    }

    /** The locale texts, numbers and plurals are in: not [Locale.getDefault], which before Android 13 stays the device's. */
    fun of(res: Resources): Locale = res.configuration.locales[0]

    /** [value] with at most [digits] decimals, all of them shown when [fixed]: "1.5", "0,75". */
    fun decimal(res: Resources, value: Double, digits: Int, fixed: Boolean = false): String = NumberFormat.getInstance(of(res)).apply {
        maximumFractionDigits = digits
        if (fixed) minimumFractionDigits = digits
        roundingMode = RoundingMode.HALF_UP
    }.format(value)

    /** [value] with its thousands grouped: "12,345". */
    fun count(res: Resources, value: Long): String = NumberFormat.getIntegerInstance(of(res)).format(value)

    /** A size setting of [mb] megabytes: "512 MB", "2 GB", "512 Mo". */
    fun megabytes(res: Resources, mb: Int): String {
        val measure = if (mb < 1000) Measure(mb, MeasureUnit.MEGABYTE) else Measure(mb / 1000, MeasureUnit.GIGABYTE)
        return MeasureFormat.getInstance(of(res), MeasureFormat.FormatWidth.SHORT).formatMeasures(measure)
    }
}

/** This text as a sentence beside others: with a closing period, unless it ends with one, or its like, already. */
fun String.asSentence(context: Context): String =
    if (isEmpty() || last() in ".!?…:。！？：") this else context.getString(R.string.sentence_ended, this)

/** These as one text in the app's language: "Sort, Filter, Search". */
fun <T> Iterable<T>.listed(context: Context, text: (T) -> CharSequence = { it.toString() }): String =
    joinToString(context.getString(R.string.list_separator), transform = text)
