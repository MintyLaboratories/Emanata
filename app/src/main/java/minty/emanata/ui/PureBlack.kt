package minty.emanata.ui

import android.app.Activity
import android.app.Application
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.content.res.Resources
import android.os.Bundle
import minty.emanata.R
import minty.emanata.data.Prefs
import java.util.WeakHashMap

/**
 * Pure black in dark mode ([Prefs.pureBlack]): each activity shown in dark mode takes
 * [R.style.ThemeOverlay_Emanata_PureBlack] as it is created. When the setting changes, an activity
 * shown again is recreated with it, as a theme change recreates it; one that keeps through a mode
 * change (the reader) takes it as it is ([ThemedActivity.takeTheme]).
 */
object PureBlack {
    /** Whether each live activity was created pure black. */
    private val applied = WeakHashMap<Activity, Boolean>()

    fun register(app: Application) {
        val prefs = Prefs(app)
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                applyTo(activity.theme, activity, prefs)
            }

            override fun onActivityResumed(activity: Activity) {
                if (!stale(activity, prefs)) return
                if (keepsThroughModeChange(activity)) (activity as? ThemedActivity)?.takeTheme() else activity.recreate()
            }

            override fun onActivityDestroyed(activity: Activity) {
                applied.remove(activity)
            }

            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        })
    }

    /** Lays pure black over [theme], to be [activity]'s, when [wanted]. */
    fun applyTo(theme: Resources.Theme, activity: Activity, prefs: Prefs) {
        val on = wanted(activity, prefs)
        if (on) theme.applyStyle(R.style.ThemeOverlay_Emanata_PureBlack, true)
        applied[activity] = on
    }

    /** True when [activity] should be pure black: the setting is on and it shows in dark mode. */
    fun wanted(activity: Activity, prefs: Prefs): Boolean =
        prefs.pureBlack && activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES

    /** True when [activity] was created otherwise than [wanted] says now. */
    fun stale(activity: Activity, prefs: Prefs): Boolean = applied[activity]?.let { it != wanted(activity, prefs) } == true

    /** True for an activity that handles a day/night change itself instead of being recreated. */
    fun keepsThroughModeChange(activity: Activity): Boolean = runCatching {
        activity.packageManager.getActivityInfo(activity.componentName, PackageManager.GET_META_DATA).configChanges and ActivityInfo.CONFIG_UI_MODE != 0
    }.getOrDefault(false)
}
