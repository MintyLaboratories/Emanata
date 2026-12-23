package minty.emanata.catalog

/**
 * Keeps [secrets], what of a catalog's address may be a key, out of what is written down: a mark
 * stands for each, wherever an address or a text holds it.
 */
class Veil(private val secrets: List<String>) {
    /** [text] with a mark for each secret in it, and none of its own. */
    fun over(text: String): String {
        var out = text.replace(MARK, "")
        secrets.forEachIndexed { i, secret -> out = out.replace(secret, "$MARK$i$MARK") }
        return out
    }

    /** What [over] was given. */
    fun off(text: String): String {
        var out = text
        secrets.forEachIndexed { i, secret -> out = out.replace("$MARK$i$MARK", secret) }
        return out
    }

    private companion object {
        /** Around the number standing for a secret; taken out of any other text. */
        const val MARK = "\u0001"
    }
}
