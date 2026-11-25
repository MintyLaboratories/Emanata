# Architecture

## Notes

- `minSdk 26`, `targetSdk 34`.
- AVIF decodes through libavif and dav1d on every Android version, layered
  (progressive) files included. Colors follow the file's CICP; an ICC profile is
  not read. The x86_64 build (emulators) has no dav1d assembly.
- Zoom: `LanczosShader` (AGSL) draws while the gesture moves; `DetailTile`,
  `DetailStore` and `PageSource.loadDetail` re-render the settled view.
- Fit changes are timed: `adb logcat -s ResizeTiming` prints the ms to the
  first frame and to the last exact bitmap; Perfetto shows the same as the
  async slices "Resize shown" and "Resize exact" (Android 10+, debug and bench
  builds).
- On a fit change the bitmap on screen stands in at the new size until the
  exact Lanczos3 rendering replaces it: enlarged through the GPU Lanczos3
  shader, shrunk bilinear. Shrinking through the shader at source size would
  alias, and the stand-in shows only for a fraction of a second.
- The archive/PDF backends (`SevenZFile`, libarchive's readers, `PdfRenderer`) keep
  per-instance decode state and are **not thread-safe**. Because the page grid
  loads the current page and its neighbors concurrently, all access to these
  backends is serialized on the reader or source instance (`@Synchronized`).
- Page/thumbnail decode failures are logged (`ArchiveSource`, `PdfSource`,
  `PageAdapter`, `ThumbAdapter`, `ViewerActivity`) instead of being silently
  swallowed.
- The file browser reloads the current folder on resume, so files added or
  removed outside the app appear without a manual refresh.

## Project layout

```
app/src/main/java/minty/emanata/
  App.kt                     application; applies theme + locale
  compact/                   Compact, Make compatible, Repack and Pack: Compactor
                             (flat CBZ), OutputMarks (comment marks), PageWork
                             (each page), PackFolders, LibJxl (JNI)
  data/                      Prefs, Library (history/bookmarks/favorites),
                             Thumbs, models
  files/                     FileSpace (device and shares), Transfer (copy/move
                             with checks), FileWork, FileClipboard
  ai/                        AI page processing: LibNcnn (JNI), TilePlan,
                             ModelProbe, TileEngine, Sessions, AiPages; models:
                             ModelCatalog, ModelStore + ModelDownloader,
                             ModelDownloads; TextDetector (wraparound
                             covers' text; PP-OCR) + DetectorModel (its
                             download), CoverTextDetectors (its model's
                             arrivals), AiThresholds, GrayPages
  reader/                    PageSource implementations + factory, Filters,
                             Decoders (image decoding), BitmapUtils
  ui/                        ListActivity, ViewerActivity, Settings*, AboutActivity,
                             ModelsActivity (AI models),
                             CropActivity + CropView, PagesActivity + ThumbAdapter,
                             ZoomImageView, PageAdapter, BookAdapter
  util/                      Formats, NaturalOrder, FileUtils/Locales
```
