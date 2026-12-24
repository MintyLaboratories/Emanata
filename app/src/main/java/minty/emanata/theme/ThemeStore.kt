package minty.emanata.theme

import android.content.Context
import minty.emanata.data.Prefs
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * The theme presets: the built-ins ([ThemePresets]) and the user's own (stored as JSON), and which one
 * is chosen ([Prefs.themePreset]). An unknown choice reads as Infinity. A built-in's background can be
 * changed without a copy: the change is stored apart ([Prefs.themeBackgrounds]).
 */
class ThemeStore(context: Context) {
    private val context = context.applicationContext
    private val prefs = Prefs(context)

    val currentId: String get() = prefs.themePreset

    fun customs(): List<ThemePreset> = ThemeJson.readAll(prefs.themeCustoms)

    fun all(): List<ThemePreset> = ThemePresets.all(context).map(::withBackground) + customs()

    fun find(id: String): ThemePreset? = when (id) {
        ThemePresets.INFINITY -> ThemePresets.infinity(context)
        ThemePresets.SYSTEM -> ThemePresets.system(context)
        else -> ThemePresets.handmade().firstOrNull { it.id == id }
    }?.let(::withBackground) ?: customs().firstOrNull { it.id == id }

    fun current(): ThemePreset = find(currentId) ?: withBackground(ThemePresets.infinity(context))

    private fun withBackground(builtIn: ThemePreset): ThemePreset = builtIn.copy(background = builtInBackground(builtIn.id))

    /** Built-in [id]'s background as the user left it, else as it comes. */
    private fun builtInBackground(id: String): ThemeBackground? {
        val changed = changedBackgrounds()
        return if (changed.has(id)) ThemeBackground.of(changed.optJSONObject(id)) else ThemePresets.background(id)
    }

    /** Built-ins' changed backgrounds by theme id, null for one taken away. */
    private fun changedBackgrounds(): JSONObject = runCatching { JSONObject(prefs.themeBackgrounds) }.getOrDefault(JSONObject())

    /** The background of theme [id], the chosen one by default; Infinity's for an unknown one, as its colors are. */
    fun background(id: String = currentId): ThemeBackground? {
        if (id in ThemePresets.ORDER) return builtInBackground(id)
        val own = customs().firstOrNull { it.id == id } ?: return builtInBackground(ThemePresets.INFINITY)
        return own.background
    }

    /** Notes that theme [id]'s background is being asked for, one that takes time to make: [setBackground] takes what this gives. */
    fun askBackground(id: String): Any = ask(id)

    /** Notes that a theme that takes time to read is being asked for, to be chosen: [add] takes what this gives. */
    fun askChoice(): Any = ask(CHOICE)

    private fun ask(what: String): Any = Any().also { asked[what] = it }

    /**
     * Gives theme [id] [background], or none; a built-in keeps the change apart from what it comes with.
     * One [asked] for earlier ([askBackground]) gives way to any set or asked for since; [placeBackground] is neither.
     */
    fun setBackground(id: String, background: ThemeBackground?, asked: Any = ask(id)) {
        if (ThemeStore.asked[id] === asked) putBackground(id, background)
    }

    /**
     * Changes how the background of theme [id] lies with [change], which keeps its image; nothing where it has none.
     * One asked for earlier ([askBackground]) still takes its place.
     */
    fun placeBackground(id: String, change: (ThemeBackground) -> ThemeBackground) {
        background(id)?.let { putBackground(id, change(it)) }
    }

    private fun putBackground(id: String, background: ThemeBackground?) {
        if (id in ThemePresets.ORDER) {
            val changed = changedBackgrounds()
            if (background == ThemePresets.background(id)) changed.remove(id) else changed.put(id, background?.toJson() ?: JSONObject.NULL)
            prefs.themeBackgrounds = changed.toString()
        } else {
            find(id)?.let { update(it.copy(background = background)) }
        }
    }

    /** The names of the pictures ([BackgroundImages]) any theme shows. */
    fun pictures(): Set<String> =
        (ThemePresets.ORDER.map(::builtInBackground) + customs().map { it.background })
            .mapNotNullTo(HashSet()) { (it?.image as? BackgroundImage.File)?.name }

    /** The colors to lay over the app's: null for Infinity (or an unknown choice), which are the app's own. */
    fun colors(): ThemeColors? {
        if (currentId == ThemePresets.INFINITY) return null
        val preset = find(currentId) ?: return null
        return ThemeDerivation.derive(preset)
    }

    fun select(id: String) {
        ask(CHOICE)
        prefs.themePreset = id
    }

    /** A copy of [source] named [name], both modes complete, added to the user's own and chosen. */
    fun saveAs(source: ThemePreset, name: String): ThemePreset = add(source.copy(name = name))

    /**
     * Adds [imported] (any id it had replaced), both modes complete, to the user's own and chooses it;
     * one [asked] for earlier ([askChoice]) is not chosen when another was chosen or asked for since.
     */
    fun add(imported: ThemePreset, asked: Any = askChoice()): ThemePreset {
        val copy = imported.complete().copy(id = newId(), builtIn = false)
        putCustoms(customs() + copy)
        if (ThemeStore.asked[CHOICE] === asked) select(copy.id)
        return copy
    }

    /** Replaces the user's own preset of [preset]'s id; built-ins are not changed. */
    fun update(preset: ThemePreset) {
        if (preset.builtIn) return
        putCustoms(customs().map { if (it.id == preset.id) preset else it })
    }

    fun rename(id: String, name: String) {
        putCustoms(customs().map { if (it.id == id) it.copy(name = name) else it })
    }

    /** Removes the user's own preset [id]; when it was chosen, Infinity is. */
    fun delete(id: String) {
        putCustoms(customs().filterNot { it.id == id })
        if (currentId == id) select(ThemePresets.INFINITY)
    }

    /**
     * True when [name] (ignoring case and surrounding spaces) is none of [reserved] (the built-ins' shown
     * names) and free among the user's own presets, [except] aside.
     */
    fun nameFree(name: String, except: String? = null, reserved: Collection<String> = emptyList()): Boolean {
        val n = name.trim()
        return reserved.none { it.trim().equals(n, ignoreCase = true) } &&
            customs().none { it.id != except && it.name.trim().equals(n, ignoreCase = true) }
    }

    private fun putCustoms(presets: List<ThemePreset>) {
        prefs.themeCustoms = ThemeJson.writeAll(presets)
    }

    private fun newId() = "custom-" + UUID.randomUUID().toString().take(8)

    private companion object {
        /** In [asked], which theme is chosen; a theme's id stands for its background. */
        const val CHOICE = "choice"

        /** What was asked for last, by any store of the app. */
        val asked = ConcurrentHashMap<String, Any>()
    }
}
