package minty.emanata.data

import org.junit.Assert.assertEquals
import org.junit.Test

/** Storing a long list after a small change encodes the rows that changed, not all. */
class StoredRowsTest {
    private class Row(val name: String)

    private var encoded = 0

    private fun encode(row: Row): String {
        encoded++
        return "\"${row.name}\""
    }

    private val rows = List(5_000) { Row("$it") }

    private fun textOf(list: List<Row>) = list.joinToString(",", "[", "]") { "\"${it.name}\"" }

    @Test
    fun aRowMovedToTheTopIsEncodedAlone() {
        val stored = StoredRows(rows, ::encode)
        assertEquals(textOf(rows), stored.text)
        for (at in listOf(0, 1, 2_500, 4_999)) {
            encoded = 0
            val list = listOf(Row("again $at")) + rows.filterIndexed { i, _ -> i != at }
            assertEquals(textOf(list), stored.replacedBy(list).text)
            assertEquals("row $at", 1, encoded)
        }
        // And from there on.
        encoded = 0
        val first = listOf(Row("a")) + rows
        val second = listOf(Row("b")) + first
        assertEquals(textOf(second), stored.replacedBy(first).replacedBy(second).text)
        assertEquals(2, encoded)
    }

    @Test
    fun anyOtherListIsStoredAsItIs() {
        val stored = StoredRows(rows, ::encode)
        for (list in listOf(emptyList(), rows.reversed(), rows.filterIndexed { i, _ -> i % 7 != 0 }, rows.drop(100), rows.map { if (it.name == "77") Row("changed") else it })) {
            assertEquals(textOf(list), stored.replacedBy(list).text)
        }
        assertEquals("[]", StoredRows(emptyList(), ::encode).replacedBy(emptyList()).text)
    }
}
