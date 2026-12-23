<img src="tools/icon/icon.png" alt="Emanata" width="96" align="right" />

# Emanata

Emanata is a comic and PDF reader for Android.
It has no ads and works offline.
It is made for sharp pages, with many features and lots of settings.

## Download

No APK is published yet.
For now, the only way to get the app is to build it yourself: see [Building](docs/development.md#building).

## Moving from ComicReader

Emanata is based on [ComicReader](https://github.com/infinity6901/ComicReader) by infinity6901.
It installs next to ComicReader, not over it.
To bring your library across:

1. In ComicReader, open Settings → Your data and back up your library.
2. In Emanata, open Settings → Your data and restore that file.

## A short tour

### [Your library](docs/library.md)

<!-- Screenshot: docs/img/library-grid.png: the Browse tab as a grid of covers. -->

- Browse your folders as a list or as a grid of covers.
- Four tabs: Browse, Favorites, History and Bookmarks.
- Sort and filter each tab.
- Look a book up on comic sites (League of Comic Geeks, ComicVine, your own) from the search field or a selected book.
- Spread two fingers on a comic to peek at its pages.

<!-- Screenshot: docs/img/peek.png: a grid of pages growing out of a comic. -->

### [Reading](docs/reader.md)

<!-- Screenshot: docs/img/reader-spread.png: two facing pages side by side. -->

- Opens CBZ, CBR, CB7, CBT and PDF files, and folders of images.
- Reads WebP, JPEG XL, AVIF, TIFF, JPEG 2000 and more: [formats and rendering](docs/formats.md).
- Left to right, right to left or top to bottom; page by page or as one long strip.
- Two pages side by side, if you want.
- Pages are scaled with care, so they stay sharp when you zoom.
- Every reading option is in one sheet.

<!-- Screenshot: docs/img/reader-settings.png: the reader settings sheet. -->

### [Network shares](docs/locations.md)

<!-- Screenshot: docs/img/network-share.png: a folder on a network share. -->

- Read straight from SMB or WebDAV shares on your network.
- Add a folder another app serves (a cloud drive, a file manager) through Android's folder picker.
- Browse the Internet Archive's comics, or an OPDS catalog (Komga, Kavita and others), and read without downloading.
- Share an archive.org link to open its book at its page, and download books to read offline.
- Keep mobile data in check: skip background work, block or ask before what you start, or use none at all.

### [Tidy up your books](docs/file-operations.md)

<!-- Screenshot: docs/img/file-tools.png: the Convert actions for a selected book. -->

- Make books smaller without changing a pixel (Compact).
- Convert books so every reader opens them (Make compatible).
- Turn folders of images into CBZ books (Pack).
- Write reading direction, thumbnail and spread choices into books' ComicInfo.xml (Embed metadata).
- Find duplicate books.
- Back up your library and settings to a file.

### [AI page processing](docs/ai-engine.md)

<!-- Screenshot: docs/img/ai-settings.png: Settings → AI processing with its two chains. -->

- Off until you turn it on.
- Upscales pages. Removes dot patterns and cleans up compression artifacts once you pick a model for those steps.
- Runs on your device. The models are not in the app: they download when needed, asking first by default. Three quick JPEG cleanups (Emanata Quick, Emanata Quick Manga, Emanata Quick Smooth) and a quick descreen are built in.
- Offers a quick cleanup for folders of low-quality JPEG pages.
- Tells you when it can't keep up with your reading pace.

### [Settings](docs/settings.md)

- Search every setting by name.
- "Keep it simple" hides the advanced ones.

Each heading above links to its page of the reference manual in [docs/](docs).
For translators: [Translating](docs/translating.md).
For developers: [Development](docs/development.md) and [Rendering constants](docs/rendering.md).

## Privacy

Emanata has no ads, no analytics and no tracking.
It goes online only to read the network shares and the online catalogs you add, to download the AI models you choose and a small cover text detector, and for the icons of the search sites you enable; details in [PRIVACY.md](PRIVACY.md).

## License

Emanata is free software under the [GNU GPL, version 3 or later](LICENSE), and so are contributions ([CONTRIBUTING.md](CONTRIBUTING.md)).\
Parts come from [ComicReader](https://github.com/infinity6901/ComicReader), under the [MIT License](LICENSE-MIT-upstream).\
Other components keep their own licenses: [THIRD-PARTY-NOTICES.md](THIRD-PARTY-NOTICES.md).
