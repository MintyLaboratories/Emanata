package minty.emanata.ui

import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import minty.emanata.theme.LiveTheme
import minty.emanata.theme.UiFont
import java.util.Collections
import java.util.WeakHashMap

/** Every screen's base: its resources carry the chosen theme preset's colors ([LiveTheme]) before its theme is made, which then takes the app's font ([UiFont]). */
abstract class ThemedActivity : AppCompatActivity() {
    /** The font this screen was made with. */
    var uiFont = UiFont.SYSTEM
        private set

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LiveTheme.attach(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        uiFont = UiFont.of(this)
        uiFont.applyTo(theme)
        // Before Android 13 the system reads the manifest's label in the device's language, not the app's.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            packageManager.getActivityInfo(componentName, 0).labelRes.let { if (it != 0) setTitle(it) }
        }
        live += this
    }

    override fun onResume() {
        super.onResume()
        takeFont()
    }

    /** A day/night change handled here lays the app's own theme over this one's again: the font goes back on top. */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        uiFont.applyTo(theme)
    }

    /** Makes this screen again in the font chosen since; one that keeps through a theme change (the reader, crop) takes it when opened next. */
    fun takeFont() {
        if (uiFont != UiFont.of(this) && !PureBlack.keepsThroughModeChange(this)) recreate()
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
