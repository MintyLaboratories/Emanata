package minty.emanata.data

/**
 * [rows] each beside its text as stored, so that storing a long list again after a change to a few of its
 * rows writes only those anew. [encode] gives a row's text.
 */
class StoredRows<T : Any> private constructor(val rows: List<T>, private val encode: (T) -> String, told: List<String>?) {
    constructor(rows: List<T>, encode: (T) -> String) : this(rows, encode, null)

    private val texts: List<String> by lazy { told ?: rows.map(encode) }

    /** All of them, as a JSON array. */
    val text: String get() = texts.joinToString(",", "[", "]")

    /** [list] in place of these: where it has the very rows these have, in their order, their texts stay. */
    fun replacedBy(list: List<T>): StoredRows<T> {
        var at = 0
        val told = list.map { row ->
            // One or two rows here went or changed before it.
            val found = (at..at + 2).firstOrNull { rows.getOrNull(it) === row }
            if (found == null) return@map encode(row)
            at = found + 1
            texts[found]
        }
        return StoredRows(list, encode, told)
    }
}
