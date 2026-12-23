package minty.emanata.ui

import android.Manifest
import android.content.ContentValues
import android.graphics.Bitmap
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresApi
import minty.emanata.R
import java.io.File
import java.io.IOException
import java.io.OutputStream

/** Saves pictures to the device's Pictures/Emanata, where galleries list them. Made with [activity], before it starts. */
class PictureSaver(private val activity: ComponentActivity) {
    /** What [whenAllowed] runs once access is given. */
    private var waiting: (() -> Unit)? = null

    private val permission = activity.registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val save = waiting
        waiting = null
        if (granted) save?.invoke() else Toast.makeText(activity, R.string.picture_no_access, Toast.LENGTH_LONG).show()
    }

    /** Runs [save] once pictures may be saved: at once from Android 10, below it with file access, asked for when missing. */
    fun whenAllowed(save: () -> Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) return save()
        waiting = save
        permission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
    }

    /** Saves [bitmap] as `<name>_<time>.png`; throws when it cannot, leaving nothing behind. Blocking. */
    fun save(bitmap: Bitmap, name: String) {
        val file = "${name}_${System.currentTimeMillis()}.png"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) saveToStore(bitmap, file) else saveToFolder(bitmap, file)
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun saveToStore(bitmap: Bitmap, file: String) {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, file)
            put(MediaStore.Images.Media.MIME_TYPE, TYPE)
            put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/" + FOLDER)
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val resolver = activity.contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: throw IOException("Could not create the picture")
        try {
            resolver.openOutputStream(uri)!!.use { write(bitmap, it) }
            resolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
        } catch (t: Throwable) {
            resolver.delete(uri, null, null)
            throw t
        }
    }

    private fun saveToFolder(bitmap: Bitmap, file: String) {
        @Suppress("DEPRECATION")
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), FOLDER)
        dir.mkdirs()
        val out = File(dir, file)
        try {
            out.outputStream().use { write(bitmap, it) }
        } catch (t: Throwable) {
            out.delete()
            throw t
        }
        // Galleries list a file only once it is scanned.
        MediaScannerConnection.scanFile(activity.applicationContext, arrayOf(out.path), arrayOf(TYPE), null)
    }

    private fun write(bitmap: Bitmap, out: OutputStream) {
        if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) throw IOException("Could not write the picture")
    }

    private companion object {
        const val FOLDER = "Emanata"
        const val TYPE = "image/png"
    }
}
