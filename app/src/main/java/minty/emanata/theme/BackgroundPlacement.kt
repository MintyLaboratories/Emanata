package minty.emanata.theme

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin

/** Where an image lies on the screen, in pixels: its center ([cx], [cy]), its [scale], and its turn ([angle], degrees clockwise). */
data class BackgroundPlacement(val cx: Double, val cy: Double, val scale: Double, val angle: Double) {

    /**
     * The part of a [w] x [h] image that shows on a [viewW] x [viewH] screen, in image pixels as
     * `[left, top, right, bottom]` widened to whole ones; null when none does.
     */
    fun visible(w: Int, h: Int, viewW: Int, viewH: Int): IntArray? {
        val a = Math.toRadians(-angle)
        val xs = ArrayList<Double>(4)
        val ys = ArrayList<Double>(4)
        for (x in listOf(0.0, viewW.toDouble())) for (y in listOf(0.0, viewH.toDouble())) {
            val dx = x - cx
            val dy = y - cy
            xs += (dx * cos(a) - dy * sin(a)) / scale + w / 2.0
            ys += (dx * sin(a) + dy * cos(a)) / scale + h / 2.0
        }
        val left = floor(xs.min() + EPSILON).coerceIn(0.0, w.toDouble()).toInt()
        val top = floor(ys.min() + EPSILON).coerceIn(0.0, h.toDouble()).toInt()
        val right = ceil(xs.max() - EPSILON).coerceIn(0.0, w.toDouble()).toInt()
        val bottom = ceil(ys.max() - EPSILON).coerceIn(0.0, h.toDouble()).toInt()
        return if (right > left && bottom > top) intArrayOf(left, top, right, bottom) else null
    }

    companion object {
        /** Rounding error that must not widen [visible] by a pixel. */
        private const val EPSILON = 1e-6

        /** [background]'s place on a [viewW] x [viewH] screen, its image [w] x [h]; [unit] is the screen pixels an image pixel takes at original size. */
        fun of(background: ThemeBackground, w: Double, h: Double, viewW: Int, viewH: Int, unit: Double): BackgroundPlacement {
            val fitted = when (background.fit) {
                BackgroundFit.FILL -> maxOf(viewW / w, viewH / h)
                BackgroundFit.FIT -> minOf(viewW / w, viewH / h)
                BackgroundFit.ORIGINAL, BackgroundFit.TILE -> unit
            }
            val adjust = background.adjust
            return BackgroundPlacement(
                (viewW - w * fitted) * background.anchor.x + w * fitted / 2 + adjust.dx * viewW,
                (viewH - h * fitted) * background.anchor.y + h * fitted / 2 + adjust.dy * viewH,
                fitted * adjust.scale,
                adjust.angle,
            )
        }

        /**
         * [background]'s adjustment after a gesture: the image zoomed by [zoom] and turned by [turn] degrees
         * around the screen point ([focusX], [focusY]), then moved by ([panX], [panY]) pixels.
         */
        fun moved(
            background: ThemeBackground, w: Double, h: Double, viewW: Int, viewH: Int, unit: Double,
            focusX: Double, focusY: Double, panX: Double, panY: Double, zoom: Double, turn: Double,
        ): BackgroundAdjust {
            val old = background.adjust
            val now = of(background, w, h, viewW, viewH, unit)
            val scale = (old.scale * zoom).coerceIn(BackgroundAdjust.MIN_SCALE, BackgroundAdjust.MAX_SCALE)
            val zoomed = scale / old.scale
            val a = Math.toRadians(turn)
            val x = (now.cx - focusX) * zoomed
            val y = (now.cy - focusY) * zoomed
            val cx = focusX + x * cos(a) - y * sin(a) + panX
            val cy = focusY + x * sin(a) + y * cos(a) + panY
            return BackgroundAdjust(old.dx + (cx - now.cx) / viewW, old.dy + (cy - now.cy) / viewH, scale, old.angle + turn).bounded()
        }

        /** True when [angle] leaves pixels on pixels. */
        internal fun upright(angle: Double) = abs(angle) < 1e-9
    }
}
