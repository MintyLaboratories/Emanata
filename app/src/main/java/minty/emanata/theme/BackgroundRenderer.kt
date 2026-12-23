package minty.emanata.theme

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.util.Log
import androidx.core.graphics.createBitmap
import minty.emanata.reader.Box
import minty.emanata.reader.Decoders
import minty.emanata.reader.Fit
import minty.emanata.reader.Target
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Makes theme background images into bitmaps: a screenful of one ([render]), and one whole to move by hand ([piece]). Blocking. */
class BackgroundRenderer(private val images: BackgroundImages, private val density: Double) {
    constructor(context: Context) : this(BackgroundImages(context), context.resources.displayMetrics.density.toDouble())

    /** A whole image as [bitmap], [width] x [height] in its own pixels. */
    class Piece(val bitmap: Bitmap, val width: Int, val height: Int)

    /** The screen pixels one pixel of [image] takes at its original size. */
    fun unit(image: BackgroundImage): Double = if (image is BackgroundImage.Art) density else 1.0

    /** `[width, height]` of [image]; null when its copy is gone or unreadable. */
    fun size(image: BackgroundImage): IntArray? = when (image) {
        is BackgroundImage.Art -> intArrayOf(image.art.width, image.art.height)
        is BackgroundImage.File -> images.file(image.name)?.let(Decoders::size)
    }

    /** [image] whole, at most [maxSide] pixels a side; null when it cannot be read. */
    fun piece(image: BackgroundImage, dark: Boolean, maxSide: Int = PIECE_SIDE): Piece? = attempt {
        val (w, h) = size(image) ?: return null
        val scale = if (image is BackgroundImage.Art) maxSide / maxOf(w, h).toDouble() else minOf(1.0, maxSide / maxOf(w, h).toDouble())
        Piece(whole(image, dark, w, h, scale), w, h)
    }

    /** [background] as it lies on a [viewW] x [viewH] screen, at full opacity; null when it cannot be read. */
    fun render(background: ThemeBackground, dark: Boolean, viewW: Int, viewH: Int): Bitmap? = attempt {
        val image = background.image
        val (w, h) = size(image) ?: return null
        val place = BackgroundPlacement.of(background, w.toDouble(), h.toDouble(), viewW, viewH, unit(image))
        val out = createBitmap(viewW, viewH)
        val canvas = Canvas(out)
        when {
            background.fit == BackgroundFit.TILE -> {
                // One tile at its exact size, unless that is past what a tile needs.
                val scale = minOf(place.scale, sqrt(MAX_TILE_PIXELS / (w.toDouble() * h)))
                val tile = whole(image, dark, w, h, scale)
                draw(canvas, tile, w, h, place, tiled = true, viewW, viewH, Paint())
                tile.recycle()
            }
            image is BackgroundImage.Art -> {
                canvas.concat(matrix(place, w, h, 1.0, 1.0))
                image.art.draw(canvas, dark)
            }
            else -> place.visible(w, h, viewW, viewH)?.let { part -> drawPart(canvas, image, part, w, h, place, viewW, viewH) }
        }
        out
    }

    /** The [part] of a kept picture that shows, resampled straight to its size on the screen. */
    private fun drawPart(canvas: Canvas, image: BackgroundImage, part: IntArray, w: Int, h: Int, place: BackgroundPlacement, viewW: Int, viewH: Int) {
        val file = images.file((image as BackgroundImage.File).name) ?: return
        val upright = BackgroundPlacement.upright(place.angle)
        val to = RectF(
            ((part[0] - w / 2.0) * place.scale).toFloat(), ((part[1] - h / 2.0) * place.scale).toFloat(),
            ((part[2] - w / 2.0) * place.scale).toFloat(), ((part[3] - h / 2.0) * place.scale).toFloat()
        )
        if (upright) {
            // On whole pixels, so drawing it does not resample it again.
            to.offset(place.cx.toFloat(), place.cy.toFloat())
            to.set(to.left.roundToInt().toFloat(), to.top.roundToInt().toFloat(), to.right.roundToInt().toFloat(), to.bottom.roundToInt().toFloat())
        }
        // Enlarged past the screen (a few pixels zoomed in on), the rest of the way is left to the canvas.
        val pixels = to.width().toDouble() * to.height()
        val shrink = minOf(1.0, sqrt(MAX_PART_SCREENS * viewW * viewH / pixels))
        val outW = (to.width() * shrink).roundToInt().coerceAtLeast(1)
        val outH = (to.height() * shrink).roundToInt().coerceAtLeast(1)
        val box = Box(part[0] / w.toDouble(), part[1] / h.toDouble(), part[2] / w.toDouble(), part[3] / h.toDouble())
        val bitmap = Decoders.decode(file, Target(outW, outH, Fit.STRETCH, linear = true, box = box))
        if (!upright) {
            canvas.translate(place.cx.toFloat(), place.cy.toFloat())
            canvas.rotate(place.angle.toFloat())
        }
        canvas.drawBitmap(bitmap, null, to, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
        bitmap.recycle()
    }

    /** All of [image], [w] x [h] pixels, at [scale]. */
    private fun whole(image: BackgroundImage, dark: Boolean, w: Int, h: Int, scale: Double): Bitmap {
        val outW = (w * scale).roundToInt().coerceAtLeast(1)
        val outH = (h * scale).roundToInt().coerceAtLeast(1)
        return when (image) {
            is BackgroundImage.Art -> createBitmap(outW, outH).also { bitmap ->
                val canvas = Canvas(bitmap)
                canvas.scale(outW / w.toFloat(), outH / h.toFloat())
                image.art.draw(canvas, dark)
            }
            is BackgroundImage.File -> Decoders.decode(images.file(image.name)!!, Target(outW, outH, Fit.STRETCH, linear = true))
        }
    }

    private inline fun <T> attempt(block: () -> T?): T? = try {
        block()
    } catch (e: Exception) {
        Log.w(TAG, "Background not drawn", e)
        null
    } catch (e: OutOfMemoryError) {
        Log.w(TAG, "Background not drawn", e)
        null
    }

    companion object {
        private const val TAG = "BackgroundRenderer"

        /** Longest side of an image moved by hand, soft until let go. */
        const val PIECE_SIDE = 2048
        private const val MAX_TILE_PIXELS = 16_000_000.0

        /** The most a part is resampled to, in screenfuls. */
        private const val MAX_PART_SCREENS = 2.0

        /** From a bitmap of an image's [w] x [h] pixels, its axes stretched by [sx] and [sy], to the screen. */
        private fun matrix(place: BackgroundPlacement, w: Int, h: Int, sx: Double, sy: Double) = Matrix().apply {
            setScale((1 / sx).toFloat(), (1 / sy).toFloat())
            postTranslate(-w / 2f, -h / 2f)
            postScale(place.scale.toFloat(), place.scale.toFloat())
            postRotate(place.angle.toFloat())
            postTranslate(place.cx.toFloat(), place.cy.toFloat())
        }

        /** Moves a [matrix] that keeps the size onto whole pixels, so drawing with it does not blur. */
        private fun onPixels(matrix: Matrix) {
            val v = FloatArray(9).also(matrix::getValues)
            if (abs(v[Matrix.MSCALE_X] - 1) > 1e-4 || abs(v[Matrix.MSCALE_Y] - 1) > 1e-4) return
            v[Matrix.MTRANS_X] = v[Matrix.MTRANS_X].roundToInt().toFloat()
            v[Matrix.MTRANS_Y] = v[Matrix.MTRANS_Y].roundToInt().toFloat()
            matrix.setValues(v)
        }

        /** Draws [bitmap], a whole [w] x [h] image, at [place], repeated over the screen when [tiled]. */
        fun draw(canvas: Canvas, bitmap: Bitmap, w: Int, h: Int, place: BackgroundPlacement, tiled: Boolean, viewW: Int, viewH: Int, paint: Paint) {
            val matrix = matrix(place, w, h, bitmap.width / w.toDouble(), bitmap.height / h.toDouble())
            if (BackgroundPlacement.upright(place.angle)) onPixels(matrix)
            paint.isFilterBitmap = true
            if (!tiled) return canvas.drawBitmap(bitmap, matrix, paint)
            paint.shader = BitmapShader(bitmap, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT).apply { setLocalMatrix(matrix) }
            canvas.drawRect(0f, 0f, viewW.toFloat(), viewH.toFloat(), paint)
            paint.shader = null
        }
    }
}
