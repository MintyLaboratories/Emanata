package minty.emanata.ui

import android.app.Application
import android.content.Context
import android.content.res.Configuration
import androidx.test.core.app.ApplicationProvider
import minty.emanata.R
import minty.emanata.net.FakeRemoteFs
import minty.emanata.net.RemoteException
import minty.emanata.reader.DecodeException
import minty.emanata.reader.DecodeException.Why
import minty.emanata.reader.Decoders
import minty.emanata.reader.NestedArchives
import minty.emanata.reader.Target
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.Locale

/** What a page's placeholder says for each failure, in the app's language. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PageFailureTextTest {
    private val context: Application = ApplicationProvider.getApplicationContext()
    private val pseudo: Context = context.createConfigurationContext(Configuration(context.resources.configuration).apply { setLocale(Locale.forLanguageTag("en-XA")) })

    private fun text(error: Throwable) = PageFailureText.of(context, error)

    /** The failure of decoding [bytes]. */
    private fun failure(bytes: ByteArray): DecodeException = assertThrows(DecodeException::class.java) { Decoders.decode(bytes, Target(100, 100)) }

    private fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test
    fun aDecodesFailureNamesTheFormatAndWhy() {
        assertEquals("JXL image is too large (100000 × 100000)", text(failure(hex("ff0afc342c0100"))))
        assertEquals("This device can't read JXL images", text(failure(hex("ff0ab00048e0271300130801"))))
        assertEquals("Not a valid JP2 image", text(failure(hex("ff4fff51") + ByteArray(20))))
        assertEquals("Couldn't decode this image", text(failure(ByteArray(100) { 7 })))
        // Compression 4 (CCITT Group 4 fax) alone in a TIFF of 1 x 1.
        val tiff = hex("49492a0008000000" + "0300" + "00010300010000000100" + "0000" + "01010300010000000100" + "0000" + "03010300010000000400" + "0000" + "00000000")
        assertEquals("TIFF compression CCITT G4 isn't supported", text(failure(tiff)))
    }

    @Test
    fun aFailureWithoutAFormatStillSaysWhy() {
        assertEquals("Not enough memory for this image", text(DecodeException("x", why = Why.NO_MEMORY)))
        assertEquals("Couldn't read this image", text(DecodeException("x", why = Why.NOT_READ)))
        assertEquals("This page's file is too large", text(DecodeException("x", why = Why.FILE_TOO_LARGE)))
    }

    @Test
    fun otherFailuresKeepTheirMessageForTheLog() {
        assertEquals("Couldn't read this image", text(IOException("Zip ends inside p01.png")))
        assertEquals("Not enough memory for this image", text(OutOfMemoryError("heap")))
        assertEquals("Couldn't decode this image", text(IllegalStateException("closed")))
        assertEquals(context.getString(R.string.error_open_storage), text(NestedArchives.StorageException("No space")))
        assertEquals("Not reachable", text(RemoteException(RemoteException.Reason.UNREACHABLE, "timeout")))
        assertEquals("Not found", text(RemoteException(RemoteException.Reason.MISSING)))
        assertEquals("Blocked on a metered connection", text(RemoteException(RemoteException.Reason.METERED)))
    }

    @Test
    fun aShareWithoutAUserNameRefusesGuestsNotASignIn() {
        val denied = RemoteException(RemoteException.Reason.DENIED)
        assertEquals("Sign-in failed", PageFailureText.of(context, denied, FakeRemoteFs.share()))
        assertEquals("Guests not allowed", PageFailureText.of(context, denied, FakeRemoteFs.share().copy(user = "", password = "")))
    }

    @Test
    fun everyFailureIsInTheAppsLanguage() {
        val undecoded = Why.entries.flatMap { why ->
            val facts = when (why) {
                Why.TOO_LARGE -> listOf(8000, 6000)
                Why.COMPRESSION -> listOf("CCITT G4")
                else -> emptyList()
            }
            listOf(DecodeException("plain", why = why, facts = facts), DecodeException("plain", why = why, facts = facts).apply { format = "AVIF" })
        }
        val remote = RemoteException.Reason.entries.map { RemoteException(it, "plain") }
        for (error in undecoded + remote + listOf(IOException("plain"), OutOfMemoryError("plain"), NestedArchives.StorageException("plain"), RuntimeException("plain"))) {
            val text = PageFailureText.of(pseudo, error)
            assertTrue("$error: $text", text.startsWith("[") && text.endsWith("]") && "plain" !in text)
        }
    }
}
