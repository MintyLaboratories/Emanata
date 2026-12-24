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
 * its place, on whichever screen it was handed in: there is one copy at a time.
 */
class IncomingCopy : ViewModel() {
    /** The copy under way or not opened yet; null when none is. */
    var copy: Deferred<File?>? = null
        private set

    private var turn: Turn? = null

    /** Runs [make], which gives the copy or null when it cannot be made, off the main thread, outliving the screen. */
    fun start(make: (Turn) -> File?) {
        val now = Turn()
        turn = now
        copy = viewModelScope.async(AppDispatchers.io) { make(now) }
    }

    /** True when [made] is this screen's copy, to open unless [replaced]: once, and not when a later one took its place here. */
    fun take(made: Deferred<File?>): Boolean = (copy === made).also { if (it) copy = null }

    /** True when a document handed in later, here or on another screen, took the place of the last one started here. */
    val replaced: Boolean get() = turn?.isLatest == false

    /** One copy's turn at the place all share: over once a later one starts. */
    class Turn {
        init {
            synchronized(LOCK) { latest = this }
        }

        val isLatest: Boolean get() = latest === this

        /** Runs [block], which changes the place, unless the turn is over: null then. No later turn starts meanwhile. */
        fun <T : Any> ifLatest(block: () -> T): T? = synchronized(LOCK) { if (isLatest) block() else null }
    }

    private companion object {
        val LOCK = Any()

        @Volatile
        var latest: Turn? = null
    }
}
