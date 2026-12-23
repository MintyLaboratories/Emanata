package minty.emanata.ui

import android.content.Context
import android.os.Build
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import minty.emanata.theme.LiveTheme
import java.util.Collections
import java.util.WeakHashMap

/** Every screen's base: its resources carry the chosen theme preset's colors ([LiveTheme]) before its theme is made. */
abstract class ThemedActivity : AppCompatActivity() {
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LiveTheme.attach(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Before Android 13 the system reads the manifest's label in the device's language, not the app's.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            packageManager.getActivityInfo(componentName, 0).labelRes.let { if (it != 0) setTitle(it) }
        }
        live += this
    }

    override fun onDestroy() {
        live -= this
        super.onDestroy()
    }

    /** The screens alive in this one's task, itself included. */
    fun screensInTask(): List<ThemedActivity> =
        live.filter { it.taskId == taskId && it.application === application && !it.isFinishing }

    private companion object {
        val live: MutableSet<ThemedActivity> = Collections.newSetFromMap(WeakHashMap())
    }
}
