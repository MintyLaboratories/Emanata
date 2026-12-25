package minty.emanata.ui

import android.app.Activity
import android.app.Application
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.flow.first
import java.lang.ref.WeakReference

/** The app's screen in front, for what was asked for on one closed since and still needs a screen. Main thread only. */
object FrontScreen {
    private var shown: WeakReference<Activity>? = null

    /** The screen in front; null while the app has none there, or only one that closes. */
    private val now: Activity? get() = shown?.get()?.takeIf(::stays)

    /** True while [screen] is neither closed nor closing. */
    fun stays(screen: Activity): Boolean = !screen.isFinishing && !screen.isDestroyed

    /** [screen] while it [stays], else the one shown once it is gone; null when the app shows none then. */
    suspend fun insteadOf(screen: ComponentActivity): Activity? {
        if (stays(screen)) return screen
        // One that closes goes out of sight only after the next one shows.
        return now ?: run {
            screen.lifecycle.currentStateFlow.first { !it.isAtLeast(Lifecycle.State.STARTED) }
            now
        }
    }

    fun register(app: Application) {
        shown = null
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) {
                shown = WeakReference(activity)
            }

            override fun onActivityPaused(activity: Activity) {
                if (shown?.get() === activity) shown = null
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
    }
}
