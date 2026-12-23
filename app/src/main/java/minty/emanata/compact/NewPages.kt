package minty.emanata.compact

import android.graphics.Bitmap
import minty.emanata.reader.PageSeams
import minty.emanata.reader.PageSource
import minty.emanata.reader.SpreadSeams
import minty.emanata.reader.Spreads
import minty.emanata.reader.Target

/**
 * The pages of a book's new file as known before any reader opens it: their [names], their
 * [sizes] (`[width, height]`, null where unknown) and what reads back the [sides] of the pages
 * they were made from (null where none were kept). They can't be shown.
 */
class NewPages(val names: List<String>, val sizes: List<IntArray?>, private val sides: List<(() -> SpreadSeams.Sides?)?>) : PageSource {
    /** The seams between them, no page hidden ([seamsOf]). */
    val seams: PageSeams.Found by lazy { PageSeams.Found(names.size).also { seamsOf(this, it) } }

    override val pageCount: Int get() = names.size

    override fun loadPage(index: Int, target: Target): Bitmap = throw UnsupportedOperationException("Not a page to show")

    override fun pageSize(index: Int): IntArray? = sizes[index]

    override fun pageName(index: Int): String = names[index]

    override fun sides(index: Int): SpreadSeams.Sides? = sides[index]?.invoke()

    override fun close() = Unit

    companion object {
        /**
         * Adds to [found] the seams between [pages] ([NewPages], or some of them with others
         * hidden) that a reader would check ([PageSeams.unchecked]), where both pages' sides are
         * known; it is left to check the rest. Blocking.
         */
        fun seamsOf(pages: PageSource, found: PageSeams.Found) {
            val all = 0 until pages.pageCount
            val analysis = Spreads.classify(all.map { pages.pageName(it).orEmpty() }, all.map(pages::pageSize))
            var last = -1
            var held: SpreadSeams.Sides? = null
            fun sides(i: Int): SpreadSeams.Sides? {
                if (i != last) held = pages.sides(i)
                last = i
                return held
            }
            for (i in PageSeams.unchecked(analysis, found, from = 0)) {
                val a = sides(i) ?: continue
                val b = sides(i + 1) ?: continue
                found.set(i, SpreadSeams.verdict(a, b, rtl = false), SpreadSeams.verdict(a, b, rtl = true))
            }
        }
    }
}
