package minty.emanata.ui

import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import minty.emanata.R
import minty.emanata.data.Prefs
import minty.emanata.theme.LiveTheme
import minty.emanata.theme.UiFont
import java.util.Collections
import java.util.WeakHashMap

/** Every screen's base: its resources carry the chosen theme preset's colors ([LiveTheme]) before its theme is made, which then takes the app's font ([UiFont]). */
abstract class ThemedActivity : AppCompatActivity() {
    /** The font this screen was made with. */
    var uiFont = UiFont.SYSTEM
        private set

    /** Whether this screen last showed in dark mode. */
    private var shownDark = false

    /** How often [takeTheme] ran. */
    private var taken = 0

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LiveTheme.attach(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        uiFont = UiFont.of(this)
        uiFont.applyTo(theme)
        shownDark = LibraryBackground.isDark(this)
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

    /** A day/night change handled here lays the app's own theme over this one's again: the font goes back on top, and the views take the mode's colors. */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        uiFont.applyTo(theme)
        val dark = LibraryBackground.isDark(this)
        if (dark != shownDark && PureBlack.keepsThroughModeChange(this)) takeTheme()
        shownDark = dark
    }

    /**
     * Takes the colors chosen since this screen was made, and pure black, without making it again:
     * its theme is built anew over them, and its views told ([onThemeTaken]).
     */
    fun takeTheme() {
        LiveTheme.lay(this)
        // As the system makes it for a new screen.
        val fresh = resources.newTheme()
        fresh.setTo(baseContext.theme)
        fresh.applyStyle(packageManager.getActivityInfo(componentName, 0).themeResource, true)
        uiFont.applyTo(fresh)
        PureBlack.applyTo(fresh, this, Prefs(this))
        // Color lists kept from before are looked up by the styles laid, the buttons' own over these included.
        taken++
        MARKS.forEachIndexed { bit, mark -> if (taken shr bit and 1 == 1) fresh.applyStyle(mark, true) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) setTheme(fresh) else theme.setTo(fresh)
        onThemeTaken()
    }

    /** This screen's theme has new colors; views already there show the old ones until told. */
    protected open fun onThemeTaken() = Unit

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

        /** Empty styles telling a theme from the last ones a screen had. */
        val MARKS = listOf(
            R.style.ThemeOverlay_Emanata_Mark1, R.style.ThemeOverlay_Emanata_Mark2, R.style.ThemeOverlay_Emanata_Mark3, R.style.ThemeOverlay_Emanata_Mark4
        )
    }
}
