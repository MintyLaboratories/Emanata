package minty.emanata.ui

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.View.MeasureSpec
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePaddingRelative
import androidx.lifecycle.lifecycleScope
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import minty.emanata.R
import minty.emanata.data.Prefs
import minty.emanata.theme.BackgroundImage
import minty.emanata.theme.BackgroundImages
import minty.emanata.theme.LiveTheme
import minty.emanata.theme.ThemeColors
import minty.emanata.theme.ThemeDerivation
import minty.emanata.theme.ThemeJson
import minty.emanata.theme.ThemeKey
import minty.emanata.theme.ThemePreset
import minty.emanata.theme.ThemePresets
import minty.emanata.theme.ThemeResources
import minty.emanata.theme.ThemeRole
import minty.emanata.theme.ThemeStore
import minty.emanata.ui.colorpicker.ColorPickerDialog
import minty.emanata.util.AppDispatchers

/**
 * The Theme screen: Appearance (System / Light / Dark), the presets, a preview of real components
 * in the chosen preset's light and dark, and its key colors. Built-ins are read-only (Save as… copies one);
 * the user's own can be renamed, deleted, exported and changed key by key ([ColorPickerDialog]). Every change
 * applies at once ([LiveTheme]): this screen is made again behind a short fade.
 */
class ThemeActivity : ThemedActivity() {
    private lateinit var store: ThemeStore
    private lateinit var prefs: Prefs
    private var dialog: AlertDialog? = null
    internal val background = BackgroundSection(this)

    /** The key color the open picker edits; kept through recreation so its answer lands on the same key. */
    private data class Editing(val presetId: String, val key: ThemeKey, val dark: Boolean)
    private var editing: Editing? = null

    /** The [dialog] open for a theme's name: a new one for the preset renamed, else one for a copy of it; opened again with what is typed when this screen is made again. */
    private class Naming(val presetId: String, val rename: Boolean, val dialog: AlertDialog)
    private var naming: Naming? = null

    /** Exports the chosen preset, as the Export button does: it is still the chosen one when the file comes back. */
    private val exportLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri == null) return@registerForActivityResult
        val theme = exported(current())
        lifecycleScope.launch {
            val screen = coroutineContext.job
            // Written, and a failure told, even when the screen closes meanwhile.
            withContext(NonCancellable) {
                val failure = withContext(AppDispatchers.io) {
                    val picture = (theme.background?.image as? BackgroundImage.File)?.let { BackgroundImages(this@ThemeActivity).bytes(it.name) }
                    val text = ThemeJson.export(theme, picture)
                    runCatching { contentResolver.openOutputStream(uri, "wt")!!.use { it.write(text.toByteArray(Charsets.UTF_8)) } }.exceptionOrNull()
                }
                when {
                    failure != null -> Toast.makeText(applicationContext, FileProblemText.failed(this@ThemeActivity, getString(R.string.theme_export_failed), failure), Toast.LENGTH_LONG).show()
                    screen.isActive -> toast(R.string.theme_exported)
                }
            }
        }
    }

    private val importLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        val asked = store.askChoice()
        lifecycleScope.launch {
            val screen = coroutineContext.job
            // Added even when the screen closes meanwhile; whichever screen shows then takes its colors.
            val added = withContext(NonCancellable) {
                val preset = withContext(AppDispatchers.io) { readCapped(uri)?.let(::imported) }
                // Told in any case, as a failed restore is.
                    ?: return@withContext false.also { Toast.makeText(applicationContext, getString(R.string.theme_import_failed), Toast.LENGTH_SHORT).show() }
                store.add(preset.copy(name = freeName(preset.name.ifBlank { getString(R.string.theme_imported_name) })), asked)
                if (!screen.isActive) LiveTheme.reload(applicationContext)
                true
            }
            ensureActive()
            if (added) applyOrShow()
        }
    }

    /** The text of the file at [uri]; null when it cannot be read or is larger than any theme. Blocking. */
    private fun readCapped(uri: Uri): String? = runCatching {
        contentResolver.openInputStream(uri)?.use { input ->
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(8192)
            while (out.size() <= MAX_IMPORT_BYTES) {
                val n = input.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
            }
            if (out.size() > MAX_IMPORT_BYTES) null else out.toString(Charsets.UTF_8.name())
        }
    }.getOrNull()

    /** The theme in a file's [text], its picture kept here; without its background when that picture is not in it or unreadable. Null for no theme. Blocking. */
    private fun imported(text: String): ThemePreset? {
        val preset = ThemeJson.import(text, "") ?: return null
        val background = preset.background?.takeIf { it.image is BackgroundImage.File } ?: return preset
        val name = ThemeJson.picture(text)?.let(BackgroundImages(this)::keepCopy)
        return preset.copy(background = name?.let { background.copy(image = BackgroundImage.File(it)) })
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_theme)
        store = ThemeStore(this)
        prefs = Prefs(this)
        val toolbar = findViewById<MaterialToolbar>(R.id.theme_toolbar)
        setSupportActionBar(toolbar)
        toolbar.setNavigationOnClickListener { finish() }
        editing = savedInstanceState?.let { state ->
            val id = state.getString(STATE_PRESET) ?: return@let null
            val key = state.getString(STATE_KEY)?.let(ThemeKey::of) ?: return@let null
            Editing(id, key, state.getBoolean(STATE_DARK))
        }
        supportFragmentManager.setFragmentResultListener(PICK_KEY, this) { _, result ->
            val target = editing ?: return@setFragmentResultListener
            editing = null
            ColorPickerDialog.picked(result)?.let { picked(target, it) }
        }
        setUpMode()
        show()
        background.followAdding()
        savedInstanceState?.getBundle(STATE_NAME)?.let { typed ->
            val preset = store.find(savedInstanceState.getString(STATE_NAMED).orEmpty()) ?: return@let
            if (savedInstanceState.getBoolean(STATE_RENAME)) rename(preset) else saveAs(preset)
            naming?.dialog?.onRestoreInstanceState(typed)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        editing?.let {
            outState.putString(STATE_PRESET, it.presetId)
            outState.putString(STATE_KEY, it.key.id)
            outState.putBoolean(STATE_DARK, it.dark)
        }
        naming?.takeIf { it.dialog.isShowing }?.let {
            outState.putString(STATE_NAMED, it.presetId)
            outState.putBoolean(STATE_RENAME, it.rename)
            outState.putBundle(STATE_NAME, it.dialog.onSaveInstanceState())
        }
    }

    override fun onDestroy() {
        dialog?.dismiss()
        dialog = null
        background.dismiss()
        super.onDestroy()
    }

    private fun setUpMode() {
        val group = findViewById<MaterialButtonToggleGroup>(R.id.theme_mode)
        val values = resources.getStringArray(R.array.theme_values).toList()
        val names = resources.getStringArray(R.array.theme_entries)
        val ids = listOf(R.id.theme_mode_system, R.id.theme_mode_light, R.id.theme_mode_dark)
        ids.forEachIndexed { i, id -> findViewById<MaterialButton>(id).text = names[i] }
        group.check(ids[values.indexOf(prefs.theme).coerceAtLeast(0)])
        group.addOnButtonCheckedListener { _, id, checked ->
            if (!checked) return@addOnButtonCheckedListener
            val value = values[ids.indexOf(id)]
            if (value == prefs.theme) return@addOnButtonCheckedListener
            prefs.theme = value
            AppCompatDelegate.setDefaultNightMode(prefs.nightMode)
        }
    }

    private val dark: Boolean get() = LibraryBackground.isDark(this)

    /** The preset shown: the chosen one, or Infinity where presets are not supported. */
    private fun current(): ThemePreset = if (LiveTheme.supported) store.current() else store.find(ThemePresets.INFINITY)!!

    /** In a window too narrow for two, the dark preview goes under the light one. */
    private fun stackPreviews() {
        if (resources.configuration.screenWidthDp >= Compact.LIMIT_DP) return
        findViewById<LinearLayout>(R.id.theme_preview).orientation = LinearLayout.VERTICAL
        for (id in listOf(R.id.theme_preview_light, R.id.theme_preview_dark)) {
            findViewById<View>(id).updateLayoutParams<LinearLayout.LayoutParams> {
                width = LinearLayout.LayoutParams.MATCH_PARENT
                weight = 0f
                marginStart = 0
                marginEnd = 0
                topMargin = if (id == R.id.theme_preview_dark) dp(8) else 0
            }
        }
    }

    /** Fills the screen for the preset chosen now. */
    internal fun show() {
        val current = current()
        val supported = LiveTheme.supported
        findViewById<View>(R.id.theme_unsupported).isVisible = !supported
        fillPresets(current, if (supported) store.all() else listOf(current))
        findViewById<View>(R.id.theme_save_as).apply { isVisible = supported; setOnClickListener { saveAs(current) } }
        findViewById<View>(R.id.theme_rename).apply { isVisible = supported && !current.builtIn; setOnClickListener { rename(current) } }
        findViewById<View>(R.id.theme_delete).apply { isVisible = supported && !current.builtIn; setOnClickListener { delete(current) } }
        findViewById<View>(R.id.theme_export).apply { isVisible = supported; setOnClickListener { export(current) } }
        findViewById<View>(R.id.theme_import).apply { isVisible = supported; setOnClickListener { importLauncher.launch(arrayOf("application/json", "text/plain", "application/octet-stream")) } }
        val colors = ThemeDerivation.derive(current)
        background.clearPanes()
        stackPreviews()
        preview(findViewById(R.id.theme_preview_light), colors, dark = false)
        preview(findViewById(R.id.theme_preview_dark), colors, dark = true)
        background.show()
        findViewById<View>(R.id.theme_read_only).isVisible = supported && current.builtIn
        listOf(R.id.theme_keys_title, R.id.theme_keys_hint, R.id.theme_keys).forEach { findViewById<View>(it).isVisible = supported }
        fillKeys(current)
    }

    private fun fillPresets(current: ThemePreset, presets: List<ThemePreset>) {
        val list = findViewById<LinearLayout>(R.id.theme_presets)
        list.removeAllViews()
        val inflater = LayoutInflater.from(this)
        for (preset in presets) {
            val row = inflater.inflate(R.layout.item_theme_preset, list, false) as MaterialCardView
            val chosen = preset.id == current.id
            row.tag = preset.id
            row.isChecked = chosen
            row.findViewById<TextView>(R.id.preset_name).text = ThemeText.name(this, preset)
            row.findViewById<TextView>(R.id.preset_desc).apply {
                isVisible = preset.id == ThemePresets.SYSTEM
                setText(R.string.theme_system_desc)
            }
            row.findViewById<View>(R.id.preset_check).visibility = if (chosen) View.VISIBLE else View.INVISIBLE
            val swatches = row.findViewById<LinearLayout>(R.id.preset_swatches)
            val palette = preset.palette(dark)
            for (key in listOf(ThemeKey.PRIMARY, ThemeKey.SECONDARY, ThemeKey.TERTIARY, ThemeKey.NEUTRAL)) {
                swatches.addView(ImageView(this).apply {
                    setImageDrawable(swatch(palette[key], SWATCH_DP))
                    layoutParams = LinearLayout.LayoutParams(dp(SWATCH_DP), dp(SWATCH_DP)).apply { marginStart = dp(4) }
                })
            }
            row.setOnClickListener { choose(preset.id) }
            list.addView(row)
        }
    }

    private fun fillKeys(current: ThemePreset) {
        val list = findViewById<LinearLayout>(R.id.theme_keys)
        list.removeAllViews()
        val inflater = LayoutInflater.from(this)
        val light = current.palette(false)
        val darkPalette = current.palette(true)
        val rows = ArrayList<View>()
        for (group in ThemeKey.Group.entries) {
            list.addView(TextView(this).apply {
                setTextAppearance(R.style.TextAppearance_Emanata_Label)
                setTextColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurfaceVariant))
                setPadding(0, dp(12), 0, dp(4))
                text = ThemeText.group(this@ThemeActivity, group)
            })
            for (key in ThemeKey.entries.filter { it.group == group }) {
                val row = inflater.inflate(R.layout.item_theme_key, list, false)
                row.tag = key.id
                val name = ThemeText.key(this, key)
                row.findViewById<TextView>(R.id.key_name).text = name
                keyButton(row.findViewById(R.id.key_light), light[key], getString(R.string.theme_light_color, name, ThemeJson.hex(light[key]))) { edit(current, key, dark = false) }
                keyButton(row.findViewById(R.id.key_dark), darkPalette[key], getString(R.string.theme_dark_color, name, ThemeJson.hex(darkPalette[key]))) { edit(current, key, dark = true) }
                list.addView(row)
                rows += row
            }
        }
        stackKeys(rows)
    }

    /** Puts every row's buttons under its name where the longest word of the names would lack the room beside them, as with large text on a phone. */
    private fun stackKeys(rows: List<View>) {
        val free = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        val buttons = rows.maxOf { it.findViewById<View>(R.id.key_colors).apply { measure(free, free) }.measuredWidth }
        val word = rows.maxOf { row -> row.findViewById<TextView>(R.id.key_name).let { name -> name.text.split(' ').maxOf { name.paint.measureText(it) } } }
        val room = resources.displayMetrics.widthPixels - 2 * resources.getDimensionPixelSize(R.dimen.space_4)
        if (buttons + word <= room) return
        for (row in rows) {
            (row as LinearLayout).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.START }
            row.findViewById<View>(R.id.key_name).updateLayoutParams<LinearLayout.LayoutParams> { width = LinearLayout.LayoutParams.MATCH_PARENT; weight = 0f }
            // Two buttons at the largest text just about fill a phone's width.
            for (id in listOf(R.id.key_light, R.id.key_dark)) row.findViewById<View>(id).updatePaddingRelative(start = dp(10), end = dp(10))
        }
    }

    private fun keyButton(button: MaterialButton, color: Int, description: String, onClick: () -> Unit) {
        button.text = ThemeJson.hex(color)
        button.icon = swatch(color, 18)
        button.iconTint = null
        button.contentDescription = description
        button.setOnClickListener { onClick() }
    }

    private fun swatch(color: Int, sizeDp: Int) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
        setSize(dp(sizeDp), dp(sizeDp))
        setStroke(dp(1), MaterialColors.getColor(this@ThemeActivity, com.google.android.material.R.attr.colorOutline, 0))
    }

    /** Real components in [colors]' light or [dark] mode, in a context of their own carrying them. */
    private fun preview(frame: FrameLayout, colors: ThemeColors, dark: Boolean) {
        frame.removeAllViews()
        val context = previewContext(colors, dark)
        val view = LayoutInflater.from(context).inflate(R.layout.theme_preview, frame, false)
        view.findViewById<TextView>(R.id.preview_mode).setText(if (dark) R.string.theme_preview_dark else R.string.theme_preview_light)
        pill(view.findViewById(R.id.preview_read), R.attr.colorRead)
        pill(view.findViewById(R.id.preview_progress), R.attr.colorInProgress)
        background.addPane(frame, view, dark)
        frame.addView(view)
    }

    private fun previewContext(colors: ThemeColors, dark: Boolean): Context {
        val base = ThemeResources.inMode(this, dark)
        if (LiveTheme.supported) LiveTheme.loaderFor(this, colors)?.let { base.resources.addLoaders(it) }
        return ContextThemeWrapper(base, R.style.Theme_Emanata).apply {
            uiFont.applyTo(theme)
            if (dark && prefs.pureBlack) theme.applyStyle(R.style.ThemeOverlay_Emanata_PureBlack, true)
        }
    }

    private fun pill(view: TextView, role: Int) {
        view.background = GradientDrawable().apply {
            cornerRadius = 40f * resources.displayMetrics.density
            setColor(MaterialColors.getColor(view, role))
        }
    }

    private fun choose(id: String) {
        if (id == store.currentId) return
        store.select(id)
        applyOrShow()
    }

    /** Applies the preset chosen now; when its colors are the ones shown, only the screen is filled again. */
    private fun applyOrShow() {
        if (!LiveTheme.reload(this)) show()
        if (LiveTheme.failed(this)) Toast.makeText(applicationContext, getText(R.string.theme_apply_failed), Toast.LENGTH_LONG).show()
    }

    private fun edit(current: ThemePreset, key: ThemeKey, dark: Boolean) {
        if (current.builtIn) return saveAs(current)
        val palette = current.palette(dark)
        val name = ThemeText.key(this, key)
        val title = getString(if (dark) R.string.theme_dark_color else R.string.theme_light_color, name, ThemeJson.hex(palette[key]))
        // The colors picked last and the mode's key colors as the picker's row; the contrast badge measures against the mode's background.
        val offered = (prefs.recentColors + ThemeKey.entries.map { palette[it] }).distinct().toIntArray()
        val background = if (key == ThemeKey.NEUTRAL) null else ThemeDerivation.derive(current).of(dark).getValue(ThemeRole.BACKGROUND)
        // Set after: a picker this one replaces answers first.
        if (ColorPickerDialog.show(supportFragmentManager, PICK_KEY, palette[key], title, offered, background)) editing = Editing(current.id, key, dark)
    }

    /** Stores [color] for [target]'s key and applies it. */
    private fun picked(target: Editing, color: Int) {
        val preset = store.find(target.presetId)?.takeUnless { it.builtIn } ?: return
        if (preset.palette(target.dark)[target.key] == color) return
        prefs.recentColors = listOf(color) + prefs.recentColors
        store.update(preset.with(target.dark, target.key, color))
        applyOrShow()
    }

    private fun saveAs(current: ThemePreset) {
        val dialog = askName(getString(R.string.theme_save_as), freeName(getString(R.string.theme_copy_name, ThemeText.name(this, current))), except = null) { name ->
            // As stored now: the opacity slider changes it without filling the screen again.
            store.saveAs(store.find(current.id) ?: current, name)
            applyOrShow()
        }
        naming = Naming(current.id, rename = false, dialog)
    }

    private fun rename(current: ThemePreset) {
        val dialog = askName(getString(R.string.theme_rename), current.name, except = current.id) { name ->
            store.rename(current.id, name)
            show()
        }
        naming = Naming(current.id, rename = true, dialog)
    }

    private fun delete(current: ThemePreset) {
        dialog = confirm(this, getString(R.string.theme_delete_title, current.name), getString(R.string.theme_delete_msg), R.string.delete) {
            store.delete(current.id)
            applyOrShow()
        }
    }

    private fun export(current: ThemePreset) {
        exportLauncher.launch(ThemeText.name(this, current).replace(UNSAFE, "_") + ".json")
    }

    /** [preset] as a file holds it: both modes, and its shown name. */
    private fun exported(preset: ThemePreset): ThemePreset = preset.complete().copy(name = ThemeText.name(this, preset))

    /** True when no built-in and none of the user's themes ([except] aside) is called [name]. */
    private fun nameFree(name: String, except: String? = null) = store.nameFree(name, except, ThemeText.builtInNames(this))

    /** [name], or with " (2)", " (3)"… added until no theme has it. */
    private fun freeName(name: String): String {
        if (nameFree(name)) return name
        var n = 2
        while (!nameFree("$name ($n)")) n++
        return "$name ($n)"
    }

    /** Asks for a theme name, refusing an empty one and one a built-in or the user's other themes ([except] aside) have. */
    private fun askName(title: String, initial: String, except: String?, onName: (String) -> Unit): AlertDialog {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_theme_name, null)
        val layout = view.findViewById<TextInputLayout>(R.id.theme_name_layout)
        val input = view.findViewById<TextInputEditText>(R.id.theme_name_input)
        input.setText(initial)
        input.selectAll()
        val d = AlertDialog.Builder(this)
            .setTitle(title)
            .setView(view)
            .setPositiveButton(R.string.save, null)
            .setNegativeButton(R.string.cancel, null)
            .showTyping(input)
        dialog = d
        d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val name = input.text?.toString()?.trim().orEmpty()
            layout.error = when {
                name.isEmpty() -> getString(R.string.theme_name_empty)
                !nameFree(name, except) -> getString(R.string.theme_name_taken)
                else -> null
            }
            if (layout.error != null) return@setOnClickListener
            d.dismiss()
            onName(name)
        }
        return d
    }

    private fun toast(text: Int) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private companion object {
        const val PICK_KEY = "theme_key_color"
        const val STATE_PRESET = "editing_preset"
        const val STATE_KEY = "editing_key"
        const val STATE_DARK = "editing_dark"
        const val STATE_NAMED = "named_preset"
        const val STATE_RENAME = "name_renames"
        const val STATE_NAME = "name_typed"
        const val SWATCH_DP = 18
        /** A theme's colors, and its picture in Base64. */
        const val MAX_IMPORT_BYTES = 64 * 1024 + BackgroundImages.MAX_BYTES / 3 * 4
        val UNSAFE = Regex("""[\\/:*?"<>|\s]+""")
    }
}
