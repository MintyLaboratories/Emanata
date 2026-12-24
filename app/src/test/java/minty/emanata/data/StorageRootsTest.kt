package minty.emanata.data

import android.app.Application
import android.os.Environment
import androidx.test.core.app.ApplicationProvider
import minty.emanata.testing.mountCard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
class StorageRootsTest {

    private val context = ApplicationProvider.getApplicationContext<Application>()

    private fun assertDeviceFirst() {
        val roots = StorageRoots.list(context)
        val first = roots.first()
        assertEquals(Environment.getExternalStorageDirectory().absolutePath, first.path)
        assertEquals("Device", first.name)
        assertEquals(StorageRoot.Kind.DEVICE, first.kind)
        assertEquals(roots.size, roots.distinctBy { it.path }.size)
    }

    @Test
    @Config(sdk = [29])
    fun deviceStorageComesFirstBeforeVolumeApi() = assertDeviceFirst()

    @Test
    @Config(sdk = [34])
    fun deviceStorageComesFirstWithVolumeApi() = assertDeviceFirst()

    @Test
    fun theDeviceTakesTheUsersName() {
        Prefs(context).deviceName = "Slate"
        assertEquals("Slate", StorageRoots.list(context).first().name)
        Prefs(context).deviceName = ""
        assertEquals("Device", StorageRoots.list(context).first().name)
    }

    @Test
    @Config(sdk = [34])
    fun aCardIsUnmountedUnlessItIsThereAndMounted() {
        val book = "/storage/1234-ABCD/Shelf/one.cbz"
        assertTrue(StorageRoots.unmounted(context, book))
        mountCard(context, "/storage/5678-ABCD")
        assertTrue(StorageRoots.unmounted(context, book))
        mountCard(context, "/storage/1234-ABCD", Environment.MEDIA_UNMOUNTED)
        assertTrue(StorageRoots.unmounted(context, book))
        mountCard(context, "/storage/1234-ABCD")
        assertFalse(StorageRoots.unmounted(context, book))
        // The device's own storage always is; a share is no drive.
        for (path in listOf("/storage/emulated/0/one.cbz", "/books/one.cbz", "/net/s1/one.cbz")) assertFalse(path, StorageRoots.unmounted(context, path))
    }

    @Test
    fun orderedByKind() {
        val share = StorageRoot("/shares/a", "Share A", StorageRoot.Kind.SHARE)
        val usb = StorageRoot("/storage/1A2B-3C4D", "Drive A", StorageRoot.Kind.USB)
        val card = StorageRoot("/storage/1234-ABCD", "Card", StorageRoot.Kind.REMOVABLE)
        val device = StorageRoot("/storage/emulated/0", "Device", StorageRoot.Kind.DEVICE)
        assertEquals(listOf(device, card, usb, share), StorageRoots.ordered(listOf(share, usb, card, device)))
    }

    @Test
    fun spaceOfAnUnreachableRootIsUnknown() {
        assertEquals(null, StorageRoots.space(StorageRoot("/no/such/root", "Gone", StorageRoot.Kind.USB)))
    }
}
