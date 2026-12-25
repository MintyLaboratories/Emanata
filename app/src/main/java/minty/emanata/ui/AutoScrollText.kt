package minty.emanata.ui

import android.content.res.Resources
import minty.emanata.R
import minty.emanata.reader.AutoScroll
import minty.emanata.util.Locales

/** How an auto-scroll speed reads: "3 screens/min · 20 s a page". */
internal object AutoScrollText {

    fun of(res: Resources, speed: Float): String =
        res.getString(R.string.auto_speed_value, screens(res, speed), pageTime(res, AutoScroll.pageMs(speed)))

    /** The first part of [of]: "3 screens/min". */
    fun screens(res: Resources, speed: Float): String {
        val whole = speed.toInt()
        // A plural's form goes by a whole number; a fraction has a text of its own.
        return if (whole.toFloat() == speed) res.getQuantityString(R.plurals.auto_speed_screens, whole, speed(res, speed))
        else res.getString(R.string.auto_speed_screens_part, speed(res, speed))
    }

    /** [of] for a narrow place: a line breaks between its two parts only. */
    fun inTwo(res: Resources, speed: Float): String =
        of(res, speed).split(DetailText.SEPARATOR).joinToString("\u00A0· ") { it.replace(' ', '\u00A0') }

    /** [speed] alone: "0.25", "3". */
    fun speed(res: Resources, speed: Float): String = Locales.decimal(res, speed.toDouble(), 2)

    /** [ms] as "1.3 s", "40 s", "1 min 20 s" or "4 min": tenths of a second only below 10 s. */
    fun pageTime(res: Resources, ms: Long): String {
        val tenths = (ms + 50) / 100
        if (tenths < 600) {
            val seconds = if (tenths < 100) tenths / 10.0 else ((tenths + 5) / 10).toDouble()
            return res.getString(R.string.duration_seconds, Locales.decimal(res, seconds, 1))
        }
        val seconds = (ms + 500) / 1000
        val minutes = (seconds / 60).toInt()
        val rest = (seconds % 60).toInt()
        return if (rest == 0) res.getString(R.string.duration_minutes, minutes)
        else res.getString(R.string.duration_minutes_seconds, minutes, rest)
    }
}
