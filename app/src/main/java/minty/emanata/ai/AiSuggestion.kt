package minty.emanata.ai

/**
 * The model to suggest for a book whose chain removes no artifacts, judged by the starts of a few of
 * its pages alone. Only the built-in quick cleanups are suggested: they need no download.
 */
object AiSuggestion {
    /** JPEG pages below this quality ([JpegQuality]) are worth cleaning up: the user's choice, not measured. */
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
     * The cleanup to suggest for a book of [kind] whose judged pages start with [heads]
     * ([minty.emanata.reader.PageSource.pageHead]; null: not read); null when no more than half of
     * them are JPEGs below [QUALITY]. A page that is no JPEG the cleanups take, or whose tables lie
     * past its head, counts as fine.
     */
    fun cleanup(heads: List<ByteArray?>, kind: ChainKind): BuiltInModel? {
        val low = heads.count { head -> head?.let(JpegTables::parse)?.let { JpegQuality.of(it.luma) < QUALITY } == true }
        return if (2 * low > heads.size) quick(kind) else null
    }

    private fun quick(kind: ChainKind) = if (kind == ChainKind.MANGA) BuiltInModels.QUICK_MANGA else BuiltInModels.QUICK
}
