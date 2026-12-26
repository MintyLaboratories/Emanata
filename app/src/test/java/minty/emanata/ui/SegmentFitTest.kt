package minty.emanata.ui

import android.app.Application
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.view.View.MeasureSpec
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.core.view.children
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.button.MaterialButton
import minty.emanata.R
import minty.emanata.util.Languages
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Every row of segmented buttons, in every language, on phones from 320 dp and at text sizes up to the largest. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SegmentFitTest {

    private fun groups(view: View): List<SegmentGroup> =
        if (view is SegmentGroup) listOf(view) else (view as? ViewGroup)?.children?.flatMap(::groups)?.toList().orEmpty()

    /** How [button]'s text is cut; null when all of it shows. */
    private fun cut(button: MaterialButton): String? {
        val layout = button.layout ?: return null
        val high = button.height - button.compoundPaddingTop - button.compoundPaddingBottom
        val wide = button.width - button.compoundPaddingLeft - button.compoundPaddingRight
        return when {
            layout.lineCount > button.maxLines -> "${layout.lineCount} lines of ${button.maxLines}"
            (0 until layout.lineCount).any { layout.getEllipsisCount(it) > 0 } -> "ends in …"
            layout.height > high + 1 -> "${layout.height} of $high high"
            (0 until layout.lineCount).any { layout.getLineMax(it) > wide + 1 } -> "wider than $wide"
            else -> null
        }
    }

    @Test
    fun noSegmentIsCutAndDirectionsBecomeArrows() {
        val wrong = ArrayList<String>()
        for (language in Languages.shipped) for (width in listOf(320, 360, 411, 640)) for (scale in listOf(1f, 1.3f, 2f)) {
            val tag = if (language.tag == "en-Qaaa") "b+en+Qaaa" else language.tag.replace("-", "-r")
            RuntimeEnvironment.setQualifiers("$tag-w${width}dp-h780dp-mdpi")
            RuntimeEnvironment.setFontScale(scale)
            val context = ContextThemeWrapper(ApplicationProvider.getApplicationContext(), R.style.Theme_Emanata)
            for (layout in listOf(R.layout.sheet_reader, R.layout.activity_theme, R.layout.dialog_share)) {
                val view = LayoutInflater.from(context).inflate(layout, null)
                // A dialog keeps 24 dp from each side of the screen.
                val room = if (layout == R.layout.dialog_share) width - 48 else width
                view.measure(MeasureSpec.makeMeasureSpec(room, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
                view.layout(0, 0, room, view.measuredHeight)
                for (group in groups(view).filter { it.width > 0 }) {
                    val name = context.resources.getResourceEntryName(group.id)
                    val at = "$name, ${language.tag}, $width dp at $scale"
                    val buttons = group.children.filterIsInstance<MaterialButton>().filter { it.visibility == View.VISIBLE }.toList()
                    buttons.forEach { b -> cut(b)?.let { wrong += "$at: ${b.text}: $it" } }
                    val form = if (group.orientation == LinearLayout.VERTICAL) "stacked" else if (buttons.any { it.icon != null }) "arrows" else "${buttons.maxOf { it.lineCount }} lines"
                    val heights = buttons.map { it.height }
                    if (form != "stacked" && heights.distinct().size > 1) wrong += "$at: heights $heights"
                    if (group.id != R.id.sheet_dir) continue
                    val names = listOf(R.string.reading_ltr, R.string.reading_rtl, R.string.reading_ttb).map(context::getString)
                    if (form == "stacked" || form == "2 lines") wrong += "$at: $form"
                    if (names != buttons.take(3).map { "${if (it.icon != null) it.contentDescription else it.text}" }) wrong += "$at: not named"
                    if (buttons[3].icon != null || "${buttons[3].text}" != context.getString(R.string.reading_auto)) wrong += "$at: Auto is not a word"
                }
            }
        }
        assertEquals("", wrong.joinToString("\n"))
    }
}
