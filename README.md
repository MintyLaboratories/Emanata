<img src="tools/icon/icon.png" alt="Emanata" width="96" align="right" />

# Emanata

Emanata is a comic and PDF reader for Android tablets and phones: modern, good-looking, highly configurable and free. No ads, no tracking, no account, nothing to unlock. It opens the books you have: on the device, on your network or in an online catalog.

What sets it apart:

- **Image quality, without compromises.** Lanczos scaling with a choice of filters, sharpening and color adjustments. Neural clean up, descreen and upscale in real time.
- **Unparalleled performance.** Universal and per-device optimizations, from low-level fine-tunes to outright switching decoders.
- **Smart paging.** Spreads stay together. Pages are paired by their numbers and by pictures that run across them. Automatic reading direction. Content recognition.
- **Online catalogs.** OPDS and the Internet Archive open next to your own folders and network shares.
- **Uncommon image formats.** JPEG XL, AVIF and JPEG 2000 open like any other, and properly. Yes, even that weird layered AVIF book.
- **Conversion.** Shrink books without changing a pixel, convert them to formats every reader app opens, or enlarge their pages.
- **Sensible settings.** All on one screen you can search, the advanced ones hidden until you want them. What you need while reading is in the reader too.
- **Free and libre open-source.** No payments, subscriptions, ads, spying, nagging, or limits.

What it isn't: a library manager. It tracks files and your progress, but not series or pulls. It doesn't open EPUB or books that need a password, and doesn't sync your place between devices.

## Features

### [Find a book](docs/library.md)

<img src="docs/img/view-ring.webp" alt="The library as a list, with the view ring open over it" width="400" />

- Browse folders as a list or a grid of thumbnails.
- Favorites, history and bookmarks tabs.
- Sort, filter and search.
- Hold the grid/list button to change size, details and sort order ([view ring](docs/file-operations.md#view-ring)).
- Spread two fingers on a comic to peek at its pages.
- Look a book up on comic sites, such as League of Comic Geeks and ComicVine, or your own.
- Mark books you gave up on as Dropped.

<img src="docs/img/search-sites.webp" alt="A search in the library, with the list of comic sites to search instead" width="640" />

### [Read](docs/reader.md)

- Left to right, right to left or top to bottom; page by page or as one long strip.
- Webtoons and right-to-left manga are detected by metadata and image seams.
- One page or two side by side. Spreads cut into two files can be joined.
- Fit, zoom, auto-crop, color adjustments, page filters, a night filter and a screen brightness of its own.
- Auto-scroll, tap zones and volume key page flipping.

<img src="docs/img/reader-settings.webp" alt="Two pages side by side, with the reader settings open" width="640" />

### [Read from your network or online](docs/locations.md)

- SMB (2 and 3) and WebDAV shares.
- Folders other apps serve, such as a cloud drive; read-only.
- OPDS catalogs (tested with Komga) and the Internet Archive's comics and texts. Read online or download.
- Share an archive.org link to Emanata to open its book.
- Limit or block network use on metered connections.

### [Manage your files](docs/file-operations.md)

<img src="docs/img/file-tools.webp" alt="A selected book with the Convert actions open" width="400" />

- Move, copy, rename, delete and share, on the device and on shares.
- Compact: make books smaller without changing a pixel. Older reader apps may not open the result; Make compatible reverses it _without loss_. Yes, even JPG!
- Make compatible: convert pages to formats every reader app opens. Lossy AVIF, HEIF, JPEG XL and JPEG 2000 pages lose a little quality.
- Repack CBR, CB7 and CBT as CBZ. Pack folders of images into CBZ.
- Embed metadata: write direction, thumbnail and spread choices into a book's ComicInfo.xml.
- Find duplicate and similar books.

### [Computer, enhance](docs/ai-engine.md)

<img src="docs/img/image-processing.webp" alt="The image processing settings, with a chain of models for manga and one for everything else" width="400" />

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

The comics in the pictures: [Pepper&Carrot](https://www.peppercarrot.com) by David Revoy, [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/).

## Formats

| Kind | Formats |
|---|---|
| Books | CBZ/ZIP, CBR/RAR (4 and 5), CB7/7Z, CBT/TAR, PDF, folders of images |
| Images | JPEG, PNG, GIF (first frame), BMP, WebP, AVIF, HEIF, JPEG XL, TIFF (first page), JPEG 2000 |

Limits and details: [Formats and rendering](docs/formats.md).

## Requirements

- Android 8.0 or later on a 64-bit device.
- Android 11 or later for USB drives, for changing files on SD cards, and for themes other than the default.
- For image processing with neural networks, patience or a fast device: on the tablet they were measured on, a page of 1000 × 1500 pixels takes from under a second to about half a minute, depending on the model.

No APK is published yet: [build it yourself](#building).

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

## License & credits

- Emanata is free software under the [GNU GPL, version 3 or later](LICENSE), and so are contributions ([CONTRIBUTING.md](CONTRIBUTING.md)). The built app and xBRZ are both licensed under version 3 only.
- [ComicReader](https://github.com/infinity6901/ComicReader) by infinity6901, which planted the seed and inspiration for Emanata: [MIT License](LICENSE-MIT-upstream).
- The libraries, models and pictures used, with their authors and licenses: [THIRD-PARTY-NOTICES.md](THIRD-PARTY-NOTICES.md). The app lists them under Settings → About.
