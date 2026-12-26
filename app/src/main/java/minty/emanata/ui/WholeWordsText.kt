package minty.emanata.ui

import android.content.Context
import android.util.AttributeSet
import androidx.appcompat.widget.AppCompatCheckedTextView
import com.google.android.material.button.MaterialButton
import com.google.android.material.textview.MaterialTextView

// Each asks to be measured for every new text: a text view leaves that out where the new one is as high.

/** A text whose words stay whole at large text ([WholeWordsSize]). */
class WholeWordsText @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : MaterialTextView(context, attrs) {
    private val size = WholeWordsSize(this)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        size.fit(widthMeasureSpec)
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    override fun onTextChanged(text: CharSequence?, start: Int, before: Int, after: Int) {
        super.onTextChanged(text, start, before, after)
        requestLayout()
    }
}

/** A choice of a dialog's list whose words stay whole at large text ([WholeWordsSize]). */
class WholeWordsChoice @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : AppCompatCheckedTextView(context, attrs) {
    private val size = WholeWordsSize(this)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        size.fit(widthMeasureSpec)
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    override fun onTextChanged(text: CharSequence?, start: Int, before: Int, after: Int) {
        super.onTextChanged(text, start, before, after)
        requestLayout()
    }
}

/** A button whose name's words stay whole at large text ([WholeWordsSize]). */
class WholeWordsButton @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : MaterialButton(context, attrs) {
    private val size = WholeWordsSize(this)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        size.fit(widthMeasureSpec)
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    override fun onTextChanged(text: CharSequence?, start: Int, before: Int, after: Int) {
        super.onTextChanged(text, start, before, after)
        requestLayout()
    }
}
