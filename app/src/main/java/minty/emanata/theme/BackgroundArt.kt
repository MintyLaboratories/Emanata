package minty.emanata.theme

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import androidx.core.graphics.PathParser
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The app's own background drawings, one per built-in theme, drawn by code on a [width] x [height]
 * canvas: textures that fill the screen, and single figures in the middle of it.
 */
enum class BackgroundArt(val id: String, val width: Int, val height: Int, private val figure: (Canvas, Boolean) -> Unit) {
    /** Four-pointed sparkles. */
    INFINITY("infinity", 400, 800, { c, _ -> sparkles(c) }),
    STRAWBERRY("strawberry", 200, 400, { c, _ -> strawberry(c) }),

    /** The app icon's burst. */
    EMANATA("emanata", 108, 216, { c, _ -> burst(c) }),

    /** Halftone dots, growing toward the top left. */
    NEWSPRINT("newsprint", 400, 800, { c, _ -> halftone(c) }),

    /** Speed lines toward the middle: ink on light, chalk on dark. */
    INK("ink", 400, 800, ::speedLines),

    /** A jack-o'-lantern. */
    PUMPKIN("pumpkin", 200, 400, { c, _ -> lantern(c) }),

    /** Shapes seen twice, in red and in blue. */
    ANAGLYPH("anaglyph", 400, 800, { c, _ -> shapes(c) });

    /** Draws it on its own canvas, for the [dark] or the light mode. */
    fun draw(canvas: Canvas, dark: Boolean) {
        val save = canvas.save()
        canvas.clipRect(0f, 0f, width.toFloat(), height.toFloat())
        figure(canvas, dark)
        canvas.restoreToCount(save)
    }

    companion object {
        fun of(id: String): BackgroundArt? = entries.firstOrNull { it.id == id }
    }
}

private fun fill(rgb: Int, alpha: Int = 0xFF) = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = (alpha shl 24) or rgb }

private fun path(data: String): Path = PathParser.createPathFromPathData(data)

// ---------------------------------------------------------------- textures

/** Center x and y, radius and turn in degrees of each sparkle; their two colors alternate. */
private val SPARKLES = intArrayOf(
    370, 318, 10, -15, 34, 428, 6, 15, 232, 720, 10, 0, 22, 348, 8, 0, 99, 440, 6, 15, 327, 104, 6, -15, 250, 465, 8, 15, 230, 319, 6, 0,
    26, 681, 8, 15, 169, 432, 10, -15, 130, 643, 16, 15, 48, 456, 8, 15, 225, 494, 6, 0, 268, 344, 12, 0, 187, 730, 10, 0, 210, 693, 10, 0,
    182, 482, 22, -15, 52, 336, 6, 0, 27, 530, 12, 15, 220, 614, 30, 0, 137, 544, 30, -15, 332, 750, 6, 0, 274, 62, 12, -15, 272, 511, 22, 15,
    315, 237, 22, 0, 346, 281, 12, 0, 34, 608, 12, -15, 292, 320, 8, 0, 199, 153, 30, -15, 170, 293, 22, 0, 372, 129, 12, -15, 66, 524, 8, 15,
    117, 124, 10, 0, 273, 412, 8, -15, 350, 617, 12, -15, 162, 92, 12, -15, 35, 16, 16, 0, 214, 752, 8, 0, 239, 380, 10, 0, 335, 789, 6, 0,
    193, 254, 12, 0, 47, 277, 8, 0, 192, 550, 10, -15, 24, 746, 16, 0, 329, 548, 22, -15, 303, 425, 10, 15, 96, 207, 30, 0, 290, 188, 12, 0,
)

private fun sparkles(canvas: Canvas) {
    val paints = listOf(fill(0x2A9D8F), fill(0xC8B6FF))
    // Four quarter circles, bent inward, around a square's corners.
    val sparkle = Path().apply {
        moveTo(0f, -1f)
        for ((x, y, start) in listOf(Triple(0f, -2f, 180f), Triple(0f, 0f, 270f), Triple(-2f, 0f, 0f), Triple(-2f, -2f, 90f))) {
            arcTo(RectF(x, y, x + 2, y + 2), start, -90f)
        }
        close()
    }
    for (i in SPARKLES.indices step 4) {
        val save = canvas.save()
        canvas.translate(SPARKLES[i].toFloat(), SPARKLES[i + 1].toFloat())
        canvas.rotate(SPARKLES[i + 3].toFloat())
        canvas.scale(SPARKLES[i + 2].toFloat(), SPARKLES[i + 2].toFloat())
        canvas.drawPath(sparkle, paints[i / 4 % 2])
        canvas.restoreToCount(save)
    }
}

private fun halftone(canvas: Canvas) {
    val paint = fill(0x8C6A4A)
    // A square screen of dots 18 apart, turned 45 degrees, thinning out toward the bottom right.
    val step = 18 / sqrt(2.0)
    for (row in -32..32) for (column in -17..17) {
        if ((row + column) % 2 != 0) continue
        val x = 200 + column * step
        val y = 400 + row * step
        val along = ((x / 400 + y / 800) / 2).coerceIn(0.0, 1.0)
        val radius = 8.64 * (1 - along).pow(1.6)
        if (radius >= 0.6) canvas.drawCircle(x.toFloat(), y.toFloat(), radius.toFloat(), paint)
    }
}

/** Direction in tenths of a degree, distance of the point from the middle, and width at [LINE_END] of each speed line. */
private val LINES = intArrayOf(
    -1754, 95, 14, -1742, 158, 14, -1713, 187, 6, -1710, 108, 10, -1657, 251, 14, -1546, 143, 14, -1516, 207, 6, -1496, 114, 4, -1456, 157, 10, -1446, 103, 4,
    -1441, 222, 8, -1427, 162, 4, -1421, 95, 4, -1408, 104, 4, -1388, 138, 6, -1388, 219, 10, -1376, 247, 6, -1357, 231, 4, -1332, 201, 8, -1300, 179, 14,
    -1289, 107, 6, -1246, 195, 6, -1216, 154, 4, -1215, 168, 8, -1203, 124, 10, -1077, 254, 4, -1072, 256, 4, -1055, 92, 10, -1052, 144, 6, -1040, 252, 8,
    -1021, 233, 14, -1001, 229, 4, -970, 144, 4, -904, 102, 10, -882, 181, 4, -871, 110, 6, -841, 158, 8, -797, 136, 4, -792, 202, 10, -745, 106, 8,
    -744, 246, 8, -732, 251, 10, -731, 120, 14, -707, 218, 6, -656, 132, 6, -641, 109, 10, -634, 133, 4, -604, 113, 10, -576, 207, 10, -544, 209, 6,
    -492, 187, 14, -488, 256, 14, -464, 161, 4, -431, 155, 14, -359, 215, 6, -285, 126, 6, -285, 226, 10, -275, 171, 8, -150, 206, 6, -82, 181, 8,
    -70, 202, 14, -58, 110, 4, -24, 240, 8, 56, 153, 14, 69, 113, 10, 214, 122, 6, 237, 182, 10, 267, 126, 6, 271, 183, 4, 302, 218, 4,
    306, 170, 4, 314, 249, 10, 332, 113, 10, 393, 177, 8, 439, 106, 6, 455, 171, 14, 468, 167, 4, 510, 182, 4, 516, 194, 14, 571, 197, 14,
    611, 244, 10, 645, 136, 8, 658, 116, 6, 665, 177, 14, 674, 259, 14, 678, 176, 6, 684, 221, 8, 699, 129, 8, 708, 252, 10, 750, 235, 14,
    768, 134, 14, 768, 243, 4, 769, 248, 4, 829, 209, 10, 841, 140, 4, 855, 114, 4, 858, 210, 8, 921, 92, 8, 923, 204, 14, 943, 212, 4,
    969, 170, 6, 991, 126, 10, 1001, 193, 8, 1015, 180, 6, 1056, 120, 4, 1095, 240, 6, 1117, 105, 4, 1120, 93, 10, 1159, 150, 14, 1175, 257, 4,
    1184, 140, 4, 1206, 224, 6, 1223, 243, 10, 1231, 162, 8, 1255, 104, 10, 1356, 187, 14, 1377, 178, 8, 1391, 253, 4, 1398, 215, 14, 1464, 184, 4,
    1480, 109, 4, 1509, 155, 10, 1511, 186, 6, 1515, 126, 8, 1515, 244, 10, 1544, 96, 14, 1582, 185, 14, 1586, 233, 14, 1605, 100, 6, 1627, 235, 6,
    1629, 103, 4, 1629, 185, 10, 1632, 253, 10, 1648, 169, 14, 1692, 257, 10, 1694, 260, 14, 1755, 95, 4, 1787, 232, 4, 1794, 131, 10, 1796, 175, 14,
)

/** How far from the middle the speed lines reach: past every corner. */
private const val LINE_END = 1150.0

private fun speedLines(canvas: Canvas, dark: Boolean) {
    val lines = Path()
    for (i in LINES.indices step 3) {
        val a = Math.toRadians(LINES[i] / 10.0)
        fun point(along: Double, aside: Double) =
            (200 + along * cos(a) - aside * sin(a)).toFloat() to (400 + along * sin(a) + aside * cos(a)).toFloat()
        val half = LINES[i + 2] / 2.0
        point(LINES[i + 1].toDouble(), 0.0).let { (x, y) -> lines.moveTo(x, y) }
        point(LINE_END, half).let { (x, y) -> lines.lineTo(x, y) }
        point(LINE_END, -half).let { (x, y) -> lines.lineTo(x, y) }
        lines.close()
    }
    canvas.drawPath(lines, fill(if (dark) 0xE6E6E6 else 0x1A1A1A))
}

/** Center x and y, corners, distance of the corners from the center, turn in degrees, and how far apart the two colors lie, of each shape. */
private val SHAPES = arrayOf(
    doubleArrayOf(80.0, 90.0, 3.0, 60.1, -90.0, 26.4),
    doubleArrayOf(270.0, 70.0, 4.0, 67.9, -115.0, 21.1),
    doubleArrayOf(330.0, 230.0, 3.0, 45.1, 90.0, 19.8),
    doubleArrayOf(100.0, 270.0, 4.0, 96.2, -135.0, 30.0),
    doubleArrayOf(230.0, 340.0, 3.0, 55.1, -60.0, 24.2),
    doubleArrayOf(60.0, 440.0, 4.0, 50.9, -90.0, 15.8),
    doubleArrayOf(190.0, 500.0, 3.0, 40.1, -90.0, 17.6),
    doubleArrayOf(320.0, 470.0, 4.0, 77.8, -125.0, 24.2),
    doubleArrayOf(90.0, 600.0, 3.0, 50.1, 90.0, 22.0),
    doubleArrayOf(240.0, 650.0, 4.0, 87.7, -105.0, 27.2),
    doubleArrayOf(350.0, 720.0, 3.0, 38.1, -90.1, 16.7),
    doubleArrayOf(110.0, 740.0, 4.0, 42.4, -135.0, 13.2),
    doubleArrayOf(200.0, 190.0, 3.0, 34.1, -90.0, 15.0),
)

private fun shapes(canvas: Canvas) {
    val paints = listOf(-0.5 to fill(0xFF6B6B, 0xBF), 0.5 to fill(0x5DADE2, 0xBF))
    for ((cx, cy, corners, radius, turn, apart) in SHAPES) for ((side, paint) in paints) {
        val shape = Path()
        for (corner in 0 until corners.toInt()) {
            val a = Math.toRadians(turn + corner * 360.0 / corners)
            val x = (cx + side * apart + radius * cos(a)).toFloat()
            val y = (cy + radius * sin(a)).toFloat()
            if (corner == 0) shape.moveTo(x, y) else shape.lineTo(x, y)
        }
        shape.close()
        canvas.drawPath(shape, paint)
    }
}

private operator fun DoubleArray.component6() = this[5]

// ---------------------------------------------------------------- figures

private const val BURST =
    "M49.96,31.13L57.47,35.28L64.73,30.92L67.9,43.43L76.43,44.35L70.3,53.78L76.58,61.89L66.57,63.19L65.09,76.16L56.8,73.5" +
        "L51.82,79.36L44.58,70.05L32.21,76.12L39.16,59.62L30.23,52.54L40.53,48.12L36.86,38.19L46.38,38.58Z"

private fun burst(canvas: Canvas) {
    canvas.translate(0f, 54f)
    val outline = path(BURST)
    val ink = fill(0x111111)
    val save = canvas.save()
    canvas.clipPath(outline)
    canvas.drawPath(outline, fill(0xE8231B))
    canvas.translate(3.81f, 1.78f)
    canvas.drawPath(outline, fill(0xFFCC00))
    canvas.restoreToCount(save)
    // The rays around it, its outline, and the exclamation mark.
    canvas.drawPath(
        path(
            "M58.52,30.9L62.81,23.59L57.31,22.51ZM70.2,39.54L78.03,36.31L74.3,32.13ZM74.76,52.76L82.91,55.08L82.58,49.49Z" +
                "M70.78,65.9L75.69,72.81L78.93,68.24ZM59.96,77.97L59.17,86.41L64.61,85.06ZM45.48,33.23L45.04,24.76L39.86,26.89Z"
        ), ink
    )
    canvas.drawPath(outline, fill(0x111111).apply { style = Paint.Style.STROKE; strokeWidth = 3f; strokeJoin = Paint.Join.MITER; strokeMiter = 6f })
    canvas.drawPath(path("M32.21,76.12L32.87,77.47L29.27,79.23L30.83,75.54Z"), ink)
    canvas.drawPath(path("M50.31,37.31L62.43,39.02L55.86,60.07L50.81,59.36Z"), ink)
    canvas.drawCircle(52.27f, 67.29f, 4.59f, ink)
}

private fun lantern(canvas: Canvas) {
    canvas.translate(0f, 100f)
    canvas.drawPath(path("M92 72C90 56 94 38 106 24C116 28 114 48 110 72Z"), fill(0x4F9D4F))
    // The pumpkin, its eyes, nose and mouth cut out.
    val head = path(
        "M100 62C112 54 128 56 134 66C146 58 164 64 170 80C184 92 184 132 170 152C164 170 146 178 134 170C128 180 112 182 100 174" +
            "C88 182 72 180 66 170C54 178 36 170 30 152C16 132 16 92 30 80C36 64 54 58 66 66C72 56 88 54 100 62Z " +
            "M52 90L64 72L88 100ZM148 90L136 72L112 100ZM100 100L91 118L109 118Z " +
            "M42 110L64 124L72 142L82 126L118 126L128 142L136 124L158 110L150 152L140 142L126 158L112 144L100 158L88 144L74 158L60 142L48 152Z"
    ).apply { fillType = Path.FillType.EVEN_ODD }
    canvas.drawPath(head, fill(0xF28C28))
    val ribs = path("M54 66C32 96 32 142 54 169M146 66C168 96 168 142 146 169M100 62C98 66 98 70 100 74")
    canvas.drawPath(ribs, fill(0xD97A1E).apply { style = Paint.Style.STROKE; strokeWidth = 4f; strokeCap = Paint.Cap.ROUND })
}

/** Center x and y of each seed. */
private val SEEDS = intArrayOf(70, 80, 100, 80, 130, 80, 55, 100, 85, 97, 115, 97, 145, 100, 70, 120, 100, 118, 130, 120, 85, 140, 115, 140, 100, 160)

private fun strawberry(canvas: Canvas) {
    canvas.translate(0f, 100f)
    canvas.drawPath(path("M100 186C62 166 30 128 30 90C30 62 52 48 100 54C148 48 170 62 170 90C170 128 138 166 100 186Z"), fill(0xF06292))
    val green = fill(0xAED581)
    fun oval(cx: Float, cy: Float, rx: Float, ry: Float) = canvas.drawOval(RectF(cx - rx, cy - ry, cx + rx, cy + ry), green)
    for (turn in -100..100 step 40) {
        val save = canvas.save()
        canvas.rotate(turn.toFloat(), 100f, 54f)
        oval(100f, 30f, 7f, 22f)
        canvas.restoreToCount(save)
    }
    oval(100f, 62f, 6f, 11f)
    canvas.drawRoundRect(RectF(97f, 22f, 103f, 52f), 3f, 3f, green)
    for (i in SEEDS.indices step 2) oval(SEEDS[i].toFloat(), SEEDS[i + 1].toFloat(), 3f, 4.5f)
}
