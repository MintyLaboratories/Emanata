package minty.emanata

import android.app.Activity
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import minty.emanata.files.FileWork

/**
 * The app as Robolectric tests run it, found by its name. The screens a test left open are
 * destroyed as it ends, before [App.onTerminate] closes what they use: alive, they stay
 * listening to the app's singletons, and each keeps its views, theme and app in memory for as
 * long as the test JVM runs.
 */
class TestApp : App() {
    override fun onTerminate() {
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        try {
            for (stage in OPEN) monitor.getActivitiesInStage(stage).toList().forEach { close(it, stage) }
        } finally {
            super.onTerminate()
            // [App.onCreate] sets these for the process; tests without the app expect the defaults.
            FileWork.onStart = {}
            FileWork.onUntold = {}
            FileWork.inFront = { true }
            FileWork.slowdown = { 1.0 }
        }
    }

    private fun close(screen: Activity, stage: Stage) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        if (stage == Stage.RESUMED) instrumentation.callActivityOnPause(screen)
        if (stage in STARTED) instrumentation.callActivityOnStop(screen)
        instrumentation.callActivityOnDestroy(screen)
        val root = screen.window?.decorView ?: return
        if (root.isAttachedToWindow) screen.windowManager.removeViewImmediate(root)
    }

    private companion object {
        val STARTED = setOf(Stage.RESUMED, Stage.PAUSED, Stage.STARTED, Stage.RESTARTED)
        val OPEN = STARTED + setOf(Stage.CREATED, Stage.STOPPED)
    }
}
