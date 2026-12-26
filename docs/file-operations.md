# File operations

Selecting, sharing, moving, copying, converting and packing books, and what the app keeps per book.

## Selection

Long-press an item in Browse, Favorites, History or Bookmarks to select it. Its row is tinted; there are no check boxes.

- While selecting, a tap selects or lets go of an item instead of opening it.
- Letting go of the last one, **X** or Back leaves selection.
- The toolbar gives way to **n selected** with their total size (when every size is known) and **Select all**.
- After the device is turned during a [subfolder search](library.md#search), the actions stay off until everything selected is found again.

### Action bar

A floating bar sits at the bottom center. Its icons are in the theme's primary color, their names in gray. The order is fixed:

**Move**, **Copy**, **Delete**, **Share**, **Rename**, **Favorite**, **⋮**

- The buttons widen to fit their names. On a narrow screen they narrow and the names shrink, then take two lines; one with a word still too long leaves them all out.
- **Rename** stays in place, grayed, with more than one selected.
- **Favorite** adds them all, or removes them all when each already is one.
- Bookmarks offer no Move, Copy or Rename, and their Delete is **Remove** (the bookmarks, never the books).

### The ⋮ menu

**⋮** lists only what applies to the selection.

| Action | Applies to |
| --- | --- |
| Continue reading | One folder: its book in progress, else the next unread |
| Mark as read, Mark as unread | Books |
| [Drop…, Undrop](library.md#drop) | Books |
| Mark all as read / unread | Folders |
| Set as startup folder | One folder |
| Show in folder | Except from that folder itself |
| Book info | One book, without opening it |
| Search… | One book or folder: its query, editable, searched in Files or on an enabled search site |
| Filename charset | One book, advanced |
| **Convert ›** | A submenu holding every action that writes a book anew; a lone one shows as itself |
| Remove from history, Remove bookmark | In their own tab |
| Peek | Off by default |

Settings → **Selection menu (⋮)** shows, hides and reorders them like the toolbar buttons.

### Search…

- The query: a folder's name; a book's ComicInfo series and number, else its file name up to the first year in parentheses (`(19xx)`, `(20xx)`), else (no year, or nothing before it) its name without the extension and tags in parentheses. Tags in square brackets or braces go either way; underscores read as spaces.
- A book's ComicInfo is read as the menu opens (on a share only where the network settings allow) and replaces the file name's query unless you typed in it.
- On a site that [lists series only](settings.md#search-sites), a book is searched without its number, and the site's row says so ("Searches for …"):
  - With a ComicInfo series, by that series alone. Else by the file name's query without everything in parentheses at its end (its year, but also a subtitle: "Example Tales (Subtitle) (2019)") and without the issue, chapter or volume number then at its end, with the word or sign that marks it ("Example Tales 003", "Example Tales v02 #5", "Example Tales Chapter 12", "Example Tales Vols. 1-6", "Example Tales 1 - 6", "Example Tales 12.5").
  - A number that may be part of the title stays: a year from 1900 on, one that is the whole name or stands elsewhere than at the end, one before the book's own number unless marked ("Example 007 #3" is searched as "Example 007"), "No. 6", "Part 2", "3 of 4", "20th", "3D", "2.0".
  - The name can't tell everything: a title's own number at its very end goes too ("Example 13", "Example 1602"), as does a marking word that is part of the title ("The Last Chapter 3"). Type the title in the field then.
  - Once you type in the field, every site gets exactly what it shows. A folder's name is never shortened.
- **Files** puts the query in the library's search field and searches at once ([matching](library.md#search): the book's words find it though tags and underscores were dropped), also with the Search button hidden.
- A site opens its results as **Open search results in** says ([Settings](settings.md#search-sites)).

### The Convert submenu

| Action | Applies to | Shown off, saying why |
| --- | --- | --- |
| **Pack**, **Pack compacted** | Folders on the device and [on shares](#folders-on-shares) | Unless each folder holds images only; also when books are selected too |
| **Losslessly compact**, **Make compatible** | Books on the device and [on shares](#books-on-shares) | Where nothing selected on the device can be written, or where each book's mark says it had that done already |
| **[Upscale](#upscale)** | Books and folders on the device | Where nothing selected can be written, or where each book's mark says it was upscaled already |
| **Repack as CBZ** | CBR, CB7 and CBT books, likewise | Where nothing selected on the device can be written |
| **Embed metadata** | Books on the device and [on shares](#embed-metadata-in-place) | Where nothing selected can be written |

- For Losslessly compact, Make compatible, Upscale, Repack as CBZ and Embed metadata, a folder gives every book inside it and its subfolders. A folder its share does not list, or not whole, is named and left out.
- A selected folder that Pack would take (images only) is [upscaled itself](#folders-of-images). Folders of images deeper inside are not.
- A share's marks are read for at most 2 seconds, and only where reading books on shares to find duplicates is not skipped ([Locations](locations.md#skip-on-metered-connections)); unread, the action stays on.
- None of them waits for a charger.

### Floating button

What the floating button does depends on the selection:

| Selection | Button | Color (theme role) |
| --- | --- | --- |
| Nothing | The grid/list button (if shown) | Primary container |
| One item | **Open** (continues a book, enters a folder) | Secondary container |
| Several items | **Move** | Tertiary container |

- Settings → **Button with one / several items selected** picks another action or none.
- Each action has its own icon and color from the theme's roles. Besides those above: Copy is secondary, Delete is error container.
- Settings → **Grid/list button tap** makes its tap any view ring action instead. The button then shows that action's icon, grayed at its end. Folders first and Sections toggle the layout outside their tab.
- Without the button, its settings are grayed.

### Several items

- Several items are one operation, done one item at a time.
- Move and Copy pick them all up at once, from the device and shares alike.
- Delete asks once for all.
- Share sends them all in one share action.

### Device and shares

File operations work on the device and on shares: SMB through smbj, WebDAV through MKCOL/PUT/MOVE/COPY/DELETE.

## View ring

A long press on the grid/list button opens a quarter ring of sections around it, toward the screen's inside (mirrored when left-handed). The sections show icons only; one hint above the ring names the option under your finger and what letting go does, as "Comfortable→**Dense**".

### Options

| Option | A tap | Shown |
| --- | --- | --- |
| Smaller, Larger | Grid columns; list density. At the end it is gray, hints the size alone and does nothing | By default |
| Details | Hidden, Comfortable, Dense in turn | By default |
| Sort | Flips the first level's direction; holding it opens the Sort popup. Its arrow points up in the usual order, down when reversed | By default |
| Folders first | On or off; filled when on, outlined when off | By default, Browse only |
| Sections | On or off; filled when on, outlined when off | By default, Favorites only |
| Layout | Grid or list | On request |
| Title display | Each choice in turn | On request |

Settings → **View ring options** picks them and their order, 3 to 6 in each tab. Folders first and Sections count only in their own tab.

### Using it

Tap:

- Pressing a section shows its hint, letting go does it. The new value then shows for 1.5 seconds, and the ring stays open.
- Sliding off cancels. Sliding on to another section takes that one.
- Holding Sort for 0.6 seconds, or as long as the system's own touch and hold where that is set longer, opens the Sort popup.
- The X in the button's place, a tap outside or Back closes the ring.

Or keep the finger down after the long press and drag:

- The section the finger points toward lights up with its hint, at any distance, with a tick for each new one.
- Lifting there applies it and closes the ring.
- Lifting back on the X, or on a gray section, only closes it.
- Resting on Sort opens the Sort popup.

With a keyboard, Tab and the arrows move along the sections, and Enter does what a tap does. The hint follows.

TalkBack finds each section as a button that says its setting, value and what a tap makes it, in full words.

### Size

The ring grows with the window's smaller side: its usual size up to 600 dp, as on phones, then in proportion, up to 1.5 times from 900 dp, as on a large tablet. Its icons and gaps grow with it; the button and the hint's text do not. Where the hint would not fit beside it, it stays smaller.

### The hint

- It keeps one place, above the ring at the edge your hand is at, and one width, whichever section you touch.
- It moves up ahead of a finger dragged toward it, as far as the top of the screen.
- In a window too low for that, as on a phone on its side, it stands beside the ring.
- Long values take a shorter form ("Dir. LTR→RTL") or a second line.
- Where large text does not fit, the text shrinks, down to its normal size. In very small windows the ring shrinks too.

### Colors

- The sections run from the theme's primary container to its secondary container. The lit one and its hint take the primary color.
- Icons and text keep a contrast of at least 4.5:1 in every theme; only the icon of a gray section is fainter.

## Share

**Share** asks what to send. Each choice is a check box followed by what it sends:

- the title,
- the cover: the page set as thumbnail, else the first not hidden,
- the file, with its type icon, name and size.

Title and cover are checked at first, then the last choice. A folder sends its title and cover.

### What the share sheet gets

- One intent: the title as text, the cover as a PNG, and the file in place through the app's own content provider, which other apps read only when granted.
- Titles sent with a cover or file are also copied to the clipboard, one per line ("Titles copied; paste them into your message"), as many apps drop the text beside an image.

### Several items

Several items share at once: their titles one per line, their covers and the books' files.

- Covers are made one at a time, only once Share is tapped.
- They are counted as they are made, and Cancel stops them.
- A cover that cannot be made is left out.

### How files are served

- A share's book is never downloaded or copied first. The app picked reads it on demand through a proxy file descriptor, any size.
- While it may still read, a Sharing… notification (with Stop) keeps the app running; tapping it opens the library. It goes once no shared file was read for 2 minutes.
- Links stay valid for the books of the 20 latest shares (all books of one share together), for a week after a book was last shared, and while a file on a network share is open.
- Removing a network share ends the links to its books at once.

Books other apps send or open with this app are taken in every type it shares them as.

## Operation stack

The stack is one column on the handed side (Settings › Appearance › Handedness, right by default).

- The floating button is at its foot, fixed low. Snackbars, empty folders and bubbles never move it.
- Above it sits a bubble for each pick waiting to be pasted and each file operation, the newest nearest the button.
- The bubbles keep their place when the button is hidden.
- At most four buttons show, the button's place included, and always the operation under way.
- Older bubbles fold into a count on the top one. A tap on it lists them: a Paste's row pastes, and each row has Cancel.

### One queue

All file operations (copy, move, delete, rename, compact, make compatible, pack, repack, embed metadata, upscale), downloads of online catalogs' books included, go through one queue, one at a time, never in parallel. Several items are one operation, done one item at a time.

### Bubbles

- A waiting bubble is gray.
- The running one darkens, with a progress ring in its action's color.
- Tap it for a card: what it does, which item of how many, how far, Cancel.
- An operation that waits by itself says why there, in its description and in its notification, in place of the time left (`FileWork.Pause`). It goes on by itself.
- Long-press it to cancel.
- When the operation ends the bubble goes, with a short message ("Copied 12 items"), or says why it failed.

## Move and Copy

**Move** and **Copy** pick the items up, and a **Paste** bubble joins the stack.

- The bubble has its own high-contrast color (inverse surface) and a clipboard icon, so it never passes for the Move button.
- It carries a small badge in Move's or Copy's icon and colors, and a short hint.
- Tap it to paste into the folder browsed in Browse. Long-press it to cancel.
- Several picks wait side by side.
- A folder picked up takes along what was selected inside it.

### Names already there

Names already in the target folder are asked about once for all: **Replace / Keep both / Skip**.

- Keep both names the new item `Book (2).cbz`, and one with a year `Book (2016) (2).cbz`.
- Skip pastes the others.
- Two items of one name keep both.
- A folder is replaced whole, never merged, and the dialog says so.
- An item that is what it would replace, or is inside it, reached through another location (a share, and a share of one of its folders), is left alone, and the message says so.
- A folder can't be pasted into itself. Through another location that shows only once the copy reaches the folder pasted into; what was copied by then is deleted.

Names are checked again as each item's turn comes. A name taken since, or a Replace that would now replace another item than the one chosen, keeps both.

### Metered connections

A paste to or from a share on a metered connection follows **Actions I start on metered connections** (Settings → Network, see [Locations](locations.md#actions-i-start-on-metered-connections)):

- **Block**, or **None** in **Background network use on metered connections**: nothing is pasted, a message says why, and the pick stays.
- **Ask**: when what crosses the connection weighs more than **Large book size**, it asks first (**Paste anyway** / Cancel; Cancel keeps the pick). A move or copy within one share counts nothing.
- **Allow**: it pastes.

The same is asked of the connection again at each item's turn, for downloads and Convert too. Where it turned metered since the tap, items to or from a share stop: under Block, or under Ask when what is left weighs more than **Large book size** and you were not asked before. The message says so; what a move did not reach comes back as a Paste.

Folders from other apps are left to their app.

### Pasting once

A pick is pasted once: its Paste becomes the operation, the newest in the stack.

- Only items a move failed at, or that a Cancel never reached (canceled while waiting too), come back as a new Paste.
- A canceled move says so.
- A canceled copy is gone.

### Failures

- An item that fails leaves the others going, and the message says how many were done. One too long for a passing note stays in a dialog, also when the device is turned.
- A share found unreachable stops the items left on it, with one message.
- Android 8 to 10 let apps only read SD cards: a change there fails, and the message says the location is read-only. Copying from a card works.
- A queued Delete or Rename acts only on what was chosen. An item gone, changed or replaced by its turn is left alone, and the message says so. A folder is renamed whatever it holds by then, and deleted when it only lost some of its files and folders by then: moved out or deleted by an operation before, say.
- A queued Delete also leaves alone what an operation before it failed to copy, move, convert or pack, or was canceled at: the original may be all there is. The message says that the operation before it didn't finish. What a conversion before it found nothing to do at stays too, and the message says that; for a folder, only when nothing in it was converted or changed, else that it changed. Asked again after that, it deletes.
- A book open in the reader, or a folder holding one, is not moved, renamed, deleted or replaced: "Open in the reader; close it first". A move comes back as a Paste. Storage that ignores case counts: `book.cbz` open is not replaced by `Book.cbz`.
- One opened only while it is copied is waited for once all is copied: "Waiting for the book to close".
- A folder deleted only in part, as when one file in it can't be, forgets the books that went.
- An item picked up and gone by the time it is pasted fails alone; the rest are pasted.

### How items are moved and copied

- A move within one place is a rename.
- A move between places (device and share, two shares, internal storage and SD card) runs in steps:
  1. It copies.
  2. It checks each file's size and reads it back to compare its CRC-32. A file that changed at its source while it was read fails the move; the original stays.
  3. It deletes what it copied from the source, each file only while its size and time are as they were. One changed since stays, with the folder it is in, and the message names it.
- A folder copied to the device keeps its date, as its files do.
- A plain copy checks each file's size, and fails when the file changed while it was copied, also when the server copies it itself. Files under 8 MB in a share's folder are checked together, by listing the folder once more after they are copied; other files one by one. Where a server tells no times, only a changed size tells. An online book is not looked at again.
- A file written to an SMB share counts as copied once the server was asked to store it on its disk, so a power cut there does not lose what a move then deletes. WebDAV has no such request.
- Links (junctions, symbolic links) are neither copied nor followed when deleting. Files a Windows server deduplicated, compressed or moved to slower storage or a cloud are no links. A WebDAV server deletes a folder by itself: whether it follows links inside is up to it.
- A WebDAV server may list something in a folder but tell nothing of it, as of a file it can't read. So may another app, or it gives two items one name.
  - Copy copies the rest, and the message names what is missing: "Copied; the others failed: 002.cbz couldn't be read". A Delete queued behind the copy leaves the original.
  - Move, Pack and a Copy that would replace another folder refuse the folder. The message names the item, and nothing is copied. So does a Copy with nothing else to copy.
- A folder whose listing was cut short, or holds an item without a name, is refused by all of them: nobody can say what is missing.
- Copies are written under a hidden side name and renamed into place once complete, so a canceled or failed one never leaves a half-written file.
- A name the share cannot hold, the item's or of anything in a folder, is refused before anything is made there: on SMB one with `\ / : * ? " < > |`, or a dot or space at the end.
- The name of a new `.cbz`, or of an item kept as well (Keep both), is cut short before its ending where it would be too long for storage.
- A name too long for the side name to fit is cut short in it. Should the app stop while such an item is set aside for another, it comes back under the cut name.
- Changing only the case of a name renames the item twice. Should the app stop in between, the item comes back under its old name when its folder is next listed, or beside an item that took that name (on a share, a day later).
- What a copy cut off part way (the app closed) left behind is put right when its folder is next listed. On a share, another device may still be writing the copy, so it is deleted only once a day old.
- Within one share the server copies itself (SMB server-side copy, WebDAV COPY) where it can.

### Cancel and background work

- Cancel shows while canceling can stop the step under way. It does not show during a rename or a WebDAV COPY, which the server makes in one request.
- Several items also stop between two.
- Operations go on when the device turns, and in the background. A notification shows the one under way and how many wait. Tapping it opens the library, closing the book or screen over it.
- An operation that ends while neither the library nor a catalog shows leaves a notification saying which it was and what it did, or why it failed (`OutcomeNotices`). It goes once the library tells the same, several at once in one dialog. Should Android end the app before that, the next opening tells it. A canceled one leaves none.
- The queue ends with the app. Only [Upscale](#stopping-and-going-on) goes on when it opens again.
- On a lock screen set to hide private content, both say what runs, how far it is or that it ended, without names.
- Android 13+ asks once to allow notifications, at the first operation or Share.

### What follows an item

- Favorite folders, folder layouts and locations' Locations follow a folder moved or renamed. What was kept for a folder of the new name, gone since, goes. Should the app stop, or a share go, just as the folder moved, they follow when the app starts again, or a folder of the share is next listed (`MoveJournal`).
- Favorites, history and bookmarks follow a moved book to its copy, also when a new version of it was left at its source. Where a move could not delete some originals, those of the books it did delete follow.
- A deleted item's favorites, history and bookmarks go with it, unless an identical copy the app knows of elsewhere keeps them. It knows the copies it made and those in folders it listed, but none on a share removed from the app.
- So does what is cached for its books (facts, network copy, page sizes, seams, previews, nested archives), unless such a copy keeps them.
- A replaced item's go the same way, but books that are in the new one too keep theirs.

## Compact

**Compact** (lossless compaction) rebuilds the selected books as flat `.cbz` files of stored entries in natural order, every page as small as it gets without changing a pixel.

- It works on archives on the device and [on shares](#books-on-shares).
- Several books are one operation, one book at a time.
- A book holding other archives is left alone.

### Pages

| Page | Becomes | Kept once |
| --- | --- | --- |
| JPEG | Its byte-exact JPEG XL transcode | Rebuilding the JPEG from it gives back the same bytes |
| Lossless page: PNG of up to 8 bits, BMP, TIFF that decodes exactly, still lossless WebP | Lossless JPEG XL in the fewest channels that hold it (gray; alpha only when used) | It decodes back to the same pixels |
| Lossless JPEG XL | The same, encoded again at a higher effort | Checked the same way |
| JPEG XL holding a JPEG | The JPEG, transcoded again | Checked the same way |

- Of the lossless pages, only those in sRGB are converted, and PNGs with a color profile: these are read as stored and the profile kept as it is. A lossless WebP with a color profile, or turned by its EXIF data, is left alone.
- A page is replaced only when smaller.
- A page over 40 megapixels stays: the reader refuses JPEG XL that large, but shows the JPEG or PNG.
- A page cut short or damaged stays, so it can still be told and replaced.
- Lossy pages (lossy WebP, AVIF, HEIF, lossy JPEG XL), GIF, PNG of 16 bits and animations are never touched.
- So a book may mix formats, always pixel-perfect and never larger.

### Names

- Names stay but for the extension.
- When two match, or flat names would change the reading order, those in folders take the folder's name in front (`sub_001.jxl`), hidden files after their dot (`.sub_cover.jpg`).
- Pages take their place in the order in front too, should that not keep the order.
- The ComicInfo.xml keeps its bare name (the one nearest the top when there are several), so reader apps still find it. So does ComicRack CE's `ComicBook.xml`.

### Other files

- Other files are copied as they are.
- The ComicInfo.xml is brought in line with the new pages and written last, named `ComicInfo.xml`. Only these change; every other element, comment and space stays as it was:
  - its `PageCount`,
  - its `<Pages>`: one `<Page>` per page, `Image` counting from 0, `Key` (the entry name), `ImageSize`, `ImageWidth`/`ImageHeight` where known and `DoublePage="true"` for a wide page. Other attributes (`Type`, `Bookmark` and the like) stay with their page, found by `Key` where it names one page, else by place.
- A ComicInfo.xml in another encoding is converted to UTF-8.
- One that can't be read (not well-formed, with a document type, or over 4 MB) is copied as it is, and the result says so.
- ComicBookInfo (JSON some taggers keep in a ZIP's comment) moves into the ComicInfo.xml, made when there is none: it fills only fields the file has no value for, and leaves the comment. Other comment text stays.
- OS litter (`__MACOSX/`, `@eaDir/` with Synology's thumbnails, `._*`, `Thumbs.db`, `desktop.ini`, `.DS_Store`) and whatever is in a dot-folder are left out. A book that would be left without a page stays as it is.

### The dialog

- It asks first, warning: "Pixel-perfect and reversible, but older reader apps may not open JPEG XL pages".
- **Skip hidden pages** (off each time) leaves out the pages hidden with Hide this page. That part can't be reversed.
- **Embed metadata** and **Review…**: see [Embed metadata](#embed-metadata).

## Make compatible

**Make compatible** converts a book's pages to formats every reader app opens, and reverses Compact losslessly.

### Lossless conversions

| Page | Becomes |
| --- | --- |
| JPEG XL holding a JPEG | That JPEG, byte for byte |
| Lossless JPEG XL | Lossless WebP |
| AVIF stored lossless (4:4:4 of 8 bits, identity matrix, full range, sRGB) | Lossless WebP |
| TIFF | Lossless WebP (see below) |
| JPEG 2000 of the reversible 5/3 wavelet | Lossless WebP (see below) |

For a lossless JPEG XL and a lossless AVIF, the result is checked pixel for pixel, and its color profile is embedded unless sRGB. Lossless WebP needs Android 11+. The page becomes PNG instead:

- before Android 11,
- for a gray color profile, which Android ignores in a WebP,
- for 16-bit pages,
- for a side over WebP's 16,383 px,
- where the WebP does not decode back the same.

### TIFF pages

A TIFF page becomes lossless WebP, checked pixel for pixel, keeping a gray or RGB color profile.

- It becomes PNG instead for a gray color profile, for a side over 16,383 px, and where the WebP does not decode back the same.
- It becomes a 16-bit PNG for samples finer than 8 bits hold: 16-bit, gray of 9-15 bits (noted in `sBIT`), palette colors not of 8 bits.
- One whose colors the reader converts (CMYK, premultiplied alpha) is stored as the reader shows it and counted as re-encoded.
- A JPEG-compressed TIFF stays.
- One of several pages, one with an Orientation tag that turns it, and one that does not decode whole stay, and are counted and listed.

### JPEG 2000 pages

The wavelet named in the codestream's main header decides:

- Reversible 5/3: lossless WebP of the decoded pixels, checked pixel for pixel; PNG instead before Android 11, for a side over 16,383 px, and where the WebP does not decode back the same.
- Irreversible 9/7 (any component): very-high-quality WebP, as other lossy pages below.
- Samples over 8 bits are cut to 8 by the decoder, so such a page is counted as re-encoded.
- A color profile stays with the pixels of a 5/3 page, embedded in the WebP unless it is sRGB's; with a gray one the page becomes PNG. A 9/7 page is converted to sRGB; where Android can't apply the profile, the page stays, and is counted and listed.
- CMYK and Lab pages become sRGB, whatever their wavelet, and are counted as re-encoded.
- A page whose color profile can't be used (damaged, over 4 MB, or for other samples than the image's) stays, and is counted and listed. So does a color page whose first three components differ in depth, which the decoder shows as gray, and a page with a CMYK profile and a fifth component, such as transparency, which is shown without it.
- A page that does not decode whole (no decoder on the device, under 8 bits per sample, too large for memory) stays, and is counted and listed. So does one the reader shows without its transparency, or not at all, for its components' resolutions ([formats](formats.md#jpeg-2000)).

### Lossy conversions

Other pages in formats few reader apps open become very-high-quality WebP:

- lossy JPEG XL, which Compact never makes,
- other AVIF, layered ones too, as their full image,
- HEIF,
- JPEG 2000 of the 9/7 wavelet.

Such a page becomes JPEG where a side is over 16,383 px, and PNG of the decoded pixels when it is transparent or too long for JPEG too.

A page of any of these formats over 210 megapixels stays, and is counted and listed, but a JPEG held in JPEG XL.

Lossy re-encoding is the one step that changes pixels. The dialog says so, and the message counts those pages:

> Converts pages to older formats every reader app opens. Where that can't be lossless, quality stays very high. Books compacted by Emanata convert losslessly.

### Pages left alone

- Other pages are left as they are.
- A page that can't be converted (an animation) stays, and is counted and listed.

## Repack as CBZ

**Repack as CBZ** copies every page and file of a CBR, CB7 or CBT as it is into a flat `.cbz` of stored entries.

- Names, litter and ComicInfo.xml follow the Compact rules. Nothing is converted.
- Every entry is checked by its CRC-32.

### Solid archives

Solid RAR and 7z archives, told from their headers, unpack every page before the one asked for. So they are slow to jump around in and never read for seam checks.

- With **Suggest repacking solid archives** (Settings → Library, advanced, on by default), opening one on the device offers **Repack as CBZ** (with In place and Embed metadata), **Not now** or **Never suggest again**.
- Not now is kept for that book by its Book ID. Never suggest again turns the setting off.
- Repacking from there closes the reader; the operation shows in the library.

## Pack

**Pack** turns the selected folders of loose images into books. Each becomes `<folder name>.cbz` beside it, stored entries in natural order. For folders on a share, see [Folders on shares](#folders-on-shares).

- **Pack** stores the images as they are.
- **Pack compacted** makes each smaller losslessly by the Compact rules, extensions changed and nothing else. It warns as Compact does.
- A `ComicInfo.xml` beside the images goes into the book too, in line with its pages (as Compact does). ComicRack CE's `ComicBook.xml` goes in as it is.
- It is one queued operation, a folder at a time. Canceled, the folder stays as it was.

### Folders that can't be packed

A folder holding anything else, or another folder, can't be packed: the items show off, saying why. OS litter does not count: `Thumbs.db`, `desktop.ini`, `.DS_Store`, `._*`, `.nomedia`, `__MACOSX/`, `@eaDir/`.

### Unusual files

Unusual files (dot-files, dot-folders, empty files) are never packed silently. One question for all the folders lists them: "Pack these unusual files too?"

| Answer | Result |
| --- | --- |
| Pack them | Packs them as files (dot-folders under their own paths), never as pages |
| Leave them out | Leaves them out, and they are deleted with the folder |
| Cancel | Packs nothing |

### A book of that name already there

- A `.cbz` of that name already there asks, as Paste does: Replace, Keep both or Skip.
- One that turns up while packing makes it keep both, as the message then says.

### Checks, and what happens to the folder

1. Every entry is read back and checked against its CRC-32.
2. The new file takes its name.
3. Only then does the folder take its data along and go: its files (still as they were), its unusual files and its litter. Where that data can't be stored, as with no space left, the folder stays, and the message says so.

### Folders on shares

Pack and Pack compacted fetch a folder's files from its share, pack them on the device, and put the CBZ where **Write back to share** says ([Books on shares](#books-on-shares)).

| Write back to share | The CBZ | The folder |
| --- | --- | --- |
| Off | In the [Output location](locations.md#output-location)'s **Converted** folder on the device | Stays as it is, with everything kept for it; the CBZ takes a copy of that. Its unusual files are not asked about, nor packed |
| On | Beside the folder | Goes, as on the device |

- Written back, whether the share takes a new file and lets files be deleted is known before anything is fetched.
- The folder is listed again once its files are here. Changed meanwhile, it is left alone.
- The CBZ is uploaded, read back and compared before it gets its name. Only then does the folder go, file by file, each only while its size and time are as they were when it was read, then each folder once empty. OS litter goes too.
- A folder that holds other files by then stays whole. One the share stops deleting part way keeps the rest. The message names either and says that what's left is still there; the CBZ is complete.
- With Replace, the CBZ there is read once before the upload: its bytes tell it where a server gives renamed files a new time. This read doesn't count toward what is asked about on a metered connection.
- A CBZ that can't be written back goes to the Converted folder. The folder on the share and everything kept for it stay as they were.
- A folder in which the share or app lists something but tells nothing of it, or that did not come whole, is not packed. The message names it.
- On SMB, a folder that is a link is not packed and written back, nor one with a linked folder in it. A linked folder inside a dot-folder is left out and keeps the folder. A linked image is packed, and only the link goes. A WebDAV server does not tell links.
- Should the app stop while the folder goes, the CBZ is there and the rest of the folder stays.

### What the new book takes over

- The folder's favorite, or an image's.
- The folder's layout, kept as the book's own: "This folder" in the reader then keeps it for the book.
- The folder's answer to reading tall pages as a strip.
- The folder's image processing choices: its default chain and its own models.
- Read state: it is read when every image was, and resumes at the image read last.
- The images' bookmarks and hidden images, on their pages.
- The color adjustments of the image read last.

The same images packed again make the same book, which may have data of its own by then, even after its CBZ was deleted. Both are joined: marks, bookmarks and hidden pages of both, and the progress further on.
- Where the folder stays, the book's own settings come first, and its own bookmark where both have one on a page.
- Where the folder goes, the folder's settings come first, and the notes of bookmarks on one page are joined.

## Upscale

**Upscale** (selection ⋮ → **Convert ›**) runs every page of a book on the device through models and writes the result as a new book.

- The new book is always `Book (upscaled).cbz`, or replaces the book with [In place](#in-place). A `.cbr`, `.cb7` or `.cbt` becomes `.cbz`.
- Pages come out at the models' own scale (2x, 3x or 4x) as lossy JPEG XL, quality 90 and effort 7. This can't be reversed.
- Pages are decoded to 8-bit sRGB first, so wide color and 16-bit samples are lost.
- The new book starts with image processing off: its pages have been through it. All else kept for the book follows, as for the other actions.
- Books on shares and books already upscaled are left alone.

### The sheet

- **Artifact removal**, **Descreen** and **Upscale**: the models the book is read with, its own, its folder's or its default chain's, also with image processing off. A model picked here counts for this run only; nothing kept for the book or in Settings changes.
- Several books each keep their own models, shown as *Each book's own* where they differ. One picked here is used for that step of all of them.
- The load bar shows the heaviest chain among them. It and the pickers go by the models' times outside the reader ([Page times](ai-engine.md#page-times)), so NomosUni and OpenComic 2× are faster here than in the reader's sheet.
- How long it takes ([Time estimates](#time-estimates)), the new size, and how many pages won't be enlarged. The pages' headers are read for these while the sheet is open.
- It can't be confirmed while a book has no model that enlarges, or when no page would be enlarged.
- **Quality** (60 to 99, 90 at first) and **Effort** (3 to 9, 7 at first) of the JPEG XL pages: with Keep it simple off, or once they are not as at first. Remembered.
- [In place](#in-place), Skip hidden pages and Embed metadata, as in the other Convert sheets. In place is off each time, whatever it was left at for the others: upscaling can't be reversed.
- Models not downloaded, with the 2x or fallback model the pages need, are asked for as it is confirmed. The job is queued once each is here or downloading, and waits for them.

### Folders of images

A selected folder holding images only becomes one book.

| In place | New book | The folder |
| --- | --- | --- |
| Off | `Folder (upscaled).cbz` beside it | Stays, with all kept for it; the book takes a copy |
| On | `Folder.cbz` beside it, or the next free name | Goes once the new file is written and checked, as with [Pack](#pack); so do its unusual files, asked about first |

- In place, a folder that changed since its images were read stays, and gets no book.
- Unusual files stay out of the new book of a folder that is kept.
- Books and folders selected together run as one operation, the books first.

### Spreads, joined pages and direction

The new pages show the same pictures as the old ones, only larger, so what the reader found out about them still holds.

- Whether neighboring pages are one picture cut in two (their seams) is worked out from the old pages, for pages not enlarged too: from the decode made for the models, before any runs, else from the file. Pairs with a wide page are skipped, as in the reader.
- With hidden pages kept, the seams across them are worked out too. With *Skip hidden pages*, so are those between pages that meet once they are gone.
- The new book opens with its page sizes and seams known. Nothing is scanned again but pages over 64 MB.
- Pages seen follow, and so do the reading direction detected and the book's other facts, unless hidden pages are left out. With Embed metadata the file tells its direction itself, so its facts are read from it.
- Embed metadata writes the seams into the new file. Without it, seams the book already held stay.
- `ComicInfo.xml` has the new page sizes either way.

### Pages not enlarged

These stay byte for byte, and are counted and listed at the end:

- pages whose result would pass 32 megapixels, unless the same network's 2x fits or the fallback setting names another way ([Output over 32 MP](ai-engine.md#output-over-32-mp)). With no fallback, that is every page over about 8.4 megapixels.
- animated pages, pages with transparency, pages that don't decode or are cut short, and TIFFs of several pages or turned by their Orientation tag;
- pages the models, Emanata Quick Descreen's GPU or the encoder fail on twice, the models opened anew in between, after 15 s where memory ran out. They are listed apart.

After such a failure a small plain page goes through the same models and encoder. Made, the page alone is at fault and the book goes on. Not made, nothing else would be either: the book gets no new file, so none comes out half enlarged.

A book with failed pages is made beside the original, `Book (upscaled).cbz`, also with In place: the original (or the folder) stays for another try. Its finished pages are kept too, so with the same models only the failed ones are made again.

A book none of whose pages is enlarged gets no new file, also with *Skip hidden pages*.

### Stopping and going on

- The original is only replaced, in place, once the new file is written whole and checked.
- Finished pages are kept in the app's storage (`UpscaledPages`) until their book is in place, not in its cache, which Android empties by itself when space runs low. Upscaling the book again with the same models and quality goes on at the first unfinished page, whatever stopped it.
- What ended a book's work is told in a dialog that stays, with the name of each book given up, also [when the app was away or ended meanwhile](#cancel-and-background-work). The run may have taken hours.
- When Android or a crash ends the app during a run, the run is back in the queue at the next opening, and goes on at its first unfinished page (`UpscaleRuns`).
  - What was asked for is kept in the app's storage until the run ends or is canceled (`UpscaleJournal`). Books done are not made again, also where the app stopped just as one was put in place. A folder whose book had just been put in place then hands over what is kept for it, and goes if it was to go; if it can't, that is said.
  - A book or folder changed, moved or deleted since is left out, and said. So is one whose model was deleted.
  - Models still downloading then are downloaded on, but not on a metered connection where the app must not by itself.
  - A run in which the app stopped three times in a row without finishing a page is only told of, so a page that crashes the app can't do so at every opening. Stops while it waits don't count. It can be started again by hand.
  - A canceled or failed run does not come back.
- They are found by the page's own bytes, the models' files and the settings. A changed page or model is made anew. A damaged file is never used.
- A location that takes no new file is refused before any page is made.
- Pages not taken up again for a week are deleted at the app's start. **Clear cache** deletes them too, except while a job runs.
- Models or an encoder that no longer work ([Pages not enlarged](#pages-not-enlarged)) end the book's turn. So does a model that is not downloaded, and a finished page that can't be stored, as when the device is full.

### Pauses

| It waits | Until |
| --- | --- |
| The device is hot | It has cooled: 15 s at least, doubling to 2 min while no page finishes in between |
| Battery saver pauses image processing | Battery saver is off |
| The reader processes pages | It has needed no model for 15 s, or longer where it keeps cutting pages short ([Whole books](ai-engine.md#whole-books)) |
| This device is measured (calibration) | The measuring ends. The page under way is dropped, so it can |
| The book is open in the reader | It is closed. Only the last step waits: the pages are made while it is read |
| A model is downloading | It is here |
| Too little memory is free | A model opens: tried after 15 s, doubling to 2 min. One that needs more than the device ever gives a model fails instead |

- The device stays awake for heat, the reader's pages, a calibration, a download and memory. It may sleep for battery saver and an open book.
- A page tells nothing until it is finished, so the device stays awake for up to 70 min on one: the hour it may take, and 10 min as for other operations.
- Other operations wait behind it meanwhile. Cancel works in every pause.
- In place, a book that changed since its pages were read is left as it is. One moved or deleted meanwhile gets no new file.

### Memory and space

- One page is worked on at a time: the page, its result (up to 128 MB) and the encoder are held at once.
- Room is asked for before it starts: the book's size times the models' scale, for the finished pages and again for the new file. Pages of this book finished before count as there.

## In place, checks and limits

Compact, Make compatible, Repack as CBZ and Upscale write their new file the same way.

### In place

**In place** is one switch shared by these actions, off by default and remembered. [Upscale](#the-sheet) has its own, off each time.

| In place | Where the new file goes |
| --- | --- |
| Off | Beside the book: `Book.cbz`, or `Book (compacted).cbz` / `Book (compatible).cbz` / `Book (repacked).cbz` when taken |
| On | It replaces the book once fully written and checked. A `.cbr`, `.cb7` or `.cbt` becomes `.cbz`, its old file removed |

With In place, a book changed, moved or deleted by another app meanwhile is left as it is, and the message says so.

### Books on shares

Losslessly compact, Make compatible and Repack as CBZ fetch a book from its share whole, convert it on the device, and put the new file where **Write back to share** says. The checkbox is remembered per share, off for a new one. Books from several shares have one checkbox, ticked when it was for each.

| Write back to share | Where the new file goes |
| --- | --- |
| Off | The [Output location](locations.md#output-location)'s **Converted** folder on the device. Nothing on the share changes, and In place is off |
| On | Beside the book on the share, or with In place in its place, as on the device |

- The checkbox is off, saying why, for folders from other apps, for online catalogs and for a share whose password must be entered again.
- Before a book is fetched, an empty file is made, renamed and deleted in its folder, once per folder. A share that takes no changes or has no room for the book says so then. One that lets files be added but not deleted takes new files; In place is refused; the empty file stays there, hidden, and is used again.
- In place gives the empty file a name as long as the one the old book is set aside under, and tries again for each longer name. A name too long for the share is known before the fetch.
- The network cache's copy of a book is used when there is one, but not for In place: what replaces a book is made from the book as it is now.
- The new file is [uploaded](locations.md#files-being-uploaded) under a hidden name, read back and compared before it gets its name. Only then is the old book deleted, and only while its size and time are as they were when it was fetched. Where a server gives renamed files a new time, the book's bytes decide.
- A new file that can't be written back goes to the Converted folder instead. The book on the share and everything kept for it stay as they were.
- An old `.cbr`, `.cb7` or `.cbt` that can't be deleted after its `.cbz` is in place stays, and is named.
- A share that stops answering ends the turn of its other books; the rest go on.
- Should the app stop midway, the share is put right when the folder is next listed. The book's data follows the new file then, at the next Convert of a book there, or as the reader opens the new file.
- When the new file or its copy on the device was read before that, both books' data is joined: marks, bookmarks and hidden pages of both, the progress further on, and the old book's settings first.
- Embed metadata applies to the new file.
- Pack has its own rules for [folders on shares](#folders-on-shares), as has **Convert › Embed metadata** for [books there](#embed-metadata-in-place).

On a metered connection these, Pack and **Convert › Embed metadata** follow **Actions I start on metered connections**. A book or folder counts once for its fetch, and twice more when written back: the upload and its check. Convert › Embed metadata asks before its dialog, and counts a book once more where the server sends files only whole: the dialog fetches it to fill itself in. A size not listed is asked for first; one the server does not tell either counts as nothing.

### Embed metadata

Every Convert dialog (Pack and Pack compacted too, and the reader's Repack offer) has an **Embed metadata** checkbox. It starts as last confirmed in any of them (unchecked at first).

Checked, the new file gets a ComicInfo.xml (made when there is none) with:
- `Manga` for a confirmed reading direction: `YesAndRightToLeft` for right to left; `No` for left to right where it is missing or `Unknown`, `Yes` where it said right to left.
- Emanata's own element, last: the direction (where it came from, and whether it was confirmed), the chosen thumbnail, your spread choices (**First page alone (this book)** too) and the seam checks known between its pages, each page by its new name, bound to a hash of the pages. Those are the checks already made, and those Compact and Make compatible make themselves (below). Other apps ignore it.
- The pages hash counts images (JPEG 2000 too) and inner archives by name, size and CRC-32. Data written before JPEG 2000 counted (`v="1"`) is still read with its own page set.
- So is data that counted Synology's thumbnails (up to `v="2"`).

Never embedded: bookmarks, history and read state, favorites, hidden pages, color adjustments, model picks and chains, and any other per-book setting. Hidden pages stay pages like the rest unless **Skip hidden pages** leaves them out.

Unchecked, an Emanata element the book already holds still follows its pages, as Embed metadata writes it:
- Only what still holds for the book goes over (see [Emanata's element](#emanatas-element)), each page by its new name, bound to the new pages hash.
- Choices on pages left out drop; seam checks stay between pages still next to each other. **First page alone (this book)** stays while the first page is kept.
- `Manga`, page types and the rest of the ComicInfo.xml stay as they were. A book without the element gets none.
- An element that would come out the same but for its `tool` and `written` is kept byte for byte.

What goes in, unreviewed:
- The direction you set for the book, else for its folder (with Per-folder layout on): confirmed.
- Else the direction detection found when the book was last opened: in Emanata's element only, marked unconfirmed.
- For a book never opened on this device, also what its Emanata element says already, as opening it would read it in: a confirmed direction before the folder's, the thumbnail and the spread choices.
- For Pack: the folder's own direction, else one confirmed in its ComicInfo.xml, else its parent's; and the thumbnail and spread choices that file holds.
- Seam checks the file holds stay where the app knows none.

**Review…** opens the Embed dialog on top, a book at a time:
- The reading direction, pre-filled with the best value and saying where it comes from; **Don't embed a direction** leaves it out. Where Continuous turned it to top to bottom, it is the one from before.
- The thumbnail you chose and your spread choices, each with a switch.
- Fields converted from ComicBookInfo, for information: every Convert moves them anyway.
- **Confirm** marks the values confirmed and checks Embed metadata. **Use these answers for the rest** gives the books after it the same answers: a direction you picked applies to each, confirmed; one left as offered stays each book's own, as unreviewed (a detected one unconfirmed).
- **Cancel** keeps the books confirmed before it.
- Turning the device keeps the answers given. The review goes on by itself; one opened from a Convert dialog closes with it, and goes on from there when the same books are converted next, unless a direction, thumbnail or spread choice was changed since.
- In a Convert dialog on a metered connection, a book that comes only whole is not fetched for it where that would need asking, or its size is not known: only what is known without its pages is offered.
- Reading that takes longer than 1.5 s, as from a server that sends files only whole, shows the book, how far its fetch is, and Cancel. Canceled while the rest are read, only the books you confirmed yourself count.

### Embed metadata in place

**Convert › Embed metadata** writes the same data into the book itself, with no new file:
- It opens the Embed dialog for each CBZ or ZIP book. Only the books you confirm are written; Cancel skips the rest.
- CBR, CB7 and CBT books can't take it as they are: a dialog lists them and offers **Repack as CBZ**, whose sheet has Embed metadata.
- It is off, saying why, for books in folders from other apps, in online catalogs and on a share whose password must be entered again: there no book can be replaced. Selected with others, such a book is not asked about; it stays as it was, and the message at the end says so.

A reading direction changed in the reader leaves the file as it was. Back in the library, a note offers **Update…** when the file still says another confirmed direction; it opens the Embed dialog:
- For CBZ and ZIP books on the device that can be written and have a direction of their own, with Per-folder layout on.
- Once per change. Several books changed are offered together.

How the book is written:
- The pages are never touched. Only the end of the file is written anew: the ComicInfo.xml, the archive's directory and its comment.
- An old ComicInfo.xml at the end is written over. One earlier in the file stays where it is, renamed `ComicInfo.old`, so apps that read front to back find one ComicInfo.xml.
- When the only ComicInfo.xml is in a folder, as in a book zipped with its folder, it stays there as it is; the new one has all it says.
- Before writing, the bytes about to change are saved in the app's storage. A write that fails puts the book back as it was, unless another app has put another file there meanwhile; one cut off (the app stopped, the battery died) is put back the next time the app starts, or at a later start when the book can't be reached or written then (its card not inserted, say). One renamed in its folder meanwhile is found there. Until then the book can't be embedded again and its data stays with it as it was.
- The book keeps its date but for 2 seconds: its time moves on by that each time, so other devices and backups see it changed even at the same size.
- Its comment's mark gains `Emanata:embed:v1`; a mark that was valid stays valid.
- OS litter stays in the book.
- Not written: books with encrypted files, books split over several files, and books whose ComicInfo.xml can't be read (named when done).

A book on a share is written the same way, in a copy:
- The whole book is fetched, the copy written on the device, then uploaded over the book as In place does ([Books on shares](#books-on-shares)). The dialog says so, with the book's size.
- Whether the share lets the book be replaced is known before the fetch.
- One that fails, changed meanwhile or is open in the reader stays as it was. Nothing is kept on the device: embedding again gives the same.

Everything kept for the book follows it, as for any book written in place below, its file name charset too: its pages keep their names. Every page is the same, so page sizes, seams, previews and the book's facts follow too.

### Emanata's element

The last child of the ComicInfo.xml, found by its namespace (`urn:emanata:meta`), never by its prefix or place. Other apps ignore it.

```xml
<em:Emanata xmlns:em="urn:emanata:meta" v="3" pages="9f86d081884c7d65" tool="Emanata 1.0" written="2026-12-10">
  <em:Book dir="rtl" from="book" vetted="true" cover="02.jpg" first="paired" />
  <em:Img k="02.jpg" n="183402" />
  <em:Alone k="04.jpg" />
  <em:Pair a="05.jpg" b="06.jpg" />
  <em:Seam a="07.jpg" b="08.jpg" ltr="match 0.93" rtl="none 0.20" />
</em:Emanata>
```

- `dir`: `ltr`, `rtl` or `ttb`; `from`: `book`, `folder` or `detected`; a direction without `vetted="true"` is unconfirmed.
- `first`: the book's own **First page alone (this book)**, `alone` or `paired`; absent when the book follows the setting, and when the file starts with a hidden page (the choice is for the first page shown). Kept only while the pages hash matches.
- Pages are named by their entry names. `em:Img` gives the byte size of each page another record names; `em:Pair`'s `b` is the page after `a` when written. `em:Seam` holds a seam check's verdicts, reading left to right and right to left.
- `pages`: XXH3-64 (seed 0), as 16 lowercase hex digits, of the book's pages in natural order of their paths, each written as its path in UTF-8, NUL, its uncompressed size in decimal, NUL, its CRC-32 in decimal, NUL. All of it comes from the archive's directory.
- That natural order is fixed per `v` too:
  - Paths compare folder by folder (`/` and `\` both separate), a shorter path before a longer one it starts.
  - File names compare without their extension first (`x-156.jpg` before `x-156-157.jpg`), then by it.
  - Runs of the digits 0-9 compare as numbers, leading zeros ignored (`9` before `10`).
  - Other characters compare by UTF-16 code unit, lowercased, after NFC (`a` before `B`); a name that ends first comes first.
  - Paths equal by all of this compare as they are, by UTF-16 code unit.
- Which entries are pages is fixed per `v`: an image or archive extension, not empty, not hidden nor under a hidden or `__MACOSX` folder. `v="1"`: `jpg`, `jpeg`, `png`, `gif`, `bmp`, `webp`, `avif`, `heic`, `heif`, `jxl`, `tif`, `tiff`, `zip`, `cbz`, `rar`, `cbr`, `7z`, `cb7`, `tar`, `cbt`; `v="2"` adds `jp2`, `j2k`, `jpx`; `v="3"` leaves out what is under an `@eaDir` folder (any case).
- So recompressing the archive, storing its entries in another order, or editing its ComicInfo.xml, comment or other files leaves the data whole. Changing, renaming, adding or removing a page breaks the binding: then a page's data holds only while its name and byte size still match, pairs and seams only while both pages match and stay next to each other, and the direction always. Two pages of the same size swapped pass this check.
- Without CRC-32s (TAR, and RAR or 7z as read today) the name and size check always decides.

### What the new file takes over

Either way the new file takes the book's favorite, read and Dropped marks, history, bookmarks, hidden pages and own settings. Pages are renumbered where hidden ones were left out.

- The same book converted again makes the same new file, which may have data of its own by then. Both are joined: marks, bookmarks and hidden pages of both, the progress further on, and the book's own settings first.
- Its file name charset is dropped, the new file naming its pages in UTF-8.
- Page sizes, seams, pages seen and previews follow each page that came out byte for byte the same: same size and CRC-32 in a zip book; in a RAR, 7z or TAR book, copied as it was read.
- After Compact and Make compatible, seams and pages seen follow the pages made anew too: they show the same pictures.
- Compact and Make compatible also check the seams between pages whose pixels they decoded: PNG, lossless WebP and other lossless pages, and every page made compatible but a JPEG held in JPEG XL. A JPEG is recompressed without decoding it, so its seams wait for the reader, as do pages in a color profile or with transparent edges.
- The book's facts (reading direction detected, slices, thumbnail) follow only when every page did, in the same order.
- After [Upscale](#spreads-joined-pages-and-direction), seams, pages seen and facts follow the enlarged pages too.
- The rest is read again.
- Of all these, a book whose file stays, or that has a copy elsewhere, keeps its own too. Its marks, history, bookmarks, hidden pages and settings go to the new file alone.

### Checks

- Each file read is checked against the CRC-32 its archive stores (zip; RAR and 7z check their own) and its size. One that doesn't match stops the work and leaves the book alone; for a zip or RAR, the message names the page.
- Every entry of the new file is read back and checked against its CRC-32 before it takes its place.
- A RAR whose listing ends at a damaged header is left alone, in place or not, and the message says so: the pages past it would be missing. So is one volume of a split RAR, which lacks the rest of the set.
- The new file keeps the book's modification time.

### Messages

- A book left as it was (nothing smaller, nothing to convert, or holding other archives) is said so.
- The message gives the bytes saved and counts the pages re-encoded.
- The list of pages not converted follows, also when another book failed or the run was canceled.
- New files on the device from books on shares: how many, and in which folder. **Show** opens it.

### Speed, memory and space

- Pages convert on up to half the cores (at most four) at background priority, fewer as the device warms up or saves power.
- Only as many convert at once as half the app's memory holds by their size decoded.
- Pages over 64 MB are copied as they are, and counted as not converted when Make compatible had to convert them.
- The work passes through the app's storage, not its cache, which Android empties by itself when space runs low: the files unpacked need room there, and again for the new file (twice for Make compatible).
- A book from a share needs room there for its copy too.
- The run stops before free space drops under 256 MB.

### Open books and interruptions

- A book open in the reader is left out (in use) before anything is fetched; Upscale [waits for it](#pauses) instead. One opened while its new file takes its place opens once that is done.
- Should the app stop between the new file taking the book's place and the book's data following it, the data follows when the app starts again. With the book's drive taken out by then, it follows once the drive is back: at the next start or Convert, or as the book is opened.
- A book changed while its new file is made gets none, as that could be part old, part new. One deleted meanwhile still gets one beside where it was.
- A new file left half-written in the book's folder (`.Book.cbz.<n>.part`) is removed by a later run.

### JPEG XL library

- JPEG XL is libjxl as jxl-coder ships it (`libjxl.so`), through our own JNI binding (`jxl_jni.c`).
- The binding is compiled against the headers of the same release (pinned with its SHA-256), and used only when `libjxl.so` reports that release.
- There is no second copy of libjxl in the APK.
- Efforts: JPEG transcode and lossless 7, recompressing files already JPEG XL 9.
- Lossless pages use libjxl's faster-decoding tier 1: about 36% less decode time for 2.6% more size on three comic pages. Very smooth pages grow more, and stay PNG when the JPEG XL is no smaller. JPEG transcodes stay at tier 0, where tier 1 gained too little.
- `LossyJxl` encodes a bitmap as lossy JPEG XL (XYB, sRGB, no alpha, gray or color) at quality 90 and effort 7, for [upscaled pages](#upscale).
  - The pixels are read from the bitmap a piece at a time, at every quality and effort. The encoder needs about 260-310 MB besides a page of 10 megapixels and 330-390 MB besides one of 32 (libjxl 0.12 on a PC, one thread).
  - A file is kept only once it decodes back whole at the page's size.
  - It stays at faster-decoding tier 0. On 21 synthetic pages of 3000x4500 (libjxl 0.12 on a PC, one thread), tier 1 decoded 8% faster for 3.7% more size. Tier 2 decoded 23% faster for 2.8% more, but it turns off the edge-preserving filter at this quality.

## Time estimates

Every Convert action's dialog, and the reader's repack offer, says how long it takes with the app open and, when that reads otherwise, with it away: "Takes about 12 min, about 42 min in the background".

While it runs, its bubble's card, its description and its notification show the time left ("About 5 min left") at the pace of the moment.

### What is measured

The estimate comes from speeds measured on this device with the app open, kept in a small file that is not backed up:

- Seconds of wall time per page, by action, page format and size class (under 1 MB, under 4 MB, larger).
  - The format is told by name; lossy WebP and JPEG XL holding a JPEG are told apart by the first bytes of a few pages.
  - Pages converting side by side are each charged their share.
- Bytes a second read, by archive kind.
- Bytes a second written, by action, and bytes written per byte of book.
- For each share, bytes a second fetched, of books and of folders' many files, and bytes a second uploaded and read back, all seeded by its measured read speed.
- Each action's time per book beyond those.

Work done with the app away counts only as how many times slower it ran. That is 3.5 before any is measured: the system clocks the cores down for an app not in front.

Each figure is learned from real jobs, only the most recent counting, and blends with its seed until enough is measured. Calibration's decode timings scale the defaults.

### Upscaled pages

- They count by pixels, not by format and size: seconds per megapixel, for each set of models that runs on them and each effort (`UpscaleEstimate`). A 4x model's pages near the output cap, which run its 2x, are kept apart.
- Until such pages were made here, the time is each model's own page time on this device, outside the reader where that is known, plus 0.58 s of encoding per megapixel made at effort 7. The encoder measured 0.50 to 0.6 s on the reference tablet with the app open. The other efforts' times are guessed from it, not measured.
- Only the page's decode, models and encoder count. Pauses, waits for a model or a reader, and pages stopped midway teach nothing.
- Pages finished by an earlier run count as nearly free, as do those kept as they are.
- The new size is learned as bytes made per byte read, for each set of models and quality. Until then a page is taken to grow by its scale (2x: twice the bytes), which is an assumption.
- How much slower they run with the app away is learned apart from other work, also starting at 3.5. One run on the reference tablet with one model (waifu2x 2x on the GPU) measured that:

  | Seconds per page | App open | App away | Times |
  |---|---|---|---|
  | Model | 5.0 | 5.8 | 1.2 |
  | Encoder | 3.5 | 24.3 | 6.9 |
  | Whole page | 8.6 | 30.2 | 3.5 |

  Mostly the encoder slows down, so a slower model should lose less and a faster one more. Other models, sizes and efforts are not measured.

### Before a job

Nothing is decoded to estimate.

- Every book's mark is read (its archive's end only). Books past 8 s count as done as often as those read, as do a share's books that are not ZIP, or all of them where reading books on shares to find duplicates is skipped.
- Books are listed (sizes, page names) for up to 1.5 s. Books past that count as holding pages like those listed.
- Upscale's sheet reads the header of every page, for as long as it is open. What it had not read, the job reads as it starts, for up to 10 s.

### While a job runs

Convert › Embed metadata shows a time left for books on shares: their way here and back.

The time left blends the job's plan with how fast the job has gone against it since the plan was made or the app last came or went. The job's own speed counts more as it gets further.

## Conversion mark

Compact, Make compatible, Repack as CBZ, Pack, Pack compacted and Upscale mark their new file with one block at the end of its ZIP archive comment: the file's history as a chain, oldest first, and one hash.

```
[i: OtherTool:compact-max:v2, Emanata:compatible:v1 | 9f86d081884c7d65]
```

### Format

- Entries are `Tool:action:vN`, tool and action made of letters, digits, `.`, `_`, `-`.
- Entries are separated by commas, with `|` before the hash.
- Spaces or tabs may stand around every separator and inside the brackets.

### Emanata's actions

| Entry | Written by |
| --- | --- |
| `compact` | Compact |
| `compact-partial` | Compact, when hidden pages were skipped |
| `compatible` | Make compatible |
| `repack` | Repack as CBZ |
| `pack` | Pack |
| `pack` then `compact` | Pack compacted |
| `upscale` | Upscale |

There is a version per action, raised when its output would improve, so books made by an older version are offered it again.

### The hash

- The hash is the XXH3-64 of the central directory in 16 hex digits (read in either case). It changes with any entry.
- The directory is located by where it ends, so data before the archive moves nothing, ZIP64 included.
- A directory over 32 MB is not hashed.

### Rewriting a comment

A rewrite:

- keeps the comment's human text as is (blocks removed, each with one line break next to it),
- appends its entries to the chain, never one the same as the last,
- merges several blocks into one, in order,
- replaces the hash,
- puts the block on its own last line.

When the comment would pass 65,535 bytes the oldest entries go first. No block is written when even the newest can't fit or the directory can't be located.

### How a mark is read

- A chain counts only while its hash matches; a stale one is history only.
- An action is done when its entry is there and no later entry changes pages. `embed`, `metadata` and `tag` don't; any other does.
- A current mark disables the same operation ("Already compacted by Emanata") while the reverse stays offered.
- A folder's books already done are left as they are.
- Any tool's `compact` or `compact-*` counts as compacted.
- Any tool's `upscale` or `upscale-*` counts as upscaled, even with later entries that change pages: a compacted upscaled book is still a large one, and none is upscaled twice.
- Reading it takes only the file's tail (the end record and central directory).

## Book ID

Everything kept for a book is kept by an ID made from its contents: favorite, read and Dropped marks, history, bookmarks, hidden pages, its own settings and color adjustments, thumbnail, page previews, sizes and seams, facts, network copy.

- The ID is the XXH3-64 of the book's size, first 32 KB and last 32 KB (all of it under 64 KB).
- It follows the book moved, renamed or copied anywhere, inside the app or not, even to another device.
- Identical files share it.
- A file replaced by another at the same path does not inherit it.
- Lists show each book where it was last seen, and backups carry the IDs with those paths.

### How IDs are found

- An index of path, size and modification time keeps each file's ID, so a file seen before is never read again for it.
- On a share both ends of a book are asked for at once, and opening it next starts from them.
- Listings find the IDs of unseen books in the background, except loose images and on shares whose thumbnails are not made.
- A share that sends files only whole is never read for them: a book there gets its ID from its local copy once fetched.

## Re-encoded copies

Each book opened keeps a likeness:

| The book | Its likeness |
| --- | --- |
| ComicInfo names it (series and number, or a title) | Its ComicInfo.xml without `<Pages>`, `PageCount` and `Manga`, plus its page count |
| Otherwise | Its page names without extensions, page count and file name without extension |

ComicBookInfo in a ZIP's comment counts as ComicInfo fields the book has no value for, so the copy it moved into still matches.

Kept of it are a hash, the page names and the file name.

- A book opened for the first time that is like a book with data kept asks once, naming that book, whether to carry its favorite, read and Dropped marks, history, bookmarks, hidden pages and settings over. It warns that the two may only share their name when the other book is still there, or when that can't be checked: without access to storage, or with its card or drive not there. Shares aren't asked.
- What is kept by page follows the page of the same name, else of the same place.
- What the new book got before you answered stays: its own marks and bookmarks, and its progress where that is further on. Of its settings, only those the other book has none of stay.
- Pages hidden in either stay hidden. If that would leave none to show, only those hidden in the other book do.
- It is never automatic.
- Backups carry the likeness of each book with data kept, so a copy still matches after a restore.

## Forget missing books

**Forget missing books** (Settings → Data, advanced) scans every location for the books your library keeps data for, with progress and Cancel.

### The scan

- It walks archives and PDFs.
- Known files cost no reads. An unseen file is read only when its size is a missing book's, or when a missing book's size isn't known and its last location can be reached (several at once).
- A linked folder on a share is looked through where the server lists it as a folder, as Samba does; one that leads back to a folder it is in is not gone round again.
- Loose images and books opened from outside every location are looked for where they were.
- A book found elsewhere notes where.

### The review

Books found nowhere are listed for review before anything is forgotten.

- Books last seen in a location not reachable now (a share offline, also one that goes offline during the scan, storage not mounted, a listing that failed) are kept and the location named. The others are then listed unticked, as they may have moved there.
- Also unticked: a book whose path holds another file now, one whose path holds a file that couldn't be read, one that may be a file elsewhere that couldn't be read, and one whose place is not known.
- Also unticked: books last seen in a folder the server lists as a link, as Windows does. The scan doesn't go in there.
- Also unticked: books last seen on a share or card that now holds no book at all. A server lists a drive it has not mounted as empty.
- Each unticked book says why.
- The list may be old by the time you tap Forget, so each selected book is looked at again first. One that is back, was seen elsewhere since or has other data now is not forgotten, nor is one whose location can't be reached. The message counts those forgotten.
