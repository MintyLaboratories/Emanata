# Library

The file browser: tabs, views, thumbnails, sorting, filtering, favorites and the library's tools.

## Browsing

Browse the device, shares and other [locations](locations.md) by folder, in list and grid layouts. The theme's [background image](settings.md#general) shows behind the list.

### Tabs

- There are tabs for **Browse**, **Favorites**, **History** and **Bookmarks**.
- Each tab keeps its own view. Menu → View changes the current tab; Settings → Library has one entry per tab.
- Browse and Favorites start as grids, History and Bookmarks as lists.
- Each tab comes back where you left it, while the app runs. The row at the top stays there when the list or its view changed meanwhile; a list left at its top opens at its top.
- Another folder, and a list sorted, filtered or searched, starts at its top.

### Toolbar buttons

- The buttons are Sort, Filter, Favorite (☆/★ for the folder browsed) and Search. The others step aside while searching.
- Settings → **Toolbar buttons** shows, hides and reorders them (checkboxes and drag handles). A hidden one stays in the menu; a hidden Search is the menu's first item and opens the same search field.
- Where the toolbar would leave a title under about 18 letters, as on a phone held upright, Sort and Filter share one **Sort & filter** button. It opens both in one popup, a page each.

### Recent row

- A **Recent** row sits above the browsing list, empty folders included. The recent folder itself shows none.
- It opens the folder holding the last chapter you read; a copy another app handed over has none.
- It follows a book the moment it is opened, names a share's folder after the share, and redraws only when it changes.

### Folder rows

- Folder rows show "N items · M read". A folder whose items are all read gets the read badge.
- **Continue reading** jumps to the next unfinished book in a folder, where you left it, passing over dropped ones. One left on its last page starts over.
- A whole folder can be marked read or unread.

### Search

- Search is incremental, within the current folder. An open search stays open, with its text and target, when the screen turns, when its folder is listed again and when you come back from a book. Opening another folder or tab closes it.
- **Search subfolders** (menu) looks below the current folder too, 8 levels deep, from two characters on, and lists the 500 best matches. What you delete, rename or mark there shows at once, and what a filter needs is read from the books found.
- A name matches when, best first:
  1. it holds what you typed, as typed (case ignored);
  2. it holds your words side by side, in order;
  3. it holds your words in order, with other text between;
  4. it holds all your words, in any order.
- For 2 to 4, case, accents, apostrophes and full-width forms are ignored, and `_`, punctuation and symbols count as spaces: `Zorp Tales - 01` finds `[Grp] Zorp_Tales_-_01.cbz`. A word may be part of a longer one: `tale` finds `Tales`, `01` finds `v01`.
- While you search, better matches list first; within each, the tab's sort applies.
- The button at the start of the search field picks where to search: **Files** (the list) or an enabled [search site](settings.md#search-sites). It shows only while a site is enabled, and is back on Files each time you open the search.
- For a site, typing leaves the list alone; the keyboard's search key opens the site's results.

## Sort and filter

### Sort

**Sort** is on the toolbar and set per tab.

- Options: Name, Year, Added, Accessed, Size, Length, File type or Reading direction.
- Each is named by its direction (`newest first`); tap the selected option to flip it. The [view ring](file-operations.md#view-ring) flips it too, its icon showing the direction.
- A direction too long for its option's line stands under the option.
- Changes apply live; tap outside to close.
- Year, File type and Reading direction take a **Then by** level.
- Name A → Z breaks every tie. It uses natural order, so `page2` sorts before `page10`.
- Items without a value sort last.
- **Folders first** is on by default.
- Browse and Favorites start by name, History and Bookmarks by last access (adding a bookmark counts).
- Reading direction sorts top to bottom between left to right and right to left. A book goes by its own direction, else its folder's (both with Per-folder layout on; one kept Continuous reads top to bottom), else the detected one, else the default. The filter reads it the same way.

Values found in the background:

- Page counts, ComicInfo years, detected directions and folder totals are found in the background, paused while a book is open.
- Directions are detected for slices by their header shape, or taken as the reader found them.
- Page counts, years and directions fill in without moving rows, among search results too; the next time the list is sorted, they count. Folder totals sort it once all are in.
- A book with inner archives not yet copied out takes ComicInfo's `PageCount`.

### Filter

**Filter** is set per tab.

- Rules: file type, reading direction, read status, Dropped books (hide them), year and length ranges.
- A **Filtered** chip shows while anything is hidden; tap it to edit, × to clear.
- While browsing, folders face only the file type rule, so the books below them stay reachable.
- A folder's read status comes from the books directly in it.
- A folder of loose page images counts them as its length.

## Drop

**Drop…** abandons books you won't read. It is in the selection's ⋮ menu (books not dropped) and the reader's ⋮ menu (not for a copy another app handed over).

- It asks what to do, starting from the folder's own choice, else Settings' ([Drop](settings.md#drop)):
  - **Search for the book to rate it** on a [search site](settings.md#search-sites) (one book at a time), with the query [Search…](file-operations.md#search) uses there: without the number on a site that lists series only. Results open as **Open search results in** says.
  - **Mark as Dropped**, or **Delete the file**, which asks first as Delete does. From the reader, Delete closes the book and the library asks; if you are on another screen by then, as in another book, once you are back in the library. Delete is offered for book files under a location or on a share. With Delete, a book on a share is searched by its file name, so Delete asks without waiting on the share.
  - **Do this for every book in** the folder keeps the choices as that folder's own; unticked, the folder follows Settings again.
- Marking touches no file. Progress, bookmarks, read marks, favorites and all else kept for the book stay.
- Dropped is kept by Book ID, so it follows a book moved, renamed or copied, on the device and on shares, and is in backups.
- Dropped books stay listed in Browse, Favorites, History and Bookmarks: the thumbnail tinted dark red at about half brightness, and "Dropped" among the details (Comfortable and Dense). Screen readers say "Dropped" in every detail mode.
- **Undrop** (⋮, for dropped books; the reader's ⋮ for the open book, not for a copy another app handed over) takes the mark away and leaves everything as it was before the Drop.

## View options

### Grid columns

- **Grid columns** are Auto or 1–6. The grid follows each pick.
- Auto makes columns about 120 dp wide, 2 to 6 of them. On a phone held upright they get wider with larger text.
- A row is as high as its thumbnails in their [shape](#shape-fit-and-spacing), with the title and details below.
- On a phone, rows get up to a third shorter, with smaller thumbnails, or taller, with a gap above, where the [floating button](file-operations.md#floating-button) would otherwise cover a title or details before you scroll. A square thumbnail in a low window may need more; then rows keep their height.

### Title display

| Option | Behavior |
|---|---|
| Hidden | No title |
| 1 line | … at the end |
| 1 line, middle | … in the middle, so the year or number stays |
| 2 lines | Default |
| Bounce | Glides to the end, rests, glides back |
| Marquee | Loops leftward, a right-to-left title rightward |

- A title and the details line below it stand at the row's start: the left, or the right in a right-to-left layout, whichever way their own letters run.
- Only overflowing titles move, at about 30 dp/s, all in sync, paused while scrolling, with soft edges.
- With system animations removed they hold still, cut in the middle.
- On a phone, a word too long for its line breaks after `_` or `-`, before a capital or number, or before the extension, else with a hyphen.
- **Shorten repeated prefixes** (on by default) leaves out the series name all items of a Set share: `Lumen - 001.cbz` shows as `001.cbz`.

### Details

**Details** are set per tab.

| Option | Behavior |
|---|---|
| Hidden | No details |
| Comfortable | Details on their own line |
| Dense | At the row's end on the title's last line, in small gray tabular digits |

Dense examples:

- Folders: `12`, `3/12`.
- Comics: `192 · 87 MB`, `40/192 · 87 MB`.
- Bookmarks: their page.

Where the size and the pages do not both fit a phone's grid cell, the pages shorten to `192 p.`, then the size gives way.

### List density

- **List density** is set per tab. It sets the list thumbnail size on a six-step slider: Tiny, Compact, Normal (default), Large, Extra large or Huge.
- It is applied live.
- A progress badge too wide for its thumbnail shows a percentage, or a dot.

## Thumbnails

A book's picture in the library is its thumbnail, made from its cover unless you choose another page.

### Shape, fit and spacing

| Setting | Options |
|---|---|
| **Thumbnail shape** | 2:3 (standard; default), 5:7 (manga), 3:4 (digital) or 1:1 (square) |
| **Thumbnail fit** | Fill, Fit or Auto (default) |
| **Keep when cropping** (advanced) | Top (default) or center |
| **Thumbnail spacing** | 0–32 dp, default 8 (Settings) |

- In the grid, a thumbnail is as wide as its column and as high as the shape makes it (on a phone [at times smaller](#grid-columns)).
- In a list, a thumbnail takes at most half the window's width; one too wide for that is smaller, in the same shape.
- Fill crops the thumbnail to its box.
- Fit shows it whole over a blurred, filled copy of itself.
- The Auto fit fills when the page's shape is within 10% of the box's, else fits.
- Keep when cropping keeps the top or the center of a thumbnail cropped for height.
- Thumbnail spacing sets the gap between thumbnails in the grid.

### How thumbnails are made

- A thumbnail comes from the book's first page not hidden ("Hide this page"), or from the page chosen with "Set as thumbnail".
- Thumbnails are made at the exact size of their cell (Lanczos3-scaled, drawn 1:1) and cached losslessly.
- Those already made show at once, ahead of those being made.
- Switching tab or folder drops thumbnails still loading, so the view shown goes first.
- Facts found later (page counts, read marks) change only a row's text, never its thumbnail.
- Books whose first page is a layered AVIF show every visible thumbnail from its first layer first, then each full one replaces it in place.
- A JPEG 2000 page decodes only its coarsest resolution level that still covers the cell, unless it is wide enough to be a wraparound cover.

### Bookmark thumbnails

**Bookmarks** show the book's thumbnail with the bookmarked page in front, at 80% of the tile, in the bottom right corner.

### Wraparound covers

**Wraparound covers** hold front and back side by side, about twice as wide as the book's own inner pages. Their thumbnail shows the front, one page wide so the spine stays out.

The front is picked in this order:

1. The half without the barcode.
2. Else the half whose title is clearly taller.

- Once a book's reading direction is known, its title also confirms the barcode's front.
- When neither tells, the whole cover shows, fitted over a blurred copy of itself.

### Cover text detector

The **Cover text detector** is PaddleOCR's PP-OCRv5 mobile detector on ncnn, run on the device. It marks the lines of text on a cover (where text is, not what it says), to tell a wraparound cover's front and reading direction.

- Only title-sized text counts: a letter size of at least 12% of the shorter side of the half searched.
- The letter size is the height of its line's box, which the detector grows around the text.
- Text is found once per cover and kept.

The model:

- The detector is not in the app. Its 2.4 MB model downloads the first time a cover needs it.
- This is an automatic download that the **Skip on metered connections** setting can hold back. While **Model downloads** asks before each download (the default), it waits for Download in Models instead.
- Until it is there, a wraparound cover without a barcode shows whole; it is made again once the model arrives.
- Settings → Image processing → **Models** shows its state, with a Download button while it is missing. Tapping its row shows its size, license and source.

## Peek

**Peek:** spread two fingers on a comic and a grid of its pages grows out of it.

| Gesture | Result |
|---|---|
| Pinch back | Collapses the grid |
| Release part-way | Keeps it open: scroll, tap a page to open there |
| Release fully spread | Opens the book |

- On a folder the grid shows the thumbnails inside. Tap one to open it; fully spread opens the folder.
- Settings → **Pinch to peek**: Off, Peek or Peek & open (default).
- Peek is also in the selection's ⋮ menu once turned on there.

### Page previews

- Page grids show each page's **preview** at once, then the exact page in its place.
- Previews (256 px) are kept on disk whenever a page is decoded, for any reason.
- A page never decoded gets a quick one where its format allows: JPEG at 1/8 scale, WebP scaled while decoding, JPEG 2000 from its coarsest resolution level that still covers the preview (none where the page has too few levels for that to be quick, nor in the rest of a book once its first four pages read have none), AVIF from an embedded thumbnail or a layered file's small first layer.
- A layered AVIF page shows its first layer while the full page decodes.
- Folder peeks reuse the library's thumbnails and make missing ones nearest the middle of the view first.
- From list view, folder peeks use thumbnails at the size the grid last drew them.

## Favorites and history

### Favorites

- Favorites are marked with a star.
- **Favorites** are grouped into collapsible **Libraries**, **Sets** and **Comics** by what they hold.
- A search shows what it finds in collapsed sections too.
- A folder of comics is a Set; comics two or more levels down make a Library.
- **Sections in Favorites** (Settings → Library) turns the grouping off.
- Favorites with the same name get a grayed prefix that tells them apart (`stacks/Comics`, `books…Comics`, `Device…Comics`).

### History

- Reading history offers jump-back to the last page read.
- It lists every book read, however many, with the page each was left on.
- A book whose file changed is a book of its own: both versions are listed, also in Favorites and Bookmarks. Selected together, they are converted once: they are one file.
- Every history entry shows its **parent folder below the name**, so bare chapters like "Chapter 1" stay recognizable.
- Tapping a history entry opens the book as **Resume where I left off** says.
- Selected, the floating button continues it and ⋮ offers **Show in folder**.
- The History tab's menu holds **Clear all history…** and, while files are missing, **Clear missing from history…**. Favorites and Bookmarks have the same for theirs.

## Startup and resuming

### Startup

- **Startup tab:** the tab shown first.
- **Startup location:** where Browse opens.
  - **Device's Location** (default): the folder set as the device's [Location](locations.md#adding-and-naming). While none is set, the last folder seen.
  - **Last seen**, **First favorite folder**, **Most recent favorite folder**.
  - **Custom:** a location's Location, or any folder through **Other folder…**. A location picked here is followed when its Location changes.
  - A folder that is gone opens its nearest parent. A removed share opens the last folder seen.
- **Resume reading at startup:** Ask (default), Yes or No.
- As the app starts, Ask offers to reopen the book read last at its page, or at its first page when it was left on its last.
- Ticking *Don't ask again* turns the answer into Yes or No.
- A dropped book is not offered, nor a finished one unless left partway since.

### Opening a book

A book opens as [Resume where I left off](reader.md#resume-where-i-left-off) says, from the library as from another app (by path or `content://`).

### Files from other apps

- Files opened from other apps (`content://`) are copied to the cache and opened.
- The copy has its book's Book ID, so it shares the book's position, and the library keeps the book where it was last seen.
- A book seen nowhere else is kept at the copy, which goes when the next file comes in.

## Housekeeping

The library's tools: the duplicate file finder, a **largest files** list, reading statistics, and backup and restore. The finder and the list skip hidden folders below the one searched, `Android/`, `__MACOSX/` and Synology's `@eaDir/`.

### Duplicate file finder

The **duplicate file finder** lists exact copies, SHA-256 verified.

- Each is shown as one thumbnail with every place a copy is.
- **Keep one of each** selects all copies but the first. It never selects images: folders of images that are chapters share blank and credits pages, and each needs its own.
- Delete goes by what the search found. It leaves a file changed since, one open in the reader, and one whose copies you left unticked are all gone or changed since, and says why.
- What you ticked stays ticked when the screen turns. After a change of dark mode, font size or language the search runs again, and ticks it again as it finds it.
- Spread two fingers on it to peek.

### Similar books

Below the duplicates, the finder lists **similar books** in other files, such as a CBZ re-encoded from JPEG to JPEG XL or WebP.

- Books match by page counts within one and perceptual hashes (dHash) of the cover and pages a quarter, half and three quarters in.
- PDFs and books under 8 pages must match more closely.
- Matches are shown side by side with format, size and page dimensions, never preselected.
- Pages are read once per book and kept by Book ID.
- The search shows its progress and can be stopped.
- When the share searched is out of reach, or turns the sign-in down, it says so; **Compare** searches it again.
- It reads up to 20 new books unasked, more on **Compare**, and none unasked while battery saver pauses scans.
- It reads fewer at once as the device warms up or saves power.

### Statistics

Reading **statistics**: books read, pages read, time reading, days read, streaks. **Clear** in their dialog sets them back to zero, after asking; read marks stay.

- A book is a PDF, a CB* archive, or a folder of loose images.
- A folder of loose images counts once when all its images are read or it is marked read.
- Books read goes down when one is unmarked, never below 0.

### Backup and restore

**Export backup** and **Restore backup** (Settings → Data) use a JSON file you choose.

- It holds favorites, history, bookmarks, read and Dropped marks, statistics, books' and folders' own settings, the app's settings, network shares, online catalogs, background pictures and books' [likenesses](file-operations.md#re-encoded-copies).
- Folders from other apps, downloaded models and imported ones are left out.
- Passwords: [Passwords and backups](locations.md#passwords-and-backups).
- A restore replaces your library data and settings: settings the backup does not hold go back to their defaults. Your own themes stay if it has none. Its shares and catalogs are added to yours.
- Settings that make no sense, as in a file edited by hand, read as the default or the nearest allowed value.
- When the device has no room for all of it, the message says that it was only partly restored.
- Backups made by ComicReader restore too.
