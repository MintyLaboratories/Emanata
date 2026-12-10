package minty.emanata.theme

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.res.loader.ResourcesLoader
import android.content.res.loader.ResourcesProvider
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import androidx.annotation.RequiresApi
import androidx.annotation.VisibleForTesting
import minty.emanata.ui.PureBlack
import java.io.File
import java.util.WeakHashMap

/**
 * Applies the chosen theme preset at once, without restarting the app: one ResourcesLoader (Android 11+)
 * lays the preset's colors ([ColorTable]) over the app's color resources in every activity ([attach]). A change
 * swaps the loader's table, so everything resolved afterwards takes the new colors; activities are made
 * again for the views already drawn: the one shown at once behind a short fade ([ThemeFade]), those
 * behind it before they show again. One that keeps through a day/night change (the reader, crop) is not
 * made again, keeping its page and zoom: it is told ([Retint]) and its new sheets and dialogs take the
 * new colors. Infinity, the app's own colors, needs no table. The application's own resources keep
 * the shipped colors ([ThemeResources.shipped]).
 */
object LiveTheme {
    /** An activity that takes a theme change itself instead of being made again. */
    fun interface Retint {
        fun onThemeChanged()
    }

    /** Presets need resource loaders: Android 11 and later. */
    val supported: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

    /** Bumped by every change; each live activity notes the one it was made with. */
    @Volatile
    var generation = 0
        private set

    /** The colors laid over the app's now; null for the app's own. */
    var colors: ThemeColors? = null
        private set

    private var loader: Any? = null
    private var provider: AutoCloseable? = null
    private val made = WeakHashMap<Activity, Int>()
    private var shown: Activity? = null
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val flush = Runnable { remakeHidden() }
    private var registeredIn: Application? = null
    private val registered get() = registeredIn != null

    /** How long hidden activities wait after a change before being made again: changes in a row make them once. */
    @VisibleForTesting
    internal var hiddenDelayMs = 700L

    fun register(app: Application) {
        if (!supported || registeredIn === app) return
        registeredIn = app
        set(app, ThemeStore(app).colors(), remake = false)
        app.registerActivityLifecycleCallbacks(callbacks)
    }

    /** Applies the chosen preset as stored now ([ThemeStore]), when it differs from what is shown. */
    fun reload(context: Context) {
        if (!supported) return
        val now = ThemeStore(context).colors()
        if (now != colors) set(context.applicationContext, now, remake = true)
    }

    /** Lays [next] over the app's colors (null: the app's own), then makes the live activities again unless not [remake]. */
    private fun set(context: Context, next: ThemeColors?, remake: Boolean) {
        if (!supported) return
        val l = loader() as ResourcesLoader
        val old = provider
        val fresh = next?.let { provider(context, it) }
        colors = next
        provider = fresh
        l.setProviders(listOfNotNull(fresh))
        old?.close()
        // Activities made with the app's own colors carry no loader yet; one kept through the change ([Retint]) needs it.
        if (next != null) for (activity in made.keys) if (!activity.isDestroyed) activity.resources.addLoaders(l)
        generation++
        if (remake) remakeLive()
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun loader(): Any = loader ?: ResourcesLoader().also { loader = it }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun provider(context: Context, colors: ThemeColors): ResourcesProvider {
        val file = File.createTempFile("theme", ".arsc", context.cacheDir)
        try {
            file.writeBytes(table(context, colors))
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { ResourcesProvider.loadFromTable(it, null) }
        } finally {
            file.delete()
        }
    }

    /** [colors] as a resource table over the app's color resources: light for any configuration, dark for night. */
    fun table(context: Context, colors: ThemeColors): ByteArray {
        val ids = ThemeRole.entries.associateWith(ThemeResources::id)
        val first = ids.values.first()
        val packageId = first ushr 24
        val typeId = first shr 16 and 0xFF
        check(ids.values.all { it ushr 24 == packageId && it shr 16 and 0xFF == typeId })
        val names = ids.entries.associate { (role, id) -> (id and 0xFFFF) to role.res }
        fun values(dark: Boolean) = ids.entries.associate { (role, id) -> (id and 0xFFFF) to colors.of(dark).getValue(role) }
        val dark = values(true)
        // Night with and without a version: the app's own night colors carry either, and a loader's wins only over an equal or less specific one.
        return ColorTable.build(
            packageId, context.resources.getResourcePackageName(first), typeId, names,
            mapOf(ColorTable.Config(false) to values(false), ColorTable.Config(true) to dark, ColorTable.Config(true, NIGHT_SDK) to dark)
        )
    }

    /**
     * [base], an activity's own context, with the preset's colors over its resources: called before the
     * activity makes its theme ([minty.emanata.ui.ThemedActivity]), so the theme reads them from the start.
     */
    fun attach(base: Context): Context {
        if (!supported || !registered) return base
        refreshSystem(base)
        // With the app's own colors nothing is laid over; a change adds the loader to live activities ([set]).
        if (colors != null) (loader as? ResourcesLoader)?.let { base.resources.addLoaders(it) }
        return base
    }

    /** True when [activity] was made before the last change. */
    fun stale(activity: Activity): Boolean = made[activity]?.let { it != generation } == true

    private fun remakeLive() {
        val front = shown
        if (front != null && stale(front)) remake(front, fade = true)
        main.removeCallbacks(flush)
        main.postDelayed(flush, hiddenDelayMs)
    }

    /** Makes again every activity made before the last change and not shown now. */
    internal fun remakeHidden() {
        main.removeCallbacks(flush)
        for (activity in made.keys.toList()) if (activity !== shown && stale(activity) && !keeps(activity)) remake(activity, fade = false)
    }

    private fun remake(activity: Activity, fade: Boolean) {
        if (activity.isFinishing || activity.isDestroyed) return
        if (keeps(activity)) {
            made[activity] = generation
            (activity as? Retint)?.onThemeChanged()
            return
        }
        if (fade) ThemeFade.capture(activity)
        made[activity] = generation
        activity.recreate()
    }

    private fun keeps(activity: Activity) = PureBlack.keepsThroughModeChange(activity)

    private val callbacks = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityPreCreated(activity: Activity, savedInstanceState: Bundle?) {
            made[activity] = generation
        }

        override fun onActivityPostCreated(activity: Activity, savedInstanceState: Bundle?) = ThemeFade.play(activity)

        override fun onActivityResumed(activity: Activity) {
            shown = activity
            if (stale(activity)) remake(activity, fade = false)
        }

        override fun onActivityPaused(activity: Activity) {
            if (shown === activity) shown = null
            // Before the activity behind shows again; not while one is only being made again.
            if (!activity.isChangingConfigurations && made.keys.any { it !== activity && stale(it) }) remakeHidden()
        }

        override fun onActivityDestroyed(activity: Activity) {
            made.remove(activity)
            if (shown === activity) shown = null
        }

        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
        override fun onActivityStarted(activity: Activity) = Unit
        override fun onActivityStopped(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    }

    /** The System preset follows the wallpaper: its colors are read again as each activity is made. */
    private fun refreshSystem(context: Context) {
        val store = ThemeStore(context)
        if (store.currentId != ThemePresets.SYSTEM) return
        val now = store.colors()
        if (now != colors) set(context.applicationContext, now, remake = false)
    }

    /** Forgets every activity and lays no colors; tests start from the app's own. */
    @VisibleForTesting
    internal fun resetForTest() {
        made.clear()
        shown = null
        if (supported && loader != null) (loader as ResourcesLoader).setProviders(emptyList())
        provider?.close()
        provider = null
        colors = null
        main.removeCallbacks(flush)
    }

    private const val NIGHT_SDK = 8
}
