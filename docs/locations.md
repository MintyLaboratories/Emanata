# Locations and network shares

Where the file browser reads: the device, its folders, the network shares you add and online catalogs.

## Location bar

The location bar sits below the tabs and shows the current folder as tappable crumbs (`Device / Comics / Series`).

- Roots are named: `Device` (or the name you gave it), or the SD card's label.
- The bar is at least 48 dp tall.
- Back navigates up, never above a root.
- On a phone, crumbs that do not fit are left out from the start behind a **…**; tap it to show and scroll the whole path.
- Going up keeps the deeper folders as gray **forward crumbs**. Opening another folder drops them.

### Folders that no longer exist

A folder that no longer exists opens its nearest existing parent with a note. Forward crumbs past it are dropped. This applies wherever the folder is opened from: a crumb, a favorite, History's Show in folder, the startup location or the folder picker.

## Locations sheet

The crumbs start with the app's icon in the theme's color (`[icon] / Device / Comics`). Tapping it opens **Locations**, a sheet of every location with its free space:

- the device
- SD cards
- **USB-OTG drives** (Android 11+, with all-files access)
- network shares
- folders from other apps
- [online catalogs](#online-catalogs)

### Removable drives

- Drives appear and disappear live.
- Plugging one in opens the sheet with the drive highlighted: at once in the library, otherwise on returning to it.
- Pulling one out while a book on it is open closes the book and says why.

### Adding and naming

The device is one location, and so is each card, drive, share, folder from another app and online catalog.

- **Location:** the folder a location opens at, its top by default. Long-press the location in the Locations sheet → **Location…**; choosing its top clears it. The device's is also asked at the [first launch](settings.md#first-launch-questions). SD cards and USB drives have none.
- **Name:** long-press the device → **Rename…**; a blank name goes back to `Device`. A share is renamed in its **Edit…** form.
- **Add location…** adds a **Network share**, a folder **From another app**, the [**Internet Archive**](#online-catalogs) or an [**OPDS catalog**](#opds-catalogs).

### Output location

**Output location** (Settings → Library, advanced) is the folder for converted books that can't go beside their original. The default is the device's Location.

- It is on the device, an SD card or a USB drive; shares are not offered. A read-only folder is turned down.
- Books go into its `!Converted` folder, made with the first one. The app shows that folder as **Converted**, in the place `!Converted` sorts to. A folder of that name anywhere else keeps its name.
- While the folder chosen is gone or can't be written to, the default is used; the setting says so.
- It follows its folder when that is moved or renamed in the app.

### Folder picker

Picking a folder (a location's Location, or "Other folder…" of Startup location and Output location) opens one dialog that changes in place as you move. "Other folder…" starts at `Storage`; a Location starts at the folder set now.

- On top, the folder as tappable crumbs. The phone's storage is called `Storage`. A house button beside them goes back to `Storage`; it is hidden there.
- Below, `..` to the parent folder, then the folders inside, in natural order. Files and dot-folders are not listed.
- At the top of a share there is no `..`. At the top of an SD card or USB drive, and at the top of `Storage` while one is plugged in, `..` opens **Storage devices**: `Storage`, then each SD card and USB drive under its own name. Shares are not on that list. OK and New are off there. A card or drive plugged in or out shows at once; when the folder shown was on it, the picker goes back to `Storage` with a note. The list with "Other folder…" follows them too.
- Online catalogs are never offered: they are no place to start in or keep files.
- Tap a folder, `..` or a crumb to move. Back goes up like `..`; where there is no `..` it closes the picker. Going up shows the list where you left it.
- **OK** picks the folder shown; **Cancel** closes.
- **New** (bottom left) asks for a name and makes that folder in the folder shown, then moves into it. At the top of `Storage`, an SD card or a USB drive it offers `Emanata`. When picking a location's Location, New is colored as a warning there: a folder of its own keeps the top tidy.
- Suggested folders are shown in the theme's color: folders named like comics ("Comics", "Manga", "BD"…), and folders holding CBZ or CBR books, in themselves or one folder down. Only folders on the device, SD cards and USB drives are looked into, at most 400 folders each time; shares are not.
- A folder slow to read keeps the current list until it arrives, with a thin bar after 0.3 s. A newer tap wins over a slower earlier one.
- A share that cannot be read shows its folder empty, saying why.

### Starting on a share

A startup folder on a share is waited for up to the **Network timeout**.

1. After 2 s without an answer, a dialog naming the share ("Waiting for Share A…") offers two choices:
   - **Wait**: the list keeps spinning.
   - **Open device**: the device's Location opens at once.
2. When the timeout passes, or the share cannot be reached, the dialog closes and the device's Location opens with a note.
3. While the app is shown and that folder is browsed, the unreachable share is asked again, less often each time (at most every 5 min).
4. Once the share answers, a bar offers to open it, or says why it refused.

A refused sign-in is never retried unasked.

## Network shares (SMB 2/3 and WebDAV)

### Adding a share

**Add location…** → **Network share…** in the Locations sheet asks SMB or WebDAV, then takes a name, a path, a user and a password. Everything else is defaulted.

| | SMB | WebDAV |
|---|---|---|
| Path | `host/share/folder`; `\\host\share` and `smb://` work too | `https://host/folder`; `davs://` or a bare `host/folder` work too |
| Sign-in | User `DOMAIN\user`, or blank for a guest (see below) | Basic over HTTPS |
| Connection | Port 445, the dialect negotiated, never SMB1, signing and encryption as the server or share requires, or always encrypted (see below) | HTTPS needs a certificate Android trusts, so self-signed ones fail |
| Icon in the sheet | A server | A cloud |

SMB with a blank user tries, in order: anonymous, then the user "Guest", then anonymous over SMB 2. The last covers Samba servers that refuse "Guest" (`map to guest = Never`, Samba's default) over SMB 3: Samba does not mark anonymous SMB 3 sessions as anonymous, and the SMB library cannot use them unmarked. It also covers servers that require signing (`server signing = mandatory`): an anonymous session has no key to sign with, so it is used unsigned, as Samba allows; the library refuses a guest session there. Once that works, the share's later connections go straight to SMB 2, until a refusal sends them back to SMB 3.

**Always encrypt** (SMB, off by default) encrypts everything after the sign-in, which makes reading slower:

- A server that can't encrypt (SMB 2, or encryption turned off) is refused before the sign-in: "Can't encrypt". Nothing is sent unencrypted instead.
- It needs a user name: a guest has no key to encrypt with. A user name the server doesn't know and takes as a guest is refused too: "Sign-in failed".
- Turned off, a share still encrypts where its server or the share requires it: access denied over SMB 3 is tried once more encrypted.

WebDAV notes:

- Tested with Apache (mod_dav), nginx (with its dav-ext module) and rclone; other servers are untested.
- An answer with a document type (`<!DOCTYPE`) counts as unreadable.
- Plain `http://` works only to private addresses: 192.168.x.x, 10.x.x.x, 172.16–31.x.x, link-local and `.local` names. The form then warns that comics cross the network unencrypted or, with a password, that anyone on the same network can read it.

Shares show their free space in the sheet when the server tells it. The value is kept, and asked again when the share is opened, or when the sheet opens and the value is over an hour old. A share that failed when last asked is asked again rather than shown with an old value; editing a share drops its value.

### Editing and removing a share

Long-press a share in the sheet to edit or remove it.

- **Password:** a blank password keeps the saved one only on the same server. "Clear password" removes it.
- **"Load thumbnails"** (on by default) can be turned off per share for slow drives. Thumbnails already made still show.
- **Removing** a share can also forget its favorites, history and bookmarks (not ticked by default).
- What was cached of a removed share goes without asking: listings, copies, pages and thumbnails, also of books that were only there. Books with a copy elsewhere, by [Book ID](file-operations.md#book-id), keep theirs. What an open book is using stays until the cache is next trimmed. Links to its books shared to other apps stop working.
- A share that a file operation is using, or one waiting in the queue, can't be removed until it ends.

### Browsing a share

A share is browsed like a drive.

- Its name is the root crumb and the root of same-name labels.
- Favorites, history, bookmarks, the startup location, sort, filter and peek work there.
- Items on shares can be renamed, deleted, moved and copied, and New folder works there too.
- Favorites and history show shares without waiting for the network. A favorite folder on a share is sorted into its section once looked into, with a spinner meanwhile.

A folder browsed before shows at once as it was last listed:

- The listing is kept in memory and on disk.
- The folder is listed again in the background, and changes in place only if something changed.
- Item counts of its subfolders fill in after it shows. Only subfolders whose time changed are listed again.

#### Files being uploaded

- A book is uploaded to a share as `~` and its name, read back and compared, then renamed. A book it replaces is set aside until the new one is in place, and deleted last.
- Books on shares whose names start with `~` are left out of lists, searches, counts and next chapters unless **Show hidden files** is on.
- What an upload cut off part way left behind is put right when its folder is next listed, or before Emanata moves, renames or copies that folder or one it is in: the upload is deleted, and a book set aside goes back under its name. Only files this device uploaded are deleted.
- Where another program moved the folder first, the upload stays in it, hidden.

### Reading books from a share

Books are read in place, with only the parts needed traveling.

| Book | How it is read |
|---|---|
| CBZ, CBT, and CBR and CB7 that are not solid | Straight from their entries |
| Solid CBR or CB7 | Streamed once, front to back, its pages kept as they are unpacked, so even a book of several GB opens without being downloaded whole |
| PDFs and loose images | Fetched to the **Network cache** before the reader opens them; a PDF gets its thumbnail once read |

A book's size and time are asked of its share as it opens, so one replaced there since its folder was listed opens as the new book, not from an old copy or with the old book's marks.

The **Network cache** (Settings, 2 GB by default) also holds the kept pages. The least recently read goes out first.

On WebDAV, books are read with HTTP Range requests. A server without them sends whole files, so its books are always fetched to the cache first, and get their thumbnails once fetched.

#### How reads travel

- Long reads keep several requests in flight, over a second SMB connection too. One connection's window caps what a link with a long round trip carries.
- A book streamed front to back has its next parts fetched ahead, only while memory allows. This does not happen while battery saver holds back read-ahead, which also keeps to one connection.
- Pages of a CBZ read at the same time are fetched side by side. In other books they take turns in shorter runs.
- Walking an archive's headers stays in small reads.

### Waiting for a server

A server waking a sleeping disk is waited for. Connecting, signing in, listing and each read wait up to the **Network timeout** (advanced setting, 30 s by default).

A book or page that shows nothing for 2 seconds while the reader's own requests go unanswered shows a spinner and "Waiting for network location…" until data arrives. Thumbnails and scans on the same share do not count.

### Unreachable shares and refused sign-ins

- A share that cannot be reached says so ("Not reachable") with a Retry. This also shows over a folder shown as last listed.
- A server that answers but refuses the sign-in says "Sign-in failed" ("… didn't accept the user name or password"). With a blank user, over SMB or WebDAV, it says "Guests not allowed" ("… doesn't allow guests: add a user name").
- A refused sign-in is not tried again until you retry or edit the share, so a wrong password cannot lock the account.
- A share that refuses a change (read-only, a sign-in needed to write, no space, a file too large) says why. Reading from it goes on.

### SMB connections

- A connection stays signed in for 10 minutes unused, or 30 while a book on it is open.
- It is echoed every 2 minutes so the server and network keep it.
- A connection that dropped, or that the server ended (as when it restarts), is made again silently.
- Coming back to a share within that time signs in no more.

### Passwords and backups

- Passwords are sealed with a key in the Android Keystore. So is the part of an OPDS address after the server. Server names, folders and user names are not.
- Backups include the shares and catalogs. The same is sealed there, bound to the server and user. The rest is readable in the file, as the export says: history, book names, folders, servers and user names.
- **Backup password (optional)** in the export locks them with a password you type:
    - They restore on any device, once you enter it. A wrong one is told, and restores nothing.
    - **Skip** restores the rest. Shares then ask for their password, and OPDS catalogs for their address, when opened.
    - Turning the device keeps what you typed, in memory only.
    - Emanata does not keep it. If you forget it, the share passwords and catalog addresses in that file are lost.
- Without a backup password, the key is derived from the device ID Android gives the app (`ANDROID_ID`):
    - A restore on the same device, even after a reinstall, keeps the passwords and addresses.
    - On another device each share asks for its password, and each OPDS catalog for its address, when opened. So do they after a factory reset, or in an Emanata signed with another key: both change the ID.
    - A device that gives no ID leaves the passwords and addresses out.
- "Without passwords" in the export leaves them out.
- A password or address Android can't open is left out too, and the message says so.
- Both keys are made with PBKDF2-HMAC-SHA256 and a random salt, and seal with AES-256-GCM. A typed password takes 600,000 iterations, the device ID (64 random bits) 120,000. The file states the number; a restore accepts at most 1,000,000.
- A restore never replaces a password that works with one left out or older.

## Folders from other apps

**Add location…** → **From another app…** in the Locations sheet opens Android's own folder picker. Any app that offers folders there (a cloud drive, a file manager, a USB or SD card app) can serve one; the folder picked becomes a location with a grid icon, named as that app names it.

- It is browsed and read like a share: crumbs, favorites, history, bookmarks, thumbnails and the reader work the same.
- It is read-only: rename, delete, move and New folder say so. Its books and folders can be copied out.
- It stays reachable without a network; whether the app serving it needs one is up to that app.
- A `/` or `\` in a name, which some cloud drives allow, shows as `_`. Of two items with one name, only the first shows.
- A folder the app is still loading (a cloud folder) is waited for up to the **Network timeout**, then shown as it is. So is one the app says it could not list whole. One of which nothing came fails to open, and what was listed before stays kept. A book not among what came does not count as missing.
- One folder or file the app refuses or fails to give fails alone; the rest stays readable.
- Long-press it to rename it, set its Location, or remove it. Removing it gives back the access Android granted.
- If the app takes the access back, or the folder is gone, browsing it says so. Adding the same folder again restores the access and keeps its favorites and history. Of one folder or file the app refuses, the message says that instead.
- Backups leave these folders out: the access belongs to this device.

## Online catalogs

An online catalog is browsed on its own screen, and its books open in the reader without being downloaded. There are two kinds, both under **Add location…** in the Locations sheet: the **Internet Archive**, and any server with an **OPDS catalog** ([below](#opds-catalogs)). Nothing is asked of either before you open it.

### Browsing the Internet Archive

- It opens on the Archive's comics collection: the collections inside first, then its items, the most downloaded first. **All texts** switches to everything it has to read.
- The list goes on as you scroll. The Archive lists at most 10,000 items of one collection or search; past that the screen says to narrow the search.
- Search finds items by their words, in Comics or All texts, whichever is picked. It does not look inside items.
- An item that holds one book opens it. One with several lists them; there the search field filters them by title.
- An item opened before shows its books at once, while they are asked for again.
- Items only lent to the Archive's members are left out. One reached another way says **Lent only**; its page opens in the browser.
- Long-press an item or a book to open it, [download](#downloading) it, share its link, or open its page in the browser.
- Show in folder and the **Recent** row open a catalog's folder on this screen too. Back returns to where you were.

### Opening a shared link

Share an archive.org link from a browser or any other app to **Open Internet Archive link** (Emanata's entry in the share sheet).

- The book the link names opens at the link's page, or where you left it when the link has no page.
- Each link opens its own book, on top of one being read. Back leads to the link's item, then to that book.
- An item with several books, or a collection, is listed when the link names no book of it.
- The page is found by its place, its scan number or its printed number, as the Archive's web reader writes them. In a downloaded copy too; a page the copy leaves out leads to the next one it has.
- Without a connection a downloaded copy opens all the same: at a PDF's page given by its place, else where you left it.
- While the Internet Archive is not a location yet, the app asks before it adds it and contacts archive.org.
- On a metered connection, Block stops the link before anything is asked; Ask asks about a large book.
- Other text says "Not an Internet Archive link". Android cannot offer the entry for archive.org links alone.

### Reading from the Internet Archive

| Book | How it is read |
|---|---|
| CBZ | In place, page by page, as uploaded |
| PDF, CBR, CB7, CBT | From the page images the Archive made of it (JPEG 2000), page by page. A downloaded copy may look slightly better |
| A book the Archive made no page images of | As from a WebDAV share |
| A scan made by the Archive | From its page images, color cards and other leaves the web reader hides included. A scan with TIFF images, or images in a TAR, is read from the PDF made of it |

- Favorites, history, bookmarks and thumbnails work as for books on shares. A book read here and later from a copy of the same file goes on where you were.
- The next chapter is the next book of the item, by name.
- Everything is read-only.

### OPDS catalogs

OPDS is the format many comic and book servers (Komga, Kavita, Ubooquity, Codex, Stump and others) offer their books in. **Add location…** → **OPDS catalog…** takes a name, the catalog's address as its server shows it, and a user and password where it wants them. Versions 1.2 and 2.0 of the format are read; which one an address gives shows by itself.

- The part of the address after the server may hold a personal key (Kavita's), so it is kept as passwords are: sealed, never shown again, and left out of a backup without passwords. The server is not sealed. An edit names only the server; a blank address keeps the saved one. An address on another host, or another port and path, is another catalog: what is remembered of its lists goes.
- HTTPS needs a certificate Android trusts. Plain `http://` works only within your own network, with the same warning as for shares, or, without a password, that anyone on the same network can read a key in the address.
- Long-press the catalog in the Locations sheet to edit or remove it.
- A refused sign-in opens the form once, and is not tried again until you retry or change it.

Browsing goes by the catalog's own lists.

- Search asks the catalog, where it has a search. A list of books that fits on one page is filtered by title instead.
- **Sort & filter** in the toolbar shows a list's other orders and parts, where the catalog offers any.
- Books only sold or lent, and books of kinds the app does not open (EPUB), are left out. Pages of a list with nothing else new are passed over, five at a time; then **Keep looking** goes on.

| Book | How it is read |
|---|---|
| CBZ from a server with HTTP Range | In place, page by page |
| Any other the server sends page by page (OPDS-PSE in version 1.2, a Readium manifest of images in 2.0) | One page at a time; pages read are kept in the **Network cache** |
| Any other | As from a WebDAV share |

- Tested with Komga, in both versions. Komga sends files only whole, so its CBZ books are read page by page too. Other servers are untested.
- Pages are asked for at full size. A Kavita server is told not to take pages read ahead as read.
- Your place, bookmarks and the rest are kept by the app: nothing is sent to the server, and a place kept there is not taken over.
- The next chapter is the next book as listed, in a list that is a series or a folder; where the list goes on, the catalog is asked for more of it once the book shows. In the catalog's first lists (the latest, those being read), its groups and search results, nothing follows a book.
- A user who may read but not download sees the pages all the same.
- Everything is read-only: in History and Favorites its books can be copied and converted to the device, not moved, renamed or deleted.
- A book its list no longer names (the latest, those being read) stays in History, Favorites and Bookmarks and opens as before, while the server has it. The app remembers the last 1,000 such books of each list.
- After a restore on another device, the address and password are asked for. A book in History shows as not reachable until its list was browsed, then opens again. Its place is kept.

### Downloading

Long-press a book → **Download** puts the server's own file on the device: the CBZ, CBR or PDF as uploaded, not the page images it is read from online. An item of one book has it too; one of several opens its list to pick from.

- Books go to `!Downloaded` in the device's [Location](#adding-and-naming), shown as **Downloaded**. A book of several that belong together goes to a folder there named after its item.
- Characters that SD cards and drives refuse in names become `_`.
- It is queued like a [copy](file-operations.md#operation-stack), with the same notification and Cancel, and goes on with the screen closed. A name already there asks: Replace, Keep both or Skip.
- A download cut off or canceled leaves nothing behind. So does one the server answers with text or nothing instead of a book, such as a web page once a sign-in ran out: it fails.
- A book the server gives only as pages has no file: it can't be downloaded, copied or converted, and Share sends its title and cover.
- A downloaded book says **Downloaded** on its thumbnail and opens from the device. Long-press it → **Read online** opens it from the server.
- It is one book with the one read online: history, bookmarks, hidden pages and its own settings go on in the copy.
- A scan's file leaves out the color cards and other leaves the Archive's web reader hides, so the copy has fewer pages than the book read online. The download asks the Archive which, and your place, bookmarks, hidden pages and thumbnail lead to the same pages in both. Where the Archive doesn't tell, only your place is moved: the copy opens as many pages back as it lacks, so you may see some pages again but skip none. Until you read on there, the book online still opens where you left it. Bookmarks, hidden pages and the thumbnail keep their numbers then. Clear library data forgets which pages the copy lacks: until it's downloaded again, it may open a few pages off, but never at its end.

### Network use

- At most four requests run at once. When the Archive asks for a pause, nothing is asked until it ends.
- Thumbnails follow **Skip on metered connections**, and opening, downloading, copying or converting a book **Actions I start on metered connections**, as for shares. A book listed without a size is asked for it first; where the server does not tell it either, the book opens without the question.
- The thumbnails take at most 64 MB of the cache.
- Backups remember the catalogs you added, their servers and user names readable. The rest of an OPDS address is sealed [as passwords are](#passwords-and-backups). "Forget missing books" leaves books of online catalogs alone.

### What a catalog's server may do

A catalog's lists and links are not trusted:

- Links and redirects are followed over HTTPS only (plain HTTP within your own network), never from a public catalog into your network, at most five in a row. The Internet Archive's are followed only to `archive.org` and its subdomains.
- Lists, thumbnails and pages have size limits; a longer answer is refused.
- A sign-in goes to the catalog's own server alone, by the scheme and port you entered. A link to that server by another scheme or port, as one behind a proxy may write it, is asked there too.

## Metered connections and slow shares

These settings are under Settings → Network. A connection counts as metered when it costs by the byte; mobile data always does.

### Background network use on metered connections

A preset for the choices below:

- **None**: nothing reaches a share or downloads on a metered connection, not even what you start. Browsing, searching and reading a book already open stop too. Folders from other apps are left to their app, and addresses handed to your browser (a site search, feedback) to the browser.
- **Limited** (default): every **Skip on metered connections** choice ticked.
- **Full**: none ticked.

Changing **Skip on metered connections** or **Actions I start on metered connections** by hand lifts None. The preset then shows Limited with every choice ticked, Full with none, else Custom.

### Skip on metered connections

**Skip on metered connections** picks which optional network work waits on a metered connection. The choices, all on by default:

- thumbnails from shares
- reading books on shares to find duplicates
- preloading pages from shares: pages beyond those shown, and the next chapter in a strip
- automatic model or detector downloads
- any network use you didn't start

Reading to find duplicates covers exact copies and similar books.

### Actions I start on metered connections

What opening a book on a share, a paste to or from a share, downloading a book of an online catalog, converting books on a share, Download and Compare do on a metered connection:

- **Block**: they don't run, and say so.
- **Ask** (default): opening a book larger than **Large book size** asks first (Open anyway or Cancel), as does a paste, a book's download or a Convert moving more than that over the connection ([Move and Copy](file-operations.md#metered-connections), [Convert](file-operations.md#books-on-shares)). A model download larger than it waits, saying so; Download, or choosing the model again, downloads it. Compare runs: its note already says it reads share books.
- **Allow**: they always run.

An operation that waited its turn in the queue is judged again as it comes, and before each of its items ([Move and Copy](file-operations.md#metered-connections)).

Browsing and searching shares run under Limited and Full. Books in folders from other apps open as on the device: their app decides.

**Large book size** (100 MB by default) sits next to it; only Ask uses it.

### Slow shares

Each share has a **Speed**: Auto, Fast or Slow.

Auto measures the share's real reads:

- the median throughput of long reads, timed while any is under way
- the median wait for short reads' first byte, so one disk spinning up does not count

Auto counts the share slow below 2 MB/s or over 1 s to the first byte. The share's form shows what it measured.

**Skip on slow shares** works like the metered choices. By default it skips reading books to find duplicates, preloading pages, and thumbnails of books not on screen.

A change to either reaches an open book's read-ahead and scans at once.
