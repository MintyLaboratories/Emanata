package minty.emanata.net

import minty.emanata.data.BookId
import java.io.Closeable
import java.io.IOException
import java.io.InputStream

/**
 * One network share's files. Paths are relative to the share's folder, `/`-separated,
 * empty for that folder itself. Every call is blocking network work.
 */
interface RemoteFs : Closeable {
    /** The entries of folder [path], without `.` and `..`. */
    fun list(path: String): List<RemoteStat>

    /**
     * [list], where [unread] hears the name of each entry left out because the server lists it without
     * telling what it is, an empty one when it tells no name, and [ITSELF] when the folder did not come whole.
     */
    fun list(path: String, unread: (name: String) -> Unit): List<RemoteStat> = list(path)

    /** What [path] is; null when nothing is there. */
    fun stat(path: String): RemoteStat?

    /** True when folder [path] is a link, asked of itself: a server may list one as the folder it points to. */
    fun isLink(path: String): Boolean = false

    /** Opens the file [path] for reading at any position. */
    fun open(path: String): RemoteInput

    /** Reads file [path] from its start to its end, one cut off failing: for one [open] fails for with [LengthUnknown]. */
    fun stream(path: String): InputStream = throw LengthUnknown(path)

    /**
     * False when [path] can be read only front to back, so a read behind or far ahead
     * fetches it again from its start: books there are fetched whole instead.
     */
    fun seekable(path: String): Boolean = true

    /** True when [path] is a book whose pages come apart from its file ([pages]); asks nothing. */
    fun hasPages(path: String): Boolean = false

    /** False when [path] is a book known to come as pages only, with no file to copy, send or convert; asks nothing. */
    fun hasFile(path: String): Boolean = true

    /** The pages of book [path] where the share serves them apart from its file; null where it does not. */
    fun pages(path: String): RemotePages? = null

    /** How many pages book [path] is listed with; -1 when not told. Asks nothing. */
    fun pageCount(path: String): Int = -1

    /**
     * What the share calls the book [path] whatever its address, for one whose pages come apart
     * from its file: stands for its contents where the file itself cannot be read; the ID of
     * its file as [minty.emanata.data.BookIds.keyOf] writes it once a copy told ([copied]). Null
     * for any other. Asks nothing.
     */
    fun identity(path: String): String? = null

    /** Notes that the file of book [path] has Book ID [id], as a copy of it told ([identity]). */
    fun copied(path: String, id: BookId) {}

    /** Finds out what follows book [path] where that is not known yet: the last one known of a list that goes on ([siblings]). */
    fun listOn(path: String) {}

    /** The books read on from one to the next around book [path], in order; null when they are its folder's by name. Asks nothing. */
    fun siblings(path: String): List<String>? = null

    /** Free and total bytes of the share; null when it does not say. */
    fun space(): Pair<Long, Long>?

    /** Forgets a failure it remembered, so the next call tries the network again. */
    fun retry() {}

    /** Fails with [ChangeRefused.Why.BAD_NAME] when this share cannot hold anything named as [path] is, as far as that is known without asking it. */
    fun checkName(path: String) {}

    /** Makes folder [path]; fails when anything is there. */
    fun mkdir(path: String): Unit = throw readOnly()

    /**
     * Writes [length] bytes from [input] as the new file [path]; fails when anything is
     * there. A failure may leave part of the file behind, for the caller to delete.
     * Failures of [input] itself, and cancellation, pass through as they are.
     */
    fun create(path: String, input: InputStream, length: Long): Unit = throw readOnly()

    /** Sets when file [path] was modified, in milliseconds since the epoch; nothing where the share keeps its own times. */
    fun setModified(path: String, time: Long) {}

    /** Renames or moves [from] to [to] on this share; fails when anything is at [to]. */
    fun rename(from: String, to: String): Unit = throw readOnly()

    /**
     * Deletes the file or folder [path], with everything inside; a link inside (a junction
     * or symbolic link) goes itself, never what it points to.
     */
    fun delete(path: String): Unit = throw readOnly()

    /** Deletes the file, link or empty folder [path]; fails on a folder with anything inside. */
    fun remove(path: String): Unit = throw readOnly()

    /** As [remove], for [path] just found to be a file and no link: not asked again what it is. */
    fun removeFile(path: String): Unit = remove(path)

    /**
     * Copies file [from] to the new file [to] on the server itself, telling [progress] the
     * bytes copied so far; [progress] may throw to stop. False when the server cannot, so
     * the caller copies through the device instead.
     */
    fun copy(from: String, to: String, progress: (Long) -> Unit): Boolean = false

    companion object {
        /** The folder listed, among the names left out. */
        const val ITSELF = "."
    }
}

/** A book's pages as its share serves them apart from its file ([RemoteFs.pages]). */
sealed interface RemotePages {
    /** All in one ZIP, read in place through [input], which the taker closes. */
    class Zip(val input: RemoteInput) : RemotePages

    /** One by one: [count] images named [ext], each [read] whole by its place. */
    class Each(val count: Int, val ext: String, val read: (Int) -> ByteArray) : RemotePages
}

private fun readOnly() = ChangeRefused(ChangeRefused.Why.READ_ONLY)

/** A server's answer that it failed, telling nothing more; the share itself stays reachable. */
open class ServerFailure(message: String?, cause: Throwable? = null) : IOException(message, cause)

/** What reading a file throws once another is in its place on the server: that tells nothing of the book. */
class FileReplaced(message: String) : ServerFailure(message)

/** A change the share turned down, by [why], for the item [name] where that matters; the share itself stays reachable. */
class ChangeRefused(val why: Why, message: String? = null, val name: String? = null) : IOException(message ?: why.name) {
    enum class Why {
        /** The share takes no changes. */
        READ_ONLY,

        /** No room left on the share. */
        FULL,

        /** No room left on the device's own storage, which the change passes through or ends on. */
        DEVICE_FULL,

        /** The server takes no file this large. */
        TOO_LARGE,

        /** Another program has the item open, or locked it. */
        IN_USE,

        /** The app's own reader has the book open. */
        IN_READER,

        /** Something is there by that name. */
        TAKEN,

        /** Files can be added, but not deleted or replaced. */
        NO_DELETE,

        /** The share cannot hold an item of that name: a character it cannot store, or too long. */
        BAD_NAME
    }
}

/**
 * A file or folder on a share: sizes in bytes (-1 for a file the server lists without
 * one), times in milliseconds since the epoch (0 = unknown); [isLink] for a junction or
 * symbolic link the server tells of; [about] is a size only listed, not to be relied on.
 */
data class RemoteStat(
    val name: String,
    val isDirectory: Boolean,
    val size: Long,
    val modified: Long,
    val created: Long,
    val isLink: Boolean = false,
    val about: Long = -1
)

/** An open file on a share, read at any position. */
interface RemoteInput : Closeable {
    val length: Long

    /** When the file open here was modified, as its server told on opening it, in milliseconds since the epoch; 0 when it did not. */
    val modified: Long get() = 0

    /** Reads up to [count] bytes at [position] into [buffer] from [offset]; -1 at the end. */
    fun read(position: Long, buffer: ByteArray, offset: Int, count: Int): Int

    /**
     * Reads [count] bytes at [position] into [buffer] from [offset], asking for all of them
     * at once (several requests in flight where the share allows), [heard] told as each
     * part arrives; fewer only at the end, or when the link failed part way (the next read
     * tries again); -1 at the end. For long reads that are sure to be used.
     */
    fun readFully(position: Long, buffer: ByteArray, offset: Int, count: Int, heard: () -> Unit = {}): Int {
        var n = 0
        while (n < count) {
            val r = try {
                read(position + n, buffer, offset + n, count - n)
            } catch (e: IOException) {
                if (n > 0) break
                throw e
            }
            if (r < 0) break
            n += r
            heard()
        }
        return if (n == 0 && count > 0) -1 else n
    }

    /**
     * True when the [count] bytes at [position], those up to the file's end, are here already:
     * reading them asks the share for nothing, and tells nothing of how soon it answers.
     */
    fun holds(position: Long, count: Int): Boolean = false

    /**
     * False when the file open here was written over since: what was read of it may be of both versions. True
     * where reads of another version fail by themselves, or nothing tells. May ask the share.
     */
    fun isUnchanged(): Boolean = true

    /**
     * This file for background work, as reads fetched ahead: its requests never count as
     * a reader's own ([Remotes.silentFor]), though its answers coming in count as heard
     * while the reader waits on them ([awaiting]).
     */
    val background: RemoteInput get() = this

    /** The id of the share the file is on, as [Remotes.open] tells; null when not opened through it. */
    val shareId: String? get() = null

    /** Runs [block], the caller waiting on [background] work it now needs, counted as its own request. */
    fun <T> awaiting(block: () -> T): T = block()
}

/**
 * A network failure, by what the user can do about it. A [lasting] one (a sign-in or
 * share the host turned down) holds until the share is edited or the user retries:
 * trying again unasked could lock the account. One of [oneFile] alone leaves the share
 * reachable: a catalog's books may lie on servers of their own.
 */
class RemoteException(
    val reason: Reason,
    message: String? = null,
    cause: Throwable? = null,
    val lasting: Boolean = false,
    val oneFile: Boolean = false
) : IOException(message ?: reason.name, cause) {
    enum class Reason {
        /** The host could not be reached: offline, wrong address, or it is off. */
        UNREACHABLE,

        /** The host turned the user name or password down, or denied access. */
        DENIED,

        /** The host answered, but lets no guest or anonymous user in: signing in needs a user name. */
        NO_GUEST,

        /** The share is to be reached encrypted only ([Share.encrypt]), and the host cannot encrypt. */
        NO_ENCRYPTION,

        /** The share named is not on the host. */
        NO_SHARE,

        /** Nothing is at the path on the share, or not what was asked for (a file listed as a folder). */
        MISSING,

        /** Not known: a book of a catalog's list that is not kept. Listed again it may be there. */
        UNLISTED,

        /** The share was removed from the app. */
        UNKNOWN_SHARE,

        /** The server asked for a pause before the next request. */
        BUSY,

        /** Background network use on metered connections is None, and the connection is metered ([NetPolicy.blocksAll]). */
        METERED
    }
}
