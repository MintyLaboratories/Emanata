# Reader

Reading a book: layouts, spreads, zoom, tap zones, page tools and chapters.

- **Formats:** images (`jpg`, `jpeg`, `png`, `gif` (first frame), `bmp`, `webp`,
  `avif`, `heic`/`heif`, `jxl`, `tif`/`tiff` (first page)) and archives
  `zip`/`cbz`, `rar`/`cbr`, `7z`/`cb7`, `tar`/`cbt`, plus `pdf`. The extension
  decides which images are listed; their content decides how they are decoded.
- **Broken pages** show a placeholder naming the page and the reason.
- **Archives:** recognized by content, so a `.cbr` that is really a zip opens.
  Pages in subfolders keep folder order. Archives inside an archive (one per
  issue) show their pages in place. macOS, hidden and empty entries are skipped.
- **Layout × direction:** *Paged* or *Continuous*, read *Left to right*,
  *Right to left* or *Top to bottom*. Paged top to bottom swipes up, one page a
  screen, snapping. Continuous reads top to bottom only: one scrolling column
  with a **page gap** (0 for webtoons) and optional auto-crop (never for
  detected slices, whose blank bands and widths belong to the strip). Two-page and
  split spreads are for paging left or right. The older Vertical mode reads as
  Paged top to bottom, Long strip as Continuous top to bottom, per folder too.
- **Two-page spread:** Off, On or Landscape only; facing pages side by side
  (respects RTL ordering), paired by their page numbers rather than position.
  The first page (setting), covers and variant covers, inserted pages (`156b`),
  wide pages and filename spreads (`-023-024`, `p190-p191`, `22+23`) show alone,
  and pairing starts over after each; issue-page names (`Title 001-002`) are not
  spreads. A spread's numbers tell which pages face each other. **Shift pairs by
  one page** fixes a book that still pairs wrong, and is kept for that book.
  Page sizes come from image headers, read once per book in the background.
- **Spreads in two files** are told by their seams: the facing edges of two
  pages, decoded as thin strips, must agree in color and shape within a fixed
  limit, or about as well as each edge agrees with columns inside it (a few
  columns trimmed at the cut are allowed for); blank, flat or nearly empty edges
  say nothing. In two-page mode such a pair shares a screen even when page
  numbers would pair it otherwise (the seams of that run decide; **Shift pairs
  by one page** still flips the result), and its gutter is never cropped. Seams
  are checked in the background at low priority, nearest the page on screen
  first, from the reader's own decodes; beyond them only baseline JPEG pages,
  whose strips decode alone (a progressive JPEG decodes every scan for any
  strip, so such a book waits for the reader's decodes too). They are kept per
  book. Once you turn a page, a seam found later never
  re-pairs the pages you are on. A single strong match re-pairs its run only
  within a few pages of one you have had on screen, in this or an earlier
  session (pages seen are kept beside the seams). **Join spreads by their
  edges** (on by default, also in the reader sheet) turns this off; **Ignore
  seams in this book** (reader sheet, two-page or Merge) does so for one book:
  no seam checks, pairing or joining.
- **Spreads:** *Merge* (default) shows a wide page whole, and a spread in two
  files as one; *Split* shows a wide page as two pages, each numbered and fitted
  on its own (one page at a time only).
- **Wide pages in portrait:** what a wide page or a merged spread shown whole
  does in portrait. *Rotate image* (default) draws it turned a quarter to fill
  the screen, its top to the right (to the left when left-handed), and locks
  the screen while it shows, so you turn the device to read it; swipes and tap
  zones stay with the device, pinch and pan follow the picture. *Change
  orientation* turns the screen to landscape, either way up, until a page that
  is not wide shows; then the reader's own orientation is back. Lying flat,
  where the sensor cannot tell which way is up, the screen turns back to the
  way it was and stays so until the device is picked up. *Do nothing* shows it
  as it is. In continuous reading, in landscape and in split screen nothing
  turns.
- **Page thumbnails:** grid picker to jump straight to any page.
- **Crop:** crop the current page to a PNG.
- **Reading direction:** left-to-right, right-to-left (left/right tap zones
  follow unless mirroring is turned off) or top-to-bottom. **Detect reading
  direction** (on by default) first reads slices of one tall strip (webtoons,
  manhua) top to bottom in one column: pages two to ten times as tall as wide,
  of one width, from their headers; varying heights settle it alone, otherwise
  the seams must run on (the bottom rows of one slice against the top rows of
  the next, decoded as thin strips; blank seams are skipped). The finding is
  kept per book. Seams are read in archives and single images; PDFs tell by
  shape only, and loose images in a folder (one chapter each) are not checked.
  It then reads a
  book right to left from, in order: ComicInfo
  `Manga=YesAndRightToLeft`; a wraparound cover's front half, only when its
  barcode and its tallest title agree on it (kept per book); a manga publisher in ComicInfo `Publisher` or a bracketed tag in the
  file or page names (`[Kodansha Comics]`). Manga-style page names
  (`c001 (v01) - p000`) do not decide on their own, as western scans use them
  too. A short note on open says why ("Right-to-left (from ComicInfo)").
  Choosing a direction keeps it for the book's folder, and only the direction;
  a folder's direction always wins over detection (a folder read top to bottom
  still shows slices in one column). **Auto** hands it back to detection and the
  default. "Apply to: This folder" keeps its layout as it is.
- **Tap zones:** left/right, right/left, top/bottom, bottom/top or off; the outer
  thirds turn the page (a whole spread in two-page mode) as the finger lifts,
  the middle third toggles the UI. Books read top to bottom take top/bottom in
  place of the default left/right.
- **Zoom / pan:** pinch-to-zoom, drag to pan, double-tap to zoom or reset (in
  the middle third where tap zones turn pages, so turning never waits for a
  second tap).
  While moving, the page is drawn through a Lanczos3 GPU shader with an
  anti-ringing clamp (Android 13+; bilinear before). 150 ms after it stops,
  the visible part is re-rendered with Lanczos3 from the full-resolution page
  (vector for PDF) at exact screen resolution and swapped in pixel for pixel.
  Plain pages are kept at full resolution only for the zoomed page or spread.
  A page processed by AI zooms from the models' own output at full
  size, not the plain page; that output is kept for the item read, the one
  before it and up to five after it. All of it shares one memory budget and
  is freed when the reader is hidden. The output is also kept on disk with
  the processed page, so a page read back from disk (a book opened again)
  zooms from it with no model run.
- **Fit modes:** fit screen, fit width, fit height, stretch. Each page is
  scaled with Lanczos3 to the exact size it fills on screen (a spread half, or
  the whole row for a lone page) and drawn pixel for pixel, unfiltered. A new
  fit shows at once, the page rescaled on the GPU, and its exact bitmap takes
  over in place when ready; recent fits of the pages on screen stay cached.
- **Page filter:** none, invert, grayscale, high contrast, sepia. Invert flips
  lightness only, in OKLab, so colors keep their hue (Android 13+; an RGB
  invert before).
- **Auto-scroll** at one speed for every mode, in screen heights per minute
  (0.25 to 45): strips scroll that far each minute; paged mode turns the page
  when one screen height would have scrolled past, a thin bar along the bottom
  edge filling meanwhile. Touching the screen takes over.
- **Auto-crop** trims blank page borders; pages ahead are **preloaded**, and the
  screen before the one shown, so a turn back is ready too; a page not ready
  yet shows its small preview until it is. Two
  pages side by side share one top and bottom crop and show at one height,
  meeting at the gutter; a spread in one file is cropped whole before it is split.
- **Chapter drawer** (toolbar button, or Chapters in the menu): *Chapters in
  this book* (its folders, or the inner archives of a nested book) and *In this
  folder* (the files beside it), the current ones highlighted; tap one to go there.
- **Page actions** (Page ▸ in the menu): share or save the page as an image,
  crop it, hide it, or rotate the screen. With two pages on screen, the menu's
  **Hide this page** asks which one.
- **Page menu** (long-press a page; with two pages on screen, the one pressed):
  a row of **Share**, **Save**, **Crop** and **Bookmark** (**Remove bookmark**
  on a bookmarked page), then rows Settings → **Page menu (long-press)** shows,
  hides and orders:
  - **Hide this page**
  - **Set as cover:** the page becomes the book's cover in the library (and its
    folder's, where it is one); on that page, **Use the first page as cover**
    undoes it. A hidden cover page gives way to the first page shown. Kept per
    book, backed up, cleared by Clear library data.
  - **Page info:** its name in the book, pixel size, format (lossless or lossy,
    progressive JPEG, animated, layered AVIF with its layer count) and file size;
    for a book AI processes, what AI last did with the page: its reading size
    (see *Models by reading size*) and whether as it fits or at print size, the
    models not needed at that size, and why it shows without AI (too slow,
    results over 32 MP, a model that would not open, and so on).
  - **Show alone / Pair with next** (two pages a screen, or spreads merged): for
    when seams or Shift pair pages wrongly. A page shown alone breaks its run; a
    page paired with the next shares its screen whatever it is, and the pages
    after it pair on from there. Undoing a choice comes first when that is
    enough. Kept per book, backed up, cleared by Clear library data.
- **Hide this page:** a hidden page is left out of reading, page counts, the
  seek strip, page grids and peeks for that book; history and bookmarks keep
  their pages, except a bookmark on the hidden page, which moves to the next
  shown page for good (joining its note to a bookmark already there).
  **Unhide pages…** in the ⋮ menu (disabled while none is hidden) shows them
  again. Kept per book, moved with it, and backed up; restoring a backup made
  without them shows every page again.
- **Apply to: This folder / All books** at the top of the reader settings:
  *This folder* keeps the whole layout (paged or continuous, direction, fit,
  two-page, spreads, auto-crop, page gap) for the book's folder; *All books* changes the defaults and
  keeps only a direction chosen for the folder.
- **Book info:** file, folder, format (from the file's leading bytes, e.g.
  "CBZ (ZIP)", or "CBR (actually ZIP)" for a misnamed one), size, pages (and how
  many are hidden), the
  reading direction with where it comes from, and every ComicInfo field.
- **Adjustments:** brightness, contrast and saturation, each -100..+100, computed
  in OKLab on the GPU in the same pass as the page's scaling (Android 13+), live
  while dragging. Brightness blends toward black or white, contrast scales
  lightness about mid-gray, saturation scales chroma within the sRGB gamut.
  Changes are per book with a reset to the defaults set in Settings. A **night**
  filter sits on top.
- **Brightness drag:** paging left or right, drag up for brighter, down for darker.
  Crossing 0 holds there for 15% of the screen height. A drag locks to its first
  direction: vertical never turns the page, horizontal never changes brightness.
  It starts only with the finger down on the page image itself (not its margins
  or letterbox) and outside the system's gesture areas (the home strip at the
  bottom, the back edges at the sides), so system swipes never change it.
  A pill near the top shows the value (`Brightness +12`) over a -100..+100 bar,
  ticks and highlights 0 on snapping there, and fades a second after release.
- **Seek bar previews:** hold the seek bar still for 0.4 s and a strip of
  numbered page previews opens above it, the current page centered and
  outlined, in reading order, the page behind dimmed. Pairs show both pages
  and split spreads their halves, numbered as the reader numbers them. Scroll
  it sideways, tap a page to jump there; a tap outside, Back or hiding the UI
  closes it. Dragging the seek bar right away seeks as usual.
- **Page gap** slider: a margin around each paged page, or the gap between the
  pages of a column.
- **Next / previous chapter** buttons, plus an **end-of-chapter card** with a
  direct link to the next chapter, centered at 75% of the screen height.
- **Auto next chapter** (on by default): reaching the last page rolls straight
  into the next chapter and the end-of-chapter card is skipped entirely (it still appears
  when the setting is off, or on the last chapter of a folder). In a
  **continuous** column the next chapter's pages are already laid into the strip,
  so scrolling (or an upward flick) simply continues into them the way page-to-page
  scrolling does inside a single archive - no stop, no reload, no end card.
- **Previous chapter on repeated back** (Disabled, 2 or 3 swipes; default 2):
  going back on a chapter's first page (swipe, tap zone, volume key) shows
  *Swipe back again for the previous chapter*; the last one within 1.5 s of
  the one before opens the previous chapter at its last page or spread; a tall
  last page shows from its bottom, as any tall page turned back to.
- **One-page files** (a loose image, or a one-page archive) read as pictures of their folder, whatever the two settings above: no end-of-chapter card, one turn forward opens the next file, one back opens the previous file. A tall image scrolls first: reached by going back, it shows from its bottom, and the file before it opens only from its top.
- Bookmarks per page (toolbar ribbon button, filled on a bookmarked page), plus a
  bookmark list to jump between them.
- **Favorites ▸** adds the open comic, or the folder it is in, to the favorites,
  or removes it.
- Go-to-page, orientation lock, rotate, keep-screen-on, immersive fullscreen,
  and tap-to-toggle the UI bars. Volume keys turn pages.
- The **reader settings** sheet holds every reading option in three groups:
  Layout (paged or continuous, direction, fit, two-page, shift pairs, spreads,
  auto-crop, page gap), Color (filter, brightness, contrast, saturation, night filter)
  and Behavior (auto next chapter, auto-scroll speed, keep screen on, fullscreen,
  orientation, wide pages in portrait).
  Each single choice is a row of segmented buttons with one always selected. It
  opens over half the screen, so changes show behind it.
- The overflow menu stays short: Go to page…, Chapters, Bookmarks, Favorites ▸,
  Auto-scroll, Page ▸, Unhide pages…, Book info, Settings.
- **Resume where I left off:** Ask (default), Yes or No. Ask offers *Resume
  page* or *First page*, with the page number and percentage; ticking
  *Don't ask again* turns the answer into Yes or No. Only a book with a saved
  position asks; a finished book opens at the first page. Chapters opened
  explicitly (history's Continue reading, bookmark, chapter drawer, next-chapter)
  never ask.
- Per-book reading position is stored in history.
- Every reader option is written back to preferences, so the layout, fit, filter,
  spacing, direction and toggles **persist across chapters and app restarts**.
