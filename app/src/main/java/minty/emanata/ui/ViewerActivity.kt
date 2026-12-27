package minty.emanata.ui

import android.annotation.SuppressLint
import android.app.Dialog
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.SystemClock
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextPaint
import android.text.style.StyleSpan
import android.util.TypedValue
import android.view.Choreographer
import android.view.Gravity
import android.view.KeyEvent
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.VisibleForTesting
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.Toolbar
import androidx.appcompat.widget.TooltipCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.doOnLayout
import androidx.core.widget.NestedScrollView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.chip.ChipGroup
import com.google.android.material.color.MaterialColors
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.sidesheet.SideSheetDialog
import com.google.android.material.slider.Slider
import minty.emanata.R
import minty.emanata.ai.AiChain
import minty.emanata.ai.AiLoad
import minty.emanata.ai.AiModel
import minty.emanata.ai.AiPicks
import minty.emanata.ai.AiStep
import minty.emanata.ai.AiSuggestion
import minty.emanata.ai.BookShape
import minty.emanata.ai.ChainKind
import minty.emanata.ai.DownloadFailure
import minty.emanata.ai.DownloadState
import minty.emanata.ai.Downloads
import minty.emanata.ai.FileSet
import minty.emanata.ai.ModelDownloads
import minty.emanata.ai.ModelNames
import minty.emanata.ai.ModelStore
import minty.emanata.ai.Models
import minty.emanata.ai.PageClass
import minty.emanata.ai.PageEnhancer
import minty.emanata.ai.PageTimes
import minty.emanata.ai.ReaderAi
import minty.emanata.compact.OutputMarks
import minty.emanata.data.AiSuggest
import minty.emanata.data.AskedWrites
import minty.emanata.data.BookFactsCache
import minty.emanata.data.BookId
import minty.emanata.data.BookIds
import minty.emanata.data.BookRef
import minty.emanata.data.Bookmark
import minty.emanata.data.CopyMatch
import minty.emanata.data.CoverFront
import minty.emanata.data.CoverText
import minty.emanata.data.DropDoes
import minty.emanata.data.EntryType
import minty.emanata.data.Crumbs
import minty.emanata.data.FolderLayout
import minty.emanata.data.FolderReads
import minty.emanata.data.HistoryItem
import minty.emanata.data.InsertedPages
import minty.emanata.data.Library
import minty.emanata.data.Likeness
import minty.emanata.data.LikenessStore
import minty.emanata.data.OpenBooks
import minty.emanata.data.PageAction
import minty.emanata.data.Prefs
import minty.emanata.data.ResumeMode
import minty.emanata.data.ReaderLayout
import minty.emanata.data.ReaderSettings
import minty.emanata.data.RemovalNotices
import minty.emanata.data.ScreenBrightness
import minty.emanata.data.SearchSite
import minty.emanata.data.SettingsRepository
import minty.emanata.data.Thrift
import minty.emanata.data.SpreadDisplay
import minty.emanata.data.SpreadOverrides
import minty.emanata.data.StorageAccess
import minty.emanata.data.StorageRoot
import minty.emanata.data.StorageRoots
import minty.emanata.data.Surround
import minty.emanata.meta.ComicBookInfo
import minty.emanata.meta.EmbeddedSeed
import minty.emanata.net.NetPolicy
import minty.emanata.net.NetRules
import minty.emanata.net.NetWork
import minty.emanata.net.RemoteCache
import minty.emanata.net.RemoteException
import minty.emanata.net.RemoteFile
import minty.emanata.net.Remotes
import minty.emanata.data.TwoPage
import minty.emanata.data.WidePages
import minty.emanata.data.Thumbs
import minty.emanata.reader.Adjustments
import minty.emanata.reader.ArchiveKind
import minty.emanata.reader.AutoScroll
import minty.emanata.reader.AutoScrollClock
import minty.emanata.reader.AutoScrollIdle
import minty.emanata.reader.BookDirection
import minty.emanata.reader.BookFactsReader
import minty.emanata.reader.Calibrator
import minty.emanata.reader.Chapter
import minty.emanata.reader.Chapters
import minty.emanata.reader.ComicInfo
import minty.emanata.reader.Decoders
import minty.emanata.reader.DirectionDetection
import minty.emanata.reader.Filters
import minty.emanata.reader.Fit
import minty.emanata.reader.Half
import minty.emanata.reader.HiddenPages
import minty.emanata.reader.HidingSource
import minty.emanata.reader.NameCharset
import minty.emanata.reader.NestedArchives
import minty.emanata.reader.PageFormat
import minty.emanata.reader.PageMoves
import minty.emanata.reader.PageMarks
import minty.emanata.reader.PageSeams
import minty.emanata.reader.PageSource
import minty.emanata.reader.PageSizes
import minty.emanata.reader.PageSources
import minty.emanata.reader.PreviewStore
import minty.emanata.reader.Slices
import minty.emanata.reader.SolidArchives
import minty.emanata.reader.Spreads
import minty.emanata.reader.StoredPages
import minty.emanata.reader.TallPages
import minty.emanata.reader.TapZones
import minty.emanata.reader.Target
import minty.emanata.util.AppDispatchers
import minty.emanata.util.Collect
import minty.emanata.util.FileUtils
import minty.emanata.util.Formats
import minty.emanata.util.HiddenNames
import minty.emanata.util.NaturalOrder
import minty.emanata.util.ReadProbes
import minty.emanata.util.Traces
import minty.emanata.util.listed
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.BitSet
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.stream.Collectors
import kotlin.reflect.KMutableProperty0
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * The reader.
 *
 * Pages are laid out paged (swiped sideways, or up when reading top to bottom) or in
 * one continuous column (top to bottom only), and every
 * reader option (layout, fit, filter, spacing, direction, two-page, night filter,
 * keep-on, fullscreen) is read from and written back to [Prefs], so the choices
 * survive chapter changes and app restarts. Color adjustments are per book, in
 * [Library], falling back to the defaults in [Prefs]. Changes made elsewhere,
 * such as in the settings screen, apply live through [SettingsRepository].
 */
class ViewerActivity : ThemedActivity(), Calibrator.Reading, LargeBookWarning.Host {

    private lateinit var prefs: Prefs
    private lateinit var library: Library
    private lateinit var settings: SettingsRepository

    /** Image processing of the pages shown ([PageAdapter.reading]); its models stay open until the reader closes. */
    private lateinit var readerAi: ReaderAi

    /** The global settings last applied; changes are diffed against it. */
    private lateinit var applied: ReaderSettings

    /** Pages the adapter decodes ahead ([pagesAhead] as it was built). */
    private var shownAhead = 0

    /** The [Library.generation] the open book's own settings were read in. */
    private var libraryGeneration = Library.generation

    /** What the open book's pages were left out and ordered by as it opened ([orderOf]). */
    private var openedOrder: Pair<Set<Int>, String?>? = null

    /** The open book's own AI picks and its folder's, as its pages go by them ([aiBooks]). */
    private var aiKept: Pair<AiPicks?, AiPicks?>? = null

    private lateinit var pager: ViewPager2
    private lateinit var vertical: RecyclerView
    private lateinit var toolbar: Toolbar
    private lateinit var bottomBar: LinearLayout
    private lateinit var seek: SeekBar
    private lateinit var pageText: TextView
    private lateinit var chapterText: TextView
    private lateinit var nightOverlay: View
    private lateinit var autoProgress: View

    /** Auto-scroll's controls, shown with the bars while it is on. */
    private lateinit var autoChip: LinearLayout
    private lateinit var autoSpeedText: TextView
    private lateinit var autoPlay: ImageButton

    /** The size of the speed's text and of a line of it as laid out in full, in px; beside the buttons it may show smaller ([showAutoSpeed]). */
    private var autoSpeedSize = 0f
    private var autoSpeedLine = 0

    /** The room for the speed beside the chip's buttons, in px, in a window too low for it above them; 0 when it shows there. */
    private var autoSpeedBeside = 0

    /** The processing indicator ([AiDot]). */
    private lateinit var aiDot: AiDot
    private lateinit var progress: android.widget.ProgressBar

    /** Jobs besides opening a book that show [progress] until they end ([holdProgress]). */
    private var progressHolds = 0

    /** True from when a book starts to open until its pages are known, with [progress] shown. */
    private var opening = false

    /** What fills the area around the pages. */
    private lateinit var surround: ReaderSurround

    /** [progress]'s own tint, on a dark surround. */
    private var spinnerTint: ColorStateList? = null

    /** How much of a book on a share is fetched, below [progress]. */
    private lateinit var fetched: TextView

    /** "Waiting for network location…", while a book on a share or its page on screen shows nothing ([updateShareWait]). */
    private lateinit var shareWait: View

    /** [shareWait]'s spinner, hidden while [progress] spins. */
    private lateinit var shareWaitSpinner: View

    /**
     * The reader's own requests to shares, opening books and reading their pages; [shareWait]
     * heeds only these. Scans of the open book count too: a page shown reads through the same
     * channel, which waits for a scan's read to finish.
     */
    private val asker = Remotes.Asker()
    private lateinit var endCard: View
    private lateinit var endSubtitle: TextView
    private lateinit var endNext: View
    private lateinit var endPrev: View
    private lateinit var btnPrevChapter: ImageButton
    private lateinit var btnNextChapter: ImageButton
    private lateinit var hint: TextView

    /** The bar with buttons: AI can't keep up ([aiSampled]), a model suggested ([showSuggestion]). */
    internal lateinit var note: ReaderNote
        private set
    private lateinit var noteView: View
    private lateinit var seekScrim: View
    private lateinit var seekPanel: RecyclerView
    private lateinit var brightnessPill: View
    private lateinit var brightnessText: TextView
    private lateinit var brightnessBar: LinearProgressIndicator

    /** Counts "previous page" actions on the first page, toward the previous chapter. */
    private val repeatedBack = RepeatedBack()

    /** The seek bar's preview strip of the open book, kept between openings ([openSeekPanel]); null until first opened. */
    private var seekPreviews: SeekPreviewAdapter? = null

    /** Tells a tap-and-hold on the seek bar from a drag. */
    private lateinit var seekHold: SeekHold

    /** True from a hold opening the strip until that touch lifts: the seek bar sees no more of it. */
    private var seekHeld = false

    /** A touch's down on the seek bar's thumb, kept from the seek bar until the touch moves or lifts before the hold. */
    private var seekDown: MotionEvent? = null

    /** True once the open preview strip is scrolled by hand: it is no longer centered for the reader. */
    private var seekPanelScrolled = false

    /** Back closes the preview strip while it is open. */
    private val seekBack = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = closeSeekPanel()
    }

    /** The page [repeatedBack] is counting on; another page starts the count over. */
    private var backPage = -1

    private var source: PageSource? = null
    private var adapter: PageAdapter? = null

    /** The pages' adapter, for tests. */
    internal val pageAdapter: PageAdapter? get() = adapter

    /** The book open; a rebuild leaves it alone meanwhile ([OpenBooks]). */
    private var file: File? = null
        set(value) {
            val was = field?.absolutePath
            val now = value?.absolutePath
            if (now != was) {
                was?.let(OpenBooks::closed)
                now?.let(OpenBooks::opened)
            }
            field = value
        }

    /** The open book's [BookId], as known when it began to open, then as found; null while unknown or unreadable. */
    private var bookId: BookId? = null

    /** Takes the open book's likeness and offers a book it may be a copy of ([noteLikeness]). */
    private var likenessJob: Job? = null

    /** Asks for what follows a catalog's book ([listOn]). */
    private var listOnJob: Job? = null

    /** The open book as the library keeps it ([keptPath]); null while its ID is unknown. */
    private fun book(): BookRef? = bookId?.let { id -> file?.let { BookRef(id, keptPath(id, it)) } }

    /** [book], or null, saying nothing can be kept for it, while its ID is unknown. */
    private fun keptBook(): BookRef? = book() ?: run {
        if (file != null) toast(R.string.book_id_unknown)
        null
    }

    /**
     * The next chapter, opened ahead so a continuous reader rolls
     * straight into it instead of stopping at the chapter's end. While it is
     * pending it is simply appended to the strip ([stripAheadFile] tracks the
     * chapter it belongs to, since [file] still points at the one being read).
     */
    private var stripAhead: PageSource? = null
    private var stripAheadFile: File? = null

    /** Tells whether the file of the chapter opened or being opened ahead is still the one opened. */
    private var stripAheadWatch: OpenBooks.Watch? = null

    /** [stripAheadFile]'s [BookId], found as it opened; null when unreadable. */
    private var stripAheadId: BookId? = null
    private var stripAheadJob: Job? = null

    /** True between spotting a chapter boundary, or one scrolled off, and running the posted roll-on or trim. */
    private var stripRollPending = false

    /** How many items of the chapter read before the open one the strip still holds above it, as they were on screen on rolling on; always 0 in paged reading. */
    private var stripBase = 0

    /** Sibling chapters (openable files in the same folder), natural-ordered. */
    private var chapters: List<File> = emptyList()

    /** Chapters inside the open book (its folders or inner archives), for the chapter drawer. */
    private var bookChapters: List<Chapter> = emptyList()

    /** Current page index (always a real page, never a spread index). */
    private var currentIndex = 0

    /** The item on screen in paged reading: a page, a pair, or one half of a page. */
    private var currentItem = 0

    /** The page read or gone to, while a screen shows it with another: a layout that parts them comes back to it. -1 for none. */
    private var pairedPage = -1

    /** The page to show by its second half, now or once found to be split in two, until the reader leaves it; -1 for none. */
    private var secondHalfOf = -1

    /** How items map to pages on screen ([buildLayout]). */
    private var layout = PageLayout(spread = false)

    /** The open book's page names and sizes, null where unknown; what the spread engine reads. */
    private var pageNames: List<String?> = emptyList()

    /** Where the open book's page sizes and seams are stored, as [pageNames] counts its pages. */
    private var pageStore: StoredPages? = null
    private var pageSizes: Array<IntArray?> = emptyArray()

    /** What the open book's ComicInfo says of its pages ([PageMarks.read]). */
    private var pageMarks: List<Spreads.Mark?> = emptyList()

    /** What the spread engine found in the open book's pages; null until the book is open. */
    private var analysis: Spreads.Analysis? = null

    /** What auto-crop found on the open book's pages, for pairs to share; kept across adapters. */
    private var pageBounds = PageBounds()

    /** Reads the open book's missing page sizes in the background ([scanSizes]). */
    private var sizesJob: Job? = null

    /** The sizes the last [scanSizes] read, and of which source: kept when it stops early. */
    private var sizesFound: Pair<PageSource, Array<IntArray?>>? = null

    /** Lays the book out again with the sizes pages left as they loaded ([learnSize]); [learnRound] numbers its rounds. */
    private var learnJob: Job? = null

    /** True while [learnJob] gathers sizes: one learned meanwhile is its too. */
    private var learnGathers = false
    private var learnRound = 0

    /** True when the open book's seams never pair, merge or join its pages, nor are checked for that. */
    private var ignoreSeams = false

    /** The open book's own "First page alone" ([Library.firstPageAlone]); null when it follows the setting. */
    private var ownFirstAlone: Boolean? = null

    /** The open book's own spread choices ("Show alone", "Pair with next"), counted in pages shown. */
    private var spreadChoices = SpreadOverrides()

    /** The seams between the open book's pages checked so far, and the job checking more ([checkSeams]). */
    private var pageSeams = PageSeams.Found(0)
    private var seamsJob: Job? = null

    /** The seams whose pages could not be read when checked (a share gone): tried again when the reader decodes both pages, or the book is next opened. */
    private val seamsMissed = HashSet<Int>()

    /** The seams the layout reads: [pageSeams] as they were when last shown ([relayout]). */
    private var shownSeams = PageSeams.Found(0)

    /** True until the reader turns a page of the book just opened: until then seams may re-pair the page on screen. */
    private var seamsSettling = true

    /**
     * Pages of the open book the reader has had on screen, in this and earlier sessions
     * ([StoredPages.readSeen]): a lone seam match near one may settle its run.
     */
    private val visitedPages = BitSet()

    /** [visitedPages] counted when last stored, and the job storing them a while after the last new one ([visit]). */
    private var storedVisits = 0
    private var visitsJob: Job? = null

    /** True once the open book's seams count ([seamsUsed]), or it has seams or pages seen stored: only then are pages seen stored. */
    private var keepVisits = false

    /** [visitedPages] counted when the layout was last made from them. */
    private var shownVisits = 0

    /** True when page sizes changed since the layout was made ([relayout]). */
    private var layoutStale = false

    /** The page the open book first showed, -1 until it shows. */
    private var openedPage = -1

    /** Holds the screen in landscape while a wide page shows whole ("Change orientation"). */
    private val spreadRotation = SpreadRotation()

    /** Locks the screen while a wide page shows turned to fill it ("Rotate image"). */
    private val imageTurn = ImageTurn()

    /** True from a swipe's first move until the pager comes to rest. */
    private var swiping = false

    /** True when [updateSpreadRotation] waits for a swipe to come to rest. */
    private var rotationAfterSwipe = false

    /** Tells [spreadRotation] when the sensor knows the way up; made when first needed ([upright]). */
    private var uprightWatch: UprightWatch? = null

    /** True between [onStart] and [onStop]. */
    private var started = false

    /** The layout on screen: [chosenMode], unless the direction pages or detected slices run on ([shownMode]). */
    private var mode = MODE_PAGED

    /** The layout the settings or the folder chose, kept as the default while the direction overrides it. */
    private var chosenMode = MODE_PAGED

    /** True once a layout is picked for the open book, so detected slices no longer make it continuous. */
    private var layoutPicked = false

    /** True once continuous is picked for the open book, or Auto while it shows so, until paged or a left or right direction is: what its contents tell no longer turns it ([keepPickedStrip]). */
    private var stripPicked = false
    private var twoPage = TwoPage.OFF

    /** Whether the adapter on screen pairs pages; [useSpread] says whether it should. */
    private var spread = false

    /** Whether the adapter on screen auto-crops; [cropOn] says whether it should. */
    private var shownCrop = false
    private var readingDir = "ltr"
    private var filter = Filters.NONE
    private var adjustments = Adjustments.NEUTRAL

    /** True when the open book has adjustments of its own rather than the defaults. */
    private var ownAdjustments = false

    /** True when [adjustments] changed since they were last stored. */
    private var adjustmentsDirty = false
    private var spacingDp = 0
    private var nightFilter = false
    private var keepOn = false
    private var brightness = ScreenBrightness()

    /** True while a finger drags the brightness, on a page view a new layout would take away. */
    private var brightnessDragged = false

    /** True when a direction found during a brightness drag waits for its end to show. */
    private var detectionWaits = false

    /** True when [brightness] changed since it was last stored. */
    private var brightnessDirty = false
    private var barsVisible = true
    private var fit = "screen"
    private var autoCrop = false
    private var spreadDisplay = SpreadDisplay.MERGE

    /**
     * What the open book's folder keeps of the layout, or the book itself ([layoutOwn]); null when
     * it follows the defaults. Set on the main thread; also read by direction detection off it.
     */
    @Volatile
    private var folderLayout: FolderLayout? = null

    /** True while [folderLayout] is the open book's own, from a folder packed into it: kept for the book, not its folder. */
    private var layoutOwn = false

    /** The direction the open book's contents suggest, when "Detect reading direction" looked. */
    private var detection: DirectionDetection.Detected? = null

    /** The direction found for the open book too late to turn it ([detectAfterOpen]): its next open reads in it. */
    private var detectionNext: DirectionDetection.Detected? = null

    /** True while [readingDir] is [detection]'s rather than a setting's. */
    private var detectedActive = false

    /** The folder and detection last noted on open, so each folder's note shows once. */
    private var notedDetection: Pair<String?, DirectionDetection.Detected>? = null

    /** The storage roots when the book was opened, to tell when its drive is pulled out. */
    internal var bookRoots: List<StorageRoot> = emptyList()

    private val storageWatcher = StorageWatcher(this) { checkStorage() }

    /** The dialog last opened that holds pages by the numbers they had then; closed with the book ([closeSource]). */
    private var pageDialog: Dialog? = null

    /** The reader settings sheet's content while it is open. */
    private var sheet: View? = null

    /** The reader settings sheet while it is open. */
    private var sheetDialog: BottomSheetDialog? = null
    private var sheetBrightness: BrightnessControl? = null

    /** Shows the open book's [adjustments] on the sheet. */
    private var sheetAdjustments: (() -> Unit)? = null

    /** True while [syncSheet] sets the sheet's controls, so their listeners stay quiet. */
    private var syncingSheet = false

    private var openJob: Job? = null

    /** The file name charset the open book was read in ([NameCharset.forBook]); null before it opens. */
    private var openedCharset: String? = null

    /**
     * Book page [page] of [path], by its [second] half where split in two, read in [charset], for the next open of [path]
     * to land on ([reopen], [onCreate]); hidden by then, the page [beside] it on the screen instead (-1 for none).
     */
    private class Carry(val path: String, val page: Int, val charset: String?, val second: Boolean, val beside: Int)

    /** Where [reopen] or a recreated reader asked the book to open again, until an open of it lands there. */
    private var carry: Carry? = null

    /** The page picked in the Pages grid while the book was still opening, which it then opens at; -1 for none. */
    private var pickedPage = -1

    /** Gathers Book info's facts; a tap while it runs is ignored. */
    private var bookInfoJob: Job? = null

    /** The open book's ComicInfo once Book info has read it, with the source it came from. */
    private var bookComicInfo: Pair<PageSource, ComicInfo?>? = null

    /** What the open book's ComicInfo says of manga, with the source it came from ([readMarked]); null until read. */
    private var bookMarked: Pair<PageSource, ComicInfo.Manga?>? = null

    /** Reads what the open book's ComicInfo says of manga ([readMarked]). */
    private var markedJob: Job? = null

    /** What the ComicInfo of the chapter laid in behind this one says of manga; null when unread or none. */
    private var stripAheadMarked: ComicInfo.Manga? = null

    /** How the chapter laid in behind this one opens by itself; null while none is. */
    private var stripAheadWay: OwnWay? = null

    /** Finishes the open book's direction detection after it shows ([detectAfterOpen]). */
    private var lateDetectionJob: Job? = null

    /**
     * Top to bottom when the open book's pages are slices of one strip ([Slices]), found on
     * open or after it ([detectSlicesLater]). It outranks [detection], and shows them in one
     * continuous column, also in a folder set to top to bottom.
     */
    private var slices: DirectionDetection.Detected? = null

    /** True once the open book's pages were checked for slices, or are being. */
    private var slicesChecked = false

    /**
     * True while the open book reads as one continuous strip top to bottom because its pages
     * are mostly tall and the reader said so ([askTallStrip]), unless its folder keeps a
     * layout or direction.
     */
    private var tallStrip = false

    /** True once the open book was judged for tall pages, or its answer was kept: it is asked at most once. */
    private var tallJudged = false

    /** The open book's tall pages ([TallPages]), by index, as its known sizes tell; paged reading shows them at fit width. */
    private var tallPages: Set<Int> = emptySet()

    /** Reads the sizes of images beside a loose image, to judge its folder ([judgeTall]). */
    private var tallJob: Job? = null

    /** The question whether to read the open book as a strip, while it shows. */
    private var tallAsk: AlertDialog? = null

    /** Checks whether the open book is a solid archive worth repacking ([offerRepack]). */
    private var repackJob: Job? = null

    /** The offer to repack the open book as CBZ, while it shows. */
    private var repackAsk: AlertDialog? = null

    /** Checks the open book's seams, or sizes not known on open, for slices after it shows. */
    private var slicesJob: Job? = null

    /**
     * True once nothing opening the book started still runs: the open, what it left for
     * later, and page decodes. Tests wait for it so no late result lands mid-run.
     */
    internal fun openSettled(): Boolean =
        listOf(openJob, stripAheadJob, listOnJob, lateDetectionJob, likenessJob, tallJob, repackJob, slicesJob, sizesJob, seamsJob, learnJob, bookInfoJob, markedJob, suggestJob).none { it?.isActive == true } &&
            adapter?.decoding != true

    /** True while the open book's scans (sizes, seams, slices) or a page decode run; for benchmarks. */
    internal val busy: Boolean
        get() = sizesJob?.isActive == true || seamsJob?.isActive == true || slicesJob?.isActive == true || adapter?.decoding == true

    /**
     * True once a page of the open book showed: scans of its sizes and seams wait until then
     * ([startScans]), so they never compete with the first page's read and decode.
     */
    private var scansReleased = false

    /** [scansReleased], for tests. */
    internal val scansStarted: Boolean get() = scansReleased

    /** Starts the open book's scans should no page show within [SCAN_HOLD_MS]. */
    private val releaseScans = Runnable { startScans() }

    /** Counts the reader's own direction choices, so a late cover finding never undoes one. */
    private var directionChoices = 0

    /** The library's facts of books, which already hold what their contents tell of direction. */
    private val factsCache by lazy { BookFactsCache(this) }
    private var endDismissed = false

    /** True while the end card shows before a strip's end, as its last page was turned past ([handleAdvance]). */
    private var endAsked = false

    /** True once the strip was scrolled down last, and no page was gone to since: laid out to end there, it is read to its end. */
    private var scrolledDown = false
    private var markedRead = false

    /** Whether the open comic and its folder are favorites, read once per file for the menu. */
    private var favoriteBook = false
    private var favoriteFolder = false

    /** True while the reader stays on the last page it was opened at from the next chapter: not yet read. */
    private var landedAtEnd = false

    // auto-scroll
    private val handler = Handler(Looper.getMainLooper())

    /** True while auto-scroll is on: running, paused ([autoPaused]) or held ([autoHolds], [covered]). */
    private var autoScrolling = false

    /** True while auto-scroll goes on: on, neither paused nor held ([paceAutoScroll]). */
    private var autoRunning = false

    /** Paused by the bars coming back, on the chip, or by hand while it shows; kept while a run is carried into another book. */
    private var autoPaused = false

    /** What holds auto-scroll until it is gone: dialogs, or their facts being gathered, the reader sheet, a drag on the seek bar, the preview strip, the Pages grid. */
    private val autoHolds = HashSet<Any>()

    /** True while another window has the focus: a menu, a dialog, or in a split screen the app beside this one. */
    private var focusLost = false

    /** False while, in a split screen, the app beside this one is the one in use. */
    private var topResumed = true
    private val autoIdle = AutoScrollIdle()

    /** True once a page is turned by hand while auto-scroll stands still: reading, until it goes on. */
    private var autoByHand = false

    /** True while the chip shows, or fades in. */
    private var autoChipShown = false
    private val autoClock = AutoScrollClock()
    private var autoLastFrame = 0L

    /** The delay the next [autoTick] was posted with. */
    private var autoDelay = FRAME_MS

    /** The item whose time [autoClock] counts in paged reading; another one shown starts it over. */
    private var autoPage = -1

    /** Set when a chapter change should carry the running auto-scroll over; the chip stays meanwhile. */
    private var keepAutoScroll = false
        set(keep) {
            field = keep
            syncAutoChip()
        }

    /** The chapter a run of auto-scroll that reached the end is opening, to go on there once it is confirmed; null for none. */
    private var autoScrollInto: String? = null

    // reading statistics for the current session
    private var sessionStart = 0L
    private val seenPages = BitSet()

    /** The open book's pages counted before it was opened again in place ([flushInPlace]). */
    private val countedPages = BitSet()

    /** The book pages on screen as book [id] was let go of to open again in place, its names read in [charset]. */
    private class Counted(val id: BookId?, val charset: String?, val pages: Set<Int>)

    /** What [flushInPlace] counted, until the book is open again ([setup]). */
    private var counted: Counted? = null

    /** The page the crop screen opened from here reads: this reader's own copy, known again after a restore. */
    private var cropSource: File? = null

    /** The dialog asking for the page to go to, and its field. */
    private var jump: Pair<AlertDialog, EditText>? = null

    /** What was typed there before the reader was made again, until its book is open. */
    private var jumpTyped: String? = null

    private val cropLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { deleteCropSource() }

    private val pictures = PictureSaver(this)

    /** True from asking for the Pages grid until it closes. */
    private var pagesOpen = false

    private val pagesLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            pagesOpen = false
            letAutoScroll(PAGES_HOLD)
            if (result.resultCode == RESULT_OK) {
                val page = result.data?.getIntExtra(PagesActivity.EXTRA_RESULT_PAGE, -1) ?: -1
                if (page >= 0) takeOver()
                // A reader rebuilt behind the grid is still opening: the book opens there.
                val book = result.data?.getStringExtra(PagesActivity.EXTRA_RESULT_BOOK)
                when {
                    page < 0 -> Unit
                    source == null -> pickedPage = page
                    // The file was replaced since it opened here: the page is the new one's.
                    book != null && bookId != null && book != bookId?.hex -> {
                        pickedPage = page
                        reopen()
                    }
                    else -> goTo(page)
                }
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        library = Library(this)
        settings = SettingsRepository.get(this)
        readerAi = ReaderAi.of(this)
        followStarted()
        setContentView(R.layout.activity_viewer)
        bindViews()
        applied = settings.readerNow()
        surround = ReaderSurround(this, findViewById(R.id.viewer_root), pager)
        applySurround()
        loadPrefs()
        jumpTyped = savedInstanceState?.getString(STATE_JUMP)
        // A recreated reader (theme or language change, process death) continues at the book
        // page it showed, wherever the hidden pages and name charset stored now put it, turned as it
        // was; one still opening its book opens it as asked.
        spreadRotation.restore(savedInstanceState?.getIntArray(STATE_ROTATION))
        imageTurn.restore(savedInstanceState?.getIntArray(STATE_IMAGE_TURN))
        cropSource = savedInstanceState?.getString(STATE_CROP)?.let(::File)
        savedInstanceState?.getString(STATE_PATH)?.let {
            intent.putExtra(EXTRA_PATH, it)
            if (savedInstanceState.containsKey(STATE_START)) intent.putExtra(EXTRA_PAGE, savedInstanceState.getInt(STATE_START))
            else carry = Carry(it, savedInstanceState.getInt(STATE_BOOK_PAGE), savedInstanceState.getString(STATE_CHARSET), savedInstanceState.getBoolean(STATE_SECOND_HALF), savedInstanceState.getInt(STATE_BESIDE, -1))
        }

        setSupportActionBar(toolbar)
        toolbar.setNavigationOnClickListener { finish() }
        storageWatcher.start()

        // Page-change callbacks are registered once: they outlive adapter swaps.
        pager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageScrollStateChanged(state: Int) {
                if (state == ViewPager2.SCROLL_STATE_DRAGGING) {
                    swiping = true
                    takeOver()
                    // A swipe lands on a tall page as taps and keys do, back at its bottom: set before it slides in.
                    if (mode == MODE_PAGED) adapter?.swipingFrom(pager.currentItem)
                }
                if (state == ViewPager2.SCROLL_STATE_IDLE && mode == MODE_PAGED) {
                    adapter?.settled()
                    // Seams held back while the reader was on their pages may show now.
                    pager.post { relayout() }
                }
                if (state == ViewPager2.SCROLL_STATE_IDLE) {
                    swiping = false
                    if (rotationAfterSwipe) updateSpreadRotation()
                }
            }

            override fun onPageScrolled(position: Int, positionOffset: Float, positionOffsetPixels: Int) = surround.follow()

            override fun onPageSelected(position: Int) {
                if (mode != MODE_PAGED) return
                adapter?.turnedTo(position, back = position < currentItem)
                currentItem = position
                currentIndex = itemToPage(position)
                seek.progress = position
                onPageChanged()
                pageTold = true
            }
        })
        vertical.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(rv: RecyclerView, newState: Int) {
                // Touching the list takes over from auto-scroll.
                if (newState == RecyclerView.SCROLL_STATE_DRAGGING) takeOver()
            }

            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                if (mode == MODE_PAGED) return
                val lm = rv.layoutManager as? LinearLayoutManager ?: return
                if (dy != 0) scrolledDown = dy > 0
                followStrip(lm, dy)
            }
        })

        // The strip tells of no scroll while its items stay the same, however they are laid out anew.
        vertical.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> vertical.post(::stripLaidOut) }

        seekHold = SeekHold(ViewConfiguration.get(this).scaledTouchSlop.toFloat())
        watchSeekHolds()
        onBackPressedDispatcher.addCallback(this, seekBack)

        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, value: Int, fromUser: Boolean) {
                if (fromUser) goToItem(value)
            }

            // The page is updated in onProgressChanged only; auto-scroll would pull against the finger.
            override fun onStartTrackingTouch(sb: SeekBar) = holdAutoScroll(sb)

            override fun onStopTrackingTouch(sb: SeekBar) = letAutoScroll(sb)
        })

        // Neither paged nor strip mode can scroll past their last page, so a swipe in
        // that direction is caught here: with auto next chapter on it rolls on.
        (pager.getChildAt(0) as? RecyclerView)?.addOnItemTouchListener(overSwipeListener)
        vertical.addOnItemTouchListener(overSwipeListener)

        btnPrevChapter = findViewById(R.id.btn_prev_chapter)
        btnNextChapter = findViewById(R.id.btn_next_chapter)
        btnPrevChapter.setOnClickListener { openPrevChapter() }
        btnNextChapter.setOnClickListener { openNextChapter() }
        findViewById<View>(R.id.btn_prev_page).setOnClickListener { turn(-1) }
        findViewById<View>(R.id.btn_next_page).setOnClickListener { turn(1) }
        findViewById<View>(R.id.btn_pages).setOnClickListener { openPages() }

        endPrev.setOnClickListener { openPrevChapter() }
        endNext.setOnClickListener { openNextChapter() }
        findViewById<View>(R.id.end_close).setOnClickListener {
            endDismissed = true
            hideEndCard()
        }

        // Changes made while the reader is stopped (the settings screen sits on top
        // of it) arrive when it starts again. Each start, and each change, is checked
        // against the stored settings, so a change the feed did not bring is not missed.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                settings.reader.collect { applySettings(settings.readerNow()) }
            }
        }
        // A clear or restore may have to wait for earlier writes, and be made only once the reader shows again.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) { AskedWrites.made.collect { followLibrary() } }
        }
        lifecycleScope.launch { OpenBooks.placed.collect(::listAgain) }
        open()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        pickedPage = -1
        stopAutoScroll()
        flushStats()
        saveHistory()
        openJob?.cancel()
        closeSource()
        endDismissed = false
        hideEndCard()
        open()
    }

    /**
     * Opens the current chapter again: at the book page on screen, wherever the hidden pages
     * and name charset stored now put it ([carriedPage]), or while it is still opening, at
     * the page it was asked for. Its history is written once it opens, in the new numbering ([setup]).
     */
    private fun reopen() {
        val src = source
        val path = file?.absolutePath
        if (src != null && path != null) carry = placeIn(src, path)
        stopAutoScroll()
        flushInPlace()
        openJob?.cancel()
        closeSource()
        endDismissed = false
        hideEndCard()
        open()
    }

    /**
     * Reads the open book's file names in [picked] (null: the setting) from now on, and
     * opens it again at the page on screen, wherever the new names put it ([NameCharsetDialog.switch]).
     */
    private fun switchCharset(picked: String?) {
        val book = favoriteFile() ?: return
        val opened = source != null
        stopAutoScroll()
        flushInPlace()
        saveHistory()
        openJob?.cancel()
        closeSource()
        endDismissed = false
        hideEndCard()
        opening = true
        progress.visibility = View.VISIBLE
        openJob = lifecycleScope.launch {
            AskedWrites.make(AskedWrites.Kind.NAME_CHARSET.at(listOf(book.path))) {
                NameCharsetDialog.switch(library, factsCache, book, prefs.charset, picked, cacheDir)
            }
            // The history holds the page that was on screen, moved with the pages.
            if (opened) intent.putExtra(EXTRA_PAGE, bookId?.let { library.pageFor(it) } ?: 0)
            open()
        }
    }

    /**
     * Leaves the book pages [hidden] out of the open book and opens it again at the page
     * on screen; that one hidden, at the one beside it, or the next one shown. Its history and
     * bookmarks follow the new numbering ([Library.setHiddenPages]).
     */
    private fun applyHidden(hidden: Set<Int>) {
        val ref = book() ?: return
        val src = source ?: return
        val path = file?.absolutePath ?: return
        carry = placeIn(src, path)
        // No jump: auto-scroll goes on in the book opened again.
        val scrolling = autoScrolling
        stopAutoScroll()
        keepAutoScroll = scrolling
        flushInPlace()
        saveHistory()
        library.setHiddenPages(ref, hidden, HiddenPages.bookCount(src))
        openJob?.cancel()
        closeSource()
        endDismissed = false
        hideEndCard()
        open()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_JUMP, jump?.takeIf { (dialog, _) -> dialog.isShowing }?.second?.text?.toString() ?: jumpTyped)
        outState.putIntArray(STATE_ROTATION, spreadRotation.save())
        outState.putIntArray(STATE_IMAGE_TURN, imageTurn.save())
        outState.putString(STATE_CROP, cropSource?.path)
        val path = file?.absolutePath ?: return
        val src = source
        outState.putString(STATE_PATH, path)
        // The book page shown, or while the book opens again, the one it was asked to land on.
        val c = if (src != null) {
            placeIn(src, path)
        } else {
            carry?.takeIf { it.path == path }
        }
        if (c == null) {
            // Opening for the first time: as it was asked to.
            outState.putInt(STATE_START, intent.getIntExtra(EXTRA_PAGE, -1))
            return
        }
        outState.putInt(STATE_BOOK_PAGE, c.page)
        outState.putString(STATE_CHARSET, c.charset)
        outState.putBoolean(STATE_SECOND_HALF, c.second)
        outState.putInt(STATE_BESIDE, c.beside)
    }

    /** The place on screen in the open book [src] at [path], for it to open at again. */
    private fun placeIn(src: PageSource, path: String): Carry {
        val second = secondHalfOf == currentIndex || mode == MODE_PAGED && currentItem > pageToItem(currentIndex)
        val read = pageRead().coerceIn(0, src.pageCount - 1)
        val beside = if (mode != MODE_PAGED) null else listOf(layout.firstPage(currentItem), layout.lastPage(currentItem, src.pageCount)).firstOrNull { it != read && it in 0 until src.pageCount }
        return Carry(path, HiddenPages.bookIndex(src, read), openedCharset, second, beside?.let { HiddenPages.bookIndex(src, it) } ?: -1)
    }

    /** The page read: of two on a screen the one come to, which is not always the first ([pairedPage]). */
    private fun pageRead(): Int = if (pairedPage >= 0) pairedPage else currentIndex

    /**
     * Takes in what was done to the library elsewhere (Settings, another window): restored or cleared, the book
     * opens again at the page shown, with its own settings as stored now; favorites changed, the menu shows them
     * so; what the open book or its folder keeps changed, the reader goes by it ([followKept]).
     */
    private fun followLibrary() {
        if (Library.generation != libraryGeneration) {
            libraryGeneration = Library.generation
            readerAi.refresh()
            if (source != null || openJob?.isActive == true) reopen()
        }
        if (source != null) {
            val favorites = favoriteBook to favoriteFolder
            refreshFavorites()
            if ((favoriteBook to favoriteFolder) != favorites) invalidateOptionsMenu()
            followKept()
        }
    }

    /** What book [id]'s pages are left out and ordered by: those hidden by hand, and its own file name charset. */
    private fun orderOf(id: BookId): Pair<Set<Int>, String?> = library.hiddenPages(id) to library.nameCharset(id)

    /**
     * Takes what is kept for the open book and its folder as stored now, where another window changed it: with
     * other pages hidden or in another order the book opens again at the page shown; its layout, whether it reads
     * as a strip, spread choices, adjustments and AI picks show in place.
     */
    private fun followKept() {
        val src = source ?: return
        if (isFinishing) return
        bookId?.let { id ->
            library.countPages(id, HiddenPages.bookCount(src))
            if (openedOrder != orderOf(id)) return reopen()
        }
        val was = folderLayout
        takeKeptLayout()
        val turned = folderLayout != was
        val answered = takeTallStrip()
        if (turned && was?.dirChosen == true && !folderDirection()) redetect() else if (turned || answered) showDetection()
        // While the book's ID is unknown its choices are kept here alone.
        if (bookId != null && takeSpreadChoices()) {
            if (mode == MODE_PAGED) attach()
            syncSheet()
        }
        if (!adjustmentsDirty && bookId?.let { library.adjustmentsFor(it) } != adjustments.takeIf { ownAdjustments }) loadAdjustments()
        if (aiOwn() to aiOfFolder() != aiKept) aiChanged() else syncAiKind()
    }

    /**
     * Takes what the open book keeps of its spreads; true when that is not what it was shown by. A copy another
     * app handed over goes by the pages shown alone or paired ([toggleSpread]), but by no switch of the book's.
     */
    private fun takeSpreadChoices(): Boolean {
        val was = Triple(ignoreSeams, ownFirstAlone, spreadChoices)
        val id = favoriteFile()?.let { bookId }
        ignoreSeams = id != null && library.ignoresSeams(id)
        ownFirstAlone = id?.let(library::firstPageAlone)
        spreadChoices = shownChoices(library.spreadOverrides(bookId))
        return Triple(ignoreSeams, ownFirstAlone, spreadChoices) != was
    }

    /** Turned to by its page or by a sheet or dialog over it, which takes the focus instead ([onWindowFocusChanged]). */
    override fun onTopResumedActivityChanged(isTopResumedActivity: Boolean) {
        super.onTopResumedActivityChanged(isTopResumedActivity)
        inUse(isTopResumedActivity)
    }

    private fun inUse(now: Boolean) {
        topResumed = now
        paceAutoScroll()
        if (now) followLibrary()
    }

    override fun onResume() {
        super.onResume()
        // Before, only the window turned to is resumed.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) inUse(true)
    }

    override fun onStart() {
        super.onStart()
        sessionStart = SystemClock.elapsedRealtime()
        autoIdle.take(sessionStart)
        // The drive may have gone while the reader was away.
        checkStorage()
        updateShareWait()
        started = true
        followLibrary()
        watchUpright()
        // Thresholds or a fallback upscaler changed in Settings: the pages shown go through the models they call for now.
        if (readerAi.rulesMoved()) adapter?.aiChanged()
        // The theme's image was changed meanwhile (Theme screen).
        if (applied.surround == Surround.THEME) applySurround()
        adapter?.resumeAi()
    }

    /** Closes the book, saying why, once the drive it is read from is gone from [now]. */
    internal fun checkStorage(now: List<StorageRoot> = StorageRoots.list(this)) {
        val path = file?.absolutePath ?: return
        val gone = StorageRoot.removed(path, bookRoots, now) ?: return
        if (isFinishing) return
        flushStats()
        saveHistory()
        openJob?.cancel()
        closeSource()
        RemovalNotices.told(gone)
        toast(getString(R.string.book_storage_removed, gone.name))
        finish()
    }

    /** Leaving for good, the book is let go at once, all of it stored: the library, there before this screen ends, may move or delete it ([OpenBooks]). */
    override fun onPause() {
        super.onPause()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) inUse(false)
        if (!isFinishing) return
        openJob?.cancel()
        persistAdjustments()
        keepUnknownsAdjustments()
        saveHistory()
        flushStats()
        storeVisits()
        file = null
    }

    override fun onStop() {
        super.onStop()
        persistAdjustments()
        persistBrightness()
        // The Pages grid is part of the reader: closed without a page picked, auto-scroll goes on.
        if (!pagesOpen) stopAutoScroll()
        // Nor does it go on in a book still opening.
        keepAutoScroll = false
        autoScrollInto = null
        saveHistory()
        flushStats()
        storeVisits()
        handler.removeCallbacks(checkShareWait)
        started = false
        watchUpright()
        // Out of sight, pages are neither processed nor shown.
        adapter?.pauseAi()
    }

    /**
     * Gives up the zoom's full-detail pages, the largest memory the reader holds, once the
     * UI hides, and before API 34 also once memory runs low. From API 34 only the UI-hidden
     * and background levels arrive, so in the foreground the detail budget alone bounds them.
     * Hidden, the AI models are let go, held a while for a return; on the background list they
     * close, freeing their native and GPU memory ([ReaderAi.onTrimMemory]).
     */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        @Suppress("DEPRECATION")
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) adapter?.trimMemory()
        readerAi.onTrimMemory(level)
    }

    override fun onDestroy() {
        super.onDestroy()
        jump?.first?.dismiss()
        storageWatcher.stop()
        aiDot.release()
        handler.removeCallbacks(hideHint)
        hint.animate().cancel()
        handler.removeCallbacks(hideBrightness)
        brightnessPill.animate().cancel()
        handler.removeCallbacks(seekHoldUp)
        handler.removeCallbacks(checkShareWait)
        handler.removeCallbacks(releaseScans)
        handler.removeCallbacks(stayedTurned)
        handler.removeCallbacks(followDownloads)
        stopAutoScroll()
        openJob?.cancel()
        keepUnknownsAdjustments()
        closeSource(keepLock = true)
        note.release()
        // Made again, the reader may still have the crop screen over it.
        if (isFinishing) deleteCropSource()
        readerAi.close()
        file = null
        // The pages' pixels go with their bitmaps, at a collection: one runs once the page in progress ends.
        ReaderAi.afterWork(Collect::soon)
    }

    /** Adds this session's reading time and newly seen pages to the statistics. */
    private fun flushStats() {
        if (sessionStart == 0L) return
        val now = SystemClock.elapsedRealtime()
        val seconds = ((now - sessionStart - autoIdle.take(now)) / 1000L)
            .coerceIn(0L, MAX_SESSION_SECONDS)
        seenPages.andNot(countedPages)
        val pages = seenPages.cardinality()
        sessionStart = now
        seenPages.clear()
        countedPages.clear()
        if (source != null) library.addReading(seconds, pages)
    }

    /** [flushStats] before the open book opens again in place: its pages on screen are not counted again there. */
    private fun flushInPlace() {
        source?.let { src ->
            val item = shownItem()
            val pages = layout.firstPage(item).coerceAtLeast(0)..layout.lastPage(item, src.pageCount).coerceAtMost(src.pageCount - 1)
            counted = Counted(bookId, openedCharset, pages.mapTo(HashSet()) { HiddenPages.bookIndex(src, it) })
        }
        flushStats()
    }

    /** Leaves out what [flushInPlace] counted of [src], just opened again; in another order, the page it opens at. */
    private fun takeCounted(src: PageSource) {
        countedPages.clear()
        val c = counted?.takeIf { it.id == bookId } ?: return
        if (c.charset != openedCharset) countedPages.set(currentIndex)
        else (0 until src.pageCount).filter { HiddenPages.bookIndex(src, it) in c.pages }.forEach(countedPages::set)
    }

    /** A new file for a page to crop, apart from other readers'; those left by readers that never came back go. Blocking. */
    private fun cropFile(): File {
        val dir = File(cacheDir, "crop")
        dir.mkdirs()
        val stale = System.currentTimeMillis() - CROP_KEPT_MS
        dir.listFiles()?.filter { it.lastModified() < stale }?.forEach { it.delete() }
        return File.createTempFile("page", ".png", dir)
    }

    private fun deleteCropSource() {
        cropSource?.let { runCatching { it.delete() } }
        cropSource = null
    }

    private fun bindViews() {
        pager = findViewById(R.id.viewer_pager)
        vertical = findViewById(R.id.viewer_vertical)
        toolbar = findViewById(R.id.viewer_toolbar)
        bottomBar = findViewById(R.id.viewer_bottom)
        seek = findViewById(R.id.viewer_seek)
        pageText = findViewById(R.id.viewer_page_text)
        chapterText = findViewById(R.id.viewer_chapter_text)
        nightOverlay = findViewById(R.id.night_overlay)
        autoProgress = findViewById(R.id.auto_progress)
        bindAutoChip()
        aiDot = AiDot(findViewById(R.id.ai_dot), resources.getDimensionPixelSize(R.dimen.ai_dot_margin))
        progress = findViewById(R.id.viewer_progress)
        spinnerTint = progress.indeterminateTintList
        fetched = findViewById(R.id.viewer_fetched)
        shareWait = findViewById(R.id.viewer_share_wait)
        shareWaitSpinner = findViewById(R.id.viewer_share_wait_spinner)
        endCard = findViewById(R.id.viewer_end)
        endSubtitle = findViewById(R.id.end_subtitle)
        endNext = findViewById(R.id.end_next)
        endPrev = findViewById(R.id.end_prev)
        hint = findViewById(R.id.viewer_hint)
        noteView = findViewById(R.id.viewer_note)
        note = ReaderNote(noteView, onGone = ::showSuggestion)
        seekScrim = findViewById(R.id.seek_scrim)
        seekPanel = findViewById(R.id.seek_panel)
        seekPanel.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        seekPanel.addOnLayoutChangeListener { _, l, _, r, _, oldL, _, oldR, _ ->
            placeSeekPanel()
            // A new width (a turn of the screen) centers the item on screen again.
            if (r - l != oldR - oldL) seekPanel.post { if (seekPanelShown) centerSeekPanel() }
        }
        seekPanel.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                if (newState == RecyclerView.SCROLL_STATE_DRAGGING) seekPanelScrolled = true
            }
        })
        seekScrim.setOnClickListener { closeSeekPanel() }
        brightnessPill = findViewById(R.id.brightness_pill)
        brightnessText = findViewById(R.id.brightness_text)
        brightnessBar = findViewById(R.id.brightness_bar)
        vertical.layoutManager = LinearLayoutManager(this)
        // Any relayout (rotation, the card's buttons, the bars) places what floats over the page again, from the bottom up.
        findViewById<View>(R.id.viewer_root).addOnLayoutChangeListener { root, _, _, _, _, _, _, _, _ ->
            placeSeekPanel()
            placeAutoChip()
            placeNote(root.height)
            placeEndCard(root.height)
            placeHint(root.height)
            placeAiDot()
        }
    }

    /**
     * Puts the processing indicator in the window's corner at the bottom right of the page as it is read
     * ([AiDot.Corner.of] the turn of the page on screen), clear of the preview strip or the bottom
     * bar while one shows at the bottom, of the toolbar while it shows at the top. The window fits
     * the system bars and the display cutout, so the root's distance from its edges keeps the dot
     * clear of them.
     */
    private fun placeAiDot() {
        val root = findViewById<View>(R.id.viewer_root)
        val window = root.rootView
        val at = IntArray(2).also(root::getLocationInWindow)
        val corner = AiDot.Corner.of(shownTurn())
        val bar = when {
            !corner.bottom -> toolbar.bottom.takeIf { toolbar.visibility == View.VISIBLE }
            seekPanel.visibility == View.VISIBLE -> seekPanel.top + seekPanel.translationY.toInt()
            bottomBar.visibility == View.VISIBLE -> bottomBar.top
            else -> null
        }
        val awayX = if (corner.right) window.width - at[0] - root.width else at[0]
        val awayY = if (corner.bottom) window.height - at[1] - root.height else at[1]
        aiDot.place(corner, awayX, awayY, screenCorner(corner), bar)
    }

    /** Quarter turns the page on screen is drawn at ([ImageTurn.quarter]); 0 when upright. */
    private fun shownTurn(): Int =
        if (imageTurn.turns(widePageShown(), prefs.widePages == WidePages.IMAGE, sideways())) ImageTurn.quarter(prefs.leftHanded) else 0

    /** The radius of the screen's rounded [corner] in px, as the window's own insets tell it; 0 when square or unknown. */
    internal var screenCorner: (AiDot.Corner) -> Int = { corner ->
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val position = when (corner) {
                AiDot.Corner.BOTTOM_RIGHT -> android.view.RoundedCorner.POSITION_BOTTOM_RIGHT
                AiDot.Corner.BOTTOM_LEFT -> android.view.RoundedCorner.POSITION_BOTTOM_LEFT
                AiDot.Corner.TOP_RIGHT -> android.view.RoundedCorner.POSITION_TOP_RIGHT
            }
            window.decorView.rootWindowInsets?.getRoundedCorner(position)?.radius ?: 0
        } else {
            0
        }
    }

    /** Puts the preview strip just above the bottom bar. */
    private fun placeSeekPanel() {
        if (seekPanel.visibility != View.VISIBLE) return
        val gap = resources.getDimensionPixelSize(R.dimen.space_2)
        val limit = if (bottomBar.visibility == View.VISIBLE) bottomBar.top else (seekPanel.parent as View).height
        seekPanel.translationY = (limit - gap - seekPanel.bottom).toFloat()
    }

    /** Puts [note]'s bar just above the preview strip, auto-scroll's chip or the bottom bar while one shows, else above the bottom of a root [rootHeight] tall. */
    private fun placeNote(rootHeight: Int) {
        if (noteView.visibility != View.VISIBLE) return
        val gap = resources.getDimensionPixelSize(R.dimen.reader_hint_gap)
        val limit = when {
            seekPanel.visibility == View.VISIBLE -> seekPanel.top + seekPanel.translationY.toInt()
            else -> barsTop(rootHeight)
        }
        noteView.translationY = (limit - gap - noteView.bottom).toFloat()
    }

    /** The top of auto-scroll's chip, else of the bottom bar, while it shows; the bottom of a root [rootHeight] tall without. */
    private fun barsTop(rootHeight: Int): Int = when {
        autoChip.visibility == View.VISIBLE -> autoChip.top + autoChip.translationY.toInt()
        bottomBar.visibility == View.VISIBLE -> bottomBar.top
        else -> rootHeight
    }

    /** Where the end card and the hint must end in a root [rootHeight] tall: above [note]'s bar, which stays put under a finger, else [barsTop]. */
    private fun floorOver(rootHeight: Int): Int =
        if (noteView.visibility == View.VISIBLE) noteView.top + noteView.translationY.toInt() else barsTop(rootHeight)

    /** Puts the end card at [EndCard.top] in a root [rootHeight] tall, above what shows at the bottom ([floorOver]). */
    private fun placeEndCard(rootHeight: Int) {
        if (endCard.visibility != View.VISIBLE) return
        val margin = resources.getDimensionPixelSize(R.dimen.end_card_margin)
        endCard.translationY = (EndCard.top(rootHeight, endCard.height, margin, floorOver(rootHeight)) - endCard.top).toFloat()
    }

    /** True when the end card, if it shows, has its place above [limit], with [note]'s bar between them while that shows. */
    private fun endCardFits(limit: Int): Boolean {
        if (endCard.visibility != View.VISIBLE) return true
        val noteRoom = if (noteView.visibility == View.VISIBLE) noteView.height + resources.getDimensionPixelSize(R.dimen.reader_hint_gap) else 0
        return endCard.height + 2 * resources.getDimensionPixelSize(R.dimen.end_card_margin) <= limit - noteRoom
    }

    /** Puts the hint just above what shows at the bottom of a root [rootHeight] tall ([floorOver]). */
    private fun placeHint(rootHeight: Int) {
        if (hint.visibility != View.VISIBLE) return
        val gap = resources.getDimensionPixelSize(R.dimen.reader_hint_gap)
        hint.translationY = (floorOver(rootHeight) - gap - hint.bottom).toFloat()
    }

    private fun loadPrefs() {
        showLayout(ReaderLayout.of(prefs))
        filter = prefs.filter
        keepOn = prefs.keepScreenOn
        nightFilter = prefs.nightFilter
        applyKeepScreenOn()
        showScreenAt(prefs.screenBrightness)
        applyNight()
        if (prefs.fullscreen) applyFullscreen(true)
        aiDot.enabled = prefs.aiDot
    }

    /**
     * Re-applies the global settings that changed since [applied]. The reader's own
     * writes arrive here as well and already match its state, so they do nothing.
     * Only changed keys are applied, so a folder's remembered layout is not replaced
     * by an unrelated change.
     */
    private fun applySettings(s: ReaderSettings) {
        val old = applied
        if (old == s) return
        applied = s
        var rebuild = false
        // Whether anything the menu or the end card reflects changed. Adjustments and
        // auto-scroll speed change neither.
        var shown = false
        if (s.filter != old.filter && s.filter != filter) {
            filter = s.filter
            adapter?.filter = filter
            shown = true
        }
        if (s.adjustments != old.adjustments && !ownAdjustments) showAdjustments(s.adjustments)

        if (s.nightFilter != old.nightFilter && s.nightFilter != nightFilter) {
            nightFilter = s.nightFilter
            applyNight()
            shown = true
        }
        if (s.keepScreenOn != old.keepScreenOn && s.keepScreenOn != keepOn) {
            keepOn = s.keepScreenOn
            // A running auto-scroll keeps the screen on by itself.
            if (!autoRunning) applyKeepScreenOn()
            shown = true
        }
        if (s.autoSpeed != old.autoSpeed) syncAutoChip()
        if (s.screenBrightness != old.screenBrightness && s.screenBrightness != brightness) {
            showScreenAt(s.screenBrightness)
            syncSheet()
        }
        if (s.widePages != old.widePages || s.leftHanded != old.leftHanded) {
            applyWidePages()
            shown = true
        }
        if (s.surround != old.surround) applySurround()
        if (s.joinSpreads != old.joinSpreads) {
            applyJoinSpreads()
            shown = true
        }
        if (s.tallThreshold != old.tallThreshold && source != null) {
            updateTallPages()
            relayout()
        }
        if (s.fullscreen != old.fullscreen) {
            applyFullscreen(s.fullscreen)
            shown = true
        }

        // Gestures change on the pages shown, in place.
        applyGestures()
        // Built into the page adapter.
        if (s.linearLight != old.linearLight || s.pageScaling != old.pageScaling || s.zoomScaling != old.zoomScaling ||
            pagesAhead() != shownAhead || s.thrift.lessReadAhead != old.thrift.lessReadAhead
        ) {
            rebuild = true
        }
        if (s.ai != old.ai) aiChanged()
        if (s.aiDot != old.aiDot) aiDot.enabled = s.aiDot
        // Pages put off for battery saver go on at once once it lets them.
        if (old.thrift.pausedAi && !s.thrift.pausedAi) adapter?.aiWake()
        // Whether the skip choices hold back the open book's share scans, before and now.
        val book = file
        val wasHeld = book != null && sharedHeld(book, old.netRules)
        val held = book != null && sharedHeld(book, s.netRules)
        if (s.thrift.pausedScans != old.thrift.pausedScans || held != wasHeld) {
            // Paused or held back, the scans under way stop; resumed or let go, they go on from the page on screen.
            if (s.thrift.pausedScans || held) {
                sizesJob?.cancel()
                seamsJob?.cancel()
                seamsJob = null
                suggestJob?.cancel()
            } else {
                val src = source
                if (src != null && book != null) {
                    scanSizes(book, src)
                    if (scansReleased) suggestAi(book, src)
                }
            }
            checkSeams()
        }
        if (s.pageMode != old.pageMode || s.readingDir != old.readingDir || s.fit != old.fit ||
            s.twoPage != old.twoPage || s.autoCrop != old.autoCrop || s.pageSpacing != old.pageSpacing ||
            s.perSeries != old.perSeries || s.detectDirection != old.detectDirection || s.spreads != old.spreads
        ) {
            // Changed along with the mode, it was not the direction that was chosen.
            if (s.readingDir != old.readingDir && s.pageMode == old.pageMode) directionChoices++
            val undetected = !old.detectDirection || folderDirection()
            if (reloadLayout()) rebuild = true
            // What the book's contents tell was not looked at so far.
            if (undetected && s.detectDirection && !folderDirection() && source != null) redetect()
            shown = true
        }
        if (s.charset != old.charset && (source != null || openJob?.isActive == true)) {
            // Entry names, and with them the page order, depend on the charset.
            reopen()
            invalidateOptionsMenu()
            return
        }
        if (s.hideTags != old.hideTags && (source != null || openJob?.isActive == true)) {
            // The pages shown change; the page on screen stays.
            reopen()
            invalidateOptionsMenu()
            return
        }
        if (s.coverAlone != old.coverAlone && ownFirstAlone == null && spreadChoosable()) rebuild = true
        if (mode == MODE_PAGED && (s.insertedPages != old.insertedPages || s.pairVariants != old.pairVariants || s.coverFronts != old.coverFronts)) rebuild = true
        // Built into the seek strip's previews.
        if (s.thumbScaling != old.thumbScaling || s.linearLight != old.linearLight) dropSeekPreviews()
        if (rebuild) attach()
        // Those to hide wait for their seams, which this layout may not read otherwise.
        if (s.insertedPages != old.insertedPages) checkSeams()
        if (rebuild || s.autoNext != old.autoNext) {
            if (s.autoNext) prepareStripAhead() else dropStripAhead()
            shown = true
        }
        if (shown) {
            updateEndCard()
            invalidateOptionsMenu()
            syncSheet()
        }
    }

    /**
     * Resolves the layout again: the folder's over the global defaults, with the detected
     * direction on top while the folder has none. Returns true when the adapter must be
     * rebuilt; fit and page gap alone are applied in place.
     */
    private fun reloadLayout(): Boolean {
        val old = currentLayout()
        resolveLayout()
        if (mode != old.mode) {
            stopAutoScroll()
            // Only a continuous column lays the next chapter in behind this one.
            if (mode == MODE_PAGED) dropStripAhead()
        }
        if (fit != old.fit) adapter?.fitMode = effectiveFit()
        if (spacingDp != old.spacing) adapter?.spacingPx = spacingPx()
        return mode != old.mode || readingDir != old.dir || useSpread() != spread || cropOn() != shownCrop ||
            spreadDisplay != old.spreads
    }

    private fun resolveLayout() {
        takeKeptLayout()
        val defaults = ReaderLayout.of(prefs)
        showLayout(folderLayout?.over(defaults) ?: defaults)
        keepPickedStrip()
        applyDetection()
    }

    /** Takes what the open book keeps of the layout, else its folder. */
    private fun takeKeptLayout() {
        val folder = layoutFolder()
        val own = if (folder != null) bookId?.let { library.bookLayout(it) } else null
        layoutOwn = own != null
        folderLayout = own?.under(prefs.pageMode) ?: folder?.let(::layoutOf)
    }

    /** What [folder] keeps of the layout, under the default mode. */
    private fun layoutOf(folder: String): FolderLayout? = library.folderLayout(folder)?.under(prefs.pageMode)

    /**
     * What decides how a book opens by itself: the layout [own] it or its embedded data keeps, else its
     * [folder]'s; what its contents tell ([detection], [slices]); and the answer kept for its [tall]
     * pages. [seed] is its embedded data not read in yet, for its [pages] pages, hidden ones included,
     * left out and ordered by [order] ([orderOf]).
     */
    private data class OwnWay(
        val own: FolderLayout?,
        val folder: FolderLayout?,
        val detection: DirectionDetection.Detected?,
        val slices: DirectionDetection.Detected?,
        val tall: Boolean?,
        val seed: EmbeddedSeed?,
        val pages: Int,
        val order: Pair<Set<Int>, String?>?
    ) {
        val kept: FolderLayout? get() = own ?: folder

        /** True while nothing of the book's own says how it reads. */
        val undecided: Boolean get() = own == null && detection == null && slices == null && tall == null
    }

    /** How the strip on screen reads: its [layout], and the [slices] or [tall] pages that make it a strip. */
    private class StripLook(val layout: ReaderLayout, val slices: DirectionDetection.Detected?, val tall: Boolean?)

    private fun stripLook() =
        StripLook(currentLayout().copy(autoCrop = cropOn()), if (sliced()) slices else null, if (tallStripOn()) true else null)

    /** The layout a book of [way] shows in when opened by itself, as [resolveLayout] lays out the open one. */
    private fun opensAs(way: OwnWay): ReaderLayout {
        val defaults = ReaderLayout.of(prefs)
        val kept = way.kept?.over(defaults) ?: defaults
        val thawed = way.kept !is FolderLayout.Frozen
        val settled = way.kept?.dirSettled == true
        val found = if (settled || !prefs.detectDirection) null else way.slices ?: way.detection
        val tall = way.tall == true && thawed && !settled
        val sliced = way.slices != null && prefs.detectDirection && thawed && way.tall == null
        val dir = if (tall) DIR_TTB else found?.direction?.key ?: kept.dir
        val mode = ReaderLayout.shownMode(kept.mode, dir, sliced || tall)
        return kept.copy(mode = mode, dir = dir, autoCrop = kept.autoCrop && !(sliced && mode == MODE_CONTINUOUS), pagedDir = null)
    }

    /**
     * True when a book of [way] reads on in the strip [now] on screen: it opens the same by itself, or
     * nothing of its own says how it reads and it would, were its pages like those of the open book.
     */
    private fun readsOn(way: OwnWay, now: StripLook): Boolean =
        opensAs(way) == now.layout || way.undecided && opensAs(way.copy(slices = now.slices, tall = now.tall)) == now.layout

    /** The layout the reader shows, its direction perhaps the detected one. */
    private fun currentLayout() = ReaderLayout(mode, readingDir, fit, twoPage, autoCrop, spacingDp, spreadDisplay)

    private fun showLayout(l: ReaderLayout) {
        chosenMode = ReaderLayout.modeOf(l.mode)
        readingDir = ReaderLayout.dirOf(l.dir)
        mode = shownMode()
        fit = l.fit
        twoPage = l.twoPage
        autoCrop = l.autoCrop
        spacingDp = l.spacing
        spreadDisplay = l.spreads
    }

    /**
     * The layout for [chosenMode] and the direction on screen: paged unless reading top to
     * bottom, and continuous for detected slices of one strip, unless the folder keeps a
     * whole layout or a layout was picked for the book.
     */
    private fun shownMode(): String = ReaderLayout.shownMode(chosenMode, readingDir, sliced() || tallStripOn())

    /** True while the open book reads as a strip for its tall pages: the folder keeps no layout or direction of its own. */
    private fun tallStripOn() = tallStrip && !folderScope() && !folderDirection()

    /** True while detected slices may lay the book out in one column: no frozen folder layout, no layout picked. */
    private fun sliced() = slices != null && prefs.detectDirection && !folderScope() && !layoutPicked

    /** True while the column on screen shows detected slices, which join only uncropped. */
    private fun slicesShown() = mode == MODE_CONTINUOUS && readingDir == DIR_TTB && sliced()

    /** Auto-crop as shown: off for detected slices, whose blank bands and widths belong to the strip. */
    private fun cropOn() = autoCrop && !slicesShown()

    /** What decides the detected direction: slices of one strip first, then the book's contents. */
    private fun found(): DirectionDetection.Detected? = slices ?: detection

    /**
     * True when the open book's pages may be checked for slices: detection is on, and the
     * folder keeps neither a whole layout nor a direction other than top to bottom.
     */
    private fun maySlice(kept: FolderLayout? = folderLayout) =
        prefs.detectDirection && kept !is FolderLayout.Frozen && (kept?.dirChosen != true || kept.dir == DIR_TTB)

    /** True while pages read top to bottom, paged or continuous. */
    private fun topToBottom() = readingDir == DIR_TTB

    /** The folder whose layout the open book follows; none with "Per-folder layout" off or for another app's document. */
    private fun layoutFolder(): String? = if (prefs.perSeries) favoriteFile()?.parent else null

    /** True while the folder decides the direction, so its books do not detect one. */
    private fun folderDirection() = folderLayout?.dirChosen == true

    /**
     * Reads in the detected direction unless the folder has its own or keeps continuous, the
     * book reads as a strip against it, or detection is off.
     */
    private fun applyDetection() {
        val found = found()
        detectedActive = found != null && folderLayout?.dirSettled != true && prefs.detectDirection && (found.direction.key == DIR_TTB || !tallStripOn())
        if (detectedActive && found != null) readingDir = found.direction.key
        if (tallStripOn()) readingDir = DIR_TTB
        mode = shownMode()
    }

    /** Says on open which direction was detected and why, when it or the layout it brings is not the default; once per folder. */
    private fun noteDetection() {
        val found = found() ?: return
        if (!detectedActive || (found.direction.key == prefs.readingDir && mode == chosenMode)) return
        val noted = file?.parent to found
        if (notedDetection == noted) return
        notedDetection = noted
        showHint(getString(R.string.direction_info, directionName(found.direction.key), detectedFrom(found)), DETECTION_NOTE_MS)
    }

    private fun directionName(dir: String) = getString(
        when (dir) {
            "rtl" -> R.string.direction_rtl
            "ttb" -> R.string.direction_ttb
            else -> R.string.direction_ltr
        }
    )

    /** What [found] was read from: "from ComicInfo", "from the cover", or "from" the publisher's name. */
    private fun detectedFrom(found: DirectionDetection.Detected): String = when (found.source) {
        DirectionDetection.Source.COMIC_INFO -> getString(R.string.direction_from_comic_info)
        DirectionDetection.Source.COVER -> getString(R.string.direction_from_cover)
        DirectionDetection.Source.PUBLISHER -> getString(R.string.direction_from_publisher, found.detail.orEmpty())
        DirectionDetection.Source.SHAPE -> getString(R.string.direction_from_shape)
        DirectionDetection.Source.SEAMS -> getString(R.string.direction_from_seams)
        DirectionDetection.Source.EMBEDDED, DirectionDetection.Source.EMBEDDED_UNVETTED -> getString(R.string.direction_from_embedded)
    }

    /**
     * The direction on screen and where it comes from: the book's own (set for it, or from its
     * embedded data), its folder, its contents, or the default. Continuous picked for the book or
     * folder sets top to bottom. One set for the book or folder
     * names what it overrides: the strongest of those below it that says otherwise, of the book's
     * embedded data, its folder, and what its contents tell ([told]; null when not looked at).
     */
    private fun directionInfo(told: DirectionDetection.Detected? = null): String {
        val found = found()
        val name = directionName(readingDir)
        val strip = tallStripOn() && !detectedActive
        if (folderLayout?.dirSettled != true && !strip) {
            return if (detectedActive && found != null) getString(R.string.direction_info, name, detectedFrom(found))
            else getString(R.string.direction_info, name, getString(R.string.direction_source_default))
        }
        val embedded = bookId?.let { library.embeddedDirection(it) }?.key
        val source = getString(
            when {
                strip -> if (file?.let(::looseImage) == true) R.string.direction_source_folder else R.string.direction_source_book
                !layoutOwn -> R.string.direction_source_folder
                embedded == readingDir -> R.string.direction_source_embedded
                else -> R.string.direction_source_book
            }
        )
        // Looked at already where only continuous outranks it.
        val told = told ?: found.takeIf { !folderDirection() && prefs.detectDirection }
        val folder = if (layoutOwn) layoutFolder()?.let(::layoutOf)?.takeIf { it.dirChosen }?.dir else null
        return when {
            embedded != null && embedded != readingDir ->
                getString(R.string.direction_info_overriding, name, source, directionName(embedded), getString(R.string.direction_from_embedded))
            folder != null && folder != readingDir -> getString(R.string.direction_info_over, name, source, directionName(folder))
            told != null && told.direction.key != readingDir ->
                getString(R.string.direction_info_overriding, name, source, directionName(told.direction.key), detectedFrom(told))
            else -> getString(R.string.direction_info, name, source)
        }
    }

    /**
     * What detection reads from [book], open as [src] with ComicInfo [info]: slices of one strip first,
     * as found before or by the shapes of its pages ([sizes] known, the rest read where cheap), unless
     * [sizes] is null; then its data and names, and its cover where looked at before. Blocking.
     */
    private fun contentsTell(book: File, src: PageSource, info: ComicInfo?, siblings: List<File>, sizes: Array<IntArray?>?): DirectionDetection.Detected? {
        if (sizes != null) {
            val checked = keptSlices(book) ?: Slices.settled(BookDirection.sliceSizes(src, sizes, read = src.cheapSizes))
            checked?.found?.let { return it }
        }
        if (!BookDirection.hasCover(book)) return BookDirection.fromContents(book, src, siblings).detected
        factsCache.load()
        val names = (0 until src.pageCount).mapNotNull { src.pageName(it) }
        return DirectionDetection.withCover(DirectionDetection.fromContents(info, book.name, names), knownCover(book, src)?.half)
    }

    /**
     * Stores a layout change: with the folder's layout while it is frozen, else as the
     * defaults. Their mode and direction are stored apart, by [setPageMode] and [setReadingDir].
     */
    private fun persistLayout() {
        val folder = layoutFolder()
        if (folderScope() && folder != null) {
            setFolder(folder, FolderLayout.Frozen(keptLayout(), folderDirection()))
        } else {
            prefs.setLayoutDefaults(currentLayout())
        }
    }

    /** What a folder freezes: the layout on screen. */
    private fun keptLayout() = currentLayout().copy(pagedDir = folderLayout?.pagedDir?.takeIf { mode == MODE_CONTINUOUS })

    private fun setFolder(folder: String, layout: FolderLayout?) {
        folderLayout = layout
        val own = if (layoutOwn) book() else null
        if (own != null) library.setBookLayout(own, layout) else library.setFolderLayout(folder, layout)
    }

    /** True while the folder keeps its whole layout ("Apply to: This folder"). */
    private fun folderScope() = folderLayout is FolderLayout.Frozen

    /**
     * "Apply to": [folder] freezes the layout on screen for the book's folder; all books
     * returns it to the defaults, though the folder keeps a direction it was given.
     */
    private fun setFolderScope(folder: Boolean) {
        val path = layoutFolder() ?: return
        val now = folderLayout
        if (folder == now is FolderLayout.Frozen) return
        setFolder(path, if (now is FolderLayout.Frozen) now.thawed() else FolderLayout.Frozen(keptLayout(), folderDirection()))
        val oldMode = mode
        if (reloadLayout()) attach()
        if (mode != oldMode) prepareStripAhead()
        invalidateOptionsMenu()
    }

    // ------------------------------------------------------------------ loading

    private fun open() {
        val path = intent.getStringExtra(EXTRA_PATH)
        if (path == null) {
            finish()
            return
        }
        val target = Remotes.file(path)
        ReadProbes.current?.opening(path)
        persistAdjustments()
        keepUnknownsAdjustments()
        file = target
        // Found as the book opens, off the main thread.
        bookId = null
        bookRoots = StorageRoots.list(this)
        refreshFavorites()
        loadAdjustments()
        supportActionBar?.title = chapterLabel(target)
        opening = true
        progress.visibility = View.VISIBLE
        markedRead = false
        fetchedPercent = -1
        timeShareWait(OPENING)
        landedAtEnd = false
        bookChapters = emptyList()
        updateChapterText()
        repeatedBack.reset()
        hideHintNow()
        backPage = -1
        detection = null
        detectionNext = null
        detectionWaits = false
        slices = null
        slicesChecked = false
        layoutPicked = false
        stripPicked = false
        tallStrip = false
        tallJudged = false
        tallPages = emptySet()
        tallJob?.cancel()
        resolveLayout()

        listOnJob?.cancel()
        lateDetectionJob?.cancel()
        slicesJob?.cancel()
        // A page carried for another book never lands on this one.
        val carried = carry?.takeIf { it.path == path }
        carry = carried
        openJob = lifecycleScope.launch {
            val folderDecides = folderDirection()
            val perFolder = layoutFolder() != null
            val slice = maySlice()
            val strip = mode != MODE_PAGED
            val folderStrip = strip && folderScope()
            val charset = prefs.charset
            var readIn: String? = null
            var landing: Landing? = null
            var known: KnownPages? = null
            var sliceSizes: List<IntArray?> = emptyList()
            var sliced: DirectionDetection.Detected? = null
            var sliceSettled = false
            var found: BookId? = null
            var order: Pair<Set<Int>, String?>? = null
            var fresh = false
            val (opened, siblings, contents) = withContext(AppDispatchers.io + Remotes.askingAs(asker)) {
                // A file taking the book's place is waited for here, never on the main thread.
                whenReady(target)
                // Before anything is read of the book: on a share this tells its size and time as they are now.
                // A catalog's list may be known only once its book opened.
                val around = if (Remotes.isCatalog(path)) null else siblingChapters(target)
                val job = coroutineContext.job
                val fetch = PageSources.Fetch(canceled = { !job.isActive }) { done, total -> showFetched(done, total) }
                // The ID first: on a share, the reads of the book's ends start opening it too.
                // A share sending files only whole has it from the copy fetched to open the book.
                found = Traces.section("open: book id") { BookIds.find(target) }
                // As PageSources.open picks it.
                readIn = NameCharset.forBook(target, charset)
                var whole: PageSource? = null
                val s = runCatching {
                    val raw = PageSources.open(target, charset, cacheDir, canceled = { !job.isActive }, fetch = fetch)
                    whole = raw
                    found?.takeIf { target is RemoteFile }?.let { runCatching { FileJobs(applicationContext, library, prefs).fileReadable(target as RemoteFile, it, raw.pageCount) } }
                    hiding((found ?: BookIds.known(target)).also { found = it }, raw)
                }
                landing = carried?.let { c -> s.getOrNull()?.let { src -> carriedPage(c, target, readIn, src) } }
                // Before opening keeps anything for it.
                fresh = found?.let { !library.hasData(it) } == true
                val id = found
                order = id?.let(::orderOf)
                try {
                    ensureActive()
                    val raw = whole
                    if (id != null && raw != null && s.isSuccess) {
                        Traces.section("open: embedded data") { seedEmbedded(target, id, raw) }
                        // The library cannot count a book of inner archives before they are copied out.
                        runCatching { factsCache.keepPages(id, raw.pageCount) }
                    }
                    val siblings = around ?: siblingChapters(target)
                    // A book or folder with its own direction keeps it: nothing to detect. The book's own layout, known by its ID, decides over its folder's.
                    val own = if (perFolder) id?.let { library.bookLayout(it) } else null
                    val detect = prefs.detectDirection && !(own?.dirChosen ?: folderDecides)
                    val found = s.getOrNull()?.takeIf { detect }?.let { src ->
                        Traces.section("open: direction") { runCatching { detectBeforeOpen(target, src, siblings) }.getOrNull() }
                    }
                    known = s.getOrNull()?.let { src ->
                        val opening = startOf(src.pageCount, id, landing?.page ?: intent.getIntExtra(EXTRA_PAGE, -1)).page
                        knownSizes(target, src, opening, strip = strip && own == null && (folderStrip || found?.detected == null))
                    }
                    // Slices found before, or whose shape alone tells, read as one column from the first page; seams wait.
                    s.getOrNull()?.takeIf { slice }?.let { src ->
                        val checked = keptSlices(target) ?: run {
                            sliceSizes = Traces.section("open: slice sizes") { BookDirection.sliceSizes(src, known?.sizes, read = src.cheapSizes) }
                            Slices.settled(sliceSizes)?.also { keepSlices(target, it) }
                        }
                        sliced = checked?.found
                        sliceSettled = checked != null
                    }
                    ensureActive()
                    Triple(s, siblings, found)
                } catch (e: CancellationException) {
                    // A newer open() replaced this one: do not leak the file handle.
                    runCatching { s.getOrNull()?.close() }
                    throw e
                }
            }
            opening = false
            openedCharset = readIn
            if (carried != null) {
                carry = null
                landing?.let { intent.putExtra(EXTRA_PAGE, it.page) }
            }
            var second = landing?.second == true
            if (pickedPage >= 0) {
                intent.putExtra(EXTRA_PAGE, pickedPage)
                pickedPage = -1
                second = false
            }
            if (progressHolds == 0) progress.visibility = View.GONE
            fetched.visibility = View.GONE
            if (found != bookId) {
                bookId = found
                refreshFavorites()
                takeAdjustments()
                // A book keeping its own layout shows it rather than its folder's.
                if (layoutOwn || (layoutFolder() != null && found?.let { library.bookLayout(it) } != null)) resolveLayout()
            }
            book()?.let { library.seen(it) }
            chapters = siblings
            val src = opened.getOrNull()
            val from = intent.getStringExtra(EXTRA_FROM)
            val other = if (src != null || from == null) null else withContext(AppDispatchers.io) { insteadOf(target, File(from).name) }
            if (other != null) {
                intent.putExtra(EXTRA_PATH, other.path)
                open()
                return@launch
            }
            if (src == null) {
                toast(openFailure(opened.exceptionOrNull(), target))
                finish()
                return@launch
            }
            if (src.pageCount <= 0) {
                runCatching { src.close() }
                toast(R.string.error_open)
                finish()
                return@launch
            }
            detection = contents?.detected
            slices = sliced
            slicesChecked = slice
            keptTallStrip(target, bookId)?.let { strip ->
                // An answer kept counts as a layout picked for the book.
                tallStrip = strip
                tallJudged = true
                layoutPicked = true
            }
            applyDetection()
            source = src
            openedOrder = order
            aiBooks()
            readMarked(src, spreads = known?.marks == null)
            known?.let { showPages(it) }
            setup(src, second)
            updateShareWait()
            noteDetection()
            if (contents != null) detectLater(target, src, contents)
            if (slice && !sliceSettled) detectSlicesLater(target, src, sliceSizes)
            noteLikeness(target, src, found, fresh)
            offerRepack(target, src, found)
            sayIncomplete(src)
            jumpTyped?.let(::showJumpDialog)
        }
    }

    /** Says that pages of [src], now the open book, may be missing, when they may ([PageSource.incomplete]). */
    private fun sayIncomplete(src: PageSource) {
        if (src.incomplete) toast(getString(R.string.book_incomplete))
    }

    /**
     * Finds what follows [book], opened as [src] and showing, where its catalog's list goes on
     * after it ([Remotes.listOn]), and offers it.
     */
    private fun listOn(book: File, src: PageSource) {
        if (nextChapter() != null || !Remotes.isCatalog(book.path)) return
        listOnJob?.cancel()
        listOnJob = lifecycleScope.launch {
            val found = withContext(AppDispatchers.io) { if (Remotes.listOn(book.path)) siblingChapters(book) else null } ?: return@launch
            if (source !== src || file != book) return@launch
            chapters = found
            updateChapterButtons()
            if (endCard.visibility == View.VISIBLE) updateEndCard()
            invalidateOptionsMenu()
            prepareStripAhead()
        }
    }

    /**
     * Lists the books around the open one again after files were replaced or taken away ([OpenBooks.placed]),
     * where one of them was [among] those: the next one is then opened by its new name, or anew where its
     * file is another one; as it was, it stays laid in, and is rolled into if scrolled to meanwhile.
     */
    private suspend fun listAgain(among: (String) -> Boolean) {
        // A book opening may have listed them before.
        openJob?.join()
        val book = file ?: return
        // An event may be lost among many, so the one laid in is asked about at each.
        if (source == null || stripAheadWatch?.isUnsure != true && chapters.none { among(it.absolutePath) }) return
        // What is still being opened may be of both files.
        if (stripAhead == null && stripAheadWatch?.isUnsure == true) dropStripAhead()
        val laid = stripAheadWatch?.takeIf { it.isUnsure }
        val before = chapters
        val (found, same) = withContext(AppDispatchers.io) { (listSiblings(book)?.with(book) ?: before) to (laid?.isSame() != false) }
        // Opened since, another book lists its own; one read on into is beside this one.
        if (source == null || file?.parent != book.parent) return
        chapters = found
        val ahead = stripAheadWatch
        if (ahead != null && (ahead.file.absolutePath != nextChapter()?.absolutePath || ahead === laid && !same)) dropStripAhead()
        updateChapterButtons()
        if (endCard.visibility == View.VISIBLE) updateEndCard()
        invalidateOptionsMenu()
        prepareStripAhead()
        val lm = vertical.layoutManager as? LinearLayoutManager
        if (mode != MODE_PAGED && lm != null && !stripRollPending && itemRead(lm, down = false) >= stripBase + chapterPages()) {
            commitStripChapter(atEnd = !vertical.canScrollVertically(1))
        }
    }

    /**
     * Returns once no file is taking the place of [book] and what was kept for the book it replaced is
     * its own ([FileJobs.recoverAt]). Off the main thread.
     */
    private suspend fun whenReady(book: File) {
        OpenBooks.whenPlaced(book.absolutePath)
        runCatching { FileJobs(applicationContext, library, prefs).recoverAt(book.absolutePath) }
    }

    /**
     * Offers to repack [book], opened as [src], of ID [id], as CBZ when it is a solid archive
     * named as a RAR or 7z, on the device in a folder that can be written, unless "Suggest
     * repacking solid archives" is off or the book was answered "Not now" before. Solid as
     * the open reader told ([PageSource.solid]); read from the headers ([SolidArchives]) only
     * where it could not tell.
     */
    private fun offerRepack(book: File, src: PageSource, id: BookId?) {
        repackJob?.cancel()
        // Named as a RAR or 7z: other books are never read for it.
        val named = Formats.ext(book.name).let { it in Formats.RAR || it in Formats.SEVEN_ZIP }
        val known = src.solid
        if (id == null || !named || known == false || !prefs.suggestRepack || book is RemoteFile || Remotes.isRemote(book.path) || library.repackDeclined(id)) return
        repackJob = lifecycleScope.launch {
            val solid = withContext(AppDispatchers.io) { !ownCopy(book) && book.parentFile?.canWrite() == true && (known ?: SolidArchives.isSolid(book)) }
            // Another question showing first: asked again on a later open.
            if (!solid || source !== src || file != book || bookId != id || tallAsk != null || isFinishing) return@launch
            askRepack(BookRef(id, book.absolutePath))
        }
    }

    /** True for [book] kept in the app's own folders (a copy of a file another app shared): not the user's to repack. Blocking. */
    private fun ownCopy(book: File): Boolean {
        val path = runCatching { book.canonicalPath }.getOrDefault(book.absolutePath)
        val own = listOfNotNull(dataDir, externalCacheDir?.parentFile).map { runCatching { it.canonicalPath }.getOrDefault(it.absolutePath) }
        return own.any { path.startsWith(it + File.separator) }
    }

    /**
     * "Repack as CBZ", "Not now" or "Never suggest again" for solid archive [book], with how
     * long it takes, In place as Compact shares it, and Embed metadata ([EmbedRow]). Not now, or
     * the note dismissed, is kept for the book: not offered again. Never suggest again turns the
     * setting off and keeps nothing for the book.
     */
    private fun askRepack(book: BookRef) {
        var answered = false
        val view = FileActions.compactOptions(this, prefs, skipHidden = false, message = getText(R.string.repack_note))
        val inPlace = view.findViewById<MaterialSwitch>(R.id.compact_in_place)
        val embed = EmbedRow(this, view, prefs, EmbedSources(this, library, prefs), listOf(book.path))
        val jobs = FileJobs(this, library, prefs)
        val forecast = jobs.forecast(listOf(book.path), FileJobs.Rebuild.REPACK)
        TimeText.show(view.findViewById(R.id.convert_estimate), lifecycleScope, forecast)
        repackAsk = AlertDialog.Builder(this)
            .setTitle(getString(R.string.repack_title_one, File(book.path).name))
            .setView(view)
            .setPositiveButton(R.string.more_repack) { _, _ ->
                answered = true
                repack(jobs, File(book.path), inPlace.isChecked, forecast, embed.confirmed())
            }
            .setNegativeButton(R.string.repack_not_now, null)
            .setNeutralButton(R.string.repack_never) { _, _ ->
                answered = true
                prefs.suggestRepack = false
            }
            .setOnDismissListener {
                repackAsk = null
                if (!answered) library.setRepackDeclined(book)
            }
            .showKeepingFullscreen()
    }

    /**
     * Queues repacking [book] as CBZ, beside it or [inPlace], and leaves the reader for the
     * library, where the operation shows: the book is let go first, as a rebuild leaves
     * books open in the reader alone; its place is kept, and follows the new file. Each book
     * is expected to take what [forecast] says; metadata is embedded as [embed] says.
     */
    private fun repack(jobs: FileJobs, book: File, inPlace: Boolean, forecast: Future<List<Double>>, embed: FileJobs.Embed?) {
        if (file != book) return
        prefs.compactInPlace = inPlace
        stopAutoScroll()
        flushStats()
        saveHistory()
        openJob?.cancel()
        closeSource()
        file = null
        FileActions.startRebuild(jobs, listOf(book.absolutePath), FileJobs.Rebuild.REPACK, inPlace, forecast = forecast, embed = embed)
        toast(R.string.repack_started)
        finish()
    }

    /**
     * Keeps the likeness of [book], opened as [src], of ID [id] ([CopyMatch.note]); when
     * nothing was kept for it before it opened ([fresh]) and it is like a book with data
     * kept, asks once whether to carry that data over. A ComicInfo that only unpacking
     * pages would reach is read through its own handle at the lowest priority, unless
     * battery saver pauses scans ([Thrift.pausedScans]), the book is solid on a share, or
     * on a share holding back background reads ([sharedHeld]): then the book is noted on a later open.
     */
    private fun noteLikeness(book: File, src: PageSource, id: BookId?, fresh: Boolean) {
        likenessJob?.cancel()
        if (id == null) return
        val app = applicationContext
        val paused = applied.thrift.pausedScans
        val charset = prefs.charset
        likenessJob = lifecycleScope.launch {
            val found = withContext(AppDispatchers.io) {
                val store = LikenessStore(app)
                if (!CopyMatch.needed(store, id, book.name, fresh)) return@withContext null
                val raw = (src as? HidingSource)?.inner ?: src
                val info = if (raw.comicInfoCostly()) {
                    if (paused || sharedHeld(book)) return@withContext null
                    withContext(AppDispatchers.background) { BookFactsReader.comicInfo(book, charset, cacheDir) } ?: return@withContext null
                } else {
                    runCatching { raw.comicInfo(cheapOnly = true) }.getOrNull()
                }
                ensureActive()
                val likeness = runCatching {
                    // A rebuild moves ComicBookInfo from a ZIP's comment into its ComicInfo: the copy then still matches.
                    val converted = if (!Remotes.isRemote(book.path) && book.isFile && ArchiveKind.sniff(book) == ArchiveKind.ZIP) {
                        ComicBookInfo.find(OutputMarks.commentOf(book))?.fields.orEmpty()
                    } else {
                        emptyList()
                    }
                    Likeness.of(info, (0 until raw.pageCount).map { raw.pageName(it) }, book.name, converted)
                }.getOrNull() ?: return@withContext null
                ensureActive()
                val match = CopyMatch.note(store, library, id, likeness, book.name, fresh) ?: return@withContext null
                // A book on this device still where it was, or not to be seen now, may be another of the same name; shares are not asked.
                val other = library.pathOf(match.id)?.takeUnless(Remotes::isRemote)
                val warning = when {
                    other == null -> null
                    File(other).isFile -> R.string.carry_over_still_there
                    !StorageAccess.granted(app) || StorageRoots.unmounted(app, other) -> R.string.carry_over_cannot_check
                    else -> null
                }
                Triple(store, match, Triple(likeness, raw.pageCount, warning))
            } ?: return@launch
            if (source !== src || file != book || bookId != id) return@launch
            val (store, match, mine) = found
            askCarryOver(store, match, BookRef(id, keptPath(id, book)), mine.first, mine.second, mine.third)
        }
    }

    /**
     * Asks whether book [to] takes over what is kept for [match], the book it is like,
     * with a [warning], if any, that they may be two books; carries it over and opens [to] again with it.
     */
    private fun askCarryOver(store: LikenessStore, match: LikenessStore.Row, to: BookRef, likeness: Likeness, pageCount: Int, warning: Int?) {
        val from = library.pathOf(match.id) ?: return
        val where = Crumbs.of(File(from).parent.orEmpty(), bookRoots).joinToString(" / ") { it.label }
        AlertDialog.Builder(this)
            .setTitle(R.string.carry_over_title)
            .setMessage(getString(R.string.carry_over_msg, File(from).name, where) + warning?.let { "\n\n" + getString(it) }.orEmpty())
            .setPositiveButton(R.string.carry_over) { _, _ ->
                if (book() != to) return@setPositiveButton
                stopAutoScroll()
                flushInPlace()
                saveHistory()
                lifecycleScope.launch {
                    AskedWrites.make { CopyMatch.carryOver(store, library, match, to, likeness, pageCount) }
                    if (book() != to) return@launch
                    // Opened again at the page its history now holds.
                    openJob?.cancel()
                    closeSource()
                    endDismissed = false
                    hideEndCard()
                    open()
                }
            }
            .setNegativeButton(R.string.carry_over_no, null)
            .showKeepingFullscreen()
    }

    /**
     * Checks [book]'s pages for slices once it shows: the seams of a shape that alone does
     * not settle it, or the sizes not known on open. The finding is kept for the book
     * ([keepSlices]); slices turn it to one column top to bottom at the page on screen,
     * unless a direction was chosen meanwhile. [sizes] null reads them all now.
     */
    private fun detectSlicesLater(book: File, src: PageSource, sizes: List<IntArray?>?) {
        slicesJob?.cancel()
        slicesChecked = true
        val choices = directionChoices
        val known = pageSizes
        slicesJob = lifecycleScope.launch {
            val found = withContext(AppDispatchers.io) {
                val job = coroutineContext.job
                val checked = keptSlices(book) ?: runCatching {
                    BookDirection.slices(src, sizes ?: BookDirection.sliceSizes(src, known, read = true)) { !job.isActive }
                }.getOrNull()?.also { if (job.isActive) keepSlices(book, it) }
                checked?.found
            }
            if (source !== src || file != book) return@launch
            if (found == null || choices != directionChoices || !maySlice()) {
                // Not slices of one strip: its tall pages may still be asked about.
                judgeTall(slicesDone = true)
                return@launch
            }
            tallAsk?.dismiss()
            slices = found
            showDetection()
            noteDetection()
        }
    }

    /** What [book]'s pages were found to be when checked for slices before, here or by the library; null when never. Blocking. */
    private fun keptSlices(book: File): Slices.Checked? {
        factsCache.load()
        val id = BookIds.known(book)
        // Found this session: the library's facts, read since, learn it too.
        BookDirection.checkedSlices(book)?.let { checked ->
            id?.let { factsCache.keepSlices(it, checked) }
            return checked
        }
        return factsCache.get(id)?.slices
    }

    /** Keeps what [book]'s pages were found to be, also with the library's facts of it, so the next open needs no check. Blocking. */
    private fun keepSlices(book: File, checked: Slices.Checked) {
        BookDirection.rememberSlices(book, checked)
        BookIds.known(book)?.let { factsCache.keepSlices(it, checked) }
    }

    /**
     * Starts [detectAfterOpen] when [contents] left a costly ComicInfo or an unread cover; not
     * while background reads of a share book are held back ([sharedHeld]).
     */
    private fun detectLater(book: File, src: PageSource, contents: BookDirection.Contents) {
        if (!BookDirection.hasCover(book) || sharedHeld(book)) return
        val coverPending = knownCover(book, src) == null && !DirectionDetection.outranksCover(contents.detected)
        if (!contents.complete || coverPending) detectAfterOpen(book, src, contents)
    }

    /**
     * What decides the direction before the first page shows, without decoding a page:
     * the library's facts of the book when it has them, else its cheap contents, then what its
     * cover told when looked at before ([knownCover]). Blocking.
     */
    private fun detectBeforeOpen(target: File, src: PageSource, siblings: List<File>): BookDirection.Contents {
        if (!BookDirection.hasCover(target)) return BookDirection.fromContents(target, src, siblings)
        factsCache.load()
        val contents = BookDirection.fromContents(target, src, siblings, factsCache.get(BookIds.known(target)))
        return contents.copy(detected = DirectionDetection.withCover(contents.detected, knownCover(target, src)?.half))
    }

    /**
     * What [book]'s cover, the first page of [src], told of reading direction before under the
     * cover-focus version of the cover text detector ([Thumbs.detector]): this session, else as
     * kept with its facts; null when never looked at under it.
     */
    private fun knownCover(book: File, src: PageSource): CoverFront? {
        val version = CoverText.version(Thumbs.detector(applicationContext).id)
        val page = HiddenPages.bookIndex(src, 0)
        return Thumbs.knownFront(book, page)?.takeIf { it.version == version }
            ?: factsCache.cover(BookIds.known(book), version)?.takeIf { it.page == page }
    }

    /** Keeps what [book]'s cover told, for this session and with the library's facts of it, so later opens need no look. Blocking. */
    private fun keepCover(book: File, front: CoverFront) {
        Thumbs.rememberFront(book, front)
        BookIds.known(book)?.let { factsCache.keepCover(it, front) }
    }

    /**
     * Once the book shows, finishes what [detectBeforeOpen] left: a ComicInfo too costly to
     * read first (read with the library's facts, through its own file handle, and kept for
     * them), then a wraparound cover's front half its barcode and text agree on. The book turns to the direction found
     * while the reader is still where it opened and has not chosen one; otherwise the
     * finding waits for the next open ([detectionNext]).
     */
    private fun detectAfterOpen(book: File, src: PageSource, before: BookDirection.Contents) {
        val openedAt = currentIndex
        val choices = directionChoices
        val charset = prefs.charset
        lateDetectionJob = lifecycleScope.launch {
            val found = withContext(AppDispatchers.io) {
                var contents = before.detected
                if (!before.complete) {
                    val facts = runCatching { BookFactsReader.read(book, charset, cacheDir) }.getOrNull()
                    ensureActive()
                    if (facts != null) {
                        // Seams checked this session settle what headers alone left open.
                        BookIds.find(book)?.let { id ->
                            factsCache.put(id, facts)
                            // Checked after the put: a check kept meanwhile ([keepSlices]) found these facts.
                            if (facts.slices == null) BookDirection.checkedSlices(book)?.let { factsCache.keepSlices(id, it) }
                        }
                        contents = facts.detected
                    }
                }
                if (DirectionDetection.outranksCover(contents)) return@withContext contents
                val detector = Thumbs.detector(applicationContext)
                val front = runCatching {
                    BookDirection.coverFrontOnce(src, knownCover(book, src), detector) { if (isActive) keepCover(book, it) }
                }.getOrNull()
                ensureActive()
                DirectionDetection.withCover(contents, front)
            }
            if (source !== src || file != book || choices != directionChoices) return@launch
            if (!prefs.detectDirection || folderDirection() || found == detection) return@launch
            // Continuous picked meanwhile stays, wherever the reader is.
            if (currentIndex != openedAt && !stripPicked) {
                detectionNext = found
                return@launch
            }
            detection = found
            showDetection()
            noteDetection()
        }
    }

    /** Closes the open book; with [keepLock], a page's screen lock stays for a recreated reader ([imageTurn]). */
    private fun closeSource(keepLock: Boolean = false) {
        // No page shows turned until the next book's: the screen goes back to the reader's own orientation.
        if (!keepLock) imageTurn.release(spreadRotation.user)?.let { requestedOrientation = it }
        suggestJob?.cancel()
        suggestJob = null
        suggestFor = null
        // Its buttons act on the book closed here.
        note.dismiss()
        listOnJob?.cancel()
        listOnJob = null
        lateDetectionJob?.cancel()
        lateDetectionJob = null
        repackJob?.cancel()
        repackJob = null
        // Closed with the book, unanswered: offered again on a later open.
        repackAsk?.let {
            repackAsk = null
            it.setOnDismissListener(null)
            it.dismiss()
        }
        // Its pages may be others once the book is open again.
        pageDialog?.dismiss()
        pageDialog = null
        likenessJob?.cancel()
        likenessJob = null
        slicesJob?.cancel()
        slicesJob = null
        sizesJob?.cancel()
        sizesJob = null
        sizesFound = null
        learnJob?.cancel()
        learnJob = null
        learnGathers = false
        learnRound++
        seamsJob?.cancel()
        seamsJob = null
        storeVisits()
        pageSeams = PageSeams.Found(0)
        pageStore = null
        shownSeams = pageSeams
        bookInfoJob?.cancel()
        bookInfoJob = null
        bookComicInfo = null
        markedJob?.cancel()
        markedJob = null
        bookMarked = null
        dropSeekPreviews()
        adapter?.release()
        adapter = null
        stripAheadJob?.cancel()
        stripAheadJob = null
        runCatching { stripAhead?.close() }
        stripAhead = null
        stripAheadFile = null
        stripAheadWatch = null
        stripAheadId = null
        stripAheadMarked = null
        stripAheadWay = null
        stripBase = 0
        runCatching { source?.close() }
        source = null
        pager.adapter = null
        vertical.adapter = null
    }

    /** Shows how much of a book on a share is fetched, from any thread, as whole percents. */
    private fun showFetched(done: Long, total: Long) {
        val percent = if (total <= 0) 0 else (done * 100 / total).toInt()
        if (percent == fetchedPercent) return
        fetchedPercent = percent
        runOnUiThread {
            fetched.text = getString(R.string.share_fetching, percent)
            fetched.visibility = if (percent < 100) View.VISIBLE else View.GONE
            shareAnswered()
        }
    }

    @Volatile
    private var fetchedPercent = -1

    /** When the wait on the share now timed began ([timeShareWait]), and for which item ([OPENING] while the book opens). */
    private var shareWaitFrom = 0L
    private var shareWaitItem = OPENING

    private val checkShareWait = Runnable { updateShareWait() }

    /** True while a book on a share opens with nothing fetched yet, or the item on screen shows nothing of a page it holds. */
    private fun blank(): Boolean {
        if (file !is RemoteFile || isFinishing) return false
        if (progress.visibility == View.VISIBLE) return fetched.visibility != View.VISIBLE
        return source != null && adapter?.blankAt(listItem()) == true
    }

    /**
     * Times a wait on the share from now, as a book on one starts to open ([item] is
     * [OPENING]) or another [item] comes on screen; the book's first item waits on from
     * when it began to open. [shareWait] shows once the wait lasts [SHARE_WAIT_NOTE_MS].
     */
    private fun timeShareWait(item: Int) {
        if (item == shareWaitItem && item != OPENING) return
        if (item == OPENING || shareWaitItem != OPENING) shareWaitFrom = SystemClock.uptimeMillis()
        shareWaitItem = item
        updateShareWait()
    }

    /**
     * Shows [shareWait] while the screen has been [blank] for [SHARE_WAIT_NOTE_MS] since
     * the wait began ([timeShareWait]) and a request of the reader's own ([asker]) has had
     * no answer for [SHARE_SILENT_MS]; checks again every [SHARE_WAIT_CHECK_MS] while blank,
     * so it comes when the share stalls and goes as soon as data arrives.
     */
    private fun updateShareWait() {
        handler.removeCallbacks(checkShareWait)
        if (file !is RemoteFile) {
            shareWait.visibility = View.GONE
            return
        }
        val left = shareWaitFrom + SHARE_WAIT_NOTE_MS - SystemClock.uptimeMillis()
        if (left > 0 && shareWait.visibility != View.VISIBLE) {
            handler.postDelayed(checkShareWait, left)
            return
        }
        val blank = blank()
        val waiting = blank && Remotes.silentFor(asker) >= SHARE_SILENT_MS
        shareWaitSpinner.visibility = if (progress.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        shareWait.visibility = if (waiting) View.VISIBLE else View.GONE
        if (blank) handler.postDelayed(checkShareWait, SHARE_WAIT_CHECK_MS)
    }

    /** Hides [shareWait] at once when what it waited for arrived. */
    private fun shareAnswered() {
        if (shareWait.visibility == View.VISIBLE) updateShareWait()
    }

    /** Why [book] could not be opened, as the user can act on it. */
    private fun openFailure(error: Throwable?, book: File): String = when (error) {
        is NestedArchives.StorageException -> getString(R.string.error_open_storage)
        is RemoteCache.TooLargeException -> getString(R.string.error_open_too_large)
        is RemoteException -> if (error.reason == RemoteException.Reason.MISSING || error.reason == RemoteException.Reason.UNKNOWN_SHARE) {
            getString(R.string.open_location_failed)
        } else {
            val name = StorageRoot.of(book.absolutePath, bookRoots)?.name.orEmpty()
            getString(LocationSheet.failureTextNamed(error, LocationSheet.shareAt(book.absolutePath)), name)
        }
        else -> getString(R.string.error_open)
    }

    /**
     * The books read on from one to the next around [f], [f] among them. Listing its folder on a share
     * tells [f]'s stat as it is now, so one replaced since is not taken for the one before; where the
     * listing fails or lacks it, [f] is asked for itself ([RemoteFile.refresh]). Blocking.
     */
    private fun siblingChapters(f: File): List<File> = listSiblings(f).orEmpty().with(f)

    private fun List<File>.with(f: File) = if (any { it.absolutePath == f.absolutePath }) this else this + f

    /** [siblingChapters], without [f] when it is not there; null when its folder cannot be listed. */
    private fun listSiblings(f: File): List<File>? {
        val dir = f.parentFile ?: return null
        Remotes.siblings(f.path)?.let { listed -> return listed.map { Remotes.file(it) } }
        val files = dir.listFiles()
        if (f is RemoteFile && files?.any { it.path == f.path } != true) f.refresh()
        return files?.filter { it.isFile && !HiddenNames.isHidden(it) && Formats.isOpenable(it.name) }
            ?.sortedWith(compareBy(NaturalOrder) { it.name })
    }

    /**
     * What to open for chapter [gone], reached from the one named [from] as it was renamed, converted or
     * deleted: its new file where only the extension changed, else the next book on the way from there. Null
     * when it is there or nothing is left that way, or opening that would ask first ([LargeBookWarning]). Blocking.
     */
    private fun insteadOf(gone: File, from: String): File? {
        val left = listSiblings(gone) ?: return null
        if (left.any { it.absolutePath == gone.absolutePath }) return null
        val order = if (NaturalOrder.compare(gone.name, from) >= 0) NaturalOrder else NaturalOrder.reversed()
        val onward = left.filter { order.compare(it.name, from) > 0 }.sortedWith(compareBy(order) { it.name })
        val other = onward.firstOrNull { it.nameWithoutExtension == gone.nameWithoutExtension }
            ?: onward.firstOrNull { order.compare(it.name, gone.name) > 0 }
        return other?.takeUnless { LargeBookWarning.wouldHold(prefs, it) }
    }

    /** Shows the opened book [src] at the page asked for, by its [second] half where split in two. */
    private fun setup(src: PageSource, second: Boolean) {
        val requested = intent.getIntExtra(EXTRA_PAGE, -1)
        val start = startOf(src.pageCount, bookId)
        // Used once: a later reopen sets it again, and anything else starts from history.
        intent.removeExtra(EXTRA_PAGE)
        intent.removeExtra(EXTRA_FROM)
        currentIndex = start.page.coerceIn(0, src.pageCount - 1)
        // Come back to from the next chapter: the end card waits for a move past the end,
        // and the chapter counts as read only once its last page is reached again.
        if (requested == LAST_PAGE) {
            endDismissed = true
            landedAtEnd = true
        }
        // A page split in halves ends on its second one.
        secondHalfOf = if (second || requested == LAST_PAGE) currentIndex else -1
        pairedPage = -1
        bookChapters = chaptersOf(src)
        seenPages.clear()
        takeCounted(src)
        counted = null
        scansReleased = false
        handler.removeCallbacks(releaseScans)
        handler.postDelayed(releaseScans, SCAN_HOLD_MS)
        attach()
        // Come back to from the next chapter, a tall last page shows from its bottom, as one turned back to.
        if (requested == LAST_PAGE) adapter?.landTall(currentItem, atBottom = true)
        prepareStripAhead()
        judgeTall()
        syncSheet()

        // Carrying an auto-scroll run into the next chapter must survive the reload.
        if (keepAutoScroll) {
            keepAutoScroll = false
            startAutoScroll()
        }

        // Recorded on opening, so the library's "Recent" row follows at once.
        saveHistory()
        if (start.ask) askStartPage(start.page, src.pageCount)
    }

    /**
     * Where book [id] of [count] pages opens ([ResumeMode.start]): page [requested] when asked
     * for (0 or more), else as its history says, one left at its end starting over
     * ([HistoryItem.placeOf]). For [KEPT_PAGE] it never asks, for [LEFT_PAGE] it resumes whatever the setting says.
     */
    private fun startOf(count: Int, id: BookId?, requested: Int = intent.getIntExtra(EXTRA_PAGE, -1)): ResumeMode.Start {
        val saved = id?.let { library.historyFor(it) }?.placeOf(count) ?: 0
        val mode = if (requested == LEFT_PAGE) ResumeMode.YES else prefs.resumeMode
        val start = mode.start(requested, saved, count, finished = id != null && library.isFinished(id))
        return if (requested == KEPT_PAGE) start.copy(ask = false) else start
    }

    /** True when book [id], reached from another chapter, opens past its first page. */
    private fun resumes(id: BookId?): Boolean = id != null && startOf(library.historyFor(id)?.total ?: 0, id, KEPT_PAGE).page > 0

    /** Page [page] of a book opened again, by its [second] half where split in two. */
    private class Landing(val page: Int, val second: Boolean)

    /**
     * Where [c] lands in [src], [target] opened with names read in [charset]: its pages moved
     * with their entries when the names read in another charset reorder them ([PageMoves]),
     * then counted without the pages hidden now. Blocking.
     */
    private fun carriedPage(c: Carry, target: File, charset: String?, src: PageSource): Landing {
        val moves = if (c.charset == null || charset == null || c.charset == charset) null else runCatching {
            val before = PageSources.pageKeys(target, c.charset, cacheDir)
            val after = PageSources.pageKeys(target, charset, cacheDir)
            if (before == null || after == null) null else PageMoves.of(before, after)
        }.getOrNull()
        fun now(page: Int) = moves?.getOrNull(page)?.takeIf { it >= 0 } ?: page
        fun shows(page: Int) = HiddenPages.shownIndex(src, page).let { it < src.pageCount && HiddenPages.bookIndex(src, it) == page }
        val page = now(c.page)
        val beside = if (c.beside >= 0) now(c.beside) else -1
        val to = if (!shows(page) && beside >= 0 && shows(beside)) beside else page
        // Another page in a hidden one's place shows from its start.
        return Landing(HiddenPages.shownIndex(src, to).coerceIn(0, src.pageCount - 1), c.second && shows(page))
    }

    /**
     * Reads the sizes [sizes] lacks of the pages a book opens on, the [Spreads.LANDSCAPE_SAMPLE]
     * pages nearest page [at], from their headers where that is cheap ([PageSource.cheapSizes]),
     * so a tall page or spread among them is laid out as one from the start and enough sizes
     * are known to tell a landscape book. Blocking.
     */
    private fun sizeOpening(src: PageSource, sizes: Array<IntArray?>, at: Int) {
        if (!src.cheapSizes) return
        val from = (at - Spreads.LANDSCAPE_SAMPLE / 2).coerceAtMost(sizes.size - Spreads.LANDSCAPE_SAMPLE).coerceAtLeast(0)
        for (i in from until minOf(sizes.size, from + Spreads.LANDSCAPE_SAMPLE)) {
            if (sizes[i] == null) sizes[i] = runCatching { src.pageSize(i) }.getOrNull()
        }
    }

    /**
     * The resume / first-page choice offered when a chapter has saved progress. With
     * "Don't ask again" ticked the answer becomes the "Resume where I left off" setting.
     */
    private fun askStartPage(saved: Int, count: Int) {
        val percent = ((saved + 1) * 100f / count).toInt().coerceIn(1, 100)
        val extra = layoutInflater.inflate(R.layout.dialog_resume, null)
        extra.findViewById<TextView>(R.id.dialog_message).text = getString(R.string.resume_progress, saved + 1, count, percent)
        val dontAsk = extra.findViewById<CheckBox>(R.id.resume_dont_ask)
        fun answer(resume: Boolean) {
            prefs.resumeMode = prefs.resumeMode.afterAnswer(resume, dontAsk.isChecked)
            // Already there, or where the book, opened again meanwhile, puts that page now.
            goTo(if (resume) currentIndex else 0)
        }
        AlertDialog.Builder(this)
            .setTitle(chapterLabel(file!!))
            .setView(extra)
            .setPositiveButton(R.string.resume_page) { _, _ -> answer(resume = true) }
            .setNegativeButton(R.string.first_page) { _, _ -> answer(resume = false) }
            .showKeepingFullscreen()
    }

    // ------------------------------------------------------------------ spreads

    /**
     * A book's pages as [store]d, their [names], the [sizes] known of them (null where unknown),
     * the [marks] of its ComicInfo (null: left to [readMarked]), what the spread engine finds in all three, the [seams] between
     * its pages checked before, and the pages [seen] before.
     */
    private class KnownPages(
        val store: StoredPages,
        val sizes: Array<IntArray?>,
        val marks: List<Spreads.Mark?>?,
        val analysis: Spreads.Analysis,
        val seams: PageSeams.Found,
        val seen: BitSet
    ) {
        val names: List<String?> get() = store.names
    }

    /**
     * Reads [book]'s embedded Emanata data into the library once per Book ID ([EmbeddedSeed]):
     * it fills only what [id] keeps nothing for. Through [raw], the book with no page hidden; a
     * ComicInfo.xml stored after the pages of a solid archive is left for a later open. Blocking.
     */
    private fun seedEmbedded(book: File, id: BookId, raw: PageSource) {
        unreadSeed(id, raw)?.apply(library, BookRef(id, keptPath(id, book)), raw.pageCount, storedPages(book, raw))
    }

    /** The embedded data of book [id], opened as [raw], that [seedEmbedded] reads in; null once it did, or while it cannot. Blocking. */
    private fun unreadSeed(id: BookId, raw: PageSource): EmbeddedSeed? {
        if (library.embedSeeded(id)) return null
        val entries = runCatching { raw.archiveEntries() }.getOrNull() ?: return null
        if (entries.none { ComicInfo.isComicInfo(it.path) } || raw.comicInfoCostly(ownOnly = true)) return null
        val info = runCatching { raw.comicInfo(cheapOnly = true) }.getOrNull() ?: return null
        val names = List(raw.pageCount) { runCatching { raw.pageName(it) }.getOrNull() }
        return EmbeddedSeed.of(info, names, entries, BookIds.xxh3) ?: EmbeddedSeed()
    }

    /** What is stored of the pages of [book], opened as [src]. */
    private fun storedPages(book: File, src: PageSource) =
        StoredPages(PageSizes(PageSizes.dirIn(cacheDir)), PageSeams(PageSeams.dirIn(cacheDir)), PreviewStore.bookId(book), src)

    /** [src], book [id] opened, without the pages hidden in it, nor its scanner tag pages while those are hidden. What is kept for it goes by [src]'s pages from now on. */
    private fun hiding(id: BookId?, src: PageSource): PageSource {
        if (id != null) library.countPages(id, src.pageCount)
        return HiddenPages.wrap(src, library.hiddenPages(id), prefs.hideScannerTags)
    }

    /**
     * The page names of [src], the sizes, seams and pages seen stored for them, what its
     * ComicInfo says of them where that is cheap to read, and their [Spreads.classify], with the
     * sizes of the pages the book opens on at [opening] read first ([sizeOpening]), so a spread
     * there is laid out as one from the start. On a share, a book opening as a [strip], or with
     * every size known, does not wait for a ComicInfo that may take a request of its own. Blocking.
     */
    private suspend fun knownSizes(book: File, src: PageSource, opening: Int = -1, strip: Boolean = false): KnownPages {
        val store = storedPages(book, src)
        val sizes = store.readSizes()
        if (opening >= 0) Traces.section("open: sizes of the first pages") { sizeOpening(src, sizes, opening) }
        val later = opening >= 0 && book is RemoteFile && (strip || sizes.none { it == null }) && !src.comicInfoAtHand()
        val marks = if (later) null else PageMarks.read(src)
        return KnownPages(store, sizes, marks, classify(store.names, sizes, marks.orEmpty()), store.readSeams(), withContext(seenIo) { store.readSeen() })
    }

    /** What the spread engine finds in page [names] of [sizes] and [marks]. Blocking on long books. */
    private fun classify(names: List<String?>, sizes: Array<IntArray?>, marks: List<Spreads.Mark?>): Spreads.Analysis =
        Spreads.classify(names.map { it.orEmpty() }, sizes.toList(), marks)

    /** What the spread engine finds in the open book [src]'s pages [names] of [sizes], by its marks as they are known once done ([takeMarks]). */
    private suspend fun classified(src: PageSource, names: List<String?>, sizes: Array<IntArray?>): Spreads.Analysis {
        while (true) {
            val marks = pageMarks
            val found = withContext(AppDispatchers.io) { classify(names, sizes, marks) }
            if (marks === pageMarks || source !== src) return found
        }
    }

    /** Takes [marks], what [src]'s ComicInfo says of its pages, read once the book showed, and lays it out again when they change its spreads. */
    private suspend fun takeMarks(src: PageSource, marks: List<Spreads.Mark?>) {
        if (source !== src || marks.isEmpty()) return
        pageMarks = marks
        while (true) {
            val sizes = pageSizes.copyOf()
            val found = classified(src, pageNames, sizes)
            if (source !== src) return
            // Sizes read meanwhile count too.
            if (!pageSizes.contentEquals(sizes)) continue
            analysis = found
            layoutStale = true
            relayout()
            return syncAiShape()
        }
    }

    /** Takes the [known] pages of the open book as what the spread engine reads. */
    private fun showPages(known: KnownPages) {
        pageBounds = PageBounds()
        pageNames = known.names
        pageStore = known.store
        pageSizes = known.sizes
        pageMarks = known.marks.orEmpty()
        takeSpreadChoices()
        analysis = known.analysis
        pageSeams = known.seams
        seamsMissed.clear()
        shownSeams = pageSeams
        seamsSettling = true
        openedPage = -1
        visitedPages.clear()
        visitedPages.or(known.seen)
        storedVisits = visitedPages.cardinality()
        keepVisits = !known.seen.isEmpty || known.seams.anyChecked
        shownVisits = 0
        tallPages = findTallPages()
        syncAiSizes()
        // Left open as the reader went on into this book.
        syncSheet()
    }

    /**
     * True for [book] on a share while background reads of it are held back, on a metered connection
     * or a slow share ([NetPolicy], [NetWork.OTHER]): they wait.
     */
    private fun sharedHeld(book: File, rules: NetRules = NetPolicy.rules): Boolean = book is RemoteFile && !NetPolicy.mayAt(NetWork.OTHER, book.path, rules)

    /**
     * Reads the sizes [book]'s pages lack from their headers, in the background and from
     * the page on screen outward, stores them, and lays the book out again when they
     * change its spreads. Skipped where that would unpack the whole book
     * ([PageSource.cheapSizes]), while battery saver pauses scans ([Thrift.pausedScans]), and
     * for a book on a share holding back background reads ([sharedHeld]).
     */
    private fun scanSizes(book: File, src: PageSource) {
        val previous = sizesJob
        previous?.cancel()
        if (!src.cheapSizes || pageSizes.none { it == null } || applied.thrift.pausedScans || sharedHeld(book)) return
        val names = pageNames
        val store = pageStore ?: return
        val sizes = pageSizes.copyOf()
        val from = currentIndex
        sizesJob = lifecycleScope.launch {
            // A scan stopped before keeps what it found ([sizesFound]): none of it is read again.
            previous?.join()
            sizesFound?.takeIf { it.first === src }?.second?.forEachIndexed { i, s -> if (s != null && i < sizes.size && sizes[i] == null) sizes[i] = s }
            sizesFound = src to sizes
            val known = sizes.count { it != null }
            val scanned = withContext(AppDispatchers.io) {
                val job = coroutineContext.job
                if (!PageSizes.scan(src, sizes, from) { !job.isActive }) {
                    if (sizes.count { it != null } > known) store.writeSizes(sizes)
                    return@withContext false
                }
                store.writeSizes(sizes)
                true
            }
            if (!scanned) return@launch
            val found = classified(src, names, sizes)
            if (source !== src || file != book) return@launch
            pageSizes = sizes
            analysis = found
            layoutStale = true
            updateTallPages()
            relayout()
            judgeTall()
            syncAiSizes()
        }
    }

    /** Scans the open book's page sizes and seams once, after its first page shows ([scansReleased]), judges it for a model to suggest, and asks what follows it. */
    private fun startScans() {
        if (scansReleased) return
        scansReleased = true
        handler.removeCallbacks(releaseScans)
        val src = source ?: return
        val book = file ?: return
        scanSizes(book, src)
        checkSeams()
        suggestAi(book, src)
        listOn(book, src)
    }

    /** Runs [block] once the next frame is drawn, should [src] still be the book open. */
    private fun afterNextDraw(src: PageSource, block: () -> Unit) {
        Choreographer.getInstance().postFrameCallback { handler.post { if (source === src) block() } }
    }

    /**
     * Takes the size page [page] showed when it loaded, in a book whose sizes are not
     * scanned ([PageSource.cheapSizes]): after [LEARN_DELAY_MS], all sizes learned so far
     * are stored and the book is laid out again when they change its spreads.
     */
    private fun learnSize(page: Int) {
        val src = source ?: return
        val book = file ?: return
        val store = pageStore ?: return
        if (mode != MODE_PAGED || src.cheapSizes || page !in pageSizes.indices || pageSizes[page] != null) return
        pageSizes[page] = src.loadedSize(page) ?: return
        if (learnGathers) return
        learnGathers = true
        learnJob = lifecycleScope.launch {
            delay(LEARN_DELAY_MS)
            // Sizes learned from here on start a round of their own.
            learnGathers = false
            val round = ++learnRound
            val names = pageNames
            val sizes = pageSizes.copyOf()
            withContext(AppDispatchers.io) { store.writeSizes(sizes) }
            val found = classified(src, names, sizes)
            if (round != learnRound || source !== src || file != book) return@launch
            analysis = found
            layoutStale = true
            updateTallPages()
            relayout()
            judgeTall()
            syncAiSizes()
        }
    }

    // ------------------------------------------------------------------ tall pages

    /** The tall pages among the open book's known sizes, for the threshold set and this screen's shape. */
    private fun findTallPages(): Set<Int> = TallPages.of(pageSizes.toList(), prefs.tallThreshold, ScreenShape.portraitAspect(this))

    /** Takes the open book's tall pages anew: paged reading shows them alone, at fit width, from their top. */
    private fun updateTallPages() {
        val found = findTallPages()
        if (found == tallPages) return
        tallPages = found
        layoutStale = true
        adapter?.tallPages = if (mode == MODE_PAGED) found else emptySet()
    }

    /** True when [book] is a loose image, judged and answered for with the images of its folder. */
    private fun looseImage(book: File) = Formats.typeOf(book.name) == EntryType.IMAGE

    /** Whether [book] of [id] reads as a strip, as answered before for it, or for its folder when it is a loose image; null when never asked. */
    private fun keptTallStrip(book: File, id: BookId?): Boolean? =
        if (looseImage(book)) book.parent?.let { library.folderTallStrip(it) } else id?.let { library.tallStrip(it) }

    /** Takes whether the open book is kept as a strip; true when it is not shown by that, or still asked about. */
    private fun takeTallStrip(): Boolean {
        val strip = favoriteFile()?.let { keptTallStrip(it, bookId) } ?: return false
        if (tallJudged && tallAsk == null && strip == tallStrip) return false
        tallAsk?.dismiss()
        tallStrip = strip
        tallJudged = true
        layoutPicked = true
        if (!strip) stripPicked = false
        return true
    }

    /** Keeps [strip] as the answer for the open book, or for its folder when it is a loose image. */
    private fun keepTallStrip(strip: Boolean) {
        val book = favoriteFile() ?: return
        if (looseImage(book)) book.parent?.let { library.setFolderTallStrip(it, strip) } else book()?.let { library.setTallStrip(it, strip) }
    }

    /**
     * Asks once whether the open book reads as a continuous strip when at least half its
     * pages of known size are tall ([TallPages.mostlyTall]): a book once the sizes of
     * [TallPages.FOLDER_SAMPLE] pages, or all, are known; a loose image by the images nearest
     * it in its folder. Never asked where the folder keeps a layout or direction, a layout
     * was picked, slices read as one already, or the book shows as a strip anyway; nor
     * before its pages are checked for slices, unless [slicesDone].
     */
    private fun judgeTall(slicesDone: Boolean = false) {
        val src = source ?: return
        val book = file ?: return
        if (!mayAskTall(slicesDone)) return
        if (looseImage(book)) {
            if (tallJob?.isActive == true) return
            val images = chapters.filter { looseImage(it) }
            val at = images.indexOfFirst { it.absolutePath == book.absolutePath }
            if (at < 0) return
            val threshold = prefs.tallThreshold
            val aspect = ScreenShape.portraitAspect(this)
            tallJob = lifecycleScope.launch {
                val verdict = withContext(AppDispatchers.io) {
                    val sizes = TallPages.nearest(images.size, at).map { i ->
                        ensureActive()
                        runCatching { headerSize(images[i]) }.getOrNull()
                    }
                    TallPages.mostlyTall(sizes, threshold, aspect)
                } ?: return@launch
                // What was found while the sizes were read may settle it first.
                if (source !== src || file != book || !mayAskTall(slicesDone)) return@launch
                tallJudged = true
                if (verdict) askTallStrip()
            }
            return
        }
        if (pageSizes.count { it != null } < minOf(src.pageCount, TallPages.FOLDER_SAMPLE)) return
        val verdict = TallPages.mostlyTall(pageSizes.toList(), prefs.tallThreshold, ScreenShape.portraitAspect(this)) ?: return
        tallJudged = true
        if (verdict) askTallStrip()
    }

    /**
     * True while the open book may still be asked whether it reads as a strip: not asked
     * yet, no folder layout or direction, no layout picked, no slices reading as one, not
     * shown continuous top to bottom already, and its slices checked unless [slicesDone].
     */
    private fun mayAskTall(slicesDone: Boolean): Boolean {
        if (tallJudged || folderLayout != null || layoutPicked || slices != null) return false
        if (!slicesDone && slicesJob?.isActive == true) return false
        return !(mode == MODE_CONTINUOUS && readingDir == DIR_TTB)
    }

    /** `[width, height]` of image [file] from its header alone. Blocking. */
    private fun headerSize(file: File): IntArray? =
        if (file is RemoteFile) Remotes.inputStream(file.path).use { Decoders.headerSize(it) } else Decoders.size(file)

    /** "Tall pages: read as a continuous strip?" Yes reads the book continuous top to bottom; either answer is kept. */
    private fun askTallStrip() {
        val book = file
        var answered = false
        fun answer(strip: Boolean) {
            if (answered || file != book) return
            answered = true
            keepTallStrip(strip)
            layoutPicked = true
            if (!strip) return
            tallStrip = true
            showDetection()
        }
        tallAsk = AlertDialog.Builder(this)
            .setMessage(R.string.tall_strip_ask)
            .setPositiveButton(R.string.tall_strip_yes) { _, _ -> answer(true) }
            .setNegativeButton(R.string.tall_strip_no) { _, _ -> answer(false) }
            .setOnCancelListener { answer(false) }
            .setOnDismissListener { tallAsk = null }
            .showKeepingFullscreen()
    }

    /**
     * Keeps continuous, picked for every book, for the open one itself where its contents tell left
     * or right: that would page it, now or on its next open.
     */
    private fun keepPickedStrip() {
        val found = found()?.direction?.key
        if (!stripPicked || chosenMode != MODE_CONTINUOUS || tallStrip || folderScope() || folderDirection()) return
        if (!prefs.detectDirection || found == null || found == DIR_TTB) return
        tallStrip = true
        tallJudged = true
        keepTallStrip(true)
    }

    /** Lets the open book follow the layout the reader picks instead of reading as a strip, and keeps that. */
    private fun leaveTallStrip() {
        if (!tallStrip) return
        tallStrip = false
        keepTallStrip(false)
    }

    /**
     * How items map to pages: in paged reading, the spread engine's pairs in two-page
     * mode, or each page with spreads in one file split in halves ([SpreadDisplay.SPLIT]),
     * left or right, or with spreads in two files shown as one ([SpreadDisplay.MERGE]);
     * otherwise a page an item. Seams shown so far ([shownSeams]) settle pairs and merges.
     * Inserted pages the reader hides ([Prefs.insertedPages]) are in no item, but those [staying];
     * left or right, a wraparound cover may show by its front alone ([Prefs.coverFronts]).
     */
    private fun buildLayout(choices: SpreadOverrides = spreadChoices, staying: Set<Int> = emptySet()): PageLayout {
        val rtl = readingDir == "rtl"
        val a = analysis
        if (mode != MODE_PAGED || a == null) return PageLayout(spread, rtl)
        visit(currentIndex)
        shownVisits = visitedPages.cardinality()
        val options = spreadOptions(choices, staying)
        val laid = lay(a, options, Spreads.leftOut(a, options), rtl)
        return if (prefs.coverFronts && !topToBottom()) laid.showingFronts(a.wraparounds(), a.size) else laid
    }

    /** The items of [buildLayout] for the pages [a] with [options], less those [leftOut], each cover whole. */
    private fun lay(a: Spreads.Analysis, options: Spreads.Options, leftOut: Set<Int>, rtl: Boolean): PageLayout {
        fun of(views: List<IntArray>) = PageLayout.of(views, spread = true, rtl = rtl, joined = Spreads.joined(views, options), leftOut = leftOut)
        if (spread) return of(Spreads.pair(a, options))
        val sideways = !topToBottom()
        if (sideways && spreadDisplay == SpreadDisplay.SPLIT && (0 until a.size).any { a.splittable(it) }) {
            return PageLayout.split(a.size, rtl, leftOut) { a.splittable(it) }
        }
        if (sideways && spreadDisplay == SpreadDisplay.MERGE && (!ignoreSeams || options.paired.isNotEmpty())) {
            val views = Spreads.merge(a, options)
            if (views.any { it.size > 1 }) return of(views)
        }
        return if (leftOut.isEmpty()) PageLayout(false, rtl) else PageLayout.split(a.size, rtl, leftOut) { false }
    }

    /**
     * The pages a layout changing on its own ([relayout]) leaves in though the reader hides
     * inserted ones: those on screen and, once a page was turned ([seamsSettling]), before it.
     */
    private fun staying(): Set<Int> {
        val count = source?.pageCount ?: 0
        if (prefs.insertedPages != InsertedPages.HIDE || count == 0) return emptySet()
        val item = layout.itemOf(currentIndex)
        val first = if (seamsSettling) layout.firstPage(item) else 0
        return (first..layout.slots(item, count).max()).filterTo(HashSet()) { layout.shownPage(it) == it }
    }

    /** The first pages of the seams that decide which inserted pages the reader hides; none unless hidden here. */
    private fun hidingSeams(): Set<Int> {
        val a = analysis
        return if (a == null || mode != MODE_PAGED || prefs.insertedPages != InsertedPages.HIDE) emptySet() else Spreads.besideInserted(a)
    }

    /** The spread engine's options for the open book with its spread [choices] (counted in pages shown) and the seams shown so far. */
    private fun spreadOptions(choices: SpreadOverrides, staying: Set<Int>): Spreads.Options {
        val visited = visitedPages.stream().boxed().collect(Collectors.toSet())
        val seams = if (seamsRead()) shownSeams.of(readingDir == "rtl") else emptyList()
        val inserted = prefs.insertedPages
        // Read even where pages neither pair nor join by them: a page is hidden only once they tell.
        val runsOn = if (inserted == InsertedPages.HIDE) shownSeams.runsOn() else emptyList()
        return Spreads.Options(firstAlone(), seams, visited, tallPages + choices.alone, choices.paired, inserted, prefs.pairVariants, runsOn, staying)
    }

    /** True when the open book shows its first page alone: its own choice, else "First page alone" ([Prefs.coverAlone]). */
    private fun firstAlone(): Boolean = ownFirstAlone ?: prefs.coverAlone

    /** True when pages may pair or join by their seams ([Prefs.joinSpreads]) read left or right, in a book not ignoring them. */
    private fun seamsRead() = prefs.joinSpreads && !topToBottom() && !ignoreSeams

    /** True when the open book's layout reads its seams: paged left or right, two pages a screen or spreads merged. */
    private fun seamsUsed() = mode == MODE_PAGED && seamsRead() && (spread || spreadDisplay == SpreadDisplay.MERGE)

    /** Lays the open book out again with seams read or not, as [Prefs.joinSpreads] and [ignoreSeams] now say. */
    private fun applyJoinSpreads() {
        if (!seamsRead()) seamsJob?.cancel()
        shownSeams = pageSeams
        if (buildLayout().sameAs(layout)) updateSpreadRotation() else attach()
        checkSeams()
    }

    /**
     * Checks the seams between the open book's pages that its layout may read, one at a
     * time in the background ([AppDispatchers.background]), nearest the page on screen
     * first: those within [SEAM_WINDOW] pages, again as the reader moves on, and beyond
     * them those of pages read alone ([PageSource.cheapSizes]) as JPEG ([Decoders.cheapSidesNamed]).
     * They are kept for the book ([PageSeams]), and the book is laid out again whenever they
     * change it. While battery saver pauses scans ([Thrift.pausedScans]), only those within
     * [SEAM_WINDOW] pages are checked: the screens being read need them; likewise for a book on
     * a share holding back background reads ([sharedHeld]).
     * A page's sides come from its decode for the reader ([PageSource.decodedSides]), checked at
     * once and first; only a JPEG page read alone is read for them before that, in rounds that
     * start once no page decodes for the reader ([PageAdapter.awaitIdle]). Other pages, and every
     * page of a solid archive, wait for the reader to decode them ([onLoaded][PageAdapter]): never
     * a second decode of a page. A book whose JPEG pages decode whole for their sides
     * ([PageSource.dearSides]: progressive) stops being read for them after the first round.
     * The seams beside inserted pages to hide ([hidingSeams]) are checked whatever the layout reads,
     * and those few pages read for them in any format where each is read alone.
     */
    private fun checkSeams() {
        val src = source ?: return
        val book = file ?: return
        val a = analysis ?: return
        val store = pageStore ?: return
        if (!scansReleased || seamsJob?.isActive == true || src.isVector) return
        val hiding = hidingSeams()
        val all = seamsUsed()
        if (!all && hiding.isEmpty()) return
        val names = pageNames
        val far = !applied.thrift.pausedScans && !sharedHeld(book)
        // Pages are read for their sides until one decodes whole for them: the job then ends and the next waits for decodes.
        val strips = !src.dearSides
        val readable = { i: Int -> src.cheapSizes && (strips && Decoders.cheapSidesNamed(names.getOrNull(i)) || i in hiding || i - 1 in hiding) }
        val cheap = { i: Int -> far && readable(i) }
        val ready = { i: Int -> readable(i) || src.decodedSides(i) != null }
        val read = { i: Int -> src.decodedSides(i) == null || src.decodedSides(i + 1) == null }
        // Those with both sides decoded first (the sort keeps the order within each).
        val pages = PageSeams.unchecked(a, pageSeams, currentIndex, SEAM_WINDOW, cheap)
            .filter { (all || it in hiding) && ready(it) && ready(it + 1) && (it !in seamsMissed || !read(it)) }.sortedBy(read)
        if (pages.isEmpty()) return
        val found = pageSeams.copy()
        val checked = object : PageSource by src {
            override fun sides(index: Int) = src.decodedSides(index) ?: if (readable(index)) src.sides(index) else null
        }
        seamsJob = lifecycleScope.launch {
            var at = 0
            var batch = SEAM_FIRST
            while (at < pages.size) {
                val next = pages.subList(at, minOf(pages.size, at + batch))
                if (next.any(read)) {
                    // A replaced adapter, released, no longer waits: the one after it is asked too.
                    while (true) adapter?.takeIf { it.decoding }?.awaitIdle() ?: break
                }
                if (source !== src) return@launch
                val missed = HashSet<Int>()
                val done = withContext(AppDispatchers.background) {
                    val job = coroutineContext.job
                    // A page found to decode whole for its sides ends the batch: the rest wait for decodes.
                    val dear = { strips && src.dearSides }
                    Traces.section({ "seam check ${next.size} pages" }) { PageSeams.check(checked, next, found, dear, missed) { !job.isActive } }.also { ok ->
                        if (ok) store.writeSeams(found)
                    }
                }
                if (!done || source !== src || file != book) return@launch
                seamsMissed += missed
                pageSeams = found.copy()
                relayout()
                at += next.size
                batch = SEAM_BATCH
                if (strips && src.dearSides) break
            }
            seamsJob = null
            // Where only nearby seams are checked, the reader may have moved on meanwhile.
            checkSeams()
        }
    }

    /**
     * Lays the book out with what changed on its own since the layout was made: seams
     * found, pages the reader reached ([visitedPages]), sizes learned ([layoutStale]).
     * Not during a swipe or a zoom, which waits for the next page or call, nor a brightness drag, which waits for its end.
     * Once the reader turned a page ([seamsSettling]) in a layout that pairs pages or reads seams, the
     * screen shown and those before it keep their pages ([PageLayout.keeping]), but for
     * one pairing a page now known to be wide; only the pages after it re-pair. No inserted
     * page to hide goes from them either ([staying]). A layout the reader asks for takes them all ([attach]).
     */
    private fun relayout() {
        if (!layoutStale && shownSeams === pageSeams && shownVisits == visitedPages.cardinality()) return
        val shown = shownSeams
        val visits = shownVisits
        shownSeams = pageSeams
        layoutStale = false
        val next = buildLayout(staying = staying())
        if (next.sameAs(layout)) {
            updateSpreadRotation()
            return
        }
        if (pager.scrollState != ViewPager2.SCROLL_STATE_IDLE || adapter?.zoomed() == true || brightnessDragged) {
            shownSeams = shown
            shownVisits = visits
            layoutStale = true
            return
        }
        if (seamsSettling || !seamsUsed() && !spread) return attach(fresh = false)
        val count = source?.pageCount ?: return
        val a = analysis ?: return
        val item = layout.itemOf(currentIndex)
        val paired = layout.firstPairing(item, count) { a.wide(it) }
        val kept = layout.keeping(if (paired >= 0) paired - 1 else item, next, count)
        if (kept.sameItems(layout, count)) return updateSpreadRotation()
        attach(fresh = false, laid = if (kept.sameItems(next, count)) next else kept)
    }

    /** Shows the open book's first page alone, or pairs it, kept as the book's own choice ([Library.setFirstPageAlone]). */
    private fun setFirstAlone(value: Boolean) {
        val ref = favoriteFile()?.let { book() }
        if (ref != null && value != firstAlone()) {
            ownFirstAlone = value
            library.setFirstPageAlone(ref, value)
            attach()
        }
        syncSheet()
    }

    /**
     * Adds [page] to [visitedPages]; true when it is new there. New pages are stored
     * [VISITS_DELAY_MS] after the last of them ([storeVisits]).
     */
    private fun visit(page: Int): Boolean {
        if (page < 0 || visitedPages.get(page)) return false
        visitedPages.set(page)
        visitsJob?.cancel()
        visitsJob = lifecycleScope.launch {
            delay(VISITS_DELAY_MS)
            storeVisits()
        }
        return true
    }

    /** Stores [visitedPages] for the open book now, in the background, when any is new since last stored and they count ([keepVisits]). */
    private fun storeVisits() {
        visitsJob?.cancel()
        visitsJob = null
        val store = pageStore ?: return
        if (visitedPages.cardinality() == storedVisits) return
        if (!keepVisits && !seamsUsed()) return
        keepVisits = true
        storedVisits = visitedPages.cardinality()
        val seen = visitedPages.clone() as BitSet
        visitWrites.launch { store.writeSeen(seen) }
    }

    /** Ignores the open book's seams, or reads them again, and keeps the choice. */
    private fun setIgnoreSeams(value: Boolean) {
        if (ignoreSeams == value) return
        ignoreSeams = value
        if (favoriteFile() != null) book()?.let { library.setIgnoreSeams(it, value) }
        applyJoinSpreads()
    }

    /**
     * The wide page on screen, shown whole and alone in paged reading, or the first page
     * of a spread in two files merged into one view; -1 for anything else.
     */
    private fun widePageShown(): Int = widePageOf(shownItem())

    /** The wide page item [item] shows whole, as [widePageShown] tells; -1 for none. */
    private fun widePageOf(item: Int): Int {
        val a = analysis ?: return -1
        val count = source?.pageCount ?: return -1
        if (mode != MODE_PAGED) return -1
        if (!spread && layout.joined(item)) return layout.firstPage(item)
        val part = layout.parts(item, count).filterNotNull().singleOrNull() ?: return -1
        return if (part.half == Half.WHOLE && a.wide(part.page)) part.page else -1
    }

    /**
     * Turns the screen for the wide page on screen, or back, as [spreadRotation] says, and
     * locks it for a page drawn turned, or lets it go, as [imageTurn] says; during a swipe,
     * once the pager comes to rest: resized while it settles, it snaps back to the page the
     * swipe left.
     */
    private fun updateSpreadRotation() {
        rotationAfterSwipe = swiping
        if (swiping) return
        // With auto-rotate off, the system turns back to the reader's lock whatever the sensor.
        val unsure = spreadRotation.held >= 0 && autoRotate() && upright().unsure()
        // Pages found wide since their items bound turn with the lock.
        adapter?.refreshTurns()
        // A lock let go first: a turn to landscape asked for after it wins.
        updateImageLock()
        val held = spreadRotation.held >= 0
        spreadRotation.show(widePageShown(), prefs.widePages == WidePages.ORIENTATION, landscape(), screenOrientation(), unsure)?.let { requestTurn(it) }
        if (held && spreadRotation.held < 0) awaitTurnBack()
        adapter?.turned = spreadRotation.held >= 0
        watchUpright()
        placeAiDot()
    }

    /**
     * The screen no longer held for a wide page, pages are laid out for the way it turns back ([useSpread]).
     * The device turned meanwhile, or its orientation picked, it stays: they are laid out for that in [TURN_BACK_MS].
     */
    private fun awaitTurnBack() {
        handler.removeCallbacks(stayedTurned)
        handler.postDelayed(stayedTurned, TURN_BACK_MS)
    }

    /** Lays pages out for the way the screen stayed ([awaitTurnBack]). */
    private val stayedTurned = Runnable {
        if (source == null || useSpread() == spread) return@Runnable
        // As a layout of its own ([relayout]), not under a finger, nor on a zoomed page.
        if (pager.scrollState != ViewPager2.SCROLL_STATE_IDLE || adapter?.zoomed() == true || brightnessDragged) return@Runnable awaitTurnBack()
        attach()
        syncSheet()
    }

    /** Locks the screen while the page on screen is drawn turned ([imageTurn]); lets it go back to the reader's own orientation otherwise. */
    private fun updateImageLock() {
        imageTurn.show(widePageShown(), prefs.widePages == WidePages.IMAGE, sideways(), spreadRotation.user)?.let { requestedOrientation = it }
    }

    /**
     * True where no page is drawn turned ([ImageTurn.turns]): in a landscape window, on a
     * landscape display whatever part of it the window takes, and in a window sharing the
     * screen, where the system ignores the lock.
     */
    private fun sideways(): Boolean = landscape() || isInMultiWindowMode || displayLandscape(shownDisplay())

    /**
     * The window's shape or mode changed: pages are turned, and the screen locked, as
     * [sideways] now says; during a swipe, once the pager comes to rest ([updateSpreadRotation]).
     */
    private fun windowChanged() {
        if (source == null) return
        if (swiping) {
            rotationAfterSwipe = true
            return
        }
        updateImageLock()
        placeAiDot()
        // A resize shows the pages again; a window that kept its size turns them here, once laid out.
        pager.post { adapter?.refreshTurns() }
    }

    /**
     * The wide-pages setting or the hand changed: pages are turned, and the screen turned or
     * locked, as they now say. Pages are shown again at new sizes only as turning starts or stops.
     */
    private fun applyWidePages() {
        adapter?.let {
            it.imageTurn = ImageTurn.quarter(prefs.leftHanded)
            it.turnsImage = imageTurns()
        }
        updateSpreadRotation()
    }

    /** The items drawn turned in paged reading ([PageAdapter.turnsImage]): wide pages with "Rotate image"; null for none. */
    private fun imageTurns(): ((Int) -> Boolean)? {
        if (mode != MODE_PAGED || prefs.widePages != WidePages.IMAGE) return null
        return { item -> imageTurn.turns(widePageOf(item), prefs.widePages == WidePages.IMAGE, sideways()) }
    }

    /** Requests [orientation] for [spreadRotation], unless a page drawn turned holds the lock, whose end hands the reader's own back. */
    private fun requestTurn(orientation: Int) {
        if (imageTurn.locked < 0) requestedOrientation = orientation
    }

    private fun upright(): UprightWatch = uprightWatch ?: UprightWatch(this) {
        spreadRotation.settled()?.let { requestTurn(it) }
        watchUpright()
    }.also { uprightWatch = it }

    /**
     * Reads the sensor only while the reader shows, [spreadRotation] needs it and auto-rotate
     * is on; with auto-rotate off, a kept orientation is let go at once.
     */
    private fun watchUpright() {
        val needed = spreadRotation.watching && started
        val auto = needed && autoRotate()
        if (needed && !auto && spreadRotation.keeping) spreadRotation.settled()?.let { requestTurn(it) }
        if (auto) upright().enabled = true
        else uprightWatch?.enabled = false
    }

    /** True when the system turns the screen by the sensor: auto-rotate is on. */
    private fun autoRotate() =
        android.provider.Settings.System.getInt(contentResolver, android.provider.Settings.System.ACCELEROMETER_ROTATION, 1) != 0

    /** The fixed orientation the display is in now, from its rotation and shape (not the window's, which may be a part of it). */
    private fun screenOrientation(): Int {
        val display = shownDisplay()
        return SpreadRotation.fixedOrientation(display?.rotation ?: -1, displayLandscape(display), reverseDefaultRotation)
    }

    /** The display the reader shows on. */
    @Suppress("DEPRECATION")
    private fun shownDisplay(): android.view.Display? = window.decorView.display ?: windowManager.defaultDisplay

    /** True when [display] is wider than tall, whatever part of it the reader's window takes. */
    private fun displayLandscape(display: android.view.Display?): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.maximumWindowMetrics.bounds
            if (!bounds.isEmpty) return bounds.width() > bounds.height()
        }
        val size = android.graphics.Point()
        @Suppress("DEPRECATION")
        display?.getRealSize(size) ?: return landscape()
        return if (size.x == size.y) landscape() else size.x > size.y
    }

    /** The platform's `config_reverseDefaultRotation`: which quarter turn its landscape (or portrait) is. */
    private val reverseDefaultRotation by lazy {
        val res = android.content.res.Resources.getSystem()
        @android.annotation.SuppressLint("DiscouragedApi")
        val id = res.getIdentifier("config_reverseDefaultRotation", "bool", "android")
        id != 0 && runCatching { res.getBoolean(id) }.getOrDefault(false)
    }

    /** True while items show numbers of their own: a page split in halves takes two. */
    private fun itemNumbers() = mode == MODE_PAGED && !layout.spread && layout.grouped

    /**
     * Builds a fresh adapter for the current layout. A [RecyclerView.Adapter] has
     * a fixed item view type, so changing the mode, spread or reading direction
     * requires a new instance. Paged reading top to bottom turns the pager upright.
     * A [fresh] layout, one the reader asked for, takes every seam found so far
     * ([relayout]). The pages the old adapter decoded show at once in the new one, the one
     * on screen where it was: as far down a strip, at the same half of a split page, and as
     * zoomed while the pages lie as they did. A page paired, or its half shown whole, is come
     * back to by the next layout that parts them ([pairedPage], [secondHalfOf]).
     * These are only emitted from the UI thread.
     */
    private fun attach(fresh: Boolean = true, laid: PageLayout? = null) {
        val src = source ?: return
        if (fresh) shownSeams = pageSeams
        layoutStale = false
        val decoded = adapter?.decoded(src).orEmpty()
        val processed = adapter?.processedOf(decoded).orEmpty()
        val made = adapter?.madeOf(decoded).orEmpty()
        // Cropped or not, a strip's pages are about as tall: until they load, they keep the place in it.
        val shown = adapter?.takeIf { it.mode == adapterMode() && spread == useSpread() }?.shownOf(src, places = shownCrop == cropOn())
        val place = stripPlace()
        scrolledDown = false
        val part = if (pager.adapter == null) null else layout.parts(currentItem, src.pageCount).filterNotNull().singleOrNull()
        if (pairedPage >= 0) currentIndex = pairedPage
        else if (part != null && currentItem > pageToItem(currentIndex)) secondHalfOf = currentIndex
        pager.adapter = null
        vertical.adapter = null
        // The new adapter reads the same chapters: they must stay open, but for one read past.
        if (stripBase > 0) adapter?.dropTo(stripBase)
        stripBase = 0
        adapter?.release(closeSources = false)

        spread = useSpread()
        shownCrop = cropOn()
        layout = laid ?: buildLayout(staying = if (fresh) emptySet() else staying())
        // A page left out of the layout: the one shown in its place.
        val shownPage = layout.shownPage(currentIndex)
        if (secondHalfOf == currentIndex) secondHalfOf = shownPage
        currentIndex = shownPage
        pairedPage = -1
        val ahead = pagesAhead()
        shownAhead = ahead
        val a = PageAdapter(
            source = src,
            mode = adapterMode(),
            onTap = { x, y -> onTap(x, y) },
            doubleTapZoom = prefs.doubleTapZoom,
            tapsAtOnce = ::tapsAtOnce,
            twoPage = spread,
            rtl = readingDir == "rtl",
            verticalDrag = if (brightnessGestureEnabled()) brightnessDrag else null,
            autoCrop = shownCrop,
            linear = prefs.linearLight,
            pageScaling = prefs.pageScaling,
            zoomScaling = prefs.zoomScaling,
            preload = ahead,
            behind = PageAdapter.screenBehind && ahead > 0 && !applied.thrift.lessReadAhead,
            fling = prefs.fling,
            onLongPress = { page -> showPageActions(if (page >= 0) page else currentIndex) },
            pageLayout = layout,
            bounds = pageBounds,
            enhancer = enhancerOf(readerAi),
            onLoaded = {
                learnSize(it)
                if (!scansReleased) afterNextDraw(src) { startScans() }
                // Seams waiting for this page's decode are checked now.
                else handler.post { checkSeams() }
                // After the slot waiting for the page shows it.
                handler.post { shareAnswered() }
            }
        )
        a.fitMode = effectiveFit()
        a.tallPages = if (mode == MODE_PAGED) tallPages else emptySet()
        // Each page is decoded at the size it shows at once the screen turned for a wide page, or back.
        if (mode == MODE_PAGED) {
            a.turnsFor = { item -> spreadRotation.turnsFor(widePageOf(item), prefs.widePages == WidePages.ORIENTATION) }
            // Decided as each item binds, so a wide page slides in already turned.
            a.turnsImage = imageTurns()
            a.imageTurn = ImageTurn.quarter(prefs.leftHanded)
        }
        a.share = { file?.let { LocationSheet.shareAt(it.absolutePath) } }
        a.turned = spreadRotation.held >= 0
        a.filter = filter
        a.adjustments = adjustments
        a.pageColors = applied.surround == Surround.PAGE
        a.backing = surround.backing
        a.onAround = surround::follow
        a.spacingPx = spacingPx()
        a.onAiBusy = { aiDot.busy = it }
        a.onAiSample = { chain, finished -> aiSampled(chain, finished) }
        // Opening or reaching a book of another chain starts the window and the hour over.
        a.onAiChain = { keepUpOf(this).reading(it) }
        a.adopt(decoded, processed, made)
        shown?.let(a::adopt)
        if (!started) a.pauseAi()
        adapter = a

        val item = part?.takeIf { it.page == currentIndex }?.let(layout::itemShowing)
            ?: if (secondHalfOf == currentIndex) layout.lastItemOf(currentIndex) else pageToItem(currentIndex)
        currentItem = item
        // The roll-on chapter travels with the reader: adapters are rebuilt for
        // every layout change, so the already-opened source is laid in again.
        if (mode != MODE_PAGED) stripAhead?.let { a.append(it) }
        if (mode == MODE_PAGED) {
            pager.orientation = if (topToBottom()) ViewPager2.ORIENTATION_VERTICAL else ViewPager2.ORIENTATION_HORIZONTAL
            pager.layoutDirection =
                if (readingDir == "rtl") View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
            vertical.visibility = View.GONE
            pager.visibility = View.VISIBLE
            pager.adapter = a
            pager.setCurrentItem(item, false)
            // Its first item it takes for the one shown already, though its list may still be on the way to another.
            (pager.getChildAt(0) as? RecyclerView)?.scrollToPosition(item)
        } else {
            pager.visibility = View.GONE
            vertical.visibility = View.VISIBLE
            vertical.adapter = a
            if (place != null) a.sendTo(place[0], place[1]) else a.sendTo(item)
        }
        // The slider stays scoped to this chapter even while the strip holds more:
        // seeking past its end would roll on, which the slider should not do by itself.
        seek.max = (layout.itemCount(src.pageCount) - 1).coerceAtLeast(0)
        seek.progress = item
        // An open preview strip follows the new layout.
        if (seekPanel.visibility == View.VISIBLE) seekPreviews?.show(seekCells(src), item)
        onPageChanged()
        if (mode == MODE_PAGED && !layout.alone(item, src.pageCount)) pairedPage = shownPage
        // A new direction may make it read as manga, or no longer.
        syncAiKind()
    }

    /**
     * The first item of the open chapter a strip shows and where its top is, for the adapter that
     * replaces the one showing it; null in paged reading, and once the reader was sent to a page not shown yet.
     */
    private fun stripPlace(): IntArray? {
        if (mode == MODE_PAGED || adapter?.mode != PageAdapter.Mode.CONTINUOUS) return null
        val lm = vertical.layoutManager as? LinearLayoutManager ?: return null
        val first = lm.findFirstVisibleItemPosition()
        if (first < 0 || listItem() !in first..lm.findLastVisibleItemPosition()) return null
        val item = maxOf(first, stripBase)
        val top = lm.findViewByPosition(item)?.top ?: return null
        return intArrayOf(item - stripBase, top)
    }

    /**
     * Pages decoded ahead of those shown: none for a book on a share where read-ahead is skipped
     * now ([NetPolicy]: a metered connection or a slow share), else as set and battery saver allows.
     */
    private fun pagesAhead(): Int {
        val held = file?.let { !NetPolicy.mayAt(NetWork.READ_AHEAD, it.path) } == true
        return if (held) 0 else applied.thrift.readAhead(prefs.preload, pagesPerScreen())
    }

    // ------------------------------------------------------- seamless chapter roll

    /** Pages in the chapter being read (the strip may already hold the next one too). */
    private fun chapterPages() = source?.pageCount ?: 0

    /**
     * Opens the chapter after this one so continuous reading can be
     * rolled straight into it. Nothing is on screen yet: once its pages are open
     * they are laid in behind the current chapter's, and scrolling simply reaches
     * them, exactly like scrolling between two pages of one archive. Not on a share
     * where read-ahead is skipped now ([NetPolicy]), nor a book opening would ask about or
     * block on a metered connection ([LargeBookWarning]), nor one begun before ([resumes])
     * or opening in another layout by itself ([readsOn]): those open when reached.
     */
    private fun prepareStripAhead() {
        if (mode == MODE_PAGED || !prefs.autoNext) {
            stripAheadJob?.cancel()
            stripAheadJob = null
            return
        }
        // Already open, or opening: the next chapter only changes with the file,
        // and a new file closes both first.
        if (stripAhead != null || stripAheadJob?.isActive == true) return
        val next = nextChapter() ?: return
        if (!NetPolicy.mayAt(NetWork.READ_AHEAD, next.path)) return
        val folder = layoutFolder()
        val siblings = chapters
        val strip = stripLook()
        val watch = OpenBooks.watch(next)
        stripAheadWatch = watch
        stripAheadJob = lifecycleScope.launch {
            // The reader's own: once reached, its pages show from what this opens.
            var id: BookId? = null
            var told: OwnWay? = null
            var marked: ComicInfo.Manga? = null
            val (src, ok) = withContext(AppDispatchers.io + Remotes.askingAs(asker)) {
                if (LargeBookWarning.wouldHold(prefs, next)) return@withContext null to false
                // Nested archives are not copied ahead: a book needing new copies opens when reached.
                whenReady(next)
                // It may have been replaced since this book's folder was listed.
                watch.look()
                val job = coroutineContext.job
                id = BookIds.find(next)
                if (resumes(id)) return@withContext null to false
                // Read left or right by a choice of its own, it pages: nothing to open it for.
                if (folder != null && id?.let { library.bookLayout(it) }?.under(prefs.pageMode)?.let { it.dirChosen && it.dir != DIR_TTB } == true) return@withContext null to false
                var whole: PageSource? = null
                val s = runCatching {
                    val raw = PageSources.open(next, prefs.charset, cacheDir, canceled = { !job.isActive }, copyNested = false)
                    whole = raw
                    hiding((id ?: BookIds.known(next)).also { id = it }, raw)
                }.getOrNull()
                marked = s?.let { runCatching { it.comicInfo(cheapOnly = true) }.getOrNull()?.manga }
                try {
                    ensureActive()
                    val raw = whole
                    if (s != null && raw != null && s.pageCount > 0) {
                        told = ownWay(next, id, s, raw, folder, siblings, strip) { !job.isActive }.also { it.seed?.fill(storedPages(next, raw)) }
                    }
                    ensureActive()
                } catch (e: CancellationException) {
                    // A newer open replaced this one: do not leak the file handle.
                    runCatching { s?.close() }
                    throw e
                }
                s to (s != null && s.pageCount > 0)
            }
            val way = told
            // The strip may read otherwise since, or page.
            if (!ok || src == null || way == null || !readsOn(way, stripLook())) {
                // Unreadable, or one to open by itself: the reader just falls back to stopping at the end.
                runCatching { src?.close() }
                return@launch
            }
            stripAhead = src
            stripAheadFile = next
            stripAheadId = id
            stripAheadMarked = marked
            stripAheadWay = way
            aiBooks()
            // The mode or the setting may have changed while the archive was opening.
            if (mode != MODE_PAGED && prefs.autoNext) adapter?.append(src)
        }
    }

    /**
     * How [next] of [id], opened as [src] and as [raw] with no page hidden, opens by itself, from what its
     * [folder] and it keep and what [open] would read of it, one of its [siblings]. Where that is not as
     * [strip] reads, its pages are checked for slices too, if their sizes are cheap to read. Blocking.
     */
    private fun ownWay(
        next: File, id: BookId?, src: PageSource, raw: PageSource, folder: String?, siblings: List<File>, strip: StripLook, canceled: () -> Boolean
    ): OwnWay {
        val seed = id?.let { unreadSeed(it, raw) }
        val embedded = seed?.direction?.takeIf { it.vetted }?.let { FolderLayout.Direction(it.dir.key) }
        val own = if (folder == null) null else id?.let { library.bookLayout(it) }?.under(prefs.pageMode) ?: embedded
        val around = folder?.let(::layoutOf)
        val kept = own ?: around
        val detection = if (!prefs.detectDirection || kept?.dirChosen == true) null else runCatching { detectBeforeOpen(next, src, siblings).detected }.getOrNull()
        val way = OwnWay(own, around, detection, null, keptTallStrip(next, id), seed, raw.pageCount, id?.let(::orderOf))
        if (!maySlice(kept)) return way
        val checked = keptSlices(next) ?: if (readsOn(way, strip) || !src.cheapSizes) null else runCatching {
            BookDirection.slices(src, BookDirection.sliceSizes(src, null, read = true), canceled)
        }.getOrNull()?.also { keepSlices(next, it) }
        return way.copy(slices = checked?.found)
    }

    /**
     * Switches the reader over to the chapter that was appended to the strip. The
     * strip already shows its pages, so nothing is reloaded or re-decoded: the file,
     * source and page index simply move on, the pages already scrolled past are
     * trimmed away, and the chapter after that is opened for the next roll-on. Pages of
     * the chapter just read still on screen stay above it ([stripBase]) until they leave it.
     * Its page read is the first one showing, or its last when scrolled to the strip's very end ([atEnd]).
     * False when it did not, the chapter's file being replaced or perhaps another by now.
     */
    private fun commitStripChapter(atEnd: Boolean = false): Boolean {
        val a = adapter ?: return false
        val finished = source ?: return false
        val next = stripAhead ?: return false
        val nextFile = stripAheadFile ?: return false
        val way = stripAheadWay ?: return false
        // It opens by itself once its new file is in place.
        if (OpenBooks.isPlacing(nextFile.absolutePath)) {
            dropStripAhead()
            return false
        }
        // Goes on once its file is looked at again ([listAgain]).
        if (stripAheadWatch?.isUnsure == true) return false
        val strip = stripLook()
        val boundary = stripBase + finished.pageCount

        // Its buttons act on the chapter just read.
        suggestFor = null
        detectionNext = null
        note.dismiss()
        // The chapter just read is done: record it before moving on.
        currentIndex = (finished.pageCount - 1).coerceAtLeast(0)
        onPageChanged()
        saveHistory()
        flushStats()

        val first = ((vertical.layoutManager as? LinearLayoutManager)?.findFirstVisibleItemPosition() ?: 0).coerceAtLeast(0)

        dropSeekPreviews()
        source = next
        bookChapters = chaptersOf(next)
        persistAdjustments()
        file = nextFile
        bookId = stripAheadId
        openedCharset = NameCharset.forBook(bookId, prefs.charset)
        openedOrder = way.order
        takeKeptLayout()
        // Its spreads are read on the next paged layout; its shape for AI waits for its own pages.
        sizesJob?.cancel()
        analysis = null
        // Its ComicInfo's manga mark, read as it was laid in, goes with it.
        markedJob?.cancel()
        markedJob = null
        bookMarked = next to stripAheadMarked
        aiBooks()
        val fresh = bookId?.let { !library.mayHaveData(it) } == true
        // Its embedded data is read in as on open; the sizes and seams in it were stored as it was laid in.
        book()?.let { way.seed?.apply(library, it, way.pages, store = null) }
        noteLikeness(nextFile, next, bookId, fresh)
        book()?.let { library.seen(it) }
        refreshFavorites()
        loadAdjustments()
        // Reopening or recreating the reader must load the chapter now shown.
        intent.putExtra(EXTRA_PATH, nextFile.absolutePath)
        storeVisits()
        pageStore = null
        lifecycleScope.launch {
            val known = withContext(AppDispatchers.io) { knownSizes(nextFile, next) }
            if (source !== next) return@launch
            showPages(known)
            scanSizes(nextFile, next)
        }
        currentIndex = (if (atEnd) next.pageCount - 1 else first - boundary).coerceAtLeast(0)
        secondHalfOf = -1
        stripAhead = null
        stripAheadFile = null
        stripAheadWatch = null
        stripAheadId = null
        stripAheadMarked = null
        stripAheadWay = null
        seenPages.clear()
        markedRead = false
        landedAtEnd = false
        supportActionBar?.title = chapterLabel(nextFile)

        a.current = next
        stripBase = boundary
        trimStrip(minOf(first, boundary))

        seek.max = pageToItem((next.pageCount - 1).coerceAtLeast(0))
        seek.progress = pageToItem(currentIndex)
        onPageChanged()
        takeWay(way, strip)
        prepareStripAhead()
        listOn(nextFile, next)
        suggestAi(nextFile, next)
        sayIncomplete(next)
        return true
    }

    /** Lays out the book rolled into by its own [way]; what made the [strip] one goes on where nothing of the book's own says how it reads. */
    private fun takeWay(way: OwnWay, strip: StripLook) {
        detection = way.detection
        stripPicked = false
        if (!way.undecided || strip.slices == null && strip.tall == null) {
            slices = way.slices
            slicesChecked = way.slices != null
            tallStrip = way.tall == true
            // An answer kept counts as a layout picked for the book.
            tallJudged = way.tall != null
            layoutPicked = way.tall != null
        }
        if (reloadLayout()) attach()
    }

    /** Trims the first [count] items, scrolled past, off the strip; the first one showing stays where it is. */
    private fun trimStrip(count: Int) {
        if (count <= 0) return
        val lm = vertical.layoutManager as? LinearLayoutManager
        val first = (lm?.findFirstVisibleItemPosition() ?: 0).coerceAtLeast(count)
        val top = lm?.findViewByPosition(first)?.top ?: 0
        adapter?.dropTo(count)
        stripBase = (stripBase - count).coerceAtLeast(0)
        lm?.scrollToPositionWithOffset(first - count, top)
    }

    /**
     * Undoes the roll-on: closes the chapter opened ahead and trims it back out of
     * the strip, so turning "auto next chapter" off mid-chapter still ends it with
     * the usual prompt.
     */
    private fun dropStripAhead() {
        stripAheadJob?.cancel()
        stripAheadJob = null
        stripAheadWatch = null
        val ahead = stripAhead ?: return
        stripAhead = null
        stripAheadFile = null
        stripAheadId = null
        stripAheadMarked = null
        stripAheadWay = null
        // The adapter owns its segments: trimming the chapter out of the strip
        // lets it close the source once nothing is decoding from it anymore.
        val a = adapter
        if (a != null) a.dropAfter(stripBase + chapterPages()) else runCatching { ahead.close() }
        // Restores the end card, which the pending chapter may have suppressed.
        updateEndCard()
    }

    private fun adapterMode(): PageAdapter.Mode =
        if (mode == MODE_CONTINUOUS) PageAdapter.Mode.CONTINUOUS else PageAdapter.Mode.PAGED

    /**
     * Two-page reading, paged left or right only, for the orientation pages are laid out
     * for: while turned for a wide page, the one that comes back.
     */
    private fun useSpread() = mode == MODE_PAGED && !topToBottom() && twoPage.spread(spreadRotation.layoutLandscape(landscape()))

    /** Pages a screen shows at most in the layout built last: two in spreads. */
    private fun pagesPerScreen() = if (spread) 2 else 1

    private fun landscape() = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

    /** "Landscape only" pairs pages after a turn to landscape and parts them after a turn back. */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (source != null && useSpread() != spread) {
            attach()
            syncSheet()
        }
        // In landscape no page is drawn turned, so none locks the screen.
        windowChanged()
        sheetDialog?.behavior?.peekHeight = sheetPeek()
    }

    /** The bars, the end card, the spinner and the area around the pages follow the theme; the pages stay as they are. The preview strip closes and is made anew. */
    override fun onThemeTaken() {
        Recolor.by(this, findViewById(R.id.viewer_root), R.layout.activity_viewer)
        spinnerTint = progress.indeterminateTintList
        note.recolor()
        dropSeekPreviews()
        applySurround()
    }

    override fun onMultiWindowModeChanged(isInMultiWindowMode: Boolean, newConfig: Configuration) {
        super.onMultiWindowModeChanged(isInMultiWindowMode, newConfig)
        windowChanged()
    }

    private fun pageToItem(page: Int) = layout.itemOf(page)

    private fun itemToPage(item: Int) = layout.firstPage(item)

    /** The item on screen: tracked in paged reading, where a page can span two; the page's otherwise. */
    private fun shownItem() = if (mode == MODE_PAGED) currentItem else pageToItem(currentIndex)

    /** Has the page read and the end card follow the strip as it lies now; one about to be laid out again waits for that. */
    private fun stripLaidOut() {
        val lm = vertical.layoutManager as? LinearLayoutManager ?: return
        if (mode != MODE_CONTINUOUS || source == null || vertical.isLayoutRequested) return
        val cardStays = endCard.visibility == View.VISIBLE && (endAsked || !vertical.canScrollVertically(1))
        if (!cardStays || !readShows(lm)) followStrip(lm, dy = 0)
    }

    /** Counts the page the strip shows as the one read once it scrolled by [dy], or was laid out anew (0): in the next book, that one is rolled into. */
    private fun followStrip(lm: LinearLayoutManager, dy: Int) {
        val ended = scrolledDown && !vertical.canScrollVertically(1)
        val pos = if (dy == 0 && !ended && readShows(lm)) listItem() else itemRead(lm, down = dy > 0 || ended)
        // The chapter behind the reader was appended to this strip, so the
        // pages on screen already belong to it: rolling over is bookkeeping.
        // RecyclerView warns against trimming items from inside a scroll
        // callback, so the roll is posted; until it runs the index is left
        // alone rather than being read against a strip it no longer matches.
        if (stripAhead != null && pos >= stripBase + chapterPages()) {
            if (!stripRollPending) {
                stripRollPending = true
                vertical.post {
                    stripRollPending = false
                    commitStripChapter(atEnd = !vertical.canScrollVertically(1))
                }
            }
            return
        }
        if (stripRollPending) return
        // Never count past this chapter: crossing into the next one is
        // the roll-on's job, not the indicator's. Nor before it, on pages of the one read past.
        val page = itemToPage((pos - stripBase).coerceAtLeast(0)).coerceIn(0, (chapterPages() - 1).coerceAtLeast(0))
        if (pos >= 0 && page != currentIndex) {
            currentIndex = page
            seek.progress = pageToItem(page)
            onPageChanged()
        }
        if (stripBase > 0 && lm.findFirstVisibleItemPosition() >= stripBase) {
            // The chapter read past has left the screen: trimmed once out of this callback.
            stripRollPending = true
            vertical.post {
                stripRollPending = false
                if (lm.findFirstVisibleItemPosition() >= stripBase) trimStrip(stripBase)
            }
        }
        if (mode == MODE_CONTINUOUS) updateEndCard()
    }

    /**
     * The strip's item the reader counts as current: the first one fully on screen, or the last one once
     * scrolled [down] to the very end, where short pages before it still show whole.
     */
    private fun itemRead(lm: LinearLayoutManager, down: Boolean): Int {
        val last = (vertical.adapter?.itemCount ?: 0) - 1
        val atEnd = !vertical.canScrollVertically(1) && (down || listItem() == last)
        return if (atEnd) last else lm.findFirstCompletelyVisibleItemPosition().takeIf { it >= 0 } ?: lm.findFirstVisibleItemPosition()
    }

    /** True while the strip shows the item read: laid out anew without a scroll, it stays the one read though others show before it. */
    private fun readShows(lm: LinearLayoutManager): Boolean =
        lm.findFirstVisibleItemPosition().let { it >= 0 && listItem() in it..lm.findLastVisibleItemPosition() }

    /** Where the adapter has the item on screen: past what a strip still holds of the chapter read before ([stripBase]). */
    private fun listItem() = shownItem() + stripBase

    /** Screen brightness by vertical drag, in pages swiped sideways: swiping up turns the page top to bottom. */
    private fun brightnessGestureEnabled() = prefs.brightnessGesture && mode == MODE_PAGED && !topToBottom()

    /** Sets double-tap zoom, momentum scrolling and the brightness drag on the pages shown, as Settings has them now. */
    private fun applyGestures() {
        val a = adapter ?: return
        a.doubleTapZoom = prefs.doubleTapZoom
        a.fling = prefs.fling
        a.verticalDrag = if (brightnessGestureEnabled()) brightnessDrag else null
    }

    private fun spacingPx(): Int =
        (spacingDp * resources.displayMetrics.density).toInt()

    /** The fit in effect: "Fit screen" is meaningless for a continuous column, so it fits the width there. */
    private fun effectiveFitName(): String = if (mode != MODE_PAGED && fit == "screen") "width" else fit

    private fun effectiveFit(): ZoomImageView.FitMode {
        return when (effectiveFitName()) {
            "width" -> ZoomImageView.FitMode.WIDTH
            "height" -> ZoomImageView.FitMode.HEIGHT
            "stretch" -> ZoomImageView.FitMode.STRETCH
            else -> ZoomImageView.FitMode.SCREEN
        }
    }

    // ------------------------------------------------------------------ paging

    private fun goTo(page: Int) {
        val count = source?.pageCount ?: return
        if (page < 0) {
            // Only a back made at the very start counts; one that scrolls a strip's
            // first page up to its top does not.
            val atStart = if (stripBase > 0) firstPageWhole() else atChapterStart()
            goTo(0)
            if (atStart) backAtStart()
            return
        }
        if (page >= count) {
            handleAdvance()
            return
        }
        currentIndex = layout.shownPage(page)
        val item = pageToItem(currentIndex)
        currentItem = item
        val told = mode == MODE_PAGED && showItem(item)
        if (mode != MODE_PAGED) showInStrip(listItem())
        seek.progress = item
        if (!told) onPageChanged()
        pairedPage = if (mode == MODE_PAGED && currentIndex != page && pageToItem(page) == item) page else -1
    }

    /** True once the pager told of a page selected ([onPageChanged]), since [showItem] last sent it to one. */
    private var pageTold = false

    /**
     * Shows [item] in the pager; a tall page there from its top, or its bottom when turned [back] to.
     * True when the pager told of it, so [onPageChanged] ran; one already at [item] tells nothing.
     */
    private fun showItem(item: Int, back: Boolean = false): Boolean {
        val laidOut = !pager.isLayoutRequested
        pageTold = false
        pager.setCurrentItem(item, false)
        adapter?.landTall(item, back)
        // Asynchronous: the layout just asked for holds other messages back until its frame.
        if (laidOut) handler.sendMessage(Message.obtain(handler, layPage).apply { isAsynchronous = true })
        return pageTold
    }

    /**
     * Lays the pager's list out at the size it has, so the page turned to is bound and in place before the
     * frame, in the time the main thread would wait for it. Runs once the touch is handled, whose view it
     * takes away, and at most once a frame ([showItem]); after the frame it finds nothing to do.
     */
    private val layPage = Runnable {
        val list = pager.getChildAt(0) as? RecyclerView ?: return@Runnable
        if (isDestroyed || mode != MODE_PAGED || !list.isLaidOut || !list.isLayoutRequested) return@Runnable
        Traces.section("page laid out") {
            list.measure(
                View.MeasureSpec.makeMeasureSpec(list.width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(list.height, View.MeasureSpec.EXACTLY)
            )
            list.layout(list.left, list.top, list.right, list.bottom)
        }
    }

    /**
     * Scrolls the strip to its item [position]: one off screen from its top, as a plain scroll
     * down to it would show its end; one in view no further than it takes to show it.
     */
    private fun showInStrip(position: Int) {
        scrolledDown = false
        val lm = vertical.layoutManager as LinearLayoutManager
        val a = adapter ?: return
        if (lm.findViewByPosition(position) != null) return a.bringIn(position)
        vertical.stopScroll()
        a.sendTo(position)
    }

    /** Shows [item]; before the first or past the last it acts as [goTo] does there. [back]: turned back to. */
    private fun goToItem(item: Int, back: Boolean = false) {
        val count = source?.pageCount ?: return
        when {
            item < 0 -> goTo(-1)
            item >= layout.itemCount(count) -> goTo(count)
            else -> {
                currentItem = item
                currentIndex = itemToPage(item)
                val told = mode == MODE_PAGED && showItem(item, back)
                if (mode != MODE_PAGED) showInStrip(listItem())
                seek.progress = item
                if (!told) onPageChanged()
                pairedPage = -1
            }
        }
    }

    /**
     * Moves [delta] items (pages, spreads, or halves of a page) from the current one; a tall
     * page shown alone scrolls by most of a screen first, until its bottom (top going back).
     */
    private fun turn(delta: Int) = Traces.section("turn") {
        val scrolled = mode == MODE_PAGED && delta != 0 && adapter?.scrollTall(shownItem(), delta > 0) == true
        if (!scrolled) goToItem(shownItem() + delta, back = delta < 0)
    }

    /** Called when the reader is told to move past the last page. */
    private fun handleAdvance() {
        val next = nextChapter()
        if (next == null) {
            toast(R.string.finished_last_chapter)
            return
        }
        if (!autoAdvance()) {
            endAsked = mode == MODE_CONTINUOUS && vertical.canScrollVertically(1)
            showEndCard()
            return
        }
        // A strip that already holds the next chapter needs no reload: rolling on
        // is pure bookkeeping, and the pages on screen keep rendering.
        if (mode != MODE_PAGED && commitStripChapter()) {
            trimStrip(stripBase)
            adapter?.sendTo(0)
        } else {
            openChapter(next)
        }
    }

    /**
     * A tap at ([x], [y]), as fractions of the page view: turns a page or spread, or toggles
     * the UI. A continuous column only toggles it; top to bottom takes top / bottom zones
     * unless the setting names others ([TapZones.forBook]).
     */
    private fun onTap(x: Float, y: Float) {
        when (tapAction(x, y)) {
            TapZones.Action.PREVIOUS -> turn(-1)
            TapZones.Action.NEXT -> turn(1)
            TapZones.Action.MENU -> toggleBars()
        }
    }

    /** What a tap at ([x], [y]), fractions of the page view, does ([onTap]). */
    private fun tapAction(x: Float, y: Float): TapZones.Action {
        val zones = if (mode == MODE_CONTINUOUS) TapZones.DISABLED else prefs.tapZonesFor(topToBottom())
        val rtl = readingDir == "rtl" && mode == MODE_PAGED
        return zones.action(x, y, rtl, prefs.mirrorTapZones, prefs.tapZoneWidth)
    }

    /**
     * Whether a tap at ([x], [y]) acts as the finger lifts with double-tap zoom on
     * ([ZoomImageView.tapsAtOnce]): in a turn zone, unless "Double-tap to zoom anywhere"
     * makes it wait for a possible second tap, which then zooms.
     */
    private fun tapsAtOnce(x: Float, y: Float): Boolean =
        !prefs.doubleTapAnywhere && tapAction(x, y) != TapZones.Action.MENU

    /**
     * A "previous page" action on the chapter's first page: counted toward "Previous
     * chapter on repeated back", which hints at the next one needed, or opens the
     * previous chapter at its last page (its last spread in two-page mode). A one-page
     * book ([onePage]) opens the previous one at the first back, whatever the setting.
     */
    private fun backAtStart() {
        val prev = prevChapter() ?: return
        if (onePage()) {
            hideHintNow()
            openChapter(prev, LAST_PAGE)
            return
        }
        when (repeatedBack.back(SystemClock.uptimeMillis(), prefs.prevChapterBacks)) {
            RepeatedBack.Result.IGNORED -> Unit
            RepeatedBack.Result.HINT -> showHint(getString(R.string.hint_prev_chapter), RepeatedBack.WINDOW_MS)
            RepeatedBack.Result.OPEN -> {
                hideHintNow()
                openChapter(prev, LAST_PAGE)
            }
        }
    }

    /** Shows [text] above the bottom bar for [durationMs]: the repeated-back hint, or a note on open. */
    private fun showHint(text: CharSequence, durationMs: Long) {
        handler.removeCallbacks(hideHint)
        hint.animate().cancel()
        hint.text = text
        hint.alpha = 1f
        hint.visibility = View.VISIBLE
        handler.postDelayed(hideHint, durationMs)
    }

    private fun hideHintNow() {
        handler.removeCallbacks(hideHint)
        hideHint.run()
    }

    private val hideHint = Runnable {
        if (hint.visibility == View.VISIBLE) {
            hint.animate().alpha(0f).setDuration(150).withEndAction { hint.visibility = View.GONE }.start()
        }
    }

    /** "3 / 20": [page] of the open book, or [item], which shows it, where items show numbers of their own. */
    private fun pageNumber(page: Int, item: Int): String {
        val count = source?.pageCount ?: 0
        return if (itemNumbers()) getString(R.string.page_indicator, item + 1, layout.itemCount(count)) else getString(R.string.page_indicator, page + 1, count)
    }

    private fun onPageChanged() = Traces.section("page changed") { pageChanged() }

    private fun pageChanged() {
        if (pairedPage >= 0 && pageToItem(pairedPage) != shownItem()) pairedPage = -1
        if (secondHalfOf >= 0 && (secondHalfOf != currentIndex || layout.lastItemOf(currentIndex) != shownItem())) secondHalfOf = -1
        val moved = currentIndex != backPage
        if (moved) {
            repeatedBack.reset()
            hideHintNow()
            backPage = currentIndex
        }
        // Turned while auto-scroll stands still, the page gets its full time, and reading by hand counts.
        if (autoScrolling && !autoRunning) {
            val anew = mode == MODE_PAGED && startAutoPage()
            if (anew) showAutoProgress(0f)
            if (anew || moved) {
                autoByHand = true
                paceAutoScroll()
            }
        }
        timeShareWait(shownItem())
        ReadProbes.current?.moved(shownItem())
        val count = source?.pageCount ?: 0
        pageText.text = pageNumber(currentIndex, shownItem())
        updateChapterText()
        updateEndCard()
        ViewCompat.setStateDescription(seek, pageText.text)
        if (currentIndex in 0 until count) {
            val item = shownItem()
            seenPages.set(layout.firstPage(item).coerceAtLeast(0), layout.lastPage(item, count) + 1)
        }
        updateSpreadRotation()
        if (openedPage < 0) openedPage = currentIndex else if (currentIndex != openedPage) seamsSettling = false
        // A page reached anew may bring a lone seam match near enough to settle what follows; a layout put off waited for a turn.
        if (visit(currentIndex) && seamsUsed() || layoutStale) relayoutDue = true
        if (seekPanel.visibility == View.VISIBLE) {
            seekPreviews?.highlight(shownItem())
            centerSeekPanel()
        }
        val onLast = count > 0 && layout.isLastItem(shownItem(), count)
        if (!onLast) landedAtEnd = false
        if (!markedRead && onLast && !landedAtEnd) {
            markedRead = true
            book()?.let { library.setRead(it, true) }
            // A loose image read may make its folder one more book read.
            val image = file?.takeIf { looseImage(it) }
            val dir = image?.parentFile
            if (dir != null) {
                val images = chapters.filter { looseImage(it) }
                lifecycleScope.launch {
                    AskedWrites.make(AskedWrites.Kind.READ.at(listOf(dir.path))) { FolderReads.update(library, dir, images) }
                }
            }
        }
        when {
            mode != MODE_PAGED -> followPage()
            !followDue -> {
                followDue = true
                Choreographer.getInstance().postFrameCallback { handler.post { if (followDue) followPage() } }
            }
        }
    }

    /** True while [followPage] waits for the frame of a page turned to. */
    private var followDue = false

    /** True when [followPage] is to lay the book out anew ([relayout]). */
    private var relayoutDue = false

    /**
     * What follows the page on screen without showing it: AI work, seam checks, a layout put off,
     * the chapter buttons, the toolbar's bookmark. In paged reading it runs once the turn's frame is drawn
     * ([onPageChanged]), once for the turns made before that frame.
     */
    private fun followPage() = Traces.section("follow page") { followPageNow() }

    private fun followPageNow() {
        followDue = false
        if (source == null) return
        adapter?.reading(listItem())
        if (relayoutDue) {
            relayoutDue = false
            pager.post { relayout() }
        }
        checkSeams()
        updateChapterButtons()
        // Only when it shows something else: a rebuild takes milliseconds.
        if (menuState() != menuShown) invalidateOptionsMenu()
    }

    /** Names the chapter on screen beside the slider; a book without chapters shows nothing there. */
    private fun updateChapterText() {
        val chapter = bookChapters.getOrNull(Chapters.indexAt(bookChapters, currentIndex))
        chapterText.visibility = if (chapter == null) View.GONE else View.VISIBLE
        val name = chapter?.let { it.name ?: getString(R.string.chapter_loose) }.orEmpty()
        // Set to the same text, a view is laid out all the same.
        if (chapterText.text.toString() != name) chapterText.text = name
    }

    private fun updateEndCard() {
        val src = source ?: return
        // "Auto next chapter" replaces the prompt entirely: the reader simply
        // rolls into the next chapter when the user moves past the last page.
        // A one-page book never shows it: its first page is already its last.
        if (autoAdvance() || onePage()) {
            hideEndCard()
            return
        }
        val atEnd = when (mode) {
            MODE_CONTINUOUS -> !vertical.canScrollVertically(1)
            else -> layout.isLastItem(shownItem(), src.pageCount)
        }
        if (!atEnd) {
            endDismissed = false
            hideEndCard()
        } else if (!endDismissed) {
            endAsked = false
            showEndCard()
        }
    }

    private fun showEndCard() {
        val f = file ?: return
        if (autoAdvance() || onePage()) return
        endCard.visibility = View.VISIBLE
        endSubtitle.text = getString(R.string.chapter_end_msg, chapterLabel(f))
        endNext.visibility = if (nextChapter() != null) View.VISIBLE else View.GONE
        endPrev.visibility = if (prevChapter() != null) View.VISIBLE else View.GONE
    }

    private fun hideEndCard() {
        endAsked = false
        endCard.visibility = View.GONE
    }

    private fun updateChapterButtons() {
        val hasNext = nextChapter() != null
        val hasPrev = prevChapter() != null
        btnNextChapter.isEnabled = hasNext
        btnNextChapter.alpha = if (hasNext) 1f else 0.3f
        btnPrevChapter.isEnabled = hasPrev
        btnPrevChapter.alpha = if (hasPrev) 1f else 0.3f
    }

    private fun saveHistory() {
        val book = book() ?: return
        val src = source ?: return
        val atEnd = layout.isLastItem(shownItem(), src.pageCount)
        // Two pages shown together at the end count as its last ([HistoryItem.place]).
        val (page, count) = countedNow(src, book.id, if (atEnd) (src.pageCount - 1).coerceAtLeast(0) else currentIndex) ?: return
        val half = !atEnd && layout.lastItemOf(currentIndex) > shownItem()
        // Left partway though marked read: it is being read again, and resumes there.
        val again = page > 0 && (!atEnd || page < count - 1) && library.isRead(book.id)
        library.addHistory(
            HistoryItem(book.path, keptName(book), page, count, System.currentTimeMillis(), book.id, again, half)
        )
    }

    /**
     * Page [page] of [src], the open book [id], as the library counts it now, and how many pages it counts:
     * another window may have hidden or shown pages since the book opened here. Null while the book is
     * read in another order now.
     */
    private fun countedNow(src: PageSource, id: BookId, page: Int): Pair<Int, Int>? {
        // Its other version, with other pages, may have been read meanwhile ([Library.countPages]).
        library.countPages(id, HiddenPages.bookCount(src))
        val order = orderOf(id)
        if (order == openedOrder) return page to src.pageCount
        if (order.second != openedOrder?.second) return null
        val now = hiding(id, (src as? HidingSource)?.inner ?: src)
        return HiddenPages.shownIndex(now, HiddenPages.bookIndex(src, page)).coerceIn(0, (now.pageCount - 1).coerceAtLeast(0)) to now.pageCount
    }

    // ------------------------------------------------------------------ chapters

    private fun siblingIndex(): Int = chapters.indexOfFirst { it.absolutePath == file?.absolutePath }

    private fun nextChapter(): File? {
        val i = siblingIndex()
        return if (i >= 0 && i + 1 < chapters.size) chapters[i + 1] else null
    }

    private fun prevChapter(): File? {
        val i = siblingIndex()
        return if (i > 0) chapters[i - 1] else null
    }

    private fun openNextChapter() {
        val next = nextChapter()
        if (next == null) {
            toast(R.string.no_next_chapter)
            return
        }
        openChapter(next)
    }

    private fun openPrevChapter() {
        val prev = prevChapter()
        if (prev == null) {
            toast(R.string.no_prev_chapter)
            return
        }
        openChapter(prev)
    }

    /**
     * Opens [target] in place, at [page] or where it was left; a large book on a share over a metered connection asks first
     * ([LargeBookWarning]). Opened by auto-scroll ([scrolling]), it goes on there.
     */
    private fun openChapter(target: File, page: Int = KEPT_PAGE, scrolling: Boolean = false) {
        autoScrollInto = if (scrolling) target.absolutePath else null
        LargeBookWarning.check(this, target, page)
    }

    override fun openConfirmed(path: String, page: Int) {
        val scrolling = path == autoScrollInto
        autoScrollInto = null
        // A menu or dialog opened while the share was asked for the next book's size is about the book on screen, which stays.
        if (scrolling && (autoHolds.isNotEmpty() || covered() && !LargeBookWarning.Ask.shown(this))) return
        keepAutoScroll = scrolling
        saveHistory()
        val intent = Intent(this, ViewerActivity::class.java)
            .putExtra(EXTRA_PATH, path)
            .putExtra(EXTRA_PAGE, page)
            .putExtra(EXTRA_FROM, file?.absolutePath)
        // singleTop + onNewIntent: the reader reloads in place, so the back stack
        // never grows one activity per chapter.
        startActivity(intent)
    }

    private fun chapterLabel(f: File): String {
        val name = f.name
        val dot = name.lastIndexOf('.')
        return if (dot > 0) name.substring(0, dot) else name
    }

    // ------------------------------------------------------------------ seek preview strip

    /** Watches the slider's touches for a hold ([onSeekTouch]). */
    @SuppressLint("ClickableViewAccessibility") // A slider has no click; holds and drags only.
    private fun watchSeekHolds() {
        seek.setOnTouchListener { _, e -> onSeekTouch(e) }
    }

    /**
     * Watches the seek bar's touches for a hold ([SeekHold]): one that stays still for
     * [SeekHold.HOLD_MS] opens the preview strip, and the rest of that touch is kept from
     * the seek bar. A touch that moves seeks as usual. A touch on the thumb reaches the
     * seek bar only once it moves or lifts first ([seekDown]), as the seek bar would
     * otherwise move to the finger at once.
     */
    private fun onSeekTouch(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                seekHeld = false
                dropSeekDown()
                seekHold.down(e.x, e.y)
                handler.removeCallbacks(seekHoldUp)
                handler.postDelayed(seekHoldUp, SeekHold.HOLD_MS)
                val start = seek.paddingLeft
                val track = seek.width - start - seek.paddingRight
                val thumbHalf = (seek.thumb?.intrinsicWidth ?: 0) / 2
                val rtl = seek.layoutDirection == View.LAYOUT_DIRECTION_RTL
                if (SeekHold.onThumb(e.x, seek.progress, seek.max, start, track, thumbHalf, rtl)) {
                    seekDown = MotionEvent.obtain(e)
                    return true
                }
            }
            MotionEvent.ACTION_MOVE -> if (!seekHold.move(e.x, e.y)) {
                handler.removeCallbacks(seekHoldUp)
                releaseSeekDown()
            } else if (seekDown != null) {
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                seekHold.up()
                handler.removeCallbacks(seekHoldUp)
                if (seekHeld) {
                    seekHeld = false
                    return true
                }
                if (e.actionMasked == MotionEvent.ACTION_UP) releaseSeekDown() else dropSeekDown()
            }
        }
        return seekHeld
    }

    /** Hands the seek bar the kept [seekDown], ahead of the touch's event that follows it. */
    private fun releaseSeekDown() {
        val down = seekDown ?: return
        seekDown = null
        seek.onTouchEvent(down)
        down.recycle()
    }

    private fun dropSeekDown() {
        seekDown?.recycle()
        seekDown = null
    }

    /** The hold's time is up: the seek bar lets go of the touch (or never had it, on its thumb) and the strip opens. */
    private val seekHoldUp = Runnable {
        if (!seekHold.held() || source == null) return@Runnable
        seekHeld = true
        if (seekDown != null) {
            dropSeekDown()
        } else {
            val now = SystemClock.uptimeMillis()
            val cancel = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, 0f, 0f, 0)
            seek.onTouchEvent(cancel)
            cancel.recycle()
        }
        openSeekPanel()
    }

    /** The preview strip's cells for [src] as the reader lays its items out now. */
    private fun seekCells(src: PageSource): List<SeekStrip.Cell> =
        SeekStrip.cells(layout, src.pageCount, itemNumbers()) { pageSizes.getOrNull(it) ?: src.loadedSize(it) }

    /**
     * Opens the strip of page previews above the seek bar, the item on screen centered
     * and highlighted, in reading order, the page behind dimmed.
     */
    internal fun openSeekPanel() {
        val src = source ?: return
        holdAutoScroll(seekPanel)
        val a = seekPreviews ?: SeekPreviewAdapter(
            src,
            resources.getDimensionPixelSize(R.dimen.seek_thumb_h),
            prefs.linearLight,
            prefs.thumbScaling,
            exact = src.cheapSizes
        ) { item ->
            closeSeekPanel()
            takeOver()
            goToItem(item)
        }.also { strip ->
            seekPreviews = strip
            // Cells reshaped by their previews push the item on screen aside, until the strip is scrolled.
            strip.onResized = { if (!seekPanelScrolled) seekPanel.post { if (seekPanelShown && !seekPanelScrolled) centerSeekPanel() } }
        }
        seekPanelScrolled = false
        a.show(seekCells(src), shownItem())
        seekPanel.layoutDirection = if (readingDir == "rtl") View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
        if (seekPanel.adapter !== a) seekPanel.adapter = a
        seekScrim.visibility = View.VISIBLE
        seekPanel.visibility = View.VISIBLE
        seekBack.isEnabled = true
        syncAutoChip()
        centerSeekPanel()
    }

    /** Scrolls the strip so the item on screen sits in its middle. */
    private fun centerSeekPanel() {
        val a = seekPreviews ?: return
        val item = shownItem()
        if (item !in 0 until a.itemCount) return
        val pad = resources.getDimensionPixelSize(R.dimen.seek_cell_pad) + resources.getDimensionPixelSize(R.dimen.seek_frame_pad)
        // Before its first layout the strip is as wide as the reader.
        val width = (seekPanel.width.takeIf { it > 0 } ?: (seekPanel.parent as View).width) - seekPanel.paddingLeft - seekPanel.paddingRight
        (seekPanel.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(item, SeekStrip.centerOffset(width, a.cellWidth(item, 2 * pad)))
    }

    /** True while the preview strip shows. */
    internal val seekPanelShown: Boolean get() = seekPanel.visibility == View.VISIBLE

    /**
     * A touch on the bars, which sit above the strip's scrim, closes the strip and goes on to
     * the bars. Every touch holds AI work back while it lasts ([PageAdapter.touched]).
     */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        adapter?.touched(ev.actionMasked)
        if (ev.actionMasked == MotionEvent.ACTION_DOWN && seekPanelShown && !hits(seekPanel, ev) &&
            (hits(toolbar, ev) || hits(bottomBar, ev))
        ) {
            closeSeekPanel()
        }
        return super.dispatchTouchEvent(ev)
    }

    /** True when [ev] lands on [view] as it shows on screen. */
    private fun hits(view: View, ev: MotionEvent): Boolean {
        if (view.visibility != View.VISIBLE) return false
        val at = IntArray(2)
        view.getLocationOnScreen(at)
        return ev.rawX >= at[0] && ev.rawX < at[0] + view.width && ev.rawY >= at[1] && ev.rawY < at[1] + view.height
    }

    /** Hides the strip; detaching its adapter recycles the cells, which stops their loads but keeps the caches. */
    private fun closeSeekPanel() {
        seekBack.isEnabled = false
        if (seekPanel.visibility != View.VISIBLE) return
        seekPanel.visibility = View.GONE
        seekScrim.visibility = View.GONE
        seekPanel.adapter = null
        letAutoScroll(seekPanel)
    }

    /** Closes the strip and forgets its previews, which belong to the book being closed. */
    private fun dropSeekPreviews() {
        closeSeekPanel()
        seekPreviews?.release()
        seekPreviews = null
    }

    // ------------------------------------------------------------------ gestures

    /**
     * Screen brightness by vertical drag: up is brighter, one screen height spans the whole range.
     * A drag goes on from the brightness on screen, the system's while Auto is on, and turns Auto
     * off. The percentage shows in a pill ([showBrightness]) while dragging, and for a moment after.
     */
    private val brightnessDrag = object : ZoomImageView.VerticalDrag {
        /** Where the drag stands, in percent. */
        private var at = 0f

        /** The system's brightness the drag started from, in percent; null when it started from the reader's own. */
        private var system: Int? = null

        override fun start() {
            brightnessDragged = true
            system = if (brightness.auto) ReaderBrightness.ofSystem(this@ViewerActivity) else null
            val from = system ?: brightness.percent
            at = from.toFloat()
            showBrightness(from)
        }

        override fun move(dy: Float) {
            val range = ScreenBrightness.MAX - ScreenBrightness.MIN
            at = (at - dy * range / resources.displayMetrics.heightPixels).coerceIn(ScreenBrightness.MIN.toFloat(), ScreenBrightness.MAX.toFloat())
            // Rounded down below the system's brightness, itself rounded: going darker never asks for more light.
            val percent = if (at < (system ?: 0)) at.toInt() else at.roundToInt()
            setBrightness(ScreenBrightness(auto = false, percent = percent), persist = false)
            showBrightness(brightness.percent)
        }

        override fun end() {
            brightnessDragged = false
            // What was found meanwhile.
            pager.post {
                if (detectionWaits) {
                    showDetection()
                    noteDetection()
                }
                relayout()
            }
            persistBrightness()
            handler.removeCallbacks(hideBrightness)
            handler.postDelayed(hideBrightness, BRIGHTNESS_LINGER_MS)
        }
    }

    /** Shows [percent] in the brightness pill near the top: "Screen brightness 40%" over a bar. */
    private fun showBrightness(percent: Int) {
        handler.removeCallbacks(hideBrightness)
        brightnessPill.animate().cancel()
        brightnessText.text = getString(R.string.brightness_indicator, percent)
        brightnessBar.progress = percent
        val gap = resources.getDimensionPixelSize(R.dimen.brightness_pill_gap)
        brightnessPill.translationY = ((if (toolbar.visibility == View.VISIBLE) toolbar.bottom else 0) + gap).toFloat()
        brightnessPill.alpha = 1f
        brightnessPill.visibility = View.VISIBLE
    }

    private val hideBrightness = Runnable {
        if (brightnessPill.visibility == View.VISIBLE) {
            brightnessPill.animate().alpha(0f).setDuration(200).withEndAction { brightnessPill.visibility = View.GONE }.start()
        }
    }

    // ------------------------------------------------------------------ screen brightness

    private fun showScreenAt(value: ScreenBrightness) {
        brightness = value
        ReaderBrightness.apply(window, value)
    }

    /** Shows the screen at [value]; stored now with [persist], else by [persistBrightness]. */
    private fun setBrightness(value: ScreenBrightness, persist: Boolean) {
        brightnessDirty = true
        showScreenAt(value)
        if (persist) persistBrightness()
    }

    private fun persistBrightness() {
        if (!brightnessDirty) return
        brightnessDirty = false
        prefs.screenBrightness = brightness
        // Not heard while stopped: a value put back meanwhile then still counts as a change.
        applied = applied.copy(screenBrightness = brightness)
    }

    // ------------------------------------------------------------------ adjustments

    /** Takes the open book's adjustments: its own, or the defaults. */
    private fun loadAdjustments() {
        val own = bookId?.let { library.adjustmentsFor(it) }
        ownAdjustments = own != null
        adjustmentsDirty = false
        showAdjustments(own ?: prefs.defaultAdjustments)
        // A sheet left open as the reader went on into this book.
        sheetAdjustments?.invoke()
    }

    /** [loadAdjustments] once an opening book's ID is known, with each one changed meanwhile kept and stored. */
    private fun takeAdjustments() {
        val changed = adjustments.takeIf { adjustmentsDirty }
        loadAdjustments()
        if (changed == null) return
        val kept = withChanged(adjustments, changed)
        if (kept != adjustments) setAdjustments(kept)
    }

    /** [own], a book's adjustments, with each one [changed] while the defaults were shown for it. */
    private fun withChanged(own: Adjustments, changed: Adjustments): Adjustments {
        val shown = prefs.defaultAdjustments
        return adjustSliders.filter { it.get(changed) != it.get(shown) }.fold(own) { all, s -> s.with(all, s.get(changed)) }
    }

    /**
     * Stores what was changed for the book on screen when that is let go of before its ID is known ([takeAdjustments]):
     * once that is found, even when the reader closes meanwhile.
     */
    private fun keepUnknownsAdjustments() {
        val book = file ?: return
        if (!adjustmentsDirty || bookId != null) return
        adjustmentsDirty = false
        val changed = adjustments
        CoroutineScope(AppDispatchers.main).launch(start = CoroutineStart.UNDISPATCHED) {
            AskedWrites.make(AskedWrites.Kind.ADJUSTMENTS.at(listOf(book.path)), read = { BookIds.find(book) }) { id ->
                if (id == null) return@make
                val own = library.adjustmentsFor(id) ?: prefs.defaultAdjustments
                val kept = withChanged(own, changed)
                if (kept != own) library.setAdjustments(BookRef(id, keptPath(id, book)), kept.coerced().takeIf { it.ownAgainst(prefs.defaultAdjustments) })
            }
        }
    }

    private fun showAdjustments(value: Adjustments) {
        adjustments = value
        adapter?.adjustments = value
    }

    /**
     * Shows [value]: the book's own adjustments, or the defaults again when it equals them.
     * Stored now with [persist], else by [persistAdjustments].
     */
    private fun setAdjustments(value: Adjustments, persist: Boolean = true) {
        ownAdjustments = value.ownAgainst(prefs.defaultAdjustments)
        adjustmentsDirty = true
        showAdjustments(value.coerced())
        if (persist) persistAdjustments()
    }

    /** Stores the book's adjustments, or forgets them when it follows the defaults; while its ID is unknown they wait for it ([takeAdjustments], [keepUnknownsAdjustments]). */
    private fun persistAdjustments() {
        if (!adjustmentsDirty) return
        val ref = book() ?: return
        adjustmentsDirty = false
        library.setAdjustments(ref, if (ownAdjustments) adjustments else null)
    }

    /** Returns the book to the default adjustments. */
    private fun resetAdjustments() {
        ownAdjustments = false
        adjustmentsDirty = true
        persistAdjustments()
        showAdjustments(prefs.defaultAdjustments)
    }

    /** One adjustment's slider: its ids and how it reads and changes [Adjustments]. */
    private class AdjustSlider(
        val slider: Int,
        val label: Int,
        val name: Int,
        val get: (Adjustments) -> Int,
        val with: (Adjustments, Int) -> Adjustments
    )

    private val adjustSliders = listOf(
        AdjustSlider(R.id.adjust_brightness, R.id.adjust_brightness_value, R.string.adjust_brightness, { it.brightness }) { a, v -> a.copy(brightness = v) },
        AdjustSlider(R.id.adjust_contrast, R.id.adjust_contrast_value, R.string.adjust_contrast, { it.contrast }) { a, v -> a.copy(contrast = v) },
        AdjustSlider(R.id.adjust_saturation, R.id.adjust_saturation_value, R.string.adjust_saturation, { it.saturation }) { a, v -> a.copy(saturation = v) }
    )

    /** Binds the adjustments panel ([R.layout.view_adjustments]) inside [root]: live while dragging, stored on release. */
    private fun bindAdjustments(root: View) {
        fun show() {
            for (s in adjustSliders) {
                val value = s.get(adjustments)
                root.findViewById<Slider>(s.slider).safeSet(value.toFloat())
                root.findViewById<TextView>(s.label).text = adjustLabel(s.name, value)
            }
        }
        for (s in adjustSliders) {
            val slider = root.findViewById<Slider>(s.slider)
            val label = root.findViewById<TextView>(s.label)
            slider.addOnChangeListener { _, value, fromUser ->
                if (!fromUser) return@addOnChangeListener
                setAdjustments(s.with(adjustments, value.toInt()), persist = false)
                label.text = adjustLabel(s.name, value.toInt())
            }
            slider.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
                override fun onStartTrackingTouch(slider: Slider) = Unit

                override fun onStopTrackingTouch(slider: Slider) = persistAdjustments()
            })
        }
        // Asks only when the book has its own adjustments to lose.
        root.findViewById<View>(R.id.adjust_reset).setOnClickListener {
            val reset = { resetAdjustments(); show() }
            if (ownAdjustments) {
                confirm(this, R.string.confirm_reset_adjust_title, R.string.confirm_reset_adjust_msg, R.string.reset) { reset() }
            } else {
                reset()
            }
        }
        sheetAdjustments = ::show
        show()
    }

    private fun adjustLabel(name: Int, value: Int): String =
        getString(name) + DetailText.SEPARATOR + SignedNumber.text(value)

    private fun applyNight() {
        nightOverlay.visibility = if (nightFilter) View.VISIBLE else View.GONE
        surround.dim = if (nightFilter) MaterialColors.getColor(nightOverlay, R.attr.colorReaderNightOverlay) else Color.TRANSPARENT
    }

    private fun setNight(enabled: Boolean) {
        if (nightFilter == enabled) return
        nightFilter = enabled
        prefs.nightFilter = enabled
        applyNight()
        invalidateOptionsMenu()
    }

    private fun applyKeepScreenOn() {
        if (keepOn) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun setKeepOn(enabled: Boolean) {
        if (keepOn == enabled) return
        keepOn = enabled
        prefs.keepScreenOn = enabled
        applyKeepScreenOn()
        invalidateOptionsMenu()
    }

    private fun setFullscreen(enabled: Boolean) {
        applyFullscreen(enabled)
        prefs.fullscreen = enabled
        invalidateOptionsMenu()
    }

    private fun applyFullscreen(enabled: Boolean) = Immersive.apply(window, enabled)

    /** Back from a dialog, sheet or menu, the bars hide again in fullscreen, and a suggestion that waited for it shows. */
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        focusLost = !hasFocus
        paceAutoScroll()
        if (hasFocus && prefs.fullscreen) applyFullscreen(true)
        note.hold(!hasFocus)
        // Turned to from another window, which may have changed what this one shows.
        if (hasFocus) followLibrary()
        if (hasFocus) showSuggestion()
    }

    /** Fills the area around the pages as chosen ([ReaderSurround]); the spinner turns dark over a light one and gets a veil over an image. */
    private fun applySurround() {
        val color = surround.show(applied.surround)
        adapter?.pageColors = applied.surround == Surround.PAGE
        adapter?.backing = surround.backing
        val tint = if (MaterialColors.isColorLight(color)) ColorStateList.valueOf(MaterialColors.getColor(progress, R.attr.colorReaderBackground)) else spinnerTint
        progress.indeterminateTintList = tint
        progress.background = VeilColors(progress).veil(this, surround.opacity, listOfNotNull(tint?.defaultColor))
    }

    /** Shows or hides the bars. Shown, they pause auto-scroll and bring its chip; hidden, it goes on. */
    private fun toggleBars() {
        barsVisible = !barsVisible
        autoPaused = barsVisible
        if (!barsVisible) closeSeekPanel()
        animateBar(toolbar, barsVisible)
        animateBar(bottomBar, barsVisible)
        paceAutoScroll()
    }

    private fun animateBar(view: View, visible: Boolean) {
        view.animate().cancel()
        if (visible) {
            view.visibility = View.VISIBLE
            view.animate().alpha(1f).setDuration(150).start()
        } else {
            view.animate().alpha(0f).setDuration(150).withEndAction {
                view.visibility = View.GONE
            }.start()
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (prefs.volumeKeys && isVolumeKey(keyCode)) {
            // Auto-repeat would skip pages while the key is held; one press, one page.
            if (event.repeatCount == 0) {
                takeOver()
                turn(if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) 1 else -1)
            }
            return true
        }
        // Without touch, only a key brings the bars back.
        if (!barsVisible && keyCode in NAVIGATION_KEYS) {
            toggleBars()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    /** Swallow the key-up too, otherwise the system still shows its volume UI. */
    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (prefs.volumeKeys && isVolumeKey(keyCode)) return true
        return super.onKeyUp(keyCode, event)
    }

    private fun isVolumeKey(keyCode: Int) =
        keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN

    // ------------------------------------------------------------------ menu

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_viewer, menu)
        return true
    }

    /** What the menu shows of the page and book on screen. */
    private data class MenuState(
        val marked: Boolean,
        val autoScrolling: Boolean,
        val favorites: Boolean,
        val favoriteFolders: Boolean,
        val favoriteBook: Boolean,
        val favoriteFolder: Boolean,
        val drawer: Boolean,
        val unhide: Boolean,
        val drop: Boolean,
        val dropped: Boolean
    )

    /** The state the menu was last prepared with; null before that. */
    private var menuShown: MenuState? = null

    private fun menuState(): MenuState {
        val id = bookId
        // Favorites and Drop are hidden for a document another app handed over, which only has a copy in the cache.
        val f = favoriteFile()
        return MenuState(
            marked = id != null && library.isBookmarked(id, currentIndex),
            autoScrolling = autoScrolling,
            favorites = f != null,
            favoriteFolders = f?.parentFile != null,
            favoriteBook = favoriteBook,
            favoriteFolder = favoriteFolder,
            drawer = ChapterDrawer.hasEntries(bookChapters, chapters),
            unhide = handHidden() > 0,
            drop = id != null && f != null,
            dropped = id != null && library.isDropped(id)
        )
    }

    override fun onPrepareOptionsMenu(menu: Menu): Boolean {
        val state = menuState()
        menuShown = state
        menu.findItem(R.id.menu_bookmark)?.apply {
            setIcon(if (state.marked) R.drawable.ic_bookmark else R.drawable.ic_bookmark_border)
            setTitle(if (state.marked) R.string.menu_bookmark_remove else R.string.menu_bookmark_add)
        }
        menu.findItem(R.id.menu_auto_scroll)?.isChecked = state.autoScrolling
        prepareFavorites(menu, state)
        menu.findItem(R.id.menu_book_chapters)?.isVisible = state.drawer
        menu.findItem(R.id.menu_chapters)?.isVisible = state.drawer
        menu.findItem(R.id.menu_unhide_pages)?.isEnabled = state.unhide
        menu.findItem(R.id.menu_drop)?.apply {
            isVisible = state.drop
            setTitle(if (state.dropped) R.string.more_undrop else R.string.more_drop)
        }
        return super.onPrepareOptionsMenu(menu)
    }

    /** Favorites ▸ This book and This folder, each checked while it is a favorite. */
    private fun prepareFavorites(menu: Menu, state: MenuState) {
        menu.findItem(R.id.menu_favorites)?.isVisible = state.favorites
        menu.findItem(R.id.menu_favorite)?.apply {
            isVisible = state.favorites
            isChecked = state.favoriteBook
        }
        menu.findItem(R.id.menu_favorite_folder)?.apply {
            isVisible = state.favoriteFolders
            isChecked = state.favoriteFolder
        }
    }

    /** The open comic, unless it is a copy in the cache of a document another app handed over. */
    private fun favoriteFile(): File? = file?.takeUnless { handedIn(it) }

    /** True for [f] in the cache: a copy of a document another app handed over. */
    private fun handedIn(f: File): Boolean = f.absolutePath.startsWith(cacheDir.absolutePath + File.separator)

    /**
     * The path the library keeps book [id], open as [f], at: a copy another app handed over
     * keeps the path its book was last seen at, so the library never points at the copy;
     * a book seen nowhere else (or last seen as another such copy) is kept at the copy.
     */
    private fun keptPath(id: BookId, f: File): String =
        if (handedIn(f)) library.pathOf(id)?.takeUnless { handedIn(File(it)) } ?: f.absolutePath else f.absolutePath

    /** The name kept with [ref]: the open file's own name when it is kept at its own path, else the kept path's. */
    private fun keptName(ref: BookRef): String =
        file?.takeIf { it.absolutePath == ref.path }?.name ?: File(ref.path).name

    /** Reads whether the open comic and its folder are favorites. */
    private fun refreshFavorites() {
        val f = favoriteFile()
        favoriteBook = f != null && bookId?.let { library.isFavorite(it) } == true
        favoriteFolder = f?.parent?.let { library.isFavoriteFolder(it) } == true
    }

    /** Adds the open book to the favorites, or removes it, and says which. */
    private fun toggleFavoriteBook() {
        val ref = keptBook() ?: return
        star(ref.path, library.isFavorite(ref.id), ::favoriteBook, R.string.favorite_added, R.string.favorite_removed) { library.setFavorite(ref, it) }
    }

    /** Adds the open book's folder to the favorites, or removes it, and says which. */
    private fun toggleFavoriteFolder() {
        val folder = file?.parent ?: return
        star(folder, library.isFavoriteFolder(folder), ::favoriteFolder, R.string.folder_favorite_added, R.string.folder_favorite_removed) {
            if (library.isFavoriteFolder(folder) != it) library.toggleFavoriteFolder(folder)
        }
    }

    /**
     * Makes the book or folder at [path] a favorite with [write], or no longer, and says which: the other way than it is
     * [kept], at once; while earlier changes about it are still on their way ([AskedWrites]), the other way than it is [shown], after them.
     */
    private fun star(path: String, kept: Boolean, shown: KMutableProperty0<Boolean>, added: Int, removed: Int, write: (Boolean) -> Unit) {
        val about = AskedWrites.Kind.FAVORITES.at(listOf(path))
        val waits = AskedWrites.pending(about)
        val add = !(if (waits) shown.get() else kept)
        fun tell() {
            toast(if (add) added else removed)
            refreshFavorites()
            invalidateOptionsMenu()
        }
        if (!waits) {
            write(add)
            return tell()
        }
        shown.set(add)
        invalidateOptionsMenu()
        lifecycleScope.launch {
            AskedWrites.make(about) { write(add) }
            tell()
        }
    }

    /**
     * Reader ⋮ "Drop…" or "Undrop" for the open book. Undrop takes the Dropped mark off at once.
     * Drop asks what it does as the library does ([DropDialog]): marks the book Dropped, then
     * searches it when asked; or, with Delete the file, closes the book and hands it to the library,
     * which asks as Delete does. Either mark is made, and the book handed over ([handToDelete]), even when the reader closes meanwhile.
     */
    private fun dropOrUndrop() {
        val ref = keptBook() ?: return
        val f = file ?: return
        if (library.isDropped(ref.id)) {
            lifecycleScope.launch {
                markDropped(ref, false)
                toast(R.string.marked_undropped)
                invalidateOptionsMenu()
            }
            return
        }
        val name = keptName(ref)
        val folder = favoriteFile()?.parent
        val own = folder?.let { library.folderDrop(it) }
        val form = DropDialog.Form(
            this, own ?: prefs.dropChoice, prefs.searchSites.enabled, searchable = true,
            deletable = deletable(f), folder = folder?.let { StorageRoot.folderName(it, StorageRoots.list(this)) }, folderOwn = own != null
        )
        DropDialog.show(this, getString(R.string.drop_title_one, name), form) { done ->
            if (folder != null) library.setFolderDrop(folder, if (done.forFolder) done.kept() else null)
            val choice = done.choice()
            val site = choice.siteIn(prefs.searchSites)
            lifecycleScope.launch {
                if (choice.does == DropDoes.DELETE) return@launch handToDelete(f, name, site)
                markDropped(ref, true)
                toast(R.string.marked_dropped)
                invalidateOptionsMenu()
                if (site == null) return@launch
                val query = withContext(AppDispatchers.io) { DropDialog.query(site, name, f, prefs, cacheDir) }
                WebSearch.open(this@ViewerActivity, site, query, prefs.searchOpen)
            }
        }
    }

    /**
     * Has the library ask about deleting [book], called [name], then search it on [site], and closes it here.
     * With another screen in front by then, or another book here, the library asks once it shows ([ListActivity.askToDelete]);
     * with none of the app's there, nothing is asked or deleted.
     */
    private suspend fun handToDelete(book: File, name: String, site: SearchSite?) = withContext(NonCancellable) {
        val query = site?.let { withContext(AppDispatchers.io) { DropDialog.query(it, name, book, prefs, cacheDir, deleting = true) } }
        val from = FrontScreen.insteadOf(this@ViewerActivity) ?: return@withContext
        // Made anew meanwhile, the reader shows the book on another screen.
        val shown = from is ViewerActivity && from.file?.absolutePath == book.absolutePath
        ListActivity.askToDelete(from, book.absolutePath, site?.name, query, shown)
        if (shown) from.finish()
    }

    /** Marks [book] Dropped, or not, even when the reader closes meanwhile. */
    private suspend fun markDropped(book: BookRef, dropped: Boolean) =
        AskedWrites.make(AskedWrites.Kind.DROPPED.at(listOf(book.path))) { library.setDropped(listOf(book), dropped) }

    /** True when the open book [f] may be deleted from the library: not handed in, and as the library accepts it ([DropDialog.mayDelete]). */
    private fun deletable(f: File): Boolean =
        !handedIn(f) && DropDialog.mayDelete(this, f.absolutePath, StorageRoots.list(this))

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            R.id.menu_tune -> { showReaderSheet(); true }
            R.id.menu_chapters, R.id.menu_book_chapters -> { showChapterDrawer(); true }
            R.id.menu_auto_scroll -> { toggleAutoScroll(); true }
            R.id.menu_book_info -> { showBookInfo(); true }
            R.id.menu_drop -> { dropOrUndrop(); true }
            R.id.menu_settings -> { startActivity(Intent(this, SettingsActivity::class.java)); true }
            R.id.menu_share_page -> { exportPage(share = true); true }
            R.id.menu_save_page -> { savePage(); true }
            R.id.menu_jump -> { showJumpDialog(); true }
            R.id.menu_rotate -> { cycleOrientation(); true }
            R.id.menu_bookmark -> { toggleBookmark(); true }
            R.id.menu_bookmark_list -> { showBookmarks(); true }
            R.id.menu_favorite -> {
                toggleFavoriteBook()
                true
            }
            R.id.menu_favorite_folder -> {
                toggleFavoriteFolder()
                true
            }
            R.id.menu_crop -> { startCrop(); true }
            R.id.menu_hide_page -> { hidePageOnScreen(); true }
            R.id.menu_unhide_pages -> { showHiddenPages(); true }
            else -> super.onOptionsItemSelected(item)
        }
    }

    // ------------------------------------------------------------------ reader options

    private fun setFit(name: String) {
        if (fit == name) return
        fit = name
        persistLayout()
        adapter?.fitMode = effectiveFit()
        invalidateOptionsMenu()
    }

    private fun setFilter(name: String) {
        filter = name
        prefs.filter = name
        adapter?.filter = name
        invalidateOptionsMenu()
    }

    /**
     * The user's choice of direction, kept for the book's folder (with "Per-folder layout"
     * on): alone, so the folder's other options still follow the defaults, or with its
     * frozen layout. Its books no longer detect. Without a folder it is the default. Top to
     * bottom shows the chosen layout; left and right page, and with a frozen layout or no
     * folder that is the layout from then on.
     */
    private fun setReadingDir(dir: String) {
        // The direction on screen may still be chosen, to keep it from detection and the defaults.
        if (dir != DIR_TTB) {
            leaveTallStrip()
            stripPicked = false
        }
        val changed = readingDir != dir
        if (!changed && (layoutFolder() == null || folderDirection())) return
        val oldMode = mode
        readingDir = dir
        directionChoices++
        detectedActive = false
        detection = null
        val folder = layoutFolder()
        // Without a folder to hold the choice, slices would take the direction back on the next layout.
        if (folder == null && dir != DIR_TTB) slices = null
        if ((folder == null || folderScope()) && dir != DIR_TTB) chosenMode = MODE_PAGED
        mode = shownMode()
        if (mode != oldMode) {
            stopAutoScroll()
            if (mode == MODE_PAGED) dropStripAhead()
        }
        when {
            folder == null -> prefs.readingDir = dir
            folderScope() -> setFolder(folder, FolderLayout.Frozen(currentLayout()))
            else -> {
                // Slices are still found in a folder read top to bottom ([maySlice]).
                if (folderLayout == null) toast(if (dir == DIR_TTB) R.string.direction_kept_for_folder_ttb else R.string.direction_kept_for_folder)
                setFolder(folder, FolderLayout.Direction(dir))
            }
        }
        if (layoutOwn) book()?.let(DirectionOffers::changed)
        invalidateOptionsMenu()
        if (changed || mode != oldMode) attach()
        if (mode != oldMode) prepareStripAhead()
    }

    /**
     * "Auto": the folder gives its direction back, keeping a frozen layout's other options,
     * so the book detects its direction again or reads the default. Shown continuous as
     * picked, it stays so, whether that was picked since it opened or before.
     */
    private fun setAutoDirection() {
        val folder = layoutFolder() ?: return
        val now = folderLayout ?: return
        if (!now.dirChosen) return
        if (mode == MODE_CONTINUOUS && chosenMode == MODE_CONTINUOUS) stripPicked = true
        setFolder(folder, if (now is FolderLayout.Frozen) now.copy(dirChosen = false) else null)
        directionChoices++
        redetect()
    }

    /** Detects the open book's direction again, as on open, and shows what it finds; the next book in the strip is laid in anew, as it may now open by itself. */
    private fun redetect() {
        lateDetectionJob?.cancel()
        val src = source
        val book = file
        if (src == null || book == null || !prefs.detectDirection) {
            detection = null
            showDetection()
            return
        }
        dropStripAhead()
        prepareStripAhead()
        val choices = directionChoices
        val siblings = chapters
        // A folder that kept a left or right direction never checked its pages for slices.
        if (!slicesChecked && maySlice()) detectSlicesLater(book, src, null)
        lateDetectionJob = lifecycleScope.launch {
            val contents = withContext(AppDispatchers.io) { runCatching { detectBeforeOpen(book, src, siblings) }.getOrNull() }
            if (source !== src || choices != directionChoices || folderDirection()) return@launch
            detection = contents?.detected
            showDetection()
            noteDetection()
            if (contents != null) detectLater(book, src, contents)
        }
    }

    /** Lays the book out again with the direction detection gave it, once a brightness drag under way ends. */
    private fun showDetection() {
        detectionWaits = brightnessDragged
        if (detectionWaits) return
        val oldMode = mode
        if (reloadLayout()) attach()
        if (mode != oldMode) prepareStripAhead()
        invalidateOptionsMenu()
        syncSheet()
    }

    /**
     * The layout picked in the sheet, kept for the folder while its layout is frozen, else as the
     * default. Continuous reads top to bottom: a direction chosen for the folder turns to that, and
     * paged brings the one from before back; with none chosen, paged reads as detected again.
     */
    private fun setPageMode(newMode: String) {
        if (newMode == chosenMode && newMode == mode) return
        stripPicked = newMode == MODE_CONTINUOUS
        layoutPicked = true
        // Found too late to turn the book: laid out anew, it need not wait for the next open.
        detectionNext?.let { detection = it }
        detectionNext = null
        if (!stripPicked) leaveTallStrip()
        val folder = layoutFolder()
        val kept = folderLayout
        if (kept !is FolderLayout.Frozen) prefs.pageMode = newMode
        if (folder != null && kept != null && kept.withMode(newMode) != kept) setFolder(folder, kept.withMode(newMode))
        val oldMode = mode
        if (reloadLayout()) attach()
        if (mode != oldMode) prepareStripAhead()
        invalidateOptionsMenu()
    }

    private fun setSpacingDp(dp: Int) {
        val value = dp.coerceIn(0, Prefs.PAGE_SPACING_MAX)
        if (value == spacingDp) return
        spacingDp = value
        persistLayout()
        adapter?.spacingPx = spacingPx()
    }

    private fun setTwoPage(value: TwoPage) {
        if (mode != MODE_PAGED || topToBottom()) {
            toast(R.string.menu_spread)
            return
        }
        if (twoPage == value) return
        twoPage = value
        persistLayout()
        if (useSpread() != spread) attach()
    }

    private fun setSpreadDisplay(value: SpreadDisplay) {
        if (spreadDisplay == value) return
        spreadDisplay = value
        persistLayout()
        if (mode == MODE_PAGED && !spread) attach()
    }

    private fun setWidePages(value: WidePages) {
        if (prefs.widePages == value) return
        prefs.widePages = value
        applyWidePages()
    }

    private fun setOrientationLock(value: Int) {
        imageTurn.choose()
        val held = spreadRotation.held >= 0
        requestedOrientation = spreadRotation.choose(value)
        if (held) awaitTurnBack()
        adapter?.let {
            it.turned = false
            // The page the screen was turned for is declined: it shows at the size the reader picked.
            it.rekey()
        }
        watchUpright()
        invalidateOptionsMenu()
    }

    private fun cycleOrientation() {
        setOrientationLock(
            if (landscape()) ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            else ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        )
    }

    /**
     * The reader settings sheet: Apply to, then Layout, Color and Behavior. It opens over
     * half the screen, so the page shows each change behind it, and stays in step with the
     * reader ([syncSheet]) while it is open. With [section], it opens at full height instead,
     * scrolled to that section's heading, so the heading shows wherever it falls in the sheet.
     */
    @SuppressLint("InflateParams") // A sheet's content has no parent yet.
    private fun showReaderSheet(section: Int? = null) {
        val view = layoutInflater.inflate(R.layout.sheet_reader, null)
        val dialog = BottomSheetDialog(this)
        dialog.setContentView(view)
        dialog.behavior.peekHeight = sheetPeek()
        if (section != null) dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        // No scrim: the page behind is what the sheet's colors and layout are judged on.
        dialog.window?.setDimAmount(0f)
        SheetExit.passTouchesWhileLeaving(dialog)
        bindSheet(view)
        bindAdjustments(view)
        view.findViewById<View>(R.id.sheet_more_settings).setOnClickListener {
            dialog.dismiss()
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        holdAutoScroll(view)
        dialog.setOnDismissListener {
            letAutoScroll(view)
            handler.removeCallbacks(followDownloads)
            if (sheet === view) {
                sheet = null
                sheetDialog = null
                sheetBrightness = null
                sheetAdjustments = null
            }
            persistAdjustments()
            persistBrightness()
        }
        sheet = view
        sheetDialog = dialog
        syncSheet()
        followDownloads.run()
        Immersive.follow(dialog).show()
        // The sheet covers the bar, and changes what its buttons act on.
        note.dismiss()
        if (section != null) {
            val heading = view.findViewById<View>(section)
            // Once laid out, where the heading's place is known.
            view.doOnLayout { (view as NestedScrollView).scrollTo(0, heading.top) }
        }
    }

    /** The sheet opens over half the screen, in either orientation. */
    private fun sheetPeek() = resources.displayMetrics.heightPixels / 2

    /** One single choice in the sheet: its button [group], each button's value, the value now and how to pick one. */
    private class Segments<T>(
        val group: Int,
        val buttons: List<Pair<Int, T>>,
        val current: () -> T,
        val pick: (T) -> Unit
    )

    private val segments: List<Segments<*>> by lazy {
        listOf(
            Segments(R.id.sheet_scope, listOf(R.id.btn_scope_folder to true, R.id.btn_scope_all to false), { folderScope() }) { setFolderScope(it) },
            Segments(
                R.id.sheet_page_mode,
                listOf(R.id.btn_mode_paged to MODE_PAGED, R.id.btn_mode_continuous to MODE_CONTINUOUS),
                { mode }
            ) { setPageMode(it) },
            Segments(
                R.id.sheet_dir,
                listOf(R.id.btn_dir_ltr to "ltr", R.id.btn_dir_rtl to "rtl", R.id.btn_dir_ttb to DIR_TTB, R.id.btn_dir_auto to DIR_AUTO),
                { if (layoutFolder() != null && !folderDirection()) DIR_AUTO else readingDir }
            ) { if (it == DIR_AUTO) setAutoDirection() else setReadingDir(it) },
            Segments(
                R.id.sheet_fit,
                listOf(R.id.btn_fit_screen to "screen", R.id.btn_fit_width to "width", R.id.btn_fit_height to "height", R.id.btn_fit_stretch to "stretch"),
                { effectiveFitName() }
            ) { setFit(it) },
            Segments(
                R.id.sheet_two_page,
                listOf(R.id.btn_two_off to TwoPage.OFF, R.id.btn_two_on to TwoPage.ON, R.id.btn_two_landscape to TwoPage.LANDSCAPE),
                { twoPage }
            ) { setTwoPage(it) },
            Segments(
                R.id.sheet_spreads,
                listOf(R.id.btn_spreads_split to SpreadDisplay.SPLIT, R.id.btn_spreads_merge to SpreadDisplay.MERGE),
                { spreadDisplay }
            ) { setSpreadDisplay(it) },
            Segments(
                R.id.sheet_orientation,
                listOf(
                    R.id.btn_orient_default to ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED,
                    R.id.btn_orient_portrait to ActivityInfo.SCREEN_ORIENTATION_PORTRAIT,
                    R.id.btn_orient_landscape to ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                ),
                { spreadRotation.user }
            ) { setOrientationLock(it) },
            Segments(
                R.id.sheet_wide_pages,
                listOf(R.id.btn_wide_nothing to WidePages.NOTHING, R.id.btn_wide_orientation to WidePages.ORIENTATION, R.id.btn_wide_image to WidePages.IMAGE),
                { prefs.widePages }
            ) { setWidePages(it) },
            Segments(
                R.id.sheet_ai_scope,
                listOf(R.id.btn_ai_book to AiScope.BOOK, R.id.btn_ai_folder to AiScope.FOLDER, R.id.btn_ai_default to AiScope.DEFAULT),
                { aiScope() }
            ) { setAiScope(it) },
            Segments(R.id.sheet_ai_kind, listOf(R.id.btn_ai_manga to ChainKind.MANGA, R.id.btn_ai_other to ChainKind.OTHER), { aiKind() }) { setAiKind(it) }
        )
    }

    private val filterChips = listOf(
        R.id.chip_filter_none to Filters.NONE,
        R.id.chip_filter_invert to Filters.INVERT,
        R.id.chip_filter_grayscale to Filters.GRAYSCALE,
        R.id.chip_filter_contrast to Filters.CONTRAST,
        R.id.chip_filter_sepia to Filters.SEPIA
    )

    /** Binds the sheet's controls once; [syncSheet] then shows the reader's state on them. */
    private fun bindSheet(view: View) {
        for (s in segments) bindSegments(view, s)
        view.findViewById<ChipGroup>(R.id.sheet_filter).setOnCheckedStateChangeListener { _, checked ->
            if (syncingSheet) return@setOnCheckedStateChangeListener
            filterChips.firstOrNull { it.first == checked.firstOrNull() }?.let { setFilter(it.second) }
        }
        fun switch(id: Int, set: (Boolean) -> Unit) =
            view.findViewById<MaterialSwitch>(id).setOnCheckedChangeListener { _, checked ->
                if (syncingSheet) return@setOnCheckedChangeListener
                followLibrary()
                set(checked)
                syncSheet()
            }
        switch(R.id.sheet_auto_crop) { setAutoCrop(it) }
        switch(R.id.sheet_first_alone) { setFirstAlone(it) }
        switch(R.id.sheet_ignore_seams) { setIgnoreSeams(it) }
        switch(R.id.sheet_join_spreads) {
            prefs.joinSpreads = it
            applyJoinSpreads()
        }
        switch(R.id.sheet_night) { setNight(it) }
        switch(R.id.sheet_auto_next) { setAutoNext(it) }
        switch(R.id.sheet_keep_on) { setKeepOn(it) }
        switch(R.id.sheet_fullscreen) { setFullscreen(it) }
        switch(R.id.sheet_ai_kind_folder) { setAiKindForFolder(it) }
        for ((step, id) in aiPickers) view.findViewById<MaterialButton>(id).setOnClickListener { showAiChoices(step) }
        sheetBrightness = BrightnessControl(
            view.findViewById(R.id.screen_brightness_value), view.findViewById(R.id.screen_brightness_auto), view.findViewById(R.id.screen_brightness)
        ) { value, done -> setBrightness(value, persist = done) }
        view.findViewById<Slider>(R.id.sheet_spacing).addOnChangeListener { _, value, fromUser ->
            if (!fromUser) return@addOnChangeListener
            followLibrary()
            setSpacingDp(value.toInt())
            syncSheet()
        }
        view.findViewById<Slider>(R.id.sheet_auto_speed).apply {
            valueTo = (AutoScroll.SPEEDS.size - 1).toFloat()
            setLabelFormatter { AutoScrollText.speed(resources, speedAt(it)) }
            addOnChangeListener { _, value, fromUser ->
                if (!fromUser) return@addOnChangeListener
                prefs.autoSpeed = speedAt(value)
                syncSheet()
                syncAutoChip()
            }
        }
    }

    private fun <T> bindSegments(view: View, s: Segments<T>) {
        view.findViewById<MaterialButtonToggleGroup>(s.group).addOnButtonCheckedListener { _, id, checked ->
            if (!checked || syncingSheet) return@addOnButtonCheckedListener
            // A tap may come before the window is told it was turned to: the choice adds to what is stored now.
            followLibrary()
            s.buttons.firstOrNull { it.first == id }?.let { s.pick(it.second) }
            syncSheet()
        }
    }

    /** Shows the reader's state on the open sheet, its listeners quiet meanwhile. */
    private fun syncSheet() {
        val view = sheet ?: return
        syncingSheet = true
        try {
            for (s in segments) syncSegments(view, s)
            val chip = filterChips.firstOrNull { it.second == filter }?.first ?: R.id.chip_filter_none
            view.findViewById<ChipGroup>(R.id.sheet_filter).check(chip)
            val scoped = layoutFolder() != null
            view.findViewById<View>(R.id.sheet_scope_row).visibility = if (scoped) View.VISIBLE else View.GONE
            // Auto hands a folder's direction back; without a folder there is none to hand back.
            view.findViewById<View>(R.id.btn_dir_auto).visibility = if (scoped) View.VISIBLE else View.GONE
            view.findViewById<TextView>(R.id.sheet_dir_hint).text = directionInfo()
            view.findViewById<TextView>(R.id.sheet_scope_hint)
                .setText(if (!folderScope()) R.string.scope_all_hint else if (layoutOwn) R.string.scope_book_hint else R.string.scope_folder_hint)
            // "Fit screen" reads as fit width in a column, which reads top to bottom only; two-page and
            // spreads in one file are paged left or right only, split or merged one page a screen.
            view.findViewById<View>(R.id.btn_fit_screen).isEnabled = mode == MODE_PAGED
            val sideways = mode == MODE_PAGED && !topToBottom()
            setGroupEnabled(view.findViewById(R.id.sheet_two_page), sideways)
            setGroupEnabled(view.findViewById(R.id.sheet_spreads), sideways && !spread)
            view.findViewById<MaterialSwitch>(R.id.sheet_first_alone).apply {
                isChecked = firstAlone()
                isEnabled = spread && favoriteFile() != null && analysis?.landscape != true
            }
            view.findViewById<MaterialSwitch>(R.id.sheet_join_spreads).apply {
                isChecked = prefs.joinSpreads
                isEnabled = sideways
            }
            // Seams play a part only two pages a screen or with spreads merged; split ones never do.
            view.findViewById<MaterialSwitch>(R.id.sheet_ignore_seams).apply {
                isChecked = ignoreSeams
                isEnabled = sideways && prefs.joinSpreads && favoriteFile() != null && (spread || spreadDisplay == SpreadDisplay.MERGE)
            }
            view.findViewById<MaterialSwitch>(R.id.sheet_auto_crop).apply {
                isChecked = autoCrop
                isEnabled = !slicesShown()
            }
            view.findViewById<TextView>(R.id.sheet_spacing_value).text = spacingLabel()
            view.findViewById<Slider>(R.id.sheet_spacing).safeSet(spacingDp.toFloat())
            sheetBrightness?.show(brightness)
            sheetAdjustments?.invoke()
            view.findViewById<MaterialSwitch>(R.id.sheet_night).isChecked = nightFilter
            view.findViewById<MaterialSwitch>(R.id.sheet_auto_next).isChecked = prefs.autoNext
            view.findViewById<TextView>(R.id.sheet_auto_speed_value).text = autoSpeedLabel()
            view.findViewById<Slider>(R.id.sheet_auto_speed).safeSet(AutoScroll.indexOf(prefs.autoSpeed).toFloat())
            view.findViewById<MaterialSwitch>(R.id.sheet_keep_on).isChecked = keepOn
            view.findViewById<MaterialSwitch>(R.id.sheet_fullscreen).isChecked = prefs.fullscreen
            syncAi(view)
        } finally {
            syncingSheet = false
        }
    }

    // ------------------------------------------------------- image processing

    /** The sheet's model picker of each AI step. */
    private val aiPickers = listOf(
        AiStep.ARTIFACTS to R.id.sheet_ai_artifacts,
        AiStep.DESCREEN to R.id.sheet_ai_descreen,
        AiStep.UPSCALE to R.id.sheet_ai_upscale
    )

    private val aiModels by lazy { ModelStore.of(this) }

    /** The page times measured here, for the chain's load estimate. */
    private val aiTimes by lazy { PageTimes.of(this) }

    /** The model downloads last shown in the sheet. */
    private var shownDownloads: Downloads? = null

    /**
     * While the sheet is open and a model downloads, shows its progress; asks every
     * [DOWNLOAD_POLL_MS] rather than redrawing at every update.
     */
    private val followDownloads = object : Runnable {
        override fun run() {
            handler.removeCallbacks(this)
            if (sheet == null) return
            val now = ModelDownloads.state.value
            if (now != shownDownloads) {
                shownDownloads = now
                syncSheet()
            }
            if (now.states.values.any { it is DownloadState.Running }) handler.postDelayed(this, DOWNLOAD_POLL_MS)
        }
    }

    /** Whose AI picks the open book goes by: its own, its folder's or a default chain's. */
    private enum class AiScope { BOOK, FOLDER, DEFAULT }

    private fun aiScope(): AiScope = when {
        aiOwn() != null -> AiScope.BOOK
        aiOfFolder() != null -> AiScope.FOLDER
        else -> AiScope.DEFAULT
    }

    /** This book's own AI picks; null when it follows its folder's or a default chain. */
    private fun aiOwn(): AiPicks? = bookId?.let { library.aiPicks(it) }

    /** The AI picks of the book's folder; null when it has none of its own. */
    private fun aiOfFolder(): AiPicks? = aiKindFolder()?.let(library::folderAiPicks)

    /** The folder whose books the models or a default chain picked in the sheet apply to; none for another app's document. */
    private fun aiKindFolder(): String? = favoriteFile()?.parent

    /** The default chain the open book runs without picks of its own: its own kind, its folder's, else by its direction on screen. */
    private fun aiKind(): ChainKind = aiKindIn(readingDir)

    /** [aiKind] with the book read in [dir]. */
    private fun aiKindIn(dir: String): ChainKind =
        ChainKind.resolve(bookId?.let(library::chainKind), aiKindFolder()?.let(library::folderChainKind), dir == "rtl")

    /** [aiKind] as the book's next open has it: in the direction found too late to turn this one ([detectionNext]), if any. */
    private fun aiKindNext(): ChainKind {
        val found = detectionNext?.takeIf { prefs.detectDirection && folderLayout?.dirSettled != true && slices == null && !tallStripOn() }
        return aiKindIn(found?.direction?.key ?: readingDir)
    }

    /** [aiKind] of the next chapter laid in behind this one, which reads in this one's direction. */
    private fun stripAheadKind(): ChainKind =
        ChainKind.resolve(stripAheadId?.let(library::chainKind), stripAheadFile?.parent?.let(library::folderChainKind), readingDir == "rtl")

    /** True while a default chain picked in the sheet is kept for the book's folder: it has one, and the book has no kind of its own. */
    private fun aiKindForFolder(): Boolean = aiKindFolder() != null && bookId?.let(library::chainKind) == null

    /** The picks the sheet shows: those this book goes by ([AiChain.picks]), whether they run now or not. */
    private fun aiShown(): AiPicks = AiChain.picks(prefs, aiOwn(), aiKind(), aiOfFolder())

    /**
     * Shows the AI picks this book runs, each model's download state, whose picks they are, their
     * load estimate under them and a heavy chain's note ([ModelText.slowNote]); for its folder's,
     * the steps picked and the default chain the rest follow ([aiFolderHints]); for a default
     * chain, which one and whether the book or its folder picked it. With Keep it simple on, the chain's advanced step ([AdvancedSettings.aiStep]) shows only when a model is picked there, as in Settings' summary.
     */
    private fun syncAi(view: View) {
        val scope = aiScope()
        val running = AiChain.runs(prefs, aiOwn())
        val picks = aiShown()
        val kind = aiKind()
        val states = ModelDownloads.state.value.states
        for ((step, id) in aiPickers) {
            val m = Models.at(step, picks.id(step))
            val button = view.findViewById<MaterialButton>(id)
            button.text = ModelText.choice(this, m, m != null && aiModels.installed(m), m?.let { states[it.id] })
            val shown = !AdvancedSettings.aiStep(step, kind) || !prefs.keepSimple || m != null
            button.visibility = if (shown) View.VISIBLE else View.GONE
            aiLabels[step]?.let { view.findViewById<View>(it).visibility = button.visibility }
        }
        val load = AiLoad.pageMs(picks.models, aiTimes::estimate)
        view.findViewById<AiLoadBar>(R.id.ai_load_bar).apply {
            pageMs = load
            // Dimmed while the chain shown does not run, as in Settings.
            isEnabled = running
        }
        view.findViewById<View>(R.id.btn_ai_book).isEnabled = book() != null
        view.findViewById<View>(R.id.btn_ai_folder).isEnabled = aiKindFolder() != null
        view.findViewById<View>(R.id.sheet_ai_kind_row).visibility = if (scope == AiScope.DEFAULT) View.VISIBLE else View.GONE
        setGroupEnabled(view.findViewById(R.id.sheet_ai_kind), book() != null || aiKindFolder() != null)
        view.findViewById<MaterialSwitch>(R.id.sheet_ai_kind_folder).apply {
            isChecked = aiKindForFolder()
            isEnabled = book() != null && aiKindFolder() != null
        }
        val hints = when (scope) {
            AiScope.BOOK -> listOf(getString(if (aiOfFolder()?.ids.isNullOrEmpty()) R.string.ai_scope_book_hint else R.string.ai_scope_book_in_folder_hint))
            AiScope.FOLDER -> aiFolderHints(kind)
            AiScope.DEFAULT -> listOfNotNull(getString(R.string.ai_scope_default_hint, ModelText.kind(this, kind)).takeIf { running })
        }
        val auto = scope == AiScope.DEFAULT && bookId?.let(library::chainKind) == null && aiKindFolder()?.let(library::folderChainKind) == null
        val notes = hints + listOfNotNull(
            getString(R.string.ai_scope_default_off_hint).takeIf { !running },
            getString(R.string.ai_kind_auto_hint).takeIf { auto },
            ModelText.slowNote(this, prefs.saverAi).takeIf { running && AiChain.slow(load) }
        ) + if (running) refused(picks.models) else emptyList()
        view.findViewById<TextView>(R.id.sheet_ai_hint).text = notes.joinToString("\n")
    }

    /** What the sheet says of the folder's picks: each step picked with its model, and that the others follow [kind]'s default chain. */
    private fun aiFolderHints(kind: ChainKind): List<String> {
        val picks = aiOfFolder()?.ids.orEmpty()
        if (picks.isEmpty()) return listOf(getString(R.string.ai_scope_folder_empty_hint, ModelText.kind(this, kind)))
        val named = AiStep.entries.filter { it in picks }.listed(this) { step ->
            val m = Models.at(step, picks[step])
            getString(R.string.ai_chain_of, ModelText.step(this, step), m?.let { ModelNames.short(this, it) } ?: getString(R.string.ai_none))
        }
        return listOfNotNull(
            getString(R.string.ai_scope_folder_hint, named),
            getString(R.string.ai_scope_folder_rest_hint, ModelText.kind(this, kind)).takeIf { picks.size < AiStep.entries.size }
        )
    }

    /** A line for each of [models] the reader's AI could not open, saying why. */
    private fun refused(models: List<AiModel>): List<String> =
        models.mapNotNull { m -> readerAi.refusal(m.id)?.let { ModelText.refused(this, m, it) } }

    /** The label above each step's picker that can be hidden. */
    private val aiLabels = mapOf(AiStep.ARTIFACTS to R.id.sheet_ai_artifacts_label, AiStep.DESCREEN to R.id.sheet_ai_descreen_label)

    /**
     * Makes the open book go by [scope]'s AI picks. This book: its own, starting from what it
     * runs now. This folder: its own are dropped, and a folder without picks gets a row with
     * none picked, which changes nothing it runs. Default: its own are dropped, which leaves it
     * its folder's; the folder's go, for every book in it, once the book has none of its own or
     * the folder picked none. A folder's picks removed so also turn suggested models down for it.
     * Picks dropped that ran the only models turn image processing off ([aiOffIfIdle]).
     */
    private fun setAiScope(scope: AiScope) {
        if (scope == aiScope()) return
        val book = book()
        val own = aiOwn()
        val folder = aiKindFolder()
        val ofFolder = aiOfFolder()
        if (scope == AiScope.BOOK) {
            library.setAiPicks(book ?: return, AiChain.startingPicks(prefs, aiKind(), ofFolder))
        } else {
            if (scope == AiScope.FOLDER && folder == null) return
            if (own != null) library.setAiPicks(book ?: return, null)
            if (folder != null && scope == AiScope.FOLDER && ofFolder == null) library.setFolderAiPicks(folder, AiPicks())
            if (folder != null && scope == AiScope.DEFAULT && ofFolder != null) {
                val picked = ofFolder.ids.isNotEmpty()
                if (own == null || !picked) library.setFolderAiPicks(folder, null)
                if (own == null && picked) library.setAiSuggestDeclined(folder, true)
            }
            if (own?.pauses == true || (own == null && !ofFolder?.ids.isNullOrEmpty())) aiOffIfIdle()
        }
        aiChanged()
    }

    /** Runs [kind]'s default chain: for the book's whole folder while [aiKindForFolder], else for this book. */
    private fun setAiKind(kind: ChainKind) {
        val folder = aiKindFolder()
        val book = book()
        when {
            aiKindForFolder() && folder != null -> library.setFolderChainKind(folder, kind)
            book != null -> library.setChainKind(book, kind)
            else -> return
        }
        aiChanged()
    }

    /**
     * Keeps the default chain the book runs now for its [whole] folder, the book's own kind
     * dropped, or for this book alone; the chain shown stays. A folder without a kind is left
     * following its books' directions when the book's kind is what its direction gives.
     */
    private fun setAiKindForFolder(whole: Boolean) {
        val book = book() ?: return
        val folder = aiKindFolder() ?: return
        if (whole == aiKindForFolder()) return
        val now = aiKind()
        if (whole) {
            library.setChainKind(book, null)
            val byDirection = ChainKind.resolve(null, null, readingDir == "rtl")
            if (library.folderChainKind(folder) != null || now != byDirection) library.setFolderChainKind(folder, now)
        } else {
            library.setChainKind(book, now)
        }
        aiChanged()
    }

    /**
     * The models [step] can run ([ModelPicker]), the one this book runs checked; slow ones only
     * while Keep it simple is off, or when running; imported ones too
     * ([minty.emanata.ai.Models.offered]). A row tap picks and closes; a level slider
     * picks as it is let go or rests, or as the picker closes, and stays open. A level passed
     * over stops the download its pick brought (by the pages shown); as the picker closes, the
     * model picked last downloads and the levels passed over that came with their picks are
     * deleted ([PickerDownloads]). Every pick goes to the chain shown as it opened ([aiTarget]),
     * even when the book's direction or ID arrives meanwhile.
     */
    private fun showAiChoices(step: AiStep) {
        var dialog: AlertDialog? = null
        val picks = PickerDownloads.of(aiModels)
        val target = aiTarget()
        // A row tap's pick downloads (or asks) as it is made; closing leaves it to that.
        var tapped: String? = null
        val picker = ModelPicker.of(this, step, prefs.keepSimple, Models.at(step, aiShown().id(step))?.id) { id, done ->
            if (done) {
                tapped = id
                dialog?.dismiss()
            }
            picks.picked(id)
            pickAi(step, id, target, download = done)
            for (m in picks.passedOver(id, aiChosenIds(target))) ModelDownloads.cancel(m.id)
        }
        dialog = AlertDialog.Builder(this)
            .setTitle(ModelText.step(this, step))
            .setView(picker.view)
            .setNegativeButton(R.string.close, null)
            .setOnDismissListener {
                picker.flush()
                if (!picks.any) return@setOnDismissListener
                for (m in picks.passedOver(picker.picked, aiChosenIds(target))) ModelDownloads.delete(aiModels, m)
                if (picker.picked != tapped) (Models.byId(picker.picked) as? FileSet)?.let(::downloadPicked)
                followDownloads.run()
            }
            .showKeepingFullscreen()
    }

    /** The ids of the models both default chains, this book's own picks and its folder's, and [target]'s run. */
    private fun aiChosenIds(target: AiTarget): Set<String> =
        (ChainKind.entries.map { AiPicks.of(prefs, it) } +
            listOfNotNull(aiOwn(), aiOfFolder(), target.own?.let { library.aiPicks(it.id) }, target.folder?.let(library::folderAiPicks)))
            .flatMap { it.ids.values }.filterNotNull().toSet()

    /** Where picks go: book [own]'s own picks, else [folder]'s, else [kind]'s default chain. */
    private data class AiTarget(val own: BookRef?, val folder: String?, val kind: ChainKind)

    /** Where picks made now go: the picks this book goes by ([aiScope]). */
    private fun aiTarget(): AiTarget = aiScope().let { scope ->
        AiTarget(book()?.takeIf { scope == AiScope.BOOK }, aiKindFolder()?.takeIf { scope == AiScope.FOLDER }, aiKind())
    }

    /**
     * Runs model [id] (null: none) at [step] in [target]: its book's own picks, else its
     * folder's, else its default chain; the other steps' picks are kept. Picking a model for a
     * chain that waits while image processing is off turns that on, for both default chains and
     * every folder's picks; None there turns it off once nothing is left to run ([aiOffIfIdle]).
     * With [download], a model not downloaded starts downloading.
     */
    private fun pickAi(step: AiStep, id: String?, target: AiTarget, download: Boolean) {
        val book = target.own
        val own = book?.let { library.aiPicks(it.id) }
        if (book != null && own != null) {
            library.setAiPicks(book, own.with(step, id))
            if (own.pauses) switchAi(id)
        } else if (target.folder != null) {
            library.setFolderAiPicks(target.folder, (library.folderAiPicks(target.folder) ?: AiPicks()).with(step, id))
            switchAi(id)
        } else {
            prefs.setAiModel(step, id, target.kind)
            switchAi(id)
        }
        if (download) (Models.byId(id) as? FileSet)?.let(::downloadPicked)
        aiChanged()
        followDownloads.run()
    }

    /** Turns image processing on for model [id] just picked, or off for None ([aiOffIfIdle]). */
    private fun switchAi(id: String?) {
        if (id != null) prefs.aiEnabled = true else aiOffIfIdle()
    }

    /** Turns image processing off when no default chain, folder or book it runs for picks a model ([AiChain.noneChosen]). */
    private fun aiOffIfIdle() {
        if (prefs.aiEnabled && AiChain.noneChosen(prefs, library.pausingAiPicks())) prefs.aiEnabled = false
    }

    /** Downloads picked model [m] unless in place, asking first while "Model downloads" asks ([DownloadAsk]). */
    private fun downloadPicked(m: FileSet) {
        if (DownloadAsk.start(this, prefs, aiModels, listOf(m), answered = followDownloads::run) { it.showKeepingFullscreen() }) askedModels += m.id
    }

    /** Models this reader asked the user's OK for, each once: one held after Not now stays held until the next reader. */
    private val askedModels = HashSet<String>()

    /** True while the dialog [askStarted] showed is up. */
    private var askingStarted = false

    /** The models this reader started itself ([ReaderAi.started]) that wait for the user's OK, in [d]. */
    private fun heldStarted(d: Downloads = ModelDownloads.state.value): List<FileSet> =
        readerAi.started.value.filter { unconfirmed(d, it) }.mapNotNull { Models.byId(it) as? FileSet }

    private fun unconfirmed(d: Downloads, id: String) = (d.states[id] as? DownloadState.Failed)?.failure == DownloadFailure.UNCONFIRMED

    /**
     * While "Model downloads" asks, asks the user's OK in one dialog for the models this reader
     * started for its pages and holds for it, each once ([askedModels]).
     */
    private fun askStarted() {
        if (askingStarted || isFinishing || !prefs.modelAsk) return
        val held = heldStarted().filter { it.id !in askedModels && !aiModels.installed(it) }
        if (held.isEmpty()) return
        askedModels += held.map { it.id }
        askingStarted = DownloadAsk.start(this, prefs, aiModels, held, answered = {
            askingStarted = false
            followDownloads.run()
            askStarted()
        }) { it.showKeepingFullscreen() }
    }

    /** Asks for the models this reader starts itself as they come to wait for the user's OK ([askStarted]). */
    private fun followStarted() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(readerAi.started, ModelDownloads.state) { started, d -> started.filterTo(HashSet()) { unconfirmed(d, it) } }
                    .distinctUntilChanged()
                    .collect { askStarted() }
            }
        }
    }

    /** The models the open book's page [src] waits for that are held for the user's OK: its chain's, and those this reader started. */
    private fun heldFor(src: PageSource): List<FileSet> {
        val d = ModelDownloads.state.value
        return (readerAi.runsFor(src.bookKey) + readerAi.started.value)
            .filter { unconfirmed(d, it) }
            .mapNotNull { Models.byId(it) as? FileSet }
            .filter { !aiModels.installed(it) }
    }

    /**
     * Reads the books' AI chains again; the pages shown go through the new chain when this
     * book's or the next chapter's changed or the AI thresholds or a fallback upscaler changed, else those the shape of
     * the book's pages changed ([aiShapes]) through the models they need now ([replan]).
     */
    private fun aiChanged() {
        val books = listOfNotNull(source, stripAhead).map { it.bookKey }
        val before = books.map { readerAi.chainFor(it) }
        readerAi.refresh()
        aiKinds()
        val reshaped = aiShapes()
        val moved = readerAi.rulesMoved()
        val after = books.map { readerAi.chainFor(it) }
        val changed = after != before
        // The chain read changed, if only for a moment: whether AI keeps up is judged afresh, the hour too.
        if (after.firstOrNull() != before.firstOrNull()) keepUpOf(this).reset()
        if (changed || moved) adapter?.aiChanged() else replan(reshaped)
        aiBooks()
        syncSheet()
    }

    /**
     * Takes an item read as a sample of whether AI keeps up with [chain] ([AiKeepUp]); with an
     * alert due, says so in [note]'s bar, whose buttons turn AI off where the chain is picked
     * ([aiOffAction]) and open the sheet at image processing. Nothing while the
     * switch is off ([Prefs.aiPaceWarn]). An alert due while a sheet, dialog or menu is open is
     * dropped: the window starts over, the hour is not spent. The bar goes once Settings turned the
     * switch off or changed the models.
     */
    private fun aiSampled(chain: String, finished: Boolean) {
        val keepUp = keepUpOf(this)
        if (!prefs.aiPaceWarn) {
            keepUp.clear()
            return
        }
        val done = keepUp.sample(chain, finished) ?: return
        if (sheetDialog != null || !hasWindowFocus() || isFinishing) return
        keepUp.shown(chain)
        val models = aiChainRun()
        note.show(
            resources.getQuantityString(R.plurals.ai_pace_note, AiKeepUp.WINDOW, AiKeepUp.WINDOW - done, AiKeepUp.WINDOW),
            listOfNotNull(aiOffAction(), ReaderNote.Action(R.string.ai_pace_action) { showReaderSheet(R.id.sheet_ai_section) }),
            holds = { prefs.aiPaceWarn && aiChainRun() == models }
        )
    }

    /**
     * The button leaving pages without AI: every book's of the folder without models of its own, or
     * this book's alone when it has its own or no folder. The picks are kept as None at every step,
     * image processing left as it is. Null where neither can be kept.
     */
    private fun aiOffAction(): ReaderNote.Action? {
        val book = book()
        val folder = aiKindFolder()
        return when {
            folder != null && aiOwn() == null -> ReaderNote.Action(R.string.ai_off_folder) {
                library.setFolderAiPicks(folder, AiPicks.NONE)
                aiChanged()
            }
            book != null -> ReaderNote.Action(R.string.ai_off_book) {
                library.setAiPicks(book, AiPicks.NONE)
                aiChanged()
            }
            else -> null
        }
    }

    /** Judges the open book for a model to suggest ([suggestAi]). */
    private var suggestJob: Job? = null

    /** The open book's folder once its pages were found worth cleaning up, until the bar can say so ([showSuggestion]). */
    private var suggestFor: String? = null

    /** The folders this reader suggested a model for, answered or not: once each. */
    private val suggestedFolders = HashSet<String>()

    /**
     * Once a late finding of [book]'s direction settled which default chain it runs, judges it by
     * a few of its pages ([AiSuggestion]) and suggests cleaning them up. Nothing is
     * read where nothing may be suggested ([suggestionFolder]).
     */
    private fun suggestAi(book: File, src: PageSource) {
        suggestJob?.cancel()
        suggestFor = null
        suggestJob = lifecycleScope.launch {
            directionSettled()
            if (source !== src || file != book || suggestionFolder(book, src) == null) return@launch
            val worth = withContext(AppDispatchers.io) { AiSuggestion.worthCleaning(src) { !isActive } }
            // Detected again meanwhile ([redetect]).
            directionSettled()
            if (source !== src || file != book) return@launch
            if (!worth) return@launch
            suggestFor = suggestionFolder(book, src)
            showSuggestion()
        }
    }

    /** Waits until no detection of the open book's direction runs: one may start another as it ends ([redetect]). */
    private suspend fun directionSettled() {
        while (true) (lateDetectionJob?.takeIf { it.isActive } ?: return).join()
    }

    /**
     * The folder a model may be suggested for as [book] is read ([suggestible]); null for one this
     * reader asked about, and for a book whose pages take no AI (PDF), or cost too much to read
     * now: a solid archive, or while background reads are held back ([Thrift.pausedScans], [sharedHeld]).
     */
    private fun suggestionFolder(book: File, src: PageSource): String? {
        if (src.isVector || !src.cheapSizes || applied.thrift.pausedScans || sharedHeld(book)) return null
        return aiKindFolder()?.takeIf { it !in suggestedFolders && suggestible(it) }
    }

    /**
     * True while the settings and picks leave a cleanup to suggest for [folder], the open book's:
     * suggestions and image processing on, suggestions not turned down for it, no models of the
     * folder's or the book's own, and no artifact removal in the default chain it runs ([aiKindNext]).
     */
    private fun suggestible(folder: String): Boolean =
        prefs.aiSuggest != AiSuggest.OFF && prefs.aiEnabled && !library.aiSuggestDeclined(folder) &&
            aiOwn() == null && aiOfFolder()?.ids.isNullOrEmpty() &&
            AiPicks.of(prefs, aiKindNext()).models.none { it.step == AiStep.ARTIFACTS }

    /**
     * Suggests the cleanup for the folder found ([suggestFor]), if it still holds, in [note]'s bar:
     * offered, or used at once with Undo ([Prefs.aiSuggest]). It waits while a dialog, the sheet or another bar is up. Use
     * makes the model the folder's own at its step, the other steps still following the default
     * chain; No and Undo keep the folder from being asked about again. An offer goes once Settings
     * leaves nothing to suggest, or another cleanup.
     */
    private fun showSuggestion() {
        val folder = suggestFor ?: return
        if (note.shown || !hasWindowFocus() || sheetDialog?.isShowing == true || isFinishing) return
        suggestFor = null
        val book = file ?: return
        val src = source ?: return
        if (suggestionFolder(book, src) != folder) return
        suggestedFolders += folder
        val model = AiSuggestion.cleanup(aiKindNext())
        val was = library.folderAiPicks(folder)
        fun use() {
            library.setFolderAiPicks(folder, AiPicks().with(model.step, model.id))
            aiChanged()
        }
        val name = ModelNames.short(this, model)
        if (prefs.aiSuggest == AiSuggest.AUTO) {
            use()
            note.show(getString(R.string.ai_suggest_used, name), listOf(
                ReaderNote.Action(R.string.ai_suggest_undo) {
                    library.setFolderAiPicks(folder, was)
                    library.setAiSuggestDeclined(folder, true)
                    aiChanged()
                }
            ))
            return
        }
        note.show(getString(R.string.ai_suggest_ask, name), listOf(
            ReaderNote.Action(R.string.ai_suggest_use, ::use),
            ReaderNote.Action(R.string.ai_suggest_no) { library.setAiSuggestDeclined(folder, true) },
            ReaderNote.Action(R.string.ai_suggest_always) {
                prefs.aiSuggest = AiSuggest.AUTO
                use()
            }
        ), holds = { suggestible(folder) && AiSuggestion.cleanup(aiKindNext()) == model })
    }

    /**
     * The shape of the pages of a book [marked] manga or not by its ComicInfo (null: unread),
     * which sets the size they are read at for AI: by the direction on screen and its pages'
     * shapes found ([pages]; null: none yet).
     */
    private fun aiShape(marked: ComicInfo.Manga?, pages: Spreads.Analysis?): BookShape =
        BookShape.of(PageClass.manga(readingDir == "rtl", marked), topToBottom(), pages)

    /**
     * Reads what [src]'s ComicInfo says of manga where that is cheap, then reads its pages by it
     * ([syncAiShape]); a ComicInfo only unpacking pages reaches is left to Book info. With [spreads],
     * takes what it says of its pages too ([takeMarks]).
     */
    private fun readMarked(src: PageSource, spreads: Boolean) {
        markedJob?.cancel()
        markedJob = lifecycleScope.launch {
            val (marked, marks) = withContext(AppDispatchers.io) {
                runCatching { src.comicInfo(cheapOnly = true) }.getOrNull()?.manga to if (spreads) PageMarks.read(src) else emptyList()
            }
            if (source !== src) return@launch
            // Book info may have read a ComicInfo too costly here meanwhile.
            if (bookMarked?.takeIf { it.first === src }?.second == null) {
                bookMarked = src to marked
                syncAiShape()
            }
            takeMarks(src, marks)
        }
    }

    /**
     * Tells the reader's AI the shape of each open book's pages ([aiShape]; the chapter laid in
     * behind this one by its own ComicInfo, its pages not found yet); the shape told before, by book key ("" for none), of each
     * whose shape changed and whose pages go through AI.
     */
    private fun aiShapes(): Map<String, BookShape> {
        val was = HashMap<String, BookShape>()
        val marked = bookMarked?.takeIf { it.first === source }?.second
        val shapes = listOfNotNull(source?.let { it to aiShape(marked, analysis) }, stripAhead?.let { it to aiShape(stripAheadMarked, null) })
        // Every book is told; only a change on one AI processes matters.
        for ((s, shape) in shapes) readerAi.shape(s.bookKey, shape)?.let { if (readerAi.enhances(s)) was[s.bookKey.orEmpty()] = it }
        return was
    }

    /** Processes anew the pages shown of the books whose shape was [was] (by book key) that are read otherwise now ([ReaderAi.replanned]). */
    private fun replan(was: Map<String, BookShape>) {
        if (was.isEmpty()) return
        adapter?.aiReplanned { src, index, target, width, height ->
            was[src.bookKey.orEmpty()]?.let { readerAi.replanned(src, index, target, width, height, it) } == true
        }
    }

    /** The shape of the open book's pages the reader's AI reads them by; null without a book or while the screen's ppi is unknown. */
    internal fun aiShapeRun(): BookShape? = source?.let { readerAi.readSize(it.bookKey)?.shape }

    /** The default chain the reader's AI runs for the open book, or with [ahead] the chapter laid in behind it; null without one. */
    internal fun aiKindRun(ahead: Boolean = false): ChainKind? = (if (ahead) stripAhead else source)?.let { readerAi.kindOf(it.bookKey) }

    /** The models the reader's AI runs for the open book, or with [ahead] the chapter laid in behind it; null without one. */
    internal fun aiChainRun(ahead: Boolean = false): List<AiModel>? = (if (ahead) stripAhead else source)?.let { readerAi.chainFor(it.bookKey) }

    /** Tells the reader's AI the default chain each open book runs without picks of its own, and the folder whose picks go over it. */
    private fun aiKinds() {
        source?.let {
            readerAi.kind(it.bookKey, aiKind())
            readerAi.folder(it.bookKey, aiKindFolder())
        }
        stripAhead?.let {
            readerAi.kind(it.bookKey, stripAheadKind())
            readerAi.folder(it.bookKey, stripAheadFile?.parent)
        }
    }

    /**
     * Shows the open book through the other default chain when the one it runs changed with its
     * direction, and its pages through the models their read size calls for when its shape changed.
     */
    private fun syncAiKind() {
        val src = source ?: return
        if (readerAi.kindOf(src.bookKey) != aiKind()) aiChanged() else syncAiShape()
    }

    /** Shows the open books' pages through the models their read size calls for when the shape of their pages changed ([aiShapes]). */
    private fun syncAiShape() {
        replan(aiShapes())
    }

    /** Tells the reader's AI the open book's page sizes found ([pageSizes]), then its shape ([syncAiShape]). Once they are the open book's. */
    private fun syncAiSizes() {
        source?.let { readerAi.knowSizes(it, pageSizes) }
        syncAiShape()
    }

    /**
     * Tells the reader's AI the IDs found for the open books (their own picks apply even when
     * their keys hold none) and the default chain each runs, and closes the models none of them runs.
     */
    private fun aiBooks() {
        aiKept = aiOwn() to aiOfFolder()
        readerAi.know(source?.bookKey, bookId)
        readerAi.know(stripAhead?.bookKey, stripAheadId)
        aiKinds()
        syncAiShape()
        val keep = listOfNotNull(source, stripAhead).flatMapTo(HashSet()) { s -> readerAi.runsFor(s.bookKey) }
        readerAi.closeModels(keep)
        followModels(keep.isNotEmpty())
    }

    /** Wakes pages waiting for a model ([followModels]); null while no open book runs one. */
    private var modelsJob: Job? = null

    /**
     * While [on] (an open book runs models), lets pages waiting for a model go on once it is in,
     * whether or not the sheet is open, and once one failed, when the queue stops asking for it.
     * An imported model deleted leaves the books' chains.
     */
    private fun followModels(on: Boolean) {
        if (!on) {
            modelsJob?.cancel()
            modelsJob = null
            return
        }
        if (modelsJob != null) return
        modelsJob = lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                ModelDownloads.state.map { d -> d.generation to d.states.filterValues { it is DownloadState.Failed }.keys }
                    .distinctUntilChanged()
                    .collect { if (listOfNotNull(source, stripAhead).any { readerAi.outdated(it.bookKey) }) aiChanged() else adapter?.aiWake() }
            }
        }
    }

    private fun <T> syncSegments(view: View, s: Segments<T>) {
        val now = s.current()
        val id = s.buttons.firstOrNull { it.second == now }?.first ?: s.buttons.first().first
        view.findViewById<MaterialButtonToggleGroup>(s.group).check(id)
    }

    private fun setGroupEnabled(group: ViewGroup, enabled: Boolean) {
        group.isEnabled = enabled
        for (i in 0 until group.childCount) group.getChildAt(i).isEnabled = enabled
    }

    private fun spacingLabel(): String =
        getString(R.string.menu_page_spacing) + DetailText.SEPARATOR + getString(R.string.size_dp, spacingDp)

    private fun autoSpeedLabel(): String =
        getString(R.string.pref_auto_speed) + DetailText.SEPARATOR + AutoScrollText.of(resources, prefs.autoSpeed)

    /** The speed at a position of the sheet's slider, which steps through [AutoScroll.SPEEDS]. */
    private fun speedAt(position: Float): Float = AutoScroll.SPEEDS[position.toInt().coerceIn(0, AutoScroll.SPEEDS.size - 1)]

    /** Snaps a value onto the slider's step grid before assigning it. */
    private fun Slider.safeSet(value: Float) {
        val step = stepSize
        val snapped = if (step > 0f) valueFrom + Math.round((value - valueFrom) / step) * step else value
        this.value = snapped.coerceIn(valueFrom, valueTo)
    }

    // ------------------------------------------------------------------ auto-scroll

    /** The menu's Auto-scroll: starts it with the bars out of the way, or ends it. */
    private fun toggleAutoScroll() {
        if (autoScrolling) return stopAutoScroll()
        if (source == null) return
        if (barsVisible) toggleBars()
        startAutoScroll()
    }

    /** Turns auto-scroll on: running, unless [autoPaused]. Bars that show stay. */
    private fun startAutoScroll() {
        if (source == null || autoScrolling) return
        autoScrolling = true
        autoByHand = false
        autoClock.reset()
        autoPage = shownItem()
        paceAutoScroll()
        invalidateOptionsMenu()
    }

    private fun stopAutoScroll() {
        if (!autoScrolling) return
        autoScrolling = false
        autoProgress.visibility = View.GONE
        paceAutoScroll()
        invalidateOptionsMenu()
    }

    /** Stop on the chip: ends auto-scroll, also one on its way into the next book. */
    private fun endAutoScroll() {
        autoScrollInto = null
        keepAutoScroll = false
        stopAutoScroll()
    }

    /** The reader moves by hand (a swipe, a volume key, a jump): with its chip in view auto-scroll pauses, else it ends. */
    private fun takeOver() {
        if (!barsVisible) return stopAutoScroll()
        autoPaused = true
        paceAutoScroll()
    }

    /** Runs auto-scroll while it is on and nothing pauses or holds it. Only then does it keep the screen on; standing still counts as reading once a page is turned by hand ([autoByHand]). */
    private fun paceAutoScroll() {
        val run = autoScrolling && !autoPaused && autoHolds.isEmpty() && !covered()
        if (run != autoRunning) {
            autoRunning = run
            if (run) {
                autoByHand = false
                autoLastFrame = SystemClock.uptimeMillis()
                autoDelay = FRAME_MS
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                handler.post(autoTick)
            } else {
                handler.removeCallbacks(autoTick)
                applyKeepScreenOn()
            }
        }
        autoIdle.set(autoScrolling && !run && !autoByHand, SystemClock.elapsedRealtime())
        syncAutoChip()
    }

    /**
     * Holds auto-scroll until [letAutoScroll] is told the same [by]. What asks about the open book holds it at once,
     * or the next book could open behind it and take what is picked there; [covered] tells of every window, but later.
     */
    private fun holdAutoScroll(by: Any) {
        autoHolds += by
        paceAutoScroll()
    }

    private fun letAutoScroll(by: Any) {
        if (autoHolds.remove(by)) paceAutoScroll()
    }

    /** Holds auto-scroll until this dialog closes. */
    private fun <T : Dialog> T.holdingAutoScroll(): T = also { dialog ->
        holdAutoScroll(dialog)
        dialog.setOnDismissListener { letAutoScroll(dialog) }
    }

    /** True while a menu, a dialog or another screen has the focus; the app beside this one in a split screen covers nothing. */
    private fun covered(): Boolean = focusLost && (topResumed || !isInMultiWindowMode)

    @SuppressLint("ClickableViewAccessibility") // Swallows touches; as a clickable view it would offer screen readers a click that does nothing.
    private fun bindAutoChip() {
        autoChip = findViewById(R.id.auto_chip)
        autoChip.setOnTouchListener { _, _ -> true }
        autoSpeedText = findViewById(R.id.auto_speed)
        autoSpeedSize = autoSpeedText.textSize
        autoSpeedLine = autoSpeedText.lineHeight
        autoPlay = findViewById(R.id.auto_play)
        ViewCompat.setAccessibilityPaneTitle(autoChip, getString(R.string.menu_auto_scroll))
        autoPlay.setOnClickListener {
            autoPaused = !autoPaused
            paceAutoScroll()
        }
        TooltipCompat.setTooltipText(autoPlay, autoPlay.contentDescription)
        fun button(id: Int, onTap: () -> Unit) = findViewById<View>(id).run {
            TooltipCompat.setTooltipText(this, contentDescription)
            setOnClickListener { onTap() }
        }
        button(R.id.auto_slower) { stepAutoSpeed(-1) }
        button(R.id.auto_faster) { stepAutoSpeed(1) }
        button(R.id.auto_stop) { endAutoScroll() }
    }

    /** Takes the speed [notches] of the sheet's slider on; the new one is read out. */
    private fun stepAutoSpeed(notches: Int) {
        prefs.autoSpeed = AutoScroll.step(prefs.autoSpeed, notches) ?: return
        autoSpeedText.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        syncAutoChip()
    }

    /** Shows the chip, with the state and speed now, while auto-scroll is on, or going on into another book, and the bars show; the open preview strip takes its place. */
    private fun syncAutoChip() {
        val show = (autoScrolling || keepAutoScroll) && barsVisible && !seekPanelShown
        if (show) {
            val speed = prefs.autoSpeed
            showAutoSpeed()
            val label = getString(if (autoPaused) R.string.auto_play else R.string.auto_pause)
            if (autoPlay.contentDescription != label) {
                autoPlay.setImageResource(if (autoPaused) R.drawable.ic_play else R.drawable.ic_pause)
                autoPlay.contentDescription = label
                TooltipCompat.setTooltipText(autoPlay, label)
            }
            findViewById<View>(R.id.auto_slower).isEnabled = AutoScroll.step(speed, -1) != null
            findViewById<View>(R.id.auto_faster).isEnabled = AutoScroll.step(speed, 1) != null
        }
        if (show == autoChipShown) return
        autoChipShown = show
        animateBar(autoChip, show)
        // The end card may need its place ([placeAutoChip]).
        if (show) autoChip.requestLayout()
    }

    /** Writes the speed on the chip in full; beside the buttons, where it wouldn't fit in two lines, only the screens a minute, as small as one line needs. */
    private fun showAutoSpeed() {
        val speed = prefs.autoSpeed
        val most = resources.getDimensionPixelSize(R.dimen.auto_speed_max_w)
        val wide = if (autoSpeedBeside > 0) minOf(most, autoSpeedBeside) else most
        var text = AutoScrollText.inTwo(resources, speed)
        var size = autoSpeedSize
        if (autoSpeedBeside > 0) {
            val room = (wide - autoSpeedText.paddingStart - autoSpeedText.paddingEnd).coerceAtLeast(1)
            val paint = TextPaint(autoSpeedText.paint).apply { textSize = autoSpeedSize }
            val high = 2 * autoSpeedLine > findViewById<View>(R.id.auto_buttons).height
            if (high || text.split(' ').any { paint.measureText(it) > room }) {
                text = AutoScrollText.screens(resources, speed).replace(' ', '\u00A0')
                size = floor(minOf(size, size * room / paint.measureText(text)))
            }
        }
        if (autoSpeedText.maxWidth != wide) autoSpeedText.maxWidth = wide
        autoSpeedText.setTextSize(TypedValue.COMPLEX_UNIT_PX, size)
        autoSpeedText.contentDescription = autoSpeedLabel()
        if (autoSpeedText.text.toString() != text) autoSpeedText.text = text
    }

    /**
     * Puts the chip just above the bottom bar: its speed over its buttons, or beside them in a window too low for that.
     * While the end card has no room above it, it is out of sight.
     */
    private fun placeAutoChip() {
        if (autoChip.visibility == View.GONE) return
        val gap = resources.getDimensionPixelSize(R.dimen.space_2)
        autoChip.translationY = (bottomBar.top - gap - autoChip.bottom).toFloat()
        // Not gone: still laid out, it is back as soon as there is room.
        autoChip.visibility = if (endCardFits(bottomBar.top - gap - autoChip.height)) View.VISIBLE else View.INVISIBLE
        val buttons = findViewById<View>(R.id.auto_buttons)
        val low = bottomBar.top - toolbar.bottom - 2 * gap < buttons.height + 3 * autoSpeedLine
        val beside = if (low) (autoChip.parent as View).width - 2 * gap - autoChip.paddingStart - autoChip.paddingEnd - buttons.width else 0
        if (beside == autoSpeedBeside) return
        autoSpeedBeside = beside
        // In the middle of a layout, the next one takes it.
        autoChip.post {
            autoChip.orientation = if (autoSpeedBeside > 0) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            showAutoSpeed()
        }
    }

    /**
     * One tick of auto-scroll at [Prefs.autoSpeed]: a strip scrolls on every frame; a page
     * turns once its time is up, a tall one scrolling to its bottom first as turning does, a thin
     * bar along the bottom edge filling meanwhile, a few times a second
     * ([AutoScrollClock.nextTickMs]) so the still page is not redrawn every frame. A page
     * turned by hand gets its full time.
     */
    private val autoTick = object : Runnable {
        override fun run() {
            if (!autoRunning) return
            val now = SystemClock.uptimeMillis()
            // A stalled main thread does not jump the run ahead.
            val dt = (now - autoLastFrame).coerceAtMost(autoDelay + MAX_LATE_MS)
            autoLastFrame = now
            val speed = prefs.autoSpeed
            if (mode == MODE_PAGED) {
                val count = source?.pageCount ?: return
                startAutoPage()
                if (autoClock.turn(dt, speed) && adapter?.scrollTall(shownItem(), forward = true) != true) {
                    val next = shownItem() + 1
                    if (next >= layout.itemCount(count)) {
                        finishAutoScroll()
                        return
                    }
                    goToItem(next)
                    autoPage = shownItem()
                }
                showAutoProgress(autoClock.progress(speed))
                autoDelay = autoClock.nextTickMs(speed, autoProgress.width)
            } else {
                autoProgress.visibility = View.GONE
                val px = autoClock.scroll(dt, speed, vertical.height)
                if (px > 0) vertical.scrollBy(0, px)
                // At the end of a short chapter the next one may be being laid in.
                val rolling = stripRollPending || stripAheadJob?.isActive == true
                if (!rolling && !vertical.canScrollVertically(1)) {
                    finishAutoScroll()
                    return
                }
                autoDelay = FRAME_MS
            }
            handler.postDelayed(this, autoDelay)
        }
    }

    /** Gives the page on screen its full time when it is another one than [autoClock] counts for; true when it is. */
    private fun startAutoPage(): Boolean {
        if (shownItem() == autoPage) return false
        autoClock.reset()
        autoPage = shownItem()
        return true
    }

    /** Fills [fraction] of the bottom edge, from where the reading direction starts. */
    private fun showAutoProgress(fraction: Float) {
        autoProgress.pivotX = if (readingDir == "rtl") autoProgress.width.toFloat() else 0f
        autoProgress.scaleX = fraction
        autoProgress.visibility = View.VISIBLE
    }

    /**
     * Ends an auto-scroll run at the end of a chapter; with "auto next chapter" on it goes on
     * in the next one once that opens ([setup] starts it there).
     */
    private fun finishAutoScroll() {
        val next = nextChapter()
        stopAutoScroll()
        if (prefs.autoNext && next != null) openChapter(next, scrolling = true)
    }

    private fun setAutoCrop(enabled: Boolean) {
        if (autoCrop == enabled) return
        autoCrop = enabled
        persistLayout()
        invalidateOptionsMenu()
        attach()
    }

    /**
     * When on, reaching the end of a chapter opens the next one directly instead of
     * offering the end-of-chapter prompt. In a continuous column the next chapter is
     * also opened right away and laid in behind this one, so reading never stops at
     * the boundary in the first place.
     */
    private fun setAutoNext(enabled: Boolean) {
        if (prefs.autoNext == enabled) return
        prefs.autoNext = enabled
        if (enabled) prepareStripAhead() else dropStripAhead()
        invalidateOptionsMenu()
        updateEndCard()
    }

    /**
     * True while the reader should skip the end card and roll into the next chapter:
     * with "Auto next chapter" on, or always in a one-page book ([onePage]).
     */
    private fun autoAdvance() = (prefs.autoNext || onePage()) && nextChapter() != null

    /** True when the open book has one page, as a loose image does: one picture of its folder, not a chapter. */
    private fun onePage() = source?.pageCount == 1

    /**
     * Watches for a swipe aimed past the end of the chapter. Paged reading clamps
     * at the last page, so without this the "auto next chapter" setting would have
     * nothing to act on; swiping there now just rolls into the next chapter. Strips
     * read downward, so their version of the gesture is a flick upward — and it only
     * has to catch the gap before the next chapter's pages have been laid in. Either way a swipe
     * counts only from where the chapter ended (or started) already, and none that panned the page its way.
     */
    private val overSwipeListener = object : RecyclerView.OnItemTouchListener {
        private var startX = 0f
        private var startY = 0f
        private var tracking = false

        /** True when the swipe began on the chapter's first page, where swiping back counts, or at its end, where swiping on does. */
        private var fromStart = false
        private var fromEnd = false

        override fun onInterceptTouchEvent(rv: RecyclerView, e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = e.x
                    startY = e.y
                    tracking = true
                    fromStart = atChapterStart()
                    fromEnd = atChapterEnd()
                }
                // A swipe is one finger's; the last one to lift may be another.
                MotionEvent.ACTION_POINTER_DOWN -> tracking = false
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val dx = e.x - startX
                    val dy = e.y - startY
                    val upright = mode != MODE_PAGED || topToBottom()
                    // "Forward" is leftward in a paged book (rightward in RTL) and a
                    // flick up for a book read top to bottom, paged or continuous.
                    val along = if (upright) -dy else if (readingDir == "rtl") dx else -dx
                    val across = if (upright) abs(dx) else abs(dy)
                    if (tracking && along > across * 2 && along > swipeMinPx() &&
                        autoAdvance() && fromEnd && atChapterEnd() && !pannedAt(rv, startX, startY, upright)
                    ) {
                        openNextChapter()
                    }
                    // Backward: rightward in a paged book (leftward in RTL), a flick down top to bottom.
                    // A zoomed page panned on past its edge hands the drag back, pan included.
                    if (tracking && e.actionMasked == MotionEvent.ACTION_UP && -along > across * 2 &&
                        -along > swipeMinPx() && fromStart && atChapterStart() && !pannedAt(rv, startX, startY, upright)
                    ) {
                        backAtStart()
                    }
                    tracking = false
                }
            }
            // Observing only: never intercept, or the page itself could not be paged.
            return false
        }

        override fun onTouchEvent(rv: RecyclerView, e: MotionEvent) = Unit

        override fun onRequestDisallowInterceptTouchEvent(disallow: Boolean) = Unit
    }

    /** True when the current gesture panned the page under ([x], [y]) in [rv] up or down ([upright]), or sideways ([ZoomImageView.pannedAlong]). */
    private fun pannedAt(rv: RecyclerView, x: Float, y: Float, upright: Boolean): Boolean =
        rv.findChildViewUnder(x, y)?.let { anyPanned(it, upright) } == true

    private fun anyPanned(v: View, upright: Boolean): Boolean = when (v) {
        is ZoomImageView -> v.pannedAlong(upright)
        is ViewGroup -> (0 until v.childCount).any { anyPanned(v.getChildAt(it), upright) }
        else -> false
    }

    /** True when the reader sits on the last page or at the bottom of a strip. */
    private fun atChapterEnd(): Boolean {
        val src = source ?: return false
        return when (mode) {
            MODE_PAGED -> layout.isLastItem(shownItem(), src.pageCount)
            else -> !vertical.canScrollVertically(1)
        }
    }

    /** True when the reader sits on the first page or at the top of a strip. */
    private fun atChapterStart(): Boolean {
        if (source == null) return false
        return when (mode) {
            MODE_PAGED -> shownItem() == 0
            else -> !vertical.canScrollVertically(-1)
        }
    }

    /** True when a strip shows the open chapter's first page whole, or from its top at the screen's, below what is left of the one read before ([stripBase]). */
    private fun firstPageWhole(): Boolean {
        val first = vertical.layoutManager?.findViewByPosition(stripBase) ?: return false
        return first.top == 0 || first.top > 0 && first.bottom <= vertical.height
    }

    private fun swipeMinPx(): Int = (resources.displayMetrics.widthPixels / 8f).toInt()

    // ------------------------------------------------------------------ chapter drawer

    /** The chapters of [src]: [Chapters.of] its page paths. */
    private fun chaptersOf(src: PageSource): List<Chapter> =
        Chapters.of(List(src.pageCount) { src.pageName(it) })

    /**
     * The chapter drawer from the start edge: the open book's chapters, then the files in
     * its folder, the current ones highlighted. A chapter goes to its first page, a file
     * opens. Opened from the toolbar or the menu, as an edge swipe would clash with the
     * system back gesture.
     */
    @SuppressLint("InflateParams") // A sheet's content has no parent yet.
    private fun showChapterDrawer() {
        val read = library.readSet()
        // By path alone: no stat per chapter on the main thread.
        val readChapters = if (read.isEmpty()) emptySet() else chapters.filter { f -> BookIds.last(f.absolutePath)?.let { it in read } == true }.mapTo(HashSet()) { it.absolutePath }
        val rows = ChapterDrawer.rows(bookChapters, currentIndex, chapters, file?.absolutePath, readChapters)
        if (rows.isEmpty()) return
        val view = layoutInflater.inflate(R.layout.sheet_chapters, null)
        val dialog = SideSheetDialog(this).holdingAutoScroll()
        val width = minOf(
            resources.getDimensionPixelSize(R.dimen.chapter_drawer_width),
            (resources.displayMetrics.widthPixels * 0.85f).toInt()
        )
        dialog.setContentView(view, ViewGroup.LayoutParams(width, ViewGroup.LayoutParams.MATCH_PARENT))
        dialog.setSheetEdge(Gravity.START)
        view.findViewById<TextView>(R.id.chapters_title).text = file?.let { chapterLabel(it) }
        val current = ChapterDrawer.currentRow(rows)
        val rv = view.findViewById<RecyclerView>(R.id.chapters_list)
        val lm = LinearLayoutManager(this)
        rv.layoutManager = lm
        rv.adapter = ChapterAdapter(
            rows,
            onChapter = { chapter ->
                dialog.dismiss()
                takeOver()
                goTo(chapter.first)
            },
            onFile = { f ->
                dialog.dismiss()
                if (f.absolutePath != file?.absolutePath) {
                    takeOver()
                    openChapter(f)
                }
            }
        )
        // Two rows of context above the current chapter.
        if (current > 2) lm.scrollToPositionWithOffset(current - 2, 0)
        Immersive.follow(dialog).show()
        pageDialog = dialog
    }

    // ------------------------------------------------------------------ book info

    /** What Book info reads of the book: its [kind], [info] and [size], and the direction its contents tell where a setting decides. */
    private data class BookLook(val kind: ArchiveKind?, val info: ComicInfo?, val size: Long, val told: DirectionDetection.Detected?)

    /**
     * Book info: the file, its format (from its leading bytes), size and pages, the
     * direction on screen with where it comes from and what it overrides, and every ComicInfo field.
     */
    private fun showBookInfo() {
        if (bookInfoJob?.isActive == true) return
        val f = file ?: return
        val src = source ?: return
        // Until its dialog does.
        val gathering = Any().also(::holdAutoScroll)
        val pages = src.pageCount
        val hidden = hiddenCount()
        val siblings = chapters
        // Detection looked at nothing where a setting decides.
        val set = folderLayout?.dirSettled == true && prefs.detectDirection
        // A frozen layout keeps slices from being looked for, whatever its direction.
        val sizes = if (folderScope()) null else pageSizes.copyOf()
        val known = bookComicInfo?.takeIf { it.first === src }
        holdProgress()
        bookInfoJob = lifecycleScope.launch {
            val facts = try {
                withContext(AppDispatchers.io) {
                    val kind = runCatching { ArchiveKind.detect(f) }.getOrNull()
                    // Through the open book: no second handle, and a solid archive's ComicInfo is read once.
                    val info = if (known != null) known.second else runCatching { src.comicInfo() }.getOrNull()
                    BookLook(kind, info, f.length(), if (set) runCatching { contentsTell(f, src, info, siblings, sizes) }.getOrNull() else null)
                }
            } finally {
                releaseProgress()
                letAutoScroll(gathering)
            }
            val (kind, info, size, told) = facts
            if (isFinishing || source !== src) return@launch
            bookComicInfo = src to info
            if (bookMarked?.takeIf { it.first === src }?.second == null && info != null) {
                bookMarked = src to info.manga
                syncAiShape()
            }
            val text = SpannableStringBuilder()
            fun row(label: Int, value: String) {
                if (text.isNotEmpty()) text.append("\n\n")
                val start = text.length
                text.append(getString(label))
                text.setSpan(StyleSpan(Typeface.BOLD), start, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                text.append('\n').append(value)
            }
            row(R.string.info_file, f.name)
            f.parent?.let { row(R.string.info_folder, it) }
            row(R.string.info_format, BookInfo.format(f.name, kind, getString(R.string.info_format_mismatch)))
            row(R.string.info_size, FileUtils.formatSize(this@ViewerActivity, size))
            val count = if (hidden > 0) resources.getQuantityString(R.plurals.info_pages_hidden, hidden, pages, hidden) else pages.toString()
            row(R.string.info_pages, if (src.incomplete) count + "\n" + getString(R.string.book_incomplete) else count)
            row(R.string.menu_reading_dir, directionInfo(told))
            val read = src.nameCharset
            val book = favoriteFile()?.absolutePath
            if (read != null && book != null) row(R.string.info_name_charset, NameCharsetDialog.describe(this@ViewerActivity, library, bookId, prefs.charset, read))
            val fields = info?.fields.orEmpty()
            if (fields.isNotEmpty()) row(R.string.info_comic_info, fields.joinToString("\n") { (k, v) -> getString(R.string.embed_field, k, v) })
            val dialog = AlertDialog.Builder(this@ViewerActivity)
                .setTitle(chapterLabel(f))
                .setMessage(text)
                .setPositiveButton(R.string.close, null)
            // An advanced setting: offered once Keep it simple is off.
            if (read != null && book != null && !prefs.keepSimple) {
                dialog.setNeutralButton(R.string.menu_name_charset) { _, _ ->
                    NameCharsetDialog.builder(this@ViewerActivity, library, bookId, prefs.charset) { switchCharset(it) }.showKeepingFullscreen().holdingAutoScroll()
                }
            }
            dialog.showKeepingFullscreen().holdingAutoScroll()
        }
    }

    // ------------------------------------------------------------------ share / save page

    private fun fileSafeName(page: Int): String {
        val base = file?.let { chapterLabel(it) } ?: "page"
        return base.replace(Regex("[^A-Za-z0-9._-]"), "_").take(60) + "_p" + (page + 1)
    }

    /**
     * The menu of [page], from a long-press on it (in two-page reading, the page pressed): a
     * fixed row of Share, Save, Crop and Bookmark, then the rows Settings orders
     * ([Prefs.pageActions]).
     */
    internal fun showPageActions(page: Int) {
        val src = source ?: return
        if (page !in 0 until src.pageCount) return
        val view = layoutInflater.inflate(R.layout.dialog_page_actions, null)
        val top = view.findViewById<LinearLayout>(R.id.page_actions_top)
        val rows = view.findViewById<LinearLayout>(R.id.page_actions_rows)
        val primary = ColorStateList.valueOf(MaterialColors.getColor(view, androidx.appcompat.R.attr.colorPrimary))
        lateinit var dialog: AlertDialog
        fun button(id: Int, icon: Int, label: Int, onTap: () -> Unit) {
            val item = layoutInflater.inflate(R.layout.item_bar_action, top, false)
            item.id = id
            item.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            item.findViewById<ImageView>(R.id.bar_action_icon).apply {
                setImageResource(icon)
                imageTintList = primary
            }
            item.findViewById<TextView>(R.id.bar_action_label).apply {
                setText(label)
                maxLines = 2
                gravity = Gravity.CENTER_HORIZONTAL
            }
            item.contentDescription = getString(label)
            item.setOnClickListener {
                dialog.dismiss()
                onTap()
            }
            top.addView(item)
        }
        val marked = bookId?.let { library.isBookmarked(it, page) } == true
        button(R.id.page_action_share, R.drawable.ic_share, R.string.page_share) { exportPage(share = true, page = page) }
        button(R.id.page_action_save, R.drawable.ic_save_alt, R.string.page_save) { savePage(page) }
        button(R.id.page_action_crop, R.drawable.ic_crop, R.string.page_crop) { startCrop(page) }
        if (marked) button(R.id.page_action_bookmark, R.drawable.ic_bookmark_remove, R.string.page_unbookmark) { toggleBookmark(page) }
        else button(R.id.page_action_bookmark, R.drawable.ic_bookmark_border, R.string.page_bookmark) { toggleBookmark(page) }
        val bookPage = HiddenPages.bookIndex(src, page)
        val given = library.coverPage(bookId)
        for (action in prefs.pageActions.visible) {
            val (icon, label) = when (action) {
                PageAction.HIDE, PageAction.PAGE_INFO -> PageActionsDialog.iconOf(action) to PageActionsDialog.labelOf(action)
                PageAction.SET_THUMBNAIL -> PageActionsDialog.iconOf(action) to if (given == bookPage) R.string.page_reset_thumbnail else R.string.page_set_thumbnail
                PageAction.SPREAD -> {
                    if (!spreadChoosable()) continue
                    val alone = layout.shownAlone(page, src.pageCount)
                    // The last page shown pairs with none.
                    if (alone && layout.isLastItem(layout.itemOf(page), src.pageCount)) continue
                    if (alone) PageActionsDialog.iconOf(action) to R.string.page_pair_next else R.drawable.ic_crop_portrait to R.string.page_show_alone
                }
            }
            val item = layoutInflater.inflate(R.layout.item_more_action, rows, false)
            item.tag = action
            item.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            item.findViewById<ImageView>(R.id.more_action_icon).apply {
                setImageResource(icon)
                imageTintList = primary
            }
            item.findViewById<TextView>(R.id.more_action_label).setText(label)
            item.setOnClickListener {
                dialog.dismiss()
                when (action) {
                    PageAction.HIDE -> hidePage(page)
                    PageAction.SET_THUMBNAIL -> setThumbnail(page)
                    PageAction.PAGE_INFO -> showPageInfo(page)
                    PageAction.SPREAD -> toggleSpread(page)
                }
            }
            rows.addView(item)
        }
        if (rows.childCount == 0) view.findViewById<View>(R.id.page_actions_divider).visibility = View.GONE
        dialog = AlertDialog.Builder(this)
            .setTitle(getString(R.string.page_actions_title, page + 1))
            .setView(view)
            .showKeepingFullscreen()
            .holdingAutoScroll()
        pageDialog = dialog
    }

    /** Makes [page] the open book's thumbnail in the library, or gives it back its first page when [page] is already its thumbnail. Never writes to the book. */
    private fun setThumbnail(page: Int) {
        val src = source ?: return
        val ref = keptBook() ?: return
        val bookPage = HiddenPages.bookIndex(src, page)
        if (library.coverPage(ref.id) == bookPage) {
            library.setCoverPage(ref, null)
            toast(R.string.page_thumbnail_reset)
        } else {
            library.setCoverPage(ref, bookPage)
            toast(R.string.page_thumbnail_set)
        }
    }

    /** The book's spread choices [stored] by book index, as the open book's pages shown count them. */
    private fun shownChoices(stored: SpreadOverrides): SpreadOverrides {
        val src = source as? HidingSource ?: return stored
        return stored.shown(library.hiddenPages(bookId))
            .let { o -> SpreadOverrides(o.alone.filterTo(HashSet()) { it < src.pageCount }, o.paired.filterTo(HashSet()) { it < src.pageCount }) }
    }

    /** True when the layout pairs pages, so a page can be shown alone or paired: two pages a screen, or spreads merged. */
    private fun spreadChoosable(): Boolean =
        mode == MODE_PAGED && analysis != null && !topToBottom() && (spread || spreadDisplay == SpreadDisplay.MERGE)

    /**
     * Shows [page] alone when it shares a screen, else pairs it with the next page, and keeps the
     * choice for the book. Undoing the choices that touch it comes first, when that is enough.
     */
    private fun toggleSpread(page: Int) {
        val src = source ?: return
        val ref = keptBook() ?: return
        val count = src.pageCount
        if (page !in 0 until count) return
        fun book(p: Int) = HiddenPages.bookIndex(src, p)
        // The pages beside it on the screens: those the layout leaves out pair with none.
        fun shows(p: Int) = layout.shownPage(p) == p
        val at = book(page)
        val previous = (page - 1 downTo 0).firstOrNull(::shows)?.let(::book) ?: -1
        val stored = library.spreadOverrides(ref.id)
        val alone = layout.shownAlone(page, count)
        val candidates = if (alone) {
            val next = (page + 1 until count).firstOrNull(::shows)?.let(::book) ?: return
            listOf(stored.cleared(at, previous).let { it.copy(alone = it.alone - next) }, stored.pairing(at, next, previous))
        } else {
            listOf(stored.cleared(at, previous), stored.showingAlone(at, previous))
        }
        val wanted = { o: SpreadOverrides ->
            val laid = buildLayout(shownChoices(o))
            if (alone) laid.itemOf(page) == laid.itemOf(page + 1) else laid.shownAlone(page, count)
        }
        val chosen = candidates.firstOrNull { it != stored && wanted(it) } ?: candidates.last()
        library.setSpreadOverrides(ref, chosen)
        spreadChoices = shownChoices(chosen)
        attach()
    }

    /** Shows [progress] until a matching [releaseProgress]. */
    internal fun holdProgress() {
        progressHolds++
        progress.visibility = View.VISIBLE
    }

    /** Hides [progress] once no job holds it and no book is opening. */
    internal fun releaseProgress() {
        if (progressHolds > 0) progressHolds--
        if (progressHolds == 0 && !opening) progress.visibility = View.GONE
    }

    /** Page info: [page]'s name in the book, pixel size, format and size in bytes, read in the background, and what AI last did with it. */
    private fun showPageInfo(page: Int) {
        val src = source ?: return
        val gathering = Any().also(::holdAutoScroll)
        holdProgress()
        lifecycleScope.launch {
            val facts = try {
                withContext(AppDispatchers.io) {
                    val bytes = runCatching { src.pageBytes(page) }.getOrNull()
                    // Sized from the bytes read, not read again through pageSize.
                    val size = if (bytes != null) runCatching { Decoders.headerSize(bytes.inputStream()) ?: Decoders.size(bytes) }.getOrNull()
                    else runCatching { src.pageSize(page) }.getOrNull()
                    Triple(bytes?.let { runCatching { PageFormat.of(it) }.getOrNull() }, size, bytes?.size?.toLong())
                }
            } finally {
                releaseProgress()
                letAutoScroll(gathering)
            }
            if (isFinishing || source !== src) return@launch
            val (format, size, bytes) = facts
            val text = SpannableStringBuilder()
            fun row(label: Int, value: String) {
                if (text.isNotEmpty()) text.append("\n\n")
                val start = text.length
                text.append(getString(label))
                text.setSpan(StyleSpan(Typeface.BOLD), start, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                text.append('\n').append(value)
            }
            src.pageName(page)?.let { row(R.string.page_info_name, it) }
            if (!src.isVector) size?.let { row(R.string.page_info_pixels, getString(R.string.page_info_pixels_value, it[0], it[1])) }
            row(R.string.page_info_format, if (src.isVector) getString(R.string.page_format_pdf) else PageInfoText.format(this@ViewerActivity, format))
            bytes?.let { row(R.string.page_info_bytes, FileUtils.formatSize(this@ViewerActivity, it)) }
            val enhances = readerAi.enhances(src)
            val held = if (enhances) heldFor(src) else emptyList()
            val ai = listOfNotNull(
                (if (enhances) readerAi.note(src, page) else null)?.let { PageInfoText.ai(this@ViewerActivity, it) },
                held.takeIf { it.isNotEmpty() }?.let { h -> getString(R.string.page_info_ai_held, h.listed(this@ViewerActivity) { (it as? AiModel)?.let { m -> ModelNames.short(this@ViewerActivity, m) } ?: it.id }) }
            )
            if (ai.isNotEmpty()) row(R.string.page_info_ai, ai.joinToString("\n"))
            AlertDialog.Builder(this@ViewerActivity)
                .setTitle(getString(R.string.page_actions_title, page + 1))
                .setMessage(text)
                .setPositiveButton(R.string.close, null)
                .apply {
                    // One tap gives the OK a download dialog would: the download starts, metered rules applying.
                    if (held.isNotEmpty()) setNeutralButton(R.string.page_info_ai_allow) { _, _ ->
                        for (m in held) ModelDownloads.start(aiModels, m, confirmed = true)
                        askedModels += held.map { it.id }
                        followDownloads.run()
                    }
                }
                .showKeepingFullscreen()
                .holdingAutoScroll()
        }
    }

    /** Hides the page on screen, or the one picked when two pages share it. */
    private fun hidePageOnScreen() {
        val src = source ?: return
        val pages = layout.slots(layout.itemOf(currentIndex), src.pageCount).filter { it != PageLayout.NONE }.distinct()
        if (pages.size < 2) return hidePage(currentIndex)
        pageDialog = AlertDialog.Builder(this)
            .setTitle(R.string.hide_which_page)
            .setItems(pages.map { getString(R.string.page_number, it + 1) }.toTypedArray()) { _, which -> hidePage(pages[which]) }
            .showKeepingFullscreen()
            .holdingAutoScroll()
    }

    /** Pages hidden in the open book. */
    private fun hiddenCount(): Int = source?.let { HiddenPages.bookCount(it) - it.pageCount } ?: 0

    /** Pages hidden by hand in the open book ("Hide this page"), scanner tag pages not counted. */
    private fun handHidden(): Int = source?.let { src -> library.hiddenPages(bookId).count { it < HiddenPages.bookCount(src) } } ?: 0

    /** Leaves [page] out of the open book; the last page shown stays. */
    private fun hidePage(page: Int) {
        if (file == null) return
        val src = source ?: return
        if (page !in 0 until src.pageCount) return
        if (src.pageCount <= 1) {
            toast(R.string.hide_last_page)
            return
        }
        keptBook() ?: return
        applyHidden(library.hiddenPages(bookId) + HiddenPages.bookIndex(src, page))
        toast(getString(R.string.page_hidden, getString(R.string.menu_unhide_pages)))
    }

    /**
     * The pages hidden in the open book as a grid, numbered as in the book: tapping
     * marks pages to show again.
     */
    private fun showHiddenPages() {
        if (file == null) return
        val src = source as? HidingSource ?: return
        val hidden = library.hiddenPages(bookId).filter { it < src.inner.pageCount }.sorted()
        if (hidden.isEmpty()) return
        val picked = HashSet<Int>()
        val grid = RecyclerView(this)
        grid.id = R.id.hidden_pages_grid
        val pad = (12 * resources.displayMetrics.density).toInt()
        grid.setPadding(pad, pad, pad, 0)
        grid.layoutManager = SteadyGridLayoutManager(this, HIDDEN_COLUMNS)
        lateinit var dialog: AlertDialog
        // Never closed here: it reads through the open book, which the reader closes.
        val pages = HidingSource(src.inner, hidden.toIntArray())
        val thumbs = ThumbAdapter(
            pages, -1, prefs.linearLight, prefs.thumbScaling,
            marked = { it in picked },
            labelOf = { (hidden[it] + 1).toString() }
        ) { position ->
            if (position < 0) return@ThumbAdapter
            if (!picked.add(position)) picked.remove(position)
            grid.adapter?.notifyItemChanged(position)
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = picked.isNotEmpty()
        }
        grid.adapter = thumbs
        dialog = AlertDialog.Builder(this)
            .setTitle(R.string.unhide_pages_title)
            .setView(grid)
            .setPositiveButton(R.string.unhide) { _, _ ->
                // Of those hidden now: another window may have hidden more.
                applyHidden(library.hiddenPages(bookId) - picked.mapTo(HashSet()) { hidden[it] })
            }
            .setNeutralButton(R.string.unhide_all) { _, _ -> applyHidden(emptySet()) }
            .setNegativeButton(R.string.cancel, null)
            .setOnDismissListener {
                thumbs.release()
                letAutoScroll(thumbs)
            }
            .showKeepingFullscreen()
        holdAutoScroll(thumbs)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = false
        pageDialog = dialog
    }

    private fun savePage(page: Int = currentIndex) = pictures.whenAllowed { exportPage(share = false, page) }

    /**
     * Renders [page] at full resolution and either shares or saves it, though the reader closes
     * meanwhile: the book stays open until then, and Share asks on the app's screen in front, if any.
     */
    private fun exportPage(share: Boolean, page: Int = currentIndex) {
        val src = source ?: return
        val name = fileSafeName(page)
        holdProgress()
        lifecycleScope.launch {
            withContext(NonCancellable) { src.hold().use { export(src, page, name, share) } }
        }
    }

    private suspend fun export(src: PageSource, page: Int, name: String, share: Boolean) {
        var step = R.string.error_load
        val outcome = withContext(AppDispatchers.io) {
            runCatching {
                val bitmap = src.loadPage(page, Target(EXPORT_W, EXPORT_H, Fit.SHRINK))
                step = if (share) R.string.page_share_failed else R.string.page_save_failed
                if (share) shareUri(bitmap, name) else {
                    pictures.save(bitmap, name)
                    null
                }
            }
        }
        releaseProgress()
        val uri = outcome.getOrNull()
        val failure = outcome.exceptionOrNull()
        when {
            failure != null -> toast(PictureSaver.failure(this, step, failure))
            share && uri != null -> FrontScreen.insteadOf(this)?.startActivity(
                Intent.createChooser(
                    Intent(Intent.ACTION_SEND)
                        .setType("image/png")
                        .putExtra(Intent.EXTRA_STREAM, uri)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
                    getString(R.string.menu_share_page)
                )
            )
            else -> toast(R.string.page_saved)
        }
    }

    /** Writes [bitmap] under cache/shared (exposed through the FileProvider) and returns its URI. */
    private fun shareUri(bitmap: Bitmap, name: String): android.net.Uri {
        val dir = File(cacheDir, SHARE_DIR)
        dir.mkdirs()
        dir.listFiles()?.forEach { runCatching { it.delete() } } // keep only the latest shared page
        val out = File(dir, "$name.png")
        out.outputStream().use { bitmap.writePng(it) }
        return FileProvider.getUriForFile(this, "$packageName.files", out)
    }

    // ------------------------------------------------------------------ bookmarks

    /** Bookmarks the page [shown], or removes its bookmark. */
    private fun toggleBookmark(shown: Int = currentIndex) {
        val ref = keptBook() ?: return
        val src = source ?: return
        // In another order now, the book opens again before a page of it is meant.
        val (page, _) = countedNow(src, ref.id, shown) ?: return followLibrary()
        if (library.isBookmarked(ref.id, page)) {
            library.removeBookmark(ref.id, page)
            toast(R.string.bookmark_removed)
        } else {
            library.addBookmark(Bookmark(ref.path, keptName(ref), page, "", System.currentTimeMillis(), ref.id))
            toast(R.string.bookmark_saved)
        }
        invalidateOptionsMenu()
    }

    private fun showBookmarks() {
        val f = file ?: return
        val marks = bookId?.let { library.bookmarksFor(it) }.orEmpty()
        if (marks.isEmpty()) {
            toast(R.string.no_bookmarks_in_book)
            return
        }
        val count = source?.pageCount ?: 0
        // One on a scanner tag page hidden now stands for the last page shown.
        val pages = marks.map { it.page.coerceIn(0, (count - 1).coerceAtLeast(0)) }
        val labels = pages.map { pageNumber(it, pageToItem(it)) }.toTypedArray()
        pageDialog = AlertDialog.Builder(this)
            .setTitle(R.string.menu_bookmark_list)
            .setItems(labels) { _, which ->
                takeOver()
                goTo(pages[which])
            }
            .setNeutralButton(R.string.clear) { _, _ ->
                val message = getString(R.string.confirm_clear_book_bookmarks_msg, f.name)
                confirm(this, R.string.confirm_clear_book_bookmarks_title, message, R.string.clear) {
                    library.removeBookmarks(library.bookmarksFor(marks.first().id).map { it.id to it.page })
                    invalidateOptionsMenu()
                }.holdingAutoScroll()
            }
            .showKeepingFullscreen()
            .holdingAutoScroll()
    }

    /** Asks for the page to go to; [typed] is what was in the field already. */
    private fun showJumpDialog(typed: String = "") {
        if (source == null) return
        jumpTyped = null
        val input = EditText(this)
        input.inputType = android.text.InputType.TYPE_CLASS_NUMBER
        input.hint = getString(R.string.jump_hint)
        input.append(typed)
        val container = LinearLayout(this).apply {
            setPadding(48, 24, 48, 0)
            addView(
                input,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            )
        }
        jump = AlertDialog.Builder(this)
            .setTitle(R.string.menu_jump)
            .setView(container)
            .setPositiveButton(R.string.ok) { _, _ ->
                val n = input.text.toString().toIntOrNull() ?: return@setPositiveButton
                val count = source?.pageCount ?: return@setPositiveButton
                takeOver()
                if (itemNumbers()) goToItem((n - 1).coerceIn(0, layout.itemCount(count) - 1))
                else goTo((n - 1).coerceIn(0, count - 1))
            }
            .setNegativeButton(R.string.cancel, null)
            .showTyping(input)
            .holdingAutoScroll() to input
    }

    // ------------------------------------------------------------------ crop / pages

    private fun openPages() {
        val f = file ?: return
        // A second tap before the grid shows would open another over it.
        if (pagesOpen) return
        holdAutoScroll(PAGES_HOLD)
        pagesOpen = true
        pagesLauncher.launch(
            Intent(this, PagesActivity::class.java)
                .putExtra(PagesActivity.EXTRA_PATH, f.absolutePath)
                .putExtra(PagesActivity.EXTRA_PAGE, currentIndex)
        )
    }

    private fun startCrop(page: Int = currentIndex) {
        val src = source ?: return
        holdProgress()
        lifecycleScope.launch {
            val outcome = withContext(AppDispatchers.io) {
                runCatching {
                    val bitmap = src.loadPage(page, Target(EXPORT_W, EXPORT_H, Fit.SHRINK))
                    cropFile().also { out -> out.outputStream().use { bitmap.writePng(it) } }
                }
            }
            releaseProgress()
            val outFile = outcome.getOrElse {
                toast(PictureSaver.failure(this@ViewerActivity, R.string.error_load, it))
                return@launch
            }
            cropSource = outFile
            cropLauncher.launch(
                Intent(this@ViewerActivity, CropActivity::class.java)
                    .putExtra(CropActivity.EXTRA_PATH, outFile.absolutePath)
            )
        }
    }

    private fun toast(res: Int) = Toast.makeText(this, res, Toast.LENGTH_SHORT).show()

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()

    companion object {
        const val EXTRA_PATH = "extra_path"
        const val EXTRA_PAGE = "extra_page"

        /** The path of the chapter the one to open is reached from ([insteadOf]). */
        private const val EXTRA_FROM = "extra_from"

        private const val STATE_PATH = "state_path"
        private const val STATE_BOOK_PAGE = "state_book_page"
        private const val STATE_CHARSET = "state_charset"
        private const val STATE_SECOND_HALF = "state_second_half"
        private const val STATE_BESIDE = "state_beside"
        private const val STATE_START = "state_start"
        private const val STATE_ROTATION = "state_rotation"
        private const val STATE_IMAGE_TURN = "state_image_turn"
        private const val STATE_CROP = "state_crop"
        private const val STATE_JUMP = "state_jump"

        /** What processes the reader's pages, given its AI: that AI; tests put work they control in its place. */
        @VisibleForTesting
        internal var enhancerOf: (ReaderAi) -> PageEnhancer = { it }

        /** Whether AI keeps up with the books read ([aiSampled]): one window for every reader of the application object; tests start a fresh one per case. */
        @Volatile
        private var keepUp: Pair<Context, AiKeepUp>? = null

        /** The wall clock the last alert's hour is judged on ([AiKeepUp]). */
        @VisibleForTesting
        internal var keepUpClock: () -> Long = System::currentTimeMillis

        /** The window of [keepUp] for [context]'s application, the last alert kept in [Prefs.aiPaceAlert] on [keepUpClock]. */
        internal fun keepUpOf(context: Context): AiKeepUp {
            val app = context.applicationContext
            keepUp?.takeIf { it.first === app }?.let { return it.second }
            val prefs = Prefs(app)
            return AiKeepUp(
                lastAlert = { prefs.aiPaceAlert?.let { (chain, at) -> AiAlert(chain, at) } },
                keep = { prefs.aiPaceAlert = it?.let { a -> a.chain to a.at } },
                clock = { keepUpClock() }
            ).also { keepUp = app to it }
        }

        /** Forgets the window of [keepUp], as an app restart does; the last alert stays in [Prefs]. */
        @VisibleForTesting
        internal fun forgetKeepUp() {
            keepUp = null
        }

        /** How long [learnSize] gathers sizes before laying the book out again. */
        private const val LEARN_DELAY_MS = 300L

        /** How long the screen may take to turn back once no longer held for a wide page ([awaitTurnBack]). */
        private const val TURN_BACK_MS = 1_000L

        /** How long the open book's scans wait at most for its first page to show ([startScans]). */
        private const val SCAN_HOLD_MS = 2_000L

        /** [timeShareWait]'s item while a book opens. */
        private const val OPENING = -2

        /** How long the reader waits on a share before saying so ([updateShareWait]). */
        private const val SHARE_WAIT_NOTE_MS = 2_000L

        /** How long a share keeps a request unanswered before the reader counts it as waiting on it ([updateShareWait]). */
        private const val SHARE_SILENT_MS = 1_000L

        /** How often a blank screen on a share checks whether the share stalled or answered. */
        private const val SHARE_WAIT_CHECK_MS = 500L

        /** How long after the last page newly on screen the pages seen are stored. */
        private const val VISITS_DELAY_MS = 5_000L

        /** Reads and writes pages seen one at a time, in order, so a book opened again reads what was just stored; tests drain it. */
        internal val seenIo =Executors.newSingleThreadExecutor { r -> Thread(r, "pages-seen").apply { isDaemon = true } }.asCoroutineDispatcher()

        /** Stores pages seen, outliving the reader that saw them. */
        private val visitWrites = CoroutineScope(SupervisorJob() + seenIo)

        /** Pages either way of the one on screen whose seams are checked where pages are costly to read. */
        private const val SEAM_WINDOW = 6

        /** Seams checked before the first layout with them, then between layouts. */
        private const val SEAM_FIRST = 4
        private const val SEAM_BATCH = 24

        /** As a start page: where the book was left, as "Resume where I left off" says, but without asking; the first page when that was its end. */
        internal const val KEPT_PAGE = -2

        /** As a start page: where the book was left, whatever "Resume where I left off" says, and without asking; the first page when that was its end. */
        internal const val LEFT_PAGE = -3

        /** A start page past any book's end: opens it at its last page. */
        private const val LAST_PAGE = Int.MAX_VALUE

        /** How long the detected-direction note shows on open. */
        private const val DETECTION_NOTE_MS = 3_000L

        /** The sheet's "Auto" direction: none of the folder's own. */
        private const val DIR_AUTO = "auto"

        private const val SHARE_DIR = "shared"

        /** How long a page to crop stays when its reader never came back to delete it. */
        private const val CROP_KEPT_MS = 24L * 3600 * 1000

        /** Columns of the hidden pages grid. */
        private const val HIDDEN_COLUMNS = 4
        private const val EXPORT_W = 2400
        private const val EXPORT_H = 3200
        private const val MAX_SESSION_SECONDS = 4L * 3600
        private const val FRAME_MS = 16L

        /** The keys that move among buttons, of a keyboard or a remote. */
        private val NAVIGATION_KEYS = setOf(
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_TAB
        )

        /** What the Pages grid holds auto-scroll by. */
        private const val PAGES_HOLD = "pages"

        /** How much later than posted an auto-scroll tick may count. */
        private const val MAX_LATE_MS = 100L

        /** How long the brightness pill stays after a drag ends, before it fades. */
        private const val BRIGHTNESS_LINGER_MS = 1000L

        private const val MODE_PAGED = ReaderLayout.MODE_PAGED
        private const val MODE_CONTINUOUS = ReaderLayout.MODE_CONTINUOUS
        private const val DIR_TTB = ReaderLayout.DIR_TTB

        /** How often the open sheet asks how a model download goes ([followDownloads]). */
        private const val DOWNLOAD_POLL_MS = 500L
    }
}
