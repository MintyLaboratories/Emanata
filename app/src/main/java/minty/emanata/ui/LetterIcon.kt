package minty.emanata.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import minty.emanata.theme.UiFont
import java.util.Locale
import kotlin.math.min

/**
 * A round icon holding [name]'s first letter or digit in white, on a color the name picks: a
 * search site with no icon of its own.
 */
class LetterIcon(context: Context, name: String) : Drawable() {
    val letter: String = name.trim().firstOrNull { it.isLetterOrDigit() }?.toString()?.uppercase(Locale.getDefault()) ?: "?"
    private val size = (SIZE_DP * context.resources.displayMetrics.density).toInt()
    private val circle = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = PALETTE[Math.floorMod(name.trim().lowercase(Locale.ROOT).hashCode(), PALETTE.size)] }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        textAlign = Paint.Align.CENTER
        typeface = UiFont.typeface(context, bold = true)
    }

    /** The circle's color. */
    val color: Int get() = circle.color

    override fun getIntrinsicWidth() = size

    override fun getIntrinsicHeight() = size

    override fun draw(canvas: Canvas) {
        val b = bounds
        val r = min(b.width(), b.height()) / 2f
        canvas.drawCircle(b.exactCenterX(), b.exactCenterY(), r, circle)
        text.textSize = r * 1.1f
        canvas.drawText(letter, b.exactCenterX(), b.exactCenterY() - (text.descent() + text.ascent()) / 2, text)
    }

    override fun setAlpha(alpha: Int) {
        circle.alpha = alpha
        text.alpha = alpha
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        circle.colorFilter = colorFilter
        text.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT

    private companion object {
        const val SIZE_DP = 24

        /** Dark enough for white letters (contrast at least 4.5:1). */
        val PALETTE = intArrayOf(
            0xFF303F9F.toInt(), 0xFF00796B.toInt(), 0xFF7B1FA2.toInt(), 0xFFC2185B.toInt(),
            0xFF6D4C41.toInt(), 0xFF455A64.toInt(), 0xFF2E7D32.toInt(), 0xFFBF360C.toInt()
        )
    }
}
