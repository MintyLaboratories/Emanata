package minty.emanata.data

import org.json.JSONObject

/**
 * How the reader lays pages out: the layout [mode] (paged or continuous), the reading
 * direction [dir] (left to right, right to left or top to bottom), [fit], [twoPage],
 * [autoCrop], the page gap [spacing] in dp and how [spreads] in one file show. Only top
 * to bottom reads as one continuous column, so picking continuous or a left or right
 * direction changes the other to match ([withMode], [withDir]); [pagedDir] is the direction
 * continuous took over from, null where that was top to bottom.
 */
data class ReaderLayout(
    val mode: String = MODE_PAGED,
    val dir: String = DIR_LTR,
    val fit: String = "screen",
    val twoPage: TwoPage = TwoPage.OFF,
    val autoCrop: Boolean = false,
    val spacing: Int = 0,
    val spreads: SpreadDisplay = SpreadDisplay.MERGE,
    val pagedDir: String? = null
) {
    /** This layout with [mode] picked: continuous reads top to bottom, paged in the direction from before continuous. */
    fun withMode(mode: String): ReaderLayout = when (mode) {
        this.mode -> this
        MODE_CONTINUOUS -> copy(mode = mode, dir = DIR_TTB, pagedDir = dir.takeIf { it != DIR_TTB })
        else -> copy(mode = mode, dir = pagedDir ?: dir, pagedDir = null)
    }

    /** This layout with [dir] picked: left or right pages. */
    fun withDir(dir: String): ReaderLayout =
        if (dir == this.dir) this else copy(mode = if (dir == DIR_TTB) mode else MODE_PAGED, dir = dir, pagedDir = null)

    companion object {
        const val MODE_PAGED = "paged"
        const val MODE_CONTINUOUS = "continuous"
        val MODES = listOf(MODE_PAGED, MODE_CONTINUOUS)

        const val DIR_LTR = "ltr"
        const val DIR_RTL = "rtl"
        const val DIR_TTB = "ttb"
        val DIRS = listOf(DIR_LTR, DIR_RTL, DIR_TTB)

        /** [value] when it names a mode, else paged. */
        fun modeOf(value: String?): String = value?.takeIf { it in MODES } ?: MODE_PAGED

        const val FIT_SCREEN = "screen"
        val FITS = listOf(FIT_SCREEN, "width", "height", "stretch")

        /** [value] when it names a fit, else the whole page on the screen. */
        fun fitOf(value: String?): String = value?.takeIf { it in FITS } ?: FIT_SCREEN

        /** [value] when it names a direction, else left to right. */
        fun dirOf(value: String?): String = value?.takeIf { it in DIRS } ?: DIR_LTR

        /**
         * The mode a book shows in: continuous only when it reads top to bottom, and then
         * also when [sliced] (detected slices of one tall strip) though [mode] is paged.
         */
        fun shownMode(mode: String, dir: String, sliced: Boolean = false): String = when {
            dir != DIR_TTB -> MODE_PAGED
            sliced -> MODE_CONTINUOUS
            else -> modeOf(mode)
        }

        /** The global defaults in [p]. */
        fun of(p: Prefs) = ReaderLayout(p.pageMode, p.readingDir, p.fit, p.twoPage, p.autoCrop, p.pageSpacing, p.spreads, p.pagedDir)
    }
}

/**
 * What the reader keeps for one folder: its reading direction alone ([Direction], set by
 * choosing one), or its whole layout ([Frozen], "Apply to: This folder").
 */
sealed class FolderLayout {
    abstract val dir: String

    /** True when the folder decides the direction; false leaves it to detection and the defaults. */
    abstract val dirChosen: Boolean

    /** The direction from before continuous was picked here ([ReaderLayout.pagedDir]). */
    abstract val pagedDir: String?

    /** True when detection and the defaults don't turn the folder's books: a direction is chosen, or continuous, which reads top to bottom. */
    abstract val dirSettled: Boolean

    /** The layout a book in the folder shows, given the global [defaults]. */
    abstract fun over(defaults: ReaderLayout): ReaderLayout

    /** This layout with [mode] picked for the folder's books, as [ReaderLayout.withMode]. */
    abstract fun withMode(mode: String): FolderLayout

    /** This layout while the default mode is [defaultMode]. */
    open fun under(defaultMode: String): FolderLayout = this

    /** The chosen direction [dir] alone; with a [pagedDir], top to bottom only while the default mode is continuous ([under]). */
    data class Direction(override val dir: String, override val pagedDir: String? = null) : FolderLayout() {
        override val dirChosen: Boolean get() = true
        override val dirSettled: Boolean get() = true

        override fun over(defaults: ReaderLayout) = under(defaults.mode).let { defaults.copy(dir = it.dir, pagedDir = it.pagedDir) }

        override fun withMode(mode: String): Direction = when {
            mode != ReaderLayout.MODE_CONTINUOUS -> Direction(pagedDir ?: dir)
            dir == ReaderLayout.DIR_TTB -> this
            else -> Direction(ReaderLayout.DIR_TTB, pagedDir = dir)
        }

        override fun under(defaultMode: String): Direction = if (defaultMode == ReaderLayout.MODE_CONTINUOUS) this else withMode(defaultMode)
    }

    /** The whole [layout]; its direction only while [dirChosen], else the default one, which detection may replace unless continuous. */
    data class Frozen(val layout: ReaderLayout, override val dirChosen: Boolean = true) : FolderLayout() {
        override val dir: String get() = layout.dir
        override val pagedDir: String? get() = layout.pagedDir
        override val dirSettled: Boolean get() = dirChosen || layout.mode == ReaderLayout.MODE_CONTINUOUS

        override fun over(defaults: ReaderLayout) = if (dirSettled) layout else layout.copy(dir = defaults.pagedDir ?: defaults.dir)

        override fun withMode(mode: String) = copy(layout = layout.withMode(mode))

        /** What "Apply to: All books" leaves the folder: its direction when chosen, else nothing. */
        fun thawed(): FolderLayout? = if (dirChosen) Direction(dir, pagedDir) else null
    }

    fun encode(): JSONObject = when (this) {
        is Direction -> JSONObject().put(DIR, dir)
        is Frozen -> JSONObject().put(ALL, true).put(MODE, layout.mode).put(DIR, layout.dir).put(FIT, layout.fit)
            .put(TWO, layout.twoPage.key).put(CROP, layout.autoCrop).put(GAP, layout.spacing).put(SPREADS, layout.spreads.key)
            .apply { if (!dirChosen) put(CHOSEN, false) }
    }.putOpt(PAGED_DIR, pagedDir)

    companion object {
        private const val ALL = "all"
        private const val MODE = "mode"
        private const val DIR = "dir"
        private const val FIT = "fit"
        private const val TWO = "two"
        private const val CROP = "crop"
        private const val GAP = "gap"
        private const val SPREADS = "spreads"
        private const val CHOSEN = "chosen"
        private const val PAGED_DIR = "pagedDir"

        /** [o] read back; odd values fall back to the defaults. */
        fun decode(o: JSONObject): FolderLayout {
            val dir = ReaderLayout.dirOf(o.optString(DIR))
            val paged = o.optString(PAGED_DIR).takeIf { it in ReaderLayout.DIRS && dir == ReaderLayout.DIR_TTB }
            if (!o.has(ALL)) return Direction(dir, paged)
            // Stored continuous, a left or right direction reads as the one from before.
            return Frozen(
                ReaderLayout(
                    dir = paged ?: dir,
                    fit = ReaderLayout.fitOf(o.optString(FIT)),
                    twoPage = TwoPage.of(o.optString(TWO)),
                    autoCrop = o.optBoolean(CROP),
                    spacing = o.optInt(GAP).coerceIn(0, Prefs.PAGE_SPACING_MAX),
                    spreads = SpreadDisplay.of(o.optString(SPREADS))
                ).withMode(ReaderLayout.modeOf(o.optString(MODE))),
                dirChosen = o.optBoolean(CHOSEN, true)
            )
        }
    }
}
