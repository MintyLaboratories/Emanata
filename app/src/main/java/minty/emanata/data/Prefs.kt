package minty.emanata.data

import android.content.Context
import android.content.SharedPreferences
import android.os.Environment
import androidx.appcompat.app.AppCompatDelegate
import androidx.preference.PreferenceManager
import minty.emanata.ai.AiStep
import minty.emanata.ai.AiThresholds
import minty.emanata.ai.ChainKind
import minty.emanata.ai.ModelCatalog
import minty.emanata.compact.LossyJxl
import minty.emanata.net.MeteredStart
import minty.emanata.net.MeteredUse
import minty.emanata.net.NetRules
import minty.emanata.net.NetSkip
import minty.emanata.net.Remotes
import minty.emanata.reader.Adjustments
import minty.emanata.reader.AutoScroll
import minty.emanata.reader.Filters
import minty.emanata.reader.NameCharset
import minty.emanata.reader.ScaleFilter
import minty.emanata.reader.Scaling
import minty.emanata.reader.TallPages
import minty.emanata.reader.TapZones
import minty.emanata.theme.UiFont
import minty.emanata.util.Languages

/**
 * Central settings access. Everything that must survive across chapters, screens
 * and app launches lives here: the settings screen writes the `pref_*` keys and
 * the reader writes back the values the user changes while reading, so reader
 * state is global and persistent rather than per-activity.
 *
 * [ui] holds small transient browsing state (last folder, active tab).
 */
class Prefs(context: Context) {
    private val app = context.applicationContext
    private val sp: SharedPreferences = PreferenceManager.getDefaultSharedPreferences(app)
    private val ui: SharedPreferences = app.getSharedPreferences("ui", Context.MODE_PRIVATE)

    private fun str(key: String, def: String): String = sp.getString(key, def) ?: def
    private fun bool(key: String, def: Boolean): Boolean = sp.getBoolean(key, def)
    private fun integer(key: String, def: Int): Int = sp.getInt(key, def)
    private fun put(key: String, value: Any?) {
        val e = sp.edit()
        when (value) {
            is String -> e.putString(key, value)
            is Boolean -> e.putBoolean(key, value)
            is Int -> e.putInt(key, value)
            else -> e.remove(key)
        }
        e.apply()
    }

    // ---------------------------------------------------------------- general

    /** Settings marked advanced stay out of sight. */
    var keepSimple: Boolean
        get() = bool(KEY_KEEP_SIMPLE, true)
        set(v) = put(KEY_KEEP_SIMPLE, v)

    var theme: String
        get() = str(KEY_THEME, "system")
        set(v) = put(KEY_THEME, v)

    /** The theme preset's id ([minty.emanata.theme.ThemeStore]); Infinity by default. */
    var themePreset: String
        get() = str(KEY_THEME_PRESET, "infinity")
        set(v) = put(KEY_THEME_PRESET, v)

    /** The user's own theme presets as JSON ([minty.emanata.theme.ThemeJson]); kept by Reset all settings. */
    var themeCustoms: String
        get() = str(KEY_THEME_CUSTOMS, "")
        set(v) = put(KEY_THEME_CUSTOMS, v)

    /** Built-in themes' changed backgrounds as JSON ([minty.emanata.theme.ThemeStore.setBackground]). */
    var themeBackgrounds: String
        get() = str(KEY_THEME_BACKGROUNDS, "{}")
        set(v) = put(KEY_THEME_BACKGROUNDS, v)

    /** Pure black backgrounds in dark mode ([minty.emanata.ui.PureBlack]). */
    var pureBlack: Boolean
        get() = bool(KEY_PURE_BLACK, false)
        set(v) = put(KEY_PURE_BLACK, v)

    /** The font the user picked for the app's text; null, none stored, leaves it to the device ([UiFont.of]). */
    var uiFont: UiFont?
        get() = UiFont.ofKey(sp.getString(KEY_UI_FONT, null))
        set(v) = put(KEY_UI_FONT, v?.key)

    /** The app's language: [Languages.SYSTEM] or a language's tag. Read and set through [minty.emanata.util.Locales]. */
    var localeTag: String
        get() = str(KEY_LOCALE, Languages.SYSTEM)
        set(v) = put(KEY_LOCALE, v)

    /** What archive file names are read in: [NameCharset.AUTO] or the name of a charset this device has. */
    var charset: String
        get() = str(KEY_CHARSET, NameCharset.AUTO).takeIf { it == NameCharset.AUTO || NameCharset.charset(it) != null } ?: NameCharset.AUTO
        set(v) = put(KEY_CHARSET, v)

    // ---------------------------------------------------------------- reader

    var fullscreen: Boolean
        get() = bool(KEY_FULLSCREEN, true)
        set(v) = put(KEY_FULLSCREEN, v)

    var keepScreenOn: Boolean
        get() = bool(KEY_KEEP_ON, false)
        set(v) = put(KEY_KEEP_ON, v)

    /** How bright the screen is while reading. */
    var screenBrightness: ScreenBrightness
        get() = ScreenBrightness(
            auto = bool(KEY_SCREEN_BRIGHTNESS_AUTO, true),
            percent = integer(KEY_SCREEN_BRIGHTNESS, ScreenBrightness.DEFAULT).coerceIn(ScreenBrightness.MIN, ScreenBrightness.MAX)
        )
        set(v) {
            sp.edit()
                .putBoolean(KEY_SCREEN_BRIGHTNESS_AUTO, v.auto)
                .putInt(KEY_SCREEN_BRIGHTNESS, v.percent.coerceIn(ScreenBrightness.MIN, ScreenBrightness.MAX))
                .apply()
        }

    /** ltr | rtl | ttb ([ReaderLayout.DIRS]), always ttb while [pageMode] is continuous: set to another, it makes that paged. */
    var readingDir: String
        get() = if (pageMode == ReaderLayout.MODE_CONTINUOUS) ReaderLayout.DIR_TTB else ReaderLayout.dirOf(sp.getString(KEY_READING_DIR, null))
        set(v) = putFlow(ReaderLayout.of(this).withDir(ReaderLayout.dirOf(v)))

    /** The layout: paged | continuous ([ReaderLayout.MODES]); set, it takes [readingDir] along ([ReaderLayout.withMode]). */
    var pageMode: String
        get() = ReaderLayout.modeOf(sp.getString(KEY_PAGE_MODE, null))
        set(v) = putFlow(ReaderLayout.of(this).withMode(ReaderLayout.modeOf(v)))

    /** The [readingDir] from before continuous, which paged brings back; null while paged, or where it was ttb. */
    val pagedDir: String?
        get() = if (pageMode != ReaderLayout.MODE_CONTINUOUS) null else
            (sp.getString(KEY_PAGED_DIR, null) ?: sp.getString(KEY_READING_DIR, null)).takeIf { it in ReaderLayout.DIRS && it != ReaderLayout.DIR_TTB }

    /** Stores the mode and direction of [layout] in one write. */
    private fun putFlow(layout: ReaderLayout) {
        sp.edit()
            .putString(KEY_PAGE_MODE, layout.mode)
            .putString(KEY_READING_DIR, layout.dir)
            .putString(KEY_PAGED_DIR, layout.pagedDir)
            .apply()
    }

    /** screen | width | height | stretch */
    var fit: String
        get() = ReaderLayout.fitOf(sp.getString(KEY_FIT, null))
        set(v) = put(KEY_FIT, v)

    /** none | invert | grayscale | contrast | sepia */
    var filter: String
        get() = Filters.of(sp.getString(KEY_FILTER, null))
        set(v) = put(KEY_FILTER, v)

    /** The adjustments every book starts with; a book's own replace them. */
    var defaultAdjustments: Adjustments
        get() = Adjustments(
            integer(KEY_ADJUST_BRIGHTNESS, 0),
            integer(KEY_ADJUST_CONTRAST, 0),
            integer(KEY_ADJUST_SATURATION, 0)
        ).coerced()
        set(v) {
            val a = v.coerced()
            sp.edit()
                .putInt(KEY_ADJUST_BRIGHTNESS, a.brightness)
                .putInt(KEY_ADJUST_CONTRAST, a.contrast)
                .putInt(KEY_ADJUST_SATURATION, a.saturation)
                .apply()
        }

    var pageSpacing: Int
        get() = integer(KEY_SPACING, 0).coerceIn(0, PAGE_SPACING_MAX)
        set(v) = put(KEY_SPACING, v.coerceIn(0, PAGE_SPACING_MAX))

    /** Stores [layout] as the defaults, all but its mode and direction, in one write. */
    fun setLayoutDefaults(layout: ReaderLayout) {
        sp.edit()
            .putString(KEY_FIT, layout.fit)
            .putString(KEY_TWO_PAGE, layout.twoPage.key)
            .putBoolean(KEY_AUTO_CROP, layout.autoCrop)
            .putInt(KEY_SPACING, layout.spacing.coerceIn(0, PAGE_SPACING_MAX))
            .putString(KEY_SPREADS, layout.spreads.key)
            .apply()
    }

    /** How paged reading shows a spread in one file. */
    var spreads: SpreadDisplay
        get() = SpreadDisplay.of(sp.getString(KEY_SPREADS, null))
        set(v) = put(KEY_SPREADS, v.key)

    /** Two-page reading shows the first page, or a cover, alone. */
    var coverAlone: Boolean
        get() = bool(KEY_COVER_ALONE, true)
        set(v) = put(KEY_COVER_ALONE, v)

    /** Two pages whose facing edges run on show, or pair, as one picture ([minty.emanata.reader.SpreadSeams]). */
    var joinSpreads: Boolean
        get() = bool(KEY_JOIN_SPREADS, true)
        set(v) = put(KEY_JOIN_SPREADS, v)

    /** Scanner tag pages at a book's end (`zzzz`, `zTag-…`) are left out of reading ([minty.emanata.reader.Spreads.trailingTags]). */
    var hideScannerTags: Boolean
        get() = bool(KEY_HIDE_TAGS, false)
        set(v) = put(KEY_HIDE_TAGS, v)

    /** What becomes of pages inserted among the numbered ones (`156b`). */
    var insertedPages: InsertedPages
        get() = InsertedPages.of(sp.getString(KEY_INSERTED_PAGES, null))
        set(v) = put(KEY_INSERTED_PAGES, v.key)

    /** Two-page reading shows variant covers two at a time. */
    var pairVariants: Boolean
        get() = bool(KEY_PAIR_VARIANTS, false)
        set(v) = put(KEY_PAIR_VARIANTS, v)

    /** Paged reading shows a cover wrapped around the book, front and back in one image, by its front alone. */
    var coverFronts: Boolean
        get() = bool(KEY_COVER_FRONTS, false)
        set(v) = put(KEY_COVER_FRONTS, v)

    /** What fills the reader around the pages. */
    var surround: Surround
        get() = Surround.of(sp.getString(KEY_SURROUND, null))
        set(v) = put(KEY_SURROUND, v.key)

    /** What paged reading in portrait does while a wide page shows whole. */
    var widePages: WidePages
        get() = WidePages.of(sp.getString(KEY_WIDE_PAGES, null))
        set(v) = put(KEY_WIDE_PAGES, v.key)

    var autoNext: Boolean
        get() = bool(KEY_AUTO_NEXT, true)
        set(v) = put(KEY_AUTO_NEXT, v)

    /**
     * "Previous page" actions on a chapter's first page that open the previous chapter:
     * 0 (off), 2 or 3. Stored as a string by the list preference.
     */
    var prevChapterBacks: Int
        get() = str(KEY_PREV_CHAPTER_BACKS, "").toIntOrNull()?.takeIf { it in PREV_CHAPTER_BACKS } ?: PREV_CHAPTER_BACKS_DEFAULT
        set(v) = put(KEY_PREV_CHAPTER_BACKS, (v.takeIf { it in PREV_CHAPTER_BACKS } ?: PREV_CHAPTER_BACKS_DEFAULT).toString())

    /** Whether a book with a saved position opens there. */
    var resumeMode: ResumeMode
        get() = ResumeMode.of(sp.getString(KEY_RESUME_MODE, null))
        set(v) = put(KEY_RESUME_MODE, v.value)

    /** When paged reading pairs pages into spreads. */
    var twoPage: TwoPage
        get() = TwoPage.of(sp.getString(KEY_TWO_PAGE, null))
        set(v) = put(KEY_TWO_PAGE, v.key)

    var nightFilter: Boolean
        get() = bool(KEY_NIGHT, false)
        set(v) = put(KEY_NIGHT, v)

    /** Trim blank borders from pages. */
    var autoCrop: Boolean
        get() = bool(KEY_AUTO_CROP, false)
        set(v) = put(KEY_AUTO_CROP, v)

    /** Scale images in linear light rather than in sRGB values. */
    var linearLight: Boolean
        get() = bool(KEY_LINEAR_LIGHT, false)
        set(v) = put(KEY_LINEAR_LIGHT, v)

    /** The filter pages are scaled with to show at rest. */
    var scalePages: ScaleFilter
        get() = ScaleFilter.of(sp.getString(KEY_SCALE_PAGES, null))
        set(v) = put(KEY_SCALE_PAGES, v.key)

    /** The filter zooming scales pages with, while moving (GPU) and once settled. */
    var scaleZoom: ScaleFilter
        get() = ScaleFilter.of(sp.getString(KEY_SCALE_ZOOM, null))
        set(v) = put(KEY_SCALE_ZOOM, v.key)

    /** The filter thumbnails and covers are made with. */
    var scaleThumbs: ScaleFilter
        get() = ScaleFilter.of(sp.getString(KEY_SCALE_THUMBS, null))
        set(v) = put(KEY_SCALE_THUMBS, v.key)

    /** Anti-ringing, in percent, where an image is enlarged. */
    var ringUp: Int
        get() = integer(KEY_RING_UP, 0).coerceIn(0, 100)
        set(v) = put(KEY_RING_UP, v.coerceIn(0, 100))

    /** Anti-ringing, in percent, where an image is shrunk. */
    var ringDown: Int
        get() = integer(KEY_RING_DOWN, Scaling.DEFAULT_DOWN_RING).coerceIn(0, 100)
        set(v) = put(KEY_RING_DOWN, v.coerceIn(0, 100))

    /** Sharpening, in percent, of pages and zooms after scaling ([Rcas]); 0 is off. Never thumbnails or covers. */
    var sharpen: Int
        get() = integer(KEY_SHARPEN, 0).coerceIn(0, 100)
        set(v) = put(KEY_SHARPEN, v.coerceIn(0, 100))

    /** How much taller than the portrait screen's shape a page must be to count as tall, in hundredths ([TallPages]). */
    var tallThreshold: Int
        get() = integer(KEY_TALL_THRESHOLD, TallPages.DEFAULT_THRESHOLD).coerceIn(TallPages.MIN_THRESHOLD, TallPages.MAX_THRESHOLD)
        set(v) = put(KEY_TALL_THRESHOLD, v.coerceIn(TallPages.MIN_THRESHOLD, TallPages.MAX_THRESHOLD))

    val pageScaling: Scaling get() = Scaling(scalePages, ringUp, ringDown, sharpen)
    val zoomScaling: Scaling get() = Scaling(scaleZoom, ringUp, ringDown, sharpen)
    val thumbScaling: Scaling get() = Scaling(scaleThumbs, ringUp, ringDown)

    /** How many pages ahead to decode (0 = off). Stored as a string by the list preference. */
    var preload: Int
        get() = str(KEY_PRELOAD, "2").toIntOrNull()?.coerceIn(0, 6) ?: 2
        set(v) = put(KEY_PRELOAD, v.coerceIn(0, 6).toString())

    /** Auto-scroll speed in screen heights per minute, one of [AutoScroll.SPEEDS]. */
    var autoSpeed: Float
        get() = AutoScroll.parse(sp.getString(KEY_AUTO_SPEED, null))
        set(v) = put(KEY_AUTO_SPEED, AutoScroll.format(AutoScroll.nearest(v)))

    /** Read a book right to left (or left to right) when its contents say so, unless its folder has a direction set. */
    var detectDirection: Boolean
        get() = bool(KEY_DETECT_DIRECTION, true)
        set(v) = put(KEY_DETECT_DIRECTION, v)

    /** Let the reader remember mode / direction / fit / spread per folder. */
    var perSeries: Boolean
        get() = bool(KEY_PER_SERIES, true)
        set(v) = put(KEY_PER_SERIES, v)

    // ---------------------------------------------------------------- gestures

    /** Which edges turn pages; one of [TapZones]' values. */
    var tapZones: String
        get() = TapZones.of(sp.getString(KEY_TAP_ZONE_LAYOUT, null)).value
        set(v) = put(KEY_TAP_ZONE_LAYOUT, TapZones.of(v).value)

    /** The tap zones a book that reads [topToBottom] or not uses ([TapZones.forBook]). */
    fun tapZonesFor(topToBottom: Boolean): TapZones = TapZones.forBook(sp.getString(KEY_TAP_ZONE_LAYOUT, null), topToBottom)

    /** Each turn zone's width in percent of the screen along its axis, [TapZones.MIN_WIDTH] to [TapZones.MAX_WIDTH]. */
    var tapZoneWidth: Int
        get() = TapZones.clampWidth(integer(KEY_TAP_ZONE_WIDTH, TapZones.DEFAULT_WIDTH))
        set(v) = put(KEY_TAP_ZONE_WIDTH, TapZones.clampWidth(v))

    /** Swap the left and right tap zones in right-to-left books. */
    var mirrorTapZones: Boolean
        get() = bool(KEY_TAP_ZONES_MIRROR, true)
        set(v) = put(KEY_TAP_ZONES_MIRROR, v)

    var volumeKeys: Boolean
        get() = bool(KEY_VOLUME_KEYS, false)
        set(v) = put(KEY_VOLUME_KEYS, v)

    /** A vertical swipe on a page changes [screenBrightness]. */
    var brightnessGesture: Boolean
        get() = bool(KEY_BRIGHTNESS_GESTURE, false)
        set(v) = put(KEY_BRIGHTNESS_GESTURE, v)

    var doubleTapZoom: Boolean
        get() = bool(KEY_DOUBLE_TAP, true)
        set(v) = put(KEY_DOUBLE_TAP, v)

    /** "Double-tap to zoom anywhere": a tap in a turn zone waits for a possible second tap, which zooms. */
    var doubleTapAnywhere: Boolean
        get() = bool(KEY_DOUBLE_TAP_ANYWHERE, false)
        set(v) = put(KEY_DOUBLE_TAP_ANYWHERE, v)

    /** "Momentum scrolling": a zoomed page keeps gliding after the finger lifts. */
    var fling: Boolean
        get() = bool(KEY_FLING, true)
        set(v) = put(KEY_FLING, v)

    // ---------------------------------------------------------------- library

    var showHidden: Boolean
        get() = bool(KEY_SHOW_HIDDEN, false)
        set(v) = put(KEY_SHOW_HIDDEN, v)

    var thumbnails: Boolean
        get() = bool(KEY_THUMBS, true)
        set(v) = put(KEY_THUMBS, v)

    /** How much the local copies of books on network shares may take, in bytes. */
    val networkCacheBytes: Long
        get() = (sp.getString(KEY_NETWORK_CACHE, null)?.toLongOrNull()?.takeIf { it > 0 }?.coerceAtMost(MAX_NETWORK_CACHE_MB) ?: DEFAULT_NETWORK_CACHE_MB) shl 20

    /** How long a request to a network share waits for an answer ([Remotes.answerMs]), in milliseconds. */
    var networkTimeoutMs: Long
        get() = timeoutMsOf(str(KEY_NETWORK_TIMEOUT, ""))
        set(v) = put(KEY_NETWORK_TIMEOUT, (v / 1000).toString())

    /** Find duplicate files offers share folders, and the similar-books search reads books there. */
    var similarShares: Boolean
        get() = bool(KEY_SIMILAR_SHARES, false)
        set(v) = put(KEY_SIMILAR_SHARES, v)

    /** How [tab] (one of the `TAB_*` names) shows its entries. */
    fun view(tab: String): TabView {
        val def = TabView.defaultFor(tab)
        return TabView(
            grid = bool(viewKey(tab, VIEW_GRID), def.grid),
            columns = integer(viewKey(tab, VIEW_COLUMNS), def.columns).coerceIn(0, TabView.MAX_CELLS),
            rows = integer(viewKey(tab, VIEW_ROWS), def.rows).coerceIn(0, TabView.MAX_CELLS),
            density = ListDensity.of(sp.getString(viewKey(tab, VIEW_DENSITY), null)),
            detail = DetailDisplay.of(sp.getString(viewKey(tab, VIEW_DETAIL), null))
        )
    }

    fun setDetail(tab: String, detail: DetailDisplay) = put(viewKey(tab, VIEW_DETAIL), detail.key)

    fun setDensity(tab: String, density: ListDensity) = put(viewKey(tab, VIEW_DENSITY), density.key)

    var thumbFit: ThumbFit
        get() = ThumbFit.of(sp.getString(KEY_THUMB_FIT, null))
        set(v) = put(KEY_THUMB_FIT, v.key)

    var cropAnchor: CropAnchor
        get() = CropAnchor.of(sp.getString(KEY_CROP_ANCHOR, null))
        set(v) = put(KEY_CROP_ANCHOR, v.key)

    /** How covers are made from their images. */
    val coverStyle: CoverStyle get() = CoverStyle(thumbFit, cropAnchor, linearLight, thumbScaling)

    /** [coverStyle]'s key under the cover text detector ([Thumbs.styleKey]). */
    fun coverStyleKey(): String = Thumbs.styleKey(app, coverStyle)

    /** The external search sites, in order; the presets until changed. */
    var searchSites: SearchSites
        get() = SearchSites.decode(sp.getString(KEY_SEARCH_SITES, null))
        set(v) = put(KEY_SEARCH_SITES, v.encode())

    /** Where search sites' results open. */
    var searchOpen: SearchOpen
        get() = SearchOpen.of(sp.getString(KEY_SEARCH_OPEN, null))
        set(v) = put(KEY_SEARCH_OPEN, v.key)

    /** Ask DuckDuckGo's icon service for a search site's icon the site does not serve itself; off by default. */
    var siteIconsDdg: Boolean
        get() = bool(KEY_SITE_ICONS_DDG, false)
        set(v) = put(KEY_SITE_ICONS_DDG, v)

    /** What Drop does unless a book's folder keeps its own choice ([Library.folderDrop]). */
    var dropChoice: DropChoice
        get() = DropChoice.decode(sp.getString(KEY_DROP, null))
        set(v) = put(KEY_DROP, v.encode())

    /** The library toolbar's buttons, in order. */
    var toolbarButtons: ToolbarButtons
        get() = ToolbarButtons.decode(sp.getString(KEY_TOOLBAR_BUTTONS, null))
        set(v) = put(KEY_TOOLBAR_BUTTONS, v.encode())

    /** The selection's ⋮ menu items, in order. */
    var moreActions: MoreActions
        get() = MoreActions.decode(sp.getString(KEY_MORE_ACTIONS, null))
        set(v) = put(KEY_MORE_ACTIONS, v.encode())

    /** The reader's page long-press menu rows, in order. */
    var pageActions: PageActions
        get() = PageActions.decode(sp.getString(KEY_PAGE_ACTIONS, null))
        set(v) = put(KEY_PAGE_ACTIONS, v.encode())

    /** What the floating button does with one item selected. */
    var fabOne: FabAction
        get() = FabAction.of(sp.getString(KEY_FAB_ONE, null), FabAction.OPEN)
        set(v) = put(KEY_FAB_ONE, v.key)

    /** What the floating button does with several items selected; never Open. */
    var fabMany: FabAction
        get() = FabAction.of(sp.getString(KEY_FAB_MANY, null), FabAction.MOVE).takeIf { it in FabAction.FOR_MANY } ?: FabAction.MOVE
        set(v) = put(KEY_FAB_MANY, v.key)

    /** Space between grid covers, in dp. */
    var coverSpacing: Int
        get() = integer(KEY_COVER_SPACING, COVER_SPACING_DEFAULT).coerceIn(0, COVER_SPACING_MAX)
        set(v) = put(KEY_COVER_SPACING, v.coerceIn(0, COVER_SPACING_MAX))

    /** The box covers are drawn in, in every tab. */
    var coverShape: CoverShape
        get() = CoverShape.of(sp.getString(KEY_COVER_SHAPE, null))
        set(v) = put(KEY_COVER_SHAPE, v.key)

    fun setGrid(tab: String, grid: Boolean) = put(viewKey(tab, VIEW_GRID), grid)

    /** Grid [columns] across and [rows] per screen height; 0 is auto. */
    fun setGridSize(tab: String, columns: Int, rows: Int) {
        sp.edit()
            .putInt(viewKey(tab, VIEW_COLUMNS), columns.coerceIn(0, TabView.MAX_CELLS))
            .putInt(viewKey(tab, VIEW_ROWS), rows.coerceIn(0, TabView.MAX_CELLS))
            .apply()
    }

    /** Grid [columns] across, 0 auto; rows stay as they are. */
    fun setGridColumns(tab: String, columns: Int) = put(viewKey(tab, VIEW_COLUMNS), columns.coerceIn(0, TabView.MAX_CELLS))

    /** How [tab] orders its entries. */
    fun sort(tab: String): TabSort {
        val def = TabSort.defaultFor(tab)
        return TabSort(
            by = SortLevel.decode(sp.getString(sortKey(tab, SORT_BY), null)) ?: def.by,
            then = SortLevel.decode(sp.getString(sortKey(tab, SORT_THEN), null)),
            foldersFirst = bool(sortKey(tab, SORT_FOLDERS_FIRST), def.foldersFirst)
        )
    }

    fun setSort(tab: String, sort: TabSort) {
        val e = sp.edit()
            .putString(sortKey(tab, SORT_BY), sort.by.encode())
            .putBoolean(sortKey(tab, SORT_FOLDERS_FIRST), sort.foldersFirst)
        val then = sort.then
        if (then == null) e.remove(sortKey(tab, SORT_THEN)) else e.putString(sortKey(tab, SORT_THEN), then.encode())
        e.apply()
    }

    /** Orders [tab] by [level] first; the rest of its sort stays as it is. */
    fun setSortBy(tab: String, level: SortLevel) = put(sortKey(tab, SORT_BY), level.encode())

    /** What [tab] hides. */
    fun filter(tab: String): LibraryFilter = LibraryFilter.decode(sp.getString(filterKey(tab), null))

    fun setFilter(tab: String, filter: LibraryFilter) = put(filterKey(tab), filter.encode().ifEmpty { null })

    /** What spreading two fingers on a comic in the library does. */
    var pinchPeek: PeekMode
        get() = PeekMode.of(sp.getString(KEY_PINCH_PEEK, null))
        set(v) = put(KEY_PINCH_PEEK, v.key)

    var titleDisplay: TitleDisplay
        get() = TitleDisplay.of(sp.getString(KEY_TITLE_DISPLAY, null))
        set(v) = put(KEY_TITLE_DISPLAY, v.key)

    /** Inside a Set, leave out the series name every item's title starts with. */
    var shortenPrefixes: Boolean
        get() = bool(KEY_SHORTEN_PREFIXES, true)
        set(v) = put(KEY_SHORTEN_PREFIXES, v)

    var listPathView: Boolean
        get() = bool(KEY_PATHVIEW, true)
        set(v) = put(KEY_PATHVIEW, v)

    var listStatusBar: Boolean
        get() = bool(KEY_LIST_STATUSBAR, true)
        set(v) = put(KEY_LIST_STATUSBAR, v)

    var listQuickFab: Boolean
        get() = bool(KEY_QUICK_FAB, true)
        set(v) = put(KEY_QUICK_FAB, v)

    /** What a tap on the grid/list button does: one of the view ring's actions, Layout by default. */
    var fabTap: RingOption
        get() = RingOption.of(sp.getString(KEY_FAB_TAP, null)) ?: RingOption.LAYOUT
        set(v) = put(KEY_FAB_TAP, v.key)

    /** The view ring's options, in order. */
    var ringOptions: RingOptions
        get() = RingOptions.decode(sp.getString(KEY_RING_OPTIONS, null))
        set(v) = put(KEY_RING_OPTIONS, v.encode())

    /** True when Compact and Make compatible replace each book with its new file; off, the new file goes beside it. */
    var compactInPlace: Boolean
        get() = bool(KEY_COMPACT_IN_PLACE, false)
        set(v) = put(KEY_COMPACT_IN_PLACE, v)

    /** True when Convert sheets start with "Embed metadata" checked: the box as last confirmed in any sheet. No setting shows it. */
    var embedMetadata: Boolean
        get() = bool(KEY_EMBED_METADATA, false)
        set(v) = put(KEY_EMBED_METADATA, v)

    /** The JPEG XL quality of upscaled pages, as last confirmed in the Upscale sheet. No setting shows it. */
    var upscaleQuality: Int
        get() = integer(KEY_UPSCALE_QUALITY, LossyJxl.QUALITY).coerceIn(LossyJxl.QUALITIES)
        set(v) = put(KEY_UPSCALE_QUALITY, v)

    /** The encoder's effort for upscaled pages, as last confirmed in the Upscale sheet. No setting shows it. */
    var upscaleEffort: Int
        get() = integer(KEY_UPSCALE_EFFORT, LossyJxl.EFFORT).coerceIn(1, 9)
        set(v) = put(KEY_UPSCALE_EFFORT, v)

    /** Offer to repack a solid archive as CBZ when it opens in the reader. */
    var suggestRepack: Boolean
        get() = bool(KEY_SUGGEST_REPACK, true)
        set(v) = put(KEY_SUGGEST_REPACK, v)

    /** True for left-handed: the floating button and operation bubbles on the left. */
    var leftHanded: Boolean
        get() = sp.getString(KEY_HANDED, null) == HANDED_LEFT
        set(v) = put(KEY_HANDED, if (v) HANDED_LEFT else HANDED_RIGHT)

    /**
     * The Location of a [StorageRoot], by its [root] path, where it opens when picked:
     * one set below it ([setLocationStart]), else the root itself.
     */
    fun locationStart(root: String): String = LocationStarts.decode(sp.getString(KEY_LOCATION_STARTS, null))[root] ?: root

    /** Makes [folder] the Location of [root]; the root itself, null, or a folder elsewhere clears it. */
    fun setLocationStart(root: String, folder: String?) {
        val starts = LocationStarts.decode(sp.getString(KEY_LOCATION_STARTS, null)).toMutableMap()
        if (LocationStarts.isBelow(folder, root)) starts[root] = folder!! else starts.remove(root)
        put(KEY_LOCATION_STARTS, LocationStarts.encode(starts))
    }

    /** The Location set for the device's storage ([locationStart]); null while it opens at its top. */
    val deviceLocation: String?
        get() = Environment.getExternalStorageDirectory().absolutePath.let { root -> locationStart(root).takeIf { it != root } }

    /** The user's name for the device's storage; null for "Device" ([StorageRoots.deviceName]). */
    var deviceName: String?
        get() = sp.getString(KEY_DEVICE_NAME, null)?.take(DEVICE_NAME_MAX)?.takeIf { it.isNotBlank() }
        set(v) = put(KEY_DEVICE_NAME, v?.trim()?.takeIf { it.isNotEmpty() })

    /** Re-points the startup folder, the output location, the roots' Locations and the last folder browsed after [old] moved to [new]. */
    fun followPath(old: String, new: String) {
        fun moved(p: String?) = p != null && (p == old || p.startsWith("$old/"))
        fun remap(p: String) = new + p.removePrefix(old)
        val e = sp.edit()
        sp.getString(KEY_STARTUP_PATH, null)?.takeIf { moved(it) }?.let { e.putString(KEY_STARTUP_PATH, remap(it)) }
        // Moved to a share, it goes back to its default: it is never on one.
        outputLocation?.takeIf { moved(it) }?.let { e.putString(KEY_OUTPUT_LOCATION, remap(it).takeIf { p -> !Remotes.isRemote(p) }) }
        val starts = LocationStarts.decode(sp.getString(KEY_LOCATION_STARTS, null))
        if (starts.values.any { moved(it) }) {
            e.putString(KEY_LOCATION_STARTS, LocationStarts.encode(starts.mapValues { (_, v) -> if (moved(v)) remap(v) else v }))
        }
        e.apply()
        lastPath?.takeIf { moved(it) }?.let { lastPath = remap(it) }
    }

    /** Whether the app, as it starts, reopens the book read last: asks (the default), always, or never. */
    var startupResume: ResumeMode
        get() = ResumeMode.of(sp.getString(KEY_STARTUP_RESUME, null))
        set(v) = put(KEY_STARTUP_RESUME, v.value)

    /** The tab the library opens on: one of [TAB_BROWSE], [TAB_FAVORITES], [TAB_HISTORY], [TAB_BOOKMARKS]. */
    var startupTab: String
        get() = str(KEY_STARTUP_TAB, TAB_BROWSE)
        set(v) = put(KEY_STARTUP_TAB, v)

    /** Split the Favorites tab into Libraries, Sets and Comics. */
    var groupFavorites: Boolean
        get() = bool(KEY_GROUP_FAVORITES, true)
        set(v) = put(KEY_GROUP_FAVORITES, v)

    // ---------------------------------------------------------------- battery

    /** While battery saver is on, covers of layered images stay at their first layer ([Thrift]). */
    var saverCovers: Boolean
        get() = bool(KEY_SAVER_COVERS, true)
        set(v) = put(KEY_SAVER_COVERS, v)

    /** While battery saver is on, fewer pages are decoded ahead ([Thrift]). */
    var saverReadAhead: Boolean
        get() = bool(KEY_SAVER_READ_AHEAD, true)
        set(v) = put(KEY_SAVER_READ_AHEAD, v)

    /** While battery saver is on, background scans wait ([Thrift]). */
    var saverScans: Boolean
        get() = bool(KEY_SAVER_SCANS, true)
        set(v) = put(KEY_SAVER_SCANS, v)

    /** While battery saver is on, image processing pauses ([Thrift]). */
    var saverAi: Boolean
        get() = bool(KEY_SAVER_AI, true)
        set(v) = put(KEY_SAVER_AI, v)

    // ---------------------------------------------------------------- network

    /** What optional network work is skipped on a metered connection ([NetPolicy]). */
    var meteredSkip: Set<NetSkip>
        get() = sp.getString(KEY_METERED_SKIP, null)?.let(NetSkip::parse) ?: NetRules.METERED_DEFAULT
        set(v) = put(KEY_METERED_SKIP, NetSkip.format(v))

    /** What optional network work is skipped on a slow share ([NetPolicy]). */
    var slowSkip: Set<NetSkip>
        get() = sp.getString(KEY_SLOW_SKIP, null)?.let(NetSkip::parse) ?: NetRules.SLOW_DEFAULT
        set(v) = put(KEY_SLOW_SKIP, NetSkip.format(v))

    /** Every network choice together. */
    val netRules: NetRules get() = NetRules(meteredSkip, slowSkip, meteredNone, meteredStart, meteredWarnMb, modelAsk)

    /** "None": every transfer on a metered connection is blocked, background or user-started ([meteredUse]). */
    val meteredNone: Boolean get() = bool(KEY_METERED_NONE, false)

    /**
     * "Background network use on metered connections": the preset the metered choices match, null
     * when changed by hand to none of them ([MeteredUse.of]). Set, it ticks every skip choice
     * (None, Limited) or none (Full); None also blocks what the user starts.
     */
    var meteredUse: MeteredUse?
        get() = MeteredUse.of(netRules)
        set(v) {
            if (v == null) return
            val skips = if (v == MeteredUse.FULL) emptySet() else NetRules.METERED_DEFAULT
            sp.edit().putString(KEY_METERED_SKIP, NetSkip.format(skips)).putBoolean(KEY_METERED_NONE, v == MeteredUse.NONE).apply()
        }

    /** Lifts None ([meteredNone]): a metered choice was changed by hand. */
    fun liftMeteredNone() = put(KEY_METERED_NONE, null)

    /** What actions the user starts do on a metered connection; unset, as the large-book warning was: Ask when on, else Allow. */
    var meteredStart: MeteredStart
        get() = MeteredStart.of(sp.getString(KEY_METERED_START, null)) ?: if (bool(KEY_METERED_WARN, true)) MeteredStart.ASK else MeteredStart.ALLOW
        set(v) = put(KEY_METERED_START, v.key)

    /** "Large book size": the size in MB (10^6 bytes) above which [MeteredStart.ASK] asks. */
    var meteredWarnMb: Int
        get() = str(KEY_METERED_WARN_MB, DEFAULT_METERED_WARN_MB.toString()).toIntOrNull()?.takeIf { it > 0 } ?: DEFAULT_METERED_WARN_MB
        set(v) = put(KEY_METERED_WARN_MB, v.toString())

    // ---------------------------------------------------------------- image processing

    /** "Model downloads": true (default, "Ask before each download") asks before each download the user did not just confirm; false: never asks. */
    var modelAsk: Boolean
        get() = str(KEY_MODEL_ASK, MODEL_ASK) != MODEL_NEVER
        set(v) = put(KEY_MODEL_ASK, if (v) MODEL_ASK else MODEL_NEVER)

    /** Pages go through the models chosen per step ([aiModel]); off by default. */
    var aiEnabled: Boolean
        get() = bool(KEY_AI, false)
        set(v) = put(KEY_AI, v)

    /** The reader shows a small dot while AI works on its pages ([minty.emanata.ui.AiDot]); off by default. */
    var aiDot: Boolean
        get() = bool(KEY_AI_DOT, false)
        set(v) = put(KEY_AI_DOT, v)

    /** The reader says when AI can't keep up with the reading pace ([minty.emanata.ui.AiKeepUp]); on by default. */
    var aiPaceWarn: Boolean
        get() = bool(KEY_AI_PACE_WARN, true)
        set(v) = put(KEY_AI_PACE_WARN, v)

    /** "Suggest models": whether the reader offers a model for books that would gain from one, uses it, or does neither. */
    var aiSuggest: AiSuggest
        get() = AiSuggest.of(sp.getString(KEY_AI_SUGGEST, null))
        set(v) = put(KEY_AI_SUGGEST, v.key)

    /**
     * The reader's last alert that AI could not keep up ([minty.emanata.ui.AiKeepUp]): the chain it
     * was for ([minty.emanata.ai.AiChain.signature]) and when, in ms of the wall clock; null for none.
     * Kept with [ui], out of backups.
     */
    var aiPaceAlert: Pair<String, Long>?
        get() = ui.getString(KEY_PACE_ALERT_CHAIN, null)?.let { it to ui.getLong(KEY_PACE_ALERT_AT, 0) }
        set(v) {
            val e = ui.edit()
            if (v == null) e.remove(KEY_PACE_ALERT_CHAIN).remove(KEY_PACE_ALERT_AT) else e.putString(KEY_PACE_ALERT_CHAIN, v.first).putLong(KEY_PACE_ALERT_AT, v.second)
            e.apply()
        }

    /**
     * The id of [step]'s model ([minty.emanata.ai.Models]) in [kind]'s default chain; null for none. Only a
     * choice is stored: a step without one runs its default ([ModelCatalog.defaultFor]) in either chain.
     */
    fun aiModel(step: AiStep, kind: ChainKind = ChainKind.OTHER): String? =
        sp.getString(aiKey(step, kind), null).let { it ?: ModelCatalog.defaultFor(step) }
            ?.takeIf { it != AI_NONE && it.isNotEmpty() }

    /** Sets [step]'s model in [kind]'s default chain to model id [id], or none for null. */
    fun setAiModel(step: AiStep, id: String?, kind: ChainKind = ChainKind.OTHER) = put(aiKey(step, kind), id ?: AI_NONE)

    /**
     * What upscales a page of a book running [kind]'s chain where its upscaler's output would pass
     * the output cap and no 2x choice fits ([minty.emanata.ai.Oversize]): [AI_NONE] (left out, the
     * default), [AI_FALLBACK_MAIN] (the upscaler anyway, its output reduced), or a 2x model's id.
     */
    fun aiFallback(kind: ChainKind = ChainKind.OTHER): String = sp.getString(fallbackKey(kind), null)?.takeIf { it.isNotEmpty() } ?: AI_NONE

    fun setAiFallback(value: String, kind: ChainKind = ChainKind.OTHER) = put(fallbackKey(kind), value)

    /** The display sizes at which the chain's models run: the AI setting's two handles, each kept in its range. */
    var aiThresholds: AiThresholds
        get() = AiThresholds.of(
            integer(KEY_AI_UPSCALE_ABOVE, AiThresholds.UPSCALE_DEFAULT),
            integer(KEY_AI_CLEANUP_ABOVE, AiThresholds.CLEANUP_DEFAULT)
        )
        set(v) = sp.edit().putInt(KEY_AI_UPSCALE_ABOVE, v.upscalePct).putInt(KEY_AI_CLEANUP_ABOVE, v.cleanupPct).apply()

    // ---------------------------------------------------------------- ui state

    var lastPath: String?
        get() = ui.getString("last_path", null)
        set(v) = ui.edit().putString("last_path", v).apply()

    /** `[width, height]` in pixels of the covers the library's grid last drew in [landscape] or portrait; null before any. */
    fun gridCover(landscape: Boolean): IntArray? =
        ui.getString(gridCoverKey(landscape), null)?.split('x')?.mapNotNull { it.toIntOrNull() }
            ?.takeIf { it.size == 2 && it[0] > 0 && it[1] > 0 }?.toIntArray()

    /** Keeps the grid's cover size for [gridCover]; writes only a change. */
    fun setGridCover(landscape: Boolean, width: Int, height: Int) {
        val key = gridCoverKey(landscape)
        val value = "${width}x$height"
        if (ui.getString(key, null) != value) ui.edit().putString(key, value).apply()
    }

    private fun gridCoverKey(landscape: Boolean) = if (landscape) "grid_cover_landscape" else "grid_cover_portrait"

    /** One of [StartupLocation]'s choices. */
    var startupLocation: String
        get() = sp.getString(KEY_STARTUP_LOCATION, null) ?: StartupLocation.DEVICE
        set(v) = put(KEY_STARTUP_LOCATION, v)

    /** The library, by its root path, whose Location is the custom startup location; null when that is a folder ([startupPath]). */
    val startupLibrary: String? get() = sp.getString(KEY_STARTUP_LIBRARY, null)

    /** The folder of the custom startup location: the one picked, or the picked root's Location as it is now. */
    val startupPath: String? get() = startupLibrary?.let { locationStart(it) } ?: sp.getString(KEY_STARTUP_PATH, null)

    /** Makes [path] the custom startup location. */
    fun setStartupFolder(path: String) = setStartupCustom(path, library = null)

    /** Makes the Location of [root] the custom startup location; it follows when that changes. */
    fun setStartupLibrary(root: String) = setStartupCustom(path = null, root)

    private fun setStartupCustom(path: String?, library: String?) = sp.edit()
        .putString(KEY_STARTUP_PATH, path)
        .putString(KEY_STARTUP_LIBRARY, library)
        .putString(KEY_STARTUP_LOCATION, StartupLocation.CUSTOM)
        .apply()

    /** The folder [OutputLocation] is in, on the device; null for its default. */
    var outputLocation: String?
        get() = sp.getString(KEY_OUTPUT_LOCATION, null)
        set(v) = put(KEY_OUTPUT_LOCATION, v)

    /** Settings sections the user folded away, by key. */
    var collapsedSettings: Set<String>
        get() = ui.getStringSet("collapsed_settings", null).orEmpty().toSet()
        set(v) = ui.edit().putStringSet("collapsed_settings", v).apply()

    /** Favorites tab sections the user folded away, by [FavoriteKind.key]. */
    var collapsedSections: Set<FavoriteKind>
        get() = ui.getStringSet("collapsed_sections", null).orEmpty().mapNotNull { FavoriteKind.of(it) }.toSet()
        set(v) = ui.edit().putStringSet("collapsed_sections", v.map { it.key }.toSet()).apply()

    /** Search below the current folder, not only in it. */
    var deepSearch: Boolean
        get() = ui.getBoolean("deep_search", false)
        set(v) = ui.edit().putBoolean("deep_search", v).apply()

    /** What sharing a book sent last time, for the next to start from: title and cover at first. */
    var shareChoice: ShareChoice
        get() = ShareChoice(ui.getBoolean("share_title", true), ui.getBoolean("share_cover", true), ui.getBoolean("share_file", false))
        set(v) = ui.edit().putBoolean("share_title", v.title).putBoolean("share_cover", v.cover).putBoolean("share_file", v.file).apply()

    /** The colors picked last for themes, the newest first; the last [RECENT_COLORS] are kept. */
    var recentColors: List<Int>
        get() = ui.getString("recent_colors", null).orEmpty().split(',').mapNotNull { it.toIntOrNull() }
        set(v) = ui.edit().putString("recent_colors", v.distinct().take(RECENT_COLORS).joinToString(",")).apply()

    /** True once the first file operation asked to show notifications (Android 13+). */
    var askedNotifications: Boolean
        get() = ui.getBoolean("asked_notifications", false)
        set(v) = ui.edit().putBoolean("asked_notifications", v).apply()

    /** True once the first launch's questions ([minty.emanata.ui.OnboardingForm]) were left, answered or not. */
    var onboarded: Boolean
        get() = ui.getBoolean("onboarded", false)
        set(v) = ui.edit().putBoolean("onboarded", v).apply()

    /** True from when the first launch's questions picked a Location until the library opens there. */
    var locationPicked: Boolean
        get() = ui.getBoolean("location_picked", false)
        set(v) = ui.edit().putBoolean("location_picked", v).apply()

    val nightMode: Int
        get() = when (theme) {
            "light" -> AppCompatDelegate.MODE_NIGHT_NO
            "dark" -> AppCompatDelegate.MODE_NIGHT_YES
            else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
        }

    /**
     * Listeners given to [registerListener], held here while this Prefs lives: SharedPreferences
     * keeps only weak references, and R8 removes a caller's field read only where it registers.
     */
    private val listeners = mutableSetOf<SharedPreferences.OnSharedPreferenceChangeListener>()

    /** Calls [listener] on each change of the main preferences while this Prefs lives. */
    fun registerListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        listeners += listener
        sp.registerOnSharedPreferenceChangeListener(listener)
    }

    /** Stops calling every listener given to [registerListener]. */
    internal fun unregisterListeners() {
        listeners.forEach(sp::unregisterOnSharedPreferenceChangeListener)
        listeners.clear()
    }

    fun reset() {
        val e = sp.edit()
        sp.all.keys.filter { it.startsWith("pref_") }.forEach { e.remove(it) }
        e.apply()
    }

    /**
     * Removes settings stored as another type than theirs, so each reads as its default: SharedPreferences,
     * and the settings screen's rows, throw on them. Called as the app starts, before any is read.
     */
    fun dropMistyped() {
        val filters = TABS.map(::filterKey)
        val odd = sp.all.filter { (k, v) -> if (k in filters) v !is String else k in KNOWN_KEYS && !fits(k, v) }.keys
        if (odd.isEmpty()) return
        val e = sp.edit()
        odd.forEach(e::remove)
        e.apply()
    }

    /** Writes all settings to storage before it returns; false when that fails, as with no space left. Blocking. */
    fun stored(): Boolean = sp.edit().commit()

    /** Every stored setting, for backup; one never changed from its default may be absent. */
    fun exportAll(): Map<String, Any> = sp.all.filter { (k, v) -> fits(k, v) }.mapValues { it.value as Any }

    /**
     * Replaces the settings with [values], written by [exportAll]: a setting absent there goes
     * back to its default, but the user's own themes stay, as in [reset]. Unknown keys are
     * ignored; a value of another type than its setting's counts as absent.
     */
    fun importAll(values: Map<String, Any>) {
        val taken = values.filter { (k, v) -> fits(k, v) }
        val e = sp.edit()
        for (key in KNOWN_KEYS) if (key !in taken && key != KEY_THEME_CUSTOMS) e.remove(key)
        write(e, taken)
        e.apply()
        // The settings screen shows the direction as stored.
        if (pageMode == ReaderLayout.MODE_CONTINUOUS) putFlow(ReaderLayout.of(this))
    }

    companion object {
        const val TAB_BROWSE = "browse"
        const val TAB_FAVORITES = "favorites"
        const val TAB_HISTORY = "history"
        const val TAB_BOOKMARKS = "bookmarks"
        val TABS = listOf(TAB_BROWSE, TAB_FAVORITES, TAB_HISTORY, TAB_BOOKMARKS)

        /** How many picked colors [recentColors] holds. */
        const val RECENT_COLORS = 8

        /** The widest page gap, in dp. */
        const val PAGE_SPACING_MAX = 48

        /** The longest name [deviceName] gives. */
        private const val DEVICE_NAME_MAX = 100

        /** Space between grid covers, in dp: the default and the most. */
        const val COVER_SPACING_DEFAULT = 8
        const val COVER_SPACING_MAX = 32

        private const val VIEW_GRID = "grid"
        private const val VIEW_COLUMNS = "columns"
        private const val VIEW_ROWS = "rows"
        private const val VIEW_DENSITY = "density"
        private const val VIEW_DETAIL = "detail"

        /** The key of one [field] of [tab]'s view, e.g. `pref_view_browse_grid`. */
        private fun viewKey(tab: String, field: String) = "pref_view_${tab}_$field"

        private const val SORT_BY = "by"
        private const val SORT_THEN = "then"
        private const val SORT_FOLDERS_FIRST = "folders_first"

        /** The key of one [field] of [tab]'s sort, e.g. `pref_sort_browse_by`. */
        private fun sortKey(tab: String, field: String) = "pref_sort_${tab}_$field"

        /** The key of [tab]'s filter; kept out of backups like other browsing state. */
        private fun filterKey(tab: String) = "pref_library_filter_$tab"

        private const val KEY_KEEP_SIMPLE = "pref_keep_simple"
        const val KEY_THEME = "pref_theme"
        const val KEY_PURE_BLACK = "pref_pure_black"
        const val KEY_THEME_PRESET = "pref_theme_preset"
        private const val KEY_THEME_BACKGROUNDS = "pref_theme_backgrounds"
        /** Not `pref_`: Reset all settings keeps the user's own themes. */
        const val KEY_THEME_CUSTOMS = "theme_customs"
        const val KEY_UI_FONT = "pref_ui_font"
        private const val KEY_LOCALE = "pref_locale"
        private const val KEY_CHARSET = "pref_name_charset"
        private const val KEY_FULLSCREEN = "pref_fullscreen"
        private const val KEY_KEEP_ON = "pref_keep_screen_on"
        private const val KEY_SCREEN_BRIGHTNESS = "pref_screen_brightness"
        private const val KEY_SCREEN_BRIGHTNESS_AUTO = "pref_screen_brightness_auto"
        private const val KEY_READING_DIR = "pref_reading_dir"
        private const val KEY_PAGE_MODE = "pref_page_mode"
        private const val KEY_PAGED_DIR = "pref_paged_dir"
        private const val KEY_FIT = "pref_fit"
        private const val KEY_FILTER = "pref_filter"
        private const val KEY_ADJUST_BRIGHTNESS = "pref_adjust_brightness"
        private const val KEY_ADJUST_CONTRAST = "pref_adjust_contrast"
        private const val KEY_ADJUST_SATURATION = "pref_adjust_saturation"
        private const val KEY_SPACING = "pref_page_spacing"
        private const val KEY_AUTO_NEXT = "pref_auto_next"
        private const val KEY_RESUME_MODE = "pref_resume_mode"
        private const val KEY_PREV_CHAPTER_BACKS = "pref_prev_chapter_backs"
        private val PREV_CHAPTER_BACKS = setOf(0, 2, 3)
        private const val PREV_CHAPTER_BACKS_DEFAULT = 2
        private const val KEY_TWO_PAGE = "pref_two_page_mode"
        private const val KEY_NIGHT = "pref_night"
        private const val KEY_TAP_ZONE_LAYOUT = "pref_tap_zone_layout"
        private const val KEY_TAP_ZONES_MIRROR = "pref_tap_zones_mirror"
        const val KEY_TAP_ZONE_WIDTH = "pref_tap_zone_width"
        private const val KEY_VOLUME_KEYS = "pref_volume_keys"
        private const val KEY_BRIGHTNESS_GESTURE = "pref_brightness_gesture"
        private const val KEY_DOUBLE_TAP = "pref_double_tap"
        const val KEY_DOUBLE_TAP_ANYWHERE = "pref_double_tap_anywhere"
        private const val KEY_FLING = "pref_fling"
        private const val KEY_SHOW_HIDDEN = "pref_show_hidden"
        private const val KEY_THUMBS = "pref_thumbs"
        const val KEY_NETWORK_CACHE = "pref_network_cache"
        private const val DEFAULT_NETWORK_CACHE_MB = 2048L

        /** 1 TB: a larger number is no size. */
        private const val MAX_NETWORK_CACHE_MB = 1L shl 20
        const val KEY_NETWORK_TIMEOUT = "pref_network_timeout"
        const val KEY_SIMILAR_SHARES = "pref_similar_shares"
        const val KEY_METERED_SKIP = "pref_metered_skip"
        const val KEY_SLOW_SKIP = "pref_slow_skip"
        const val KEY_METERED_WARN = "pref_metered_warn"
        const val KEY_METERED_NONE = "pref_metered_none"
        const val KEY_METERED_START = "pref_metered_start"

        /** "Background network use on metered connections": shown, not stored; [meteredUse] reads it from the others. */
        const val KEY_METERED_USE = "pref_metered_use"

        const val KEY_METERED_WARN_MB = "pref_metered_warn_mb"
        const val DEFAULT_METERED_WARN_MB = NetRules.LARGE_MB_DEFAULT
        private const val MIN_NETWORK_TIMEOUT_S = 5L
        private const val MAX_NETWORK_TIMEOUT_S = 600L

        /** A stored network timeout in seconds as milliseconds; the default for none or no number. */
        fun timeoutMsOf(seconds: String): Long =
            seconds.toLongOrNull()?.coerceIn(MIN_NETWORK_TIMEOUT_S, MAX_NETWORK_TIMEOUT_S)?.times(1000)
                ?: Remotes.DEFAULT_ANSWER_MS
        private const val KEY_COVER_SHAPE = "pref_cover_shape"
        private const val KEY_COVER_SPACING = "pref_cover_spacing"
        private const val KEY_TOOLBAR_BUTTONS = "pref_toolbar_buttons"
        private const val KEY_SEARCH_SITES = "pref_search_sites"
        const val KEY_SEARCH_OPEN = "pref_search_open"
        const val KEY_SITE_ICONS_DDG = "pref_site_icons_ddg"
        const val KEY_DROP = "pref_drop"
        private const val KEY_MORE_ACTIONS = "pref_more_actions"
        private const val KEY_PAGE_ACTIONS = "pref_page_actions"
        const val KEY_FAB_ONE = "pref_fab_one"
        const val KEY_FAB_MANY = "pref_fab_many"
        private const val KEY_THUMB_FIT = "pref_thumb_fit"
        private const val KEY_CROP_ANCHOR = "pref_crop_anchor"
        private const val KEY_PINCH_PEEK = "pref_pinch_peek"
        private const val KEY_TITLE_DISPLAY = "pref_title_display"
        private const val KEY_SHORTEN_PREFIXES = "pref_shorten_prefixes"
        private const val KEY_PATHVIEW = "pref_list_pathview"
        private const val KEY_LIST_STATUSBAR = "pref_list_statusbar"
        private const val KEY_QUICK_FAB = "pref_list_quickfab"
        const val KEY_FAB_TAP = "pref_fab_tap"
        private const val KEY_RING_OPTIONS = "pref_view_ring"
        const val KEY_HANDED = "pref_handed"
        private const val KEY_COMPACT_IN_PLACE = "pref_compact_in_place"
        private const val KEY_SUGGEST_REPACK = "pref_suggest_repack"
        private const val KEY_EMBED_METADATA = "pref_embed_metadata"
        private const val KEY_UPSCALE_QUALITY = "pref_upscale_quality"
        private const val KEY_UPSCALE_EFFORT = "pref_upscale_effort"
        const val HANDED_LEFT = "left"
        const val HANDED_RIGHT = "right"
        private const val KEY_GROUP_FAVORITES = "pref_group_favorites"
        private const val KEY_STARTUP_TAB = "pref_startup_tab"
        private const val KEY_STARTUP_LOCATION = "pref_startup_location"
        private const val KEY_STARTUP_PATH = "pref_startup_path"
        private const val KEY_STARTUP_LIBRARY = "pref_startup_library"
        private const val KEY_STARTUP_RESUME = "pref_startup_resume"
        const val KEY_OUTPUT_LOCATION = "pref_output_location"
        private const val KEY_LOCATION_STARTS = "pref_location_starts"
        private const val KEY_DEVICE_NAME = "pref_device_name"
        private const val KEY_AUTO_CROP = "pref_auto_crop"
        private const val KEY_PRELOAD = "pref_preload"
        private const val KEY_AUTO_SPEED = "pref_auto_scroll_speed"
        private const val KEY_PER_SERIES = "pref_per_series"
        private const val KEY_DETECT_DIRECTION = "pref_detect_direction"
        private const val KEY_LINEAR_LIGHT = "pref_linear_light"
        private const val KEY_SCALE_PAGES = "pref_scale_pages"
        private const val KEY_SCALE_ZOOM = "pref_scale_zoom"
        private const val KEY_SCALE_THUMBS = "pref_scale_thumbs"
        private const val KEY_RING_UP = "pref_ring_up"
        private const val KEY_RING_DOWN = "pref_ring_down"
        private const val KEY_SHARPEN = "pref_sharpen"
        const val KEY_TALL_THRESHOLD = "pref_tall_threshold"
        private const val KEY_SPREADS = "pref_spreads"
        private const val KEY_COVER_ALONE = "pref_cover_alone"
        private const val KEY_WIDE_PAGES = "pref_wide_pages"
        private const val KEY_SURROUND = "pref_surround"
        private const val KEY_JOIN_SPREADS = "pref_join_spreads"
        private const val KEY_HIDE_TAGS = "pref_hide_scanner_tags"
        private const val KEY_INSERTED_PAGES = "pref_inserted_pages"
        private const val KEY_PAIR_VARIANTS = "pref_pair_variants"
        private const val KEY_COVER_FRONTS = "pref_cover_fronts"
        private const val KEY_SAVER_COVERS = "pref_saver_covers"
        private const val KEY_SAVER_READ_AHEAD = "pref_saver_read_ahead"
        private const val KEY_SAVER_SCANS = "pref_saver_scans"
        private const val KEY_SAVER_AI = "pref_saver_ai"
        const val KEY_AI = "pref_ai"
        const val KEY_MODEL_ASK = "pref_model_downloads"
        const val MODEL_ASK = "ask"
        const val MODEL_NEVER = "never"
        private const val KEY_AI_DOT = "pref_ai_dot"
        private const val KEY_AI_PACE_WARN = "pref_ai_pace_warn"
        const val KEY_AI_SUGGEST = "pref_ai_suggest"
        private const val KEY_PACE_ALERT_CHAIN = "ai_pace_alert_chain"
        private const val KEY_PACE_ALERT_AT = "ai_pace_alert_at"
        const val KEY_AI_UPSCALE_ABOVE = "pref_ai_upscale_above"
        const val KEY_AI_CLEANUP_ABOVE = "pref_ai_cleanup_above"

        /** The stored value of a step without a model. */
        const val AI_NONE = "none"

        /** The key of [step]'s model in [kind]'s default chain: the manga chain's carry its kind. */
        fun aiKey(step: AiStep, kind: ChainKind = ChainKind.OTHER) =
            if (kind == ChainKind.OTHER) "pref_ai_${step.key}" else "pref_ai_${kind.key}_${step.key}"

        /** [Prefs.aiFallback]'s choice of the upscaler itself, its output reduced. */
        const val AI_FALLBACK_MAIN = "main"

        /** The key of [kind]'s fallback upscaler ([aiFallback]). */
        fun fallbackKey(kind: ChainKind = ChainKind.OTHER) = aiKey(AiStep.UPSCALE, kind) + "_fallback"

        private val BOOLEAN_KEYS = setOf(
            KEY_KEEP_SIMPLE, KEY_PURE_BLACK, KEY_FULLSCREEN, KEY_KEEP_ON, KEY_AUTO_NEXT, KEY_NIGHT, KEY_VOLUME_KEYS, KEY_BRIGHTNESS_GESTURE, KEY_DOUBLE_TAP,
            KEY_DOUBLE_TAP_ANYWHERE, KEY_FLING, KEY_TAP_ZONES_MIRROR, KEY_SHOW_HIDDEN, KEY_THUMBS, KEY_SHORTEN_PREFIXES, KEY_PATHVIEW, KEY_LIST_STATUSBAR, KEY_QUICK_FAB,
            KEY_AUTO_CROP, KEY_PER_SERIES, KEY_LINEAR_LIGHT, KEY_GROUP_FAVORITES, KEY_DETECT_DIRECTION, KEY_SITE_ICONS_DDG, KEY_COVER_ALONE, KEY_JOIN_SPREADS,
            KEY_HIDE_TAGS, KEY_PAIR_VARIANTS, KEY_COVER_FRONTS, KEY_SAVER_COVERS, KEY_SAVER_READ_AHEAD, KEY_SAVER_SCANS, KEY_SAVER_AI, KEY_COMPACT_IN_PLACE,
            KEY_SUGGEST_REPACK, KEY_EMBED_METADATA, KEY_AI, KEY_AI_DOT, KEY_AI_PACE_WARN, KEY_SIMILAR_SHARES, KEY_METERED_WARN, KEY_METERED_NONE,
            KEY_SCREEN_BRIGHTNESS_AUTO
        ) + TABS.flatMap { listOf(viewKey(it, VIEW_GRID), sortKey(it, SORT_FOLDERS_FIRST)) }

        private val INT_KEYS = setOf(
            KEY_SPACING, KEY_RING_UP, KEY_RING_DOWN, KEY_SHARPEN, KEY_TALL_THRESHOLD, KEY_TAP_ZONE_WIDTH, KEY_ADJUST_BRIGHTNESS, KEY_ADJUST_CONTRAST, KEY_ADJUST_SATURATION,
            KEY_COVER_SPACING, KEY_UPSCALE_QUALITY, KEY_UPSCALE_EFFORT, KEY_AI_UPSCALE_ABOVE, KEY_AI_CLEANUP_ABOVE, KEY_SCREEN_BRIGHTNESS
        ) + TABS.flatMap { listOf(viewKey(it, VIEW_COLUMNS), viewKey(it, VIEW_ROWS)) }

        private val STRING_KEYS = setOf(
            KEY_THEME, KEY_THEME_PRESET, KEY_THEME_CUSTOMS, KEY_THEME_BACKGROUNDS, KEY_UI_FONT, KEY_LOCALE, KEY_CHARSET, KEY_READING_DIR, KEY_PAGE_MODE, KEY_PAGED_DIR, KEY_FIT, KEY_FILTER,
            KEY_RESUME_MODE, KEY_PREV_CHAPTER_BACKS, KEY_TWO_PAGE, KEY_TAP_ZONE_LAYOUT, KEY_COVER_SHAPE, KEY_THUMB_FIT, KEY_CROP_ANCHOR, KEY_DEVICE_NAME, KEY_SURROUND,
            KEY_PINCH_PEEK, KEY_TITLE_DISPLAY, KEY_FAB_TAP, KEY_RING_OPTIONS, KEY_PRELOAD, KEY_AUTO_SPEED, KEY_SCALE_PAGES, KEY_SCALE_ZOOM, KEY_SCALE_THUMBS,
            KEY_STARTUP_TAB, KEY_STARTUP_LOCATION, KEY_STARTUP_PATH, KEY_STARTUP_LIBRARY, KEY_STARTUP_RESUME, KEY_OUTPUT_LOCATION, KEY_LOCATION_STARTS,
            KEY_TOOLBAR_BUTTONS, KEY_SEARCH_SITES, KEY_SEARCH_OPEN, KEY_DROP, KEY_MORE_ACTIONS, KEY_PAGE_ACTIONS, KEY_FAB_ONE, KEY_FAB_MANY, KEY_HANDED, KEY_SPREADS,
            KEY_WIDE_PAGES, KEY_INSERTED_PAGES, KEY_AI_SUGGEST, KEY_NETWORK_CACHE, KEY_NETWORK_TIMEOUT, KEY_METERED_SKIP, KEY_SLOW_SKIP, KEY_METERED_WARN_MB,
            KEY_METERED_START, KEY_MODEL_ASK
        ) + ChainKind.entries.flatMap { kind -> AiStep.entries.map { aiKey(it, kind) } + fallbackKey(kind) } +
            TABS.flatMap { listOf(viewKey(it, VIEW_DENSITY), viewKey(it, VIEW_DETAIL), sortKey(it, SORT_BY), sortKey(it, SORT_THEN)) }

        /** The settings a backup holds, each of one type. */
        internal val KNOWN_KEYS = STRING_KEYS + BOOLEAN_KEYS + INT_KEYS

        /** True when [key] is a setting in backups and [value] of the type it is stored as. */
        private fun fits(key: String, value: Any?): Boolean = when (value) {
            is String -> key in STRING_KEYS
            is Boolean -> key in BOOLEAN_KEYS
            is Int -> key in INT_KEYS
            else -> false
        }

        /** Puts each of [values] into [e]: a string, boolean or int is written, null removes its key, other types are ignored. */
        internal fun write(e: SharedPreferences.Editor, values: Map<String, Any?>) {
            for ((k, v) in values) {
                when (v) {
                    is String -> e.putString(k, v)
                    is Boolean -> e.putBoolean(k, v)
                    is Int -> e.putInt(k, v)
                    null -> e.remove(k)
                }
            }
        }
    }
}
