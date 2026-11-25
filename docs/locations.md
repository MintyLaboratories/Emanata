# Locations and network shares

Where the file browser reads: the device, its folders and the network shares you add.

- Location bar below the tabs as tappable crumbs (`Device / Comics / Series`), roots
  named (`Device`, the SD card's label), at least 48 dp tall; back navigates up,
  never above a root. Going up keeps the deeper folders as gray **forward
  crumbs**; opening another folder drops them.
- A folder that no longer exists (crumb, favorite, History's Show in folder,
  startup location, folder picker) opens its nearest existing parent with a
  note; forward crumbs past it are dropped.
- **Locations:** the crumbs start with the app's icon in the theme's color
  (`[icon] / Device / Comics`); it opens a sheet of every
  location with its free space: the device, SD cards, **USB-OTG drives**
  (Android 11+, with all-files access) and network shares. Drives appear and
  disappear live; plugging one in opens the sheet with it highlighted (at once
  in the library, else on returning to it); pulling one out while a book on it
  is open closes the book and says why.
- **Start folder per location:** long-press the device or a share in the
  Locations sheet to pick the folder it opens at (its top by default); picking
  that location opens there. A startup folder on a share is waited for up to
  the **Network timeout**; after 2 s without an answer a dialog naming the share
  ("Waiting for Share A…") offers **Wait** (the list keeps spinning) or **Open
  device** (the device's start folder at once). When the timeout passes, or the
  share cannot be reached, the dialog closes and the device's start folder
  opens with a note. While the app is shown and that folder browsed,
  an unreachable share is asked again, less often each time (at most every
  5 min); a bar offers to open it once it answers, or says why it refused. A
  refused sign-in is never retried unasked.
- **Network shares (SMB 2/3 and WebDAV):** "Add network share…" in the
  Locations sheet asks SMB or WebDAV, then takes a name, a path, a user and a
  password; everything else is defaulted. SMB: the path is `host/share/folder`
  (`\\host\share` and `smb://` work too), the user `DOMAIN\user` or blank for
  a guest; port 445, the dialect negotiated, never SMB1, signing and
  encryption as the server requires. WebDAV (tested with rclone; other
  servers untested, and HTTPS needs a certificate Android trusts, so
  self-signed ones fail): the address is `https://host/folder` (`davs://` or a
  bare `host/folder` work too), signing in with Basic over HTTPS; plain
  `http://` only to private addresses (192.168.x.x, 10.x.x.x, 172.16–31.x.x,
  link-local, `.local` names), with a warning that the password then crosses
  the local network readable. Books are read with HTTP Range requests; a server without them
  sends whole files, so its books are always fetched to the cache first, and
  get their covers once fetched. WebDAV shares show a cloud in the sheet, SMB
  ones a server, with their free space when the server tells it (kept, and
  asked again when the share is opened, or when the sheet opens and it is over
  an hour old). Passwords are sealed with a key in the Android Keystore.
  Long-press a share in the sheet to edit or remove it; a blank password keeps
  the saved one only on the same server, and "Clear password" removes it.
  "Load thumbnails" (on by default) can be turned off per share for slow
  drives: covers already made still show. Removing a share can also forget
  its favorites, history and bookmarks (not ticked by default). A share is browsed like a drive: its name is the root crumb and
  the root of same-name labels; favorites, history, bookmarks, the startup
  location, sort, filter and peek work there. A folder browsed before shows
  at once as it was last listed (kept in memory and on disk), is listed again
  in the background, and changes in place only if something changed; item
  counts of its subfolders fill in after it shows, listing again only those
  whose time changed. Books are read in place, only the parts needed
  traveling: CBZ, CBT, and CBR and CB7 that are not solid, straight from
  their entries; a solid CBR or CB7 is streamed once, front to back, its pages
  kept as they are unpacked, so even a book of several GB opens without being
  downloaded whole. Long reads keep several requests in flight, over a second
  SMB connection too (one connection's window caps what a link with a long
  round trip carries), and a book streamed front to back has its next parts
  fetched ahead (not while battery saver holds back read-ahead, which also
  keeps to one connection, and only while memory allows); pages read at the
  same time take turns in shorter runs; walking an archive's headers stays in
  small reads. PDFs and loose images are fetched to a **Network cache**
  (Settings, 2 GB by default, which also holds the kept pages; least recently
  read first out) before the reader opens them; a PDF gets its cover once read.
  A server waking a sleeping disk is waited for: connecting, signing in,
  listing and each read wait up to the **Network timeout** (advanced setting,
  30 s by default);
  a book or page that shows nothing for 2 seconds while the reader's own
  requests go unanswered (covers and scans on the same share do not count)
  shows a spinner and "Waiting for network location…" until data arrives. A share that
  cannot be reached says so ("Not reachable") with a Retry, also over a folder
  shown as last listed; a refused sign-in is not tried again until you retry
  or edit the share, so a
  wrong password cannot lock the account; favorites and history show shares
  without waiting for the network, and a favorite folder there is sorted into
  its section once looked into (a spinner meanwhile). Items on shares can be
  renamed, deleted, moved and copied, and New folder works there too. An SMB connection stays signed in for 10
  minutes unused (30 while a book on it is open), echoed every 2 minutes so
  the server and network keep it, and is made again silently when it dropped;
  coming back to a share within that time signs in no more. Backups include
  the shares; their passwords are sealed with a key derived from the app's
  device ID, bound to the share's server and user, so a restore on the same
  device (even after a reinstall) keeps them, while on another device each
  share asks for its password when opened. "Without passwords" in the export
  leaves them out; a restore never replaces a password that works with one
  left out or older.
- **Metered connections and slow shares** (Settings → Network): **Skip on
  metered connections** picks which optional network work waits while the
  connection costs by the byte (mobile data always does): covers from
  shares, similar-books hashing on shares, read-ahead on shares (pages
  beyond those shown, and the next chapter in a strip), automatic
  model or detector downloads, or any network use you didn't start (all of
  them by default). Opening a book, a search, Download and Compare always
  run; Find duplicate files counts reading share files as hashing, and its
  Compare reads them anyway. **Warn before opening a large book on a metered connection** (on, 100
  MB by default) asks before a larger book on a share opens: Open anyway or
  Cancel. Each share has a **Speed**: Auto, Fast or Slow. Auto measures the
  share's real reads (median throughput of long reads, timed while any is
  under way, and median wait for short reads' first byte, so one disk
  spinning up does not count) and counts it slow below 2 MB/s or over 1 s to
  the first byte; the share's form shows what it measured. **On slow shares,
  skip** works like the metered choices (by default: background hashing,
  read-ahead beyond the page shown, and covers of books not on screen). A
  change to either reaches an open book's read-ahead and scans at once.
