package minty.emanata.ui

import android.content.res.Resources

/**
 * Windows whose shorter side is under [LIMIT_DP] (a phone either way up, a narrow split
 * screen) get the phone layouts; wider ones, a tablet's, keep theirs.
 */
internal object Compact {
    const val LIMIT_DP = 600

    /** The text scale over which two texts beside each other are too wide for a phone. */
    const val LARGE_TEXT = 1.3f

    fun of(res: Resources): Boolean = res.configuration.smallestScreenWidthDp < LIMIT_DP

    /** How much larger than normal text shows; never less than 1. */
    fun textScale(res: Resources): Float = res.configuration.fontScale.coerceAtLeast(1f)
}
