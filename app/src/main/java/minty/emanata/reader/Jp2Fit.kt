package minty.emanata.reader

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/**
 * How a JPEG 2000 image fits JP2ForAndroid, which reads every component it shows as if it had
 * the first one's width and height, whatever the file says, and past the samples of a smaller
 * one. Its color conversions make up for less color detail in two layouts alone: 4:2:0 and
 * 4:2:2. [kept] are the components to leave it by a changed file header ([refit]) where the
 * others, transparency, are of another resolution than the colors; null for all, as they are.
 * [colors] is how far apart the colors' samples are, 1 or 2 each way: a decode must start at a
 * multiple of that at the resolution decoded, or the conversion pairs samples wrongly, and
 * may read a row past the last. Rectangles start at a sample of every one of [steps], those left
 * out too: the library decodes them all, and fails where one has no sample.
 * [everyPixel]: the first component has a sample for each pixel.
 */
internal class Jp2Fit private constructor(val kept: List<Int>?, private val colors: Step, val everyPixel: Boolean, steps: List<Step>) {
    private val across = common(steps.map { it.across })
    private val down = common(steps.map { it.down })

    /** Where to start decoding for the image's pixel column [left] or an earlier one, [reduce] levels skipped. */
    fun startX(left: Int, reduce: Int): Int = start(left, across, reduce)

    /** As [startX], for row [top]. */
    fun startY(top: Int, reduce: Int): Int = start(top, down, reduce)

    private fun start(edge: Int, step: Long, reduce: Int): Int = if (step == 1L) edge else edge - (edge % (step shl reduce)).toInt()

    /** The most levels to skip of an image starting at [x], [y] of its grid; -1 when it does not start at a sample of its colors. */
    fun levelsFrom(x: Long, y: Long): Int = minOf(levelsFrom(x, colors.across), levelsFrom(y, colors.down))

    private fun levelsFrom(offset: Long, step: Int): Int = if (step == 1 || offset == 0L) Int.MAX_VALUE else java.lang.Long.numberOfTrailingZeros(offset) - 1

    /** How far apart a component's samples are on the image's grid ([across], [down]). */
    data class Step(val across: Int, val down: Int)

    /** One entry of a channel definition box: [channel] is of kind [type] (0 a color) and belongs to color [color], from 1; 0 to all, [UNASSIGNED] to none. */
    class Channel(val channel: Int, val type: Int, val color: Int)

    companion object {
        private val EACH = Step(1, 1)
        private const val SYCC = 18
        private const val UNASSIGNED = 0xFFFF

        /** Past any edge of an image. */
        private const val FAR = 1L shl 31

        /** The least common multiple of [steps], at most [FAR]: then only the image's own edge is at a sample of all. */
        private fun common(steps: List<Int>): Long = steps.distinct().fold(1L) { all, step -> minOf(all / gcd(all, step.toLong()) * step, FAR) }

        private tailrec fun gcd(a: Long, b: Long): Long = if (b == 0L) a else gcd(b, a % b)

        /**
         * The fit of an image whose components have these [steps], in the color space its file names
         * by number ([space], 0 without one), with its channel definitions ([channels], null without
         * them); null when the library reads it wrongly and leaving out its transparency does not
         * help, or a step is 0. [threeColors] is false when it has, or may have, more than three.
         */
        fun of(steps: List<Step>, space: Int, channels: List<Channel>?, threeColors: Boolean): Jp2Fit? {
            if (steps.any { it.across == 0 || it.down == 0 }) return null
            if (steps.all { it == steps[0] }) return Jp2Fit(null, EACH, steps[0] == EACH, steps)
            val order = if (channels == null) steps.indices.toList() else ordered(steps.size, channels) ?: return null
            val placed = order.map { steps[it] }
            colorStep(placed, space)?.let { return Jp2Fit(null, it, placed[0] == EACH, steps) }
            val colors = if (steps.size < 3) 1 else if (threeColors) 3 else 4
            if (steps.size <= colors) return null
            val rest = order.drop(colors)
            if (channels != null && channels.any { it.type == 0 && it.channel in rest }) return null
            return colorStep(placed.take(colors), space)?.let { Jp2Fit(order.take(colors), it, placed[0] == EACH, steps) }
        }

        /** The [Step] of the colors of components of [steps], in the order the library takes them, where it reads within each; else null. */
        private fun colorStep(steps: List<Step>, space: Int): Step? {
            fun alike(first: Int) = steps.take(first).all { it == steps[0] }
            val made = space == SYCC || steps.size == 3 && steps[1].across != 1
            return when {
                steps.size <= 2 -> EACH.takeIf { alike(2) }
                // CMYK made RGB leaves the fifth component as transparency.
                alike(3) -> EACH.takeIf { alike(if (space == Jp2.CMYK && steps.size >= 4) 5 else 4) }
                made && steps[0] == EACH && steps[1] == steps[2] && steps[1].across == 2 && steps[1].down <= 2 && (steps.size == 3 || steps[3] == EACH) -> steps[1]
                else -> null
            }
        }

        /** The [count] components as the library orders them by [channels]: each color's swapped to its place; null for definitions it refuses. */
        private fun ordered(count: Int, channels: List<Channel>): List<Int>? {
            if (channels.any { it.channel >= count || it.color != UNASSIGNED && it.color > count }) return null
            if (channels.mapTo(HashSet()) { it.channel }.size < count) return null
            val order = IntArray(count) { it }
            val at = IntArray(channels.size) { channels[it].channel }
            for ((i, c) in channels.withIndex()) {
                val to = c.color - 1
                if (c.type != 0 || c.color == 0 || c.color == UNASSIGNED || at[i] == to) continue
                val from = at[i]
                order[from] = order[to].also { order[to] = order[from] }
                for (j in i + 1 until at.size) at[j] = if (at[j] == from) to else if (at[j] == to) from else at[j]
            }
            return order.toList()
        }

        /**
         * A JP2 file of [codestream] (its place in [bytes]) that shows [kept] components alone: a
         * palette of no use maps each to a channel as it is, which the library decodes the rest
         * beside and drops. [sizes] are the components' Ssiz bytes, [boxes] the header boxes to take
         * over, or none to make one of a [width] x [height] image.
         */
        fun refit(bytes: ByteArray, codestream: IntRange, width: Int, height: Int, sizes: List<Byte>, kept: List<Int>, boxes: List<IntRange>): ByteArray {
            val header = ByteArrayOutputStream()
            if (boxes.isEmpty()) header.write(box("ihdr", ByteBuffer.allocate(14).putInt(height).putInt(width).putShort(sizes.size.toShort()).put(byteArrayOf(-1, 7, 0, 0)).array()))
            for (b in boxes) header.write(bytes, b.first, b.last + 1 - b.first)
            val depths = kept.map { sizes[it] }
            val entry = depths.sumOf { ((it.toInt() and 0x7F) + 8) / 8 }
            header.write(box("pclr", byteArrayOf(0, 1, kept.size.toByte()) + depths.toByteArray() + ByteArray(entry)))
            header.write(box("cmap", ByteBuffer.allocate(4 * kept.size).apply { for (c in kept) putShort(c.toShort()).putShort(0) }.array()))
            val length = codestream.last + 1 - codestream.first
            return ByteArrayOutputStream(length + header.size() + 64).apply {
                write(box("jP  ", byteArrayOf(0x0D, 0x0A, 0x87.toByte(), 0x0A)))
                write(box("ftyp", "jp2 ".toByteArray() + ByteArray(4) + "jp2 ".toByteArray()))
                write(box("jp2h", header.toByteArray()))
                write(ByteBuffer.allocate(8).putInt(8 + length).put("jp2c".toByteArray()).array())
                write(bytes, codestream.first, length)
            }.toByteArray()
        }

        private fun box(type: String, data: ByteArray): ByteArray = ByteBuffer.allocate(8 + data.size).putInt(8 + data.size).put(type.toByteArray()).put(data).array()
    }
}
