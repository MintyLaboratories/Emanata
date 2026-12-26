package minty.emanata.ui

import android.content.Context
import android.util.AttributeSet
import android.util.TypedValue
import com.google.android.material.textview.MaterialTextView

/** A text whose letters shrink where its widest word would not fit on a line, to the size at which it does. */
class WholeWordsText @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : MaterialTextView(context, attrs) {

    /** The size as styled, and the one last shrunk to; pixels. */
    private var full = textSize
    private var shrunk = 0f

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        if (MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED) fit(MeasureSpec.getSize(widthMeasureSpec) - compoundPaddingLeft - compoundPaddingRight)
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    private fun fit(room: Int) {
        if (textSize != shrunk) full = textSize else size(full)
        shrunk = 0f
        val widest = WholeWords.widest(this)
        if (room <= 0 || widest <= room) return
        // A little less than in proportion: glyphs are rounded.
        size(full * room / widest * 0.98f)
        shrunk = textSize
    }

    private fun size(px: Float) = setTextSize(TypedValue.COMPLEX_UNIT_PX, px)
}
