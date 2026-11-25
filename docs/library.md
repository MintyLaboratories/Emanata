# Library

The file browser: tabs, views, covers, sorting, filtering, favorites and the library's tools.

- Browse local storage by folder; list and grid layouts.
- Each tab keeps its own view (menu → View changes the current tab; Settings →
  Library has one entry per tab). Browse and Favorites start as grids, History
  and Bookmarks as lists.
- **Grid dimensions:** columns × rows, each Auto or 1–6, picked on a 7 × 7 table
  (tap a cell, or drag and release). Rows share the height below the Recent row
  and above the floating button.
- **Title display:** Hidden, Single line (… at the end), Single line, middle
  (… in the middle, so the year or number stays), Double line (default), Bounce
  (glides to the end, rests, glides back) or Marquee (loops leftward). Only
  overflowing titles move, at about 30 dp/s, all in sync, paused while
  scrolling, with soft edges; with system animations removed they hold still,
  cut in the middle. **Shorten repeated prefixes** (on by default) leaves out
  the series name all items of a Set share (`Lumen - 001.cbz` shows as `001.cbz`).
- **Detail display** (per tab): Hidden, Comfortable (details on their own line)
  or Dense (right-aligned at the end of the title's last line, in small gray
  tabular digits: folders `12`, `3/12`; comics `192 · 87 MB`, `40/192 · 87 MB`;
  bookmarks their page).
- **List density** (per tab): list thumbnail size on a six-step slider, Tiny,
  Compact, Normal (default), Large, Extra large or Huge, applied live. A
  progress badge too wide for its thumbnail shows a percentage, or a dot.
- **Cover shape:** 2:3 (default), 3:4 or the cell's own shape; covers sit in the
  largest box of that shape that fits the cell, centered. **Cover spacing**
  (Settings, 0–32 dp, default 8) sets the gap between grid covers.
- Covers are made at the exact size of their cell (Lanczos3-scaled, drawn 1:1)
  and cached losslessly, from the book's first page not hidden ("Hide this
  page"). Covers already made show at once, ahead of those being made; switching
  tab or folder drops covers still loading, so the view shown goes first.
  Facts found later (page counts, read marks) change only a row's text, never
  its cover. Books whose cover page is a layered AVIF show every visible cover
  from its first layer first, then each full cover replaces it in place.
- **Thumbnail fit:** Fill crops the cover to its box; Fit shows the whole cover
  over a blurred, filled copy of itself; Auto (default) fills when the cover's
  shape is within 10% of the box's, else fits. **Crop anchor** keeps the top
  (default) or the center of a cover cropped for height.
- **Cover text detector:** PaddleOCR's PP-OCRv5 mobile detector on ncnn, run
  on the device, marks the lines of text on a cover (where text is, not what
  it says), to tell a wraparound cover's front and reading direction (below).
  Only title-sized text counts (a letter size of at least 12% of the shorter
  side of the half searched, the height of its line's box, which it grows
  around the text). Found once per cover and kept. The detector is not in the
  app: its 2.4 MB model downloads the first time a cover needs it, as an
  automatic download that the **Skip on metered connections** setting can
  hold back. Until it is there, a wraparound cover without a barcode shows
  whole and is made again once it arrives. Settings → AI processing →
  **Models** shows whether its model is there or downloading (with a Download
  button while it is not), and its size, license and source once its row is
  tapped.
- **Bookmarks** show the book's cover with the bookmarked page in front, at 80%
  of the tile, in the bottom right corner.
- **Wraparound covers** (front and back side by side, about twice as wide as
  the book's own inner pages) show their front, one page wide so the spine
  stays out: the half without the barcode, else the half whose title is
  clearly taller; once a book's reading direction is known, its title also
  confirms the barcode's front (by the text detector, found once per cover;
  its model downloads the first time such a cover needs it). When neither
  tells, the whole cover shows, fitted over a blurred copy of itself, and
  while the detector's model is missing it is made again once the model
  arrives.
- Tabs for **Browse**, **Favorites**, **History** and **Bookmarks**.
- **Toolbar buttons:** Sort, Filter, Favorite (☆/★ for the folder browsed) and
  Search; the others step aside while searching. Settings → **Toolbar
  buttons** shows, hides and reorders them (checkboxes and drag handles); a
  hidden one stays in the menu.
- A **Recent** row sits above the browsing list, empty folders included, and
  opens the folder holding the last chapter you read; it follows a book the
  moment it is opened, names a share's folder after the share, and redraws
  only when it changes.
- **Sort** (toolbar, per tab): Name, Year, Added, Accessed, Size, Length,
  File type or Reading direction, each named by its direction (`newest first`);
  tap the selected option to flip it. Changes apply live; tap outside to close.
  Year, File type and Reading direction take a **Then by** level; Name A → Z
  (natural order, so `page2` sorts before `page10`) breaks every tie. Items
  without a value sort last. **Folders first** is on by default. Browse and
  Favorites start by name, History and Bookmarks by last access (adding a
  bookmark counts). Page counts, ComicInfo years, detected directions (slices
  by their header shape, or as the reader found them) and folder totals are
  found in the background, paused while a book is open; reading direction sorts top to bottom between left
  to right and right to left. Page counts fill in without moving
  rows. A book with inner archives not yet copied out takes ComicInfo's
  `PageCount`.
- **Filter** (per tab): file type, reading direction, read status, year and
  length ranges. A **Filtered** chip shows while anything is hidden; tap it to
  edit, × to clear. While browsing, folders face only the file type rule, so
  the books below them stay reachable. A folder's read status comes from the
  books directly in it; a folder of loose page images counts them as its length.
- **Peek:** spread two fingers on a comic and a grid of its pages grows out of
  it; pinch back to collapse, release part-way to keep it open (scroll, tap a
  page to open there), release fully spread to open the book. On a folder the
  grid shows the covers inside (tap one to open it; fully spread opens the
  folder). Settings → **Pinch to peek**: Off, Peek or Peek & open (default);
  also in the selection's ⋮ menu once turned on there.
- Page grids show each page's **preview** at once, then the exact page in its
  place. Previews (256 px) are kept on disk whenever a page is decoded, for any
  reason; a page never decoded gets a quick one where its format allows (JPEG
  at 1/8 scale, WebP scaled while decoding, AVIF from an embedded thumbnail or
  a layered file's small first layer). A layered AVIF page shows its first
  layer while the full page decodes. Folder peeks reuse the library's
  covers and make missing ones nearest the middle of the view first; from list
  view at the size the grid last drew them.
- Incremental search within the current folder.
- Favorites (star) and reading history, with jump-back to the last page read.
  Every history entry shows its **parent folder below the name**, so bare
  chapters like "Chapter 1" stay recognizable. Tapping a history entry opens
  the book as **Resume where I left off** says. Selected, the floating
  button continues it and ⋮ offers **Show in folder**; the History tab's menu
  holds **Clear history**.
- **Favorites** are grouped into collapsible **Libraries**, **Sets** and
  **Comics** by what they hold (a folder of comics is a Set, comics two or more
  levels down make a Library); "Group favorites" turns this off. Favorites with
  the same name get a grayed prefix that tells them apart (`stacks/Comics`,
  `books…Comics`, `Device…Comics`).
- **Startup tab** and **startup location** (last seen, first or most recent
  favorite folder, or a custom folder picked from the favorites).
- **Resume reading at startup:** Ask (default), Yes or No. As the app starts,
  Ask offers to reopen the book read last at its page; ticking *Don't ask
  again* turns the answer into Yes or No. A finished book is not offered.
- Folder rows show "N items · M read"; a folder whose items are all read gets the
  read badge. **Continue reading** jumps to the next unfinished book in a folder,
  and a whole folder can be marked read or unread.
- **Search subfolders** (menu) looks below the current folder, not just in it.
- Opening a book resumes at the last page unless it was already finished, however
  it is opened: from the library, or from another app by path or `content://`.
- Files opened from other apps (`content://`) are copied to the cache and opened;
  the copy has its book's Book ID, so it shares the book's position, and the
  library keeps the book where it was last seen. A book seen nowhere else is
  kept at the copy, which goes when the next file comes in.
- Housekeeping: **duplicate file finder** (bit-identical copies, SHA-256
  verified, shown as one cover with every place a copy is; spread two fingers
  on it to peek; below them, **similar books** in other files, such as a CBZ
  re-encoded from JPEG to JPEG XL or WebP: page counts within one and
  perceptual hashes (dHash) of the cover and pages a quarter, half and three
  quarters in, shown side by side with format, size and page dimensions,
  never preselected; PDFs and books under 8 pages must match more closely;
  pages are read once per book and kept by Book ID; the search shows its
  progress and can be stopped; it reads up to 20 new books unasked, more on
  **Compare**, and none unasked while battery saver pauses scans; fewer at
  once as the device warms up or saves power), **largest files** list,
  reading **statistics** (books read, pages read, time reading, days read,
  streaks; a book is a PDF, a CB* archive, or a folder of loose images, which
  counts once when all its images are read or it is marked read; books read
  goes down when one is unmarked, never below 0), and **backup / restore** of
  your library, settings
  and network shares (Settings → Your data) to a JSON file you choose.
