# Privacy

- No ads, no analytics, no tracking, no account.
- Works offline. The app goes online only for what is listed here.
- Every server asked sees your IP address.

## What goes online

- **Network shares you add:** the app signs in with the user and password you entered, and lists and reads folders and books there, in the background too (thumbnails and page counts, for example). It writes there only for file operations you start, and to clean up after ones that were cut off.
- **Internet Archive:** once you add it as a library, archive.org is asked for what you browse, search for and read there, and for thumbnails of its books in your lists. It is told the app's name and version, which it requires of apps; nothing about your device or library. Books come from archive.org's own servers only.
- **OPDS catalogs you add:** the server is asked for what you browse, search for and read there, with the user and password you entered, and for thumbnails of its books in your lists. What its links name on other servers is fetched there, without your sign-in. No reading progress is sent.
- **Folders from other apps:** the app that serves one, such as a cloud drive, may go online when Emanata lists or reads it.
- **Models:** GitHub and Hugging Face, and the file servers they redirect to, are asked for the models you choose and, the first time a cover needs it, the 2.4 MB cover text detector (to tell a wraparound cover's front or a book's reading direction). By default nothing downloads without your OK (Settings → Image processing → Model downloads).
- **Search sites' icons:** when a list of search sites opens, the sites turned on are asked for their icons. Six are on at first: League of Comic Geeks, ComicVine, Grand Comics Database, MangaUpdates, AniList and Goodreads. Turn them off in Settings → Library → [Search sites](docs/settings.md#search-sites).
  - Asked for: the home page, `/favicon.ico` and the icon files the page names, which may be on another server. Never what you search for.
  - They are kept, and asked for again after 90 days (after 7 where a site had none).
  - `.onion` sites are never asked.
  - Site icons from DuckDuckGo (off by default) asks DuckDuckGo for the icons of public sites without one, and so tells it those sites.
- **Searching a site:** what you search for goes to that site, in your browser or over the app (Custom Tabs, run by your browser). The browser may tell the site that the search came from this app.
- **Links and feedback:** links in the app open in your browser, and only `http` and `https` ones. About's feedback buttons open a GitHub issue there, prefilled with the app version and, depending on the button, the Android version, device, screen and app language. Nothing is submitted unless you do it.

Metered connections have their own limits: Settings → Network. They do not cover your browser, or the apps that serve folders.

### Encryption

- Outside your own network, WebDAV, catalogs, icons and downloads use HTTPS only.
- Within it, WebDAV shares and OPDS catalogs may use plain HTTP, after a warning that anyone on the same network can read the password or a key in a catalog's address, and search sites' icons may too.
- SMB is encrypted where the server or share requires it, and always with a share's **Always encrypt** on.

## What other apps get

- Only what you share or open with them: a title, cover, page or book. They read a shared book through Emanata, and cannot change it. Its link expires after a week, or when you remove the network share it is on.
- Titles shared with a cover or file are also copied to the clipboard.

## What stays on the device

| Kept | To delete it |
|---|---|
| Favorites, history, bookmarks, read and Dropped marks, your choices for books and folders, links to shared books, file and page names of books opened | Settings → Data → Clear library data |
| Reading statistics | Settings → Data → Reading statistics → Clear |
| Thumbnails, previews, processed pages, facts about books, folder lists of shares, copies of books from shares and catalogs | Settings → Data → Clear cache |
| Settings | Settings → Data → Reset all settings |
| Your own themes, background pictures (copies without location or other metadata) | Settings → Theme |
| Shares and catalogs, with the titles and addresses of books listed in a catalog | Locations: long-press one and remove it |
| Models, downloaded or imported | Settings → Image processing → Models |
| Pages and covers shared | The app deletes them when it starts, once 10 minutes old |
| Unfinished file operations and results not shown yet, with names of books | The app deletes them once finished or shown; for one cut off on a share, once its folder is opened again |
| The last folder browsed, free space of locations, search sites' icons, speeds measured on the device, what you last picked or folded in the app's screens, the last book opened from another app | Android's Clear storage for the app |

Android's Clear storage, or uninstalling the app, deletes all of it. Some of the clearing is hidden while **Keep it simple** is on.

Clear library data leaves the page counts of books read both online and from a file, without their names, and the paths of favorite folders until Favorites next loads.

- Passwords, and the part of an OPDS address after the server, are sealed with a key in the Android Keystore. Server names, folders and user names are not.
- Image processing: pages and covers are never uploaded.
- Notifications name the book or folder being worked on. A lock screen set to hide private content shows them without names.

Removing a share or catalog also deletes what was cached of it. Its favorites, history and bookmarks stay unless you choose to forget them too.

Android's cloud backup is off for the app. A direct transfer to a new device may copy its data, but not shares and catalogs.

## Your files

- They change only through operations you start: move, rename, delete, convert, embed. The app also cleans up after its own operations that were cut off.
- It makes the folders `!Converted` and `!Downloaded` for books it converts or downloads, and `Pictures/Emanata` for pages you save.
- A converted book holds a mark that names Emanata and what was done ([format](docs/file-operations.md#conversion-mark)).
- **Embed metadata** also writes into the book: its reading direction, thumbnail, spread choices and which pages join, with the app's version and the date. Never your history, bookmarks or favorites ([details](docs/file-operations.md#embed-metadata)).

Whoever gets such a book can read these.

## Backups

- Made only when you export one, to a file you choose.
- Holds your favorites, history, bookmarks, read and Dropped marks, choices for books and folders, statistics, settings, network shares, catalogs and background pictures.
- To recognize copies, also holds the file name, page names and a hash of its ComicInfo or names for each book opened that has any of these.
- Passwords, and the part of an OPDS address after the server, are sealed. "Without passwords" leaves them out. The export says what stays readable.
- Everything else is unencrypted, also with "Without passwords": book names and folders, and the servers, folders and user names of your shares and catalogs.
- With a backup password, the sealing key is made from it: whoever has the file and the password can open them, on any device. The password is not stored.
- Without one, the key is made from the device ID Android gives the app (`ANDROID_ID`), which is used for nothing else. This protects them only weakly. What is sealed opens only on the same device, and no longer after a factory reset or in an Emanata signed with another key.

## Permissions

Each permission and its reason: [README](README.md#permissions).
