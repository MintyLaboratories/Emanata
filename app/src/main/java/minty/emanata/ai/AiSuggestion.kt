package minty.emanata.ai

import minty.emanata.compact.PageProbe
import minty.emanata.reader.PageSource
import java.util.concurrent.CancellationException

/**
 * The model to suggest for a book whose chain removes no artifacts, judged by a few of its pages alone. Only the built-in quick cleanups are suggested: they need no download.
 */
object AiSuggestion {
    /** JPEG pages below this quality ([JpegQuality]) are worth cleaning up; a chosen limit. */
    const val QUALITY = 90

    /** How many pages are judged. */
    const val PAGES = 3

    /** The pages to judge in a book of [count]: [PAGES] in its middle, past covers and credits; all of a shorter book. */
    fun pages(count: Int): IntRange {
        if (count <= PAGES) return 0 until count
        val from = count / 2 - 1
        return from until from + PAGES
    }

    /**
     * True when the book [source] reads is worth cleaning up: more than half of its [pages] judged
     * are JPEGs below [QUALITY], or JPEG XL holding one. A page that is none the cleanups take, that
     * can't be read, or whose tables lie past its head counts as fine. Reads no page once the others
     * decide. Throws [CancellationException] once [canceled]. Blocking.
     */
    fun worthCleaning(source: PageSource, canceled: () -> Boolean): Boolean {
        val pages = pages(source.pageCount)
        val enough = pages.count() / 2 + 1
        var low = 0
        for (page in pages) {
            if (canceled()) throw CancellationException("Suggestion canceled")
            if (low + (pages.last - page + 1) < enough) return false
            if (isLow(source, page, canceled) && ++low >= enough) return true
        }
        return false
    }

    /** True when page [index] is a JPEG below [QUALITY], told by its head ([PageSource.pageHead]), or a JPEG XL holding one, read whole to tell ([PageTables]). */
    private fun isLow(source: PageSource, index: Int, canceled: () -> Boolean): Boolean {
        val head = source.pageHead(index) ?: return false
        val tables = if (!PageProbe.jxlHoldsJpeg(head)) JpegTables.parse(head) else try {
            source.pageBytes(index)?.let { PageTables.of(it, canceled) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        return tables != null && JpegQuality.of(tables.luma) < QUALITY
    }

    /** The cleanup to suggest for a book of [kind]. */
    fun cleanup(kind: ChainKind): BuiltInModel = if (kind == ChainKind.MANGA) BuiltInModels.QUICK_MANGA else BuiltInModels.QUICK
}
