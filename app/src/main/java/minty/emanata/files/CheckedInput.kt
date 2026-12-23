package minty.emanata.files

import java.io.FilterInputStream
import java.io.InputStream
import java.util.zip.CRC32

/** Reads [input], counting and summing (CRC-32) its bytes; [step] runs before each piece and may throw to stop, [heard] hears its size. */
internal class CheckedInput(input: InputStream, private val step: () -> Unit, private val heard: (Int) -> Unit) : FilterInputStream(input) {
    private val sum = CRC32()

    var count = 0L
        private set

    /** The CRC-32 of what was read so far. */
    val crc: Long get() = sum.value

    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        step()
        val n = super.read(b, off, len)
        if (n > 0) {
            sum.update(b, off, n)
            count += n
            heard(n)
        }
        return n
    }

    /** Never skips: every byte is read, so it counts toward the check. */
    override fun skip(n: Long): Long = 0

    /** Reads the rest. */
    fun drain() {
        val buffer = ByteArray(BUFFER)
        while (read(buffer) >= 0) Unit
    }

    private companion object {
        const val BUFFER = 1 shl 20
    }
}
