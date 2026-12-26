package minty.emanata.ui

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuInflater
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.ArrayRes
import androidx.appcompat.app.AlertDialog
import android.widget.CheckBox
import android.widget.Toast
import androidx.appcompat.app.AppCompatDelegate
import androidx.appcompat.widget.SearchView
import androidx.core.view.MenuProvider
import androidx.core.view.updateLayoutParams
import android.text.TextUtils
import android.text.format.Formatter
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.withStarted
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceGroup
import androidx.preference.SeekBarPreference
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.color.MaterialColors
import minty.emanata.R
import minty.emanata.ai.AiChain
import minty.emanata.ai.AiLoad
import minty.emanata.ai.AiModel
import minty.emanata.ai.AiPicks
import minty.emanata.ai.AiStep
import minty.emanata.ai.BuiltInModel
import minty.emanata.ai.ChainKind
import minty.emanata.ai.Downloads
import minty.emanata.ai.FileSet
import minty.emanata.ai.ModelDownloads
import minty.emanata.ai.ModelStore
import minty.emanata.ai.Models
import minty.emanata.ai.PageLimits
import minty.emanata.ai.PageTimes
import minty.emanata.ai.UserModels
import minty.emanata.data.AiSuggest
import minty.emanata.data.AskedWrites
import minty.emanata.data.BookCaches
import minty.emanata.data.CoverShape
import minty.emanata.data.CropAnchor
import minty.emanata.data.Library
import minty.emanata.data.LibraryData
import minty.emanata.data.FabAction
import minty.emanata.data.OutputLocation
import minty.emanata.data.Prefs
import minty.emanata.data.SettingsRepository
import minty.emanata.data.StorageRoot
import minty.emanata.data.StorageRoots
import minty.emanata.data.Thrift
import minty.emanata.data.StartupLocation
import minty.emanata.net.MeteredStart
import minty.emanata.net.MeteredUse
import minty.emanata.net.RemoteCache
import minty.emanata.net.Remotes
import minty.emanata.net.AesGcmBox
import minty.emanata.net.ShareBackup
import minty.emanata.net.ShareStore
import minty.emanata.reader.AutoScroll
import minty.emanata.reader.TallPages
import minty.emanata.reader.TapZones
import minty.emanata.theme.LiveTheme
import minty.emanata.theme.UiFont
import minty.emanata.util.AppDispatchers
import minty.emanata.util.Backup
import minty.emanata.util.Languages
import minty.emanata.util.Locales
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class SettingsFragment : PreferenceFragmentCompat() {

    /** Shows the AI choices again ([setUpAi]). */
    private var refreshAi: () -> Unit = {}

    /** Lists each AI step's choices again, the slow models hidden while Keep it simple is on ([setUpAi]). */
    private var fillAi: (keepSimple: Boolean) -> Unit = {}

    /** The question how to export a backup open now, whether share passwords are [saved] and the file [picked] already, if any. */
    private class Exporting(val dialog: AlertDialog, val saved: Boolean, val picked: Uri?)
    private var exporting: Exporting? = null

    /** The password typed for the backup being exported, while its file is picked or this screen is made again. */
    private val backupPassword by lazy { ViewModelProvider(this)[BackupPassword::class.java] }

    /** True when a password was typed for it; [backupPassword] has lost it if the app was stopped meanwhile. */
    private var exportLocked = false

    /** The backup being restored, while [unlockDialog] asks for its password. */
    private val lockedBackup by lazy { ViewModelProvider(this)[LockedBackup::class.java] }
    private var unlockDialog: AlertDialog? = null

    /** The password typed in [unlockDialog], while this screen is made again. */
    private val unlockPassword by lazy { ViewModelProvider(this)["unlock", BackupPassword::class.java] }

    /** The Search sites dialogs open now. */
    private val siteDialogs = SearchSitesDialog.Open()

    /** False when the backup being exported leaves share passwords out. */
    private var exportPasswords = true

    /** The search's text while the search is open, else null. */
    private var query: String? = null

    /** False once the search's keyboard was closed, so making the screen again leaves it closed. */
    private var typing = true

    /** Tints the setting a search result opened ([reveal]). */
    private val flash by lazy {
        SettingFlash(MaterialColors.getColor(requireContext(), androidx.appcompat.R.attr.colorPrimary, 0) and 0xFFFFFF or (FLASH_ALPHA shl 24))
    }

    /** The settings search results opened, which show although Keep it simple hides them, until it changes or Settings is left. */
    private val revealed = HashSet<Preference>()

    /** Keep it simple as the settings show now. */
    private var simple = false

    private val results = SettingResults { key ->
        searchItem?.collapseActionView()
        reveal(key)
    }

    private var searchItem: MenuItem? = null
    private var foldItem: MenuItem? = null
    private var resultsView: View? = null
    private var resultsEmpty: View? = null

    private val exportLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
            val password = backupPassword.take()
            when {
                uri == null -> password?.fill('\u0000')
                // The app was stopped while the file was picked: asks again, for the same file.
                exportLocked && password == null -> askBackup(uri)
                else -> export(uri, exportPasswords, password)
            }
        }

    /** Writes a backup to [uri], share passwords in it unless not [withPasswords], sealed with [password] if any, which is wiped. */
    private fun export(uri: Uri, withPasswords: Boolean, password: CharArray?) {
        val app = requireContext().applicationContext
        lifecycleScope.launch {
            var unopened = false
            // Sealing share passwords takes a moment; the file is written even when the screen closes meanwhile.
            val failure = withContext(NonCancellable) {
                runCatching {
                    // Made whole before the file is opened, which empties it; and before a clear asked for after it.
                    val backup = inTurn(app, AskedWrites.EVERYTHING) { Backup.export(app, withPasswords, password = password) { unopened = true }.toByteArray(Charsets.UTF_8) }
                    withContext(AppDispatchers.io) { app.contentResolver.openOutputStream(uri, "wt")!!.use { it.write(backup) } }
                }.also { password?.fill('\u0000') }.exceptionOrNull()
            }
            if (failure == null && unopened) return@launch tell(app, R.string.backup_partly)
            if (failure == null) return@launch toast(R.string.backup_done)
            // Told also once this screen is closed: the file picked holds no backup.
            val at = context ?: Locales.localized(app)
            Toast.makeText(at, FileProblemText.failed(at, at.getString(R.string.backup_failed), failure), Toast.LENGTH_LONG).show()
        }
    }

    /** Runs [write], [about] these, once those asked for before it are made ([AskedWrites]), and says so while there are any. */
    private suspend fun <R> inTurn(app: Context, about: Set<Any>, write: () -> R): R {
        if (AskedWrites.pending(about)) Toast.makeText(app, R.string.op_waiting, Toast.LENGTH_LONG).show()
        return AskedWrites.make(about, write = write)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        exportPasswords = savedInstanceState?.getBoolean(STATE_PASSWORDS, true) ?: true
        exportLocked = savedInstanceState?.getBoolean(STATE_LOCKED) ?: false
        query = savedInstanceState?.getString(STATE_QUERY)
        typing = savedInstanceState?.getBoolean(STATE_TYPING, true) ?: true
        lifecycleScope.launch {
            lockedBackup.content.filterNotNull().collect { withStarted { askUnlock(it) } }
        }
    }

    /**
     * Continuous reads top to bottom, so the default page flow and direction change together, as
     * in the reader ([Prefs.pageMode]): picking one shows what became of the other.
     */
    private fun setUpFlow(prefs: Prefs) {
        val flow = findPreference<ListPreference>("pref_page_mode") ?: return
        val direction = findPreference<ListPreference>("pref_reading_dir") ?: return
        flow.setOnPreferenceChangeListener { _, value ->
            prefs.pageMode = value as String
            direction.value = prefs.readingDir
            true
        }
        direction.setOnPreferenceChangeListener { _, value ->
            prefs.readingDir = value as String
            flow.value = prefs.pageMode
            true
        }
    }

    /**
     * The Theme row shows the preset and appearance as left on the Theme screen; the Font row the
     * font in effect; the default page flow and direction what the reader made them since.
     */
    override fun onResume() {
        super.onResume()
        findPreference<ThemePreference>(Prefs.KEY_THEME)?.refresh()
        findPreference<ListPreference>(Prefs.KEY_UI_FONT)?.value = UiFont.of(requireContext()).key
        val prefs = Prefs(requireContext())
        findPreference<ListPreference>("pref_page_mode")?.value = prefs.pageMode
        findPreference<ListPreference>("pref_reading_dir")?.value = prefs.readingDir
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_PASSWORDS, exportPasswords)
        outState.putBoolean(STATE_LOCKED, exportLocked)
        outState.putString(STATE_QUERY, query)
        outState.putBoolean(STATE_TYPING, searchItem?.actionView?.hasFocus() ?: typing)
        // With Keep it simple off they would show anyway: one turning it on meanwhile, as a reset does, hides them.
        if (simple) outState.putStringArray(STATE_REVEALED, revealed.map { it.key }.toTypedArray())
        exporting?.takeIf { it.dialog.isShowing }?.let {
            outState.putBundle(STATE_EXPORT, it.dialog.onSaveInstanceState())
            outState.putBoolean(STATE_EXPORT_SAVED, it.saved)
            outState.putString(STATE_EXPORT_PICKED, it.picked?.toString())
        }
        outState.putBundle(STATE_SITE_FORM, siteDialogs.save())
    }

    /** The settings list, with search results over it ([showResults]). */
    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val list = super.onCreateView(inflater, container, savedInstanceState)
        return FrameLayout(inflater.context).apply {
            addView(list)
            addView(inflater.inflate(R.layout.settings_results, this, false))
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        // It gives lists not stored under their own key the values they had before the screen was made again; what they read since stays.
        val read = lists(preferenceScreen).filterNot { it.isPersistent }.associateWith { it.value }
        super.onViewCreated(view, savedInstanceState)
        for ((pref, value) in read) pref.value = value
        listView.addItemDecoration(flash)
        resultsView = view.findViewById(R.id.settings_results)
        resultsEmpty = view.findViewById(R.id.settings_results_empty)
        view.findViewById<RecyclerView>(R.id.settings_results_list).apply {
            layoutManager = LinearLayoutManager(context)
            adapter = results
        }
        // Kept while the screen is left: making the toolbar again would close and reopen the search.
        requireActivity().addMenuProvider(menu, viewLifecycleOwner, Lifecycle.State.CREATED)
        // The dialogs with something typed in them, as they were.
        savedInstanceState?.getBundle(STATE_EXPORT)?.let {
            showExport(savedInstanceState.getBoolean(STATE_EXPORT_SAVED), savedInstanceState.getString(STATE_EXPORT_PICKED)?.let(Uri::parse), it)
        }
        savedInstanceState?.getBundle(STATE_SITE_FORM)?.let(::showSearchSites)
    }

    /** The list settings in [group], those of its sections included. */
    private fun lists(group: PreferenceGroup): List<ListPreference> = (0 until group.preferenceCount).map(group::getPreference).flatMap {
        when (it) {
            is ListPreference -> listOf(it)
            is PreferenceGroup -> lists(it)
            else -> emptyList()
        }
    }

    override fun onDestroyView() {
        flash.stop()
        // The screen made in its place asks again ([lockedBackup], [STATE_EXPORT], [STATE_SITE_FORM]).
        unlockDialog?.let { keepTyped(it, unlockPassword) }
        unlockDialog = null
        exporting?.let { keepTyped(it.dialog, backupPassword) }
        exporting = null
        siteDialogs.close()
        searchItem = null
        foldItem = null
        resultsView = null
        resultsEmpty = null
        super.onDestroyView()
    }

    /** Closes [dialog], what is typed in it kept in [password] if it is still open. */
    private fun keepTyped(dialog: AlertDialog, password: BackupPassword) {
        if (!dialog.isShowing) return
        password.hold(BackupDialogs.typedIn(dialog))
        dialog.dismiss()
    }

    /** Search, and the button that collapses every section while any is expanded, else expands every one. */
    private val menu = object : MenuProvider {
        override fun onCreateMenu(menu: Menu, inflater: MenuInflater) {
            inflater.inflate(R.menu.menu_settings, menu)
            val item = menu.findItem(R.id.settings_search)
            searchItem = item
            foldItem = menu.findItem(R.id.settings_fold_all)
            val search = item.actionView as SettingsSearchView
            search.queryHint = getString(R.string.settings_search_hint)
            search.maxWidth = Int.MAX_VALUE
            val open = query
            item.setOnActionExpandListener(object : MenuItem.OnActionExpandListener {
                override fun onMenuItemActionExpand(item: MenuItem): Boolean {
                    if (query == null) query = ""
                    refreshFoldItem()
                    return true
                }

                override fun onMenuItemActionCollapse(item: MenuItem): Boolean {
                    query = null
                    showResults()
                    refreshFoldItem()
                    return true
                }
            })
            search.setOnQueryTextListener(object : SearchView.OnQueryTextListener {
                override fun onQueryTextSubmit(text: String?): Boolean {
                    typing = false
                    search.clearFocus()
                    return true
                }

                override fun onQueryTextChange(text: String?): Boolean {
                    if (query == null || search.collapsing) return true
                    typing = true
                    query = text.orEmpty()
                    showResults()
                    return true
                }
            })
            // The search open before the screen was made again.
            if (open != null) {
                val wasTyping = typing
                item.expandActionView()
                search.setQuery(open, false)
                // Opening it took the focus and brought up the keyboard.
                typing = wasTyping
                if (!typing) search.clearFocus()
            }
        }

        override fun onPrepareMenu(menu: Menu) = refreshFoldItem()

        override fun onMenuItemSelected(item: MenuItem): Boolean {
            if (item.itemId != R.id.settings_fold_all) return false
            foldAll(SettingsFolds.anyExpanded(preferenceScreen))
            return true
        }
    }

    /**
     * Sets the fold button, in place, to Collapse all while any section is expanded, else Expand all,
     * and hides it while searching. Making the menu again instead would close and reopen the search.
     */
    private fun refreshFoldItem() {
        val item = foldItem ?: return
        val expanded = SettingsFolds.anyExpanded(preferenceScreen)
        item.isVisible = query == null
        item.setTitle(if (expanded) R.string.settings_collapse_all else R.string.settings_expand_all)
        item.setIcon(if (expanded) R.drawable.ic_unfold_less else R.drawable.ic_unfold_more)
    }

    /** Lists the settings matching the search ([SettingsSearch]) over the settings, or nothing while it has no text. */
    private fun showResults() {
        val text = query.orEmpty()
        val found = if (text.isBlank()) emptyList() else SettingsSearch.find(SettingsSearch.index(preferenceScreen), text)
        results.entries = found
        resultsView?.visibility = if (text.isBlank()) View.GONE else View.VISIBLE
        resultsEmpty?.visibility = if (text.isNotBlank() && found.isEmpty()) View.VISIBLE else View.GONE
        // The settings under the results are out of reach of screen readers too.
        listView?.importantForAccessibility =
            if (text.isBlank()) View.IMPORTANT_FOR_ACCESSIBILITY_AUTO else View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
    }

    /** The search results listed now. */
    internal fun shownResults(): List<SettingEntry> = if (resultsView?.visibility == View.VISIBLE) results.entries else emptyList()

    /** Collapses every section when [collapse], else expands every one, and keeps that. */
    internal fun foldAll(collapse: Boolean) {
        val prefs = Prefs(requireContext())
        prefs.collapsedSettings = SettingsFolds.setAll(preferenceScreen, collapse)
        AdvancedSettings.apply(preferenceScreen, prefs.keepSimple, revealed)
        refreshFoldItem()
    }

    /**
     * Shows the setting [key]: expands its section, shows it even while Keep it simple hides it or its section
     * ([revealed]; nothing is turned on), scrolls to it and tints it briefly.
     */
    internal fun reveal(key: String) {
        val pref = findPreference<Preference>(key) ?: return
        val prefs = Prefs(requireContext())
        val section = pref.parent as? CollapsibleCategory
        if (section != null && section.collapsed) {
            section.collapsed = false
            prefs.collapsedSettings = prefs.collapsedSettings - section.key
        }
        revealed += pref
        AdvancedSettings.apply(preferenceScreen, prefs.keepSimple, revealed)
        refreshFoldItem()
        val list = listView
        // The list takes the shown settings on its next pass.
        list.post {
            if (!isAdded) return@post
            val position = (list.adapter as? PreferenceGroup.PreferencePositionCallback)?.getPreferenceAdapterPosition(key) ?: RecyclerView.NO_POSITION
            val layout = list.layoutManager as? LinearLayoutManager
            if (position != RecyclerView.NO_POSITION && layout != null) layout.scrollToPositionWithOffset(position, list.height / 4)
            else scrollToPreference(key)
        }
        flash.flash(list, key)
    }

    /** The key of the setting tinted now ([reveal]), if any. */
    internal val flashing: String? get() = flash.key

    /**
     * Asks how to export a backup ([BackupDialogs.askExport]), then for the file to write it to, unless
     * that is [picked] already.
     */
    private fun askBackup(picked: Uri? = null): Unit = ask {
        val context = requireContext()
        val saved = withContext(AppDispatchers.io) {
            runCatching { ShareStore(context).all().any { it.hasSecret } }.getOrDefault(false)
        }
        showExport(saved, picked)
    }

    /** Asks how to export a backup, as [askBackup] says, with share passwords [saved] or not; as filled in before the screen was made again if [left] says how. */
    private fun showExport(saved: Boolean, picked: Uri?, left: Bundle? = null) {
        val context = requireContext()
        val typed = if (left != null) backupPassword.take() else null
        val dialog = BackupDialogs.askExport(context, saved, sealable = ShareBackup.deviceId(context) != null, typed) { withPasswords, password ->
            if (picked != null) return@askExport export(picked, withPasswords, password)
            exportPasswords = withPasswords
            exportLocked = password != null
            backupPassword.hold(password)
            exportLauncher.launch(BACKUP_NAME)
        }
        left?.let(dialog::onRestoreInstanceState)
        exporting = Exporting(dialog, saved, picked)
    }

    private val importLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null) return@registerForActivityResult
            val app = requireContext().applicationContext
            lifecycleScope.launch {
                val screen = coroutineContext.job
                // Finishes even when the screen closes meanwhile, unless there is a password to ask for and no screen to do so.
                withContext(NonCancellable) {
                    val content = withContext(AppDispatchers.io) { runCatching { readCapped(app, uri)?.let(Backup::read) }.getOrNull() }
                    when {
                        content == null -> tell(app, R.string.restore_failed)
                        !content.needsPassword -> restore(app, content, null, screen)
                        else -> lockedBackup.content.value = content
                    }
                }
            }
        }

    /** Asks for the password of [content], then restores it. */
    private fun askUnlock(content: Backup.Content) {
        val context = requireContext()
        val app = context.applicationContext
        val asked = { lockedBackup.content.value = null }
        unlockDialog = BackupDialogs.askUnlock(context, lifecycleScope, content, unlockPassword.take(), cancel = asked) { unlocked ->
            asked()
            lifecycleScope.launch {
                val screen = coroutineContext.job
                withContext(NonCancellable) { restore(app, content, unlocked, screen) }
            }
        }
    }

    /** Restores [content], its share passwords opened by [unlocked] if any, and puts it in force; says so while [screen] is there, and a failure in any case. */
    private suspend fun restore(app: Context, content: Backup.Content, unlocked: AesGcmBox?, screen: Job) {
        // Opening share passwords takes a moment, and closing their connections may wait on the network.
        var whole = true
        val done = inTurn(app, AskedWrites.EVERYTHING) {
            runCatching {
                whole = Backup.restore(app, content, unlocked = unlocked)
                applyNetwork(app, Prefs(app))
            }.isSuccess
        }
        val remade = done && applyLook(app, remakeShown = !screen.isActive)
        if (!done) return tell(app, R.string.restore_failed)
        if (!whole) tellAnew(context ?: app, R.string.restore_partly, Toast.LENGTH_LONG)
        if (!screen.isActive) return
        if (whole) tellAnew(requireContext(), R.string.restore_done)
        if (!remade) activity?.recreate()
    }

    /** Puts the stored theme and language in force; true when the language makes the screens again ([Locales.apply]), else the caller does with this one. */
    private fun applyLook(app: Context, remakeShown: Boolean): Boolean {
        val prefs = Prefs(app)
        val language = prefs.localeTag
        val remade = Locales.changes(app, language)
        LiveTheme.reload(app, remakeShown, allRemade = remade)
        AppCompatDelegate.setDefaultNightMode(prefs.nightMode)
        if (!remade) {
            Locales.apply(app, language)
            return false
        }
        // Only after the screens dark mode has just asked to recreate.
        Handler(Looper.getMainLooper()).post { Locales.apply(app, language) }
        return true
    }

    /** Puts the network cache's limit and the network timeout stored in [prefs] in force. */
    private fun applyNetwork(context: android.content.Context, prefs: Prefs) {
        Remotes.answerMs = prefs.networkTimeoutMs
        limitCache(context, prefs.networkCacheBytes)
    }

    /** Limits the network cache to [bytes], trimming it in the background ([trimming]). */
    private fun limitCache(context: android.content.Context, bytes: Long) {
        RemoteCache.limitBytes = bytes
        val dir = RemoteCache.dirIn(context.cacheDir)
        synchronized(TRIMS) {
            val before = trimming
            trimming = CoroutineScope(AppDispatchers.io).launch {
                before?.join()
                RemoteCache.trim(dir, bytes)
            }
        }
    }

    /** Reads at most [Backup.MAX_BYTES] from [uri]; a larger file is not a backup. Blocking. */
    private fun readCapped(context: android.content.Context, uri: android.net.Uri): String? {
        context.contentResolver.openInputStream(uri)?.use { input ->
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            var total = 0L
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                total += n
                if (total > Backup.MAX_BYTES) return null
                out.write(buf, 0, n)
            }
            return out.toString(Charsets.UTF_8.name())
        }
        return null
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        setPreferencesFromResource(R.xml.settings, rootKey)
        // No settings has an icon: titles start at the list's small start padding, on a phone as on a tablet.
        // Titles wrap: a long one, or a translation, shows in full on a narrow screen.
        fitRows(preferenceScreen)
        for (list in lists(preferenceScreen)) list.setNegativeButtonText(R.string.cancel)
        val prefs = Prefs(requireContext())
        val library = Library(requireContext())
        nameChoices()
        savedInstanceState?.getStringArray(STATE_REVEALED)?.mapNotNullTo(revealed) { findPreference(it) }
        setUpSections(prefs)
        setUpBattery()
        setUpNetwork(prefs)
        setUpAi(prefs)

        // Stored once this returns: the screen comes back with it ([PureBlack]), the others as they show again.
        findPreference<Preference>(Prefs.KEY_PURE_BLACK)?.setOnPreferenceChangeListener { _, _ ->
            view?.post { activity?.takeIf { PureBlack.stale(it, prefs) }?.recreate() }
            true
        }

        findPreference<Preference>(Prefs.KEY_UI_FONT)?.setOnPreferenceChangeListener { _, value ->
            prefs.uiFont = UiFont.ofKey(value as String)
            view?.post { (activity as? ThemedActivity)?.takeFont() }
            true
        }

        findPreference<ListPreference>(LanguageDialog.KEY)?.let { setUpLanguage(it, prefs) }

        // An unknown stored choice shows as the one it reads as.
        findPreference<ListPreference>("pref_crop_anchor")?.apply {
            if (findIndexOfValue(value) < 0) value = CropAnchor.of(value).key
        }
        findPreference<ListPreference>("pref_cover_shape")?.apply {
            entries = CoverShape.entries.map(::shapeName).toTypedArray()
            entryValues = CoverShape.entries.map { it.key }.toTypedArray()
            if (findIndexOfValue(value) < 0) value = CoverShape.of(value).key
        }

        setUpFlow(prefs)

        findPreference<ListPreference>("pref_startup_location")?.let { setUpStartupLocation(it, prefs) }
        findPreference<ListPreference>(Prefs.KEY_OUTPUT_LOCATION)?.let { setUpOutputLocation(it, prefs) }
        findPreference<SeekBarPreference>(Prefs.KEY_TALL_THRESHOLD)?.let { setUpTallThreshold(it) }
        findPreference<ListPreference>("pref_wide_pages")?.let { describeChoice(it, R.array.wide_pages_descs) }
        findPreference<ListPreference>("pref_surround")?.let { describeChoice(it, R.array.surround_descs) }
        setUpTapZones(prefs)

        findPreference<Preference>(Prefs.KEY_NETWORK_CACHE)?.setOnPreferenceChangeListener { _, value ->
            val bytes = ((value as String).toLongOrNull() ?: return@setOnPreferenceChangeListener false) shl 20
            limitCache(requireContext(), bytes)
            findPreference<Preference>("pref_clear_cache")?.let(::showCacheUsed)
            true
        }

        findPreference<Preference>(Prefs.KEY_NETWORK_TIMEOUT)?.setOnPreferenceChangeListener { _, value ->
            Remotes.answerMs = Prefs.timeoutMsOf(value as String)
            true
        }

        findPreference<ListPreference>("pref_auto_scroll_speed")?.apply {
            entries = AutoScroll.SPEEDS.map { AutoScrollText.of(resources, it) }.toTypedArray()
            entryValues = AutoScroll.SPEEDS.map { AutoScroll.format(it) }.toTypedArray()
            value = AutoScroll.format(prefs.autoSpeed)
        }

        for (tab in Prefs.TABS) {
            val pref = findPreference<Preference>("view_$tab") ?: continue
            pref.summary = TabViewDialogs.summary(requireContext(), prefs, tab)
            pref.setOnPreferenceClickListener {
                TabViewDialogs.showTabView(requireContext(), prefs, tab) {
                    if (isAdded) pref.summary = TabViewDialogs.summary(requireContext(), prefs, tab)
                }
                true
            }
        }

        findPreference<Preference>("toolbar_buttons")?.let { pref ->
            pref.summary = ToolbarButtonsDialog.summary(requireContext(), prefs)
            pref.setOnPreferenceClickListener {
                ToolbarButtonsDialog.show(requireContext(), prefs) {
                    if (isAdded) pref.summary = ToolbarButtonsDialog.summary(requireContext(), prefs)
                }
                true
            }
        }

        findPreference<Preference>("drop_default")?.let { pref ->
            pref.summary = DropDialog.summary(requireContext(), prefs)
            pref.setOnPreferenceClickListener {
                DropDialog.showDefault(requireContext(), prefs) {
                    if (isAdded) pref.summary = DropDialog.summary(requireContext(), prefs)
                }
                true
            }
        }

        findPreference<Preference>("search_sites")?.let { pref ->
            pref.summary = SearchSitesDialog.summary(requireContext(), prefs)
            pref.setOnPreferenceClickListener {
                showSearchSites()
                true
            }
        }

        findPreference<ListPreference>(Prefs.KEY_FAB_TAP)?.apply {
            val (names, values) = RingOptionsDialog.tapChoices(requireContext())
            entries = names
            entryValues = values
            value = prefs.fabTap.key
        }

        findPreference<Preference>("view_ring")?.let { pref ->
            pref.summary = RingOptionsDialog.summary(requireContext(), prefs)
            pref.setOnPreferenceClickListener {
                RingOptionsDialog.show(requireContext(), prefs) {
                    if (isAdded) pref.summary = RingOptionsDialog.summary(requireContext(), prefs)
                }
                true
            }
        }

        findPreference<Preference>("more_actions")?.let { pref ->
            pref.summary = MoreActionsDialog.summary(requireContext(), prefs)
            pref.setOnPreferenceClickListener {
                MoreActionsDialog.show(requireContext(), prefs) {
                    if (isAdded) pref.summary = MoreActionsDialog.summary(requireContext(), prefs)
                }
                true
            }
        }

        findPreference<Preference>("page_actions")?.let { pref ->
            pref.summary = PageActionsDialog.summary(requireContext(), prefs)
            pref.setOnPreferenceClickListener {
                PageActionsDialog.show(requireContext(), prefs) {
                    if (isAdded) pref.summary = PageActionsDialog.summary(requireContext(), prefs)
                }
                true
            }
        }

        for ((key, choices) in listOf(Prefs.KEY_FAB_ONE to FabAction.FOR_ONE, Prefs.KEY_FAB_MANY to FabAction.FOR_MANY)) {
            findPreference<ListPreference>(key)?.apply {
                entries = choices.map { MoreActionsDialog.fabLabel(requireContext(), it) }.toTypedArray()
                entryValues = choices.map { it.key }.toTypedArray()
                value = (if (key == Prefs.KEY_FAB_ONE) prefs.fabOne else prefs.fabMany).key
            }
        }

        findPreference<Preference>("pref_backup")?.setOnPreferenceClickListener {
            askBackup()
            true
        }

        findPreference<Preference>("pref_restore")?.setOnPreferenceClickListener {
            AlertDialog.Builder(requireContext())
                .setMessage(R.string.restore_confirm)
                .setPositiveButton(R.string.restore_choose) { _, _ ->
                    importLauncher.launch(arrayOf("application/json", "text/plain", "application/octet-stream"))
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
            true
        }

        findPreference<Preference>("pref_about")?.apply {
            val ctx = requireContext()
            val version = runCatching {
                ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName
            }.getOrNull().orEmpty()
            summary = getString(R.string.about_version_format, version)
            setOnPreferenceClickListener {
                startActivity(android.content.Intent(requireContext(), AboutActivity::class.java))
                true
            }
        }

        findPreference<Preference>("pref_stats")?.setOnPreferenceClickListener {
            showStats(requireContext(), library)
            true
        }

        findPreference<Preference>("pref_clear_favorites")?.setOnPreferenceClickListener {
            confirm(requireContext(), R.string.confirm_clear_favorites_title, R.string.confirm_clear_favorites_msg, R.string.clear) {
                val app = requireContext().applicationContext
                lifecycleScope.launch {
                    inTurn(app, AskedWrites.Kind.FAVORITES.everywhere) { library.clearFavorites() }
                    toast(R.string.pref_cleared)
                }
            }
            true
        }

        findPreference<Preference>("pref_clear_history")?.setOnPreferenceClickListener {
            confirm(requireContext(), R.string.confirm_clear_history_title, R.string.confirm_clear_history_msg, R.string.clear) {
                library.clearHistory()
                toast(R.string.pref_cleared)
            }
            true
        }

        findPreference<Preference>("pref_clear_bookmarks")?.setOnPreferenceClickListener {
            confirm(requireContext(), R.string.confirm_clear_bookmarks_title, R.string.confirm_clear_bookmarks_msg, R.string.clear) {
                library.clearBookmarks()
                toast(R.string.pref_cleared)
            }
            true
        }

        findPreference<Preference>("pref_clear_cache")?.let { pref ->
            showCacheUsed(pref)
            pref.setOnPreferenceClickListener {
                askClearCache(pref)
                true
            }
        }

        findPreference<Preference>("pref_clear_library")?.setOnPreferenceClickListener {
            askClearLibrary(library)
            true
        }

        findPreference<Preference>("pref_recalibrate")?.apply {
            // The number and its unit stay on one line.
            summary = getString(R.string.pref_recalibrate_desc, CalibrationScreenActivity.control.estimateSeconds()).replace(BEFORE_UNIT, NO_BREAK).replace(AT_UNIT, WORD_JOINER)
            setOnPreferenceClickListener {
                startActivity(CalibrationScreenActivity.intent(requireContext()))
                true
            }
        }

        findPreference<Preference>("pref_forget_missing")?.setOnPreferenceClickListener {
            startActivity(android.content.Intent(requireContext(), MissingBooksActivity::class.java))
            true
        }

        findPreference<Preference>("pref_reset")?.setOnPreferenceClickListener {
            confirm(requireContext(), R.string.confirm_reset_title, R.string.confirm_reset_msg, R.string.reset) {
                prefs.reset()
                applyNetwork(requireContext(), prefs)
                val remade = applyLook(requireContext().applicationContext, remakeShown = false)
                tellAnew(requireContext(), R.string.pref_reset_done)
                if (!remade) activity?.recreate()
            }
            true
        }
    }

    override fun onCreateRecyclerView(inflater: LayoutInflater, parent: ViewGroup, savedInstanceState: Bundle?): RecyclerView =
        super.onCreateRecyclerView(inflater, parent, savedInstanceState).apply {
            addOnChildAttachStateChangeListener(object : RecyclerView.OnChildAttachStateChangeListener {
                override fun onChildViewAttachedToWindow(view: View) = showWhole(view)
                override fun onChildViewDetachedFromWindow(view: View) = Unit
            })
        }

    /**
     * Lets a [row]'s summary run past the 10 lines a preference shows: a list of choices may, in a long language.
     * It takes the row's whole width: one just as wide as its longest line may wrap that line.
     */
    internal fun showWhole(row: View) {
        val summary = row.findViewById<TextView>(android.R.id.summary) ?: return
        summary.maxLines = Int.MAX_VALUE
        if (summary.layoutParams.width != ViewGroup.LayoutParams.MATCH_PARENT) summary.updateLayoutParams { width = ViewGroup.LayoutParams.MATCH_PARENT }
    }

    /** Keeps no room for an icon beside [pref] and every setting under it, and lets their titles wrap. */
    private fun fitRows(pref: Preference) {
        pref.isIconSpaceReserved = false
        pref.isSingleLineTitle = false
        if (pref is PreferenceGroup) for (i in 0 until pref.preferenceCount) fitRows(pref.getPreference(i))
    }

    /**
     * Folds the sections left folded, gives advanced settings their look ([AdvancedSettings]),
     * and shows what Keep it simple and the folds leave, again as either changes.
     */
    private fun setUpSections(prefs: Prefs) {
        val screen = preferenceScreen
        val tertiary = MaterialColors.getColor(requireContext(), com.google.android.material.R.attr.colorTertiary, 0)
        val collapsed = prefs.collapsedSettings
        for (i in 0 until screen.preferenceCount) {
            val section = screen.getPreference(i) as? PreferenceGroup ?: continue
            if (section is CollapsibleCategory) {
                section.collapsed = section.key in collapsed
                section.onToggle = { s ->
                    prefs.collapsedSettings = if (s.collapsed) prefs.collapsedSettings + s.key else prefs.collapsedSettings - s.key
                    AdvancedSettings.apply(screen, prefs.keepSimple, revealed)
                    refreshFoldItem()
                }
            }
            for (j in 0 until section.preferenceCount) {
                val pref = section.getPreference(j)
                if (AdvancedSettings.isAdvanced(pref)) {
                    val styled = AdvancedSettings.styled(pref.title ?: "", tertiary)
                    // setTitle skips a title equal as text: clear it first so the color sticks.
                    pref.title = null
                    pref.title = styled
                }
            }
        }
        simple = prefs.keepSimple
        AdvancedSettings.apply(screen, simple, revealed)
        findPreference<Preference>("pref_keep_simple")?.setOnPreferenceChangeListener { _, value ->
            revealed.clear()
            simple = value as Boolean
            AdvancedSettings.apply(screen, simple)
            refreshFoldItem()
            fillAi(value)
            refreshAi()
            true
        }
    }

    /** Shows the Search sites setting, a site's form open in it as [left] if any ([SearchSitesDialog.Open.save]). */
    private fun showSearchSites(left: Bundle? = null) {
        val prefs = Prefs(requireContext())
        SearchSitesDialog.show(requireContext(), prefs, siteDialogs, left) {
            if (!isAdded) return@show
            findPreference<Preference>("search_sites")?.summary = SearchSitesDialog.summary(requireContext(), prefs)
            // Drop names the site it searches.
            findPreference<Preference>("drop_default")?.summary = DropDialog.summary(requireContext(), prefs)
        }
    }

    /** The question last asked for, until its dialog shows. */
    private var asking: Job? = null

    /** Runs [question], which reads something before its dialog shows; a tap meanwhile asks nothing more. */
    private fun ask(question: suspend () -> Unit) {
        if (asking?.isActive != true) asking = lifecycleScope.launch { question() }
    }

    /** The space the cache takes once trimmed to its limit ([trimming]), measured off the main thread. */
    private suspend fun cacheUsed(): String {
        val app = requireContext().applicationContext
        trimming?.join()
        val bytes = withContext(AppDispatchers.io) { BookCaches.bytes(app) }
        return Formatter.formatShortFileSize(context ?: app, bytes)
    }

    private var measuring: Job? = null

    /** Shows on [pref] the space the cache takes, in place of a measure still under way. */
    private fun showCacheUsed(pref: Preference) {
        measuring?.cancel()
        measuring = lifecycleScope.launch {
            val used = cacheUsed()
            if (isAdded) pref.summary = getString(R.string.pref_cache_used, used)
        }
    }

    /** Clears what the app can make again ([BookCaches]), once confirmed with the space it frees. */
    private fun askClearCache(pref: Preference): Unit = ask {
        val used = cacheUsed()
        context?.let { context ->
            confirm(context, R.string.confirm_clear_cache_title, getString(R.string.confirm_clear_cache_msg, used), R.string.clear) {
                val app = context.applicationContext
                lifecycleScope.launch {
                    withContext(NonCancellable + AppDispatchers.io) { BookCaches.clear(app) }
                    toast(R.string.pref_cleared_cache)
                    if (isAdded) showCacheUsed(pref)
                }
            }
        }
    }

    /**
     * Clears what cannot be made again ([LibraryData.clear]) once "Delete them for good" is
     * ticked; "Export first" exports a backup instead.
     */
    private fun askClearLibrary(library: Library) {
        val context = requireContext()
        val extra = layoutInflater.inflate(R.layout.dialog_check, null)
        extra.findViewById<TextView>(R.id.dialog_message).setText(R.string.confirm_clear_library_msg)
        val sure = extra.findViewById<CheckBox>(R.id.dialog_check).apply { setText(R.string.confirm_clear_library_check) }
        val dialog = AlertDialog.Builder(context)
            .setTitle(R.string.confirm_clear_library_title)
            .setView(extra)
            .setPositiveButton(R.string.clear) { _, _ ->
                val app = context.applicationContext
                lifecycleScope.launch {
                    inTurn(app, AskedWrites.EVERYTHING) { LibraryData.clear(app, library) }
                    toast(R.string.pref_cleared_library)
                }
            }
            .setNeutralButton(R.string.confirm_clear_library_export) { _, _ -> askBackup() }
            .setNegativeButton(R.string.cancel, null)
            .showKeepingFullscreen()
        val clear = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        clear.isEnabled = false
        sure.setOnCheckedChangeListener { _, checked -> clear.isEnabled = checked }
    }

    /** Says whether battery saver is on, as it changes. */
    private fun setUpBattery() {
        val state = findPreference<Preference>("battery_saver_state") ?: return
        val settings = SettingsRepository.get(requireContext())
        fun show() {
            state.setSummary(if (Thrift.saving(requireContext())) R.string.battery_saver_on else R.string.battery_saver_off)
        }
        show()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) { settings.saver.collect { show() } }
        }
    }

    /**
     * Settings › Network's metered choices, each saying what it does: the background-use preset,
     * the skip choices, what actions the user starts do, and the large-book size Ask asks above
     * (only Ask uses it). Changing the skip choices or the actions by hand lifts None; the preset
     * then shows Limited, Full or Custom, by the skip choices. Also the slow-share skip choices.
     */
    private fun setUpNetwork(prefs: Prefs) {
        val use = findPreference<ListPreference>(Prefs.KEY_METERED_USE)
        val start = findPreference<ListPreference>(Prefs.KEY_METERED_START)
        val size = findPreference<ListPreference>(Prefs.KEY_METERED_WARN_MB)
        val skip = findPreference<Preference>(Prefs.KEY_METERED_SKIP)
        fun show(largeMb: Int = prefs.meteredWarnMb) {
            if (!isAdded) return
            val rules = prefs.netRules
            val preset = MeteredUse.of(rules)
            use?.value = preset?.key
            use?.summary = getString(
                when (preset) {
                    MeteredUse.NONE -> R.string.metered_use_none
                    MeteredUse.LIMITED -> R.string.metered_use_limited
                    MeteredUse.FULL -> R.string.metered_use_full
                    null -> R.string.metered_use_custom
                }
            )
            skip?.summary = NetSkipDialog.summary(requireContext(), NetSkipDialog.Kind.METERED, rules.metered)
            start?.value = rules.started.key
            start?.summary = getString(
                when {
                    rules.meteredNone -> R.string.metered_start_none
                    rules.started == MeteredStart.BLOCK -> R.string.metered_start_block
                    rules.started == MeteredStart.ASK -> R.string.metered_start_ask
                    else -> R.string.metered_start_allow
                },
                Locales.megabytes(resources, largeMb)
            )
            size?.isEnabled = !rules.meteredNone && rules.started == MeteredStart.ASK
        }
        use?.setOnPreferenceChangeListener { _, value ->
            MeteredUse.of(value as? String)?.let { prefs.meteredUse = it }
            show()
            false
        }
        start?.setOnPreferenceChangeListener { _, value ->
            MeteredStart.of(value as? String)?.let {
                prefs.meteredStart = it
                prefs.liftMeteredNone()
            }
            show()
            false
        }
        size?.setOnPreferenceChangeListener { _, value ->
            (value as? String)?.toIntOrNull()?.let { show(it) }
            true
        }
        size?.summaryProvider = Preference.SummaryProvider<ListPreference> {
            getString(R.string.pref_metered_warn_mb_desc, it.entry ?: Locales.megabytes(resources, prefs.meteredWarnMb))
        }
        skip?.setOnPreferenceClickListener {
            NetSkipDialog.show(requireContext(), NetSkipDialog.Kind.METERED, prefs.meteredSkip) { skips ->
                if (skips != prefs.meteredSkip) prefs.liftMeteredNone()
                prefs.meteredSkip = skips
                show()
            }
            true
        }
        show()
        findPreference<Preference>(Prefs.KEY_SLOW_SKIP)?.let { pref ->
            pref.summary = NetSkipDialog.summary(requireContext(), NetSkipDialog.Kind.SLOW, prefs.slowSkip)
            pref.setOnPreferenceClickListener {
                NetSkipDialog.show(requireContext(), NetSkipDialog.Kind.SLOW, prefs.slowSkip) { skips ->
                    prefs.slowSkip = skips
                    if (isAdded) pref.summary = NetSkipDialog.summary(requireContext(), NetSkipDialog.Kind.SLOW, skips)
                }
                true
            }
        }
    }

    /** AI steps' pickers spaced for their multi-line choices ([AiChoiceDialog]), other lists' choices ([ChoiceDialog]); the rest as usual. */
    @Suppress("DEPRECATION") // setTargetFragment: how a preference dialog finds its preference.
    override fun onDisplayPreferenceDialog(preference: Preference) {
        if (preference !is ListPreference) return super.onDisplayPreferenceDialog(preference)
        val step = ChainKind.entries.firstNotNullOfOrNull { kind -> AiStep.entries.firstOrNull { Prefs.aiKey(it, kind) == preference.key } }
        val (dialog, tag) = when {
            preference.key == LanguageDialog.KEY -> LanguageDialog.of() to LanguageDialog.TAG
            step != null -> AiChoiceDialog.of(preference.key, step) to AiChoiceDialog.TAG
            else -> ChoiceDialog.of(preference.key) to ChoiceDialog.TAG
        }
        if (parentFragmentManager.findFragmentByTag(tag) != null) return
        dialog.setTargetFragment(this, 0)
        dialog.show(parentFragmentManager, tag)
    }

    /** A default chain's picker of one step, in Settings. */
    private data class AiPicker(val kind: ChainKind, val step: AiStep, val pref: ListPreference)

    /** The key of [kind]'s load estimate under its pickers ([AiLoadPreference]). */
    private fun loadKey(kind: ChainKind) = "ai_load_${kind.key}"

    /**
     * Fills each default chain's step choices (none, the imported models, again as they come
     * and go, then the catalog's with their sizes and what they do, slow ones only while Keep it
     * simple is off or when chosen; each group fastest first, [ModelText.choices]), starts downloading a catalog model as it
     * is chosen, as image processing is turned on, or (when a download was cut short with the app)
     * as Settings open, and shows the chains run (hidden advanced choices too), each chain's
     * load estimate ([AiLoad]), each choice's download state and the space models take, as
     * they change.
     */
    private fun setUpAi(prefs: Prefs) {
        val context = requireContext()
        val store = ModelStore.of(context)
        val times = PageTimes.of(context)
        val pickers = ChainKind.entries.flatMap { kind ->
            AiStep.entries.mapNotNull { step -> findPreference<ListPreference>(Prefs.aiKey(step, kind))?.let { AiPicker(kind, step, it) } }
        }
        fun chosen(step: AiStep, value: Any?): AiModel? =
            Models.at(step, value as? String)
        fun allChosen() = ChainKind.entries.flatMap { kind -> AiStep.entries.mapNotNull { chosen(it, prefs.aiModel(it, kind)) } }.distinct()
        val fallbacks = ChainKind.entries.mapNotNull { kind -> findPreference<ListPreference>(Prefs.fallbackKey(kind)) }
        fillAi = { keepSimple ->
            for ((_, step, pref) in pickers) {
                val (entries, values) = ModelText.choices(context, step, keepSimple, pref.value)
                pref.entries = entries.toTypedArray()
                pref.entryValues = values.toTypedArray()
                // A model no longer there (dropped from the catalog, or an imported one deleted) reads as none.
                if (pref.findIndexOfValue(pref.value) < 0) pref.value = Prefs.AI_NONE
            }
            for (pref in fallbacks) {
                val (entries, values) = ModelText.fallbacks(context, keepSimple, pref.value)
                pref.entries = entries.toTypedArray()
                pref.entryValues = values.toTypedArray()
                if (pref.findIndexOfValue(pref.value) < 0) pref.value = Prefs.AI_NONE
            }
        }
        val capMp = (PageLimits.DEFAULT_MAX_OUTPUT_PIXELS shr 20).toInt()
        for (pref in fallbacks) {
            pref.summaryProvider = Preference.SummaryProvider<ListPreference> { p -> "${p.entry}\n${getString(R.string.pref_ai_fallback_desc, capMp)}" }
            // A 2x model chosen downloads as one picked for a step does.
            pref.setOnPreferenceChangeListener { _, value ->
                if (prefs.aiEnabled) (Models.byId(value as? String) as? FileSet)?.let { DownloadAsk.start(context, prefs, store, listOf(it)) }
                refreshAi()
                true
            }
        }
        for ((kind, step, pref) in pickers) {
            // Unchosen, a step shows its default without storing it, so a later default reaches it.
            if (pref.value == null) {
                pref.isPersistent = false
                pref.value = prefs.aiModel(step, kind) ?: Prefs.AI_NONE
                pref.isPersistent = true
            }
            pref.setOnPreferenceChangeListener { _, value ->
                // Picking the shown default stores it: ListPreference skips an unchanged value.
                if (value == pref.value) prefs.setAiModel(step, value as String, kind)
                val settling = (parentFragmentManager.findFragmentByTag(AiChoiceDialog.TAG) as? AiChoiceDialog)?.settling == true
                if (prefs.aiEnabled && !settling) (chosen(step, value) as? FileSet)?.let { DownloadAsk.start(context, prefs, store, listOf(it)) }
                refreshAi()
                true
            }
        }
        fillAi(prefs.keepSimple)
        val ai = findPreference<Preference>(Prefs.KEY_AI)
        ai?.setOnPreferenceChangeListener { _, value ->
            if (value == true) DownloadAsk.start(context, prefs, store, allChosen().filterIsInstance<FileSet>())
            refreshAi()
            true
        }
        // A heavy chain's note names battery saver only while it pauses image processing.
        findPreference<Preference>("pref_saver_ai")?.setOnPreferenceChangeListener { _, _ ->
            refreshAi()
            true
        }
        findPreference<ListPreference>(Prefs.KEY_MODEL_ASK)?.summaryProvider = Preference.SummaryProvider<ListPreference> { p ->
            getString(if (p.value == Prefs.MODEL_NEVER) R.string.model_ask_never else R.string.model_ask_ask)
        }
        findPreference<ListPreference>(Prefs.KEY_AI_SUGGEST)?.summaryProvider = Preference.SummaryProvider<ListPreference> { p ->
            getString(
                when (AiSuggest.of(p.value)) {
                    AiSuggest.ASK -> R.string.pref_ai_suggest_ask
                    AiSuggest.AUTO -> R.string.pref_ai_suggest_auto
                    AiSuggest.OFF -> R.string.pref_ai_suggest_off
                }
            )
        }
        findPreference<AiSizePreference>("pref_ai_sizes")?.onStored = { refreshAi() }
        val manager = findPreference<Preference>("ai_models")
        manager?.setOnPreferenceClickListener {
            startActivity(android.content.Intent(context, ModelsActivity::class.java))
            true
        }
        var shownImported = UserModels.all
        suspend fun show(d: Downloads) {
            // Imported models came or went: the pickers list them.
            if (UserModels.all != shownImported) {
                shownImported = UserModels.all
                fillAi(prefs.keepSimple)
            }
            val installed = withContext(AppDispatchers.io) { Models.all().filter { store.installed(it) } }
            val used = withContext(AppDispatchers.io) { store.bytesUsed() }
            // Each chain's load estimate, of the models it runs whether image processing is on or not.
            val loads = withContext(AppDispatchers.io) {
                ChainKind.entries.associateWith { AiLoad.pageMs(AiPicks.of(prefs, it).models, times::estimate) }
            }
            if (!isAdded) return
            for ((kind, ms) in loads) findPreference<AiLoadPreference>(loadKey(kind))?.pageMs = ms
            val chains = ChainKind.entries.associateWith { AiChain.chosen(prefs, it) }
            // Keep it simple hides the size slider and the fallback upscalers: those set away from the defaults show here instead.
            val sizes = if (prefs.keepSimple) AiSizeText.changed(context, prefs.aiThresholds) else null
            val fallbacks = if (prefs.keepSimple) ModelText.fallbacksSet(context, prefs, chains) else null
            ai?.summary = if (prefs.aiEnabled) listOfNotNull(ModelText.chains(context, chains, loads, prefs.saverAi), fallbacks, sizes).joinToString("\n")
            else getString(R.string.pref_ai_desc)
            val downloaded = installed.count { it !is BuiltInModel }
            manager?.summary = resources.getQuantityString(R.plurals.ai_models_summary, downloaded, downloaded, ModelText.size(context, used))
            for ((_, step, pref) in pickers) {
                val m = chosen(step, pref.value)
                val text = ModelText.choice(context, m, m != null && m in installed, m?.let { d.states[it.id] })
                // A provider, not a summary: ListPreference formats a summary, and "40%" is no format.
                pref.summaryProvider = Preference.SummaryProvider<ListPreference> { text }
            }
        }
        // One refresh at a time, the last of what is now: an older one never shows over a newer.
        // Queued, so a choice shows once stored, after its listener.
        val asked = Channel<Unit>(Channel.CONFLATED)
        refreshAi = { asked.trySend(Unit) }
        lifecycleScope.launch(AppDispatchers.mainQueued) { for (ask in asked) show(ModelDownloads.state.value) }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) { ModelDownloads.state.collect { refreshAi() } }
        }
        // A failed download waits to be chosen again; one the app's end cut short goes on, unless on a metered connection; one not begun waits for an OK while asking.
        lifecycleScope.launch(AppDispatchers.io) {
            val state = ModelDownloads.state.value
            val chosen = if (prefs.aiEnabled) allChosen() else emptyList()
            for (m in chosen) if (m is FileSet && ModelDownloads.mayStartBySelf(state, m.id)) ModelDownloads.start(store, m, optional = true)
        }
    }

    /**
     * Shows the threshold and the page shape it makes tall on this screen, following the bar
     * while it is dragged.
     */
    private fun setUpTallThreshold(pref: SeekBarPreference) {
        val aspect = ScreenShape.portraitAspect(requireContext())
        val summary = Preference.SummaryProvider<SeekBarPreference> { p ->
            getString(
                R.string.pref_tall_threshold_summary,
                Locales.decimal(resources, p.value / 100.0, 2, fixed = true),
                Locales.decimal(resources, TallPages.minAspect(p.value, aspect), 2, fixed = true)
            )
        }
        pref.summaryProvider = summary
        // The bar stores a dragged value without rebinding its row. Setting the provider again
        // rebinds the row in place, after the value is stored, so the summary reads the new value.
        pref.setOnPreferenceChangeListener { _, _ ->
            pref.summaryProvider = summary
            true
        }
    }

    /**
     * The tap zone layout says what Off leaves at the edges; the width slider shows its value
     * and is enabled only while zones are on; Double-tap to zoom says where it works.
     */
    private fun setUpTapZones(prefs: Prefs) {
        val width = findPreference<SeekBarPreference>(Prefs.KEY_TAP_ZONE_WIDTH)
        val doubleTap = findPreference<Preference>("pref_double_tap")
        var zonesOff = TapZones.of(prefs.tapZones) == TapZones.DISABLED
        var anywhere = prefs.doubleTapAnywhere
        fun showTapZoneState() {
            width?.isEnabled = !zonesOff
            doubleTap?.summary = getString(
                when {
                    zonesOff -> R.string.pref_double_tap_zones_off_desc
                    anywhere -> R.string.pref_double_tap_anywhere_on_desc
                    else -> R.string.pref_double_tap_desc
                }
            )
        }
        showTapZoneState()
        findPreference<ListPreference>("pref_tap_zone_layout")?.apply {
            summaryProvider = Preference.SummaryProvider<ListPreference> { p ->
                if (TapZones.of(p.value) == TapZones.DISABLED) "${p.entry}\n${getString(R.string.tap_zones_off_desc)}" else p.entry
            }
            setOnPreferenceChangeListener { _, chosen ->
                zonesOff = TapZones.of(chosen as? String) == TapZones.DISABLED
                showTapZoneState()
                true
            }
        }
        findPreference<Preference>(Prefs.KEY_DOUBLE_TAP_ANYWHERE)?.setOnPreferenceChangeListener { _, value ->
            anywhere = value == true
            showTapZoneState()
            true
        }
    }

    /** [shape]'s ratio and its name. */
    private fun shapeName(shape: CoverShape): String = when (shape) {
        CoverShape.STANDARD -> getString(R.string.thumb_shape_standard, shape.key)
        CoverShape.MANGA -> getString(R.string.thumb_shape_manga, shape.key)
        CoverShape.DIGITAL -> getString(R.string.thumb_shape_digital, shape.key)
        CoverShape.SQUARE -> getString(R.string.thumb_shape_square, shape.key)
    }

    /** Names the choices that are sizes, times and page counts, as the language writes them. */
    private fun nameChoices() {
        fun name(key: String, text: (Int) -> String) {
            findPreference<ListPreference>(key)?.apply { entries = entryValues.map { text(it.toString().toInt()) }.toTypedArray() }
        }
        name(Prefs.KEY_NETWORK_CACHE) { Locales.megabytes(resources, it) }
        name(Prefs.KEY_METERED_WARN_MB) { Locales.megabytes(resources, it) }
        name(Prefs.KEY_NETWORK_TIMEOUT) { if (it < 120) getString(R.string.duration_seconds, Locales.count(resources, it.toLong())) else getString(R.string.duration_minutes, it / 60) }
        name("pref_preload") { if (it == 0) getString(R.string.preload_off) else resources.getQuantityString(R.plurals.pages_count, it, it) }
    }

    /** Lists the languages shipped, each by its own name; a note says what a machine translation's asterisk means. */
    private fun setUpLanguage(pref: ListPreference, prefs: Prefs) {
        pref.title = Languages.title()
        pref.dialogTitle = Languages.matching(Locales.of(resources))?.word ?: Languages.shipped.first().word
        pref.entries = (listOf<CharSequence>(getString(R.string.language_system)) + Languages.shipped.map(Languages::label)).toTypedArray()
        pref.entryValues = (listOf(Languages.SYSTEM) + Languages.shipped.map { it.tag }).toTypedArray()
        pref.value = Locales.chosen(requireContext(), prefs)
        val note = if (Languages.shipped.any { it.machine }) "\n" + getString(R.string.language_machine_note) else ""
        pref.summaryProvider = Preference.SummaryProvider<ListPreference> { p -> android.text.TextUtils.concat(p.entry ?: "", note) }
        pref.setOnPreferenceChangeListener { _, value ->
            prefs.localeTag = value as String
            Locales.apply(requireContext(), value)
            true
        }
    }

    /** Shows the choice and what it does: its line of [lines], if it has one. */
    private fun describeChoice(pref: ListPreference, @ArrayRes lines: Int) {
        val descs = resources.getStringArray(lines)
        pref.summaryProvider = Preference.SummaryProvider<ListPreference> { p ->
            val desc = descs.getOrNull(p.findIndexOfValue(p.value))
            if (desc.isNullOrEmpty()) p.entry else "${p.entry}\n$desc"
        }
    }

    /** Shows the folder or library in the summary; choosing Custom asks for one first. */
    private fun setUpStartupLocation(pref: ListPreference, prefs: Prefs) {
        val roots = StorageRoots.list(requireContext())
        fun locationOf(root: StorageRoot) = getString(R.string.library_location, root.name)
        pref.entries = pref.entries.also { it[pref.findIndexOfValue(StartupLocation.DEVICE)] = locationOf(roots.first()) }
        val summary = Preference.SummaryProvider<ListPreference> { p ->
            val device = prefs.deviceLocation
            val library = prefs.startupLibrary
            val path = prefs.startupPath
            when {
                p.value == StartupLocation.DEVICE ->
                    if (device == null) getString(R.string.startup_device_unset, p.entry)
                    else TextUtils.expandTemplate(getText(R.string.startup_device_summary), p.entry, FolderPicker.describe(requireContext(), device))
                p.value != StartupLocation.CUSTOM -> p.entry
                // A share removed since is not named.
                library != null -> roots.firstOrNull { it.path == library }
                    ?.let { TextUtils.expandTemplate(getText(R.string.startup_custom_summary), locationOf(it)) } ?: p.entry
                path != null -> TextUtils.expandTemplate(getText(R.string.startup_custom_summary), FolderPicker.describe(requireContext(), path))
                else -> p.entry
            }
        }
        pref.summaryProvider = summary
        pref.setOnPreferenceChangeListener { _, value ->
            if (value != StartupLocation.CUSTOM) return@setOnPreferenceChangeListener true
            fun picked() {
                pref.value = StartupLocation.CUSTOM
                // Same value, new folder: refresh the summary.
                pref.summaryProvider = summary
            }
            FolderPicker(requireContext(), lifecycleScope) { path ->
                prefs.setStartupFolder(path)
                picked()
            }.showLibraries { root ->
                prefs.setStartupLibrary(root.path)
                picked()
            }
            false
        }
    }

    /** Shows the folder in the summary, and where books go while it cannot take them; a folder chosen is asked for first. */
    private fun setUpOutputLocation(pref: ListPreference, prefs: Prefs) {
        fun show() {
            val device = Environment.getExternalStorageDirectory()
            val chosen = prefs.outputLocation
            pref.value = if (chosen == null) OUTPUT_DEFAULT else OUTPUT_CUSTOM
            val place = OutputLocation.place(prefs)
            val now = FolderPicker.describe(requireContext(), place.dir.parent ?: device.path)
            val folder = if (place.fellBack) {
                TextUtils.expandTemplate(getText(R.string.output_location_away), FolderPicker.describe(requireContext(), chosen!!), now)
            } else {
                now
            }
            pref.summary = TextUtils.expandTemplate(getText(R.string.output_location_summary), folder)
        }
        show()
        pref.setOnPreferenceChangeListener { _, value ->
            if (value == OUTPUT_DEFAULT) {
                prefs.outputLocation = null
                show()
            } else {
                FolderPicker(requireContext(), lifecycleScope, title = R.string.pref_output_location, deviceOnly = true) { path ->
                    if (OutputLocation.takesFiles(File(path))) {
                        prefs.outputLocation = path
                        show()
                    } else {
                        toast(R.string.rebuild_why_read_only)
                    }
                }.show()
            }
            false
        }
    }

    /** Says [res], also once this screen is closed. */
    private fun tell(app: Context, res: Int) = Toast.makeText(context ?: Locales.localized(app), res, Toast.LENGTH_LONG).show()

    /** Says [res] in the language stored now, in which the screens may still have to be made again ([applyLook]). */
    private fun tellAnew(context: Context, res: Int, length: Int = Toast.LENGTH_SHORT) =
        Toast.makeText(context, Locales.speaking(context, Prefs(context).localeTag).getText(res), length).show()

    private fun toast(res: Int) {
        val context = context ?: return
        Toast.makeText(context, res, Toast.LENGTH_SHORT).show()
    }

    private companion object {
        /** The space between a number and its unit, and the place between them where a language has none. */
        val BEFORE_UNIT = Regex("(?<=\\d) (?=\\p{L})")
        val AT_UNIT = Regex("(?<=\\d)(?=\\p{L})")
        const val NO_BREAK = "\u00A0"
        const val WORD_JOINER = "\u2060"
        const val BACKUP_NAME = "emanata-backup.json"
        const val STATE_PASSWORDS = "export_passwords"
        const val STATE_LOCKED = "export_locked"
        const val STATE_QUERY = "search_query"
        const val STATE_TYPING = "search_typing"
        const val STATE_REVEALED = "revealed"
        const val STATE_EXPORT = "export_dialog"
        const val STATE_EXPORT_SAVED = "export_dialog_saved"
        const val STATE_EXPORT_PICKED = "export_dialog_picked"
        const val STATE_SITE_FORM = "search_site_form"
        const val OUTPUT_DEFAULT = "default"
        const val OUTPUT_CUSTOM = "custom"

        /** The tint's opacity over a setting a search result opened. */
        const val FLASH_ALPHA = 0x3D

        /** Held while [trimming] is replaced. */
        val TRIMS = Any()

        /** The network cache's last trim, which waits for those before it. */
        @Volatile
        var trimming: Job? = null
    }
}
