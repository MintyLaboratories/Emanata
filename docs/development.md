# Development

Notes on the code, the project layout, how to build and test the app, and its benchmarks.

## Notes

- `minSdk 26`, `targetSdk 34`, `compileSdk 37`.
- AVIF decodes through libavif and dav1d on every Android version, layered (progressive) files included. Colors follow the file's CICP; an ICC profile is not read. The x86_64 build (emulators) has no dav1d assembly.
- Zoom: `PageShader` (AGSL, Android 13+) draws while the gesture moves; `DetailTile`, `DetailStore` and `PageSource.loadDetail` re-render the settled view.
- Fit changes are timed: `adb logcat -s ResizeTiming` prints the ms to the first frame and to the last exact bitmap; Perfetto shows the same as the async slices "Resize shown" and "Resize exact" (Android 10+, debug and bench builds).
- A page turn in Perfetto (debug and bench builds): "turn" holds "page changed", "page laid out" (the page turned to, bound and placed) runs right after it, all before the turn's frame; "follow page" (AI work, seam checks, the toolbar) and "page N to GPU" (the pages beside the one read, handed over ahead) come after it. A "Texture upload" inside the turn's own frame means the page was not there yet.
- Why AI work on the next screen waits: `adb logcat -s AiAhead ReaderAi` (debug and bench builds). A line comes each time the reason changes: the item read, the pages wanted, the next screen's pages (`absent`, `decoding`, `cached`, `processed`), the read-ahead pages still decoding, auto-crop measures, and the queue (`paused`, `waiting` = put off, the page running, pages done). Also `paused`/`resumed` as the reader hides and shows, and `page N decode stopped` for a decode that ended without a bitmap. A last line that still lists a decode or measure while nothing more comes is a wait that never ended.
- On a fit change the bitmap on screen stands in at the new size until the exact Lanczos3 rendering replaces it: enlarged through the GPU Lanczos3 shader, shrunk bilinear. Shrinking through the shader at source size would alias, and the stand-in shows only for a fraction of a second.
- The archive/PDF backends (`SevenZFile`, libarchive's readers, `PdfRenderer`) keep per-instance decode state and are **not thread-safe**. Because the page grid loads the current page and its neighbors concurrently, all access to these backends is serialized on the reader or source instance (`@Synchronized`).
- Page/thumbnail decode failures are logged (`ArchiveSource`, `PdfSource`, `PageAdapter`, `ThumbAdapter`, `ViewerActivity`) instead of being silently swallowed.
- The file browser reloads the current folder on resume, so files added or removed outside the app appear without a manual refresh.

## Project layout

```
app/src/main/java/minty/emanata/
  App.kt                     application; applies theme + locale
  theme/                     theme presets: Oklab, ThemeDerivation
                             (key colors to every role), ThemePresets, ThemeStore,
                             ThemeJson; LiveTheme lays a preset over the color
                             resources (ColorTable: a resources.arsc for a
                             ResourcesLoader) in each ThemedActivity.
                             UiFont: the app's font. Text styles name
                             ?attr/uiFont or ?attr/uiFontMedium
                             (res/values/text_styles.xml), never a family.
                             Background images: ThemeBackground,
                             BackgroundArt (the app's drawings, drawn by code),
                             BackgroundImages (private copies of pictures),
                             BackgroundPlacement, BackgroundRenderer,
                             BackgroundVeil (text contrast over them)
  compact/                   Compact, Make compatible, Repack, Pack and Upscale: Compactor
                             (flat CBZ), OutputMarks (comment marks), PageWork
                             (each page), UpscaleWork (each page through the AI
                             models), UpscaledPages (finished ones), NewPages (what
                             is known of a new book's pages), PackFolders,
                             LibJxl (JNI)
  data/                      Prefs, Library (history/bookmarks/favorites),
                             Thumbs, models
  meta/                      ComicInfo.xml writing, Emanata's own data in books
                             (EmanataData), PagesHash
  net/                       network shares (SmbFs, DavFs) and other apps' folders
                             (DocFs) behind RemoteFs; Remotes, ShareStore, WebClient,
                             WebGuard, NetPolicy (metered and slow connections),
                             SiteIcons
  catalog/                   online catalogs: ArchiveOrg, OpdsCatalog, CatalogFs,
                             CatalogDownloads
  files/                     FileSpace (device and shares), Transfer (copy/move
                             with checks), ShareUpload (books written to shares),
                             UpscaleJournal (Upscale runs to go on with),
                             FileWork, FileClipboard
  ai/                        Image processing: LibNcnn (JNI), TilePlan,
                             ModelProbe, TileEngine, Sessions, AiPages; models:
                             ModelCatalog, ModelStore + ModelDownloader,
                             ModelDownloads; TextDetector (wraparound
                             covers' text; PP-OCR) + DetectorModel (its
                             download), CoverTextDetectors (its model's
                             arrivals), AiThresholds, GrayPages
  reader/                    PageSource implementations + factory, Filters,
                             Decoders (image decoding), BitmapUtils
  ui/                        ListActivity, ViewerActivity, Settings*, AboutActivity,
                             ModelsActivity (Models),
                             CropActivity + CropView, PagesActivity + ThumbAdapter,
                             ZoomImageView, PageAdapter, BookAdapter
  util/                      Formats, NaturalOrder, FileUtils, Languages (those
                             offered) + Locales (the app's, its numbers and lists)
```

## Building

Requirements:

- A JDK to run Gradle: 17 or newer (JDK 25 verified). The app and its Kotlin compile for Java 17.
- Gradle 9.9.3 (the wrapper downloads it) and the Android Gradle plugin 9.4.1, which compiles Kotlin itself (Kotlin 2.3.21).
- The Android SDK (platform 37, build-tools 36.0.0; the build installs both once the SDK licenses are accepted), with NDK 30.0.16248370 and CMake 4.1.2.
- Memory: up to 3 GB for Gradle and 5 GB for the Kotlin compiler (`gradle.properties`), 2 GB for each test JVM.

The first build downloads the pinned libavif, dav1d, xxHash, libdeflate, libspng, libarchive and ncnn (with glslang) sources and libjxl's headers (checked against their SHA-256).

- libarchive comes from branch `emanata` of the fork [MadameMinty/libarchive](https://github.com/MadameMinty/libarchive), which reads solid RAR 4, at the commit and SHA-256 pinned in `app/src/main/cpp/LibarchivePin.cmake`; the host tests below build the same commit. `PatchLibarchive.cmake` there mends it: stored entries are checked too, as compressed ones are, a solid RAR 5 may begin with stored entries, and an entry in a RAR 5 volume that ends early fails.
- ncnn adds 8.6 MB to the APK for arm64-v8a and 7.5 MB for x86_64 (native libraries are stored uncompressed).

```bash
./gradlew assembleDebug
./gradlew assembleRelease   # R8-minified; signed when signing is set up (Release signing)
```

The debug APK is written to `app/build/outputs/apk/debug/app-debug.apk`, the release APK to `app/build/outputs/apk/release/app-release.apk` when signed, else `app-release-unsigned.apk` there.

On Windows, if no such JDK is on PATH:

```powershell
$env:JAVA_HOME = "<path to your JDK 25>"
$env:PATH = "$env:JAVA_HOME\bin;$env:PATH"
.\gradlew.bat assembleRelease
```

### Tests

Unit tests: `./gradlew testDebugUnitTest` (JVM, Robolectric 4.18.1). A class runs on SDK 34 (the target SDK) unless its `@Config` names another, with legacy graphics unless it asks for `@GraphicsMode(NATIVE)`, native SQLite, and the paused main looper, whose frames come every 15 ms. Test JVMs run with `--enable-native-access=ALL-UNNAMED`: conscrypt and Robolectric's native runtime load native libraries through `System::load`, which JDK 25 warns about and a later JDK blocks without it.

`ViewerActivityRandomReadingTest` reads made-up books by random steps, each checked against a small model of where it must lead. It runs a few fixed seeds; `-Demanata.reading.minutes=13 -Demanata.reading.seed=1000 -PtestHeap=5g` searches from that seed on, shortens what fails and lists it in `app/build/random-reading.txt`.

Native logic that needs no Android has host tests in `app/src/test/cpp`, built with CMake and a C and C++ compiler on Linux or WSL. They cover:

- the JPEG XL thread pool,
- the lossy JPEG XL encoder, only where pkg-config finds libjxl 0.12,
- the GPU resampler's chunk order,
- RCAS's plain C path,
- the plan of a model's shared GPU buffers, and their allocator on a stand-in for ncnn's pool (its barriers on a real GPU are not covered),
- libarchive's RAR readers on the CC0 RAR test files,
- the PNG decoder against libpng and zlib, under the address and undefined behavior sanitizers: every color type, depth and interlacing, and files cut and damaged at every byte. `png_page_test <folder>` also checks the PNG files of a folder, such as [PngSuite](http://www.schaik.com/pngsuite/).

```bash
cmake -S app/src/test/cpp -B build/native-test && cmake --build build/native-test && ctest --test-dir build/native-test
```

### Random file operations

`RandomFileOperationsTest` queues random copies, moves, renames, deletes and conversions of made-up books on the device, a card and three shares, and crosses them with cancels, lost shares, full storage, other programs and the app's end. After each, no content is lost, nothing is half made, and what is kept for books is still with them. The suite plays a few fixed seeds; these search longer, and repeat a failure by the line it prints:

```bash
./gradlew :app:testDebugUnitTest --tests '*RandomFileOperationsTest' -Demanata.files.runs=500 -Demanata.files.seed=1000
./gradlew :app:testDebugUnitTest --tests '*RandomFileOperationsTest' '-Demanata.files.replay=7: MOVE:12:KILL@3 DELETE:4'
```

### Live share tests

`LiveSharesTest` writes to real servers through the app's SMB and WebDAV clients: files of any size, taken, odd and overlong names, read-only, no-delete, full and encrypted shares, links, books open elsewhere, and a book replaced or moved while the connection is cut, or the server killed or frozen, at every step. `LiveShareJobsTest` does the same with whole jobs: Embed metadata and Pack. Both skip unless `EMANATA_LIVE_SHARES` names servers. With Docker running, this starts them in containers, reached on 127.0.0.1 only, runs both (about 40 minutes) and removes them:

```bash
tools/live-shares/run.sh          # or the servers named: samba oldsamba apache nginx rclone
```

- `run.sh start` leaves the servers running and prints `EMANATA_LIVE_SHARES`; `run.sh stop` removes them.
- Servers: Samba (`oldsamba` over SMB 2.0.2 alone), Apache mod_dav, nginx with its dav-ext module, and rclone.
- `LiveServer` takes no address but 127.0.0.1. What the servers print about refusals is in the test report's standard output.

### Random library data

`RandomLibraryDataTest` reads, marks, moves, converts, forgets, backs up and restores made-up books at random, by the app and behind its back, while a share and storage come and go, writes fail, the app ends and two threads write at once. After each step the library must hold what a small model of it says, no more and no less. The suite plays a few fixed seeds; these search longer, and repeat a failure by the line it prints:

```bash
./gradlew :app:testDebugUnitTest --tests '*RandomLibraryDataTest' -Demanata.library.runs=500 -Demanata.library.seed=1000
./gradlew :app:testDebugUnitTest --tests '*RandomLibraryDataTest' '-Demanata.library.replay=7: SET:12 RENAME:4'
```

A search ends after 11 minutes unless `-Demanata.library.minutes` says otherwise; `-Demanata.library.log` names a file that is told what it finds and did.

### Random conversions

`RandomConversionsTest` makes books of odd pages (JPEG, PNG, WebP, GIF, BMP, TIFF and stand-ins for JPEG XL, AVIF and JPEG 2000; turned, in color profiles, see-through, animated), names, nesting, ComicInfo.xml and other files, and converts them one job on top of another: Compact, Make compatible, Repack, Pack, Upscale with stand-in models and Embed metadata, while pages fail, storage runs full, jobs are canceled or the app ends. After each job every page must show what it did, in its order, all else in the book and all kept for its pages must still be there, and what the job tells must be so; a job that did not finish must leave all as it was, and the same job again must change nothing. The suite plays a few fixed seeds; these search longer, and repeat a failure by the line it prints:

```bash
./gradlew :app:testDebugUnitTest --tests '*RandomConversionsTest' -Demanata.conversions.runs=5000 -Demanata.conversions.seed=1000
./gradlew :app:testDebugUnitTest --tests '*RandomConversionsTest' '-Demanata.conversions.replay=7: COMPACT:12 COMPATIBLE:4'
```

A search ends after 11 minutes unless `-Demanata.conversions.minutes` says otherwise; `-Demanata.conversions.log` names a file that is told what it finds and did. JPEG XL itself is a stand-in here: what libjxl makes is checked on a device (`CompactCheckService`).

### Random walks through the screens

`RandomScreensTest` taps, holds and types on whatever the app shows, from the library to the reader and Settings, turns, resizes and darkens the device, changes its language, leaves and ends the app, and has other apps answer late. After each step nothing may have crashed, logged an exception or changed place, a tap must do something, and all that shows must be named for screen readers and in the app's language; closed screens must be let go of. The suite walks a few fixed seeds; these search longer, listing what they find in the file named, and repeat a failure from a file holding the seed and steps it prints:

```bash
./gradlew :app:testDebugUnitTest --tests '*RandomScreensTest' -Demanata.screens.minutes=13 -Demanata.screens.seed=1000 -Demanata.screens.log=found.txt
./gradlew :app:testDebugUnitTest --tests '*RandomScreensTest' -Demanata.screens.replay=steps.txt
```

When a screen is made again, dialogs held by a `DialogFragment`, those the walk lists as opened again (`KEPT`, such as Rename), and what was typed in any must come back. The app closes its other dialogs with their screen: the search counts them as "closes" and fails for none. A replay fails too where a step's view is not there.

### Random reading from shares

`RandomShareReadingTest` lists, opens, reads, samples and closes made-up books at random over SMB, WebDAV, an OPDS catalog and another app's folder, on servers in the same process, with two readers at once, the network cache trimmed and the network rules changed. Meanwhile the server replaces, renames and deletes files, drops and cuts short its answers, fails, or stops answering. Every page must be a whole page of one version of its book, no older than its listing; no part of a book may be kept as the whole; once the server is well, everything must read again; and no connection, lock, counted byte or stray file may be left. The suite plays a few fixed seeds; these search longer, telling of each run in the file named, and repeat a failure by the line it prints (`runs` repeats a replay too, as threads take turns as they like):

```bash
./gradlew :app:testDebugUnitTest --tests '*RandomShareReadingTest' -Demanata.shares.runs=500 -Demanata.shares.seed=1000 -Demanata.shares.log=found.txt
./gradlew :app:testDebugUnitTest --tests '*RandomShareReadingTest' '-Demanata.shares.replay=7: OPEN:12 READ:4:REPLACE@2'
```

- `REPLACE@2` is what crosses a step, at its third request.
- A search ends after 11 minutes unless `-Demanata.shares.minutes` says otherwise.
- Not checked, as nothing tells the app: a file written over in place over SMB or in another app's folder while it is open, one replaced by another of the same size and time, and one of a catalog that sends no Last-Modified.
- A WebDAV file sent without Last-Modified is listed anew each time it is opened, to tell whether it was replaced.
- A book that is a link on an SMB share is listed with the link's own time, so its Book ID is looked up anew only once the link itself changes.

### Test catalog

`tools/test-catalog/opds_server.py` (Python 3, standard library) serves a folder of comics as an OPDS 1.2 catalog on 127.0.0.1, to check online catalogs on a device: `adb reverse tcp:4453 tcp:4453` lets the device reach it there. It can ask for a password, list a series page by page, answer slowly, send files whole and leave books out of its latest list. See its `--help`; its tests run with `py -m unittest discover tools/test-catalog`.

### Lint

`./gradlew lintDebug` runs every check and fails on errors; the report is `app/build/reports/lint-results-debug.html`. CI runs it after the tests.

- `NewApi` and the [translation checks](translating.md#what-is-checked) are fatal: `lintVitalRelease` and `lintVitalBench` run them, so `assembleRelease` and `assembleBench` fail on a call above `minSdk 26` outside a version check, or on an unfinished language.
- Raised to errors, so `lintDebug` fails on them: `StaticFieldLeak`, `InlinedApi`, `UnclosedTrace`, `DataExtractionRules`, `InsecureBaseConfiguration`, `UnusedResources`.
- Off in `app/lint.xml`, with the reason beside each: `UseKtx`, `Overdraw`, `NewerVersionAvailable`, `GradleDependency`, `AndroidGradlePluginVersion`, `IconMissingDensityFolder`.
- Left as warnings: suggestions that would change behavior or looks. `NotifyDataSetChanged` (every row changes there, and finer events would animate), `OldTargetApi`, `SmallSp` (the badges on thumbnails), `TooManyViews`, `UseCompoundDrawables`.
- Findings that are wrong or deliberate are suppressed where they occur (`@SuppressLint`, `tools:ignore`) with the reason beside them; `app/lint.xml` holds the rest. There is no baseline.

### Continuous integration

GitHub Actions, on Ubuntu; actions pinned by commit SHA; read-only repository access.

- `.github/workflows/ci.yml` (pushes to main, pull requests, by hand): `assembleDebug`, `testDebugUnitTest` and `lintDebug` on JDK 25 (the test task may take 90 minutes, `-PtestTimeoutMin`; 30 by default), with the NDK and CMake versions read from `app/build.gradle.kts`. The wrapper JAR's checksum is validated, and the wrapper checks the Gradle distribution's. Gradle and Robolectric downloads are cached. Test and lint reports are uploaded when a run fails or is cut off (the job may take 150 minutes).
- `.github/workflows/release.yml` (tag `v<VERSION>`, e.g. `v1.0.0`): runs CI, then builds a signed `assembleRelease` without caches and keeps the APK, R8's `mapping.txt` and their SHA-256 sums as a workflow artifact. Nothing is published to a store.
- The release job reads four secrets, from the repository or from its `release` environment: `EMANATA_SIGNING_KEYSTORE_BASE64` (the keystore file, base64-encoded), `EMANATA_SIGNING_STORE_PASSWORD`, `EMANATA_SIGNING_KEY_ALIAS` and `EMANATA_SIGNING_KEY_PASSWORD`. A missing one fails the job.
- The job fails when the tag is not `v` + the contents of `VERSION`.

### Library checksums

`gradle/verification-metadata.xml` holds the SHA-256 of every library, plugin and tool Gradle downloads. A build stops at one that is missing or different.

After changing a version:

1. Write the new checksums, with an empty Gradle home so that nothing already downloaded is skipped:

   ```bash
   GRADLE_USER_HOME=build/gradle-home ./gradlew --write-verification-metadata sha256 :app:assembleDebug :app:lintDebug :app:assembleBench :app:assembleRelease :app:testDebugUnitTest --tests '*DocsTest'
   ```

2. After a new Android Gradle plugin, give `aapt2Systems` in `app/build.gradle.kts` the aapt2 version just written, and run it again: that adds the aapt2 of the other systems.
3. Check the diff: only what you changed, and what it needs, may be new. Delete the entries of old versions.

- Dependabot's pull requests for libraries fail until this is done on their branch.
- POM and module files are not checked: what they add is a library without a checksum, which stops the build.
- Sources and Javadoc, which only an IDE downloads, are trusted.
- Robolectric's Android JARs and the native sources are not Gradle's: CMake checks the sources against SHA-256 sums in the repository, Robolectric the JARs against sums from the same server.

### Version

The root `VERSION` file holds the version name, `MAJOR.MINOR` or `MAJOR.MINOR.PATCH` (minor and patch under 100). The version code is derived from it: `MAJOR * 10000 + MINOR * 100 + PATCH` (1.0.0 → 10000, 1.2.3 → 10203). Raise `VERSION` for each release; a commit always builds the same pair. About shows the version name.

### Release signing

Each of the four values comes from the first source that sets it (an empty or blank value counts as unset):

| Value | Environment variable | Gradle property | `keystore.properties` |
|---|---|---|---|
| Keystore file | `EMANATA_SIGNING_STORE_FILE` | `emanata.signing.storeFile` | `storeFile` |
| Keystore password | `EMANATA_SIGNING_STORE_PASSWORD` | `emanata.signing.storePassword` | `storePassword` |
| Key alias | `EMANATA_SIGNING_KEY_ALIAS` | `emanata.signing.keyAlias` | `keyAlias` |
| Key password | `EMANATA_SIGNING_KEY_PASSWORD` | `emanata.signing.keyPassword` | `keyPassword` |

- Gradle properties belong in the user's `~/.gradle/gradle.properties`, not the project's. `keystore.properties` sits in the project root; a relative `storeFile` is resolved from there.
- Keystores (`*.jks`, `*.keystore`, `*.p12`, `*.pfx`, `keystore/`) and `keystore.properties` are git-ignored; **never commit them**.
- None set: the release APK is built unsigned. Some but not all set: `assembleRelease` fails before compiling, naming the missing values (never their contents).
- `EMANATA_SIGNING_REQUIRED=true` (or `-Pemanata.signing.required=true`) makes an unsigned release an error too.

- Release uses `isMinifyEnabled = true` + `isShrinkResources = true` (R8).
- The proguard rules keep commons-compress whole so the reflection paths in the archive backends survive minification, and the classes native code calls back by name (libarchive's `LibArchive$Source`, among others).
- Release builds carry no trace sections: `BuildConfig.TRACES` is off there and `proguard-release.pro` drops the libraries' `android.os.Trace` calls; `assembleRelease` fails if one is left (`checkReleaseTraceSections`). Debug and bench builds keep them for Perfetto.
- `assembleRelease` also fails when the APK holds texts in a language the app does not ship, or native code the build machine's source paths (`checkReleaseContents`).

Unit tests and the debug build run unminified code, so they never see what R8 removes or renames. `checkBenchMinified` and `checkReleaseMinified` read R8's mapping and dex files and the classes R8 read, and fail when R8:

- removed or renamed an entry of `app/r8-survivors.txt` (what code reaches by name, by reflection or from native code),
- renamed a native method or its class, or
- removed a field of the app holding a SharedPreferences change listener (SharedPreferences holds those only weakly).

`assembleBench` and `assembleRelease` run their own; `check` and `testDebugUnitTest` without `--tests` run the bench one.

### Install on a connected device

```bash
adb install -r app/build/outputs/apk/release/app-release.apk
```

The app id is `minty.emanata`, so it installs beside ComicReader rather than over it. The debug build installs beside the release build (`minty.emanata.debug`).

## Benchmarks

`./gradlew assembleBench` builds release code (R8, not debuggable) with the debug build's checks and benchmarks, signed with the debug key: it installs over the debug build and keeps its data.

Time with it, not the debug build, which is debuggable and runs the app's own code several times slower.

### JVM benchmarks

Unit-test classes named `*Bench` time app code on the PC JVM (`DeJpegBench` and `PixelArtBench` under Robolectric's native graphics). They skip unless `EMANATA_BENCH` is set:

```bash
EMANATA_BENCH=1 ./gradlew testDebugUnitTest --tests '*Bench' --rerun
```

- `DeJpegBench`: the Quick filter's variants, interleaved per round, at 1 and 4 threads; `EMANATA_BENCH_PAGE=<file.jpg>` adds a real page. Writes `app/build/dejpeg-bench.txt`.
- `DescreenPlanBench`: `QuickDescreen.uploadsAhead` per call. Writes `app/build/descreen-plan-bench.txt`.
- `PixelArtBench`: xBRZ 2× and 4× on a 1000 x 1500 page, at 1 and 4 threads. Writes `app/build/pixel-art-bench.txt`.
- `RemoteChannelBench`: time and bytes allocated per read through `RemoteChannel` from a file in memory: a whole-file read, pages read through the channel or through streams, and streams over kept runs. Writes `app/build/remote-channel-bench.txt`.
- They compare code paths relative to each other; ART on a device is slower in absolute terms. Read medians, and rerun on a quiet machine before trusting a difference under 5 %.

### Bench script

`tools/bench/bench.py` (Python 3, standard library) makes synthetic books, pushes them, runs scripted reading sessions and library grids on the device through the debug-only `BenchActivity`, and tabulates the results:

- open and page turn to the completed frame showing the page visible and sharp,
- CPU time per session (until the reader's background scans and decodes end after the last turn) and per decoded page,
- decodes besides the reader's own (seam sides, quick previews),
- memory, jank, thermal headroom, battery level and current,
- optionally a Perfetto trace and the battery statistics' estimate per session.

Each session starts with a warm-up that reports leave out; `ab` compares two builds installed in turn (A B B A); no session starts below 20% battery (`--min-battery 0` overrides).

`tools/bench/plans` holds plans for the synthetic books, read fast and slowly.

See its `--help`; its tests run with `py -m unittest discover tools/bench`.

### Upscale check

`tools/bench/upscale_check.py` runs [Upscale](file-operations.md#upscale) on a device with a debug build and judges it by criteria written down before any run (`CRITERIA`): a new book beside the original, the same again against its estimate, a run canceled and asked for again, one the app was stopped in, and one in place. It works on a synthetic book of 10 pages (`make`, needs ImageMagick) and tells each page's model and encoder times. `figures.json` sums up what the pages took: seconds per megapixel, size against the estimate, most memory held.

- It drives `CompactCheckService` (debug and bench builds, shell only), whose `upscale` mode upscales any book or folder on the device with the models named: it logs the plan, each pause and the most memory held for each page, then checks the new book's page sizes, mark, AI setting and known seams. `upscaled` follows a run that went on by itself.
- Each page made is logged in every build, with its times and bytes (`UpscaleWork`).

### Resampler check

`ResampleCheckService` (debug and bench builds, shell only) checks the native and GPU resamplers against the Kotlin model and times setups on synthetic pages; with `--ez trace true` each GPU job logs its steps under `ResampleGpu`. See its KDoc.

- `--es sources 1000x1500,2000x3000` picks the pages timed; each result also gives `allocMs` (making the output bitmap) and `freezeMs` (the immutable copy the reader makes of a mutable page before showing it).
- Setup `gpukeep` is the GPU keeping its output on the GPU: the shader stores into an `AHardwareBuffer` wrapped as a hardware bitmap, so nothing is copied back.
  - Offered where the driver can bind such a buffer as a shader image (`GL_EXT_EGL_image_storage`, Android 10+) and, once per process, kept output of five cases (three small, two as wide as a page) equals the copied output byte for byte; the first page that could be kept starts that check in the background, and pages go the usual way until it is done; outputs past the driver's largest texture side go the usual way.
  - Calibration keeps plain pages shown on `gpukeep` unless the CPU is more than 1.7x as fast or the copied GPU 20% faster, and, with `Calibration.KEEPS_SHARPENED` (off for now), `gpukeep-sharpen` (kept, then drawn once sharpened) for sharpened pages on Android 13 and later; software bitmaps take the copied GPU or the CPU. Only pages decoded for the screen get it; sharpened ones are sharpened as they are drawn.
  - A failed bind turns it off for the process; other failures fall back for that page, and three in a row turn it off.
  - `--es do kept` reports whether it is offered and how long that first ask took (`usable`, `usableMs`), checks its pixels against the copied output, what `BitmapUtils.resample`, `crop` and `Previews.make` make of a kept page (`readBack`), and its graphics memory over 100 pages.

On the reference tablet (bench build in the foreground, plugged in, thermal status 0), shrinking synthetic pages to the service's default output size with Lanczos3 took (wall / process CPU ms, medians of 7 runs of 15 pages, each run alternating the two setups):

| Page, anti-ringing | GPU | Native CPU, 4 threads on the large cores |
|---|---|---|
| 2000x3000, 0 | 25.3 / 20 | 23.7 / 76 |
| 2000x3000, 50 | 30.6 / 23 | 34.1 / 111 |
| 4000x6000, 0 | 63.0 / 43 | 55.6 / 167 |
| 4000x6000, 50 | 74.6 / 49 | 74.3 / 231 |

Calibration on that tablet, with the GPU copying its output back, picked the CPU path for every page: 4 threads pinned to the large cores. Its 2000x3000 page took (three calibrations):

- the GPU 27.8 to 28.3 ms (15 to 16 ms of CPU),
- those 4 threads 28.8 to 29.3 ms (96 to 99 ms of CPU),
- 8 unpinned threads 24.5 to 26.6 ms (151 to 160 ms of CPU).

The GPU tied the chosen setup within the runs' spread and was not over 20% faster than the fastest CPU setup, as it has to be for software bitmaps and sharpened pages ([formats.md](formats.md#how-the-winner-is-picked)).

- Behind the calibration screen, its page moving or still, the GPU setups took about 27% longer (33.9 to 36.9 ms, six calibrations) than in those three, started from the debug calibration activity; resizing on the CPU and JPEG took the same, JPEG XL 2 to 3% longer.
- The cause (the page, the screen's other UI or composition) is not known.
- As the reader also draws while it resamples, whether calibration should time the GPU setups with the screen's page hidden is open.
- Under that rule the verdict was the same behind either screen: even from the debug activity the GPU (27.8 to 28.3 ms) was slower than 8 unpinned threads (24.5 to 26.6 ms).

### PNG check

`tools/bench/png_check.py` compares the libdeflate PNG decoder ([formats.md](formats.md#png)), the candidate, with the platform's on a device with a bench build, and judges it by the bound for adopting it:

- Gray pages first and on their own, as most PNG pages are manga: at most 85% of the time at the median, and no gray page but one slower than with the platform's. Color pages can't make up for gray ones, nor synthetic pages for your own, nor other gray pages for 8-bit gray ones, the commonest.
- Typical color pages (1000×1500 to 2000×3000, 8 bits) at most 85% of the time at the median too, no page but one over 105%, and equal pixels on all. The synthetic pages have such color pages; a run on your own alone may not, and then fails.

```bash
py tools/bench/png_check.py make --out <dir>
py tools/bench/png_check.py run --out <dir> --from /storage/emulated/0/<a folder or .cbz of PNG pages>
```

- A page is slower only when it also takes 1 ms longer. One such page alone doesn't decide, nor does one run: time slower pages again. This was settled after the first run on a device, the rest of the bound before it.
- The candidate gets the kinds of PNG the app gives it. The others are left to the platform by their header, and count as no slower. `--kinds all` gives it every kind, to measure those too.
- It drives `PngCheckService` (debug and bench builds, shell only): each page by both in turns, the wall time to a finished bitmap, CPU time, most memory held, and whether pixels, alpha and color space are equal. It also tells why a page was left to the platform.
- A page shown at its own size takes one copy more by the candidate, whose bitmap is mutable (Android 13 on). This is measured as a third turn, `shown`, and may not go over 105% either, for a gray page over 100%.
- A page is gray when all its pixels are, however it is stored; those of 16 bits have the 105% bound alone. A gray page left to the platform counts in the median as measured, and is slower by the time it took to refuse it. That is timed by itself (`triedMs`), as two decodes of a page differ by more. A profile's colors are asked for on the first page alone, before the timing.
- The synthetic manga pages have line art, screentones, black areas, and as scanned also noise and black borders, in three sizes and as a double page. They are stored as gray of 8, 4, 2 and 1 bits, gray with alpha and RGB, with zlib's default level, the best one, and as PNG optimizers do. Some have a color profile: a gray gamma, dot gain, sRGB.
- With `--from` it tells how many of your pages have a color profile and how many were left to the platform for it, naming none.
- The other synthetic pages cover every kind of PNG: 1 to 16 bits, transparent and translucent ones, color keys, interlaced ones. The run fails when a page is left out, or when the candidate leaves one of these to the platform that it is to take.
- `--es do on` sends every kind of the reader's PNG pages through the candidate until the app's process ends, `off` none, `app` those the app gives it; the bench script's `"png"` does the first two for a session (`plans/png.json`).
- On a PC, `png_page_bench <rounds> <file.png>...` times the same native code against libpng and zlib; it is built with the host tests, for this configured with `-DCMAKE_BUILD_TYPE=Release`.

### Sharpening check

`SharpenCheckService` (debug and bench builds, shell only) checks native sharpening against its Kotlin model and times it; see its KDoc.

- `--es do draw` (Android 13+) draws a calibration-sized page, kept on the GPU where it can be, through the 1:1 sharpening shader off screen and compares it with native sharpening of the same pixels (`maxDiff`, `pixelsOff`, `meanDiff`), then times off-screen draws: 1:1 plain and sharpened, 2.5x through the zoom shader plain and sharpened, and a software page's first draw (`drawTimes`).

### Energy per page

The `sustain` modes of `ResampleCheckService`, `DecodeCheckService` and `AiCheckService` measure energy per page on battery alone: an idle baseline, then pages back to back, with the battery current and voltage sampled together every 100 ms.

- A charger (the battery's status other than discharging, or its plug), the screen turning off or a failed sampler refuses the estimate.
- Each setup's energy per page is reported across its valid rounds with their spread.
- Unplug the cable, use adb over Wi-Fi and keep the screen on: under `dumpsys battery unplug` a charger still supplies power.

### Archive readers

`ArchiveCheckService` (debug and bench builds, shell only) times the app's archive readers on real archives (RAR through libarchive):

- opening and listing,
- the first page,
- pages in a fixed pseudo-random order,
- every entry in order,
- CPU time,
- peak native and Java heap.

It also checks that a reader returns the same bytes from the file and through a channel, in archive order, backward and shuffled (for RAR both are one route, a `FileChannel`; the share's own channel is not exercised), and finds RAR 4, RAR 5 and solid test archives in a folder. See its KDoc.

### AI models

`AiCheckService` (debug and bench builds, shell only) runs an ncnn model end to end on synthetic pages:

- how it opens (measuring, checks, tile size, precision),
- seams against one tile covering a whole page on the CPU in fp32,
- GPU against CPU,
- time per tile and page with memory and thermal state,
- the timeout and cancel paths,
- pages back to back until the heat gate stops them.

See its KDoc for the extras. Each line it writes carries the cpuset of the thread running the model and the GPU and CPU clocks where the system shows them.

- `--es do a3` times one model or shader chain closely (memory sampled through every page, the median of several cancels).
- `--es do a3 --ez buffers true` runs one page in turns with its tiles sharing GPU buffers and taking them from ncnn's pool ([ai-engine.md](ai-engine.md#shared-tile-buffers)): time, clocks and memory of each, and whether every output is the same. `BenchActivity` takes `--es aibuffers shared` or `pooled` for a whole reading session.
- `--es do a3psnr` compares a shader chain with its ncnn twin.
- `--ez tune true --ez pick true` times the GPU against the CPU as the reader does; `--ei trialgap <s>` shortens the hour between the CPU's two trials, so a check can reach the second (`engine` in its output gives `heldAt` once a first trial held).
- `--es engines gpu,litert --es tflite <file>` runs the same model through LiteRT on the GPU as well, in the same session: check (against ncnn's CPU output, with PSNR), time, limits and sustain (energy). LiteRT is in debug and bench builds only.

`tools/litert/convert.py` makes that `.tflite` from an OpenComic AI compact v2 model's ncnn files, for one tile size (384 px by default), and checks it against the ncnn graph. Push the file to the device; it is not hosted. Its tests run with `py -m unittest discover tools/litert` (NumPy only).

On the reference tablet (debug build in the foreground, plugged in but not charging), a 2x compact upscaler (OpenComic AI upscale 2x compact v2) took a synthetic 1000x1500 page to 2000x3000 (medians of 5 pages):

| Setup | Margin | Tiles | Per tile | Per page | Memory during the page |
|---|---|---|---|---|---|
| GPU fp16, 128 px tiles | 20 px | 216 | 54 ms | 11.8 s | +17 MB graphics |
| GPU fp16, 192 px tiles (chosen) | 20 px | 70 | 77 ms | 5.4 s | +49 MB graphics |
| GPU fp16, 256 px tiles | 20 px | 35 | 164 ms | 5.8 s | +85 MB graphics |
| GPU fp16, 384 px tiles | 20 px | 15 | 396 ms | 6.0 s | +153 MB graphics |
| GPU fp32, 192 px tiles | 12 px | 54 | 196 ms | 10.7 s | +90 MB graphics |
| CPU fp32, 4 large cores, 192 px tiles | 12 px | 54 | 249 ms | 13.5 s | +88 MB resident |

- The measured margin (12 px, in fp32) left fp16 seams of up to 4 codes, so the GPU widened it to 20 px (2 codes at most).
- Run alternately (A B B A, 3 pages each), fp16 took 105 and 77 ms per tile against fp32's 201 and 151 ms: 1.9 to 2 times faster per tile, 30% more tiles for its wider margin, 1.5 times faster per page (7.4 and 5.4 s against 10.9 and 8.1 s).
- Speeds drift between runs by up to a third, so compare only runs made together.
- fp16 differs from the CPU's fp32 by up to 6 codes (mean 0.26) at every tile size: rounding, not seams.
- A waifu2x upconv_7 2x model also passed in fp16 once its margin was widened from 7 to 15 px (seams 3 codes, then 0); in fp32 one 434 px tile came out wrong (its 182 MB widest feature map is past the GPU's 128 MB buffer range), which tiles are now kept under.
- A page given 40% of its time fell back to the Lanczos3 page after 2 of 70 tiles, in 0.3 s (CPU: 2 of 54, 0.5 s); a canceled page stopped within 2 ms.
- Opening (CPU measuring, Vulkan start, shader compilation, two checks) took 2.3 to 2.8 s on the GPU, 0.15 s on the CPU.
- Back to back, pages took 6.1 to 7.1 s each until the forecast headroom reached 0.9 after 17 pages (112 s); the thermal status stayed none throughout.

### Catalog models

- `--es do survey` opens every model in a folder and runs one page through it.
- `--es do download` fetches catalog models through the app's own downloader (stopping once partway, then resuming), checks their SHA-256, opens them and runs a page.
- `--ef cool 0.7` has a timing run first wait for the thermal headroom to fall below 0.7.

The catalog keeps the models that run and, started cool, take a synthetic 1000x1500 page through in at most two thirds of the 30 s page time (`CatalogModel.pageMs`). 2xNomosUni stays though it takes 22 s while reading (`CatalogModel.readingMs`, see the findings below), as it removes JPEG artifacts so well.

The built-in filters are listed just above their medians on the same page there (bench build, thermal status 0; `BuiltInModel.pageMs`): the three Emanata Quick filters at 230 ms (207 to 223 ms over 24 pages each), Emanata Quick Descreen at 190 ms (183 ms over 10).

Medians of 3 pages after a warm-up on the same tablet, each model started cool (the slower of two runs where two were made); Warm is the same model in an earlier run of all of them one after another, as the headroom rose from 0.79 to 0.93:

| Model | Step | Setup | Margin | Tiles | Cool | Warm | Peak resident |
|---|---|---|---|---|---|---|---|
| OpenComic AI Artifact Removal Fast v2 | artifacts, 1x | GPU fp16, 192 px | 16 px | 70 | 5.1 s | 7.1 s | 299 MB |
| OpenComic AI Artifact Removal Balanced v3 | artifacts, 1x | GPU fp16, whole page | none | 1 | 3.0 s | not run | 441 MB |
| OpenComic AI Artifact Removal Balanced v3 | artifacts, 1x | GPU fp16, 512 px | 120 px | 24 | 12.6 s | not run | 278 MB |
| OpenComic AI Descreen Hard Fast v2 | descreen, 1x | GPU fp16, 192 px | 15 px | 70 | 5.1 s | 7.1 s | 301 MB |
| OpenComic AI Descreen Hard Fast v3 | descreen, 1x | GPU fp16, 192 px | 21 px | 77 | 15.4 s | 17.8 s | 292 MB |
| OpenComic AI Upscale Fast v2 2x | upscale | GPU fp16, 192 px | 20 px | 70 | 5.5 s | 5.4 to 8.3 s | 301 MB |
| OpenComic AI Upscale Fast v2 3x | upscale | GPU fp16, 256 px | 29 px | 48 | 8.3 s | 11.1 s | 362 MB |
| OpenComic AI Upscale Fast v2 4x | upscale | GPU fp16, 256 px | 30 px | 48 | 8.5 s | 11.7 s | 421 MB |
| Real-ESRGAN AnimeVideo v3 2x | upscale | GPU fp32, 192 px | 15 px | 70 | 10.8 s | 14.6 s | 325 MB |
| Real-ESRGAN AnimeVideo v3 3x | upscale | GPU fp32, 192 px | 15 px | 70 | 11.1 s | 14.9 s | 357 MB |
| Real-ESRGAN AnimeVideo v3 4x | upscale | GPU fp32, 128 px | 15 px | 176 | 14.0 s | 19.5 s | 385 MB |
| LSDIR Compact C3 4x | upscale | GPU fp32, 128 px | 13 px | 176 | 14.0 s | 19.6 s | 389 MB |
| waifu2x UpConv7 2x | upscale | GPU fp16, 192 px | 15 px | 70 | 3.4 s | 3.6 s | 323 MB |
| waifu2x UpConv7 2x, denoise 0 and 1 | upscale | GPU fp16, 192 px | 15 px | 70 | 3.4 s | 4.0 s | 324 MB |
| waifu2x UpConv7 2x, denoise 2 and 3 | upscale | GPU fp16, 192 px | 7 px | 54 | 2.7 s | 3.1 s | 322 MB |

ArtCNN, CuNNy and Anime4K:

ArtCNN and CuNNy DS 2x (GPU fp16): each size's page time as the tile choice explored it on pages, from a cleared tile store, in two cold sessions 16 min apart (bench build, app in front, thermal status 0, AC power; `AiCheckService --es do explore --ez tune true`): the mean of the counted pages of 1000x1500 (2, or 3 where marked *; the rule takes the median of three), with the size's pace in ms in brackets, the median tile of its counted pages, for the chosen size its explored pages and the 4 after (session 1 / session 2); then the size the pages chose and the median of 10 pages at it. The catalog takes the slowest chosen page time of these and of the earlier pair on AC power below at the same size, rounded up to 10 ms:

| Model | 192 px | 256 px | 384 px | 512 px | Chosen 1: page ms | Chosen 2: page ms | Catalog |
|---|---|---|---|---|---|---|---|
| CuNNy faster | 889 (16) / 865 (16) | 879 (25) / 866 (24) | 745 (47) / 764 (49) | 1128 (90) / 1085 (89) | 384: 718 | 384: 727 | 730 |
| CuNNy fast | 1005 (18) / 1025 (19) | 1012 (28) / 993 (28) | 880 (56) / 891 (56) | 1230 (100) / 1305 (107) | 384: 834 | 384: 831 | 850 |
| CuNNy 4x12 | 1318 (24) / 1362 (24) | 1380 (39) / 1394 (39) | 1142 (74) / 1131 (73) | 1535 (126) / 1504 (124) | 384: 1103 | 384: 1090 | 1110 |
| CuNNy 4x16 | 1464 (27) / 1296 (24) | 1478 (42) / 1467 (41) | 1343 (87) / 1339 (88) | 1572 (106)* / 1449 (104)* | 384: 1266 | 512: 1324 | 1330 |
| CuNNy 4x24 | 1864 (33) / 1787 (32) | 1934 (55) / 2005 (57) | 1784 (106) / 1745 (118) | 1948 (144)* / 1583 (132) | 384: 1556 | 512: 1633 | 1640 |
| CuNNy 4x32 | 2184 (40) / 2068 (38) | 2619 (74) / 2568 (73) | 1930 (129) / 2006 (127)* | 1619 (123)* / 1451 (117) | 512: 1532 | 512: 1510 | 1540 |
| CuNNy 8x32 | 4273 (60) / 4274 (61) | 4277 (122) / 4250 (121) | 2214 (138) / 2689 (125)* | 2549 (207) / 2639 (214) | 384: 1972 | 384: 1834 | 2090 |
| ArtCNN C4F16 | 1357 (24) / 1277 (23) | 1578 (45) / 1569 (45) | 1380 (91) / 1393 (93) | 1204 (142) / 1476 (100)* | 512: 1369 | 512: 1214 | 1370 |
| ArtCNN C4F32 | 2414 (44) / 2283 (42) | 2807 (80) / 2881 (83) | 2430 (166) / 2400 (157) | 1777 (140) / 1800 (133)* | 512: 1744 | 512: 1648 | 1770 |

- Pages chose the same size in both sessions for 7 of 9 models; 4x16 and 4x24 chose 384 and 512 px, whose pages ran within 5 % of each other. 8x32 chose 384 px both times (1.97 and 1.83 s), its tiles at a 121 to 130 ms median in pages: 512 px tiles ran 207 to 214 ms, past the 200 ms bound. Earlier sessions on USB power ran its 384 px tiles at 140 to 172 ms in pages.
- A session pair without the third exploring page (same day, same power) chose the same sizes but for CuNNy faster (192 px once: one 192 px page at 10 ms tiles among pages at 15 to 16 ms), CuNNy 4x16 (192 px both times, 1.22 and 1.24 s) and ArtCNN C4F16 (384 and 192 px, within 7 %). At the sizes chosen above it ran CuNNy fast at 0.81 and 0.85 s, 8x32 at 1.88 and 2.09 s and C4F32 at 1.77 and 1.68 s: these set those three catalog times.
- Pages rank the sizes, as a synthetic timing's picks differed between sessions for 3 to 4 of 9 models: the GPU's clock governor gives a timing burst a different clock than pages, in both directions. Pages also get different clocks per tile size: 192 and 256 px tiles ran at 220 to 285 MHz, 512 px ones at 420 to 820 MHz.
- The light sizes take 30 to 50 % longer than their work per pixel suggests: a tile's fixed cost stays, and the GPU's clock stays at 220 to 285 MHz for them.

Anime4K chains (`ShaderCatalog`, GLES), ms per page in the tiles each picks (388 to 410 px at 1000x1500, 348 to 466 px at 2000x3000), same conditions. 1000x1500 is the catalog time: the slower of two runs, chains of one network shape sharing the slower time. 2000x3000 is one run:

| Chain | S | M | L | VL | UL |
|---|---|---|---|---|---|
| Upscale, Upscale + Denoise | 73 / 280 | 99 / 338 | 149 / 576 | 214 / 778 | 366 / 1296 |
| C | 78 / 296 | 103 / 360 | 152 / 576 | 218 / 782 | 366 / 1278 |
| A, B | 104 / 346 | 152 / 536 | 214 / 812 | 342 / 1100 | 439 / 1122 |
| Restore, Restore Soft (1x) | 48 / 176 | 71 / 251 | 118 / 433 | 180 / 684 | 285 / 858 |

- The two runs at 1000x1500 agreed within 15 % but for A VL (284 and 337), A UL (439 and 360) and B UL (424 and 308); the GPU clock differed between them (B UL 492 and 734 MHz).
- At 2000x3000 every chain but A and B at VL and UL, and Upscale, Upscale + Denoise and C at UL, takes under 1 s.

Findings:

- Balanced v3 in one go took 3.0 s at 1000x1500 and 3.1 s at 1203x1799, and 2.8 to 2.9 s a page in the reader (synthetic JPEG pages of both sizes); its graphics memory peaked at 297 and 414 MB, against 109 MB in tiles. Past one GPU buffer, pages run in pieces (medians of 5, bench build): 2000x3000 took 16.0 s in 4 pieces, against 53.5 s in 512 px tiles, and 2480x3508 16.5 s in 5; graphics memory peaked at 334 and 436 MB. In the reader, 2000x3000 pages took 16.4 to 17.9 s each (synthetic JPEG pages, debug build).
- Warm, models took up to 1.5 times as long as cool (single pages of the download check reached 21.4 s), still within the page time; the AI gate stops runs once the forecast headroom reaches 0.9.
- Real-ESRGAN AnimeVideo v3 and LSDIR Compact C3 differ from the CPU by a mean of 1.6 to 1.9 codes in fp16 (more than rounding), so they run in fp32.
- Two compact 2x upscalers were timed in a later session, alone and while reading (GPU fp16, 1000x1500, medians):

  | Model | Alone (`pageMs`) | While reading (`readingMs`) | Tiles alone | Tiles while reading |
  |---|---|---|---|---|
  | 2xNomosUni compact multijpg | 9.8 s | 21.9 and 22.2 s | 48 of 256 px | 99 of 192 px |
  | OpenComic AI Upscale Fast v2 2x | 10.0 s | 15.7 s | 192 px | 192 px |
  | OpenComic AI Artifact Removal Fast v2 | 11.2 s | 14.8 s | 192 px | 192 px |
  | OpenComic AI Descreen Hard Fast v2 | 7.8 s | 14.4 s | 192 px | 192 px |

  - The reader keeps to tiles of at most 200 ms, so a page turn waits no longer: 2xNomosUni's 256 px ones pass that. Upscale jobs take the same tiles. The rest is likely the GPU's clock, not measured page by page.
  - OpenComic's 10.0 s alone is slower than the 5.5 s of the table above. The catalog takes the slower one. The two 1x models were timed in a later session (medians of 5 pages alone and 3 to 5 while reading); as they are one network with as many tiles, both get the slower times, 11.2 and 14.8 s. OpenComic 2x's 15.7 s over 10.0 is a pace of 1.57, near what waifu2x 2x (5.2 s against 3.4) and LSDIR (26.3 against 14.0) ran at while reading.
  - The other models have no time while reading in the catalog ([Page times](ai-engine.md#page-times)).
- 2xNomosUni's margin:
  - With the app's tile plan on a PC's GPU, its fp16 seams in noise reach 3 codes at 22 px (77 tiles) and stay within 2 at 30 px (96 tiles), the margin the tablet took too. The OpenComic model needs 20 px (70 tiles) there, as on the tablet.
  - fp16 differs from the CPU's fp32 by a mean of 0.2 codes, 4 at most, on a 1000x1500 page: rounding, so fp16 fits it.
- 3x and 4x models run at their own scale and the page is then reduced to its shown size, so their time and memory are those of a 3000x4500 or 4000x6000 output whatever size the page is shown at (2x here); the 96 MB 4x output adds about 120 MB to the peak, and a model whose output would pass 32 MP runs as its 2x version or as the fallback upscaler says, never on a reduced input ([AI engine](ai-engine.md#output-over-32-mp)).
- Chosen models add up: Settings show the chain and warn when the catalog times of its models together pass the same two thirds of the page time (Artifact Removal Fast v2, Descreen Hard Fast v3 and LSDIR Compact C3 4x: 34.5 s).
- All 15 downloaded from the repository, stopped after 0.5 MB and resumed, matched their SHA-256 and finished a page within the page time.
- Under battery saver a page pauses at once; with Pause image processing off it runs, at about half speed.

### Model survey

The survey covered every model OpenComic AI's desktop app offers from its model repository, run where its license allows (times are single survey pages, or estimated from the tiles run in 60 or 120 s):

| Models | License | Source | Result |
|---|---|---|---|
| OpenComic AI Artifact Removal Fast v2; Descreen Hard Fast v2 and v3; Upscale Fast v2 2x, 3x, 4x | CC BY 4.0 | [OpenComic AI](https://github.com/ollm/opencomic-ai-training) | catalog |
| OpenComic AI Artifact Removal Balanced v3 | CC BY 4.0 | [OpenComic AI](https://github.com/ollm/opencomic-ai-training) | catalog, untiled where a page fits ([How image processing runs](ai-engine.md#untiled-pages)): 3.0 s a page, 12.6 s in tiles |
| OpenComic AI Upscale Fast v3 2x | CC BY 4.0 | [OpenComic AI](https://github.com/ollm/opencomic-ai-training) | too slow: 20.2 and 20.0 s started cool (two runs), 27.5 s warm |
| OpenComic AI Upscale Fast v3 3x, 4x | CC BY 4.0 | [OpenComic AI](https://github.com/ollm/opencomic-ai-training) | GPU tiles show seams in both precisions; CPU: 56 and 79 s |
| OpenComic AI Descreen Hard Balanced v3 | CC BY 4.0 | [OpenComic AI](https://github.com/ollm/opencomic-ai-training) | too slow: 84 s |
| OpenComic AI Upscale Balanced v3 2x | CC BY 4.0 | [OpenComic AI](https://github.com/ollm/opencomic-ai-training) | too slow: about 97 s; 3x and 4x not run |
| OpenComic AI Balanced and Quality v2 (each step) | CC BY 4.0 | [OpenComic AI](https://github.com/ollm/opencomic-ai-training) | too slow: 2 to 14 minutes (the 2x upscalers ran only on the CPU; 3x and 4x not run) |
| OpenComic AI Artifact Removal Quality v3 | CC BY 4.0 | [OpenComic AI](https://github.com/ollm/opencomic-ai-training) | refused: output still changes 64 px from a cut |
| Real-ESRGAN AnimeVideo v3 2x, 3x, 4x | BSD-3-Clause | [Real-ESRGAN](https://github.com/xinntao/Real-ESRGAN) | catalog |
| Real-ESRGAN General v3 4x, General WDN v3 4x | BSD-3-Clause | [Real-ESRGAN](https://github.com/xinntao/Real-ESRGAN) | too slow: 50.6 and 60.0 s |
| Real-ESRGAN x4plus Anime | BSD-3-Clause | [Real-ESRGAN](https://github.com/xinntao/Real-ESRGAN) | the system ended the app while it checked the model (past 1.8 GB resident) |
| Real-ESRGAN x4plus, RealESRNet x4plus | BSD-3-Clause | [Real-ESRGAN](https://github.com/xinntao/Real-ESRGAN) | not run: as large as x4plus Anime |
| AI-Forever x4plus | BSD-3-Clause | [ai-forever/Real-ESRGAN](https://github.com/ai-forever/Real-ESRGAN) | not run: as large as x4plus Anime |
| Real-CUGAN SE and Pro | MIT | [Real-CUGAN](https://github.com/bilibili/ailab) | refused: global pooling in squeeze-excitation blocks (tiles would show) |
| Real-CUGAN NoSE | MIT | [Real-CUGAN](https://github.com/bilibili/ailab) | refused: fails to run at the probe's 32 and 48 px inputs |
| waifu2x UpConv7 2x (no denoise, denoise 0 to 3) | MIT | [waifu2x](https://github.com/nagadomi/waifu2x) | catalog |
| waifu2x CUnet | MIT | [waifu2x](https://github.com/nagadomi/waifu2x) | refused: global pooling (tiles would show) |
| waifu2x vgg_7 art, noise 0 to 3 (JSON, converted to ncnn for this app) | MIT | [waifu2x](https://github.com/nagadomi/waifu2x) | catalog |
| LSDIR Compact C3 4x | CC BY 4.0 | [Helaman's models](https://github.com/Phhofm/models) | catalog |
| 2xNomosUni compact multijpg (the author's own ncnn files) | CC BY 4.0 | [Helaman's models](https://github.com/Phhofm/models) | catalog |
| CuNNy DS 2x: faster, fast, 4x12, 4x16, 4x24, 4x32, 8x32 (mpv shaders, converted to ncnn for this app) | LGPL-3.0-or-later | [CuNNy](https://github.com/funnyplanter/CuNNy) | catalog |
| CuNNy DS 2x: 2x12, 3x12 (between fast and 4x12 in size) | LGPL-3.0-or-later | [CuNNy](https://github.com/funnyplanter/CuNNy) | not converted: the seven sizes above step about twice in work each |
| ArtCNN C4F16 DS and C4F32 DS 2x (ONNX, converted to ncnn for this app) | MIT | [ArtCNN](https://github.com/Artoriuz/ArtCNN) | catalog |
| Anime4K v4.0.1 (GLSL shaders run on the GPU): modes A, B and C, Upscale, Upscale + Denoise (2x); Restore, Restore Soft (1x); each in sizes S to UL | MIT | [Anime4K](https://github.com/bloc97/Anime4K) | catalog (`ShaderCatalog`) |
| HFA2k, LSDIR Plus C, Nomos 8k SC, Nomos Web Photo (4x) | CC BY 4.0 | [Helaman's models](https://github.com/Phhofm/models) | not run: as large as x4plus Anime |
| WTP ColorDS 4x | CC BY 4.0 | [OpenModelDB](https://openmodeldb.info/models/4x-WTP-ColorDS) | the system ended the app while it checked the model (past 1.8 GB resident) |
| NMKD Jaywreck3 Lite and Soft Lite | WTFPL | [OpenModelDB](https://openmodeldb.info/models/1x-NMKD-Jaywreck3-Lite) | too slow: 61 and 77 s |
| NMKD Siax 4x | WTFPL | [OpenModelDB](https://openmodeldb.info/models/4x-NMKD-Siax-CX) | not run: as large as x4plus Anime |
| Remacri, UltraSharp, UniScale Restore, AnimeSharp V4, SaiyaJin DeJpeg | CC BY-NC-SA 4.0 | [OpenModelDB](https://openmodeldb.info/) | left out: non-commercial terms |
| Int-RemAnime, UltraMix Balanced (merged from such models) | CC BY-NC-SA 4.0 | [OpenComic AI's models](https://github.com/ollm/opencomic-ai-models) | left out: non-commercial terms |
| JPEG Destroyer V2 | GPL-3.0 | [OpenModelDB](https://openmodeldb.info/models/1x-JPEGDestroyer) | too slow: an estimated 110 to 145 s (about 25 times OpenComic AI Artifact Removal Fast v2's work), and below that model in PSNR |
| WTP DescreenTon Compact | none stated | [OpenModelDB](https://openmodeldb.info/models/1x-wtp-descreentone-compact) | left out: no license |
| Halftone Patch 060000 G, Unknown 2.0.1 | none stated | [OpenComic AI's models](https://github.com/ollm/opencomic-ai-models) | left out: no license |
