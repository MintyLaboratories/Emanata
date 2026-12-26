# Reader

Reading a book: layouts, spreads, zoom, tap zones, page tools and chapters.

## Formats

The extension decides which [files](formats.md#supported-formats) are listed; their content decides how they are decoded.

**Broken pages** show a placeholder naming the page and the reason. Screen readers read the reason too.

### Archives

- Archives are recognized by content, so a `.cbr` that is really a zip opens.
- Pages in subfolders keep folder order.
- Archives inside an archive (one per issue) show their pages in place.
- macOS, hidden and empty entries are skipped.
- Where part of a book can't be read, a note says that [pages may be missing](formats.md#nested-archives).
- A book's ComicInfo.xml (the one nearest the top) gives its series, number, year, publisher, `Manga` and the other fields Book info lists. ComicRack CE's `ComicBook.xml` fills the fields the ComicInfo.xml has no value for, and stands in for a missing one; only ComicInfo's own fields are read from it, never ComicRack's library data (read progress, rating, notes, color adjustment). Its page count and `<Pages>` are left out where they don't match the book's images, as after pages were left out. A file with a document type (`<!DOCTYPE`) counts as unreadable; the book opens without it.

## Layout and direction

A book is read *Paged* or *Continuous*, in the direction *Left to right*, *Right to left* or *Top to bottom*.

| Layout | Direction | Behavior |
| --- | --- | --- |
| Paged | Left to right, Right to left | Two-page and split spreads are for paging left or right. |
| Paged | Top to bottom | Swipes up, one page a screen, snapping. |
| Continuous | Top to bottom only | One scrolling column with a **page gap** (0 for webtoons) and optional auto-crop. |

- Picking Continuous turns a chosen left or right direction to Top to bottom. Paged brings the direction from before back, also in a later session.
- Picking Left to right or Right to left in Continuous goes to Paged.
- Auto-crop never applies to detected slices, whose blank bands and widths belong to the strip.
- From a ComicReader backup, Vertical becomes Paged top to bottom and Long strip Continuous, per folder too.

### Reading direction

- The choices are left-to-right, right-to-left and top-to-bottom.
- In right-to-left, the left/right tap zones follow unless mirroring is turned off.
- Choosing a direction keeps it for the book's folder, and only the direction. A book with a direction of its own (packed from a folder, or from Emanata data in it) keeps the choice for itself; back in the library, a note offers to [update its file](file-operations.md#embed-metadata-in-place) when that says another.
- A folder's direction always wins over detection. A folder read top to bottom still shows slices in one column.
- **Auto** hands the direction back to detection and the default. In Continuous the open book stays top to bottom, and Paged detects again:
  - Continuous kept for the folder reads its books top to bottom, whatever detection finds. Only a book with a direction or layout of its own opens in that.
  - Continuous picked for all books is the default page flow. The open book stays continuous too; any other opens paged when its own data or detection says left or right, else top to bottom.
- "Apply to: This folder" keeps its layout as it is.

### Emanata data in a book

A book's ComicInfo.xml may hold Emanata's own data (an `em:Emanata` element). It is read in the first time the book is opened:

- A direction you set or confirmed becomes the book's own, so it wins over the folder's.
- The thumbnail and the spread choices (Show alone, Pair with next) fill in only where the book has none.
- Page sizes and seams found before are kept, so they are not checked again.
- Only pages whose name and size still match keep their data, and pairs and seams only while their pages stay next to each other. When the pages are exactly those it was written for, all of it holds.
- Nothing is read in twice: a choice changed or cleared later stays as you left it. A backup keeps this, and a copy that takes the book's data over keeps it too. Forgetting the book or Clear library data reads it in again on the next open.
- A direction nobody confirmed (one that was detected) is not kept. Detection reads it from the book each time: below ComicInfo's `Manga`, above the cover and the publisher.

### Detect reading direction

**Detect reading direction** is on by default. It checks for a tall strip first, then for a book read right to left. A short note on open says why, for example "Right to left (from ComicInfo)".

**Tall strips.** Slices of one tall strip (webtoons, manhua) are read top to bottom in one column.

- Slices are pages two to ten times as tall as wide, of one width, judged from their headers.
- Varying heights settle it alone. Otherwise the seams must run on: the bottom rows of one slice are compared with the top rows of the next, decoded as thin strips. Blank seams are skipped.
- The finding is kept per book.
- Seams are read in archives and single images. PDFs tell by shape only. Loose images in a folder (one chapter each) are not checked.

**Right to left.** A book is read right to left from the first of these that applies, in order:

1. ComicInfo `Manga=YesAndRightToLeft`.
2. A wraparound cover's front half, only when its barcode and its tallest title agree on it (kept per book).
3. A manga publisher in ComicInfo `Publisher`, or a bracketed tag in the file or page names (`[Kodansha Comics]`).

Manga-style page names (`c001 (v01) - p000`) do not decide on their own, as western scans use them too.

### Tall pages

A page is tall when it is at least 1.2 times as tall for its width as the upright screen ([Tall page threshold](settings.md#tall-page-threshold)).

- Page by page, a tall page shows alone, at fit width, from its top.
- A book at least half tall asks once: "Tall pages: read as a continuous strip?" The answer is kept for the book, or for the folder of a loose image. Another layout or direction picked later takes a Yes back, and with it Top to bottom.
- It is not asked where the folder keeps a layout or direction.

### Apply to: This folder / All books

This switch sits at the top of the reader settings.

- *This folder* keeps the whole layout (paged or continuous, direction, fit, two-page, spreads, auto-crop, page gap) for the book's folder.
- *All books* changes the defaults and keeps only a direction chosen for the folder.

## Spreads

### Two-page spread

**Two-page spread** is Off, On or Landscape only. Facing pages show side by side, respecting RTL ordering. They are paired by their page numbers rather than their position.

These show alone, and pairing starts over after each:

- the first page, with **First page alone** on (see below)
- covers and variant covers
- inserted pages (`156b`)
- wide pages
- filename spreads (`-023-024`, `p190-p191`, `22+23`)
- foldouts: a wide image numbered as three or four pages (`-010-012`)
- pages the book's `ComicInfo.xml` calls a double page or a cover (see below)

Details:

- Issue-page names (`Title 001-002`) are not spreads.
- A book of mostly wide pages shows them one at a time.
- A spread's numbers tell which pages face each other. A wide page without them counts more when it is as large as two of the book's pages. After a foldout of three pages, only the spreads past it count.
- **First page alone (this book)** (reader sheet, two-page reading) fixes a book whose pairs start one page off. On gives `[1] [2 3] [4 5] …`, off gives `[1 2] [3 4] …`.
  - It alone decides the first screen. Off pairs the first two pages whatever their names, numbers or folders, unless one is a spread, wide or tall page, or shown alone by your choice.
  - A spread's numbers and seams decide the pages after the first screen, so one page there may show alone: `[1] [2] [3 4] …` or `[1 2] [3] [4 5] …`.
  - Later covers show alone, on or off, unless variant covers [pair](#covers-and-inserted-pages).
  - It starts at **First page alone** in Settings (on by default) and is kept for the book once changed, backed up and embedded with its spread choices.
  - Fix single pages with *Show alone* / *Pair with next*.
- Page sizes come from image headers, read once per book in the background.

#### Page data in ComicInfo.xml

`DoublePage` and the types `FrontCover`, `InnerCover` and `BackCover` count above page names and shapes, and below your own choices.

- They are used only when `<Pages>` lists exactly the book's pages: as many, each once, every `Key` the name of its page.
- A double page known to be no wider than tall is ignored. So is one of unknown size next to another: they may be the halves of one spread.
- A cover shows alone and says nothing of the pairs, even when it is wide or marked `DoublePage` too.
- An inner cover holds its place: the pages around it pair as if it did not show alone. After a wide one, pairing starts over.
- Cover types on more than half the pages are ignored.
- In a solid archive the file is read only when stored before the pages.

#### Covers and inserted pages

Three advanced settings (Settings → Reader → Page grouping), for paged reading:

| Setting | Default | What it does |
| --- | --- | --- |
| **Inserted pages (like 156b)** | Show alone | *Pair like other pages* counts them, so the pages after them move on by one. *Hide* leaves out those whose number has a page of its own (`156` beside `156b`), once their edges were compared with both neighbors and the picture runs on into neither. |
| **Pair variant covers** | Off | Two-page reading shows variant covers two at a time. The first cover stays alone. |
| **Wraparound covers: front only** | Off | A cover as large as two pages, front and back in one image, shows only its front: the right half, or the left one read right to left. Only pages numbered 0, named or marked as covers, or lettered like variants (`001a`). Paging left or right only. |

- *Hide* compares edges even with **Join spreads by their edges** off or a book's spreads not joined. Until that is done, and in a solid archive until the pages around it were read, the page shows. One on screen, or already passed, stays until the book is opened again.
- Hidden inserted pages still count in page numbers of two-page reading, and show in the page grid. Continuous reading shows them.

### Merge or Split

- *Merge* (default) shows a wide page whole, and a spread in two files as one.
- *Split* shows a wide page as two pages, each numbered and fitted on its own. Split is for one page at a time only.

### Spreads in two files

A spread stored as two files is told by its seam, the facing edges of the two pages.

- In two-page mode such a pair shares a screen even when page numbers would pair it otherwise. The seams of that run decide; your own choices come first (*Show alone*, *Pair with next*, and **First page alone (this book)** for the first page).
- Its gutter is never cropped.
- **Join spreads by their edges** (on by default, also in the reader sheet) turns this off.
- **Don't join spreads in this book** (reader sheet, two-page or Merge) turns it off for one book: no pairing or joining, and no seam checks but those hiding [inserted pages](#covers-and-inserted-pages) needs.

#### How seams are matched

- The facing edges of two pages are decoded as thin strips, less reduced for small pages so their detail still tells.
- They must agree in color and shape within a fixed limit, or about as well as each edge agrees with columns inside it. A few columns trimmed at the cut are allowed for.
- Blank, flat or nearly empty edges say nothing.

#### When seams are checked

- Seams are checked in the background at low priority, nearest the page on screen first, from the reader's own decodes.
- Beyond those, only baseline JPEG pages are checked, as their strips decode alone. A progressive JPEG decodes every scan for any strip, so such a book waits for the reader's decodes too.
- Seams are kept per book. Pages that can't be read, as when a share is gone, are tried again on the next open.
- Once you turn a page, a seam found later never re-pairs the pages you are on. Nothing changes while a page is zoomed in or swiped.
- A single strong match re-pairs its run only within a few pages of one you have had on screen, in this or an earlier session. Pages seen are kept beside the seams.

### Wide pages in portrait

This sets what a wide page, or a merged spread shown whole, does in portrait.

| Choice | Behavior |
| --- | --- |
| *Rotate image* (default) | Draws the page turned a quarter to fill the screen, its top to the right (to the left when left-handed). The screen is locked while it shows, so you turn the device to read it. Swipes and tap zones stay with the device; pinch and pan follow the picture. |
| *Change orientation* | Turns the screen to landscape, either way up, until a page that is not wide shows. Then the reader's own orientation is back. Lying flat, where the sensor cannot tell which way is up, the screen turns back to the way it was and stays so until the device is picked up. |
| *Do nothing* | Shows the page as it is. |

In continuous reading, in landscape and in split screen nothing turns.

## Fit, zoom and crop

### Fit modes

The fit modes are fit screen, fit width, fit height and stretch.

- A page larger than the screen starts at its top, and at the side read first: the left, or the right in right-to-left.
- Each page is scaled with Lanczos3 to the exact size it fills on screen (a spread half, or the whole row for a lone page) and drawn pixel for pixel, unfiltered.
- A new fit shows at once, the page rescaled on the GPU. Its exact bitmap takes over in place when ready.
- Recent fits of the pages on screen stay cached.

### Zoom / pan

- Pinch to zoom, drag to pan, double-tap to zoom or reset. A reset keeps the place on a page larger than the screen.
- Where tap zones turn pages, double-tap works only between them, so turning never waits for a second tap.
- A zoomed page keeps its zoom and place as its bitmap is replaced: by the page after its preview, a processed page, or a decode for another size. Turning the screen or picking another fit fits it anew.
- **Double-tap to zoom anywhere** (advanced, off by default) makes a tap in a turn zone wait to rule out a second tap (the system's double-tap timeout) before it turns; a double tap there zooms as in the middle. With tap zones off, double-tap zooms anywhere whatever this setting says.

#### How zoom is rendered

- While moving, the page is drawn through a Lanczos3 GPU shader with an anti-ringing clamp (Android 13+; bilinear before).
- 150 ms after it stops, the visible part is re-rendered with Lanczos3 from the full-resolution page (vector for PDF) at exact screen resolution and swapped in pixel for pixel.
- Plain pages are kept at full resolution only for the zoomed page or spread.
- A processed page zooms from the models' own output at full size, not the plain page. A page a Descreen model took [at its reading size](ai-engine.md#descreen-at-the-reading-size) is itself enlarged at first, softer but without dots, and is made again at full size meanwhile. Where that fails or would take too long, it stays enlarged. One made at its printed size, as on phones, is sharp up to that size at once.
- That output is kept for the item read, the one before it and up to five after it.
- All of it shares one memory budget and is freed when the reader is hidden.
- Leaving the reader frees all its pages 2 s after the page being processed ends: a garbage collection runs then, as an idle library would not start one.
- Once a book has been zoomed in, the output is also kept on disk with the processed page. A page read back from disk (a book opened again) zooms from it with no model run. Books never zoomed in keep none on disk.
- The zoomed page keeps its output while zoomed; the other page of a spread lets go of its own first. A zoomed page whose output was let go of reads it back from disk at once; with none on disk, it is made again before any page read ahead.

### Auto-crop and preloading

- **Auto-crop** trims blank page borders.
- Two pages side by side share one top and bottom crop and show at one height, meeting at the gutter.
- A spread in one file is cropped whole before it is split.
- Pages ahead are **preloaded**, and so is the screen before the one shown, so a turn back is ready too.
- A page not ready yet shows its small preview until it is.

### Page gap

The **Page gap** slider sets a margin around each paged page, or the gap between the pages of a column.

### Image background

**Settings → Screen → Image background** picks what fills the screen around the pages, page gaps included:

| Choice | Fills with |
|---|---|
| **Black** (default) | Black |
| **White** | White |
| **Theme** | The theme's [background image](settings.md#general), or its background color without one |
| **Page colors** | A soft gradient between the colors of the page's own edges; it moves with the page. Black until the page is there, and in Continuous |

- A change shows at once.
- With fullscreen off, the system bars' strips are filled alike: Page colors go on into them, and the theme's image into the navigation bar's. Their icons are dark or white, whichever reads better on the strip; over a gradient or an image, on most of it.
- The night filter dims it with the page, the strips too. The page filter and the color adjustments change Page colors only.
- Page colors run across where the room is at the sides, else down. A pair takes its left color from the left page and its right one from the right.
- The theme's image lies still behind the pages, placed and as strong as behind the library, so a small one in the middle may hide behind the page. See-through parts of a page show the plain background color. The status bar keeps the plain background color. An image or theme changed in Settings shows on return.
- The crop screen stays black.

## Color

### Page filter

The page filters are none, invert, grayscale, high contrast and sepia.

Invert flips lightness only, in OKLab, so colors keep their hue (Android 13+; an RGB invert before).

### Adjustments

Brightness, contrast and saturation each run -100..+100.

- Brightness blends toward black or white.
- Contrast scales lightness about mid-gray.
- Saturation scales chroma within the sRGB gamut.
- They are computed in OKLab on the GPU in the same pass as the page's scaling (Android 13+), live while dragging.
- Changes are per book, with a reset to the defaults set in Settings.
- A **night** filter sits on top.

### Screen brightness

**Screen brightness** is how bright the screen is while you read. It is not the **Brightness** adjustment, which changes the page's colors.

- **Auto** (on by default) keeps the system's brightness. The slider sets one of your own, 1 to 100% (50% until moved), and turns Auto off.
- Both are in the reader sheet, above the adjustments, and in Settings → Screen. The setting is for every book.
- The percentages follow the same curve as Android's brightness slider. 1% is about as dark as that slider goes; the screen never turns off.
- It holds in the reader, its dialogs and sheets, the Pages grid and the crop screen. Every other screen has the system's brightness, and the system's setting is never changed.
- Battery saver leaves it as set, though the device may dim the screen by itself.

**Swipe vertically to change brightness** (Settings → Screen, off by default) changes it while paging left or right: up is brighter, down is darker, a screen height is the whole range.

- With Auto on, a swipe goes on from the system's brightness (from the slider's percentage where the device doesn't tell it) and turns Auto off. The **Auto** switch in the reader sheet brings it back.
- A drag locks to its first direction: vertical never turns the page, horizontal never changes brightness.
- It starts only with the finger down on the page image itself, not its margins or letterbox.
- It also starts only outside the system's gesture areas (the home strip at the bottom, the back edges at the sides), so system swipes never change brightness.
- A pill near the top shows the percentage (`Screen brightness 40%`) over a bar, and fades a second after release.

## Moving through a book

### Tap zones

Tap zones are left/right, right/left, top/bottom, bottom/top or off.

- A turn zone at each end of the screen turns the page as the finger lifts (after the double-tap wait with **Double-tap to zoom anywhere** on). In two-page mode it turns a whole spread.
- **Tap zone width** sets each zone's width in percent of the screen along its axis: 5 to 33%, 15% by default.
- The rest, between the zones, toggles the UI.
- Off: taps at the edges act as in the middle; they toggle the UI.
- Books read top to bottom take top/bottom in place of the default left/right.
- Continuous reading has no turn zones: every tap toggles the UI.

With **Use volume keys to turn pages** on (off by default), they turn pages too.

### Jumping to a page

- **Page thumbnails:** a grid picker to jump straight to any page.
- **Go-to-page**, from the overflow menu.

In a continuous strip a jump shows the page from its top.

### Seek bar previews

Hold the seek bar still for 0.4 s and a strip of numbered page previews opens above it.

- The current page is centered and outlined, the strip runs in reading order, and the page behind is dimmed.
- Pairs show both pages and split spreads their halves, numbered as the reader numbers them.
- Scroll it sideways and tap a page to jump there.
- A tap outside, Back or hiding the UI closes it.
- Dragging the seek bar right away seeks as usual.

### Auto-scroll

**Auto-scroll** runs at one speed for every mode, in screen heights per minute (0.25 to 45).

- Strips scroll that far each minute.
- Paged mode turns the page when one screen height would have scrolled past. A thin bar along the bottom edge fills meanwhile.
- In paged mode a tall page scrolls to its bottom first, most of a screen each time.
- At the end of a book it goes on in the next one with **Auto next chapter** on. It stops if that one is blocked or canceled on a metered connection.
- With the UI hidden, a swipe or a volume key stops it. A change between paged and continuous always does, and so does leaving the reader, also while the next book opens.
- Menus, dialogs, the reader settings sheet, the page previews and the Pages grid hold it. Closed, it goes on; after a jump to another page it stays paused, or stops with the UI hidden.
- In a split screen it goes on while the other app is in use.

A tap that shows the UI pauses it and brings a small chip above the bottom bar, with the speed and buttons for slower, play or pause, faster and stop:

- Play goes on with the UI shown, also into the next book and from where the seek bar is let go.
- A swipe, a volume key or a jump pauses it. The chip stays.
- Slower and faster take the steps of **Auto-scroll speed**.
- A tap that hides the UI goes on.
- In a low window, the card at the end of a chapter takes the chip's place until it is closed.

While paused or held, the screen may turn off as usual, and the time doesn't count as reading until you turn a page by hand.

### Bookmarks and favorites

- Bookmarks are per page (toolbar ribbon button, filled on a bookmarked page).
- A bookmark list jumps between them.
- **Favorites ▸** adds the open book, or the folder it is in, to the favorites, or removes it.

### Resume where I left off

**Resume where I left off** is Ask (default), Yes or No.

- Ask offers *Resume* or *First page*, with the page number and percentage.
- Ticking *Don't ask again* turns the answer into Yes or No.
- Only a book with a saved position asks. A finished book opens at the first page, as does one left on its last page and marked unread to read again. One left at the first half of a split last page opens there.
- A finished book left partway since, as one read again or turned back in after its last page, resumes there. It stays marked read.
- Chapters opened explicitly (history's Continue reading, bookmark, chapter drawer, next-chapter) never ask.
- A begun book reached from another (next or previous chapter, Auto next chapter, chapter drawer) opens where you left it, or at its first page with No.

Per-book reading position is stored in history.

## Chapters

### Chapter drawer

The **Chapter drawer** opens from its toolbar button, or from Chapters in the menu. It lists:

- *Chapters in this book*: its folders, or the inner archives of a nested book.
- *In this folder*: the files beside it.

The current ones are highlighted. Tap one to go there.

In a book with chapters, the bottom bar names the one on screen. The top bar names the book.

### Next and previous chapter

- **Next / previous chapter** buttons move between chapters.
- An **end-of-chapter card** gives a direct link to the next chapter, centered at 75% of the screen height.

### Auto next chapter

**Auto next chapter** is on by default.

- Reaching the last page rolls straight into the next chapter, and the end-of-chapter card is skipped entirely.
- The card still appears when the setting is off, or on the last chapter of a folder.
- In a **continuous** column the next chapter's pages are already laid into the strip. Scrolling (or an upward flick) simply continues into them the way page-to-page scrolling does inside a single archive: no stop, no reload, no end card. Short pages still on screen stay above the next chapter's until they scroll off. A begun book isn't laid in: it opens where you left it once you go on past the end. Nor is one that opens in another layout or direction by itself: by a choice of its own, its Emanata data, detection, or a No to the tall pages question.
- A next book that is renamed, converted, moved or deleted while you read this one is followed: Next chapter and the strip go on in its new file, or in the book after it.
- A swipe opens the next chapter only from the end of this one, and not when it panned a zoomed page.

### Previous chapter on repeated back

**Previous chapter on repeated back** is Off, 2 or 3 swipes (default 2).

1. Going back on a chapter's first page (swipe, tap zone, volume key) shows *Swipe back again for the previous chapter*.
2. The last one, within 1.5 s of the one before, opens the previous chapter at its last page or spread.

A tall last page shows from its bottom, as any tall page turned back to.

### One-page files

One-page files (a loose image, or a one-page archive) read as pictures of their folder, whatever **Auto next chapter** and **Previous chapter on repeated back** are set to.

- There is no end-of-chapter card.
- One turn forward opens the next file, one back opens the previous file.
- A tall image scrolls first. Reached by going back, it shows from its bottom, and the file before it opens only from its top.

## Page tools

### Page actions

**Page actions** (Page ▸ in the menu) share or save the page as an image, crop it, hide it, or rotate the screen.

- Saved pages and crops are PNGs in `Pictures/Emanata`.
- A corner of the crop at the screen's edge can be dragged: the back gesture doesn't start on it.
- Without touch, each edge of the crop is a slider: a screen reader steps or sets it, and with a keyboard Tab picks an edge and the arrows move it (with Shift, ten times as far).
- With two pages on screen, the menu's **Hide this page** asks which one.

### Page menu

Long-press a page to open the **Page menu**. With two pages on screen, it is for the one pressed.

- The first row holds **Share**, **Save**, **Crop** and **Bookmark** (**Remove bookmark** on a bookmarked page).
- The rows below are shown, hidden and ordered in Settings → **Page menu (long-press)**: **Hide this page**, **Set as thumbnail**, **Page info** and **Show alone / Pair with next**.

#### Set as thumbnail

- The page becomes the book's thumbnail in the library, and its folder's, where it is one.
- On that page, **Use the first page as thumbnail** undoes it.
- A hidden thumbnail page gives way to the first page shown.
- Kept per book, backed up, cleared by Clear library data.
- The book's file is never changed. **Embed metadata** writes the choice into Emanata's own element only.

#### Page info

Page info shows:

- the page's name in the book
- pixel size
- format: lossless or lossy, progressive JPEG, animated, layered AVIF with its layer count
- file size

For a book whose pages are processed, it also shows what was last done with the page:

- how large it shows as a share of its pixel size (see [Skip small pages](settings.md#skip-small-pages)), without zoom or, where that is too small to read, zoomed to its printed size; a 4000 × 6000 page fit to a 1600 × 2560 screen shows at 40%
- the models not needed at that size
- the models run at 2x, left out, replaced by the fallback upscaler, or with their results reduced to keep them within 32 MP
- why it shows unprocessed: too slow, a model that would not open, and so on
- the model that failed on a page the others processed

#### Show alone / Pair with next

Available with two pages a screen, or spreads merged. It is for when page numbers or seams pair pages wrongly.

- A page shown alone breaks its run.
- To move every pair by one page, use **First page alone (this book)** instead.
- A page paired with the next shares its screen whatever it is, and the pages after it pair on from there.
- Undoing a choice comes first when that is enough.
- Kept per book, backed up, cleared by Clear library data.

### Hide this page

A hidden page is left out of reading, page counts, the seek strip, page grids and peeks for that book.

- History and bookmarks keep their pages.
- The exception is a bookmark on the hidden page: it moves to the next shown page for good, joining its note to a bookmark already there.
- **Unhide pages…** in the ⋮ menu shows them again. It is disabled while none is hidden.
- Hidden pages are kept per book, moved with it, and backed up. Restoring a backup made without them shows every page again.

### Hide scanner tag pages

**Hide scanner tag pages** (Settings → Reader, advanced, off by default) leaves out the credit pages scanners add at the end of a book, in reading, page grids and peeks.

- A tag page is named `zz…` (any case) or `z` followed by a capital, digit, `_` or `-` (`zzzz`, `ZZZZZ`, `zWater`, `zTag-…`). `zombie…` is not one.
- Only tag pages ending the whole book go, and only after numbered pages. A tag page ending a chapter folder inside the book still shows, alone.
- No other page moves, so history and bookmarks keep their pages. Book info counts them as hidden; **Unhide pages…** does not list them.
- Turning it on or off while reading applies at once; the page on screen stays.
- Library page counts and Compact's **Skip hidden pages** ignore it.

## Menus and settings

### Reader settings sheet

The **reader settings** sheet holds the reading options in four groups:

| Group | Options |
| --- | --- |
| Layout | paged or continuous, direction, fit, two-page, first page alone (this book), spreads, join spreads by their edges, don't join spreads in this book, auto-crop, page gap |
| Color | filter, screen brightness, adjustments (brightness, contrast, saturation), night filter |
| Image processing | the models of this book, this folder or the default chain ([Settings](settings.md#which-chain-a-book-runs)) |
| Behavior | auto next chapter, auto-scroll speed, keep the screen lit, fullscreen, orientation, wide pages in portrait |

- Each single choice is a row of segmented buttons with one always selected.
- Long names take two lines, or stand one under another. Where the directions' names don't fit side by side, all three show as arrows; a long press tells the name.
- The sheet opens over half the screen, so changes show behind it.

### When processing can't keep up

When pages are turned faster than they are processed, a bar at the bottom says so and offers to turn it off for the folder or book, or to pick lighter models: [Settings](settings.md#warn-when-processing-cant-keep-up).

### Suggested models

With image processing on, a book of low-quality JPEG pages that nothing cleans up yet opens by default with a bar offering a quick cleanup for its folder: [Settings](settings.md#suggest-models).

### Overflow menu

The overflow menu stays short: Go to page…, Chapters, Bookmarks, Favorites ▸, Auto-scroll, Page ▸, Unhide pages…, [Drop…](library.md#drop) (or Undrop), Book info, Settings.

### Screen options

The reader also has its own [screen brightness](#screen-brightness), orientation lock, rotate, keep-screen-on, immersive fullscreen, and tap-to-toggle the UI bars. Without touch, an arrow key, Tab or Enter brings hidden bars back, as a screen reader's click on the page does; both pause auto-scroll.

### Book info

**Book info** shows:

- file and folder
- format, from the file's leading bytes, e.g. "CBZ (ZIP)", or "CBR (actually ZIP)" for a misnamed one
- size
- pages, how many are hidden, and whether some may be missing
- the filename charset of a ZIP or TAR
- the reading direction, with where it comes from: the book, its embedded data, its folder, detection or the default; and what a direction set for the book or its folder overrides: the strongest of the book's embedded data, its folder's direction and what detection reads from it (slices of one strip, ComicInfo, a cover looked at before, the publisher) that says otherwise
- every ComicInfo field

### What is kept

Every reader option is written back to preferences, so the layout, fit, filter, spacing, direction and toggles **persist across chapters and app restarts**.
