package minty.emanata.ui

import android.app.Activity
import android.app.Application
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.os.Bundle
import minty.emanata.R
import minty.emanata.data.Prefs
import java.util.WeakHashMap

/**
 * Pure black in dark mode ([Prefs.pureBlack]): each activity takes [R.style.ThemeOverlay_Emanata_PureBlack]
 * as it is created (the overlay changes nothing in light mode). When the setting changes, an activity
 * shown again is recreated with it, as a theme change recreates it; one that keeps through a mode
 * change (the reader, its colors the same in both modes) takes it when opened next.
 */
object PureBlack {
    /** Whether each live activity was created with the overlay. */
    private val applied = WeakHashMap<Activity, Boolean>()

    fun register(app: Application) {
        val prefs = Prefs(app)
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                val on = prefs.pureBlack
                if (on) activity.theme.applyStyle(R.style.ThemeOverlay_Emanata_PureBlack, true)
                applied[activity] = on
            }

            override fun onActivityResumed(activity: Activity) {
                val was = applied[activity] ?: return
                if (was != prefs.pureBlack && !keepsThroughModeChange(activity)) activity.recreate()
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

    /** True for an activity that handles a day/night change itself instead of being recreated. */
    private fun keepsThroughModeChange(activity: Activity): Boolean = runCatching {
        activity.packageManager.getActivityInfo(activity.componentName, PackageManager.GET_META_DATA).configChanges and ActivityInfo.CONFIG_UI_MODE != 0
    }.getOrDefault(false)
}
