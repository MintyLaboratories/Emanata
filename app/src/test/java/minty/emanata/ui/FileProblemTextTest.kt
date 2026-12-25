package minty.emanata.ui

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import minty.emanata.files.FileProblem
import minty.emanata.files.FileWork
import minty.emanata.files.NoJpegXl
import minty.emanata.net.ChangeRefused
import minty.emanata.net.RemoteException
import minty.emanata.reader.NestedArchives
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.FileSystemException
import java.util.zip.ZipException

/** What a file operation that stopped tells, for each failure: never an exception's own words. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class FileProblemTextTest {
    private val context: Application = ApplicationProvider.getApplicationContext()

    private fun text(error: Throwable) = FileProblemText.of(context, error)

    @Test
    fun storageErrorsAreToldWhicheverCallThrowsThem() {
        val path = "/storage/0000/A b/book.cbz"
        // As streams, new files and moves tell them.
        assertEquals("Not enough free space", text(IOException("write failed: ENOSPC (No space left on device)")))
        assertEquals("Not enough free space", text(IOException("No space left on device")))
        assertEquals("Not enough free space", text(FileSystemException(path, null, "No space left on device")))
        assertEquals("Not allowed there", text(FileNotFoundException("$path: open failed: EACCES (Permission denied)")))
        assertEquals("Not allowed there", text(AccessDeniedException(path)))
        assertEquals("Not found", text(FileNotFoundException("$path: open failed: ENOENT (No such file or directory)")))
        assertEquals("That storage takes no files this large", text(IOException("write failed: EFBIG (File too large)")))
        assertEquals("That name is too long", text(IOException("File name too long")))
    }

    @Test
    fun whatCausedAFailureIsTold() {
        assertEquals("Not enough free space", text(IOException("copy", IOException("write failed: ENOSPC (No space left on device)"))))
        assertEquals("Not enough memory", text(IOException("x", OutOfMemoryError("Failed to allocate"))))
        assertEquals("In use; try again later", text(IllegalStateException("x", ChangeRefused(ChangeRefused.Why.IN_USE))))
        // A cause that leads back to itself ends.
        val a = IOException("a")
        val b = IOException("b", a)
        a.initCause(b)
        assertEquals("The files couldn't be read or written", text(a))
    }

    @Test
    fun itemsAreNamedAndUnknownFailuresToldInGeneralWords() {
        assertEquals("Book.cbz couldn't be deleted", text(FileProblem(FileProblem.Kind.NOT_DELETED, "Book.cbz")))
        assertEquals("!Converted couldn't be made", text(FileProblem(FileProblem.Kind.NOT_MADE, "!Converted")))
        assertEquals("Book.cbz hasn't been restored yet after embedding was cut short; try again later", text(FileProblem(FileProblem.Kind.UNRESTORED, "Book.cbz")))
        assertEquals("Book.cbz changed after it was chosen, so it was left alone", text(FileProblem(FileProblem.Kind.ALTERED, "Book.cbz")))
        assertEquals("Book.cbz was kept: the operation before it didn't finish", text(FileProblem(FileProblem.Kind.KEPT, "Book.cbz")))
        assertEquals("Book.cbz was kept: the operation before it had nothing to do", text(FileProblem(FileProblem.Kind.NEEDLESS, "Book.cbz")))
        assertEquals("p01.png is damaged", text(FileProblem(FileProblem.Kind.BROKEN, "p01.png")))
        assertEquals("That name is already taken", text(FileWork.NameTaken("Book.cbz")))
        assertEquals("JPEG XL isn't available on this device", text(NoJpegXl()))
        assertEquals("Share not found", text(RemoteException(RemoteException.Reason.NO_SHARE)))
        assertEquals("A file is damaged or incomplete", text(ZipException("invalid stored block lengths")))
        assertEquals("The files couldn't be read or written", text(IOException("STATUS_UNEXPECTED (0xc00000e9)")))
        assertEquals("Unexpected error", text(IllegalStateException("Check failed.")))
        assertNull(FileProblemText.reason(context, NullPointerException()))
    }

    @Test
    fun aNewFolderSaysWhyItCouldNotBeMade() {
        assertEquals("Not enough free space there", FolderBrowser.newFolderFailure(context, ChangeRefused(ChangeRefused.Why.FULL)))
        assertEquals("New is in a read-only location", FolderBrowser.newFolderFailure(context, FileProblem(FileProblem.Kind.READ_ONLY, "New")))
        assertEquals("Couldn't make the folder", FolderBrowser.newFolderFailure(context, IOException("x")))
    }

    @Test
    fun fullStorageIsToldInOneWayAndAsElsewhereOnlyOnAShare() {
        assertEquals("Not enough free space", text(ChangeRefused(ChangeRefused.Why.DEVICE_FULL)))
        assertEquals("Not enough free space there", text(ChangeRefused(ChangeRefused.Why.FULL)))
        assertEquals("Not enough free space to open this book", text(NestedArchives.StorageException("x")))
    }

    @Test
    fun whatFailedIsToldWithItsReasonWhereThereIsOne() {
        assertEquals("Couldn't save the backup: Not enough free space", FileProblemText.failed(context, "Couldn't save the backup", IOException("No space left on device")))
        assertEquals("Couldn't save the backup", FileProblemText.failed(context, "Couldn't save the backup", IOException("x")))
        // One that only says again that it failed is none; what caused it may be.
        val notDeleted = FileProblem(FileProblem.Kind.NOT_DELETED, "Book.cbz")
        assertEquals("Couldn't delete 1 file", FileProblemText.failed(context, "Couldn't delete 1 file", notDeleted))
        notDeleted.initCause(AccessDeniedException("/storage/0000/Book.cbz"))
        assertEquals("Couldn't delete 1 file: Not allowed there", FileProblemText.failed(context, "Couldn't delete 1 file", notDeleted))
    }
}
