package minty.emanata.ui

import android.content.Context
import android.os.Build
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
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
        live += this
    }

    /** Android 8.0 has dark navigation icons, but no theme attribute for them: they follow the status bar's. */
    override fun onPostCreate(savedInstanceState: Bundle?) {
        super.onPostCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT != Build.VERSION_CODES.O) return
        val attrs = obtainStyledAttributes(intArrayOf(android.R.attr.windowLightStatusBar))
        val dark = attrs.getBoolean(0, false)
        attrs.recycle()
        if (dark) WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightNavigationBars = true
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
