package minty.emanata.ui

import android.content.Context
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import minty.emanata.R
import minty.emanata.data.Library
import minty.emanata.data.ReadingStats

/** The reading statistics dialog's text, streaks counted in days as one or many. */
internal fun Context.statsText(st: ReadingStats): String = getString(
    R.string.stats_body, st.books, st.pages, st.seconds / 3600, (st.seconds % 3600) / 60, st.daysRead,
    resources.getQuantityString(R.plurals.days_count, st.streak, st.streak),
    resources.getQuantityString(R.plurals.days_count, st.bestStreak, st.bestStreak)
)

/** Shows [library]'s reading statistics; Clear there asks first. */
internal fun showStats(context: Context, library: Library): AlertDialog = AlertDialog.Builder(context)
    .setTitle(R.string.menu_stats)
    .setMessage(context.statsText(library.stats()))
    .setPositiveButton(R.string.ok, null)
    .setNeutralButton(R.string.clear) { _, _ ->
        confirm(context, R.string.confirm_clear_stats_title, R.string.confirm_clear_stats_msg, R.string.clear) {
            library.clearStats()
            Toast.makeText(context, R.string.pref_cleared, Toast.LENGTH_SHORT).show()
        }
    }
    .show()
