package minty.emanata.data

import android.os.Build
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * How bright the screen is while reading: as the system has it ([auto]), or at [percent].
 *
 * Percentages run along the hybrid log-gamma curve, as Android's own brightness slider does:
 * equal steps look equal, and the same percentage is about as bright here as there.
 */
data class ScreenBrightness(val auto: Boolean = true, val percent: Int = DEFAULT) {

    /** The share of the screen's full brightness to ask for; null leaves it to the system. */
    val level: Float? get() = if (auto) null else levelOf(percent)

    companion object {
        const val MIN = 1
        const val MAX = 100
        const val DEFAULT = 50

        /** About the level at [MIN], the lowest. */
        val DARKEST = darkestOn(Build.VERSION.SDK_INT)

        /**
         * The least level to ask for on Android [sdk], never the 0 that may turn a screen off.
         * From 12L on, the system takes any level and shows none below the screen's own minimum. Android 11
         * drops one below that minimum, and 8 to 10 cut it to a whole step of 255.
         */
        internal fun darkestOn(sdk: Int): Float = if (sdk >= Build.VERSION_CODES.S_V2) 0.0005f else 0.004f

        /** The curve's constants (ITU-R BT.2100), for levels of 0 to [TOP]. */
        private const val KNEE = 0.5f
        private const val A = 0.17883277f
        private const val B = 0.28466892f
        private const val C = 0.55991073f
        private const val TOP = 12f

        /** The level, [DARKEST] to 1, at [percent]. */
        fun levelOf(percent: Int): Float {
            val at = percent.coerceIn(MIN, MAX) / MAX.toFloat()
            val curve = if (at <= KNEE) (at / KNEE) * (at / KNEE) else exp((at - C) / A) + B
            return (DARKEST + (1 - DARKEST) * curve / TOP).coerceIn(DARKEST, 1f)
        }

        /** The percentage nearest to [level], a share of the screen's full brightness; the reverse of [levelOf]. */
        fun percentOf(level: Float): Int {
            val curve = ((level - DARKEST) / (1 - DARKEST)).coerceIn(0f, 1f) * TOP
            val at = if (curve <= 1f) sqrt(curve) * KNEE else A * ln(curve - B) + C
            return (at * MAX).roundToInt().coerceIn(MIN, MAX)
        }
    }
}
