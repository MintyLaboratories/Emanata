package minty.emanata.data

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import androidx.core.content.ContextCompat
import java.io.File

/**
 * Whether the app may see the files on the device and its drives: all files access from Android 11,
 * the storage permission before. Without it Android shows folders without the books in them, or none.
 */
object StorageAccess {
    fun granted(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) Environment.isExternalStorageManager(Environment.getExternalStorageDirectory())
        else ContextCompat.checkSelfPermission(context, Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

    /** True when seeing all in the folder at [path] takes the access: on the device's shared storage or a drive, outside the folders Android gives each app there. */
    fun guards(path: String): Boolean {
        val top = BookLocation.volumeRoot(path)?.let(::File) ?: Environment.getExternalStorageDirectory()
        val folder = File(path)
        return folder.startsWith(top) && OWN.none { folder.startsWith(File(top, it)) }
    }

    /** Where each app has a folder of its own, by its package: another app's cannot be opened. */
    private val OWN = listOf("Android/data", "Android/obb")
}
