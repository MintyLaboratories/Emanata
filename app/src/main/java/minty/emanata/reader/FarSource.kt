package minty.emanata.reader

/**
 * [inner] on a server far away, where each page read costs a round trip of its own: sizes are
 * learned as pages load ([PageSource.loadedSize]), never asked for one page after another.
 */
class FarSource(private val inner: PageSource) : PageSource by inner {
    override val cheapSizes: Boolean get() = false
}
