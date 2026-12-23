package minty.emanata.ui

import minty.emanata.data.ToolbarButton

/** Whether the library toolbar has room for each of its buttons beside a title, free of Android types. */
internal object ToolbarRoom {
    /** A button's width, the ⋮ button's too. */
    private const val BUTTON_DP = 48

    /** The space before the title. */
    private const val START_DP = 16

    /** The width a title keeps at normal text size in the system font: about 18 letters. */
    private const val TITLE_DP = 180

    /** The buttons that share one in a toolbar out of room. */
    val SORT_FILTER = setOf(ToolbarButton.SORT, ToolbarButton.FILTER)

    /** True when Sort and Filter, both among [buttons], share one button in a window [widthDp] wide at [textScale] (see [tight]). */
    fun sharesSortAndFilter(buttons: List<ToolbarButton>, widthDp: Int, textScale: Float): Boolean =
        buttons.containsAll(SORT_FILTER) && tight(widthDp, buttons.size, textScale)

    /**
     * True when [buttons] buttons and ⋮ in a window [widthDp] wide leave the title less than it
     * keeps at [textScale], how wide text runs beside normal text in the system font. It depends on the window alone,
     * so buttons stay put from folder to folder.
     */
    fun tight(widthDp: Int, buttons: Int, textScale: Float): Boolean =
        widthDp - START_DP - (buttons + 1) * BUTTON_DP < TITLE_DP * textScale
}
