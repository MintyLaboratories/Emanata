package minty.emanata.testing

import android.app.AppOpsManager
import android.app.Application
import android.os.Process
import org.robolectric.Shadows.shadowOf

/** Gives the app all files access, as Android 11 and later ask for, or takes it away. */
fun allFilesAccess(app: Application, given: Boolean) = shadowOf(app.getSystemService(AppOpsManager::class.java))
    .setMode("android:manage_external_storage", Process.myUid(), app.packageName, if (given) AppOpsManager.MODE_ALLOWED else AppOpsManager.MODE_ERRORED)
