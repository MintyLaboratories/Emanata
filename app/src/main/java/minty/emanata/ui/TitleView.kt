package minty.emanata.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Shader
import android.text.Layout
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import android.text.TextUtils
import android.util.AttributeSet
import android.view.View
import android.widget.TextView
import com.google.android.material.color.MaterialColors
import minty.emanata.R
import minty.emanata.data.TitleDisplay
import minty.emanata.util.listed
import kotlin.math.ceil

/**
 * An entry's title as [mode] says, from the row's start whichever way its own letters run,
 * with an optional [detail] at the row's end on the title's last line, in small gray tabular
 * digits (start is the left, in a right-to-left layout the right):
 * - single-line modes cut the title before the detail;
 * - [TitleDisplay.DOUBLE] wraps its second line around the detail ("…" just before
 *   it when full), or puts the detail on a line of its own when the title fills its
 *   only line;
 * - moving titles scroll in their own area, faded at the cut edges, while the
 *   detail stays put; only titles that overflow move, all off one [clock];
 * - a hidden title leaves the detail alone, at the row's end.
 * In a [Compact] window a word wider than the line breaks where it reads well ([NameBreaks]).
 * With [reserve] the view is always as tall as the mode's lines, so grid cells match;
 * an empty (not null) [detail] then holds a hidden title's line.
 */
class TitleView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var text: CharSequence = ""
        set(value) {
            if (field == value) return
            field = value
            relayout()
            describe()
        }

    var mode = TitleDisplay.DOUBLE
        set(value) {
            if (field == value) return
            field = value
            relayout()
        }

    var detail: CharSequence? = null
        set(value) {
            if (field?.toString() == value?.toString()) return
            field = value
            relayout()
            describe()
        }

    /** Keep the height of the mode's full line count, whatever the title needs. */
    var reserve = false
        set(value) {
            if (field == value) return
            field = value
            requestLayout()
        }

    /** Drives moving titles; without one they hold still. */
    var clock: TitleClock? = null
        set(value) {
            if (field === value) return
            field?.remove(this)
            field = value
            updateMotion()
        }

    private val titlePaint: TextPaint
    private val detailPaint: TextPaint
    private val density = resources.displayMetrics.density
    private val gap = DETAIL_GAP_DP * density
    private val fade = FADE_DP * density
    private val fadePaint = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_OUT) }
    private var leftFade: LinearGradient? = null
    private var rightFade: LinearGradient? = null
    private var fadeFrom = Float.NaN
    private var fadeTo = Float.NaN

    /** The title as laid out for static modes, or one unbroken line for moving ones. */
    private var layout: Layout? = null
    private var laidWidth = -1

    /** Laid out for a right-to-left row: the title from the right, the detail at the left. */
    private var mirrored = false

    /** How wide the title's area is, from the row's start (the detail sits past it), and whether the detail has its own line. */
    private var areaWidth = 0f
    private var detailOwnLine = false
    private var detailWidth = 0f

    /** For moving titles: the unbroken title width, how far it overflows, and its separator. */
    private var fullWidth = 0f
    private var overflow = 0f
    private var separatorWidth = 0f

    /** Milliseconds this title's glide takes; 0 when it fits. */
    var travelMs = 0L
        private set

    /** The scroll offset last drawn, NaN before any. */
    private var drawnOffset = Float.NaN

    init {
        val a = context.obtainStyledAttributes(attrs, ATTRS)
        val appearance = a.getResourceId(0, R.style.TextAppearance_Emanata_ItemTitle)
        @SuppressLint("ResourceType") // 1 indexes ATTRS, not an R.styleable array.
        val size = a.getDimension(1, 0f)
        a.recycle()
        titlePaint = paintFrom(appearance).apply { if (size > 0f) textSize = size }
        detailPaint = paintFrom(R.style.TextAppearance_Emanata_ItemSubtitle).apply {
            textSize = titlePaint.textSize * DETAIL_SCALE
            color = MaterialColors.getColor(this@TitleView, com.google.android.material.R.attr.colorOnSurfaceVariant)
            fontFeatureSettings = "tnum"
        }
        separatorWidth = titlePaint.measureText(TitleMotion.MARQUEE_SEPARATOR)
    }

    /** A paint set up as a text view with [appearance] would draw. */
    private fun paintFrom(appearance: Int): TextPaint {
        val probe = TextView(context)
        probe.setTextAppearance(appearance)
        return TextPaint(probe.paint).apply {
            isAntiAlias = true
            color = probe.currentTextColor
        }
    }

    /** The width [text] takes as [detail]. */
    fun measureDetail(text: String): Float = detailPaint.measureText(text)

    private val lineHeight: Int get() = titlePaint.getFontMetricsInt(null)

    private val lines: Int get() = when (mode) {
        TitleDisplay.HIDDEN -> {
            val d = detail
            if (d == null || (d.isEmpty() && !reserve)) 0 else 1
        }
        TitleDisplay.DOUBLE -> 2
        else -> 1
    }

    /** The title's lines as laid out, "…" where cut; for tests. */
    internal val shownLines: List<String>
        get() = layout?.let { l -> (0 until l.lineCount).map { l.text.substring(l.getLineStart(it), l.getLineEnd(it)) } }.orEmpty()

    /** Says the title, then the detail, as drawn: both are out of screen readers' reach. */
    private fun describe() {
        contentDescription = listOfNotNull(text, detail).filter { it.isNotEmpty() }.listed(context)
    }

    private fun relayout() {
        laidWidth = -1
        requestLayout()
        invalidate()
    }

    override fun onRtlPropertiesChanged(layoutDirection: Int) {
        super.onRtlPropertiesChanged(layoutDirection)
        if (laidWidth >= 0 && mirrored != (layoutDirection == LAYOUT_DIRECTION_RTL)) relayout()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        build(width - paddingLeft - paddingRight)
        val content = when {
            reserve || mode != TitleDisplay.DOUBLE -> lines * lineHeight
            detailOwnLine -> 2 * lineHeight
            else -> layout?.height ?: lineHeight
        }
        setMeasuredDimension(width, resolveSize(content + paddingTop + paddingBottom, heightMeasureSpec))
    }

    /** Lays the title out [width] px wide. */
    private fun build(width: Int) {
        if (width == laidWidth) return
        laidWidth = width
        mirrored = layoutDirection == LAYOUT_DIRECTION_RTL
        val detailText = detail?.takeIf { it.isNotEmpty() }
        detailWidth = detailText?.let { detailPaint.measureText(it, 0, it.length) } ?: 0f
        val beside = if (detailText != null) detailWidth + gap else 0f
        areaWidth = (width - beside).coerceAtLeast(0f)
        detailOwnLine = false
        overflow = 0f
        travelMs = 0L
        val w = width.coerceAtLeast(0)
        layout = when (mode) {
            TitleDisplay.HIDDEN -> null
            TitleDisplay.SINGLE -> line(TextUtils.ellipsize(text, titlePaint, areaWidth, TextUtils.TruncateAt.END), w)
            TitleDisplay.MIDDLE -> line(TextUtils.ellipsize(text, titlePaint, areaWidth, TextUtils.TruncateAt.MIDDLE), w)
            TitleDisplay.DOUBLE -> double(w, beside)
            TitleDisplay.BOUNCE, TitleDisplay.MARQUEE -> {
                fullWidth = Layout.getDesiredWidth(text, titlePaint)
                overflow = (fullWidth - areaWidth).coerceAtLeast(0f)
                clock?.let { travelMs = TitleMotion.travelMs(overflow, it.speed) }
                val whole = ceil(fullWidth).toInt() + 1
                // One that fits stands as a still title does; one that moves is placed as drawn.
                if (overflow > 0f) line(text, whole, atStart = false) else line(text, maxOf(w, whole))
            }
        }
        updateMotion()
    }

    /** Lays [text] out [width] px wide, its lines at the row's start, or without [atStart] where the text's own direction begins. */
    private fun builder(text: CharSequence, width: Int, atStart: Boolean = true): StaticLayout.Builder {
        // As a text view does: letters set a text's direction; one without any follows the row.
        val direction = if (mirrored) TextDirectionHeuristics.FIRSTSTRONG_RTL else TextDirectionHeuristics.FIRSTSTRONG_LTR
        val along = !atStart || direction.isRtl(text, 0, text.length) == mirrored
        return StaticLayout.Builder.obtain(text, 0, text.length, titlePaint, width.coerceAtLeast(1))
            .setTextDirection(direction)
            .setAlignment(if (along) Layout.Alignment.ALIGN_NORMAL else Layout.Alignment.ALIGN_OPPOSITE)
            .setIncludePad(false)
    }

    private fun line(text: CharSequence, width: Int, atStart: Boolean = true): Layout = builder(text, width, atStart).setMaxLines(1).build()

    /** Two lines, the second shortened by [beside] for the detail; the detail gets a line of its own when needed. */
    private fun double(width: Int, beside: Float): Layout {
        val shortened = (width - beside).toInt().coerceAtLeast(1)
        if (Layout.getDesiredWidth(text, titlePaint) <= shortened) return line(text, width)
        val laid = if (Compact.of(resources)) wrapped(width, shortened, beside) else twoLines(text, width, beside, cut = true)
        // One full line leaves no room beside it: the detail goes below.
        if (laid.lineCount == 1 && beside > 0f) detailOwnLine = true
        return laid
    }

    /** [text] over two lines (over all it needs without [cut]), the second [beside] shorter; words hyphenated when [hyphens]. */
    private fun twoLines(text: CharSequence, width: Int, beside: Float, cut: Boolean, hyphens: Boolean = false): StaticLayout {
        val builder = builder(text, width)
        if (cut) builder.setMaxLines(2).setEllipsize(TextUtils.TruncateAt.END)
        if (hyphens) builder.setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NORMAL)
        if (beside > 0f) {
            val indents = intArrayOf(0, ceil(beside).toInt())
            if (mirrored) builder.setIndents(indents, null) else builder.setIndents(null, indents)
        }
        return builder.build()
    }

    /** The title on two lines, a word wider than a line broken at a good place ([NameBreaks]), else hyphenated. */
    private fun wrapped(width: Int, shortened: Int, beside: Float): StaticLayout {
        val marked = NameBreaks.mark(text.toString(), shortened.toFloat(), titlePaint::measureText)
        val whole = twoLines(marked, width, beside, cut = false, hyphens = true)
        if (whole.lineCount <= 2) return whole
        // Cut, the second line would end in both "…" and a hyphen: the first line's break is spelled out instead.
        val split = NameBreaks.spellOut(marked, whole.getLineEnd(0)) { titlePaint.measureText(it) <= width }
        return twoLines(split, width, beside, cut = true)
    }

    private val moving: Boolean get() = mode.animated && overflow > 0f && clock != null

    private fun updateMotion() {
        val c = clock ?: return
        if (moving && isAttachedToWindow) c.add(this) else c.remove(this)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        updateMotion()
    }

    override fun onDetachedFromWindow() {
        clock?.remove(this)
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val left = paddingLeft.toFloat()
        val top = paddingTop.toFloat()
        val right = (width - paddingRight).toFloat()
        val l = layout
        if (l != null) {
            if (moving) drawMoving(canvas, l, if (mirrored) right - areaWidth else left, top) else drawStatic(canvas, l, left, top)
        }
        val d = detail?.takeIf { it.isNotEmpty() } ?: return
        val line = when {
            l == null -> 0
            detailOwnLine -> 1
            mode == TitleDisplay.DOUBLE -> l.lineCount - 1
            else -> 0
        }
        val baseline = top + baselineOf(l, line)
        canvas.drawText(d, 0, d.length, if (mirrored) left else right - detailWidth, baseline, detailPaint)
    }

    /** Baseline of [line], counted from the top of the content. */
    private fun baselineOf(l: Layout?, line: Int): Float {
        if (l != null && line < l.lineCount) return l.getLineBaseline(line).toFloat()
        val fm = titlePaint.fontMetricsInt
        return (line * lineHeight - fm.ascent).toFloat()
    }

    private fun drawStatic(canvas: Canvas, l: Layout, left: Float, top: Float) {
        canvas.save()
        canvas.translate(left, top)
        l.draw(canvas)
        canvas.restore()
    }

    /** How far the moving title is scrolled now by [c]. */
    private fun offsetAt(c: TitleClock): Float =
        if (mode == TitleDisplay.MARQUEE) {
            TitleMotion.marqueeOffset(c.elapsed, c.speed, fullWidth + separatorWidth)
        } else {
            TitleMotion.bounceOffset(c.local, overflow, c.speed, c.cycleTravel)
        }

    /** Redraws when the clock moved the title since it was last drawn. */
    fun tick() {
        val c = clock ?: return
        if (moving && offsetAt(c) != drawnOffset) invalidate()
    }

    /** Milliseconds until the clock next moves this title: 0 while it moves. */
    fun stillMs(): Long {
        val c = clock ?: return Long.MAX_VALUE
        return when {
            !moving -> Long.MAX_VALUE
            mode == TitleDisplay.MARQUEE -> 0L
            else -> TitleMotion.bounceStillMs(c.local, travelMs, c.cycleTravel)
        }
    }

    /** The title scrolled in its area from [left]: from where its text begins, a right-to-left one from its right end. */
    private fun drawMoving(canvas: Canvas, l: Layout, left: Float, top: Float) {
        val c = clock ?: return
        val marquee = mode == TitleDisplay.MARQUEE
        val loop = fullWidth + separatorWidth
        val offset = offsetAt(c)
        drawnOffset = offset
        val fromRight = l.getParagraphDirection(0) == Layout.DIR_RIGHT_TO_LEFT
        val right = left + areaWidth
        val bottom = top + lineHeight
        val save = canvas.saveLayer(left, top, right, bottom, null)
        canvas.clipRect(left, top, right, bottom)
        canvas.save()
        canvas.translate(if (fromRight) right - l.width + offset else left - offset, top)
        l.draw(canvas)
        if (marquee) {
            canvas.drawText(TitleMotion.MARQUEE_SEPARATOR, if (fromRight) l.width - loop else fullWidth, l.getLineBaseline(0).toFloat(), titlePaint)
            canvas.translate(if (fromRight) -loop else loop, 0f)
            l.draw(canvas)
        }
        canvas.restore()
        fades(left, right)
        val before = marquee || offset > 0f
        val after = marquee || offset < overflow
        if (if (fromRight) after else before) {
            fadePaint.shader = leftFade
            canvas.drawRect(left, top, left + fade, bottom, fadePaint)
        }
        if (if (fromRight) before else after) {
            fadePaint.shader = rightFade
            canvas.drawRect(right - fade, top, right, bottom, fadePaint)
        }
        canvas.restoreToCount(save)
    }

    /** Edge fades for an area from [left] to [right]: opaque at the edge, clear inside. */
    private fun fades(left: Float, right: Float) {
        if (fadeFrom == left && fadeTo == right) return
        fadeFrom = left
        fadeTo = right
        leftFade = LinearGradient(left, 0f, left + fade, 0f, Color.BLACK, Color.TRANSPARENT, Shader.TileMode.CLAMP)
        rightFade = LinearGradient(right - fade, 0f, right, 0f, Color.TRANSPARENT, Color.BLACK, Shader.TileMode.CLAMP)
    }

    private companion object {
        /** `android:textAppearance` and `android:textSize`, in the ascending order styled attributes need. */
        val ATTRS = intArrayOf(android.R.attr.textAppearance, android.R.attr.textSize)
        const val DETAIL_SCALE = 0.85f
        const val DETAIL_GAP_DP = 6f
        const val FADE_DP = 12f
    }
}
