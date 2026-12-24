package minty.emanata.ui

import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import minty.emanata.R
import minty.emanata.catalog.ArchiveLink
import minty.emanata.catalog.Catalogs
import minty.emanata.data.Prefs
import minty.emanata.net.ArchiveAddress
import minty.emanata.net.NetPolicy
import minty.emanata.net.Remotes
import minty.emanata.net.ShareStore
import minty.emanata.util.AppDispatchers

/**
 * Takes text another app shares and opens the Internet Archive item, book and page the first
 * address in it names ([ArchiveLink]), on the catalog's screen ([CatalogActivity]). Any app can
 * start this one, so nothing is asked of the Archive before the user agreed to it: not added as
 * a location yet, it asks whether to add it. It has no screen of its own, nor a place in the app's
 * task: each link opens there on top of what is read, which Back leads to again. There is one of
 * it at most (`singleTask`), also where an app asks for a task of its own for it, as the share
 * sheet does.
 */
class ArchiveLinkActivity : ThemedActivity() {
    private var dialog: AlertDialog? = null

    /** What to open: the link shared last. */
    private var link: ArchiveLink? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        take(intent)
    }

    /** Another link while the question for the one before waits: asked about in its place. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        dialog?.dismiss()
        take(intent)
    }

    private fun take(intent: Intent) {
        val link = linkIn(intent)
        this.link = link
        when {
            link == null -> end(R.string.archive_link_none)
            // Finding what a link names is an action the user starts, as opening a book is.
            NetPolicy.startNow(0, Prefs(this).netRules) == NetPolicy.Start.BLOCK -> end(R.string.archive_link_blocked)
            Remotes.share(ArchiveAddress.ID) != null -> open(link)
            else -> ask()
        }
    }

    private fun end(why: Int) {
        Toast.makeText(this, why, Toast.LENGTH_LONG).show()
        finish()
    }

    private fun ask() {
        dialog = AlertDialog.Builder(this)
            .setTitle(R.string.archive_link_title)
            .setMessage(R.string.archive_link_msg)
            .setPositiveButton(R.string.share_open) { _, _ -> addAndOpen() }
            .setNegativeButton(R.string.cancel) { _, _ -> finish() }
            .setOnCancelListener { finish() }
            .show()
    }

    private fun addAndOpen() {
        lifecycleScope.launch {
            val added = withContext(NonCancellable + AppDispatchers.io) { runCatching { ShareStore(applicationContext).put(Catalogs.archive(applicationContext)) } }
            added.onSuccess { if (!isFinishing) link?.let(::open) }.onFailure {
                Log.w(TAG, "Adding the catalog failed", it)
                end(R.string.file_not_done)
            }
        }
    }

    /** Opens [link] in the app's own task, in place of a link still being followed there. */
    private fun open(link: ArchiveLink) {
        startActivity(CatalogActivity.intentOf(this, link).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        finish()
    }

    override fun onDestroy() {
        dialog?.dismiss()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "ArchiveLink"

        /** The longest text looked through. */
        const val MAX_TEXT = 8 * 1024

        /** What text shared as [intent] names in the Internet Archive; null for anything else. */
        internal fun linkIn(intent: Intent): ArchiveLink? {
            if (intent.action != Intent.ACTION_SEND || intent.type?.substringBefore(';')?.trim()?.lowercase() != "text/plain") return null
            // What another app sends may not even unpack.
            val text = runCatching { intent.getCharSequenceExtra(Intent.EXTRA_TEXT) }.getOrNull() ?: return null
            return if (text.length <= MAX_TEXT) ArchiveLink.of(text.toString()) else null
        }
    }
}
