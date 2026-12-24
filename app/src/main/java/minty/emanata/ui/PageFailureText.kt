package minty.emanata.ui

import android.content.Context
import minty.emanata.R
import minty.emanata.net.RemoteException
import minty.emanata.net.Share
import minty.emanata.reader.DecodeException
import minty.emanata.reader.DecodeException.Why
import minty.emanata.reader.NestedArchives
import java.io.IOException

/** Why a page could not be shown, for its placeholder ([ErrorPageDrawable]): a text of the app, never an exception's message. */
object PageFailureText {
    /** The text for [error], of a book on [share], if on any. */
    fun of(context: Context, error: Throwable, share: Share? = null): String = when (error) {
        is DecodeException -> image(context, error)
        is RemoteException -> context.getString(
            when (error.reason) {
                RemoteException.Reason.MISSING -> R.string.file_missing
                RemoteException.Reason.UNLISTED -> R.string.catalog_unlisted
                else -> LocationSheet.failureText(error, share)
            }
        )
        is NestedArchives.StorageException -> context.getString(R.string.error_open_storage)
        is OutOfMemoryError -> context.getString(R.string.page_no_memory)
        is IOException -> context.getString(R.string.page_not_read)
        else -> context.getString(R.string.page_damaged)
    }

    private fun image(context: Context, e: DecodeException): String {
        val format = e.format
        fun named(text: Int, unnamed: Int = R.string.page_damaged) = if (format == null) context.getString(unnamed) else context.getString(text, format, *e.facts.toTypedArray())
        return when (e.why) {
            Why.DAMAGED -> named(R.string.page_damaged_format)
            Why.NOT_VALID -> named(R.string.page_not_valid)
            Why.INCOMPLETE -> named(R.string.page_incomplete)
            Why.UNSUPPORTED -> named(R.string.page_unsupported)
            Why.COMPRESSION -> named(R.string.page_compression)
            Why.TOO_LARGE -> named(R.string.page_too_large)
            Why.FILE_TOO_LARGE -> context.getString(R.string.page_file_too_large)
            Why.ANDROID -> context.getString(R.string.page_android)
            Why.NO_DECODER -> named(R.string.page_no_decoder)
            Why.NO_MEMORY -> named(R.string.page_no_memory_format, R.string.page_no_memory)
            Why.NOT_READ -> named(R.string.page_not_read_format, R.string.page_not_read)
        }
    }
}
