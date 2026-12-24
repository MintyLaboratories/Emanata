package minty.emanata.ui

/** A number with its sign, minus the typographic one: "+12", "−20" or "0". */
object SignedNumber {
    fun text(value: Int): String = when {
        value > 0 -> "+$value"
        value < 0 -> "−${-value}"
        else -> "0"
    }
}
