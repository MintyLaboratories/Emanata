package minty.emanata.ui

import android.app.Dialog
import android.os.Bundle
import android.text.format.Formatter
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.os.bundleOf
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import minty.emanata.R
import minty.emanata.data.Prefs
import minty.emanata.net.Metered
import minty.emanata.net.MeteredStart
import minty.emanata.net.NetPolicy
import minty.emanata.net.NetRules
import minty.emanata.net.RemoteFile
import minty.emanata.net.Remotes
import minty.emanata.util.AppDispatchers
import java.io.File
import java.util.Collections
import java.util.WeakHashMap

/**
 * Opening a book on a share on a metered connection, as "Actions I start on metered connections"
 * says ([NetPolicy.start]): Block does not open it, Ask asks first (Open anyway / Cancel) for one
 * larger than "Large book size", Allow opens it. Books on the device or in a folder another app
 * serves (that app decides), and any book while the connection is not metered, open at once.
 */
object LargeBookWarning {
    /** An activity that opens books, told which one to open once the check passes. */
    interface Host {
        /** Opens the book at [path] at [page]. */
        fun openConfirmed(path: String, page: Int)
    }

    /** Activities waiting for a book's size from its share: another tap meanwhile asks nothing. */
    private val looking: MutableSet<FragmentActivity> = Collections.newSetFromMap(WeakHashMap())

    /**
     * Opens [book] at [page] through [activity] ([Host.openConfirmed]) at once, or once the user
     * taps Open anyway; blocked, a toast says why instead. A size not known yet is asked of the share first, off the main thread,
     * also for a file made never to ask ([RemoteFile.asksNetwork]: history, bookmarks, library).
     * While a size is asked for or the warning is open, another check asks nothing.
     */
    fun <A> check(activity: A, book: File, page: Int) where A : FragmentActivity, A : Host {
        val rules = Prefs(activity).netRules
        if (book !is RemoteFile || !meteredShare(book) || rules.started == MeteredStart.ALLOW && !rules.meteredNone) {
            activity.openConfirmed(book.absolutePath, page)
            return
        }
        if (NetPolicy.start(metered = true, bytes = 0, rules = rules) == NetPolicy.Start.BLOCK) {
            Toast.makeText(activity, activity.getString(R.string.big_book_blocked, book.name), Toast.LENGTH_LONG).show()
            return
        }
        if (activity in looking || Ask.shown(activity)) return
        // Remembered from the listing when there is one; never the network on the main thread.
        val known = book.length()
        if (known > 0) {
            decide(activity, book, page, known, rules)
            return
        }
        looking += activity
        activity.lifecycleScope.launch {
            try {
                val bytes = withContext(AppDispatchers.io) { sizeOf(book) }
                decide(activity, book, page, bytes, rules)
            } finally {
                looking -= activity
            }
        }
    }

    /** True when [book] is on a share reached over the network ([Remotes.overNetwork]) and the connection is metered. */
    private fun meteredShare(book: RemoteFile): Boolean = Remotes.overNetwork(book.absolutePath) && Metered.now() == Metered.Verdict.METERED

    /** [book]'s size, asked of its share when not known, or as only listed; 0 when that fails. Off the main thread. */
    private fun sizeOf(book: RemoteFile): Long =
        book.length().takeIf { it > 0 } ?: runCatching { book.fresh()?.takeIf { !it.isDirectory }?.let { if (it.size >= 0) it.size else it.about } }.getOrNull()?.coerceAtLeast(0) ?: 0L

    /**
     * True when opening [book] now would ask first or be blocked ([check]), so nothing opens it
     * unasked (the next chapter opened ahead waits to be reached). Off the main thread.
     */
    fun wouldHold(prefs: Prefs, book: File): Boolean {
        val rules = prefs.netRules
        if (book !is RemoteFile || !meteredShare(book)) return false
        return when (NetPolicy.start(metered = true, bytes = 0, rules = rules)) {
            NetPolicy.Start.BLOCK -> true
            else -> rules.started == MeteredStart.ASK && NetPolicy.start(metered = true, bytes = sizeOf(book), rules = rules) == NetPolicy.Start.ASK
        }
    }

    private fun <A> decide(activity: A, book: File, page: Int, bytes: Long, rules: NetRules) where A : FragmentActivity, A : Host {
        if (NetPolicy.start(metered = true, bytes = bytes, rules = rules) == NetPolicy.Start.ASK) {
            Ask.show(activity, book.absolutePath, page, bytes)
        } else {
            activity.openConfirmed(book.absolutePath, page)
        }
    }

    /** Open anyway / Cancel for one book; kept across a rotation, Open anyway tells the [Host] of then. */
    class Ask : DialogFragment() {
        override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
            val context = requireContext()
            val args = requireArguments()
            val path = args.getString(ARG_PATH).orEmpty()
            val page = args.getInt(ARG_PAGE)
            val size = Formatter.formatShortFileSize(context, args.getLong(ARG_BYTES))
            return Immersive.follow(
                AlertDialog.Builder(context)
                    .setTitle(R.string.big_book_title)
                    .setMessage(getString(R.string.big_book_msg, path.substringAfterLast('/'), size))
                    .setPositiveButton(R.string.big_book_open) { _, _ -> (activity as? Host)?.openConfirmed(path, page) }
                    .setNegativeButton(R.string.cancel, null)
                    .create()
            )
        }

        companion object {
            private const val TAG = "large_book"
            private const val ARG_PATH = "path"
            private const val ARG_PAGE = "page"
            private const val ARG_BYTES = "bytes"

            /** True while the warning is open over [activity]. */
            fun shown(activity: FragmentActivity): Boolean = activity.supportFragmentManager.findFragmentByTag(TAG) != null

            /** Opens the warning for the book at [path] of [bytes] over [activity], unless one is open. */
            fun show(activity: FragmentActivity, path: String, page: Int, bytes: Long) {
                val fm = activity.supportFragmentManager
                if (fm.isStateSaved || activity.isFinishing || activity.isDestroyed || shown(activity)) return
                Ask().apply { arguments = bundleOf(ARG_PATH to path, ARG_PAGE to page, ARG_BYTES to bytes) }.showNow(fm, TAG)
            }
        }
    }
}
