package minty.emanata.theme

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Resources
import android.content.res.loader.ResourcesLoader
import android.content.res.loader.ResourcesProvider
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.annotation.ChecksSdkIntAtLeast
import androidx.annotation.RequiresApi
import androidx.annotation.VisibleForTesting
import minty.emanata.ui.PureBlack
import minty.emanata.ui.ThemedActivity
import java.io.File
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap

/**
 * Applies the chosen theme preset at once, without restarting the app: a ResourcesLoader (Android 11+)
 * lays the preset's colors ([ColorTable]) over the app's color resources in each activity as it is made
 * ([attach]). A change makes a new loader and makes the live activities again: the one shown at once
 * behind a short fade ([ThemeFade]), those behind it before they show again. One that keeps through a
 * day/night change (the reader, crop) is not made again, keeping its page and zoom: the colors are laid
 * over it as it is ([lay], [ThemedActivity.takeTheme]). Infinity, the app's own colors, needs no loader. The application's own resources keep the shipped colors ([ThemeResources.shipped]).
 */
object LiveTheme {

    /** Presets need resource loaders: Android 11 and later. */
    @get:ChecksSdkIntAtLeast(api = Build.VERSION_CODES.R)
    val supported: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

    /** Bumped by every change; each live activity notes the one it was made with. */
    @Volatile
    var generation = 0
        private set

    /** The colors laid over the app's now; null for the app's own. */
    var colors: ThemeColors? = null
        private set

    /** The loader of [colors] (a ResourcesLoader), null for the app's own; replaced, not changed, so live activities keep theirs. */
    private var loader: Any? = null

    /** Loaders [loader] was before: an activity made again may get back the resources that carried one. */
    private val replaced: MutableSet<Any> = Collections.newSetFromMap(WeakHashMap())
    private val made = WeakHashMap<Activity, Int>()
    /** The resumed activity, cleared when it pauses or is destroyed; held weakly, as a static field. */
    private var shownRef: WeakReference<Activity>? = null
    private var shown: Activity?
        get() = shownRef?.get()
        set(value) {
            shownRef = value?.let { WeakReference(it) }
        }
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
        // A new process (or, in tests, a new application): no activity of an earlier one counts.
        made.clear()
        shown = null
        set(app, ThemeStore(app).colors(), remake = false)
        app.registerActivityLifecycleCallbacks(callbacks)
    }

    /**
     * Applies the chosen preset as stored now ([ThemeStore]) when its colors differ from those shown; true
     * when they did. The activity shown is made again unless not [remakeShown] (its caller makes it again),
     * and none where a change of language is about to make all again ([allRemade]).
     */
    fun reload(context: Context, remakeShown: Boolean = true, allRemade: Boolean = false): Boolean {
        if (!supported) return false
        val now = ThemeStore(context).colors()
        if (now == colors) return false
        if (!set(context.applicationContext, now, remake = !allRemade, remakeShown = remakeShown)) return false
        if (allRemade) for (activity in made.keys.toList()) made[activity] = generation
        return true
    }

    /** True when the chosen preset's colors could not be laid over the app's, which shows its own instead. */
    fun failed(context: Context): Boolean = supported && colors == null && ThemeStore(context).colors() != null

    /**
     * A loader of its own laying [colors] over the resources it is added to, as the Theme screen's previews
     * use; null when it cannot be made (no room for its table, a table the system refuses).
     */
    @RequiresApi(Build.VERSION_CODES.R)
    fun loaderFor(context: Context, colors: ThemeColors): ResourcesLoader? =
        runCatching { ResourcesLoader().apply { addProvider(provider(context, colors)) } }
            .onFailure { Log.w(TAG, "theme colors not applied", it) }
            .getOrNull()

    /** The table a loader reads; tests make it fail. */
    @VisibleForTesting
    internal var tableOf: (Context, ThemeColors) -> ByteArray = { c, colors -> table(c, colors) }

    /**
     * Lays [next] over the app's colors for activities made from now on (null: the app's own), then makes
     * the live ones again unless not [remake]. When its loader cannot be made, the app's own colors are
     * laid instead. False when nothing shown changes.
     */
    private fun set(context: Context, next: ThemeColors?, remake: Boolean, remakeShown: Boolean = true): Boolean {
        if (!supported) return false
        val nextLoader = next?.let { loaderFor(context, it) }
        val applied = if (nextLoader == null) null else next
        if (applied == null && colors == null && next != null) return false
        loader?.let { replaced += it }
        loader = nextLoader
        colors = applied
        generation++
        if (remake) remakeLive(remakeShown)
        return true
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun provider(context: Context, colors: ThemeColors): ResourcesProvider {
        val file = File.createTempFile("theme", ".arsc", context.cacheDir)
        try {
            file.writeBytes(tableOf(context, colors))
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
        lay(base.resources)
        return base
    }

    /** Lays the colors chosen now over live [activity]'s resources, in place of those it was made with; its theme is still to take them. */
    fun lay(activity: Activity) {
        if (!supported || !registered) return
        // AppCompat may have put a context of its own over the one attached.
        generateSequence<Context>(activity) { (it as? ContextWrapper)?.baseContext }.map { it.resources }.distinct().toList().forEach(::lay)
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun lay(resources: Resources) {
        val old = replaced.filter { it !== loader }.map { it as ResourcesLoader }
        if (old.isNotEmpty()) resources.removeLoaders(*old.toTypedArray())
        (loader as? ResourcesLoader)?.let { resources.addLoaders(it) }
    }

    /** True when [activity] was made before the last change. */
    fun stale(activity: Activity): Boolean = made[activity]?.let { it != generation } == true

    private fun remakeLive(shownToo: Boolean) {
        val front = shown
        if (shownToo && front != null && stale(front)) remake(front, fade = true)
        main.removeCallbacks(flush)
        main.postDelayed(flush, hiddenDelayMs)
    }

    /** Makes again, or lays the colors over, every activity made before the last change and not shown now. */
    internal fun remakeHidden() {
        main.removeCallbacks(flush)
        for (activity in made.keys.toList()) if (activity !== shown && stale(activity)) remake(activity, fade = false)
    }

    private fun remake(activity: Activity, fade: Boolean) {
        if (activity.isFinishing || activity.isDestroyed) return
        if (keeps(activity)) {
            made[activity] = generation
            (activity as? ThemedActivity)?.takeTheme()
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
        loader = null
        replaced.clear()
        colors = null
        tableOf = { c, colors -> table(c, colors) }
        main.removeCallbacks(flush)
    }

    private const val NIGHT_SDK = 8
    private const val TAG = "LiveTheme"
}
