package minty.emanata.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.util.Log
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.AnimationUtils
import android.widget.OverScroller
import androidx.appcompat.widget.AppCompatImageView
import minty.emanata.reader.BitmapUtils
import minty.emanata.reader.Filters
import minty.emanata.reader.Look
import minty.emanata.reader.NativeResampler
import minty.emanata.reader.Rcas
import minty.emanata.reader.Region
import minty.emanata.reader.ScaleFilter
import minty.emanata.reader.Scaling
import minty.emanata.reader.Target
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * Image view with pinch-to-zoom, panning, double-tap zoom and configurable fit modes.
 * Uses [ScaleType.MATRIX] and manipulates the image matrix directly; at 1:1 the
 * bitmap is drawn unfiltered on whole pixels ([applyMatrix]); enlarged through
 * [zoomScaling]'s filter on the GPU ([PageShader], API 33+); shrunk, or below API 33,
 * bilinear.
 * A zoom that settles is re-rendered from the full-detail page ([DetailSource]). A page
 * whose bitmap is a stand-in smaller than the page drawn ([DetailSource.bands]) is drawn in
 * bands at the scale it fits at, rendered from its full detail around what shows
 * ([updateBands]), so it is sharp at rest without one bitmap the size of the page.
 * A [look] beyond a plain color matrix runs in the same GPU pass, at every scale.
 *
 * [onTap] receives the tap position as fractions of the view's width and height, for
 * tap zones. [verticalDrag] receives drags locked to the vertical axis while the
 * image cannot pan (the brightness gesture), started on the image itself outside the
 * system's gesture areas ([BrightnessStart]); a drag locked horizontally goes to the
 * parent, to turn the page. With [flingEnabled] a pan keeps gliding after the finger
 * lifts, slowing down, and stops at the page's edges.
 *
 * Two views laid over each other can show two pages as one picture ([joinWith]): the
 * left page's view lays out both, side by side at one height, and takes every gesture;
 * the right page's view draws its page where that puts it.
 */
class ZoomImageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyle: Int = 0
) : AppCompatImageView(context, attrs, defStyle) {

    enum class FitMode { SCREEN, WIDTH, HEIGHT, STRETCH }

    private val matrix = Matrix()
    private val drawMatrix = Matrix()
    private val baseMatrix = Matrix()
    var fitMode = FitMode.SCREEN
        private set
    private var minScale = 1f
    private var currentScale = 1f
    private var maxScale = 8f
    private var lastX = 0f
    private var lastY = 0f
    private val values = FloatArray(9)

    /** The view showing the page to the right of this one's, as one picture ([joinWith]). */
    private var follower: ZoomImageView? = null

    /** The view this one's page is laid out by, when it shows the right page of a joined pair. */
    private var leader: ZoomImageView? = null

    var onTap: ((Float, Float) -> Unit)? = null

    /** A finger held still on the page, with no second finger and no drag. */
    var onLongPress: (() -> Unit)? = null
    var verticalDrag: VerticalDrag? = null

    /** A drag the view locked to the vertical axis ([AxisLock]); the parent sees none of it. */
    interface VerticalDrag {
        fun start()

        /** The finger moved [dy] px, down positive. */
        fun move(dy: Float)

        fun end()
    }

    /** The system's gesture areas in the window; the window's insets unless set (tests). */
    internal var gestureEdges: () -> BrightnessStart.Edges = ::windowGestureEdges

    /**
     * Quarter turns the view shows at on screen ([TurnFrame.turn]). Pinches and pans follow
     * the picture as shown; a [verticalDrag] and where it may start follow the device.
     */
    var turn = 0

    /** True while the finger down may start a [verticalDrag] ([BrightnessStart]). */
    private var dragsHere = false
    private val windowAt = IntArray(2)

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private var downX = 0f
    private var downY = 0f
    private var axis = AxisLock.NONE

    /** The finger whose movement drags; another takes over when it lifts. */
    private var activePointer = MotionEvent.INVALID_POINTER_ID

    /** True once a second finger joined the gesture before it locked vertically. */
    private var pinched = false

    /**
     * Double-tap zooms. Off, a tap acts as the finger lifts; on, only once no second tap
     * can follow ([ViewConfiguration.getDoubleTapTimeout] after it went down), except where
     * [tapsAtOnce] says otherwise.
     */
    var doubleTapEnabled = true
        set(value) {
            field = value
            gestureDetector.setOnDoubleTapListener(if (value) gestures else null)
        }

    /**
     * Whether a tap at (x, y), fractions of the view, acts as the finger lifts even with
     * [doubleTapEnabled]: true where a tap turns the page, so double-tap zooms only
     * elsewhere and a quick second tap there is one more tap. Null: none does.
     */
    var tapsAtOnce: ((Float, Float) -> Boolean)? = null

    /** True once this tap acted as the finger lifted: its late confirmation is no tap. */
    private var tappedAtUp = false

    /** True while the second tap of a double tap that began where taps act at once is down. */
    private var secondTapAtOnce = false

    /** A pan flung by the finger glides on, with inertia, until it stops or meets an edge. */
    var flingEnabled = false

    /** True once this gesture panned the page itself: only such a drag flings. */
    var panned = false
        private set

    /** How far this gesture panned the page, back and forth added up, in the view's own axes. */
    private var pannedX = 0f
    private var pannedY = 0f

    /**
     * True once this gesture took a second finger, or panned the page by more than the touch slop up or
     * down the screen ([upright]), or sideways: it is then no swipe that way toward another page or chapter.
     */
    fun pannedAlong(upright: Boolean): Boolean =
        pinched || abs(if (upright) TurnFrame.deviceY(turn, pannedX, pannedY) else TurnFrame.deviceX(turn, pannedX, pannedY)) > touchSlop

    private val scroller = OverScroller(context)

    /** When the glide [scrollPage] started ends, in animation time; 0 while none runs. */
    private var glideEndsAt = 0L

    /** Moves the page to the fling's next position, frame by frame, until it ends. */
    private val flingStep = object : Runnable {
        override fun run() {
            if (!scroller.computeScrollOffset()) return
            matrix.getValues(values)
            matrix.postTranslate(scroller.currX - values[Matrix.MTRANS_X], scroller.currY - values[Matrix.MTRANS_Y])
            clamp()
            applyMatrix()
            if (!scroller.isFinished) postOnAnimation(this)
        }
    }

    /** True while a fling moves the page; for tests. */
    internal val flinging: Boolean get() = !scroller.isFinished

    /**
     * The page's colors. A plain one is the view's color filter; any other runs on the
     * GPU, where it can, with the page's resampling; elsewhere the filter alone applies,
     * an invert as an RGB invert.
     */
    var look: Look = Look.NONE
        set(value) {
            val old = field
            field = value
            if (value.invert != old.invert || !value.matrix.contentEquals(old.matrix)) {
                colorFilter = if (value.invert) Filters.colorFilter(Filters.INVERT) else value.matrix?.let { ColorMatrixColorFilter(it) }
            }
            updateLayer()
            invalidate()
        }

    /** The color laid under a page with see-through parts, over whatever is behind the view; 0 for none. */
    var backing: Int = 0
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    /** The filter, enlarging anti-ringing and sharpening ([Scaling.sharpen]) the GPU zooms with. */
    var zoomScaling: Scaling = Scaling.DEFAULT
        set(value) {
            if (field == value) return
            field = value
            // Shaders are made per filter; the ones held drew with the old one.
            clearShaders(pageShaders)
            clearShaders(detailShaders)
            clearShaders(bandShaders)
            pageShaders.fill(null)
            detailShaders.fill(null)
            bandShaders.fill(null)
            invalidate()
        }

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                stopFling()
                detailSource?.prepare()
                prepareSharpCopy()
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                if (drawable == null) return false
                val newScale = (currentScale * detector.scaleFactor).coerceIn(minScale, maxScale)
                val factor = newScale / currentScale
                currentScale = newScale
                matrix.postScale(factor, factor, detector.focusX, detector.focusY)
                clamp()
                applyMatrix()
                return true
            }
        }
    )

    private val gestures = object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean {
            tappedAtUp = false
            return true
        }

        override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
            if (!flingEnabled || !panned || pinched || scaleDetector.isInProgress) return false
            fling(velocityX, velocityY)
            return true
        }

        // Without double-tap, or where taps act at once, there is no second tap to wait for.
        override fun onSingleTapUp(e: MotionEvent): Boolean {
            if (doubleTapEnabled && !actsAtOnce(e)) return false
            tappedAtUp = true
            tapped(e)
            return true
        }

        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            if (tappedAtUp) {
                tappedAtUp = false
                return true
            }
            tapped(e)
            return true
        }

        override fun onLongPress(e: MotionEvent) {
            val press = onLongPress ?: return
            if (pinched || scaleDetector.isInProgress || axis != AxisLock.NONE) return
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            press()
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (!doubleTapEnabled) return false
            if (actsAtOnce(e)) {
                secondTapAtOnce = true
                return true
            }
            if (currentScale > minScale * 1.1f) {
                zoomTo(minScale, e.x, e.y)
            } else {
                detailSource?.prepare()
                prepareSharpCopy()
                zoomTo(minScale * 3f, e.x, e.y)
            }
            return true
        }

        // The second tap of a quick pair where taps act at once: a tap of its own, as it lifts.
        override fun onDoubleTapEvent(e: MotionEvent): Boolean {
            if (!secondTapAtOnce) return false
            when (e.actionMasked) {
                MotionEvent.ACTION_UP -> {
                    secondTapAtOnce = false
                    if (!pinched && abs(e.x - downX) <= touchSlop && abs(e.y - downY) <= touchSlop) tapped(e)
                }
                MotionEvent.ACTION_CANCEL -> secondTapAtOnce = false
            }
            return true
        }
    }

    private fun actsAtOnce(e: MotionEvent): Boolean {
        val at = tapsAtOnce ?: return false
        return at(if (width > 0) e.x / width.toFloat() else 0.5f, if (height > 0) e.y / height.toFloat() else 0.5f)
    }

    private val gestureDetector = GestureDetector(context, gestures)

    private fun tapped(e: MotionEvent) {
        performClick()
        val x = if (width > 0) e.x / width.toFloat() else 0.5f
        val y = if (height > 0) e.y / height.toFloat() else 0.5f
        onTap?.invoke(x, y)
    }

    init {
        scaleType = ScaleType.MATRIX
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        // Only its height changed, as a column's item takes its page's shape: a zoomed page stays where it shows.
        val kept = if (w == oldw && zoomed && startPlace == null) place() else null
        if (kept == null) {
            fit(fitMode)
            return
        }
        startPlace = kept
        fit(fitMode)
        startPlace = null
    }

    fun setFitMode(mode: FitMode) {
        fitMode = mode
        fit(mode)
    }

    /** True when a page taller than the view starts at its bottom rather than its top, as one turned back to. */
    var startAtBottom = false

    /** True when a page wider than the view starts at its right edge rather than its left, as one read right to left. */
    var startAtRight = false

    /** Where a page narrower than the view sits across it: 0 at its left edge, 1 at its right, 0.5 centered. */
    var alignX = 0.5f
        private set

    /**
     * The box a page fits into at [FitMode.SCREEN] in place of the view's own size, so the
     * two pages of a spread row fit to one height; null fits the view.
     */
    var fitBox: IntArray? = null
        private set

    /** Sets [fitBox] and [alignX], fitting again when either changes. */
    fun setFitGeometry(box: IntArray?, align: Float) {
        if (align == alignX && box.contentEquals(fitBox)) return
        fitBox = box
        alignX = align
        fit()
    }

    /** The fitted scale of a [w] x [h] page in [mode]: into [fitBox] at fit screen when set, else into the view. */
    private fun fitScale(mode: FitMode, w: Float, h: Float): Float {
        val box = fitBox?.takeIf { mode == FitMode.SCREEN }
        return if (box != null) fittedScale(mode, box[0].toFloat(), box[1].toFloat(), w, h)
        else fittedScale(mode, width.toFloat(), height.toFloat(), w, h)
    }

    /** How far a page is zoomed in ([zoom], over its fitted scale) and the point of it, in fractions of the page, at the view's center. */
    internal class Place(val zoom: Float, val x: Float, val y: Float)

    /**
     * The [Place] a page just set shows at instead of its fitted one, as the view it took over
     * from left it; dropped once the page is laid out there, touched or replaced.
     */
    internal var startPlace: Place? = null

    /** Where the page shows now, for a view that takes over from this one; null when it shows whole, and for a follower. */
    internal fun place(): Place? {
        startPlace?.let { return it }
        if (leader != null || fitMode == FitMode.STRETCH || !zoomed && !canPan()) return null
        val w = contentW()
        val h = contentH()
        if (w <= 0f || h <= 0f || width <= 0 || height <= 0) return null
        matrix.getValues(values)
        return Place(
            currentScale / minScale,
            (width / 2f - values[Matrix.MTRANS_X]) / (w * values[Matrix.MSCALE_X]),
            (height / 2f - values[Matrix.MTRANS_Y]) / (h * values[Matrix.MSCALE_Y])
        )
    }

    /** Moves the page, just fitted, to [startPlace]. */
    private fun toStartPlace() {
        val p = startPlace ?: return
        currentScale = (minScale * p.zoom).coerceIn(minScale, maxScale)
        matrix.setScale(currentScale, currentScale)
        matrix.postTranslate(width / 2f - p.x * contentW() * currentScale, height / 2f - p.y * contentH() * currentScale)
        clamp()
    }

    fun fit(mode: FitMode = fitMode) {
        leader?.let {
            it.partnerChanged()
            return
        }
        stopFling()
        val viewW = width.toFloat()
        val viewH = height.toFloat()
        if (viewW <= 0f || viewH <= 0f) return
        val drawableW = contentW()
        val drawableH = contentH()
        if (drawableW <= 0f || drawableH <= 0f) return

        if (mode == FitMode.STRETCH) {
            baseMatrix.reset()
            baseMatrix.postScale(viewW / drawableW, viewH / drawableH)
            matrix.set(baseMatrix)
            currentScale = 1f
            minScale = 1f
            maxScale = 1f
            applyMatrix()
            return
        }

        val scale = fitScale(mode, drawableW, drawableH)
        baseMatrix.reset()
        baseMatrix.postScale(scale, scale)
        val scaledW = drawableW * scale
        val scaledH = drawableH * scale
        // Center what fits; when a page is taller (or wider) than the view start at its
        // top (left) edge so reading begins at the beginning and the rest can be panned to,
        // or at its bottom when [startAtBottom], its right edge when [startAtRight].
        // Whole-pixel offsets, so a page at 1:1 lands on the pixel grid.
        val startX = when {
            scaledW <= viewW -> ((viewW - scaledW) * alignX).roundToInt().toFloat()
            startAtRight -> (viewW - scaledW).roundToInt().toFloat()
            else -> 0f
        }
        val startY = when {
            scaledH <= viewH -> ((viewH - scaledH) / 2f).roundToInt().toFloat()
            startAtBottom -> (viewH - scaledH).roundToInt().toFloat()
            else -> 0f
        }
        baseMatrix.postTranslate(startX, startY)
        matrix.set(baseMatrix)
        currentScale = scale
        minScale = scale
        maxScale = scale * 8f
        toStartPlace()
        applyMatrix()
    }

    /**
     * Shows [bitmap], the shown page at another size, where the page shows now and as
     * large, its zoom over the fitted scale kept: a decode made for a new fit or view size
     * takes over from the bitmap standing in for it without a jump; a page showing its
     * bottom (or right) end keeps showing it, though the stand-in's shape differs by a few
     * pixels. Unzoomed, it lands at
     * its fitted scale, 1:1 for a bitmap decoded for the view. [detail] serves its settled
     * zooms; a detail tile already drawn stays until the next settle renders it from [detail],
     * also where the view has not moved (a processed page arriving replaces a plain tile), or
     * goes at once without [keepTile].
     */
    fun swapBitmap(bitmap: Bitmap, detail: DetailSource?, keepTile: Boolean = true) {
        leader?.let {
            swapFollowing(it, bitmap, detail, keepTile)
            return
        }
        val oldW = drawable?.intrinsicWidth ?: 0
        val oldH = drawable?.intrinsicHeight ?: 0
        val viewW = width.toFloat()
        val viewH = height.toFloat()
        if (drawable !is BitmapDrawable || oldW <= 0 || oldH <= 0 || viewW <= 0f || viewH <= 0f || bitmap.width <= 0 || bitmap.height <= 0) {
            setImageBitmap(bitmap)
            detailSource = detail
            return
        }
        matrix.getValues(values)
        val oldScaleX = values[Matrix.MSCALE_X]
        val oldScaleY = values[Matrix.MSCALE_Y]
        val transX = values[Matrix.MTRANS_X]
        val transY = values[Matrix.MTRANS_Y]
        // A page showing its right or bottom end (one landed at its bottom) keeps that end in place.
        val atRight = pinnedToEnd(transX, contentW() * oldScaleX, viewW)
        val atBottom = pinnedToEnd(transY, contentH() * oldScaleY, viewH)
        // A glide under way ([scrollPage]) goes on where it was headed: the page's bottom end, or as far down it
        // in page content; one due to have ended whose last frame has not run ends at the next.
        val glideLeft = if (scroller.isFinished || glideEndsAt == 0L) 0L else maxOf(glideEndsAt - AnimationUtils.currentAnimationTimeMillis(), 1L)
        val glideTo = scroller.finalY.toFloat()
        val oldShownH = contentH() * oldScaleY
        val glideToBottom = pinnedToEnd(glideTo, oldShownH, viewH)
        stopFling()
        val zoom = (currentScale / minScale).takeIf { it > 1f + ONE_TO_ONE } ?: 1f
        clearShaders(pageShaders)
        keepGeometry = true
        try {
            setImageBitmap(bitmap)
        } finally {
            keepGeometry = false
        }
        swapDetail(detail, keepTile)
        val w = contentW()
        val h = contentH()
        val scaleX: Float
        val scaleY: Float
        if (fitMode == FitMode.STRETCH) {
            scaleX = viewW / w
            scaleY = viewH / h
            currentScale = 1f
            minScale = 1f
            maxScale = 1f
        } else {
            minScale = fitScale(fitMode, w, h)
            maxScale = minScale * 8f
            currentScale = minScale * zoom
            scaleX = currentScale
            scaleY = currentScale
        }
        // The page's top-left corner stays put, or the end it shows; the tile follows the page's new pixels.
        val newX = if (atRight) (viewW - w * scaleX).roundToInt().toFloat() else transX
        val newY = if (atBottom) (viewH - h * scaleY).roundToInt().toFloat() else transY
        matrix.setScale(scaleX, scaleY)
        matrix.postTranslate(newX, newY)
        detailMatrix.postScale(oldScaleX / scaleX, oldScaleY / scaleY)
        clamp()
        applyMatrix()
        if (glideLeft > 0) {
            val bottom = viewH - h * scaleY
            // The same rows of the page as the stand-in's target: its shape differs from the page's by a few percent.
            val to = glideTarget(glideTo, glideToBottom, oldShownH, h * scaleY, bottom)
            matrix.getValues(values)
            val y = values[Matrix.MTRANS_Y].roundToInt()
            scroller.startScroll(values[Matrix.MTRANS_X].roundToInt(), y, 0, to.roundToInt() - y, glideLeft.toInt())
            glideEndsAt = AnimationUtils.currentAnimationTimeMillis() + glideLeft
            postOnAnimation(flingStep)
        }
    }

    /** True when a page [shown] long, offset by [trans], overhangs a [view] long one and its far end sits at the view's far edge. */
    private fun pinnedToEnd(trans: Float, shown: Float, view: Float): Boolean =
        shown > view + 0.5f && abs(trans + shown - view) <= 0.5f

    internal fun zoomTo(target: Float, focusX: Float, focusY: Float) {
        stopFling()
        val clamped = target.coerceIn(minScale, maxScale)
        val factor = clamped / currentScale
        currentScale = clamped
        matrix.postScale(factor, factor, focusX, focusY)
        clamp()
        applyMatrix()
    }

    /**
     * Shows [right]'s page beside this one's, to its right and at its height, as one
     * picture: this view lays both out and takes every gesture, and [right], laid over the
     * same area, draws its page where that puts it. Null parts them.
     */
    fun joinWith(right: ZoomImageView?) {
        if (follower === right) return
        follower?.leader = null
        follower = right
        right?.leader = this
        fit()
    }

    /** Width of this view's page: its bitmap's, or its [follower]'s while it has none. */
    private fun ownW(): Float {
        val d = drawable?.takeIf { it.intrinsicWidth > 0 && it.intrinsicHeight > 0 } ?: follower?.drawable ?: return 0f
        return d.intrinsicWidth.toFloat()
    }

    /** Height of this view's page, as [ownW]. */
    private fun ownH(): Float {
        val d = drawable?.takeIf { it.intrinsicWidth > 0 && it.intrinsicHeight > 0 } ?: follower?.drawable ?: return 0f
        return d.intrinsicHeight.toFloat()
    }

    /**
     * Width of what this view lays out, in its page's pixels: its page, and its
     * [follower]'s brought to the same height (as wide as this one's while it has none).
     */
    private fun contentW(): Float {
        val w = ownW()
        val f = follower ?: return w
        val d = f.drawable?.takeIf { it.intrinsicWidth > 0 && it.intrinsicHeight > 0 } ?: return 2 * w
        return w + d.intrinsicWidth * ownH() / d.intrinsicHeight
    }

    private fun contentH(): Float = ownH()

    /**
     * Puts into [out] what the page covers of this view at its fitted scale, any zoom covering
     * more; with a [follower], both pages. False without a page, and for a follower.
     */
    internal fun fittedRect(out: RectF): Boolean {
        val w = contentW()
        val h = contentH()
        if (leader != null || w <= 0f || h <= 0f || width <= 0 || height <= 0) return false
        val scale = if (fitMode == FitMode.STRETCH) 0f else fitScale(fitMode, w, h)
        val shownW = if (scale == 0f) width.toFloat() else minOf(w * scale, width.toFloat())
        val shownH = if (scale == 0f) height.toFloat() else minOf(h * scale, height.toFloat())
        val left = (width - shownW) * alignX
        val top = (height - shownH) / 2f
        out.set(left, top, left + shownW, top + shownH)
        return true
    }

    /** Lays the [follower] out again after its page changed: fitted anew, unless zoomed in. */
    private fun partnerChanged() {
        if (zoomed) {
            clamp()
            applyMatrix()
        } else {
            fit()
        }
    }

    /**
     * Puts into [out] where [lead]'s layout puts this view's page: right of [lead]'s, at its
     * height. Returns the scale from this page's pixels to [lead]'s, or 0 without a page.
     */
    private fun followMatrix(lead: ZoomImageView, out: Matrix): Float {
        val d = drawable ?: return 0f
        if (d.intrinsicWidth <= 0 || d.intrinsicHeight <= 0) return 0f
        val k = lead.ownH() / d.intrinsicHeight
        out.set(lead.matrix)
        out.preTranslate(lead.ownW(), 0f)
        out.preScale(k, k)
        return k
    }

    /** Takes the place [lead] lays this view's page out at, and its zoom. */
    private fun follow(lead: ZoomImageView) {
        val k = followMatrix(lead, matrix)
        if (k <= 0f) return
        fitMode = lead.fitMode
        minScale = lead.minScale * k
        maxScale = lead.maxScale * k
        currentScale = lead.currentScale * k
        applyMatrix()
    }

    /** [swapBitmap] for a view [lead] lays out: the new bitmap goes where [lead] puts the page. */
    private fun swapFollowing(lead: ZoomImageView, bitmap: Bitmap, detail: DetailSource?, keepTile: Boolean) {
        if (drawable !is BitmapDrawable || bitmap.width <= 0 || bitmap.height <= 0) {
            setImageBitmap(bitmap)
            detailSource = detail
            return
        }
        matrix.getValues(values)
        val oldScaleX = values[Matrix.MSCALE_X]
        val oldScaleY = values[Matrix.MSCALE_Y]
        clearShaders(pageShaders)
        keepGeometry = true
        try {
            setImageBitmap(bitmap)
        } finally {
            keepGeometry = false
        }
        swapDetail(detail, keepTile)
        // The tile follows the page's new pixels.
        val next = Matrix()
        if (followMatrix(lead, next) > 0f) {
            next.getValues(values)
            detailMatrix.postScale(oldScaleX / values[Matrix.MSCALE_X], oldScaleY / values[Matrix.MSCALE_Y])
        }
        lead.partnerChanged()
    }

    private fun clamp() {
        matrix.getValues(values)
        val transX = values[Matrix.MTRANS_X]
        val transY = values[Matrix.MTRANS_Y]
        val scaleX = values[Matrix.MSCALE_X]
        val scaleY = values[Matrix.MSCALE_Y]
        val drawableW = contentW() * scaleX
        val drawableH = contentH() * scaleY
        if (drawableW <= 0f || drawableH <= 0f) return
        val viewW = width.toFloat()
        val viewH = height.toFloat()

        var dx = 0f
        if (drawableW <= viewW) {
            dx = (viewW - drawableW) * alignX - transX
        } else {
            val minX = viewW - drawableW
            if (transX > 0f) dx = -transX else if (transX < minX) dx = minX - transX
        }

        var dy = 0f
        if (drawableH <= viewH) {
            dy = (viewH - drawableH) / 2f - transY
        } else {
            val minY = viewH - drawableH
            if (transY > 0f) dy = -transY else if (transY < minY) dy = minY - transY
        }
        matrix.postTranslate(dx, dy)
    }

    /**
     * Shows [matrix]. At 1:1 a copy snapped to whole pixels is drawn, unfiltered, so a
     * page decoded at its on-screen size reaches the screen pixel for pixel while
     * [matrix] keeps the exact pan; any other scale draws filtered.
     */
    private fun applyMatrix() {
        matrix.getValues(values)
        val oneToOne = snapOneToOne(values)
        if (oneToOne) drawMatrix.setValues(values) else drawMatrix.set(matrix)
        (drawable as? BitmapDrawable)?.isFilterBitmap = !oneToOne
        imageMatrix = drawMatrix
        updateLayer()
        // Every move restarts the wait for the view to settle.
        cancelDetailRender()
        settler.removeCallbacks(settle)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && PageShader.moving(zoomScaling.filter) != zoomScaling.filter) {
            moving = true
            settler.removeCallbacks(still)
            settler.postDelayed(still, SETTLE_MS)
        }
        // The sharpened copy goes once the page draws without enlarging ([dropSharpCopySoon]).
        if (oneToOne || !zoomed) dropDetail(copy = false) else if (detailSource != null) settler.postDelayed(settle, SETTLE_MS)
        follower?.follow(this)
        updateBands()
    }

    // ------------------------------------------------------------------ detail

    /**
     * Renders part of the shown page at full detail. Once a zoom or pan has been still
     * for [SETTLE_MS], the view asks for exactly the pixels it shows and draws the result
     * over the page at 1:1; it then moves with the page until the next settle replaces it.
     */
    interface DetailSource {
        /** A zoom is starting: the moment to get the full-detail page ready. */
        fun prepare()

        /**
         * Starts rendering [region] of the shown bitmap's page at [width] x [height]; [done]
         * receives it on the main thread. Returns what cancels it; null when there is no more
         * detail than the shown bitmap has, which then shows enlarged, with no tile over it.
         */
        fun render(region: Region, width: Int, height: Int, done: (Bitmap) -> Unit): (() -> Unit)?

        /** True when the page shows in bands ([updateBands]): its bitmap is a stand-in smaller than the page. */
        val bands: Boolean get() = false

        /**
         * Starts rendering [region] at [width] x [height] as pages at rest are scaled, for a
         * band; [done] receives it on the main thread, or null when it fails. [dropped] runs
         * instead when the page's detail is let go of first: asked again, the band renders.
         * Returns what cancels it.
         */
        fun renderBand(region: Region, width: Int, height: Int, dropped: () -> Unit, done: (Bitmap?) -> Unit): () -> Unit {
            done(null)
            return {}
        }
    }

    /** Where settled zooms get their detail; none keeps the scaled page as it is. */
    var detailSource: DetailSource?
        get() = details
        set(value) {
            if (details === value) return
            details = value
            dropDetail()
        }
    private var details: DetailSource? = null

    /** True once the detail tile shown came from a source swapped out since ([swapDetail]): the next settle renders it again. */
    private var tileStale = false

    /** Takes [detail] as the source of settled zooms, the tile shown kept, with [keepTile], until the next settle renders it from [detail]. */
    private fun swapDetail(detail: DetailSource?, keepTile: Boolean) {
        if (!keepTile) dropDetail(copy = false) else if (details !== detail) tileStale = true
        details = detail
    }

    /** True while [swapBitmap] sets the bitmap, whose geometry it places itself. */
    private var keepGeometry = false

    private var detail: Bitmap? = null

    /** Maps [detail]'s pixels onto the shown bitmap's. */
    private val detailMatrix = Matrix()
    private val detailDraw = Matrix()
    private var detailCancel: (() -> Unit)? = null
    private var detailRequest = 0
    private val settle = Runnable { requestDetail() }

    /** True from a move until the view has been still for [SETTLE_MS]: shaders then draw with [PageShader.moving]. */
    private var moving = false

    /** The filter the shaders last drew with; for tests. */
    internal var shadedFilter: ScaleFilter? = null
        private set

    /** Whether the shaders last enlarged with sharpening; for tests. */
    internal var shadedSharp: Boolean = false
        private set

    private val stepValues = FloatArray(9)

    /** [shader]'s paint for [bitmap] drawn under [m]: [zoomScaling]'s anti-ringing and sharpening, a screen pixel's step in [bitmap]'s pixels. */
    @SuppressLint("NewApi") // A PageShader exists only on Android 13+ (shader() makes none below).
    private fun paintFor(shader: PageShader, bitmap: Bitmap, d: BitmapDrawable, colored: Boolean, m: Matrix): Paint {
        m.getValues(stepValues)
        val sx = abs(stepValues[Matrix.MSCALE_X]).takeIf { it > 0f } ?: 1f
        val sy = abs(stepValues[Matrix.MSCALE_Y]).takeIf { it > 0f } ?: 1f
        val strength = BitmapUtils.sharpenedAtDraw(bitmap).takeIf { it > 0 } ?: zoomScaling.sharpen
        return shader.paint(
            bitmap, if (colored) null else d.colorFilter, d.paint.alpha, look, zoomScaling.ring(enlarged = true),
            Rcas.amount(strength), 1f / sx, 1f / sy
        )
    }

    /**
     * Still again: drawn once more with [zoomScaling]'s own filter if the move drew with
     * another, unless a detail, about to be asked for ([settle]), will cover the page anyway.
     */
    private val still = Runnable {
        moving = false
        if (shadedFilter != null && shadedFilter != zoomScaling.filter && !(zoomed && detailSource != null)) invalidate()
    }

    /** Runs [settle] whether or not the view is attached yet. */
    private val settler = Handler(Looper.getMainLooper())
    private val plainPaint = Paint()
    private val backingPaint = Paint()
    private val filteredPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val tileRect = RectF()
    private val shownRect = RectF()

    /** True when zoomed in past the fitted scale. */
    private val zoomed: Boolean get() = currentScale > minScale * (1f + ONE_TO_ONE)

    /** [zoomed], for the adapter. */
    internal val isZoomed: Boolean get() = zoomed

    /** True while two fingers pinch the page. */
    internal val isPinched: Boolean get() = scaleDetector.isInProgress

    /** The detail drawn over the page, if any; for tests. */
    internal val detailShown: Bitmap? get() = detail

    private fun cancelDetailRender() {
        detailRequest++
        detailCancel?.invoke()
        detailCancel = null
    }

    /** Lets go of the detail and, with [copy], of the page's sharpened copy ([sharpCopy]). */
    private fun dropDetail(copy: Boolean = true) {
        if (copy) dropSharpCopy()
        cancelDetailRender()
        settler.removeCallbacks(settle)
        clearShaders(detailShaders)
        tileStale = false
        if (detail != null) {
            detail = null
            invalidate()
        }
    }

    /** Asks [detailSource] for the pixels now shown, unless they are already on screen. */
    private fun requestDetail() {
        val source = detailSource ?: return
        val d = drawable as? BitmapDrawable ?: return
        val bitmap = d.bitmap ?: return
        if (!d.isFilterBitmap) return
        drawMatrix.getValues(values)
        if (values[Matrix.MSKEW_X] != 0f || values[Matrix.MSKEW_Y] != 0f) return
        val tile = DetailTile.of(
            values[Matrix.MSCALE_X], values[Matrix.MSCALE_Y], values[Matrix.MTRANS_X], values[Matrix.MTRANS_Y],
            bitmap.width, bitmap.height, width - paddingLeft - paddingRight, height - paddingTop - paddingBottom
        ) ?: return
        val toBitmap = Matrix()
        if (!drawMatrix.invert(toBitmap)) return
        toBitmap.preTranslate(tile.left.toFloat(), tile.top.toFloat())
        val current = detail
        if (!tileStale && current != null && current.width == tile.width && current.height == tile.height && toBitmap == detailMatrix) return

        cancelDetailRender()
        val request = detailRequest
        var delivered = false
        val cancel = source.render(tile.region, tile.width, tile.height) { result ->
            delivered = true
            if (request != detailRequest) return@render
            detailCancel = null
            tileStale = false
            // The shaders that drew the old tile would keep it alive.
            clearShaders(detailShaders)
            detail = result
            detailMatrix.set(toBitmap)
            invalidate()
        }
        if (cancel == null) {
            showPageAlone()
        } else if (!delivered && request == detailRequest) {
            detailCancel = cancel
        }
    }

    /** Shows the page bitmap with no detail over it, drawn with [zoomScaling]'s own filter, as [still] left that to the detail. */
    private fun showPageAlone() {
        if (detail != null) dropDetail(copy = false)
        if (shadedFilter != null && shadedFilter != zoomScaling.filter) invalidate()
    }

    override fun setImageDrawable(drawable: Drawable?) {
        copyFailedFor = null
        if (keepGeometry) {
            super.setImageDrawable(drawable)
            return
        }
        stopFling()
        startPlace = null
        dropDetail()
        dropBands()
        clearShaders(pageShaders)
        super.setImageDrawable(drawable)
        updateLayer()
        post {
            fit(fitMode)
            if (width > 0 && height > 0) startPlace = null
        }
    }

    /** A zoomed view coming back from a list's cache, which keeps its zoom, renders its detail again. */
    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        resettle()
        post { updateBands() }
    }

    /** Waits for the view to settle again, if it is zoomed, to render its detail. */
    private fun resettle() {
        if (!zoomed || detailSource == null) return
        settler.removeCallbacks(settle)
        settler.postDelayed(settle, SETTLE_MS)
    }

    /** A hidden window drops the detail and lets go of shaded bitmaps; shown again, it renders the detail anew. */
    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == VISIBLE) {
            resettle()
            updateBands()
        } else {
            dropDetail()
            dropBands()
            clearShaders(pageShaders)
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        settler.removeCallbacks(still)
        moving = false
        stopFling()
        dropDetail()
        dropBands()
        freeRetired()
        clearShaders(pageShaders)
    }

    /** True when the content is drawn at 1:1 without filtering; for tests. */
    internal val drawsOneToOne: Boolean
        get() = (drawable as? BitmapDrawable)?.isFilterBitmap == false

    /**
     * Whether the page bitmap may be sharpened, as [zoomScaling] says: false for a page an AI
     * model made, which is never sharpened. The GPU sharpens an enlargement only of a bitmap
     * not sharpened already ([BitmapUtils.isSharpened]); one that is, it enlarges plainly. A
     * page kept on the GPU unsharpened ([BitmapUtils.sharpenedAtDraw]) is sharpened at 1:1 too.
     */
    var sharpensPage: Boolean = true
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    /** True when [look] runs on the GPU. */
    private val colored: Boolean
        get() = !look.plain && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !shaderFailed

    /**
     * How the page bitmap is drawn through a [PageShader], or null for a plain draw: an
     * enlarged page through [zoomScaling]'s filter; with a [colored] look also a 1:1 page
     * unfiltered and a shrunk one bilinear, which aliases less than the filter would at
     * source size.
     */
    private val pageKernel: PageShader.Kernel?
        get() {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || shaderFailed) return null
            val d = drawable as? BitmapDrawable ?: return null
            if (d.bitmap?.isRecycled != false) return null
            if (!d.isFilterBitmap) return if (colored || sharpensAtOneToOne(d.bitmap)) PageShader.Kernel.NEAREST else null
            drawMatrix.getValues(drawValues)
            if (drawValues[Matrix.MSCALE_X] < 1f - ONE_TO_ONE || drawValues[Matrix.MSCALE_Y] < 1f - ONE_TO_ONE) {
                return if (colored) PageShader.Kernel.LINEAR else null
            }
            return PageShader.Kernel.FILTERED
        }

    /** True when [bitmap], the page's, is to be sharpened as it is drawn at 1:1 ([BitmapUtils.sharpenedAtDraw]). */
    private fun sharpensAtOneToOne(bitmap: Bitmap): Boolean = sharpensPage && !sharpFailed && BitmapUtils.sharpenedAtDraw(bitmap) > 0

    /** Whether the page was last drawn at 1:1 through a sharpening shader; for tests. */
    internal var shadedPointSharp: Boolean = false
        private set

    @SuppressLint("NewApi") // A PageShader exists only on Android 13+ (shader() makes none below).
    private fun sharpensPoint(shader: PageShader?): Boolean = shader != null && shader.kernel == PageShader.Kernel.NEAREST && shader.sharpen

    @SuppressLint("NewApi") // Compared with pageKernel alone, which is null below Android 13.
    private fun enlarges(kernel: PageShader.Kernel?): Boolean = kernel == PageShader.Kernel.FILTERED

    /**
     * Makes a copy of a page kept on the GPU unsharpened ([BitmapUtils.sharpenedAtDraw]),
     * sharpened once at 1:1 at the strength given; null where it cannot be made. Runs through
     * [copyRunner]. Tests put in their own.
     */
    internal var sharpCopier: (Bitmap, Int) -> Bitmap? = ::sharpenedOnGpu

    /**
     * Runs [sharpCopier]: at once, on the main thread, as a zoom starts ([prepareSharpCopy]),
     * before the zoom's frames; the copy lands with the next message. Tests put in their own.
     */
    internal var copyRunner: (Runnable) -> Unit = { it.run() }

    /** [sharpCopier]'s copy of [sharpCopyOf], the page enlargements draw from; null while none has landed. */
    private var sharpCopy: Bitmap? = null

    /** The page whose copy is shown or on its way; null when none is. */
    private var sharpCopyOf: Bitmap? = null

    /** Counts copies started: one landing after it was let go of, or after a later one started, is dropped. */
    private var copyRun = 0

    /** The page [sharpCopier] failed for: its enlargements sharpen every frame. Let go of as a page is set. */
    private var copyFailedFor: Bitmap? = null

    /** True while [dropCopy] waits to run. */
    private var copyDropDue = false
    private val dropCopy = Runnable {
        copyDropDue = false
        if (sharpCopy == null && sharpCopyOf == null) return@Runnable
        dropSharpCopy()
        // Frees it in a frame drawn without it.
        invalidate()
    }

    /** The copy enlargements of the page draw from, if any; for tests. */
    internal val enlargesFrom: Bitmap? get() = sharpCopy

    /**
     * What an enlargement of [page] draws from: for a page kept unsharpened, its copy sharpened
     * once at 1:1 ([sharpCopier]), which the zoom shader enlarges as it enlarges a page sharpened
     * on the CPU, at a plain enlargement's cost per frame; null while that copy is on its way
     * (started here if none is), when [page] is enlarged plainly; else [page] itself.
     */
    private fun enlarged(page: Bitmap): Bitmap? {
        val strength = BitmapUtils.sharpenedAtDraw(page)
        if (strength == 0 || !sharpensPage || sharpFailed || copyFailedFor === page) return page
        if (copyDropDue) {
            settler.removeCallbacks(dropCopy)
            copyDropDue = false
        }
        if (sharpCopyOf !== page) startSharpCopy(page, strength)
        return sharpCopy
    }

    /** Starts [page]'s copy at [strength] through [copyRunner], letting go of any other. */
    private fun startSharpCopy(page: Bitmap, strength: Int) {
        dropSharpCopy()
        sharpCopyOf = page
        val run = ++copyRun
        val make = sharpCopier
        copyRunner(
            Runnable {
                val copy = runCatching { make(page, strength) }.onFailure { Log.w(TAG, "Sharpened copy of the page failed", it) }.getOrNull()
                settler.post { sharpCopyLanded(run, page, copy) }
            }
        )
    }

    private fun sharpCopyLanded(run: Int, page: Bitmap, copy: Bitmap?) {
        if (run != copyRun) {
            copy?.recycle()
            return
        }
        if (copy == null) {
            Log.w(TAG, "No sharpened copy of the page: enlargements sharpen every frame")
            copyFailedFor = page
            sharpCopyOf = null
        } else {
            BitmapUtils.sharpenedCopy(copy)
            sharpCopy = copy
        }
        invalidate()
    }

    /** A copy about to be made of the page shown, as a zoom starts: it may land before the first enlarged frame. */
    private fun prepareSharpCopy() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || shaderFailed) return
        val page = (drawable as? BitmapDrawable)?.bitmap?.takeUnless { it.isRecycled } ?: return
        enlarged(page)
    }

    /** Lets go of [sharpCopy] once the page has been drawn without enlarging for [SETTLE_MS]. */
    private fun dropSharpCopySoon() {
        if (copyDropDue || (sharpCopy == null && sharpCopyOf == null)) return
        copyDropDue = true
        settler.postDelayed(dropCopy, SETTLE_MS)
    }

    /** Lets go of [sharpCopy], freed once a frame without it is drawn, and of a copy on its way. */
    private fun dropSharpCopy() {
        if (copyDropDue) {
            settler.removeCallbacks(dropCopy)
            copyDropDue = false
        }
        if (sharpCopyOf != null) copyRun++
        sharpCopyOf = null
        val copy = sharpCopy ?: return
        clearShaders(pageShaders)
        retired += copy
        sharpCopy = null
    }

    /** [page] drawn once at 1:1 through the sharpening shader at [strength], off screen on the GPU, into a new hardware bitmap. */
    private fun sharpenedOnGpu(page: Bitmap, strength: Int): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return null
        val shader = copyShader ?: PageShader(PageShader.Kernel.NEAREST, colored = false, sharpen = true, dialect = shaderDialect).also { copyShader = it }
        return try {
            OffscreenDraw(page.width, page.height).hardware {
                it.drawRect(0f, 0f, page.width.toFloat(), page.height.toFloat(), shader.paint(page, null, 255, amount = Rcas.amount(strength)))
            }
        } finally {
            shader.clear()
        }
    }

    /** The bitmap drawn through a [PageShader]; for tests. */
    internal val shadedBitmap: Bitmap?
        get() = if (pageKernel == null) null else (drawable as? BitmapDrawable)?.bitmap

    private val drawValues = FloatArray(9)

    /**
     * Shaders by [shaderSlot], each holding the bitmap it last drew: for the page and for its
     * detail, with [zoomScaling]'s filter and with the one drawn while moving, each with and
     * without sharpening.
     */
    private val pageShaders = arrayOfNulls<PageShader>(SHADER_SLOTS * 4)
    private val detailShaders = arrayOfNulls<PageShader>(SHADER_SLOTS * 4)
    private val bandShaders = arrayOfNulls<PageShader>(SHADER_SLOTS * 4)
    private var shaderFailed = false

    /** True once a sharpening shader failed to build: enlargements then draw without sharpening. */
    private var sharpFailed = false

    /** The bitmaps the shaders hold; for tests. */
    internal val shadersHold: List<Bitmap>
        @SuppressLint("NewApi") // Holds no PageShader below Android 13.
        get() = (pageShaders + detailShaders + bandShaders).mapNotNull { it?.held }

    private fun shaderSlot(kernel: PageShader.Kernel, colored: Boolean) = kernel.ordinal * 2 + if (colored) 1 else 0

    /**
     * The shader in [shaders] for [kernel], with the color stage when [colored], through
     * [zoomScaling]'s filter or, while [moving], [PageShader.moving]'s, sharpening an
     * enlargement of [bitmap] when [zoomScaling] sharpens, [sharpens] allows and [bitmap] is
     * not sharpened already ([BitmapUtils.isSharpened]), and [bitmap] at 1:1 when its
     * sharpening was left to the draw ([BitmapUtils.sharpenedAtDraw]): made on first use, or
     * null where it cannot run, after which the view draws plainly. A sharpening shader that
     * cannot run gives way to the plain one. Either failing ends keeping sharpened pages on the
     * GPU ([NativeResampler.drawSharpeningFailed]).
     */
    private fun shader(shaders: Array<PageShader?>, kernel: PageShader.Kernel, colored: Boolean, bitmap: Bitmap, sharpens: Boolean = true): PageShader? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || shaderFailed) return null
        val filter = if (moving && kernel == PageShader.Kernel.FILTERED) PageShader.moving(zoomScaling.filter) else zoomScaling.filter
        val sharp = sharpens && !sharpFailed && when (kernel) {
            PageShader.Kernel.FILTERED -> zoomScaling.sharpen > 0 && !BitmapUtils.isSharpened(bitmap)
            PageShader.Kernel.NEAREST -> BitmapUtils.sharpenedAtDraw(bitmap) > 0
            PageShader.Kernel.LINEAR -> false
        }
        if (kernel == PageShader.Kernel.FILTERED) {
            shadedFilter = filter
            shadedSharp = sharp
        }
        val slot = shaderSlot(kernel, colored) + (if (filter != zoomScaling.filter) SHADER_SLOTS else 0) + if (sharp) SHADER_SLOTS * 2 else 0
        shaders[slot]?.let { return it }
        return runCatching { PageShader(kernel, colored, filter, zoomScaling.upRing > 0, sharp, shaderDialect) }
            .onFailure {
                if (sharp) {
                    Log.w(TAG, "Sharpening shader unavailable, drawing without it", it)
                    sharpFailed = true
                    NativeResampler.drawSharpeningFailed()
                } else {
                    Log.w(TAG, "Page shader unavailable, drawing plainly", it)
                    shaderFailed = true
                    // Without page shaders nothing sharpens kept pages either.
                    NativeResampler.drawSharpeningFailed()
                }
                invalidate()
            }
            .getOrNull()
            ?.also { shaders[slot] = it }
            ?: if (sharp && !shaderFailed) shader(shaders, kernel, colored, bitmap, sharpens) else null
    }

    @SuppressLint("NewApi") // Holds no PageShader below Android 13.
    private fun clearShaders(shaders: Array<PageShader?>) = shaders.forEach { it?.clear() }

    /**
     * Caches a [colored] page that cannot pan, and is no larger than the screen, in a GPU
     * layer: a page turn or scroll then moves the shaded texture instead of shading every
     * frame. A page that pans or zooms draws directly, as each move would redraw the layer.
     */
    private fun updateLayer() {
        val cached = colored && drawable is BitmapDrawable && width > 0 && width.toLong() * height <= screenPixels && !canPan()
        val type = if (cached) LAYER_TYPE_HARDWARE else LAYER_TYPE_NONE
        if (layerType != type) setLayerType(type, null)
    }

    /** The largest window's area, insets included, in either orientation. */
    private val screenPixels: Long by lazy {
        val bounds = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            context.getSystemService(WindowManager::class.java)?.maximumWindowMetrics?.bounds?.takeUnless { it.isEmpty }
        } else {
            null
        }
        if (bounds != null) bounds.width().toLong() * bounds.height()
        else resources.displayMetrics.let { it.widthPixels.toLong() * it.heightPixels }
    }

    override fun onDraw(canvas: Canvas) {
        val d = drawable as? BitmapDrawable
        val tile = detail?.takeUnless { it.isRecycled || d == null }
        var tileAtOneToOne = false
        var hole: RectF? = null
        if (tile != null) {
            detailDraw.set(detailMatrix)
            detailDraw.postConcat(drawMatrix)
            detailDraw.getValues(values)
            tileAtOneToOne = snapOneToOne(values)
            if (tileAtOneToOne) detailDraw.setValues(values)
            // Shrinking it through the filter at source size would alias: the page shows instead.
            if (values[Matrix.MSCALE_X] >= 1f - ONE_TO_ONE && values[Matrix.MSCALE_Y] >= 1f - ONE_TO_ONE) {
                tileRect.set(0f, 0f, tile.width.toFloat(), tile.height.toFloat())
                detailDraw.mapRect(tileRect)
                hole = tileRect
            }
        }
        if (d != null) drawBacking(canvas, d)
        if ((hole == null || !covers(hole)) && !bandsCover(canvas)) drawPage(canvas, hole)
        if (d != null) drawBands(canvas, d)
        if (tile != null && d != null && hole != null) drawDetail(canvas, tile, d, tileAtOneToOne)
        freeRetired()
    }

    /** The [backing] where [d]'s page shows, when it can be seen through. */
    private fun drawBacking(canvas: Canvas, d: BitmapDrawable) {
        val bitmap = d.bitmap
        if (backing == 0 || bitmap == null || !bitmap.hasAlpha()) return
        backingPaint.color = backing
        val saved = canvas.save()
        canvas.translate(paddingLeft.toFloat(), paddingTop.toFloat())
        canvas.concat(drawMatrix)
        canvas.drawRect(0f, 0f, bitmap.width.toFloat(), bitmap.height.toFloat(), backingPaint)
        canvas.restoreToCount(saved)
    }

    /**
     * The page bitmap, through a [PageShader] when [pageKernel] calls for one, leaving out
     * [hole], where the detail goes. The shader runs only on the bands around the hole,
     * each scissored by a plain rectangle clip, so the GPU never shades what the detail hides.
     */
    @SuppressLint("WrongCall") // Part of onDraw: the plain page is ImageView's own onDraw.
    private fun drawPage(canvas: Canvas, hole: RectF?) {
        val kernel = pageKernel
        val colored = this.colored
        // A kernel means a page bitmap to draw ([pageKernel]); without one the drawable draws itself.
        val page = if (kernel == null) null else (drawable as BitmapDrawable).bitmap
        // A kept page's sharpened copy serves enlargements only; shrunk or at 1:1 it is let go of.
        val enlarging = page != null && enlarges(kernel)
        if (!enlarging) dropSharpCopySoon()
        val copy = if (enlarging) enlarged(page!!) else page
        // Enlarged plainly while its copy is on its way.
        val source = copy ?: page
        val shader = if (kernel == null || source == null) null else shader(pageShaders, kernel, colored, source, sharpensPage && copy != null)
        shadedPointSharp = sharpensPoint(shader)
        val saved = canvas.save()
        canvas.translate(paddingLeft.toFloat(), paddingTop.toFloat())
        if (kernel == null || shader == null) {
            if (hole != null) canvas.clipOutRect(hole)
            canvas.translate(-paddingLeft.toFloat(), -paddingTop.toFloat())
            super.onDraw(canvas)
        } else {
            val d = drawable as BitmapDrawable
            val bitmap = source!!
            val paint = paintFor(shader, bitmap, d, colored, drawMatrix)
            val w = (width - paddingLeft - paddingRight).toFloat()
            val h = (height - paddingTop - paddingBottom).toFloat()
            val bands = if (hole == null) listOf(RectF(0f, 0f, w, h)) else bandsAround(0f, 0f, w, h, hole)
            for (band in bands) {
                val inBand = canvas.save()
                canvas.clipRect(band)
                canvas.concat(drawMatrix)
                canvas.drawRect(0f, 0f, bitmap.width.toFloat(), bitmap.height.toFloat(), paint)
                canvas.restoreToCount(inBand)
            }
        }
        canvas.restoreToCount(saved)
    }

    /** True when the detail, drawn over [hole], hides every view pixel the page shows on. */
    private fun covers(hole: RectF): Boolean {
        val bitmap = (drawable as? BitmapDrawable)?.bitmap ?: return true
        shownRect.set(0f, 0f, bitmap.width.toFloat(), bitmap.height.toFloat())
        drawMatrix.mapRect(shownRect)
        if (!shownRect.intersect(0f, 0f, (width - paddingLeft - paddingRight).toFloat(), (height - paddingTop - paddingBottom).toFloat())) return true
        // A rectangle covers the pixels whose centers it holds.
        return first(hole.left) <= first(shownRect.left) && first(hole.top) <= first(shownRect.top) &&
            first(hole.right) >= first(shownRect.right) && first(hole.bottom) >= first(shownRect.bottom)
    }

    /** The first pixel whose center lies at or past [edge]. */
    private fun first(edge: Float): Int = ceil(edge - 0.5f).toInt()

    /**
     * [tile] where [detailDraw] puts it: at 1:1 unfiltered, else enlarged through [zoomScaling];
     * a [colored] look runs in the same shader.
     */
    private fun drawDetail(canvas: Canvas, tile: Bitmap, d: BitmapDrawable, oneToOne: Boolean) {
        val saved = canvas.save()
        canvas.translate(paddingLeft.toFloat(), paddingTop.toFloat())
        canvas.concat(detailDraw)
        val colored = this.colored
        val shader = when {
            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU -> null
            !oneToOne -> shader(detailShaders, PageShader.Kernel.FILTERED, colored, tile)
            colored -> shader(detailShaders, PageShader.Kernel.NEAREST, true, tile)
            else -> null
        }
        if (shader != null) {
            val paint = paintFor(shader, tile, d, colored, detailDraw)
            canvas.drawRect(0f, 0f, tile.width.toFloat(), tile.height.toFloat(), paint)
        } else {
            val paint = if (oneToOne) plainPaint else filteredPaint
            paint.colorFilter = d.colorFilter
            paint.alpha = d.paint.alpha
            canvas.drawBitmap(tile, 0f, 0f, paint)
        }
        canvas.restoreToCount(saved)
    }

    // ------------------------------------------------------------------ bands

    /**
     * Writes the part of the screen that shows this view into [out], in the view's own
     * coordinates (it may reach past the view); false when none can be found. Unset, the
     * view itself is what shows, as a page of a pager.
     */
    var viewport: ((out: Rect) -> Boolean)? = null

    /** Bands drawn, by number, the renders running for others, and those that failed. */
    private val bands = HashMap<Int, Bitmap>()

    /** Bands no longer drawn: freed once a frame without them is drawn ([freeRetired]), not left to the collector. */
    private val retired = ArrayList<Bitmap>()
    private val bandRenders = HashMap<Int, () -> Unit>()
    private val bandsFailed = HashSet<Int>()

    /** The page's size at the scale it fits at, and the height of its bands, that [bands] were made for. */
    private var bandW = 0
    private var bandH = 0.0
    private var bandStep = 0

    /** Counts the times [bands] were dropped, so renders asked for before never land. */
    private var bandRound = 0
    private val bandDraw = Matrix()
    private val bandValues = FloatArray(9)
    private val viewportRect = Rect()
    private val clipRect = Rect()
    private val bandRect = RectF()
    private val bandShown = RectF()

    /** The bands drawn now; for tests. */
    internal val bandsShown: Map<Int, Bitmap> get() = bands

    /** True while this view draws its page in bands, or may; for its adapter. */
    internal val hasBands: Boolean get() = bands.isNotEmpty() || bandRenders.isNotEmpty() || bandScale() > 0f

    /**
     * The page's fitted scale when it shows in bands ([DetailSource.bands]): enlarged past
     * its bitmap's size, alone, not stretched; 0 otherwise.
     */
    private fun bandScale(): Float {
        if (details?.bands != true || leader != null || follower != null || fitMode == FitMode.STRETCH) return 0f
        if (drawable !is BitmapDrawable || width <= 0 || height <= 0 || contentW() <= 0f) return 0f
        return if (minScale > 1f + BAND_SLACK) minScale else 0f
    }

    /**
     * Renders the bands of the page around what shows ([viewport]) at the scale it fits at,
     * [BAND_HEIGHT] rows each, and drops those far from it: rendered from a quarter screen
     * above to a screen below, kept from half a screen above to a screen and a half below. A
     * band that failed is not asked for again; the page's bitmap shows there. One whose
     * detail was let go of first is asked for again.
     */
    internal fun updateBands() {
        val scale = bandScale()
        if (scale <= 0f || !isAttachedToWindow) {
            dropBands()
            return
        }
        val fw = (contentW() * scale).roundToInt()
        val fh = contentH().toDouble() * scale
        val step = bandStep(fw)
        if (step <= 0) {
            dropBands()
            return
        }
        if (fw != bandW || abs(fh - bandH) >= 1.0 || step != bandStep) {
            dropBands()
            bandW = fw
            bandH = fh
            bandStep = step
        }
        viewportRect.set(0, 0, width, height)
        if (viewport?.invoke(viewportRect) == false || viewportRect.isEmpty) return
        matrix.getValues(values)
        val zoom = (currentScale / scale).toDouble()
        val top = values[Matrix.MTRANS_Y] + paddingTop.toDouble()
        val screen = viewportRect.height() / zoom
        val shownTop = (viewportRect.top - top) / zoom
        val shownBottom = (viewportRect.bottom - top) / zoom
        val count = ceil(fh / step).toInt()
        val want = bandRange(shownTop - screen * WANT_BEFORE, shownBottom + screen * WANT_AFTER, step, count)
        val keep = bandRange(shownTop - screen * KEEP_BEFORE, shownBottom + screen * KEEP_AFTER, step, count)
        val far = bands.keys.filter { it !in keep }
        if (far.isNotEmpty()) {
            far.forEach { retired += bands.remove(it)!! }
            invalidate()
        }
        bandRenders.keys.filter { it !in want }.forEach { bandRenders.remove(it)?.invoke() }
        val source = details ?: return
        for (k in want) {
            if (k in bands || k in bandRenders || k in bandsFailed) continue
            val y = k * step
            val h = minOf(step, ceil(fh).toInt() - y)
            if (h <= 0) continue
            val round = bandRound
            var delivered = false
            val dropped = {
                delivered = true
                if (round == bandRound) {
                    bandRenders.remove(k)
                    post { updateBands() }
                }
            }
            val cancel = source.renderBand(Region(0.0, y / fh, 1.0, h / fh), fw, h, dropped) { band ->
                delivered = true
                if (round != bandRound) {
                    band?.recycle()
                    return@renderBand
                }
                bandRenders.remove(k)
                if (band == null) bandsFailed += k else bands[k] = band
                invalidate()
            }
            if (!delivered && round == bandRound) bandRenders[k] = cancel
        }
    }

    /** Rows of the bands of a page [fw] wide: [BAND_HEIGHT], fewer where a band that wide would be too large; 0 when none can be. */
    private fun bandStep(fw: Int): Int {
        if (fw <= 0 || fw > Target.MAX_OUTPUT_SIDE) return 0
        return minOf(BAND_HEIGHT.toLong(), Target.MAX_OUTPUT_PIXELS / fw).toInt()
    }

    /** Frees the [retired] bands, which nothing draws any more. */
    private fun freeRetired() {
        if (retired.isEmpty()) return
        retired.forEach { it.recycle() }
        retired.clear()
    }

    /** Forgets every band and stops their renders. */
    private fun dropBands() {
        bandRound++
        bandsFailed.clear()
        if (bandRenders.isNotEmpty()) {
            val cancels = bandRenders.values.toList()
            bandRenders.clear()
            cancels.forEach { it() }
        }
        clearShaders(bandShaders)
        if (bands.isNotEmpty()) {
            retired += bands.values
            bands.clear()
            invalidate()
        }
        bandW = 0
        bandH = 0.0
        bandStep = 0
    }

    /** Puts where band [k] lands in the view into [bandDraw], snapped when at 1:1; true when it is. */
    private fun placeBand(k: Int, scale: Float): Boolean {
        bandDraw.set(drawMatrix)
        bandDraw.preScale(1f / scale, 1f / scale)
        bandDraw.preTranslate(0f, (k * bandStep).toFloat())
        bandDraw.getValues(bandValues)
        val oneToOne = snapOneToOne(bandValues)
        if (oneToOne) bandDraw.setValues(bandValues)
        return oneToOne
    }

    /** True when the bands drawn hide every pixel the page shows on in [canvas]'s clip, so the page need not be drawn. */
    private fun bandsCover(canvas: Canvas): Boolean {
        val scale = bandScale()
        val bitmap = (drawable as? BitmapDrawable)?.bitmap ?: return false
        if (bands.isEmpty() || scale <= 0f || bandStep <= 0) return false
        bandShown.set(0f, 0f, bitmap.width.toFloat(), bitmap.height.toFloat())
        drawMatrix.mapRect(bandShown)
        bandShown.offset(paddingLeft.toFloat(), paddingTop.toFloat())
        if (!canvas.getClipBounds(clipRect)) return true
        if (!bandShown.intersect(clipRect.left.toFloat(), clipRect.top.toFloat(), clipRect.right.toFloat(), clipRect.bottom.toFloat())) return true
        var reached = first(bandShown.top)
        val end = first(bandShown.bottom)
        for (k in bands.keys.sorted()) {
            placeBand(k, scale)
            bandRect.set(0f, 0f, bandW.toFloat(), bands.getValue(k).height.toFloat())
            bandDraw.mapRect(bandRect)
            bandRect.offset(paddingLeft.toFloat(), paddingTop.toFloat())
            if (first(bandRect.top) > reached) continue
            if (first(bandRect.left) > first(bandShown.left) || first(bandRect.right) < first(bandShown.right)) return false
            reached = maxOf(reached, first(bandRect.bottom))
            if (reached >= end) return true
        }
        return false
    }

    /** The [bands] over the page: at 1:1 unfiltered, else through [zoomScaling]; a [colored] look runs in the same shader. */
    private fun drawBands(canvas: Canvas, d: BitmapDrawable) {
        val scale = bandScale()
        if (bands.isEmpty() || scale <= 0f) return
        val colored = this.colored
        for ((k, band) in bands) {
            if (band.isRecycled) continue
            val oneToOne = placeBand(k, scale)
            val saved = canvas.save()
            canvas.translate(paddingLeft.toFloat(), paddingTop.toFloat())
            canvas.concat(bandDraw)
            val shader = when {
                Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU -> null
                !oneToOne -> shader(bandShaders, PageShader.Kernel.FILTERED, colored, band)
                colored -> shader(bandShaders, PageShader.Kernel.NEAREST, true, band)
                else -> null
            }
            if (shader != null) {
                val paint = paintFor(shader, band, d, colored, bandDraw)
                canvas.drawRect(0f, 0f, band.width.toFloat(), band.height.toFloat(), paint)
            } else {
                val paint = if (oneToOne) plainPaint else filteredPaint
                paint.colorFilter = d.colorFilter
                paint.alpha = d.paint.alpha
                canvas.drawBitmap(band, 0f, 0f, paint)
            }
            canvas.restoreToCount(saved)
        }
    }

    /** Glides the page at [velocityX], [velocityY] px/s, slowing down, within its edges. */
    internal fun fling(velocityX: Float, velocityY: Float) {
        if (contentW() <= 0f) return
        matrix.getValues(values)
        val x = flingRange(contentW() * values[Matrix.MSCALE_X], width.toFloat(), values[Matrix.MTRANS_X])
        val y = flingRange(contentH() * values[Matrix.MSCALE_Y], height.toFloat(), values[Matrix.MTRANS_Y])
        stopFling()
        scroller.fling(
            values[Matrix.MTRANS_X].roundToInt(), values[Matrix.MTRANS_Y].roundToInt(),
            velocityX.roundToInt(), velocityY.roundToInt(), x.first, x.last, y.first, y.last
        )
        postOnAnimation(flingStep)
    }

    private fun stopFling() {
        glideEndsAt = 0L
        if (scroller.isFinished) return
        scroller.forceFinished(true)
        removeCallbacks(flingStep)
    }

    /**
     * Scrolls the page up the view by [fraction] of the view's height (down it when
     * negative), gliding there, no further than its edge; false when it is already there.
     */
    fun scrollPage(fraction: Float): Boolean {
        if (leader != null || contentH() <= 0f || height <= 0) return false
        matrix.getValues(values)
        val contentH = contentH() * values[Matrix.MSCALE_Y]
        if (contentH <= height + EDGE_SLOP) return false
        // A glide still running counts from where it was going.
        val from = if (scroller.isFinished) values[Matrix.MTRANS_Y] else scroller.finalY.toFloat()
        val to = (from - fraction * height).coerceIn(height - contentH, 0f)
        if (abs(to - from) <= EDGE_SLOP) return false
        stopFling()
        val y = values[Matrix.MTRANS_Y].roundToInt()
        scroller.startScroll(values[Matrix.MTRANS_X].roundToInt(), y, 0, to.roundToInt() - y, SCROLL_MS)
        glideEndsAt = AnimationUtils.currentAnimationTimeMillis() + SCROLL_MS
        postOnAnimation(flingStep)
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    /** How far the content may still move in the drag direction (dx, dy), per axis. */
    private fun roomX(dx: Float): Boolean {
        if (contentW() <= 0f) return false
        matrix.getValues(values)
        val contentW = contentW() * values[Matrix.MSCALE_X]
        if (contentW <= width + EDGE_SLOP) return false
        val tx = values[Matrix.MTRANS_X]
        return if (dx > 0) tx < -EDGE_SLOP else tx > width - contentW + EDGE_SLOP
    }

    private fun roomY(dy: Float): Boolean {
        if (contentH() <= 0f) return false
        matrix.getValues(values)
        val contentH = contentH() * values[Matrix.MSCALE_Y]
        if (contentH <= height + EDGE_SLOP) return false
        val ty = values[Matrix.MTRANS_Y]
        return if (dy > 0) ty < -EDGE_SLOP else ty > height - contentH + EDGE_SLOP
    }

    /** True when the content is larger than the view in either direction. */
    private fun canPan(): Boolean {
        leader?.let { return it.canPan() }
        if (contentW() <= 0f) return false
        matrix.getValues(values)
        return contentW() * values[Matrix.MSCALE_X] > width + EDGE_SLOP ||
            contentH() * values[Matrix.MSCALE_Y] > height + EDGE_SLOP
    }

    @SuppressLint("ClickableViewAccessibility") // Taps reach performClick through the gesture detector ([tapped]).
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val action = event.actionMasked
        // A drag locked to the vertical axis is brightness only: further fingers do not pinch.
        if (axis != AxisLock.VERTICAL || action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            scaleDetector.onTouchEvent(event)
        }
        gestureDetector.onTouchEvent(event)

        when (action) {
            MotionEvent.ACTION_DOWN -> {
                // A finger on the page catches a fling.
                stopFling()
                startPlace = null
                panned = false
                pannedX = 0f
                pannedY = 0f
                activePointer = event.getPointerId(0)
                lastX = event.x
                lastY = event.y
                downX = event.x
                downY = event.y
                axis = AxisLock.NONE
                pinched = false
                dragsHere = verticalDrag != null && startsDrag(event.x, event.y)
                // Until the drag picks its direction, keep it from a parent that would turn the
                // page: a pannable page may pan, and a vertical drag must not turn it.
                parent?.requestDisallowInterceptTouchEvent(canPan() || dragsHere)
            }
            MotionEvent.ACTION_POINTER_DOWN -> if (axis != AxisLock.VERTICAL) pinched = true
            MotionEvent.ACTION_POINTER_UP -> {
                // The drag goes on with a finger still down, from where that finger is.
                val up = event.actionIndex
                if (event.getPointerId(up) == activePointer) {
                    val next = if (up == 0) 1 else 0
                    activePointer = event.getPointerId(next)
                    lastX = event.getX(next)
                    lastY = event.getY(next)
                }
            }
            MotionEvent.ACTION_MOVE -> handleMove(event)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (axis == AxisLock.VERTICAL) verticalDrag?.end()
                axis = AxisLock.NONE
                parent?.requestDisallowInterceptTouchEvent(false)
            }
        }
        return true
    }

    /**
     * Follows the finger the drag moves with. A vertical lock moves brightness whatever other
     * fingers do; a gesture that has pinched never locks an axis.
     */
    private fun handleMove(event: MotionEvent) {
        val index = event.findPointerIndex(activePointer)
        if (index < 0) return
        val x = event.getX(index)
        val y = event.getY(index)
        if (axis == AxisLock.VERTICAL) {
            verticalDrag?.move(TurnFrame.deviceY(turn, x - lastX, y - lastY))
        } else if (scaleDetector.isInProgress) {
            parent?.requestDisallowInterceptTouchEvent(true)
        } else if (event.pointerCount == 1) {
            val dx = x - lastX
            val dy = y - lastY
            if (canPan()) {
                // Pan while there is room in the dominant direction; at an edge hand the
                // gesture back so the pager / list can move to the next page.
                val horizontal = abs(dx) >= abs(dy)
                val room = if (horizontal) roomX(dx) else roomY(dy)
                parent?.requestDisallowInterceptTouchEvent(room)
                if (room) {
                    panned = true
                    matrix.postTranslate(if (roomX(dx)) dx else 0f, if (roomY(dy)) dy else 0f)
                    // Still as they were before the move.
                    val fromX = values[Matrix.MTRANS_X]
                    val fromY = values[Matrix.MTRANS_Y]
                    clamp()
                    matrix.getValues(values)
                    pannedX += abs(values[Matrix.MTRANS_X] - fromX)
                    pannedY += abs(values[Matrix.MTRANS_Y] - fromY)
                    applyMatrix()
                }
            } else if (dragsHere && verticalDrag != null && axis == AxisLock.NONE && !pinched) {
                axis = AxisLock.decide(TurnFrame.deviceX(turn, x - downX, y - downY), TurnFrame.deviceY(turn, x - downX, y - downY), touchSlop)
                when (axis) {
                    AxisLock.VERTICAL -> verticalDrag?.start()
                    AxisLock.HORIZONTAL -> parent?.requestDisallowInterceptTouchEvent(false)
                    AxisLock.NONE -> return
                }
            }
        }
        lastX = x
        lastY = y
    }

    /** True when a finger down at ([x], [y]) may start a [verticalDrag]: on the image shown, outside the system's gesture areas. */
    private fun startsDrag(x: Float, y: Float): Boolean {
        val w = contentW()
        val h = contentH()
        if (w <= 0f || h <= 0f) return false
        matrix.getValues(values)
        val left = values[Matrix.MTRANS_X]
        val top = values[Matrix.MTRANS_Y]
        // The view's own origin in the window, wherever a turn put it.
        getLocationInWindow(windowAt)
        val root = rootView
        return BrightnessStart.allowedAt(
            x, y, left, top, left + w * values[Matrix.MSCALE_X], top + h * values[Matrix.MSCALE_Y],
            windowAt[0] + TurnFrame.deviceX(turn, x, y), windowAt[1] + TurnFrame.deviceY(turn, x, y),
            root.width, root.height, gestureEdges()
        )
    }

    /** The system's gesture areas (back edges, home strip) of the window, each as far in as the system or its mandatory areas reach. */
    private fun windowGestureEdges(): BrightnessStart.Edges {
        val insets = rootWindowInsets ?: return BrightnessStart.Edges.NONE
        return when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> {
                val g = insets.getInsets(WindowInsets.Type.systemGestures() or WindowInsets.Type.mandatorySystemGestures())
                BrightnessStart.Edges(g.left, g.top, g.right, g.bottom)
            }
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> {
                @Suppress("DEPRECATION")
                val a = insets.systemGestureInsets
                @Suppress("DEPRECATION")
                val b = insets.mandatorySystemGestureInsets
                BrightnessStart.Edges(maxOf(a.left, b.left), maxOf(a.top, b.top), maxOf(a.right, b.right), maxOf(a.bottom, b.bottom))
            }
            else -> BrightnessStart.Edges.NONE
        }
    }

    internal companion object {
        private const val TAG = "ZoomImageView"
        private const val EDGE_SLOP = 2f

        /** Scale error below which the content counts as 1:1. */
        private const val ONE_TO_ONE = 1e-4f

        /** Rewrites the views' AGSL; tests swap in their host's dialect. */
        internal var shaderDialect: (String) -> String = { it }

        /** The sharpening shader copies of kept pages are drawn through ([sharpCopier]): made once, used on the main thread. */
        private var copyShader: PageShader? = null

        private const val SHADER_SLOTS = 6

        /** How long the view must be still before it renders its detail. */
        private const val SETTLE_MS = 150L

        /** How long [scrollPage] glides. */
        private const val SCROLL_MS = 250

        /** Rows of one band ([updateBands]): 7.5 MB of ARGB at 1848 px wide. */
        const val BAND_HEIGHT = 1024

        /** How far past its bitmap's size a page must show for its bands to be drawn. */
        private const val BAND_SLACK = 0.02f

        /** Screens above and below what shows whose bands are rendered and kept ([updateBands]). */
        private const val WANT_BEFORE = 0.25
        private const val WANT_AFTER = 1.0
        private const val KEEP_BEFORE = 0.5
        private const val KEEP_AFTER = 1.5

        /** Bands of [step] rows, of [count], that rows [from] until [to] of a page touch. */
        fun bandRange(from: Double, to: Double, step: Int, count: Int): IntRange {
            if (to <= from || step <= 0 || count <= 0) return IntRange.EMPTY
            val first = floor(from / step).toInt().coerceAtLeast(0)
            val last = (ceil(to / step).toInt() - 1).coerceAtMost(count - 1)
            return first..last
        }

        /**
         * Where a glide headed to offset [glideTo] on a page shown [oldShownH] tall ends once the
         * page shows [shownH] tall, within [bottom]..0: its bottom end when [toBottom], else the
         * same rows of the page; [glideTo] itself when the old page showed no height.
         */
        fun glideTarget(glideTo: Float, toBottom: Boolean, oldShownH: Float, shownH: Float, bottom: Float): Float {
            val to = when {
                toBottom -> bottom
                oldShownH > 0f -> glideTo * shownH / oldShownH
                else -> glideTo
            }
            return to.coerceIn(minOf(bottom, 0f), 0f)
        }

        /** The scale [mode] fits a [drawableW] x [drawableH] drawable into a [viewW] x [viewH] view at; not for [FitMode.STRETCH]. */
        fun fittedScale(mode: FitMode, viewW: Float, viewH: Float, drawableW: Float, drawableH: Float): Float = when (mode) {
            FitMode.WIDTH -> viewW / drawableW
            FitMode.HEIGHT -> viewH / drawableH
            else -> minOf(viewW / drawableW, viewH / drawableH)
        }

        /**
         * The rectangle ([left], [top], [right], [bottom]) less [hole], as up to four
         * bands: full-width above and below the hole, and beside it at its height.
         */
        fun bandsAround(left: Float, top: Float, right: Float, bottom: Float, hole: RectF): List<RectF> {
            val l = hole.left.coerceIn(left, right)
            val r = hole.right.coerceIn(left, right)
            val t = hole.top.coerceIn(top, bottom)
            val b = hole.bottom.coerceIn(top, bottom)
            if (l >= r || t >= b) return listOf(RectF(left, top, right, bottom))
            return listOf(
                RectF(left, top, right, t),
                RectF(left, b, right, bottom),
                RectF(left, t, l, b),
                RectF(r, t, right, b)
            ).filter { it.left < it.right && it.top < it.bottom }
        }

        /**
         * The translations a fling may move content [content] px long through in a view
         * [view] px long: from its far edge to its near one, or only [trans] where it fits.
         */
        fun flingRange(content: Float, view: Float, trans: Float): IntRange =
            if (content <= view + EDGE_SLOP) trans.roundToInt()..trans.roundToInt()
            else (view - content).roundToInt()..0

        /**
         * True when matrix [values] draw at 1:1, which they are then snapped to: scale
         * exactly 1 and the translation on whole pixels.
         */
        fun snapOneToOne(values: FloatArray): Boolean {
            val oneToOne = abs(values[Matrix.MSCALE_X] - 1f) < ONE_TO_ONE && abs(values[Matrix.MSCALE_Y] - 1f) < ONE_TO_ONE &&
                values[Matrix.MSKEW_X] == 0f && values[Matrix.MSKEW_Y] == 0f
            if (oneToOne) {
                values[Matrix.MSCALE_X] = 1f
                values[Matrix.MSCALE_Y] = 1f
                values[Matrix.MTRANS_X] = values[Matrix.MTRANS_X].roundToInt().toFloat()
                values[Matrix.MTRANS_Y] = values[Matrix.MTRANS_Y].roundToInt().toFloat()
            }
            return oneToOne
        }
    }
}
