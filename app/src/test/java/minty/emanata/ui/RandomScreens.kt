package minty.emanata.ui

import android.app.Activity
import android.app.Application
import android.content.ClipboardManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Rect
import android.os.Bundle
import android.os.Looper
import android.os.Parcel
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.view.inspector.WindowInspector
import android.widget.AbsListView
import android.widget.Checkable
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.RadioButton
import android.widget.TextView
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentManager
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.slider.Slider
import com.google.android.material.textfield.TextInputLayout
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import minty.emanata.R
import minty.emanata.catalog.CatalogShare
import minty.emanata.data.AskedWrites
import minty.emanata.files.NoJpegXl
import minty.emanata.testing.idleUntil
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowGestureDetector
import org.robolectric.shadows.ShadowLog
import org.robolectric.shadows.ShadowToast
import org.robolectric.util.ReflectionHelpers
import java.lang.ref.WeakReference
import java.time.Duration
import java.util.Locale
import kotlin.random.Random

/**
 * One thing done to the app's screens. [n] picks among what there is then; [what], known once it was done,
 * names it, so that a shorter sequence still does the same or, where that is not there, nothing.
 */
internal data class ScreenStep(val act: Act, val n: Int, val what: String? = null) {
    enum class Act {
        /** On a view shown and enabled, a menu's or list's rows included. */
        TAP, HOLD,

        /** Anywhere on the screen. */
        TOUCH, KEY, TYPE, SCROLL, BACK, WAIT,

        /** The device turned, its window another size, the text size, language or dark mode of the system changed. */
        TURN, SIZE, FONT, LANGUAGE, DARK,

        /** The app left for another and returned to; its process ended meanwhile; memory low. */
        LEAVE, END, LOW,

        /** The other app opened hands its result back; nothing with none open. */
        RETURN,

        /** A second window of the app is opened, or the other one of two turned to. */
        WINDOW
    }

    override fun toString() = "$act $n" + what?.let { " $it" }.orEmpty()

    companion object {
        private fun often(vararg acts: Pair<Act, Int>) = acts.flatMap { (act, times) -> List(times) { act } }

        /** How walks differ: a bit of everything; much typed and made again; mostly tapped, results coming back. */
        private val KINDS = listOf(
            often(
                Act.TAP to 52, Act.HOLD to 6, Act.TOUCH to 5, Act.KEY to 4, Act.TYPE to 5, Act.SCROLL to 6, Act.BACK to 7, Act.WAIT to 2, Act.TURN to 4,
                Act.SIZE to 2, Act.FONT to 1, Act.LANGUAGE to 2, Act.DARK to 1, Act.LEAVE to 2, Act.END to 3, Act.LOW to 1, Act.RETURN to 2, Act.WINDOW to 1
            ),
            often(Act.TAP to 50, Act.HOLD to 6, Act.TYPE to 16, Act.SCROLL to 4, Act.BACK to 3, Act.TURN to 8, Act.FONT to 2, Act.LANGUAGE to 2, Act.DARK to 4, Act.LEAVE to 1, Act.END to 6),
            often(Act.TAP to 70, Act.HOLD to 8, Act.TYPE to 5, Act.SCROLL to 6, Act.BACK to 4, Act.TURN to 1, Act.END to 1, Act.RETURN to 8)
        )

        /** [count] steps by [r]. */
        fun random(r: Random, count: Int): List<ScreenStep> = KINDS.random(r).let { acts -> List(count) { ScreenStep(acts.random(r), r.nextInt(100_000)) } }

        fun of(text: String): ScreenStep = text.trim().split(' ', limit = 3).let { ScreenStep(Act.valueOf(it[0]), it[1].toInt(), it.getOrNull(2)) }
    }
}

/** A rule broken after step number [step]: [what] it was. */
internal class BrokenRule(val step: Int, val what: String)

/**
 * The app on a device of its own, [steps] done to it: its screens stacked as the system stacks them, stopped,
 * made again and given results as the system would. What breaks a rule is kept in [broken] by that rule.
 */
internal class RandomScreens(private val world: ScreensWorld, private val seed: Long, private val steps: List<ScreenStep>, private val trace: ((String) -> Unit)? = null) {

    val broken = LinkedHashMap<String, BrokenRule>()

    /** The steps done, each with what it was done to. */
    val done = ArrayList<ScreenStep>()
    val tally = HashMap<String, Int>()

    /** The steps, from 0, whose view was not there: they did nothing. */
    val missed = ArrayList<Int>()

    private val context: Application = world.context
    private val manager = context.getSystemService(WindowManager::class.java)

    /** A screen of the app in its task: [saved] is what it kept as it was stopped, [controller] null while it is not in memory. */
    private class Screen(val type: Class<out Activity>, val intent: Intent, val request: Int) {
        var controller: ActivityController<out Activity>? = null
        var saved: Bundle? = null

        /** Of the system's settings it last heard of. */
        var config = 0
        val activity: Activity? get() = controller?.get()
    }

    /** Another app over this one, asked for with [request] to answer [intent]; below 0, asked for nothing. */
    private class Away(val intent: Intent, val request: Int)

    private val tasks = arrayListOf(ArrayList<Screen>())
    private var task = 0
    private val stack get() = tasks[task]
    private val front: Screen get() = stack.last()
    private var away: Away? = null

    /** The system's settings: which of [SIZES], turned or not, text size, language and dark mode. */
    private var size = 0
    private var turned = false
    private var font = 0
    private var language = 0
    private var dark = false
    private var config = 0

    /** What was typed since the field showed first, by the field's id. */
    private val typed = HashMap<String, String>()

    @Volatile
    private var crash: Throwable? = null
    private var at = 0

    /** True once an exception ended the walk: the main thread it broke off on may do no more in this test. */
    var stuck = false
        private set

    private class Stop : Error()

    private fun breaks(rule: String, what: () -> String) {
        if (rule !in broken) broken[rule] = BrokenRule(at, what())
    }

    fun run() {
        val handler = Thread.getDefaultUncaughtExceptionHandler()
        val mine = Thread.currentThread().uncaughtExceptionHandler
        val catch = Thread.UncaughtExceptionHandler { _, e -> crash = e }
        Thread.setDefaultUncaughtExceptionHandler(catch)
        Thread.currentThread().uncaughtExceptionHandler = catch
        val r = Random(seed)
        context.registerActivityLifecycleCallbacks(watch)
        try {
            guarded {
                language = if (r.nextInt(3) == 0) r.nextInt(LANGUAGES.size) else 0
                size = if (r.nextInt(3) == 0) r.nextInt(SIZES.size) else 0
                configure()
                world.reset(r)
                ShadowLog.clear()
                ShadowToast.reset()
                start(r.nextInt(100))
                settle()
                check(null)
                for ((i, step) in steps.withIndex()) {
                    at = i
                    done += step
                    val now = take(step)
                    done[done.size - 1] = now
                    settle()
                    trace?.invoke("${i + 1}. $now -> ${told()}")
                    check(now)
                }
                at = steps.size - 1
                leave()
            }
        } finally {
            runCatching { closeAll() }
            // Robolectric keeps those shown, the last one made, and what was copied as it is.
            ShadowToast.reset()
            context.getSystemService(ClipboardManager::class.java).clearPrimaryClip()
            for (last in listOf("latestPopupWindow", "latestListPopupWindow")) ReflectionHelpers.setField(shadowOf(context), last, null)
            ReflectionHelpers.setStaticField(ShadowGestureDetector::class.java, "lastActiveGestureDetector", null)
            context.unregisterActivityLifecycleCallbacks(watch)
            ShadowDialog.reset()
            size = 0; turned = false; font = 0; language = 0; dark = false
            configure()
            Thread.setDefaultUncaughtExceptionHandler(handler)
            Thread.currentThread().uncaughtExceptionHandler = mine
        }
        if (!stuck) held().distinct().forEach { screen -> breaks("$screen held once closed") { "a listener, a coroutine or a static field still leads to it" } }
    }

    private fun guarded(block: () -> Unit) {
        try {
            block()
        } catch (_: Stop) {
        } catch (e: Throwable) {
            crashed(e)
        }
    }

    private fun crashed(e: Throwable) {
        val cause = generateSequence(e) { it.cause }.last()
        stuck = true
        // Robolectric's stand-in for the system's resources fails where a theme outlives a preset's colors laid under it, and it has none for a field's magnifier.
        if (cause.stackTrace.firstOrNull()?.className.orEmpty().let { it.startsWith("org.robolectric.res.") || it.startsWith("android.widget.Magnifier") }) return count("Robolectric gave out: ${cause.stackTrace.first()}")
        val where = cause.stackTrace.firstOrNull { it.className.startsWith("minty.emanata") && !it.className.contains("RandomScreens") }
        breaks("crash ${cause.javaClass.simpleName} at ${where?.let { "${it.fileName}:${it.methodName}" }}") { e.stackTraceToString().lines().take(60).joinToString("\n") }
    }

    // ------------------------------------------------------------------ the device

    /** Tells the app's resources the system's settings; screens hear of them as they show ([hear]). */
    private fun configure() {
        val (w, h) = SIZES[size].let { (a, b) -> if (turned) b to a else a to b }
        val shape = if (w > h) "land" else "port"
        heeding { RuntimeEnvironment.setQualifiers("${LANGUAGES[language]}-ldltr-sw${minOf(w, h)}dp-w${w}dp-h${h}dp-$shape-${if (dark) "night" else "notnight"}-xhdpi") }
        RuntimeEnvironment.setFontScale(FONTS[font])
        config++
    }

    /** Has [screen], in front or shown beside it, take the system's settings. */
    private fun hear(screen: Screen) {
        if (screen.config == config) return
        screen.config = config
        val controller = screen.controller!!
        controller.configurationChange()
        // Robolectric leaves a screen made anew without its window.
        if (!controller.get().window.decorView.isAttachedToWindow) controller.visible().topActivityResumed(true)
    }

    private fun idle() = pass(0)

    /** Lets [ms] go by on the main thread. */
    private fun pass(ms: Long) = heeding { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms)) }

    /** Runs [block]; a screen that asked to be made again and was closed before is left closed, where Robolectric throws. */
    private fun heeding(block: () -> Unit) {
        try {
            block()
        } catch (e: IllegalStateException) {
            if ("destroyed already" !in e.message.orEmpty()) throw e
        }
    }

    /** Waits until nothing the app started is under way: no coroutine on another thread, no write asked for, no screen opening or closing. */
    private fun settle() {
        var calm = 0
        idleUntil("the app at rest", step = {
            pass(34)
            crash?.let { e ->
                crash = null
                crashed(e)
                throw Stop()
            }
            if (system()) calm = 0
            focus()
        }) {
            if (busy() || AskedWrites.busy || scrolling() || opening()) calm = 0 else calm++
            calm >= 3
        }
    }

    /** True while a list goes to a place by itself: a tap would only stop it. */
    private fun scrolling() = away == null && roots().flatMap(::all).any { it is RecyclerView && it.scrollState != RecyclerView.SCROLL_STATE_IDLE }

    /** True while the reader in front opens its book or draws its pages, also between two steps of it. */
    private fun opening() = away == null && (front.activity as? ViewerActivity)?.openSettled() == false

    /** The window in front has the focus, and no other: rows of a list take no tap without. */
    private fun focus() {
        val top = if (away == null) touched().firstOrNull(::focusable) else null
        for (root in windows()) {
            val on = root === top
            val window = root.parent ?: continue
            if (root.hasWindowFocus() != on) ReflectionHelpers.callInstanceMethod<Any?>(window, "windowFocusChanged", ReflectionHelpers.ClassParameter.from(Boolean::class.java, on))
        }
    }

    private fun focusable(root: View) = (root.layoutParams as? WindowManager.LayoutParams)?.let { it.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE == 0 } != false

    /** True while a coroutine of the app runs, or waits to, on another thread. */
    private fun busy(): Boolean {
        val state = POOL.toString()
        return STATES.any { it.find(state)?.groupValues?.get(1)?.toInt() != 0 }
    }

    /** Does what the system does for the app: closes what finished, opens what it asks for. True when there was something. */
    private fun system(): Boolean {
        if (away != null) return false
        val top = front
        val activity = top.activity!!
        val asked = shadowOf(activity).nextStartedActivityForResult
        if (asked != null) {
            open(asked.intent, asked.requestCode)
            return true
        }
        if (activity.isFinishing) {
            closed(top)
            return true
        }
        return false
    }

    private fun ours(intent: Intent): Class<out Activity>? {
        val name = intent.component?.takeIf { it.packageName == context.packageName }?.className ?: return null
        return Class.forName(name).asSubclass(Activity::class.java)
    }

    private fun open(intent: Intent, request: Int) {
        val type = ours(intent)
        if (type == null) {
            count("to another app: ${intent.action}")
            hide(front)
            away = Away(intent, request)
            return
        }
        val top = front
        val info = context.packageManager.getActivityInfo(intent.component!!, PackageManager.GET_META_DATA)
        val single = info.launchMode == ActivityInfo.LAUNCH_SINGLE_TOP || intent.flags and Intent.FLAG_ACTIVITY_SINGLE_TOP != 0
        if (single && top.type == type && request < 0 && !top.activity!!.isFinishing) {
            top.controller!!.pause().newIntent(intent).resume()
            return
        }
        if (intent.flags and Intent.FLAG_ACTIVITY_CLEAR_TOP != 0) stack.lastOrNull { it.type == type && it !== top }?.let { below ->
            top.controller!!.pause()
            show(below, told = null, intent = Intent(intent))
            top.controller!!.stop()
            for (s in stack.drop(stack.indexOf(below) + 1).reversed()) {
                s.controller?.destroy()
                stack.remove(s)
            }
            return
        }
        top.controller!!.pause()
        stack += Screen(type, Intent(intent), request).also { make(it) }
        // What closes as it opens another is not left open below it.
        if (top.activity!!.isFinishing) {
            top.controller!!.stop().destroy()
            stack.remove(top)
        } else {
            keep(top)
        }
    }

    /** Notes screens as they are destroyed. */
    private val watch = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
        override fun onActivityStarted(activity: Activity) = Unit
        override fun onActivityResumed(activity: Activity) = Unit
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivityStopped(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) {
            gone += WeakReference(activity)
        }
    }

    /** Makes [screen], from what it saved if anything; [told] gives it a result that waited for it. */
    private fun make(screen: Screen, told: ((Activity) -> Unit)? = null) {
        val controller = Robolectric.buildActivity(screen.type, Intent(screen.intent))
        screen.controller = controller
        screen.config = config
        val saved = screen.saved?.let(::parceled)
        controller.create(saved).start()
        if (saved != null) controller.restoreInstanceState(saved)
        controller.postCreate(saved)
        told?.invoke(controller.get())
        controller.resume().visible().topActivityResumed(true)
        controller.windowFocusChanged(true)
    }

    /** Stops [screen], paused, out of sight. */
    private fun keep(screen: Screen) {
        val out = Bundle()
        screen.controller!!.stop().saveInstanceState(out)
        screen.saved = parceled(out)
    }

    /** As the system keeps it: written out and read again. */
    private fun parceled(state: Bundle): Bundle {
        val parcel = Parcel.obtain()
        try {
            parcel.writeBundle(state)
            val bytes = parcel.marshall()
            parcel.unmarshall(bytes, 0, bytes.size)
            parcel.setDataPosition(0)
            return parcel.readBundle(context.classLoader)!!
        } finally {
            parcel.recycle()
        }
    }

    private fun hide(screen: Screen) {
        screen.controller!!.pause()
        keep(screen)
    }

    /** Brings [screen] back in front, with [intent] or the result [told] it asked for if any. */
    private fun show(screen: Screen, intent: Intent? = null, told: ((Activity) -> Unit)? = null) {
        val controller = screen.controller
        if (controller == null) {
            make(screen, told)
            intent?.let { screen.controller!!.pause().newIntent(it).resume() }
            return
        }
        // Starts it too.
        controller.restart()
        told?.invoke(controller.get())
        intent?.let { controller.newIntent(it) }
        controller.resume()
        hear(screen)
    }

    /** [screen] in front finished: the one below shows, given its result; the app is opened again when it was the last. */
    private fun closed(screen: Screen) {
        val shadow = shadowOf(screen.activity!!)
        val code = shadow.resultCode
        val data = shadow.resultIntent
        screen.controller!!.pause()
        stack.remove(screen)
        when {
            stack.isNotEmpty() -> show(front, told = if (screen.request >= 0) { a -> answer(a, screen.request, code, data) } else null)
            tasks.size > 1 -> {
                tasks.removeAt(task)
                task = 0
                front.controller!!.resume()
                hear(front)
            }
            else -> {
                count("app closed")
                stack += Screen(ListActivity::class.java, launcher(), -1).also { make(it) }
            }
        }
        screen.controller!!.stop().destroy()
    }

    private fun answer(activity: Activity, request: Int, code: Int, data: Intent?) =
        shadowOf(activity).internalCallDispatchActivityResult(null, request, code, data)

    private fun launcher() = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setClass(context, ListActivity::class.java)

    /** The other app closes, with a result when [ok]. */
    private fun back(ok: Boolean) {
        val was = away ?: return
        away = null
        val data = if (!ok) null else when (was.intent.action) {
            Intent.ACTION_OPEN_DOCUMENT -> world.document(was.intent.type?.takeIf { it != "*/*" } ?: was.intent.getStringArrayExtra(Intent.EXTRA_MIME_TYPES)?.firstOrNull() ?: "*/*")
            Intent.ACTION_CREATE_DOCUMENT -> world.newDocument()
            else -> null
        }?.let { Intent().setData(it) }
        show(front, told = if (was.request >= 0) { a -> answer(a, was.request, if (data != null) Activity.RESULT_OK else Activity.RESULT_CANCELED, data) } else null)
    }

    private fun start(n: Int) {
        stack += Screen(ListActivity::class.java, launcher(), -1).also { make(it) }
        settle()
        fun of(type: Class<out Activity>) = Intent(context, type)
        val book = world.books[n % world.books.size]
        val next = when (n % 24) {
            in 0..5 -> of(ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_PATH, book.absolutePath)
            in 6..9 -> of(SettingsActivity::class.java)
            10, 11 -> of(ThemeActivity::class.java)
            12 -> of(ModelsActivity::class.java)
            13 -> of(CleanupActivity::class.java).putExtra(CleanupActivity.EXTRA_MODE, if (n % 2 == 0) CleanupActivity.MODE_DUPES else CleanupActivity.MODE_LARGE)
                .putExtra(CleanupActivity.EXTRA_ROOT, world.shelf.absolutePath)
            14 -> of(MissingBooksActivity::class.java)
            15 -> CalibrationScreenActivity.intent(context)
            16 -> of(AboutActivity::class.java)
            17 -> CatalogActivity.intentOf(context, "/net/${CatalogShare.ID}")
            else -> null
        }
        if (next != null && away == null) open(next, -1)
    }

    /** Ends the process: every screen goes, and those in front are made again from what they saved. */
    private fun end() {
        // Screens behind take a new theme a little later; one asked to and gone would fail here.
        pass(1_000)
        for ((i, screens) in tasks.withIndex()) {
            val top = screens.last()
            if (top.controller != null && !(i == task && away != null)) {
                if (i == task) top.controller!!.pause()
                keep(top)
            }
            for (s in screens.reversed()) {
                s.controller?.destroy()
                s.controller = null
            }
        }
        if (away != null) return
        for ((i, screens) in tasks.withIndex()) if (i != task) screens.last().let { make(it); it.controller!!.pause() }
        make(front)
    }

    /** The closed screens something still holds, as told by the garbage collector: asked again for a while, for work that ends with them. */
    private fun held(): List<String> {
        for (i in 1..40) {
            System.gc()
            if (gone.all { it.get() == null }) break
            Thread.sleep(50)
        }
        return gone.mapNotNull { it.get()?.javaClass?.simpleName }
    }

    private val gone = ArrayList<WeakReference<Activity>>()

    private fun closeAll() {
        away = null
        for (screens in tasks) for (s in screens.reversed()) {
            val c = s.controller ?: continue
            if (c.get().isDestroyed) continue
            if (s === screens.last()) runCatching { c.pause().stop() }
            runCatching { c.destroy() }
        }
        // What was put off goes by, transitions and delayed work.
        runCatching { pass(5_000) }
        for (w in windows()) runCatching { manager.removeViewImmediate(w) }
        tasks.clear()
        tapped = null
    }

    // ------------------------------------------------------------------ what shows

    private tailrec fun activityOf(context: Context?): Activity? = when (context) {
        is Activity -> context
        is ContextWrapper -> activityOf(context.baseContext)
        else -> null
    }

    private fun windows(): List<View> = WindowInspector.getGlobalWindowViews()

    /** The screen the window of [root] is of: a dialog's or screen's own view has only the app's context, its window has the screen's. */
    private fun screenOf(root: View): Activity? = activityOf(WINDOW_OF(root)?.context ?: root.context)

    /** The windows of the screen in front, the topmost last: its own lies below its dialogs, though one shown again came first. Not the handles of a text field. */
    private fun roots(): List<View> = windows().filter { screenOf(it) === front.activity && it.isShown && !all(it).last().javaClass.name.startsWith("android.widget.Editor") }
        .sortedBy { it !== front.activity!!.window.decorView }

    /** Those that take touches: the topmost, and those below it while it leaves them theirs. */
    private fun touched(): List<View> {
        val out = ArrayList<View>()
        for (root in roots().asReversed()) {
            out += root
            val flags = (root.layoutParams as? WindowManager.LayoutParams)?.flags ?: 0
            if (flags and (WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL) == 0) break
        }
        return out
    }

    private fun all(v: View): List<View> =
        if (v.visibility != View.VISIBLE) emptyList() else listOf(v) + if (v is ViewGroup) (0 until v.childCount).flatMap { all(v.getChildAt(it)) } else emptyList()

    /** The part of [v] on the screen, in its window; null when none is. */
    private fun visible(v: View): Rect? = Rect().takeIf { v.getGlobalVisibleRect(it) && it.width() > 1 && it.height() > 1 }

    private fun idName(v: View): String =
        if (v.id == View.NO_ID || v.id ushr 24 == 0) v.javaClass.simpleName else runCatching { v.resources.getResourceEntryName(v.id) }.getOrDefault(v.javaClass.simpleName)

    /** What a screen reader has to say of [v]: of itself, else of what it holds; without a location's free space, which changes by itself. */
    private fun spoken(v: View): String {
        if (v.id == R.id.location_detail) return ""
        val node = v.createAccessibilityNodeInfo()
        val own = listOf(node.contentDescription, node.text, node.hintText, node.tooltipText).firstOrNull { !it.isNullOrBlank() }
        if (own != null) return own.toString()
        return if (v is ViewGroup) (0 until v.childCount).map(v::getChildAt).filter { it.visibility == View.VISIBLE }.map(::spoken).filter { it.isNotBlank() }.joinToString(" ") else ""
    }

    /** What can be tapped, or held for [long], with the name each goes by in a step; not what lies under something else, which the app hides from screen readers. */
    private fun spots(long: Boolean): List<Pair<View, String>> {
        // Of a menu and the one it opened, the latter.
        val views = touched().let { t -> if (t.count { it.javaClass.simpleName == POPUP } > 1) t.take(1) else t }.flatMap(::all).filter { v ->
            val row = v.parent as? AbsListView
            v.isEnabled && (if (long) v.isLongClickable else v.isClickable || row != null && row.getPositionForView(v).let { it >= 0 && row.adapter.isEnabled(it) }) &&
                v !is AbsListView && v !is RecyclerView && visible(v) != null && !hidden(v)
        }
        val times = HashMap<String, Int>()
        return views.map { v ->
            val name = idName(v) + " '" + spoken(v).replace('\n', ' ').take(50) + "'"
            v to name + times.merge(name, 1, Int::plus)!!.let { if (it > 1) "#$it" else "" }
        }
    }

    /** The title of the dialog, sheet or menu in front; null with none. */
    private fun title(): String? = roots().lastOrNull()?.takeIf { it !== front.activity!!.window.decorView }?.let(::titleOf)

    /** The title of window [root], else its first text. */
    private fun titleOf(root: View): String =
        (root.findViewById<TextView>(androidx.appcompat.R.id.alertTitle)?.text?.takeIf { it.isNotBlank() } ?: all(root).filterIsInstance<TextView>().firstOrNull { !it.text.isNullOrBlank() }?.text)?.toString()?.replace('\n', ' ')?.take(60) ?: "?"

    private fun told() = tasks.joinToString(" | ") { t -> t.joinToString(">") { it.type.simpleName.removeSuffix("Activity") } } +
        (away?.let { " away: ${it.intent.action}" } ?: title()?.let { " [$it]" } ?: "")

    /** All that shows and is stored, for telling whether a tap did anything. */
    private fun picture(): String = buildString {
        append(told())
        for (root in roots()) for (v in all(root)) {
            append(v.javaClass.simpleName).append(v.id).append(v.isEnabled).append(v.isSelected).append(v.isActivated).append(v.scrollX).append(',').append(v.scrollY)
            append(v.left).append(',').append(v.top).append(',').append(v.width).append(',').append(v.height).append(v.alpha).append(v.contentDescription).append(v.isFocused)
            if (v is Checkable) append(v.isChecked)
            if (v is TextView) append(v.text)
            append(';')
        }
        val stored = listOf(PreferenceManager.getDefaultSharedPreferences(context).all) + listOf("ui", "library", "shares").map { context.getSharedPreferences(it, Context.MODE_PRIVATE).all }
        append(stored).append(ShadowToast.shownToastCount())
    }

    // ------------------------------------------------------------------ steps

    private fun count(what: String) {
        tally.merge(what, 1, Int::plus)
    }

    private var before = ""

    /** The screens tapped on, each with what was tapped, and the last of them. */
    private val tappedHere = HashSet<String>()
    private var where = ""
    private var tappedName = ""
    private var tapped: View? = null

    /** Does [step], and tells it with what it was done to. */
    private fun take(step: ScreenStep): ScreenStep {
        tapped = null
        if (away != null && step.act !in WHILE_AWAY) {
            back(false)
            settle()
        }
        val place = if (step.act in REMAKES && away == null) Place() else null
        val what = act(step)
        if (place != null) {
            settle()
            if (away == null) place.compare(step.act.name)
        }
        count(front.type.simpleName + (title().takeIf { away == null }?.let { " [$it]" } ?: ""))
        return if (what == null) step else step.copy(what = what)
    }

    private fun act(step: ScreenStep): String? {
        val n = step.n
        when (step.act) {
            ScreenStep.Act.TAP, ScreenStep.Act.HOLD -> {
                val long = step.act == ScreenStep.Act.HOLD
                val spots = spots(long)
                val (view, name) = (if (step.what == null) spots.randomOrNull(Random(n)) else spots.firstOrNull { it.second == step.what }) ?: return (step.what ?: NOTHING).also { if (it != NOTHING) missed += at }
                val area = visible(view)!!
                before = picture()
                trace?.invoke("  at $area of ${view.rootView.width} x ${view.rootView.height}")

                tapped = view.takeUnless { long }
                where = told()
                tappedName = name
                // A sheet lies over the middle of what is outside it.
                val (x, y) = if (view.id == com.google.android.material.R.id.touch_outside) area.left + 2f to area.top + 2f else area.exactCenterX() to area.exactCenterY()
                touch(view.rootView, x, y, if (long) ViewConfiguration.getLongPressTimeout() + 100L else 0)
                return name
            }
            ScreenStep.Act.TOUCH -> {
                val root = touched().firstOrNull() ?: return null
                touch(root, root.width * (n % 10 + 0.5f) / 10, root.height * (n / 10 % 10 + 0.5f) / 10, 0)
            }
            ScreenStep.Act.KEY -> key(KEYS[n % KEYS.size])
            ScreenStep.Act.TYPE -> {
                val fields = touched().flatMap(::all).filterIsInstance<EditText>().filter { it.isEnabled && it.isFocusable && visible(it) != null }
                val field = fields.randomOrNull(Random(n)) ?: return NOTHING
                field.requestFocus()
                if (n % 2 == 0) field.text.clear()
                field.text.insert(field.selectionStart.coerceAtLeast(0), TYPED[n / 2 % TYPED.size])
                typed[idName(field)] = field.text.toString()
            }
            ScreenStep.Act.SCROLL -> {
                val down = n % 3 > 0
                val lists = touched().flatMap(::all).filter { visible(it) != null && it.canScrollVertically(if (down) 1 else -1) && (it is RecyclerView || it is AbsListView || it.isScrollContainer) }
                val list = lists.randomOrNull(Random(n)) ?: return NOTHING
                drag(list, if (down) -0.6f else 0.6f)
            }
            ScreenStep.Act.BACK -> key(KeyEvent.KEYCODE_BACK)
            ScreenStep.Act.WAIT -> pass(listOf(300L, 1_000L, 4_000L, 20_000L)[n % 4])
            ScreenStep.Act.TURN -> change { turned = !turned }
            ScreenStep.Act.SIZE -> change { size = (size + 1 + n % (SIZES.size - 1)) % SIZES.size }
            ScreenStep.Act.FONT -> change { font = (font + 1 + n % (FONTS.size - 1)) % FONTS.size }
            ScreenStep.Act.LANGUAGE -> change { language = (language + 1 + n % (LANGUAGES.size - 1)) % LANGUAGES.size }
            ScreenStep.Act.DARK -> change { dark = !dark }
            ScreenStep.Act.LEAVE -> {
                if (away != null) return null
                hide(front)
                context.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
                idle()
                if (n % 4 == 0) context.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND)
                if (n % 5 == 0) {
                    turned = !turned
                    configure()
                }
                show(front)
            }
            ScreenStep.Act.END -> end()
            ScreenStep.Act.LOW -> {
                @Suppress("DEPRECATION")
                val level = if (n % 2 == 0) ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL else ComponentCallbacks2.TRIM_MEMORY_COMPLETE
                context.onTrimMemory(level)
                for (t in tasks) for (s in t) s.activity?.onTrimMemory(level)
            }
            ScreenStep.Act.RETURN -> back(n % 3 > 0)
            ScreenStep.Act.WINDOW -> window()
        }
        return null
    }

    private fun change(what: () -> Unit) {
        what()
        configure()
        for ((i, t) in tasks.withIndex()) if (away == null || i != task) t.last().takeIf { it.controller != null }?.let(::hear)
    }

    private fun window() {
        if (away != null) return
        front.controller!!.pause()
        if (tasks.size > 1) {
            task = 1 - task
            front.controller!!.resume()
            return
        }
        tasks += ArrayList<Screen>()
        task = 1
        stack += Screen(ListActivity::class.java, launcher(), -1).also { make(it) }
    }

    private fun touch(root: View, x: Float, y: Float, held: Long) {
        val down = SystemClock.uptimeMillis()
        send(root, down, MotionEvent.ACTION_DOWN, x, y)
        if (held > 0) pass(held)
        send(root, down, MotionEvent.ACTION_UP, x, y)
        // A list's row hears of a tap once it was shown pressed.
        pass(100)
    }

    private fun send(root: View, down: Long, action: Int, x: Float, y: Float) {
        val e = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
        e.source = InputDevice.SOURCE_TOUCHSCREEN
        root.dispatchTouchEvent(e)
        e.recycle()
    }

    private fun drag(v: View, by: Float) {
        val r = visible(v)!!
        val root = v.rootView
        val down = SystemClock.uptimeMillis()
        val from = r.exactCenterY() - r.height() * by / 2
        send(root, down, MotionEvent.ACTION_DOWN, r.exactCenterX(), from)
        for (i in 1..8) {
            pass(16)
            send(root, down, MotionEvent.ACTION_MOVE, r.exactCenterX(), from + r.height() * by * i / 8)
        }
        // Held still at the end: nothing draws here, so a fling would never come to rest.
        for (i in 1..3) {
            pass(100)
            send(root, down, MotionEvent.ACTION_MOVE, r.exactCenterX(), from + r.height() * by)
        }
        send(root, down, MotionEvent.ACTION_UP, r.exactCenterX(), from + r.height() * by)
    }

    private fun key(code: Int) {
        val root = touched().firstOrNull(::focusable) ?: return
        val now = SystemClock.uptimeMillis()
        val taken = root.dispatchKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0))
        if (!taken) FOCUS[code]?.let { way ->
            val from = root.findFocus()
            if (from == null) root.restoreDefaultFocus() else from.focusSearch(way)?.takeIf { it !== from }?.requestFocus(way)
        }
        root.dispatchKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, code, 0))
    }

    // ------------------------------------------------------------------ rules

    /** What shows now, to be there again once the screens were made anew. */
    private inner class Place {
        private val type = front.type
        private val dialog = title()

        /** True in the folder picker, which closes with its screen and all opened from it. */
        private val picking = roots().any { it.findViewById<View>(R.id.picker_list) != null }
        private val words = if (picking) emptyMap() else roots().flatMap(::all).filterIsInstance<EditText>().filter { idName(it) in typed }.associate { idName(it) to it.text.toString() }
        private val checks = roots().lastOrNull().takeIf { dialog != null && it?.javaClass?.simpleName != POPUP }?.let(::all).orEmpty().filter { it is Checkable && it.id != View.NO_ID }.map { idName(it) + " " + spoken(it) to (it as Checkable).isChecked }.toMap()

        /** The sets of chips with all of them on, by their names: a filter that lets all through is none. */
        private val full = roots().lastOrNull()?.let(::all).orEmpty().filterIsInstance<ChipGroup>().map { g -> (0 until g.childCount).map(g::getChildAt).filterIsInstance<Chip>() }
            .filter { chips -> chips.size > 1 && chips.all { it.isChecked } }.flatten().map { idName(it) + " " + spoken(it) }.toSet()

        /** The dialogs that come back by themselves, and the text naming one the app opens again. */
        private val held = dialogs((front.activity as? FragmentActivity)?.supportFragmentManager)
        private val kept = KEPT.firstOrNull { !picking && front.activity!!.getString(it) == roots().lastOrNull()?.findViewById<TextView>(androidx.appcompat.R.id.alertTitle)?.text?.toString() }
        private val library = (front.activity as? ListActivity)?.let { a ->
            fun of(name: String) = ListActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(a)
            listOf(of("mode"), of("currentDir")?.toString(), a.selection.keys.toSet())
        }
        private val list = front.activity!!.window.decorView.let(::all).filterIsInstance<RecyclerView>().filter { it.canScrollVertically(1) || it.canScrollVertically(-1) }.maxByOrNull { it.width * it.height }
        private val scrolled = list?.canScrollVertically(-1) == true
        private val rows = list?.let { l -> (0 until l.childCount).map(l::getChildAt).filter { it.bottom > l.paddingTop && it.top < l.height }.map { spoken(it).take(NAMED) }.filter { it.isNotBlank() } }.orEmpty()

        /** Checks that this place, kept from before [act], shows now. */
        fun compare(act: String) {
            val now = Place()
            if (dialog != null && now.dialog == dialog) for ((name, on) in checks) now.checks[name]?.let { if (it != on && name !in full) breaks("$act: another choice in a dialog") { "'$name' in [$dialog] was ${if (on) "on" else "off"}" } }
            if (now.type != type) return breaks("$act: another screen") { "$type -> ${now.type}" }
            val name = type.simpleName
            for (kind in now.held) count("$act keeps $kind")
            for (lost in held - now.held.toSet()) breaks("$act: $lost closed") { "[$dialog] in $name -> [${now.dialog}]" }
            if (kept != null && now.kept != kept) breaks("$act: a dialog closed in $name") { "[$dialog] -> [${now.dialog}]" }
            for ((field, text) in words) if (now.words[field] != text && text.isNotEmpty() && (text.toIntOrNull() == null || now.words[field]?.toIntOrNull() != text.toInt())) breaks("$act: typed text lost in $field") { "'$text' in [$dialog] -> '${now.words[field]}' in [${now.dialog}]" }
            if (now.library != library) breaks("$act: another place in the library") { "$library -> ${now.library}" }
            if (dialog != null && now.dialog == null) count("$act closes $name [$dialog]")
            if (act == "LANGUAGE") return
            if (scrolled && rows.isNotEmpty() && now.rows.isNotEmpty() && rows.none { it in now.rows }) breaks("$act: scrolled away in $name") { "$rows -> ${now.rows}" }
        }
    }

    /** The kinds of dialogs shown that [manager] or a fragment in it holds. */
    private fun dialogs(manager: FragmentManager?): List<String> = manager?.fragments.orEmpty().flatMap { f ->
        listOfNotNull((f as? DialogFragment)?.takeIf { it.dialog?.isShowing == true }?.javaClass?.simpleName) + if (f.host != null) dialogs(f.childFragmentManager) else emptyList()
    }

    /**
     * Closes the windows screens left open as they went, as the system does: a dialog that keeps nothing typed or
     * picked goes with its screen. What still turns to one then fails as it would on a device.
     */
    private fun closeLeft() {
        for (w in windows()) {
            val a = screenOf(w)?.takeIf { it.isDestroyed } ?: continue
            count("closed with ${a.javaClass.simpleName}: ${titleOf(w)}")
            manager.removeViewImmediate(w)
        }
    }

    private fun check(step: ScreenStep?) {
        for (item in ShadowLog.getLogs()) {
            if (item.type < Log.WARN || item.throwable == null) continue
            // Robolectric's paths on Windows are not the ones the app's file provider knows.
            if ("Failed to find configured root" in item.throwable.message.orEmpty()) continue
            // There is no JPEG XL here, and what is asked of it is told to fail.
            if (item.throwable is NoJpegXl) continue
            breaks("logged ${item.tag}: ${item.msg.take(40)}") { item.msg + "\n" + item.throwable.stackTraceToString().lines().take(40).joinToString("\n") }
        }
        ShadowLog.clear()
        closeLeft()
        if (away != null) return
        for (root in roots()) for (v in all(root)) {
            if (v is TextView) text(v)
            if (v.isClickable && v.isEnabled && visible(v) != null) named(v)
        }
        val was = tapped
        // The same tap again may change nothing more: an empty form refused, all selected. A box always turns.
        val again = !tappedHere.add("$where $tappedName") && was?.let(::turnsOff) != true
        if (was != null && step != null && !again && !settled(was) && picture() == before) {
            breaks("does nothing: ${idName(was)} in ${front.type.simpleName}") { step.what.orEmpty() + " in " + told() }
        }
    }

    /** A tap on [v] may leave all as it is: what is chosen already, a field with the cursor, a text to select from, a slider's row, the reader at its book's end, all selected before, what is asked again and fails at once, what only keeps taps from what is under it, a picture turned. */
    private fun settled(v: View): Boolean = refused(v) ||
        v is Checkable && v.isChecked && !turnsOff(v) || atMiddle(v) || v.isSelected || v.isActivated || v is EditText || v is TextView && v.isTextSelectable || v.findViewById<View>(androidx.preference.R.id.seekbar) != null ||
            v.id in setOf(R.id.btn_prev_page, R.id.btn_next_page, R.id.menu_select_all, R.id.catalog_retry, R.id.settings_results, R.id.crop_rotate) || front.type == ModelsActivity::class.java && v.id == R.id.action

    /** True for what is refused in sight: a form that tells what is wrong with it, a view ring to be of too few or too many. */
    private fun refused(v: View): Boolean = v.id == android.R.id.button1 && all(v.rootView).any { it is TextInputLayout && it.error != null } ||
        v.id == R.id.toolbar_button_shown && roots().any { it.findViewById<View>(R.id.view_ring_list) != null }

    /** True for a box or switch that a tap turns off again, unlike one of several to pick from. */
    private fun turnsOff(v: View): Boolean = v is CompoundButton && v !is RadioButton && (v.parent as? ChipGroup)?.let { it.isSingleSelection || it.isSelectionRequired } != true

    /** True for a slider whose value is, to a step, what a tap on its middle picks. */
    private fun atMiddle(v: View): Boolean = v is Slider && abs(v.value - (v.valueFrom + v.valueTo) / 2) <= maxOf(v.stepSize, (v.valueTo - v.valueFrom) / 50)

    private fun text(v: TextView) {
        val text = v.text?.toString().orEmpty()
        // "Auf null" is German.
        PLACEHOLDER.find(text)?.takeIf { it.value != "null" || LANGUAGES[language] != "de" }?.let { breaks("raw placeholder in ${idName(v)}") { "'$text' in ${told()}" } }
        if (v is EditText || visible(v) == null || hidden(v)) return
        if (text.isBlank()) {
            // A badge too wide for its cover is a dot.
            if (v !is CompoundButton && v.id != R.id.badge && v.contentDescription.isNullOrBlank() && v.hint.isNullOrBlank() && v.compoundDrawablesRelative.all { it == null }) breaks("empty text: ${idName(v)} in ${front.type.simpleName}") { told() + " under " + under(v) }
            return
        }
        // Licenses and the notices of what the app is made with are in English.
        if (front.type == AboutActivity::class.java && (v.id == android.R.id.message || v.id == R.id.notice_text)) return
        val english = ENGLISH.getOrPut(language) { HashMap() }.getOrPut(text) { inEnglish(text).orEmpty() }
        if (english.isNotEmpty()) breaks("left in English: $english in ${idName(v)}") { "'$text' in ${LANGUAGES[language]}, ${told()}" }
    }

    /** The name of the app's text that [text], or a part of it, is in English though it reads otherwise in the language chosen, whatever is put into it. */
    private fun inEnglish(text: String): String? {
        if (language == 0) return null
        val english = TEXTS.getOrPut(LANGUAGES[0]) { Texts(LANGUAGES[0]) }
        val there = TEXTS.getOrPut(LANGUAGES[language]) { Texts(LANGUAGES[language]) }
        return (text.split('\n', '·').map(String::trim) + text).filter { it.length > 2 }.firstNotNullOfOrNull { part ->
            english.keys(part).takeIf { keys -> keys.none { english.forms[it] == there.forms[it] } && there.keys(part).isEmpty() }?.firstOrNull { it != GIVEN }
        }
    }

    /** The app's texts in the language of resource qualifier [tag], as written: plain ones, those of lists, and each form of those that count. */
    private inner class Texts(tag: String) {
        private val res = context.createConfigurationContext(Configuration(context.resources.configuration).apply { setLocale(Locale.forLanguageTag(tag.replace("-r", "-"))) }).resources
        val forms: Map<String, List<String>> = buildMap {
            for (f in R.string::class.java.fields) put(f.name, listOf(res.getString(f.getInt(null))))
            for (f in R.array::class.java.fields) res.getTextArray(f.getInt(null)).forEachIndexed { i, t -> if (t != null) put("${f.name}[$i]", listOf(t.toString())) }
            for (f in R.plurals::class.java.fields) put("${f.name}#", COUNTS.map { res.getQuantityText(f.getInt(null), it).toString() }.distinct())
        }
        private val whole = forms.entries.flatMap { (key, texts) -> texts.map { it to key } }.groupBy({ it.first }, { it.second })

        /** Those with something put into them and a word of their own to tell them by. */
        private val filled = forms.entries.flatMap { (key, texts) -> texts.filter { FILLED.containsMatchIn(it) && WORD.containsMatchIn(it.replace(FILLED, " ")) }.map { pattern(it, key.endsWith('#')) to key } }

        /** What [text] is with anything put into it, a number at least where it is [counted]. */
        private fun pattern(text: String, counted: Boolean): Regex {
            val out = StringBuilder(if (counted) "(?s:(?=.*\\d))" else "")
            var from = 0
            for (m in FILLED.findAll(text)) {
                out.append(Regex.escape(text.substring(from, m.range.first))).append(if (m.value == "%%") "%" else if (m.value.endsWith('d')) "[\\d\\p{Zs}.,]+" else "(?s:.+)")
                from = m.range.last + 1
            }
            return Regex(out.append(Regex.escape(text.substring(from))).toString())
        }

        /** The keys of the texts [text] can be. */
        fun keys(text: String): List<String> = whole[text] ?: filled.filter { (p, _) -> p.matches(text) }.map { it.second }
    }

    private fun hidden(v: View): Boolean = v.importantForAccessibility == View.IMPORTANT_FOR_ACCESSIBILITY_NO ||
        generateSequence(v) { it.parent as? View }.any { it.importantForAccessibility == View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS }

    private fun named(v: View) {
        if (hidden(v) || v.accessibilityNodeProvider != null || spoken(v).isNotBlank()) return
        if (v.id != View.NO_ID && all(v.rootView).any { it.labelFor == v.id }) return
        breaks("no name: ${idName(v)} in ${front.type.simpleName}") { told() + " under " + under(v) }
    }

    private fun under(v: View) = generateSequence(v.parent as? View) { it.parent as? View }.take(4).map(::idName).toList()

    /** Back leads out of the app. */
    private fun leave() {
        if (away != null) {
            back(false)
            settle()
        }
        if (tasks.size > 1) {
            val other = tasks[1 - task]
            for (s in other.reversed()) s.controller?.let { c -> if (s === other.last()) c.stop(); c.destroy() }
            tasks.remove(other)
            task = 0
        }
        val trail = ArrayList<String>()
        val closings = tally["app closed"] ?: 0
        for (i in 0 until MOST_BACKS) {
            trail += told()
            key(KeyEvent.KEYCODE_BACK)
            settle()
            check(null)
            if ((tally["app closed"] ?: 0) > closings) return
        }
        breaks("Back does not lead out of ${front.type.simpleName}") { trail.takeLast(12).joinToString("\n") }
    }

    companion object {
        /** Windows in dp: a tablet, a phone, half a tablet, a small window. */
        val SIZES = listOf(1480 to 924, 411 to 891, 740 to 924, 360 to 500)
        val FONTS = listOf(1f, 1.3f, 2f)
        val LANGUAGES = listOf("en-rUS", "de", "es", "fr", "ja", "ko", "pl", "uk", "zh-rCN")
        val TYPED = listOf("Harbor", "12", "é ü", "2", "a/b", "http://nas.example/x", "Harbor Light - 001", " ")
        val KEYS = listOf(
            KeyEvent.KEYCODE_TAB, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_ESCAPE
        )
        val FOCUS = mapOf(
            KeyEvent.KEYCODE_TAB to View.FOCUS_FORWARD, KeyEvent.KEYCODE_DPAD_DOWN to View.FOCUS_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT to View.FOCUS_RIGHT,
            KeyEvent.KEYCODE_DPAD_UP to View.FOCUS_UP, KeyEvent.KEYCODE_DPAD_LEFT to View.FOCUS_LEFT
        )
        const val NOTHING = "-"

        /** The top view of a menu's window. */
        const val POPUP = "PopupDecorView"

        /** The letters that tell a row by its name: how much follows it depends on the room there is. */
        const val NAMED = 14
        const val MOST_BACKS = 25
        val WHILE_AWAY = setOf(
            ScreenStep.Act.RETURN, ScreenStep.Act.END, ScreenStep.Act.TURN, ScreenStep.Act.DARK, ScreenStep.Act.LANGUAGE, ScreenStep.Act.FONT, ScreenStep.Act.SIZE, ScreenStep.Act.LOW
        )
        val REMAKES = setOf(
            ScreenStep.Act.TURN, ScreenStep.Act.SIZE, ScreenStep.Act.FONT, ScreenStep.Act.LANGUAGE, ScreenStep.Act.DARK, ScreenStep.Act.LEAVE, ScreenStep.Act.END
        )
        val PLACEHOLDER = Regex("""%(\d+\$)?[sdf]|\^[1-9]|\bnull\b""")

        /** The window whose top view a view is, if any. */
        val WINDOW_OF: (View) -> Window? = { v -> v.takeIf { it.javaClass.simpleName == "DecorView" }?.let { it.javaClass.getDeclaredField("mWindow").apply { isAccessible = true }.get(it) as Window? } }

        /** What runs the app's coroutines off the main thread; it tells how many are at work and wait to be. */
        val POOL by lazy { (Dispatchers.Default as ExecutorCoroutineDispatcher).executor }
        val STATES = listOf("CPU = (\\d+)", "blocking = (\\d+)", "global CPU queue size = (\\d+)", "global blocking queue size = (\\d+)").map(::Regex)

        /** The titles of dialogs opened again with their screen as they were left. */
        val KEPT = listOf(R.string.menu_rename, R.string.menu_new_folder, R.string.startup_resume_title, R.string.theme_save_as, R.string.theme_rename, R.string.pref_backup, R.string.menu_jump, R.string.search_site_edit, R.string.search_site_new)

        /** The name offered for a theme's copy: once given, it stays as it was. */
        const val GIVEN = "theme_copy_name"

        /** What a text has put into it. */
        val FILLED = Regex("""%%|%(\d+\$)?[-,.\d]*[a-zA-Z]|\^[1-9]""")
        val WORD = Regex("""\p{L}{4}""")

        /** Numbers that between them take every form of a text that counts. */
        val COUNTS = listOf(0, 1, 2, 3, 5, 11, 21, 100, 1_000_000)
        private val TEXTS = HashMap<String, Texts>()

        /** The app's text a text seen is in English, by the language it showed in; empty for none. */
        private val ENGLISH = HashMap<Int, HashMap<String, String>>()
    }
}
