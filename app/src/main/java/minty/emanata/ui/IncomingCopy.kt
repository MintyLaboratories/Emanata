package minty.emanata.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import minty.emanata.util.AppDispatchers
import java.io.File

/**
 * The copy being made of a document another app handed in ([ListActivity]), kept across a
 * recreate such as a rotation, so the book still opens once it is there. A later one takes
 * its place.
 */
class IncomingCopy : ViewModel() {
    /** The copy under way or not opened yet; null when none is. */
    var copy: Deferred<File?>? = null
        private set

    /** Runs [make], which gives the copy or null when it cannot be made, off the main thread, outliving the screen. */
    fun start(make: () -> File?) {
        copy = viewModelScope.async(AppDispatchers.io) { make() }
    }

    /** True when [made] is the copy to open: once, and not when a later one took its place. */
    fun take(made: Deferred<File?>): Boolean = (copy === made).also { if (it) copy = null }
}
