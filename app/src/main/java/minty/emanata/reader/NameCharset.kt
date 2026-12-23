package minty.emanata.reader

import minty.emanata.data.BookId
import minty.emanata.data.BookIds
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.Locale

/**
 * The charset an archive's file names are read in: the one a setting names, or for
 * [AUTO], UTF-8 when the archive marks its names as UTF-8 or they all decode cleanly
 * as UTF-8, else the one found in the names that do not ([guess]).
 * A book may have a choice of its own ([overrides]).
 */
object NameCharset {
    const val AUTO = "auto"

    /**
     * A file name as stored: its [bytes], and whether the archive gives it as Unicode
     * ([utf8]): marked UTF-8, or also given as [unicode] (an Info-ZIP Unicode Path extra field).
     */
    class Raw(val bytes: ByteArray, val utf8: Boolean, val unicode: String? = null)

    /** Names the charset of [text] (file names, one a line), or null when it finds none. */
    fun interface Detector {
        fun detect(text: ByteArray): String?
    }

    /**
     * [guess] with the device's language. Android's ICU `CharsetDetector` is not in the SDK,
     * and the system refuses it to apps targeting API 28 and later.
     */
    val guesser = Detector { text -> guess(text) }

    /**
     * The charset, of those the setting offers, in which the names of [text] together are likeliest
     * ([NameModel]), or null when none reads them. Each folder or file name counts once, whatever its
     * numbers. The one of the device's [language] starts ahead, by less than a few characters tell.
     */
    fun guess(text: ByteArray, language: String = Locale.getDefault().language): String? {
        // Byte for byte: '/' and digits are never part of a two-byte character here.
        val names = String(text, Charsets.ISO_8859_1).split('\n', '/')
            .filter { n -> n.any { it.code >= 0x80 } }
            .mapTo(LinkedHashSet()) { it.replace(DIGITS, "0") }
        if (names.isEmpty()) return null
        val bytes = names.joinToString("\n").toByteArray(Charsets.ISO_8859_1)
        var best: String? = null
        var bestScore = Double.NEGATIVE_INFINITY
        for (name in GUESSES) {
            val charset = charset(name) ?: continue
            val decoded = decode(bytes, charset) ?: continue
            val model = NameModel.of(name, charset)
            val score = decoded.splitToSequence('\n').take(SCORED).sumOf { model.score(it) } + if (language in LANGUAGES[name].orEmpty()) PRIOR else 0.0
            if (score > bestScore) {
                best = name
                bestScore = score
            }
        }
        return best
    }

    /** The charsets [guess] tries; the earlier wins a tie. */
    private val GUESSES = listOf("windows-1252", "IBM437", "Shift_JIS", "GBK", "CP949", "Big5", "windows-1251")

    /** The languages each charset of [GUESSES] is written in, but for those in Latin letters. */
    private val LANGUAGES = mapOf(
        "Shift_JIS" to setOf("ja"), "GBK" to setOf("zh"), "CP949" to setOf("ko"), "Big5" to setOf("zh"),
        "windows-1251" to setOf("ru", "uk", "be", "bg", "mk")
    )

    /** What the device's language adds to the logarithm of a charset's probability: 7 to 1. */
    private const val PRIOR = 2.0

    /** How many names are scored: far more than tell the charset. */
    private const val SCORED = 500

    private val DIGITS = Regex("[0-9]+")

    /** [text] in [charset], or null when it does not decode cleanly. */
    private fun decode(text: ByteArray, charset: Charset): String? {
        return try {
            charset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(text)).toString()
                .takeIf { s -> s.none { it.code == 0xFFFD || (it.code < 0x20 && it != '\n') } }
        } catch (e: CharacterCodingException) {
            null
        }
    }

    /** Each book's own choice ([AUTO] or a charset name), by [BookId]; set from the library. */
    @Volatile
    var overrides: Map<BookId, String> = emptyMap()

    /** What book [id] reads its names with: its own choice, else [setting]. */
    fun forBook(id: BookId?, setting: String): String = id?.let { overrides[it] } ?: setting

    /** What the book [file] reads its names with: its own choice when its ID is known ([BookIds.known]), else [setting]. */
    fun forBook(file: File, setting: String): String = if (overrides.isEmpty()) setting else forBook(BookIds.known(file), setting)

    /**
     * The charset [setting] gives for an archive of [names] (asked for only for [AUTO]);
     * a name no charset here reads gives UTF-8.
     */
    fun resolve(setting: String, names: () -> List<Raw>, detector: Detector = guesser): Charset {
        if (setting != AUTO) return charset(setting) ?: Charsets.UTF_8
        val strays = names().filter { !it.utf8 && !isUtf8(it.bytes) }
        if (strays.isEmpty()) return Charsets.UTF_8
        val text = ByteArrayOutputStream()
        for (raw in strays) {
            text.write(raw.bytes)
            text.write('\n'.code)
        }
        return detector.detect(text.toByteArray())?.let { charset(it) } ?: FALLBACK
    }

    /**
     * [names] read as ISO-8859-1 (byte for byte) read again with what [AUTO] finds in them;
     * a name holding a character beyond ISO-8859-1 was given as Unicode and stays. Gives
     * the names with the charset found.
     */
    fun fromLatin1(names: List<String>, detector: Detector = guesser): Pair<List<String>, Charset> {
        val bytes = names.map { n -> if (n.any { it.code > 0xFF }) null else n.toByteArray(Charsets.ISO_8859_1) }
        if (bytes.all { it == null || it.all { b -> b >= 0 } }) return names to Charsets.UTF_8
        val charset = resolve(AUTO, { bytes.mapIndexed { i, b -> Raw(b ?: names[i].toByteArray(), utf8 = b == null) } }, detector)
        return names.mapIndexed { i, n -> bytes[i]?.let { String(it, charset) } ?: n } to charset
    }

    /** True when [bytes] are well-formed UTF-8. */
    fun isUtf8(bytes: ByteArray): Boolean {
        if (bytes.all { it >= 0 }) return true
        return try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
            true
        } catch (e: CharacterCodingException) {
            false
        }
    }

    /**
     * The charset [name] stands for, widened to the superset Windows wrote names in
     * (Shift_JIS to Windows-31J, EUC-KR to CP949, ISO-8859-1 to Windows-1252), or null
     * when none of its names is known here.
     */
    fun charset(name: String): Charset? {
        val names = WIDER[name.uppercase()] ?: listOf(name)
        for (n in names) {
            val found = runCatching { Charset.forName(n) }.getOrNull()
            if (found != null) return found
        }
        return null
    }

    /** Names, by upper-case name, to try in turn: the widest first. */
    private val WIDER = mapOf(
        "SHIFT_JIS" to listOf("windows-31j", "Shift_JIS"),
        "EUC-KR" to listOf("x-windows-949", "windows-949", "MS949", "EUC-KR"),
        "CP949" to listOf("x-windows-949", "windows-949", "MS949", "CP949", "EUC-KR"),
        "GBK" to listOf("GBK", "GB18030"),
        "ISO-8859-1" to listOf("windows-1252", "ISO-8859-1"),
        "IBM437" to listOf("IBM437", "cp437")
    )

    /** What zip's own rules assume of unmarked names, when nothing better is found. */
    private val FALLBACK: Charset = charset("IBM437") ?: Charsets.ISO_8859_1
}
