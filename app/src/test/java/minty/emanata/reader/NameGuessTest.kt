package minty.emanata.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.Charset
import java.util.Locale
import java.util.Random

/** How many archives of made-up names [NameCharset.guess] reads right, by charset, kind of name and device language. */
class NameGuessTest {

    /** How many in 100 must read right on a device in any language: [most], but [others] on one in those. */
    private class Least(private val most: Int, private vararg val others: Pair<String, Int>) {
        fun on(language: String): Int = others.firstOrNull { it.first == language }?.second ?: most
    }

    /** Archives of names in [charset], of which at least [least] must read right. */
    private class Names(val title: String, val charset: String, val least: Least, val archives: List<List<String>>) {
        constructor(title: String, charset: String, least: Int, archives: List<List<String>>) : this(title, charset, Least(least), archives)
    }

    /** A script's [charset], language [tag] and words, with the least share to read right of its [words] and of its [countries]. */
    private data class Script(val charset: String, val tag: String, val text: String, val words: Least, val countries: Least)

    private fun words(text: String) = text.trim().split(Regex("\\s*,\\s*|\\s*\n\\s*"))

    /** An archive for each of [words] in each of a few common forms. */
    private fun forms(words: List<String>, vararg forms: String) =
        words.flatMap { w -> forms.map { f -> f.split('|').map { it.replace("W", w) } } }

    /** Archives of five of [words] each. */
    private fun fives(words: List<String>) = words.shuffled(Random(1)).chunked(5).map { five -> five.map { "$it/001.jpg" } }

    /** The country names the JDK knows in [tag]. */
    private fun countries(tag: String): List<String> {
        val language = Locale.forLanguageTag(tag)
        return Locale.getISOCountries().map { Locale.of("", it).getDisplayCountry(language) }.distinct()
    }

    /** The language names the JDK knows in [tag]. */
    private fun tongues(tag: String): List<String> {
        val language = Locale.forLanguageTag(tag)
        return Locale.getISOLanguages().map { Locale.of(it).getDisplayLanguage(language) }.distinct()
    }

    /** Those of [names] that [charset] can store and that are not plain ASCII. */
    private fun storable(names: List<String>, charset: String) =
        Charset.forName(charset).newEncoder().let { e -> names.filter { n -> n.any { it.code >= 0x80 } && e.canEncode(n) } }

    private val western = words(FRENCH) + words(GERMAN) + words(SPANISH) + words(PORTUGUESE) + words(ITALIAN) + words(NORDIC)
    private val typographic = words(TYPOGRAPHIC)
    private val capitals = western.map { it.uppercase(Locale.ROOT) }

    /** Every character of the rows [leads] of Windows-31J. */
    private fun kanji(leads: IntRange): List<String> {
        val charset = Charset.forName("windows-31j")
        return leads.flatMap { lead ->
            (0x40..0xFC).map { String(byteArrayOf(lead.toByte(), it.toByte()), charset) }.filter { it.length == 1 && it[0] in '\u4E00'..'\u9FFF' }
        }
    }

    private fun sets(): List<Names> {
        val latin = arrayOf("W 01.jpg", "W/001.jpg|W/002.jpg", "W.jpg", "The W 2.jpg")
        val asian = arrayOf("W 01.jpg", "W/001.jpg|W/002.jpg", "W.jpg", "01 W.jpg", "ABC W.jpg")
        val common = kanji(0x88..0x97) + kanji(0x98..0x98).filter { it.toByteArray(Charset.forName("windows-31j"))[1].toInt() and 0xFF <= 0x72 }
        val rare = kanji(0x98..0xEA) - common.toSet()
        val tags = listOf("fr", "de", "es", "pt", "it", "sv", "da", "nb", "nl", "fi")
        val out = ArrayList<Names>()
        for (charset in listOf("windows-1252", "IBM437")) {
            val windows = charset == "windows-1252"
            out += Names("Western words", charset, 100, forms(storable(western, charset), *latin))
            out += Names("Western capitals", charset, if (windows) Least(100) else Least(98, "ja" to 94), forms(storable(capitals, charset), *latin))
            out += Names("Western, five names", charset, 100, fives(storable(western, charset)))
            out += Names("Western languages", charset, if (windows) 99 else 100, forms(storable(tags.flatMap { tongues(it) }.distinct(), charset), *latin))
            out += Names("Western countries", charset, if (windows) Least(100) else Least(100, "ja" to 99), forms(storable(tags.flatMap { countries(it) }.distinct(), charset), *latin))
        }
        out += Names("Typographic marks", "windows-1252", 100, forms(typographic, *latin))
        out += Names("Typographic marks, capitals", "windows-1252", 98, forms(typographic.map { it.uppercase(Locale.ROOT) }.distinct(), *latin))
        for (script in listOf(
            // Two or three characters fit GBK, Big5 and CP949 alike; there the device's language decides.
            Script("Shift_JIS", "ja", JAPANESE, Least(100, "zh" to 98), Least(100)),
            Script("GBK", "zh-CN", SIMPLIFIED, Least(100, "ko" to 95), Least(95, "zh" to 97, "ko" to 91)),
            Script("Big5", "zh-TW", TRADITIONAL, Least(92, "zh" to 97), Least(99, "ko" to 98)),
            Script("CP949", "ko", KOREAN, Least(95, "zh" to 82, "ko" to 100), Least(97, "zh" to 96, "ko" to 99)),
            Script("windows-1251", "ru", RUSSIAN, Least(97, "ru" to 100), Least(99, "ru" to 100))
        )) {
            val (charset, tag, text) = script
            val stored = NameCharset.charset(charset)!!.name()
            out += Names("Words, $tag", charset, script.words, forms(words(text), *asian))
            out += Names("Five names, $tag", charset, 100, fives(words(text)))
            out += Names("Languages, $tag", charset, Least(100, "ru" to 99), forms(storable(tongues(tag), stored), *asian))
            out += Names("Countries, $tag", charset, script.countries, forms(storable(countries(tag), stored), *asian))
        }
        out += Names("Capitals, ru", "windows-1251", Least(94, "ru" to 97), forms(words(RUSSIAN).map { it.uppercase(Locale.ROOT) }, *asian))
        out += Names("Counter after a letter, ja", "Shift_JIS", 100, forms("話巻章編回集部上下前後表裏年月日".map { "$it" }, "VolW.jpg", "BookW/001.jpg", "aW 01.jpg", "ABCW.jpg"))
        out += Names("One common kanji", "Shift_JIS", 99, forms(common, "W.jpg", "W 01.jpg", "1W/001.jpg|2W/001.jpg"))
        out += Names("One common kanji after a letter", "Shift_JIS", Least(86, "ja" to 92, "ru" to 84), forms(common, "VolW.jpg", "VolW 01.jpg"))
        // Two bytes alone are as likely Chinese, which a Chinese device takes them for.
        out += Names("One rare kanji", "Shift_JIS", Least(95, "ja" to 99, "zh" to 52, "ru" to 94), forms(rare, "W.jpg", "W 01.jpg", "1W/001.jpg|2W/001.jpg"))
        out += Names("A rare kanji in a word", "Shift_JIS", 100, forms(rare, "Wの話.jpg", "黒W 1.jpg"))
        return out
    }

    /** The archives of [names] that read wrongly on a device in [language]; a charset that gives the same names is right. */
    private fun wrong(names: Names, language: String): List<List<String>> {
        val charset = NameCharset.charset(names.charset)!!
        return names.archives.filter { archive ->
            val text = archive.joinToString("\n", postfix = "\n")
            val bytes = text.toByteArray(charset)
            NameCharset.guess(bytes, language)?.let { String(bytes, NameCharset.charset(it)!!) } != text
        }
    }

    @Test
    fun namesReadRightInEveryLanguage() {
        val short = ArrayList<String>()
        for (names in sets()) for (language in LANGUAGES) {
            val wrong = wrong(names, language).map { it.first() }
            val right = names.archives.size - wrong.size
            if (right * 100 < names.least.on(language) * names.archives.size) {
                short += "${names.title} in ${names.charset}, device in $language: $right of ${names.archives.size}, such as ${wrong.take(8)}"
            }
        }
        assertTrue(short.joinToString("\n"), short.isEmpty())
    }

    @Test
    fun theDevicesLanguageDecidesOnlyNearTies() {
        val french = "Mystère/001.jpg\nDégel/001.jpg".toByteArray(Charset.forName("windows-1252"))
        val japanese = "第1話/001.jpg\n表紙.jpg".toByteArray(Charset.forName("windows-31j"))
        for (language in LANGUAGES) {
            assertEquals("windows-1252", NameCharset.guess(french, language))
            assertEquals("Shift_JIS", NameCharset.guess(japanese, language))
        }
        // Bytes as likely in either of two charsets.
        val korean = "학교.jpg".toByteArray(Charset.forName("x-windows-949"))
        assertEquals("CP949", NameCharset.guess(korean, "ko"))
        assertEquals("GBK", NameCharset.guess(korean, "zh"))
        val russian = "т1.jpg".toByteArray(Charset.forName("windows-1251"))
        assertEquals("windows-1251", NameCharset.guess(russian, "ru"))
        assertEquals("windows-1252", NameCharset.guess(russian, "en"))
    }

    @Test
    fun oneNameInAnotherCharsetLeavesTheRestReadRight() {
        val texts = listOf(
            "Shift_JIS" to words(JAPANESE), "GBK" to words(SIMPLIFIED), "Big5" to words(TRADITIONAL), "CP949" to words(KOREAN),
            "windows-1251" to words(RUSSIAN), "windows-1252" to storable(western, "windows-1252"), "IBM437" to storable(western, "IBM437")
        )
        val short = ArrayList<String>()
        for ((charset, own) in texts) for ((other, strays) in texts) {
            if (charset == other) continue
            val stored = NameCharset.charset(charset)!!
            val archives = fives(own).filter { it.size == 5 }
            val wrong = archives.filterIndexed { i, five ->
                val text = five.joinToString("\n", postfix = "\n")
                val bytes = text.toByteArray(stored)
                val stray = "${strays[i * 7 % strays.size]}.jpg".toByteArray(NameCharset.charset(other)!!)
                NameCharset.guess(bytes + stray, "en")?.let { String(bytes, NameCharset.charset(it)!!) } != text
            }
            if (wrong.isNotEmpty()) short += "$charset with one in $other: ${wrong.size} of ${archives.size} wrong, such as ${wrong.first()}"
        }
        assertTrue(short.joinToString("\n"), short.isEmpty())
    }

    @Test
    fun aNameNoCharsetReadsIsPassedOver() {
        val control = byteArrayOf(0x01, 0xE9.toByte())
        assertEquals(null, NameCharset.guess(control, "en"))
        assertEquals("Shift_JIS", NameCharset.guess("表紙.jpg\n".toByteArray(Charset.forName("windows-31j")) + control, "en"))
    }

    @Test(timeout = 20_000)
    fun namesLongerThanAnyFileSystemAllowsAreCut() {
        val name = "été".repeat(20_000)
        assertEquals("windows-1252", NameCharset.guess((1..20).joinToString("\n") { "Été ${"a".repeat(it)}$name" }.toByteArray(Charset.forName("windows-1252")), "en"))
    }

    private companion object {
        val LANGUAGES = listOf("en", "fr", "ja", "zh", "ko", "ru")

        const val FRENCH = """Mystère, Dégel, Épée, École, Élévation, Château, Noël, Père, Forêt, Créée, Hélène, L'épée, Été, Île, Déjà vu, Où
            Voilà, Août, Maïs, Naïve, Garçon, Ça va, Français, Tempête, Rêve, Fenêtre, Bibliothèque, Lumière, Sorcière, Fantôme, Hôtel, Flûte
            Brûlure, Théâtre, Étoile, Désert, Médecin, Évasion, Âme, Âge, Écume, Pêcheur, Bête, Chêne, Crâne, Dîner, Maître, À table"""
        const val GERMAN = """Mühle, Größe, Mädchen, Schöne Bücher, Grüße, Straße, Fuß, Bär, Käse, König, Löwe, Möwe, Müll, Österreich, Übung, Ärger
            Hände, Wölfe, Blüte, Frühling, Schlüssel, Gespräch, Höhle, Zwölf, Fünf, Süden, Gemälde, Märchen, Räuber, Jäger, Rückkehr, Über uns"""
        const val SPANISH = """Español, Página, Mañana, Año, Corazón, Niño, Montaña, Pequeño, Señor, Jardín, Ratón, Canción, Último, Árbol, Águila, Océano
            Lápiz, Fútbol, Música, Película, Capítulo, Edición, Colección, Número, Dragón, León, Camión, Médico, Día, Río, Tío, Frío, ¿Qué, Más allá"""
        const val PORTUGUESE = """Coração, Irmão, Mãe, Pão, Canções, Ilusão, Edição, Coleção, Avô, Avó, Você, Português, Lição, Verão, Estação, Pássaro, Você e eu, Ônibus"""
        const val ITALIAN = """Città, Perché, Più, Libertà, Verità, Virtù, Gioventù, Caffè, Lunedì, Però, Università, Così, È notte"""
        const val NORDIC = """Året, Skærgård, Øen, Kærlighed, Blå, Rød, Grøn, Smørrebrød, Hjärta, Sjö, Skärgård, Älg, Öken, Björn, Trädgård, Får, Fågel, Æble, Kær, Hævn, Blåbær, Måne"""
        const val TYPOGRAPHIC = """L’école, L’Avenir, L’Été, Aujourd’hui, Don’t, Sailors’ Rest, D’accord, Qu’est, Jusqu’ici, L’homme, It’s, We’re, I’m, L’étoile, J’ai, S’envoler
            “Hello”, “The End”, ‘Hello’, “École”, „Wort“, Red – Blue, Part 1–3, Red — Blue, Red—Blue, North–South, The “Best” One
            Œuvre, Œuvres, Cœur, Sœur, Œil, Bœuf, Vœu, Nœud, L’œil, L’Œuvre, « Bonjour », Chef-d’œuvre
            Cap’n, Rock’n Roll, Rock’n’Roll, Rock ’n’ Roll, Li’l, Hawai’i, Kaua’i, Fo’c’sle, Bo’sun, Ma’am, Xi’an, Qur’an, Y’all, Hallowe’en, O’Brien, D’Angelo
            ’Tis, ’Twas, The ’90s, 1980’s, Fin…, The End…, To be continued…, Suite…, Demain…, Škola"""
        const val JAPANESE = """第1話, 表紙, 目次, あとがき, 奥付, 裏表紙, カバー, カタカナ, 第01巻, BOOK ONE第1巻, 遠足の友人, 東京地図, 表1, 薔薇, カラー, おまけ, 番外編, 特別編
            前編, 後編, 完結, 短編集, 猫と犬, 夏休み, 冬の海, 魔法使い, 物語, 夜の森, 雨の日, 帰り道, 学校, 先生, 友達, 家族, 旅立ち, 約束, 秘密, 蟲の声, 1話, 六, 鬼
            巻頭カラー, 登場人物, ページ, プロローグ, エピローグ, スキャン, 新しい朝, 白い花, 星空, 図書館, 珈琲, 麒麟, 蝶, 桜の木"""
        const val SIMPLIFIED = """第1话, 封面, 目录, 正文, 后记, 第01卷, 海贼船, 漫画, 页1, 番外篇, 图书馆, 学校, 老师, 朋友, 夏天, 森林, 猫和狗, 雨天, 回家, 约定
            秘密, 故事, 夜晚, 星空, 彩页, 扉页, 封底, 第三章, 上册, 下册, 完结, 新的一天, 白色的花, 咖啡, 蝴蝶, 樱花, 蔷薇, 葡萄, 骑士, 冒险"""
        const val TRADITIONAL = """第1話, 封面, 目錄, 正文, 後記, 第01卷, 海賊船, 漫畫, 頁1, 番外篇, 圖書館, 學校, 老師, 朋友, 夏天, 森林, 貓和狗, 雨天, 回家, 約定
            秘密, 故事, 夜晚, 星空, 彩頁, 扉頁, 封底, 第三章, 上冊, 下冊, 完結, 新的一天, 白色的花, 咖啡, 蝴蝶, 櫻花, 薔薇, 葡萄, 騎士, 冒險, 進步的友人"""
        const val KOREAN = """제1화, 표지, 목차, 본문, 후기, 제01권, 1권, 바다배, 만화, 번외편, 도서관, 학교, 선생님, 친구, 여름, 숲, 고양이와 개, 비 오는 날, 집으로, 약속
            비밀, 이야기, 밤, 별, 컬러, 뒤표지, 제3장, 상권, 하권, 완결, 새로운 하루, 하얀 꽃, 커피, 나비, 벚꽃, 장미, 포도, 기사, 모험, 눈"""
        const val RUSSIAN = """Том 1, Глава 1, Обложка, Человек-лодка, стр1, Содержание, Послесловие, Книга, Школа, Учитель, Друг, Лето, Лес, Кошка и собака, Дождь, Домой
            Тайна, Рассказ, Ночь, Звезда, Цвет, Часть 3, Конец, Новый день, Белый цветок, Кофе, Бабочка, Роза, Рыцарь, Приключение, ГЛАВА, ТОМ, Ёж, Снег, Выпуск, Я и ты"""
    }
}
