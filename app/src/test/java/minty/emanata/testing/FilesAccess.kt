package minty.emanata.testing

import android.app.AppOpsManager
import android.app.Application
import android.os.Environment
import android.os.Process
import android.os.storage.StorageManager
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.StorageVolumeBuilder
import java.io.File

/** Gives the app all files access, as Android 11 and later ask for, or takes it away. */
fun allFilesAccess(app: Application, given: Boolean) = shadowOf(app.getSystemService(AppOpsManager::class.java))
    .setMode("android:manage_external_storage", Process.myUid(), app.packageName, if (given) AppOpsManager.MODE_ALLOWED else AppOpsManager.MODE_ERRORED)

/** Has a card at [path], in [state]. */
fun mountCard(app: Application, path: String, state: String = Environment.MEDIA_MOUNTED) = shadowOf(app.getSystemService(StorageManager::class.java))
    .addStorageVolume(StorageVolumeBuilder(path, File(path), "Card", Process.myUserHandle(), state).setIsPrimary(false).setIsRemovable(true).build())
