package minty.emanata.ui

import android.content.Context
import android.widget.Toast
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import minty.emanata.R
import minty.emanata.data.AskedWrites
import minty.emanata.data.BookId
import minty.emanata.data.Library
import minty.emanata.data.LibraryData
import minty.emanata.data.MissingBooks
import minty.emanata.data.StorageAccess
import minty.emanata.util.AppDispatchers
import minty.emanata.util.Locales

/**
 * The "Forget missing books" scan and its review ([MissingBooksActivity]), kept across a
 * recreate (rotation, dark mode, a resize in split screen), so the scan goes on instead of
 * starting over: how far it got, what it found, and the books ticked. Leaving the screen
 * for good cancels it.
 */
class MissingScan : ViewModel() {
    private val _progress = MutableStateFlow<MissingBooks.Progress?>(null)
    private val _result = MutableStateFlow<MissingBooks.Result?>(null)

    /** How far the scan is; null before its first report. */
    val progress: StateFlow<MissingBooks.Progress?> = _progress

    /** What the scan found, less the books forgotten since; null until it is done. */
    val result: StateFlow<MissingBooks.Result?> = _result

    private val _forgetting = MutableStateFlow(false)

    /** True while [forget] looks at the books again, which a slow share may hold up. */
    val forgetting: StateFlow<Boolean> = _forgetting

    /** The books ticked for forgetting: at first those [MissingBooks.Result.ticked]. */
    val selected = LinkedHashSet<BookId>()

    private var started = false
    private var locations = emptyList<MissingBooks.Location>()

    /** Scans [locations] for the books the library keeps data for; once only. */
    fun start(context: Context, locations: List<MissingBooks.Location>) {
        if (started) return
        started = true
        this.locations = locations
        val library = Library(context.applicationContext)
        val seesFiles = StorageAccess.granted(context)
        viewModelScope.launch {
            val found = withContext(AppDispatchers.io) {
                val job = coroutineContext
                MissingBooks(library, locations, alive = { job.isActive }, progress = { _progress.value = it }, seesFiles = seesFiles).run()
            } ?: return@launch
            found.missing.filter { found.ticked(it) }.mapTo(selected) { it.id }
            _result.value = found
        }
    }

    /**
     * Forgets the books [ids], even when the screen closes meanwhile, says how many, and lists the
     * rest, ticked as they were. The list may be old: each is looked at again first
     * ([MissingBooks.again]) and forgotten only if nothing about it changed. One there again leaves the list, as
     * does one in a location not reached, then named; any other stays, unticked, as it is now.
     */
    fun forget(context: Context, ids: Set<BookId>) {
        val app = context.applicationContext
        val listed = _result.value?.missing.orEmpty().filter { it.id in ids }
        viewModelScope.launch {
            _forgetting.value = true
            val (again, gone) = try {
                AskedWrites.make {
                    val library = Library(app)
                    val again = MissingBooks(library, locations, seesFiles = StorageAccess.granted(app)).again(listed)
                    val gone = again.missing.intersect(listed.toSet()).mapTo(HashSet()) { it.id }
                    LibraryData.forget(app, library, gone)
                    again to gone
                }
            } finally {
                _forgetting.value = false
            }
            Toast.makeText(app, Locales.localized(app).resources.getQuantityString(R.plurals.missing_forgotten, gone.size, gone.size), Toast.LENGTH_SHORT).show()
            selected -= ids
            val staying = again.missing.filter { it.id !in gone }.associateBy { it.id }
            _result.value = _result.value?.let { r ->
                r.copy(missing = r.missing.mapNotNull { if (it.id in ids) staying[it.id] else it }, skipped = (r.skipped + again.skipped).distinct())
            }
        }
    }
}
