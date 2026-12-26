package minty.emanata.ui

import android.content.Context
import android.util.Log
import minty.emanata.R
import minty.emanata.compact.InPlaceEmbed
import minty.emanata.compact.UpscaleStopped
import minty.emanata.files.FileFault
import minty.emanata.files.FileProblem
import minty.emanata.files.FileWork
import minty.emanata.files.NoJpegXl
import minty.emanata.net.ChangeRefused
import minty.emanata.net.RemoteCache
import minty.emanata.net.RemoteException
import minty.emanata.reader.NestedArchives
import java.io.EOFException
import java.io.IOException
import java.util.zip.ZipException

/** Why a file operation stopped, for the user: a text of the app, never an exception's message, which goes to the log. */
object FileProblemText {
    private const val TAG = "FileProblemText"

    /** Kinds that tell that an item failed, not why. */
    private val NO_REASON = setOf(FileProblem.Kind.NOT_READ, FileProblem.Kind.NOT_MADE, FileProblem.Kind.NOT_RENAMED, FileProblem.Kind.NOT_DELETED)

    /** What went wrong with [error], items named without their paths; in general words where nothing tells. */
    fun of(context: Context, error: Throwable): String =
        reason(context, error) ?: context.getString(if (error is IOException) R.string.file_not_done else R.string.file_unexpected)

    /** That [what] failed, a text as "Couldn't save the backup", and why, where [error] or what caused it tells. */
    fun failed(context: Context, what: String, error: Throwable): String =
        told(context, error) { it !is FileProblem || it.kind !in NO_REASON }?.let { context.getString(R.string.failed_because, what, it) } ?: what

    /** What went wrong, where [error] or what caused it tells; null otherwise. Logs [error] whole. */
    fun reason(context: Context, error: Throwable): String? = told(context, error) { true }

    /** [reason], from those of [error] and its causes that [counts]. */
    private fun told(context: Context, error: Throwable, counts: (Throwable) -> Boolean): String? {
        Log.w(TAG, "A file operation failed", error)
        return FileFault.chain(error).firstNotNullOfOrNull { if (counts(it)) known(context, it) else null }
    }

    private fun known(context: Context, error: Throwable): String? = when (error) {
        is FileWork.NameTaken -> context.getString(R.string.file_exists)
        is FileProblem -> context.getString(
            when (error.kind) {
                FileProblem.Kind.HOLDS_SOURCE -> R.string.file_holds_source
                FileProblem.Kind.INTO_ITSELF -> R.string.paste_into_itself
                FileProblem.Kind.LINK -> R.string.file_link
                FileProblem.Kind.CHANGED -> R.string.file_changed
                FileProblem.Kind.DIFFERS -> R.string.file_differs
                FileProblem.Kind.INCOMPLETE -> R.string.file_incomplete
                FileProblem.Kind.GONE -> R.string.file_gone
                FileProblem.Kind.ALTERED -> R.string.file_altered
                FileProblem.Kind.KEPT -> R.string.file_kept
                FileProblem.Kind.NEEDLESS -> R.string.file_kept_needless
                FileProblem.Kind.UNRESTORED -> R.string.file_unrestored
                FileProblem.Kind.DAMAGED -> R.string.file_damaged
                FileProblem.Kind.READ_ONLY -> R.string.file_in_read_only
                FileProblem.Kind.LARGE -> R.string.file_large
                FileProblem.Kind.BROKEN -> R.string.file_broken
                FileProblem.Kind.NOT_READ -> R.string.file_not_read
                FileProblem.Kind.NOT_MADE -> R.string.file_not_made
                FileProblem.Kind.NOT_RENAMED -> R.string.file_not_renamed
                FileProblem.Kind.NOT_DELETED -> R.string.file_not_deleted
            },
            error.name
        )
        is InPlaceEmbed.Refused -> context.getString(
            when (error.why) {
                InPlaceEmbed.Why.ENCRYPTED -> R.string.embed_refused_encrypted
                InPlaceEmbed.Why.SPANNED -> R.string.embed_refused_spanned
                else -> R.string.embed_refused_not_zip
            },
            error.book
        )
        is UpscaleStopped -> context.getString(
            when (error.why) {
                UpscaleStopped.Why.MODEL_FAILED -> R.string.upscale_model_failed
                UpscaleStopped.Why.MODEL_MISSING -> R.string.upscale_model_missing
                UpscaleStopped.Why.NO_UPSCALER -> R.string.upscale_no_model
                UpscaleStopped.Why.NOT_ENCODED -> R.string.upscale_not_encoded
                UpscaleStopped.Why.APP_STOPPED -> R.string.upscale_app_stopped
            },
            error.book
        )
        is ChangeRefused -> when (error.why) {
            ChangeRefused.Why.READ_ONLY -> context.getString(R.string.file_read_only)
            ChangeRefused.Why.FULL -> context.getString(R.string.file_full)
            ChangeRefused.Why.DEVICE_FULL -> context.getString(R.string.no_free_space)
            ChangeRefused.Why.TOO_LARGE -> context.getString(R.string.file_too_large)
            ChangeRefused.Why.IN_USE -> context.getString(R.string.file_in_use)
            ChangeRefused.Why.IN_READER -> context.getString(R.string.file_in_reader)
            ChangeRefused.Why.TAKEN -> context.getString(R.string.file_exists)
            ChangeRefused.Why.NO_DELETE -> context.getString(R.string.file_no_delete)
            ChangeRefused.Why.BAD_NAME -> error.name?.let { context.getString(R.string.file_bad_name, it) } ?: context.getString(R.string.file_bad_name_any)
        }
        is RemoteException -> context.getString(
            when (error.reason) {
                RemoteException.Reason.DENIED -> R.string.file_denied
                RemoteException.Reason.NO_GUEST -> R.string.share_no_guest
                RemoteException.Reason.NO_ENCRYPTION -> R.string.share_no_encryption
                RemoteException.Reason.NO_SHARE -> R.string.share_missing
                RemoteException.Reason.MISSING -> R.string.file_missing
                RemoteException.Reason.METERED -> R.string.share_metered
                RemoteException.Reason.BUSY -> R.string.catalog_busy
                RemoteException.Reason.UNLISTED -> R.string.catalog_unlisted
                else -> R.string.share_unreachable
            }
        )
        is NoJpegXl -> context.getString(R.string.file_no_jxl)
        is RemoteCache.TooLargeException -> context.getString(R.string.error_open_too_large)
        is NestedArchives.StorageException -> context.getString(R.string.error_open_storage)
        is ZipException, is EOFException -> context.getString(R.string.file_broken_any)
        else -> FileFault.of(error)?.let { fault ->
            context.getString(
                when (fault) {
                    FileFault.FULL -> R.string.no_free_space
                    FileFault.DENIED -> R.string.file_denied
                    FileFault.GONE -> R.string.file_missing
                    FileFault.TAKEN -> R.string.file_exists
                    FileFault.TOO_LARGE -> R.string.file_too_large_device
                    FileFault.LONG_NAME -> R.string.file_name_too_long
                    FileFault.MEMORY -> R.string.file_no_memory
                }
            )
        }
    }
}
