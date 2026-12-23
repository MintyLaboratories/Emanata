package minty.emanata.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.Drawable
import androidx.core.graphics.ColorUtils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import minty.emanata.theme.BackgroundAdjust
import minty.emanata.theme.BackgroundFit
import minty.emanata.theme.BackgroundPlacement
import minty.emanata.theme.BackgroundRenderer
import minty.emanata.theme.BackgroundVeil
import minty.emanata.theme.ThemeBackground
import minty.emanata.util.AppDispatchers
import java.lang.ref.SoftReference

/**
 * A theme's background ([ThemeBackground]) over the [base] color, filling its bounds. The image is made
 * off the main thread in [scope], a bitmap of the bounds' size, and shows once it is there; its opacity
 * changes without making it again. While moved by hand ([hold]) it is drawn from one softer copy.
 */
class BackgroundDrawable(
    val base: Int,
    private val dark: Boolean,
    private val renderer: BackgroundRenderer,
    private val scope: CoroutineScope,
) : Drawable() {
    /** What a bitmap was made for: all but the opacity. */
    private data class Made(val background: ThemeBackground, val dark: Boolean, val width: Int, val height: Int)

    private val paint = Paint()
    private var shown: Bitmap? = null
    private var shownFor: Made? = null

    /** What [job] makes, unless it makes [held]. */
    private var making: Made? = null
    private var held: BackgroundRenderer.Piece? = null
    private var holding = false

    /** The rendering under way; tests wait for it. */
    internal var job: Job? = null
        private set

    /** Called when another image shows, or none as it could not be made; also while drawing. */
    var onShown: () -> Unit = {}

    /** The image to show; null for the plain [base] color. Set again, one that could not be made is tried again. */
    var background: ThemeBackground? = null
        set(value) {
            val changed = field != value
            field = value
            paint.alpha = BackgroundVeil.imageAlpha(value?.opacity ?: 0)
            request()
            if (changed) invalidateSelf()
        }

    private fun wanted(): Made? = background?.takeIf { it.opacity > 0 && !bounds.isEmpty }
        ?.let { Made(it.copy(opacity = 100), dark, bounds.width(), bounds.height()) }

    override fun onBoundsChange(bounds: Rect) = request()

    private fun request() {
        val made = wanted()
        if (made == null) {
            job?.cancel()
            shown = null
            shownFor = null
            held = null
            return
        }
        if (holding) return
        if (made == making && job?.isActive == true) return
        job?.cancel()
        if (made == shownFor) {
            held = null
            return
        }
        making = made
        last?.get()?.takeIf { it.first == made }?.let { return show(made, it.second) }
        job = scope.launch {
            val bitmap = withContext(AppDispatchers.io) { renderer.render(made.background, made.dark, made.width, made.height) }
            if (bitmap != null) last = SoftReference(made to bitmap)
            show(made, bitmap)
        }
    }

    private fun show(made: Made, bitmap: Bitmap?) {
        shown = bitmap
        shownFor = made.takeIf { bitmap != null }
        held = null
        invalidateSelf()
        onShown()
    }

    /** Draws the image from one copy of all of it until [release], so it can follow a gesture ([moved]). */
    fun hold() {
        val image = background?.image ?: return
        holding = true
        job?.cancel()
        making = null
        job = scope.launch {
            val piece = withContext(AppDispatchers.io) { renderer.piece(image, dark) } ?: return@launch
            held = piece
            invalidateSelf()
        }
    }

    /** Back to the image at its full sharpness; the soft copy stays until that is made. */
    fun release() {
        holding = false
        job?.cancel()
        request()
        invalidateSelf()
    }

    /** The adjustment of the held image after a gesture ([BackgroundPlacement.moved]), from [from]; null while none is held. */
    fun moved(from: BackgroundAdjust, focusX: Float, focusY: Float, panX: Float, panY: Float, zoom: Float, turn: Float): BackgroundAdjust? {
        val b = background ?: return null
        val piece = held?.takeUnless { bounds.isEmpty } ?: return null
        return BackgroundPlacement.moved(
            b.copy(adjust = from), piece.width.toDouble(), piece.height.toDouble(), bounds.width(), bounds.height(), renderer.unit(b.image),
            focusX.toDouble(), focusY.toDouble(), panX.toDouble(), panY.toDouble(), zoom.toDouble(), turn.toDouble()
        )
    }

    /** The image made for the bounds as they are; one made for others would show out of place. */
    private fun fitting(): Bitmap? = shown?.takeIf { it.width == bounds.width() && it.height == bounds.height() }

    /** Colors spread evenly over [area] of the bounds; [base] alone while no image shows. */
    fun colorsIn(area: Rect): List<Int> {
        val bitmap = fitting() ?: return listOf(base)
        fun at(from: Int, size: Int, i: Int, end: Int) = (from + (2 * i + 1) * size / (2 * SPREAD)).coerceIn(0, end - 1)
        return List(SPREAD * SPREAD) {
            val pixel = bitmap.getPixel(
                at(area.left - bounds.left, area.width(), it % SPREAD, bitmap.width), at(area.top - bounds.top, area.height(), it / SPREAD, bitmap.height)
            )
            ColorUtils.compositeColors(ColorUtils.setAlphaComponent(pixel, Color.alpha(pixel) * paint.alpha / 255), base)
        }
    }

    override fun draw(canvas: Canvas) {
        val b = background
        val piece = held
        val save = canvas.save()
        canvas.clipRect(bounds)
        canvas.drawColor(base)
        canvas.translate(bounds.left.toFloat(), bounds.top.toFloat())
        if (b != null && piece != null) {
            val place = BackgroundPlacement.of(b, piece.width.toDouble(), piece.height.toDouble(), bounds.width(), bounds.height(), renderer.unit(b.image))
            BackgroundRenderer.draw(canvas, piece.bitmap, piece.width, piece.height, place, b.fit == BackgroundFit.TILE, bounds.width(), bounds.height(), paint)
        } else {
            fitting()?.let { canvas.drawBitmap(it, 0f, 0f, paint) }
        }
        canvas.restoreToCount(save)
    }

    override fun setAlpha(alpha: Int) = Unit
    override fun setColorFilter(colorFilter: ColorFilter?) = Unit

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.OPAQUE

    companion object {
        /** How many colors [colorsIn] takes along each side. */
        private const val SPREAD = 12

        /** The last screenful made: a screen made again (a new mode, a new theme and back) shows it at once. */
        private var last: SoftReference<Pair<Made, Bitmap>>? = null
    }
}
