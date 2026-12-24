<img src="tools/icon/icon.png" alt="Emanata" width="96" align="right" />

# Emanata

Emanata is a comic and PDF reader for Android 8.0 and later, on 64-bit devices. It works offline and has no ads, no tracking and no account.

## Download

No APK is published yet. For now, the only way to get the app is to [build it yourself](#building).

## Moving from ComicReader

Emanata is based on [ComicReader](https://github.com/infinity6901/ComicReader) by infinity6901. It installs next to ComicReader, not over it. To bring your library across:

1. In ComicReader, open Settings → Your data and back up your library.
2. In Emanata, open Settings → Data and restore that file.

## What you can do

### [Find a book](docs/library.md)

<!-- Screenshot: docs/img/library-grid.png: the Browse tab as a grid of thumbnails. -->

- Browse folders as a list or a grid of thumbnails.
- Keep favorites, history and bookmarks, each in its own tab.
- Sort, filter and search, subfolders included.
- Spread two fingers on a comic to peek at its pages.
- Look a book up on comic sites (League of Comic Geeks, ComicVine, your own).
- Mark books you gave up on as Dropped.

<!-- Screenshot: docs/img/peek.png: a grid of pages growing out of a comic. -->

### [Read](docs/reader.md)

<!-- Screenshot: docs/img/reader-spread.png: two facing pages side by side. -->

- Left to right, right to left or top to bottom; page by page or as one long strip.
- Detects webtoons and right-to-left manga where the book gives it away.
- One page or two side by side. Spreads cut into two files are joined.
- Fit, zoom, auto-crop, color adjustments, page filters, a night filter and a screen brightness of its own.
- Auto-scroll, tap zones and volume keys.
- The next chapter opens by itself.

<!-- Screenshot: docs/img/reader-settings.png: the reader settings sheet. -->

### [Read from your network or online](docs/locations.md)

<!-- Screenshot: docs/img/network-share.png: a folder on a network share. -->

- SMB and WebDAV shares, most books read in place.
- Folders other apps serve, such as a cloud drive.
- The Internet Archive's comics and OPDS catalogs (Komga, Kavita and others). Read online or download.
- Share an archive.org link to Emanata to open its book.
- Limit or block network use on metered connections.

### [Manage your files](docs/file-operations.md)

<!-- Screenshot: docs/img/file-tools.png: the Convert actions for a selected book. -->

- Move, copy, rename, delete and share, on the device and on SMB and WebDAV shares.
- Compact: make books smaller without changing a pixel.
- Make compatible: convert pages to formats every reader app opens. Some may lose a little quality.
- Repack CBR, CB7 and CBT as CBZ. Pack folders of images into CBZ.
- Embed metadata: write direction, thumbnail and spread choices into a book's ComicInfo.xml.
- Find duplicate and similar books.

### [Clean up and enlarge pages](docs/ai-engine.md)

<!-- Screenshot: docs/img/ai-settings.png: Settings → Image processing with its two chains. -->

- Off until you turn it on. Runs on your device.
- Upscale pages, remove print dots, clean up JPEG artifacts.
- As you read, or a whole book into a new file.
- Quick cleanup filters and xBRZ, an upscaler for pixel art, are built in. Models download when needed, asking first by default. You can import your own.

### [Make it yours](docs/settings.md)

- Themes, your own colors, a background image and a narrow font.
- Settings can be searched. "Keep it simple" hides the advanced ones.
- In English, Spanish, French, German, Polish, Ukrainian, Korean, Japanese and Simplified Chinese, most of them [machine-translated](docs/translating.md).
- Back up your library and settings to a file.

## Formats

| Kind | Formats |
|---|---|
| Books | CBZ/ZIP, CBR/RAR (4 and 5), CB7/7Z, CBT/TAR, PDF, folders of images |
| Images | JPEG, PNG, GIF (first frame), BMP, WebP, AVIF, HEIF, JPEG XL, TIFF (first page), JPEG 2000 |

Books that need a password do not open, nor does EPUB. More: [Formats and rendering](docs/formats.md).

## Permissions

| Permission | Why |
|---|---|
| `MANAGE_EXTERNAL_STORAGE` ("All files access", Android 11+) | Open, move, rename, delete and convert comics in any folder, on SD cards and USB drives |
| `READ_EXTERNAL_STORAGE` (Android 8–10) | Open comics |
| `WRITE_EXTERNAL_STORAGE` (Android 8–10) | Move, rename, delete and convert comics, except on SD cards, which these versions let apps only read; save pages to Pictures |
| `INTERNET` | Everything under [Network use](#network-use) |
| `ACCESS_NETWORK_STATE` | Tell whether a connection is metered, or gone |
| `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_DATA_SYNC` | Go on with file operations, and let other apps read books you share with them, while Emanata is in the background |
| `POST_NOTIFICATIONS` (Android 13+) | Show that work, with Cancel or Stop, and how it ended |
| `WAKE_LOCK` | Keep the device awake during file operations |

Emanata asks for file access on the first launch (**Grant access** in Browse asks again), and for notifications at the first file operation or share.

## Network use

Emanata goes online only for:

- the network shares and online catalogs you add,
- image processing models, and a small cover text detector,
- the icons of search sites, six of them [on at first](docs/settings.md#search-sites).

Who is asked, and for what: [Privacy](PRIVACY.md). Found a security hole? [Report it privately](SECURITY.md).

## Building

Needs a JDK 17 or newer and the Android SDK:

```bash
./gradlew assembleDebug
```

Details, tests and release signing: [Development](docs/development.md). The numbers behind rendering choices: [Rendering constants](docs/rendering.md). Adding a language: [Translating](docs/translating.md).

## License

Emanata is free software under the [GNU GPL, version 3 or later](LICENSE), and so are contributions ([CONTRIBUTING.md](CONTRIBUTING.md)).

## Credits

- [ComicReader](https://github.com/infinity6901/ComicReader) by infinity6901, which Emanata is based on: [MIT License](LICENSE-MIT-upstream).
- The libraries, AI models and pictures used, with their authors and licenses: [THIRD-PARTY-NOTICES.md](THIRD-PARTY-NOTICES.md). The app lists them under Settings → About.
