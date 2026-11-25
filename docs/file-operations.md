# File operations

Selecting, sharing, moving, copying, converting and packing books, and what the app keeps per book.

- **Selection:** long-press an item in Browse, Favorites, History or Bookmarks
  to select it (its row is tinted; no check boxes). While selecting, a tap
  selects or lets go of an item instead of opening it; letting go of the last
  one, **X** or Back leaves. The toolbar gives way to **n selected** with their
  total size (when every size is known) and **Select all**.
  - A floating bar at the bottom center, in a fixed order: **Move**, **Copy**,
    **Delete**, **Share**, **Rename**, **Favorite**, **⋮**; icons in the
    theme's primary color, names in gray. Rename stays in
    place, grayed, with more than one selected; Favorite adds them all, or
    removes them all when each already is one. Bookmarks offer no Move, Copy or
    Rename, and their Delete is **Remove** (the bookmarks, never the books).
  - **⋮** lists only what applies to the selection: Continue reading (one
    folder: its book in progress, else the next unread), Mark as read, Mark as
    unread, Mark all as read / unread (folders), Set as startup folder (one
    folder), Show in folder (except from that folder itself), Book info (one
    book, without opening it), Filename charset (one book, advanced),
    **Convert ›**, a submenu holding every action that writes a new book (a lone
    one shows as itself): **Pack** and **Pack compacted** (folders on the
    device; off, saying why, unless each holds images only, or when books are
    selected too), **Losslessly compact**, **Make compatible** and **Repack as
    CBZ** (the last for CBR, CB7 and CBT; books on the device; a folder gives
    every book inside it and its subfolders; each off, saying why, where nothing
    selected can be written, or where each book's mark says it had that done
    already; they run whether or not the device is charging), and Peek (off by
    default). Settings → **Selection menu (⋮)** shows, hides and reorders them
    like the toolbar buttons.
  - The floating button: the list/grid toggle with nothing selected (if shown;
    Settings → **Grid/list button tap** makes its tap any view ring action
    instead, its icon that action's, grayed at its end; Folders first and
    Sections toggle the layout outside their tab), **Open** with one (continues
    a book, enters a folder), **Move** with several; Settings → **Button with
    one / several items selected** picks another action or none. Each action
    has its own icon and color from the theme's roles: toggle primary
    container, Open secondary container, Move tertiary container, Copy
    secondary, Delete error container. Without the button, its settings are
    grayed.
  - **View ring:** a long press on the list/grid toggle fans round buttons on a
    quarter arc from the button toward the screen's inside (mirrored when
    left-handed), each labeled with its setting and what a tap does,
    "current→next" (the current part muted): Smaller and Larger (grid columns,
    and rows when set; list density; at the end grayed, showing the size
    alone), Details (Hidden, Comfortable, Dense in turn), Sort (flips the first
    level's direction; long press opens the Sort popup), Folders first (Browse
    only) and Sections (Favorites only) by default; Layout (grid or list) and
    Title lines (each title display in turn) on request. Settings → **View ring
    options** picks them and their order, 3 to 6 in each tab; Folders first and
    Sections count only in their own. A label wraps onto two lines or takes a
    shorter form ("Dir. LTR→RTL") where the full one does not fit; "…" only as
    a last resort. The buttons sit 75 dp apart center to center (closer on a
    tight screen), at least 91 dp from the X; the ring grows only where even
    the shortest labels cannot clear each other. Where growing does not clear
    them at a large font size, the ring keeps its size and the label text
    shrinks just enough, down to its size at 130% font scale; where even
    that text does not clear them, the labels take whichever sides of their
    buttons clear them; on very narrow windows, where none do, the text
    shrinks further, down to its size at normal font scale. A tap applies at once and the ring stays open; the X in the
    button's place, a tap outside or Back closes it. Or keep the finger down
    and drag: the button it points toward lights up (at any distance, with a
    tick), lifting there applies it and closes the ring, lifting back on the X
    cancels, and resting on Sort opens the Sort popup. TalkBack reads each
    button's setting, value and what a tap makes it, in full words.
  - Several items are one operation, one item at a time: Move and Copy pick
    them all up at once (from the device and shares alike), Delete asks once
    for all, Share sends them all in one share action. File operations work on
    the device and on shares (SMB through smbj, WebDAV through
    MKCOL/PUT/MOVE/COPY/DELETE).
- **Share** asks what to send, each a check box followed by what it sends: the
  title, the cover, the file (with its type icon, name and size); title and
  cover at first, then the last choice. A folder sends its title and cover.
  The share sheet gets one intent: the
  title as text, the cover as a PNG, the file in place through the app's own
  content provider, which other apps read only when granted. Titles sent with a
  cover or file are also copied to the clipboard, one per line ("Titles copied;
  paste them into your message"), as many apps drop the text beside an image.
  Several items
  share at once: their titles one per line, their covers (made one at a time
  only once Share is tapped, counted as they are, and stopped by Cancel; one
  that cannot be made is left out) and the books' files. A share's book is
  never downloaded or copied first: the app picked reads it on demand through a
  proxy file descriptor, any size. While it may still read, a Sharing…
  notification (with Stop) keeps the app running; it goes once no shared file
  was read for 2 minutes. Links stay valid for the books of the 20 latest
  shares (all books of one share together), and while a file is open. The
  first Share or file operation asks once to show notifications. Books other
  apps send or open with this app are taken in every type it shares them as.
- **Operation stack:** one column on the handed side (Settings › Appearance ›
  Handedness, right by default): the floating button at its foot, fixed low
  (snackbars, empty folders and bubbles never move it), and above it a bubble
  for each pick waiting to be pasted and each file operation, the newest
  nearest the button; the bubbles keep their place when the button is hidden.
  At most four buttons show, the button's place included, and always the operation under
  way; older bubbles fold into a count on the top one, which lists them on a
  tap (a Paste's row pastes; each row has Cancel). All file operations (copy, move, delete, rename, compact, make compatible, pack, repack) go through
  one queue, one at a time, never in parallel; several items are one operation,
  done one item at a time. A waiting bubble is gray; the running one darkens
  with a progress ring in its action's color. Tap it for a card (what it does,
  which item of how many, how far, Cancel); long-press it to cancel. When it
  ends it goes, with a short message ("Copied 12 items"), or says why it failed.
- **Move** and **Copy** pick the items up: a **Paste** bubble joins the stack,
  its own high-contrast color (inverse surface) and clipboard icon so it never
  passes for the Move button, with a small badge in Move's or Copy's icon and
  colors, and a short hint. Tap it to paste into the folder browsed in Browse,
  long-press it to cancel. Several picks wait side by side. Names already there
  are asked about once for all: **Replace / Keep both / Skip** (Keep both names
  it `Book (2).cbz`; Skip pastes the others); two items of one name keep both.
  A folder is replaced whole, never merged, and the dialog says so. A folder
  picked up takes along what was selected inside it. A pick is pasted once: its
  Paste becomes the operation, the newest in the stack, and only items a move
  failed at or that a Cancel never reached (canceled while waiting too) come back
  as a new Paste, and a canceled move says so; a canceled copy is gone. Names are checked again as each item's turn comes: one taken
  since, or a Replace that would now replace another item than the one chosen,
  keeps both. A queued Delete or Rename acts only on what was chosen: an item gone,
  changed or replaced by its turn is left alone, and the message says so. An item
  that fails leaves the others going, and the message says how many were done;
  a share found unreachable stops the items left on it, with one message. A move
  within one place is a rename; between places (device and share, two shares,
  internal storage and SD card) it copies, checks each file's size and reads it
  back to compare its CRC-32, then deletes what it copied from the source.
  Links (junctions, symbolic links) are neither copied nor followed when
  deleting. Copies are written under a hidden side name and renamed into place
  once complete, so a canceled or failed one never leaves a half-written file;
  what one cut off part way (the app closed) left is put right when its folder
  is next listed. Within one share the server copies itself (SMB server-side
  copy, WebDAV COPY) where it can. Cancel shows while canceling can stop the
  step under way (not during a rename or a WebDAV COPY, which the server makes
  in one request; several items also stop between two). Operations go on when
  the device turns, and in the background (a notification shows the one under
  way and how many wait; Android 13+ asks once to allow notifications, as the
  first operation starts). Favorite
  folders, folder layouts and start folders follow a folder moved or renamed.
  A deleted item's favorites, history and bookmarks go with it, and what is
  cached for its books (facts, network copy, page sizes, seams, previews,
  nested archives), unless an identical copy elsewhere keeps them.
- **Compact** (lossless compaction) rebuilds the selected books (archives on the
  device; several are one operation, one book at a time) as flat `.cbz` files
  of stored entries in natural order, every page as small as it gets without
  changing a pixel:
  - a JPEG becomes its byte-exact JPEG XL transcode, kept once rebuilding the
    JPEG from it gives back the same bytes;
  - a lossless page (PNG of up to 8 bits, BMP, TIFF that decodes exactly, still
    lossless WebP) becomes lossless JPEG XL in the fewest channels that hold it
    (gray, alpha only when used), kept once it decodes back to the same pixels;
    only pages in sRGB, and PNGs with a color profile, read as stored and the
    profile kept as it is (a lossless WebP with one is left alone);
  - a lossless JPEG XL is encoded again at a higher effort, one holding a JPEG
    transcoded again, each checked the same way;
  - a page is replaced only when smaller; lossy pages (lossy WebP, AVIF, HEIF,
    lossy JPEG XL), GIF, PNG of 16 bits and animations are never touched, so a
    book may mix formats, always pixel-perfect and never larger;
  - names stay but for the extension; when two match, or flat names would
    change the reading order, those in folders take the folder's name in front
    (`sub_001.jxl`), and pages their place in the order too should that not
    keep it. The ComicInfo.xml keeps its bare name (the one nearest the top
    when there are several), so readers still find it.
    Other files are copied as they are. So is ComicInfo.xml, unless pages were
    left out or made anew: then its `PageCount`, the `<Page>` entries of pages
    left out, the others' `Image` numbers and the `ImageSize` of pages made
    anew follow, and `ImageWidth`/`ImageHeight` go where a page's pixel size
    changed; every other byte stays as it was. OS litter
    (`__MACOSX/`, `._*`, `Thumbs.db`, `desktop.ini`, `.DS_Store`) and whatever is
    in a dot-folder are left out. A book holding other archives is
    left alone.
  - It asks first, warning: "Pixel-perfect and reversible, but older readers
    may not open JPEG XL pages." **Skip hidden pages** (off each time) leaves the
    pages hidden with Hide this page out; that part can't be reversed.
- **Make compatible** converts a comic into formats every reader opens, and
  reverses Compact losslessly: a JPEG XL holding a JPEG gives back that JPEG
  byte for byte; a lossless one, and an AVIF stored lossless (4:4:4 of 8 bits,
  identity matrix, full range, sRGB), becomes lossless WebP (Android 11+; PNG
  before, for 16-bit pages, for a side over WebP's 16,383 px, and where the WebP
  does not decode back the same), checked pixel for pixel, its color profile
  embedded unless sRGB. Other pages in formats few readers open (lossy JPEG XL,
  which Compact never makes; other AVIF, layered ones too, as their full image;
  HEIF) become very-high-quality WebP (JPEG where a side is over 16,383 px; PNG
  of the decoded pixels when such a page is transparent or too long for JPEG
  too). A TIFF page becomes lossless WebP, checked pixel for pixel (PNG for
  a gray color profile, a side over 16,383 px, and where the WebP does not
  decode back the same; a 16-bit PNG for samples finer than 8 bits hold:
  16-bit, gray of 9-15 bits noted in `sBIT`, palette colors not of 8 bits),
  keeping a gray or RGB color profile;
  one whose colors the reader converts (CMYK, premultiplied alpha) is stored as
  the reader shows it and counted as re-encoded; a JPEG-compressed TIFF stays.
  Lossy re-encoding is the one step that changes pixels: the dialog says so ("Converts the
  comic into legacy formats every reader opens. This may be lossy if no better
  way is found, but aims for minimal visible loss. Comics compacted by Emanata
  convert losslessly."), and the message counts those pages. Other pages are left as
  they are; a page that can't be converted (an animation) stays, and is
  counted and listed.
  - **In place** (shared with Repack as CBZ; off by default, remembered): off,
    the new file goes beside the book (`Book.cbz`, or `Book (compacted).cbz` /
    `Book (compatible).cbz` / `Book (repacked).cbz` when taken); on, it replaces the book once fully
    written and checked (a `.cbr`, `.cb7` or `.cbt` becomes `.cbz`, its old file
    removed). Either way the new file takes the book's favorite, read mark,
    history, bookmarks, hidden pages and own settings (pages renumbered where
    hidden ones were left out); its file name charset is dropped, the new file
    naming its pages in UTF-8. Page sizes, seams, pages seen and previews
    follow each page that came out byte for byte the same (same size and
    CRC-32, known only for zip books); the book's facts (reading direction
    detected, slices, cover) only when every page did, in the same order.
    The rest is read again; a book whose file stays, or that has a copy
    elsewhere, keeps its own.
  - Each file read is checked against the CRC-32 its archive stores (zip; RAR
    and 7z check their own), and every entry of the new file is read back and
    checked against its CRC-32 before it takes its place; a book left as it was
    (nothing smaller, nothing to convert, or holding other archives) is said so.
    The message gives the bytes saved and counts the pages re-encoded; the
    list of pages not converted follows, also when another book failed or the
    run was canceled.
    The new file keeps the book's modification time.
  - Pages convert on up to half the cores (at most four) at background
    priority, fewer as the device warms up or saves power, and only as many at
    once as half the app's memory holds by their size decoded; pages over 64 MB
    are copied as they are (counted as not converted when Make compatible had
    to convert them). Each passes through the app's cache: the files
    unpacked need room there and again for the new file (twice for Make
    compatible), and the run stops before free space drops under 256 MB.
  - A book open in the reader is left out (in use). Should the app stop between
    the new file taking the book's place and the book's data following it, the
    data follows when the app starts again; a new file left half-written in the
    book's folder (`.Book.cbz.<n>.part`) is removed by a later run.
  - JPEG XL: libjxl as jxl-coder ships it (`libjxl.so`), through our own JNI
    binding (`jxl_jni.c`), compiled against the headers of the same release
    (pinned with its SHA-256), and used only when `libjxl.so` reports that
    release; no second copy of libjxl in the APK. Efforts:
    JPEG transcode and lossless 7, recompressing files already JPEG XL 9.
- **Repack as CBZ** copies every page and file of a CBR, CB7 or CBT as it is
  into a flat `.cbz` of stored entries (the Compact rules for names, litter
  and ComicInfo.xml; nothing converted), every entry checked by its CRC-32.
  Solid RAR and 7z archives, told from their headers, unpack every
  page before the one asked for, so they are slow to jump around in and never
  read for seam checks: with **Suggest repacking solid archives** (Settings →
  Library, on by default), opening one on the device offers **Repack as CBZ**
  (with In place) or **Not now**, kept for that book by its Book ID. Repacking
  from there closes the reader; the operation shows in the library.
- Every Convert action's dialog (and the reader's repack offer) says how long it takes with the app open and, when that reads otherwise, with it away ("Takes about 12 min, about 42 min with the app away"); while it runs, its bubble's card, its description and its notification show the time left ("About 5 min left") at the pace of the moment. The estimate comes from speeds measured on this device with the app open and kept in a small file that is not backed up: seconds of wall time per page by action, page format (by name; lossy WebP and JPEG XL holding a JPEG told apart by the first bytes of a few pages) and size class (under 1 MB, under 4 MB, larger), pages converting side by side each charged its share; bytes a second read by location (device or each share, seeded by the share's measured read speed) and archive kind; bytes a second written by location and action, and bytes written per byte of book; and each action's time per book beyond those. Work done with the app away counts only as how many times slower it ran (3.5 before any is measured: the system clocks the cores down for an app not in front). Each figure is learned from real jobs, only the most recent counting, and blends with its seed (calibration's decode timings scale the defaults) until enough is measured. Nothing is decoded to estimate: every book's mark is read (its archive's end only; books past 8 s count as done as often as those read), books are listed (sizes, page names) for up to 1.5 s, and books past that count as holding pages like those listed. While a job runs, the time left blends its plan with how fast the job has gone against it since the plan was made or the app last came or went, the job's own speed counting more as it gets further.
- Compact, Make compatible, Repack as CBZ, Pack and Pack compacted mark their
  new file with one block at the end of its ZIP archive comment: the file's
  history as a chain, oldest first, and one hash, e.g.
  `[i: OtherTool:compact-max:v2, Emanata:compatible:v1 | 9f86d081884c7d65]`.
  Entries are `Tool:action:vN` (tool and action letters, digits, `.`, `_`,
  `-`), separated by commas, `|` before the hash; spaces or tabs may stand
  around every separator and inside the brackets. Emanata's actions:
  `compact` (`compact-partial` when hidden pages were skipped), `compatible`,
  `repack`, `pack` (Pack compacted writes `pack` then `compact`); a version
  per action, raised when its output would improve, so books made by an older
  version are offered it again. The hash is the XXH3-64 of the central
  directory in 16 hex digits (read in either case), which changes with any
  entry; the directory is located by where it ends (so data before the
  archive moves nothing, ZIP64 included), and one over 32 MB is not hashed.
  A rewrite keeps the comment's human text as is (blocks removed, each with
  one line break next to it), appends its entries to the chain (never one the
  same as the last), merges several blocks into one in order, replaces the
  hash, and puts the block on its own last line; when the
  comment would pass 65,535 bytes the oldest entries go first, and no block is
  written when even the newest can't fit or the directory can't be located.
  A chain counts only while its hash matches (a stale one is history only);
  an action is done when its entry is there and no later entry changes pages
  (`embed`, `metadata` and `tag` don't; any other does). A current one
  disables the same operation ("Already compacted by Emanata") while the
  reverse stays offered, and a folder's books already done are left as they
  are; any tool's `compact` or `compact-*` counts as compacted. Reading it
  takes only the file's tail (the end record and central directory).
- **Pack** turns the selected folders of loose images (on the device) into
  books: each becomes `<folder name>.cbz` beside it, stored entries in natural
  order, its images as they are (**Pack**) or each made smaller losslessly by
  the Compact rules, extensions changed and nothing else (**Pack compacted**,
  which warns as Compact does). A `ComicInfo.xml` beside the images goes into
  the book too. A folder holding anything else (OS litter aside: `Thumbs.db`,
  `desktop.ini`, `.DS_Store`, `._*`, `.nomedia`, `__MACOSX/`) or another folder
  can't be packed: the items show off, saying why. Unusual files (dot-files,
  dot-folders, empty files) are never packed silently: one question for all
  the folders, listing them, "Pack these unusual files too?": Yes packs them
  as files (dot-folders under their own paths), never as pages; No leaves them
  out, and they are deleted with the folder; Cancel packs nothing. A `.cbz` of
  that name already there asks, as Paste does: Replace, Keep both or Skip; one
  that turns up while packing makes it keep both, as the message then says.
  Every entry is read back and checked against its CRC-32 before the new file
  takes its name; only then does the folder take its data along and go (its
  files, still as they were, its unusual files and its litter). One queued operation, a folder at a time;
  canceled, the folder stays as it was. The new book takes over the folder's
  favorite (or an image's), its layout (kept as the book's own: "This folder"
  in the reader then keeps it for the book) and its answer to reading tall
  pages as a strip; it is read when every image was, resumes at the image read
  last, and has the images' bookmarks and hidden images on their pages, and the
  color adjustments of the image read last.
- **Book ID:** everything kept for a book (favorite, read mark, history,
  bookmarks, hidden pages, its own settings and color adjustments, cover, page
  previews, sizes and seams, facts, network copy) is kept by an ID made from its
  contents: XXH3-64 of its size, first 32 KB and last 32 KB (all of it under
  64 KB). It follows the book moved, renamed or copied anywhere, inside the app
  or not, even to another device, and identical files share it; a file replaced
  by another at the same path does not inherit it. An index of path, size and
  modification time keeps each file's ID, so a file seen before is never read
  again for it; on a share both ends of a book are asked for at once, and
  opening it next starts from them. Listings find the IDs of unseen books in
  the background, except loose images and on shares whose covers are not made;
  a share that sends files only whole is never read for them: a book there
  gets its ID from its local copy once fetched. Lists show each book where it
  was last seen, and backups carry the IDs with those paths.
- **Re-encoded copies:** each book opened keeps a likeness: its ComicInfo.xml
  without `<Pages>` and `PageCount`, plus its page count, when ComicInfo names
  the book (series and number, or a title), else its page names without
  extensions, page count and file name without extension. A book opened for the first time that is
  like a book with data kept asks once, naming that book, whether to carry its
  favorite, read mark, history, bookmarks, hidden pages and settings over;
  what is kept by page follows the page of the same name, else of the same
  place. Never automatic. Backups carry the likeness of each book with data
  kept, so a copy still matches after a restore.
- **Forget missing books** (Settings → Your data) scans every location for the
  books your library keeps data for, with progress and Cancel; it walks
  archives and PDFs, known files cost no reads, and an unseen file is read only
  when its size is a missing book's (several at once). Loose images, books
  opened from outside every location and books of unknown size are looked for
  where they were. A book found elsewhere notes where. Books found nowhere are
  listed for review before anything is forgotten. Books last seen in a location
  not reachable now (a share offline, storage not mounted, a listing that
  failed) are kept and the location named; then the others are listed
  unticked, as they may have moved there. Also unticked: a book whose path
  holds another file now, and one whose place is not known.
