<img src="tools/icon/icon.png" alt="Emanata" width="96" align="right" />

# Emanata

Emanata is a comic and PDF reader for Android tablets and phones. It opens the books you have: on the device, on your network or in an online catalog. No ads, no tracking, no account.

What sets it apart:

- **Books stay where they are.** Most open straight from a network share or catalog, without a download first.
- **Exact scaling.** Each page is scaled to the size it fills on the screen, pixel for pixel.
- **Spreads stay together.** Pages are paired by their numbers and by pictures that run across them.
- **Uncommon image formats.** JPEG XL, AVIF and JPEG 2000 open like any other.
- **Smaller books, same pixels.** Compact shrinks a book without loss.

What it isn't: a library manager. It shows your folders as they are and keeps no database of series. It doesn't open EPUB or books that need a password, and doesn't sync your place between devices.

## Features

### [Find a book](docs/library.md)

<!-- Screenshot: docs/img/library-grid.png: the Browse tab as a grid of thumbnails. -->

- Browse folders as a list or a grid of thumbnails.
- Favorites, history and bookmarks, each in its own tab.
- Sort, filter and search, subfolders included.
- Hold the grid/list button to change size, details and sort order ([view ring](docs/file-operations.md#view-ring)).
- Spread two fingers on a comic to peek at its pages.
- Look a book up on comic sites, such as League of Comic Geeks and ComicVine, or your own.
- Mark books you gave up on as Dropped.

<!-- Screenshot: docs/img/peek.png: a grid of pages growing out of a comic. -->

### [Read](docs/reader.md)

<!-- Screenshot: docs/img/reader-spread.png: two facing pages side by side. -->

- Left to right, right to left or top to bottom; page by page or as one long strip.
- Webtoons and right-to-left manga are detected where the book gives it away.
- One page or two side by side. Spreads cut into two files are joined.
- Fit, zoom, auto-crop, color adjustments, page filters, a night filter and a screen brightness of its own.
- Auto-scroll, tap zones and volume keys.
- The next chapter opens by itself.

<!-- Screenshot: docs/img/reader-settings.png: the reader settings sheet. -->

### [Read from your network or online](docs/locations.md)

<!-- Screenshot: docs/img/network-share.png: a folder on a network share. -->

- SMB (2 and 3) and WebDAV shares.
- Folders other apps serve, such as a cloud drive; read-only.
- OPDS catalogs (tested with Komga) and the Internet Archive's comics and texts. Read online or download.
- Share an archive.org link to Emanata to open its book.
- Limit or block network use on metered connections.

### [Manage your files](docs/file-operations.md)

<!-- Screenshot: docs/img/file-tools.png: the Convert actions for a selected book. -->

- Move, copy, rename, delete and share, on the device and on shares.
- Compact: make books smaller without changing a pixel. Older reader apps may not open the result; Make compatible reverses it without loss.
- Make compatible: convert pages to formats every reader app opens. Lossy AVIF, HEIF, JPEG XL and JPEG 2000 pages lose a little quality.
- Repack CBR, CB7 and CBT as CBZ. Pack folders of images into CBZ.
- Embed metadata: write direction, thumbnail and spread choices into a book's ComicInfo.xml.
- Find duplicate and similar books.

### [Clean up and enlarge pages](docs/ai-engine.md)

<!-- Screenshot: docs/img/ai-settings.png: Settings → Image processing with its two chains. -->

Off until you turn it on. It runs on your device, as you read or on a whole book into a new file.

| | Built in, no neural network | Neural networks, downloaded when needed |
|---|---|---|
| Clean up | Emanata Quick, for JPEG artifacts | OpenComic AI, waifu2x, Anime4K |
| Remove print dots | Emanata Quick Descreen | OpenComic AI |
| Enlarge | xBRZ, for pixel art | waifu2x, OpenComic AI, Real-ESRGAN, LSDIR, CuNNy, ArtCNN, Anime4K |

You can import your own ncnn models.

### [Make it yours](docs/settings.md)

- Themes, your own colors, a background image and a narrow font.
- Settings can be searched. "Keep it simple" hides the advanced ones.
- Ten languages: English, English (Pirate), and [machine translations](docs/translating.md) into Spanish, French, German, Polish, Ukrainian, Korean, Japanese and Simplified Chinese.
- Back up your library and settings to a file.

## Formats

| Kind | Formats |
|---|---|
| Books | CBZ/ZIP, CBR/RAR (4 and 5), CB7/7Z, CBT/TAR, PDF, folders of images |
| Images | JPEG, PNG, GIF (first frame), BMP, WebP, AVIF, HEIF, JPEG XL, TIFF (first page), JPEG 2000 |

Limits and details: [Formats and rendering](docs/formats.md).

## Requirements

- Android 8.0 or later on a 64-bit device.
- Android 11 or later for USB drives, for changing files on SD cards, and for themes other than the default.
- For image processing with neural networks, patience or a fast device: on the tablet they were measured on, a page of 1000 × 1500 pixels takes from under a second to about 15 seconds, depending on the model.

No APK is published yet: [build it yourself](#building).

### Moving from ComicReader

Emanata installs next to [ComicReader](https://github.com/infinity6901/ComicReader), the app it's based on, not over it. To bring your library across:

1. In ComicReader, open Settings → Your data and back up your library.
2. In Emanata, open Settings → Data and restore that file.

## Privacy

- Emanata goes online only for:
  - the network shares and online catalogs you add,
  - image processing models and a small cover text detector, asking first by default,
  - the icons of search sites, six of them [on at first](docs/settings.md#search-sites).
- It sends no reading history or progress, though a share or catalog sees what you open there. Pages are processed on the device.
- Your files change only through operations you start.
- A backup is readable by anyone who has the file, except for passwords and catalog keys.

Who is asked for what, and what is stored where: [Privacy](PRIVACY.md). Found a security hole? [Report it privately](SECURITY.md).

## Permissions

| Permission | Why |
|---|---|
| `MANAGE_EXTERNAL_STORAGE` ("All files access", Android 11+) | Open, move, rename, delete and convert comics in any folder, on SD cards and USB drives |
| `READ_EXTERNAL_STORAGE` (Android 8–10) | Open comics |
| `WRITE_EXTERNAL_STORAGE` (Android 8–10) | Move, rename, delete and convert comics, except on SD cards, which these versions let apps only read; save pages to Pictures |
| `INTERNET` | Only what [Privacy](#privacy) lists |
| `ACCESS_NETWORK_STATE` | Tell whether a connection is metered, or gone |
| `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_DATA_SYNC` | Go on with file operations, and let other apps read books you share with them, while Emanata is in the background |
| `POST_NOTIFICATIONS` (Android 13+) | Show that work, with Cancel or Stop, and how it ended |
| `WAKE_LOCK` | Keep the device awake during file operations |

Emanata asks for file access on the first launch (**Grant access** in Browse asks again), and for notifications at the first file operation or share.

## Building

Needs a JDK 17 or newer and the Android SDK with its NDK and CMake:

```bash
./gradlew assembleDebug
```

Versions, tests and release signing: [Development](docs/development.md). The numbers behind rendering choices: [Rendering constants](docs/rendering.md). Correcting or adding a language: [Translating](docs/translating.md).

## License

Emanata is free software under the [GNU GPL, version 3 or later](LICENSE), and so are contributions ([CONTRIBUTING.md](CONTRIBUTING.md)). The built app falls under version 3 alone, as xBRZ in it does.

## Credits

- [ComicReader](https://github.com/infinity6901/ComicReader) by infinity6901, which Emanata is based on: [MIT License](LICENSE-MIT-upstream).
- The libraries, models and pictures used, with their authors and licenses: [THIRD-PARTY-NOTICES.md](THIRD-PARTY-NOTICES.md). The app lists them under Settings → About.
