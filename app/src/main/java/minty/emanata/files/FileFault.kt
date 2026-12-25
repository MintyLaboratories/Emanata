package minty.emanata.files

import android.database.sqlite.SQLiteFullException
import minty.emanata.net.RemoteException
import minty.emanata.net.ServerFailure
import java.nio.file.AccessDeniedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.NoSuchFileException

/**
 * What the device's storage turned a change or read down for. Told from the system's own words
 * for the error ([said]), which end the message whichever of Android's file APIs throws it: some
 * keep no error number.
 */
enum class FileFault(private vararg val said: String) {
    FULL("No space left on device", "Quota exceeded", "Disk quota exceeded"),
    DENIED("Permission denied", "Operation not permitted", "Read-only file system"),
    GONE("No such file or directory"),
    TAKEN("File exists"),
    TOO_LARGE("File too large"),
    LONG_NAME("File name too long"),
    MEMORY("Out of memory", "Cannot allocate memory");

    companion object {
        /** Causes followed: a chain may lead back to itself. */
        private const val DEEPEST = 10

        /** What [error] itself says; null for anything else. */
        fun of(error: Throwable): FileFault? = when (error) {
            is SQLiteFullException -> FULL
            is OutOfMemoryError -> MEMORY
            is AccessDeniedException -> DENIED
            is NoSuchFileException -> GONE
            is FileAlreadyExistsException -> TAKEN
            else -> {
                val message = error.message.orEmpty()
                entries.firstOrNull { fault -> fault.said.any { message.endsWith(it) || message.endsWith("($it)") } }
            }
        }

        /** [error], then what caused it, and so on. */
        fun chain(error: Throwable): Sequence<Throwable> = generateSequence(error) { it.cause }.take(DEEPEST)

        /** True when a share or its server failed, as [error] or what caused it says: that tells nothing of what was read from it. */
        fun ofShare(error: Throwable): Boolean = chain(error).any { it is RemoteException || it is ServerFailure }

        /** True when storage was full, as [error] or what caused it says. */
        fun full(error: Throwable): Boolean = chain(error).any { of(it) == FULL }
    }
}
