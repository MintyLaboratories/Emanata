package minty.emanata.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.launch
import minty.emanata.R
import minty.emanata.data.BookId
import minty.emanata.data.Crumbs
import minty.emanata.data.MissingBooks
import minty.emanata.data.StorageRoot
import minty.emanata.data.StorageRoots
import minty.emanata.util.listed
import java.io.File

/**
 * "Forget missing books" (Settings › Data): scans every location for the books the
 * library keeps data for ([MissingBooks]), showing how far it got, with Cancel; then lists
 * those found nowhere for review. They are ticked only when every location was reached
 * ([MissingBooks.Result.ticked]); otherwise the locations not reached are named. Each book
 * left unticked says why. Forgetting asks first, then leaves out books changed since the scan ([MissingScan.forget]).
 */
class MissingBooksActivity : ThemedActivity() {

    private lateinit var scan: MissingScan
    private lateinit var list: RecyclerView
    private lateinit var progress: View
    private lateinit var summary: TextView
    private lateinit var empty: TextView
    private lateinit var leftButton: MaterialButton
    private lateinit var forgetButton: MaterialButton
    private lateinit var roots: List<StorageRoot>

    private val result: MissingBooks.Result? get() = scan.result.value
    private val selected: MutableSet<BookId> get() = scan.selected

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        scan = ViewModelProvider(this)[MissingScan::class.java]
        setContentView(R.layout.activity_cleanup)
        val toolbar = findViewById<MaterialToolbar>(R.id.cleanup_toolbar)
        setSupportActionBar(toolbar)
        supportActionBar?.setTitle(R.string.pref_forget_missing)
        toolbar.setNavigationOnClickListener { finish() }
        list = findViewById(R.id.cleanup_list)
        progress = findViewById(R.id.cleanup_progress)
        summary = findViewById(R.id.cleanup_summary)
        empty = findViewById(R.id.cleanup_empty)
        leftButton = findViewById(R.id.cleanup_select)
        forgetButton = findViewById(R.id.cleanup_delete)
        list.layoutManager = LinearLayoutManager(this)
        list.adapter = Adapter()
        roots = StorageRoots.list(this)
        startScan()
    }

    /**
     * Walks every location, or goes on with the walk begun before a recreate; Cancel stops
     * it and leaves the screen, forgetting nothing.
     */
    private fun startScan() {
        progress.visibility = View.VISIBLE
        summary.ellipsize = null
        leftButton.setText(R.string.cancel)
        leftButton.setOnClickListener { finish() }
        forgetButton.isEnabled = false
        forgetButton.setText(R.string.missing_forget)
        scan.start(this, MissingBooks.locations(roots))
        lifecycleScope.launch {
            scan.progress.collect { p -> if (p != null && result == null) summary.text = progressText(p) }
        }
        lifecycleScope.launch {
            scan.result.collect { found -> if (found != null) show(found) }
        }
        lifecycleScope.launch {
            scan.forgetting.collect { busy ->
                if (result == null) return@collect
                progress.visibility = if (busy) View.VISIBLE else View.GONE
                updateButtons()
            }
        }
    }

    /** Lists [found], the books in [selected] ticked. */
    private fun show(found: MissingBooks.Result) {
        progress.visibility = if (scan.forgetting.value) View.VISIBLE else View.GONE
        val lines = ArrayList<String>()
        if (found.missing.isNotEmpty()) lines += resources.getQuantityString(R.plurals.missing_found, found.missing.size, found.missing.size)
        if (!found.complete) lines += getString(R.string.missing_skipped, found.skipped.listed(this))
        summary.text = lines.joinToString("\n")
        summary.visibility = if (lines.isEmpty()) View.GONE else View.VISIBLE
        empty.setText(R.string.missing_none)
        empty.visibility = if (found.missing.isEmpty()) View.VISIBLE else View.GONE
        leftButton.setOnClickListener { selectAllOrNone() }
        forgetButton.setOnClickListener { confirmForget() }
        list.adapter?.notifyDataSetChanged()
        updateButtons()
    }

    private fun selectAllOrNone() {
        val missing = result?.missing ?: return
        if (selected.size == missing.size) selected.clear() else missing.mapTo(selected) { it.id }
        list.adapter?.notifyDataSetChanged()
        updateButtons()
    }

    private fun updateButtons() {
        val missing = result?.missing.orEmpty()
        leftButton.isEnabled = missing.isNotEmpty()
        leftButton.setText(if (missing.isNotEmpty() && selected.size == missing.size) R.string.missing_select_none else R.string.missing_select_all)
        forgetButton.isEnabled = selected.isNotEmpty() && !scan.forgetting.value
        forgetButton.text = if (selected.isEmpty()) getString(R.string.missing_forget) else getString(R.string.missing_forget_n, selected.size)
    }

    private fun confirmForget() {
        val ids = selected.toSet()
        if (ids.isEmpty()) return
        AlertDialog.Builder(this)
            .setTitle(resources.getQuantityString(R.plurals.missing_confirm_title, ids.size, ids.size))
            .setMessage(R.string.missing_confirm_msg)
            .setPositiveButton(R.string.missing_forget_action) { _, _ -> forget(ids) }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun forget(ids: Set<BookId>) = scan.forget(this, ids)

    private fun progressText(p: MissingBooks.Progress): String =
        if (p.checking > 0) getString(R.string.missing_checking, p.checked, p.checking)
        else getString(
            R.string.missing_scanning, p.location,
            resources.getQuantityString(R.plurals.missing_scanning_folders, p.folders, p.folders),
            resources.getQuantityString(R.plurals.missing_scanning_books, p.books, p.books)
        )

    /** What is kept for [book], as a short list. */
    private fun keptText(book: MissingBooks.Missing): String {
        val k = book.kept
        val parts = ArrayList<String>()
        if (k.favorite) parts += getString(R.string.kept_favorite)
        if (k.read) parts += getString(R.string.kept_read)
        if (k.history) parts += getString(R.string.kept_history)
        if (k.bookmarks > 0) parts += resources.getQuantityString(R.plurals.kept_bookmarks, k.bookmarks, k.bookmarks)
        if (k.hidden > 0) parts += resources.getQuantityString(R.plurals.kept_hidden, k.hidden, k.hidden)
        if (k.settings) parts += getString(R.string.kept_settings)
        if (k.dropped) parts += getString(R.string.dropped_note)
        return parts.joinToString(" · ")
    }

    private inner class Adapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemCount() = result?.missing?.size ?: 0

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder =
            object : RecyclerView.ViewHolder(LayoutInflater.from(parent.context).inflate(R.layout.item_clean, parent, false)) {}

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val found = result ?: return
            val book = found.missing[position]
            val v = holder.itemView
            val path = book.seen?.path
            v.findViewById<TextView>(R.id.title).text = if (path != null) File(path).name else getString(R.string.missing_unknown_title, book.id.hex)
            val folder = if (path != null) Crumbs.of(File(path).parent.orEmpty(), roots).joinToString(" / ") { it.label } else null
            val note = when {
                book.why == MissingBooks.Why.UNKNOWN -> R.string.missing_unknown_place
                book.why == MissingBooks.Why.CHANGED -> R.string.missing_changed
                book.why == MissingBooks.Why.UNREAD -> R.string.missing_unread
                book.why == MissingBooks.Why.LINKED -> R.string.missing_linked
                found.inBare(book) -> R.string.missing_bare
                !found.complete || book.why == MissingBooks.Why.ELSEWHERE -> R.string.missing_maybe_moved
                else -> null
            }
            val lines = listOfNotNull(folder, keptText(book), note?.let { getString(it) })
            v.findViewById<TextView>(R.id.subtitle).apply {
                // Why it is not ticked shows whole.
                maxLines = if (note == null) lines.size else Int.MAX_VALUE
                ellipsize = android.text.TextUtils.TruncateAt.END
                text = lines.joinToString("\n")
            }
            v.findViewById<TextView>(R.id.size).visibility = View.GONE
            val check = v.findViewById<CheckBox>(R.id.check)
            check.isChecked = book.id in selected
            v.setOnClickListener {
                if (!selected.add(book.id)) selected.remove(book.id)
                check.isChecked = book.id in selected
                updateButtons()
            }
        }
    }
}
