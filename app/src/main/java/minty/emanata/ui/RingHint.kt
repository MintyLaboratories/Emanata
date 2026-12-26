package minty.emanata.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.MotionEvent
import android.view.View
import android.view.ViewOutlineProvider
import androidx.annotation.DrawableRes
import androidx.appcompat.content.res.AppCompatResources
import minty.emanata.theme.UiFont
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt

/** Sets a hint's words: an option's name, small, over "now→next", the next value bold. */
internal class RingHintText(context: Context) {
    private val typeface = UiFont.typeface(context)
    private val rtl = context.resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL
    private val arrow = if (rtl) "←" else "→"

    /** How many texts were laid out so far; for tests. */
    internal var laid = 0
        private set

    /** A hint's [name] and [value], laid out, and the room they need. */
    class Words(val name: StaticLayout, val value: StaticLayout) {
        val width = ceil(max(widthOf(name), widthOf(value)))
        val height = (name.height + value.height).toFloat()

        private fun widthOf(layout: StaticLayout) = (0 until layout.lineCount).maxOf { layout.getLineMax(it) }
    }

    /**
     * [name] over the fullest of [forms] that takes the fewest lines, no more than [words]
     * allows, the value [size] tall and nothing wider than [max]; null where they do not fit.
     * A value with no next is bold when [bold].
     */
    fun set(name: String, forms: List<RingValue>, size: Float, max: Float, words: RingWords, bold: Boolean = false, colors: RingColors.Hint? = null): Words? {
        val cut = words == RingWords.CUT
        val title = lay(name, size * NAME_SIZE, max, words.title, cut, colors?.name)
        if (!cut && !whole(title, words.title)) return null
        val values = forms.map { text(it, bold, colors) }
        val whole = values.map { lay(it, size, max, words.value, cut = false, colors?.now) }.filter { whole(it, words.value) }
        val value = whole.minByOrNull { it.lineCount } ?: if (cut) lay(values.last(), size, max, words.value, cut = true, colors?.now) else return null
        return Words(title, value)
    }

    private fun lay(text: CharSequence, size: Float, max: Float, lines: Int, cut: Boolean, color: Int?): StaticLayout {
        laid++
        // The layout keeps its paint: one of its own.
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).also {
            it.typeface = typeface
            it.textSize = size
            if (color != null) it.color = color
        }
        return StaticLayout.Builder.obtain(text, 0, text.length, paint, max.toInt())
            .setIncludePad(false)
            .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
            .setTextDirection(if (rtl) TextDirectionHeuristics.RTL else TextDirectionHeuristics.LTR)
            .apply { if (cut) setMaxLines(lines).setEllipsize(TextUtils.TruncateAt.END) }
            .build()
    }

    /** "now→next", a line may break after the arrow; or the current value alone. */
    private fun text(value: RingValue, bold: Boolean, colors: RingColors.Hint?): CharSequence = SpannableStringBuilder().apply {
        append(value.current)
        if (value.next != null) append(arrow).append(BREAK)
        val from = if (value.next != null) length else 0
        value.next?.let(::append)
        if (value.next == null && !bold) return@apply
        setSpan(StyleSpan(Typeface.BOLD), from, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        if (colors != null) setSpan(ForegroundColorSpan(colors.next), from, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    /** True when [layout] takes at most [lines], none ending inside a word. */
    private fun whole(layout: StaticLayout, lines: Int): Boolean {
        val text = layout.text
        return layout.lineCount <= lines && (0 until layout.lineCount - 1).none { line ->
            val end = layout.getLineEnd(line)
            inWord(text[end - 1]) && inWord(text[end])
        }
    }

    /** Whether [c] is part of a word that no line may split; Japanese, Chinese and Korean break anywhere. */
    private fun inWord(c: Char) = c.isLetterOrDigit() && c < '\u2E80'

    companion object {
        /** The name's size as a share of the value's. */
        const val NAME_SIZE = 0.85f

        /** Where a value may break: after its arrow. */
        private const val BREAK = '\u200B'
    }
}

/**
 * The view ring's one hint: a pill with the option's icon, its name and "now→next", in one
 * place and width ([place]), as tall as its words. What it shows is made ready beforehand
 * ([ready]). Not there for touches or TalkBack: the section says the same.
 */
@SuppressLint("ViewConstructor") // Made in code only.
internal class RingHint(context: Context, private val place: RingHintPlace) : View(context) {
    private val dp = resources.displayMetrics.density
    private val rtl = resources.configuration.layoutDirection == LAYOUT_DIRECTION_RTL
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var content: Content? = null

    /** An option's [icon], tinted and in its place, and [words] in [colors], on a pill between [top] and [bottom] in this view. */
    class Content(val icon: Drawable, val words: RingHintText.Words, val colors: RingColors.Hint, val top: Float, val bottom: Float) {
        val tall = bottom - top
    }

    /** The words as they show: name, line break, value; empty while hidden. */
    val text: String get() = shown?.let { "${it.name.text}\n${it.value.text}".replace("\u200B", "") }.orEmpty()

    /** The words' layouts while they show; for tests. */
    internal val shown: RingHintText.Words? get() = content?.words?.takeIf { visibility == VISIBLE }

    init {
        visibility = INVISIBLE
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        elevation = ELEVATION_DP * dp
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) =
                outline.setRoundRect(0, (content?.top ?: 0f).roundToInt(), width, (content?.bottom ?: 0f).roundToInt(), CORNER_DP * dp)
        }
    }

    /** [words] beside [icon] in [colors], ready to [show]. */
    fun ready(@DrawableRes icon: Int, words: RingHintText.Words, colors: RingColors.Hint): Content {
        val tall = max(RingPlan.HINT_DP * dp, words.height + RingPlan.HINT_PAD_DP * dp)
        val top = place.shown(tall).top - place.box.top
        val bottom = top + tall
        val drawable = AppCompatResources.getDrawable(context, icon)!!.mutate().apply {
            val r = ICON_DP * dp / 2
            val x = iconAt()
            val y = (top + bottom) / 2
            setBounds((x - r).roundToInt(), (y - r).roundToInt(), (x + r).roundToInt(), (y + r).roundToInt())
            setTint(colors.disc.on)
        }
        return Content(drawable, words, colors, top, bottom)
    }

    /** Shows [content]; its shadow is made anew only for another height. */
    fun show(content: Content) {
        val was = this.content
        this.content = content
        visibility = VISIBLE
        if (was === content) return
        if (was?.top != content.top || was.bottom != content.bottom) invalidateOutline()
        invalidate()
    }

    fun hide() {
        visibility = INVISIBLE
    }

    /** Moves on ahead of a finger at [dx], [dy] from the hub. */
    fun follow(dx: Float, dy: Float) {
        val tall = content?.tall ?: 0f
        translationX = place.aside(dx, dy, tall)
        translationY = place.up(dx, dy, tall)
    }

    /** Goes back to its place. */
    fun settle() {
        translationX = 0f
        translationY = 0f
    }

    /** The icon's middle, at the hint's start. */
    private fun iconAt() = (DISC_AT_DP * dp).let { if (rtl) place.box.width - it else it }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) =
        setMeasuredDimension(ceil(place.box.width).toInt(), ceil(place.box.height).toInt())

    override fun onDraw(canvas: Canvas) {
        val content = content ?: return
        val words = content.words
        val colors = content.colors
        paint.color = colors.fill
        canvas.drawRoundRect(0f, content.top, place.box.width, content.bottom, CORNER_DP * dp, CORNER_DP * dp, paint)
        paint.color = colors.disc.fill
        canvas.drawCircle(iconAt(), (content.top + content.bottom) / 2, DISC_DP * dp, paint)
        content.icon.draw(canvas)
        val at = RingPlan.HINT_ICON_DP * dp
        canvas.save()
        canvas.translate(if (rtl) place.box.width - at - words.name.width else at, content.top + (content.tall - words.height) / 2)
        words.name.draw(canvas)
        canvas.translate(0f, words.name.height.toFloat())
        words.value.draw(canvas)
        canvas.restore()
    }

    /** A touch on the pill does nothing; beside it, it goes to what lies beneath. */
    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean = visibility == VISIBLE && content?.let { event.y in it.top..it.bottom } == true

    private companion object {
        const val CORNER_DP = 28f
        const val DISC_AT_DP = 28f
        const val DISC_DP = 21f
        const val ICON_DP = 24f
        const val ELEVATION_DP = 3f
    }
}
