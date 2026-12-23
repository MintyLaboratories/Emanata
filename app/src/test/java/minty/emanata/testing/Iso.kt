package minty.emanata.testing

import java.nio.ByteBuffer

/** HEIF files of their boxes alone, without a picture. */
object Iso {
    private fun box(type: String, vararg parts: ByteArray): ByteArray {
        val size = 8 + parts.sumOf { it.size }
        return parts.fold(ByteBuffer.allocate(size).putInt(size).put(type.toByteArray())) { b, p -> b.put(p) }.array()
    }

    /** A page stored [width] x [height], shown after [turns] quarter turns anticlockwise (`irot`; none written when null), with a crop when [clap]. */
    fun page(width: Int, height: Int, turns: Int? = null, clap: Boolean = false): ByteArray {
        val properties = listOfNotNull(
            box("ispe", ByteBuffer.allocate(12).putInt(0).putInt(width).putInt(height).array()),
            turns?.let { box("irot", byteArrayOf(it.toByte())) },
            if (clap) box("clap", ByteArray(32)) else null
        )
        // Version 0: one item, number 1, with every property.
        val links = ByteBuffer.allocate(11 + properties.size).putInt(0).putInt(1).putShort(1).put(properties.size.toByte())
        for (i in 1..properties.size) links.put(i.toByte())
        return box("ftyp", "heic".toByteArray(), ByteArray(4)) + box(
            "meta", ByteArray(4),
            box("pitm", ByteBuffer.allocate(6).putInt(0).putShort(1).array()),
            box("iprp", box("ipco", *properties.toTypedArray()), box("ipma", links.array()))
        )
    }
}
