# Formats and rendering

Which files open, how pages decode and how they are scaled.

## Supported formats

| Extension | Handler | Library |
|---|---|---|
| jpg/jpeg/png/gif (first frame)/bmp/webp/heic/heif | `ImageSource` | platform `ImageDecoder` (`BitmapFactory` below API 28) |
| avif | `ImageSource` | libavif with dav1d, built from source (`app/src/main/cpp`) |
| jxl | `ImageSource` | libjxl as jxl-coder ships it, through our JNI binding (`jxl_page.c`); jxl-coder itself for images without an sRGB rendering |
| tif/tiff (first page) | `ImageSource` | built-in `Tiff` (strips/tiles; none, PackBits, LZW, Deflate; JPEG via the platform) |
| jp2/j2k/jpx | `ImageSource` | OpenJPEG 2.5.4 as JP2ForAndroid bundles it (`Jp2`) |
| zip / cbz | `ArchiveSource` + `ZipReader`, else `ChannelZipReader` | `java.util.zip`, else Apache Commons Compress (see [ZIP](#zip)) |
| rar / cbr | `ArchiveSource` + `RarReader` | libarchive, built from source from a pinned commit of its fork that reads solid RAR 4 (RAR 4 and 5; see [RAR limits](#rar-limits)) |
| 7z / cb7 | `ArchiveSource` + `SevenZipReader` | Apache Commons Compress |
| tar / cbt | `ArchiveSource` + `TarReader` | Apache Commons Compress |
| pdf | `PdfSource` | platform `PdfRenderer` |

Books that need a password do not open, whatever their format.

### Format detection

- The archive backend is picked from the file's magic bytes (`ArchiveKind`). The extension decides only when the magic bytes match nothing.
- Every image, in an archive or not, decodes through `Decoders`, which picks the decoder from the magic bytes (`ImageKind`).
- A TIFF is shown turned as its Orientation tag says, and in its color profile's colors where that is for its kind of samples (gray or RGB).
- PNG, JPEG XL, TIFF and JPEG 2000 sizes come from the header alone (`ImageHeaders`, `Tiff`, `Jp2`).
- A JPEG shows turned as its EXIF orientation says.
- An image whose header says it is larger than its decoder can take is refused before any of it decodes, and the page says it is too large: 40 megapixels for AVIF and JPEG XL, 210 for other formats their decoder holds whole (WebP, GIF, HEIF, progressive JPEG, interlaced PNG), 1,000 for those that decode a few rows or levels at a time (`PixelLimits`). A TIFF's tiles, and the JPEGs in it, may hold at most twice its page's pixels, or 4,096 × 4,096 where that is more. Within these limits a small file can still take a lot of memory while it decodes: a lossless WebP of 210 megapixels takes about 840 MB.

### ZIP

Android refuses a whole ZIP for a single entry: a name starting with `/` or holding `..` (Android 14 and later), a name stored twice, a compression method other than deflate. Such books open through `ChannelZipReader`, as books on shares do.

### RAR limits

These do not open ("Can't open this file"):

- RAR 5 with any entry's dictionary over 64 MiB. This is libarchive's limit; WinRAR's default is 32 MB.
- Encrypted RAR (entries or headers).

A damaged header, or the end of a file cut short, ends the listing: the pages before it can be read, the reader [says so](#nested-archives), and [Convert](file-operations.md#checks) leaves the book alone.

One volume of a set (`.part1.rar`) opens as a book of its own, with the pages stored whole in it. The reader says that pages may be missing, and Convert leaves it alone: a page can be split between two volumes. Join the set first.

A page whose stored checksum doesn't match, or that ends before its size, doesn't open.

A RAR 5 file stored as a reference to an identical one ("Save identical files as references") or as a hard link reads as the file it refers to. In a solid archive that unpacks again from the start.

### TAR

A hard link (how tar stores a file's second name) reads as the file it names, as does a symbolic link to a file in the archive.

### File names

Names in a ZIP or TAR not marked as Unicode are read as UTF-8 where they all decode as it, else in the charset that makes them likeliest (`NameCharset.guess`):

- Each charset has a model of its script (`NameModel`): how often each character is used, and which ones stand side by side.
- An accented letter and the plain one after it also decode as one Chinese, Japanese or Korean character. The models weigh the two readings: common characters win, rare ones lose to a likely word.
- All names of the archive count together, each once, whatever its numbers. A stray name in another charset does not decide for the rest.
- The device's language adds a little, enough to settle near ties.
- One short name can fit two charsets. **Filename charset** sets the right one by hand.

## Page order

Pages sort naturally per path component (`NaturalOrder`):

- `156` < `156b` < `157`.
- Padding is ignored.
- A folder comes before its longer-named siblings.

### Files that are no pages

These never show, count or take part in the similar books search (`ArchiveJunk`):

- Empty files.
- Files and folders whose name starts with a dot (`._001.jpg`, `.DS_Store`), but not with two (`...Extras`).
- What is in a `__MACOSX` folder (macOS) or an `@eaDir` folder (Synology's thumbnails), in any case. One whose name merely contains either (`My @eaDir`) holds pages.
- `Thumbs.db`, `ehthumbs.db`, `desktop.ini`.

[Convert](file-operations.md#other-files) and [Pack](file-operations.md#folders-that-cant-be-packed) say what becomes of them.

## Nested archives

Archives inside an archive open up to two levels deep. They sort by file name among their siblings.

- Inner archives are copied to `cacheDir/nested` (`NestedArchives`) and reused across opens.
- The least recently used copies are evicted past 2 GiB, never while a book holds them.
- Inner archives over 1 GiB or past the per-book budget are skipped.
- Thumbnails copy only the inner archive holding the first page.
- A copy that fails for lack of storage fails the whole open.
- When an inner archive is skipped, lies deeper or can't be read, or a RAR's listing ends early or it is one volume of a set, the reader says that pages may be missing as the book opens or the long strip scrolls into it, and Book info says it below the number of pages.
- Copies stop when the open is canceled.
- The long-strip prefetch uses cached copies only.
- At most four inner archives stay open per book; others reopen from their copies when read.

## Decoding

### Platform formats

The platform decodes JPEG, WebP and HEIF pages, and the PNG pages [libdeflate](#png) does not, on one thread each.

- In the reader these decodes, and libdeflate's, for pages shown or read ahead, run with their thread pinned to the large cores (`PlatformPages`). Left to the system, such a decode often starts on a little core and stays slower there.
- Thumbnails, previews and scans stay with the system.

### PNG

From Android 9 on, `PngPages` decodes most PNG pages with libdeflate and libspng (`src/main/cpp/png_page.c`). The kind decides, by the header, before anything else is read:

| Kind | Decoder |
|---|---|
| Gray of 1 to 16 bits | libdeflate |
| RGB and RGBA of 8 bits | libdeflate |
| Palette of 1, 2 or 4 bits | libdeflate |
| Palette of 8 bits | platform |
| Gray with alpha | platform |
| RGB and RGBA of 16 bits | platform |

- On the reference tablet libdeflate took 40 to 60% less time for most kinds, and 20% less for gray with alpha. But shown at exactly its own size a page is copied once more. There 4 of 13 pages of gray with alpha and 2 of 12 with a palette of 8 bits were 1 to 5 ms slower in run after run, so the platform keeps both kinds. Of 42 gray pages of 8 bits one was, by 1 ms.
- Debug and bench builds can give it every kind, or none, to compare the two ([PNG check](development.md#png-check)).
- libdeflate inflates the image at once, at the end of the page's own bitmap; libspng undoes the row filters, and pixels are written from the bitmap's start; below 8 bits a table gives the pixels of each byte. Beside the bitmap an 8-bit page takes only its compressed bytes, twice until they are inflated: as read, and joined for libdeflate. Interlaced images take a buffer for the inflated image besides.
- It inflates in one go because libdeflate cannot stop halfway. So a decode stops before inflating or between rows, not during it.
- Pixels, alpha and color space are the platform's: premultiplied, palette indices past the end the last color, 16-bit gray cut to its high byte. An image with gAMA or cHRM of its own gets its color space from the platform's header pass.
- Of an image with an ICC profile the platform is asked for the colors (`PngColors`), by a small PNG with the same color chunks. Of gray up to 8 bits and palettes it has every sample value, so its pixels are a table for the page's. The platform leaves samples under a gray gamma or sRGB's curve as they are, and converts those under a curve such as dot gain. Of 8-bit RGB it has 4352 colors: the page is taken when they come out as stored, as with sRGB and Adobe RGB, and refused when the platform converts them. The answer is kept for the next page, as the pages of a book mostly share a profile; not for palettes, which differ by page. The compressed pixels are read only after that, so a refused page costs little.
- The platform also decodes what it refuses: damaged and cut files, files not in an archive that are over 96 MB or that memory is too short to read whole, images with an ICC profile and alpha, a color key in RGB or 16 bits, images with CICP, EXIF, animation or unknown chunks, and every image decoded sampled down, which the platform reads a row at a time.

### JPEG XL

- Pages decode straight into the bitmap that shows them, as 8-bit RGBA from libjxl's own output stage (`JxlPages`, `app/src/main/cpp/jxl_page.c`).
- The decode runs on one thread per large core, pinned to those cores (`jxl_runner.c`).
- It stops between steps once the page is no longer wanted.
- Two kinds of image go to jxl-coder: those libjxl cannot give in sRGB without a color manager (lossless with an ICC profile), and HDR ones.

### JPEG 2000

- JP2 and JPX files and bare codestreams decode on one thread through JP2ForAndroid's OpenJPEG: pages whole, zoom detail a rectangle at a time.
- The library hands the pixels over as a Java array before the bitmap, so a decode holds them twice. Two decode at once at most.
- Past the 50 MP cap or a quarter of the Java heap, a decode skips the image's finest resolution levels, which halves each side per level and skips their work too. An image still past a quarter of the heap at its coarsest level does not open.
- Quick previews and thumbnails decode only the coarsest resolution level that still covers them. A level's samples sit on every 2^k-th pixel of the image, not at the middle of the pixels they stand for, so previews are resampled from where the level places the image. An image with too few levels has no quick preview, as decoding one would hold up the page: fewer than 3 to skip, and over 16 times the preview's pixels left at the coarsest. On the host (OpenJPEG 2.5.4, one thread) a 2000×3000 page's preview level took 17 ms against 302 ms whole (9/7), 25 ms against 1,394 ms (5/3).
- Zoom detail of a page past 16 MP, or drawn in bands, reads only the rectangle shown, through OpenJPEG's decode area, which decodes just the code-blocks under it. A zoomed-out read skips resolution levels as its sampling allows. An image off the reference grid's origin (rare) decodes whole.
- Each read builds a new decoder, which copies the file and reads its headers again (the library keeps no decoder between calls). On a busy host (one tile, one thread) that fixed cost was 2-7 % of a whole decode (two runs); in three runs a quarter of the page took 0.32-0.61 of a whole decode, half 0.53-0.96, nine tenths 0.86-1.66. Whole decodes alone varied up to 1.9-fold between runs.
- RGB and gray images decode, with or without alpha; sYCC, e-sYCC and CMYK become RGB.
- JP2ForAndroid 1.1.0 reads every component it shows as if it had the first one's size, past the end of a smaller one. So the header decides what it gets (`Jp2Fit`):
  - Components alike, 4:2:0 and 4:2:2 (with full-size alpha too, where the file names sYCC) go to it as they are.
  - An alpha channel of another resolution than the colors is left out: the library gets a copy of the file whose header maps the color components alone. The page shows opaque.
  - Any other mix does not open: 4:4:0, 4:1:1, one small color component, a small black, a palette over uneven components, or channel definitions that are broken. The page shows an error before the library is called.
  - Uneven components with header boxes outside the header box do not open either, nor does any image with a second header box or a palette outside it, as the library reads those too.
  - Where any component has less detail, zoom detail starts at a sample of every component at the level decoded, and the pixels before the rectangle are cut off. Decoded from in between, 4:2:0 and 4:2:2 colors are shifted, and the library can read a row past the end. An alpha channel left out counts as well: it's still in the file, and a rectangle without a sample of it fails to decode.
  - An image off the grid's origin with such colors skips no more levels than keep its start on a color sample. One that starts between two does not open.
- OpenJPEG leaves colors in the file's ICC profile, so pages, previews, thumbnails and zoom detail are made sRGB after it (`IccProfile`): Android's PNG decoder converts them, handed strips of the pixels with the profile. A profile that is sRGB's within rounding costs only that check.
- Colors are shown as sRGB where the profile can't be used: damaged, over 4 MB, for other samples than the image's (a CMYK one, say), or not one Android can apply.
- Samples deeper than 8 bits are cut to 8. An image with any component or palette channel under 8 bits per sample (bilevel or 4-bit scans) does not open: the page shows an error before the library is called.
- CMYK and Lab samples in an ICC profile are made sRGB by the profile's own table (`IccTable`; `mft1`, `mft2` and `mAB `). As Android does with a CMYK JPEG, the perceptual table counts, else the colorimetric one. JPEG 2000's own CIELab color space is converted by the ranges the file gives, against D50 alone. Neither is applied to components of different resolutions, signed ones or a palette, nor where the first three differ in depth, as the library then gives only the first, as gray. CMYK named without a profile is made RGB by the library. The table works on several threads.
- Lossy or not is read from the codestream's COD and COC markers: the 9/7 wavelet in any component is lossy. Make compatible turns these pages into WebP by it ([file operations](file-operations.md#jpeg-2000-pages)).

## Scaling

Images decode at full resolution, then Lanczos3 scales them to the exact size they are shown at. Only a source over 50 MP is first reduced by the decoder's own power-of-two sampling, to bound memory.

Three engines do the scaling:

| Engine | Code | When it runs |
|---|---|---|
| Native CPU | `NativeResampler`, `app/src/main/cpp/resample*.c` | Before the first calibration, where calibration picks it, and where the GPU path is unavailable or fails |
| Kotlin | `Resampler` | Where the native code cannot load |
| GPU | `app/src/main/cpp/resample_gpu.c` | Once calibrated: plain pages, unless the CPU is more than 1.7x as fast; everything else only where the GPU is over 20% faster, or battery saver is on |

- The native code uses NEON on arm64 and reads and writes the bitmaps' own pixels. It runs on one thread per large core, pinned to those cores. `CpuCores` finds the large cores from the cores' capacities at runtime.
- `Resampler` also models the native code for JVM tests.
- The GPU engine uses OpenGL ES 3.1 compute shaders. On the reference tablet calibration picks it for plain pages, and for everything under battery saver; see [How the winner is picked](#how-the-winner-is-picked) and [Benchmarks](development.md#benchmarks).
- All three filter in fp32 and agree within one code.

The [GPU path](#gpu-path) and [per-device calibration](#per-device-calibration) are described below.

## Sharpen after scaling

**Sharpen after scaling** is an advanced setting, 0-100%, off by default. It applies RCAS, the sharpening pass of AMD FidelityFX Super Resolution 1 (MIT).

It never overshoots neighboring pixels: each channel of a result stays between the least and greatest of the five pixels it reads (itself and its four neighbors). It steepens soft edges but adds no halos, and never darkens a dot or line beyond its own value.

### What is sharpened

- Every page and zoom detail just resampled, in place.
- Renders at exactly 1:1 (whole-pixel crops) as well, so no zoom level shows a plain page.
- Never thumbnails or pages a model made.

The strength is not part of a processed page's key. It is part of every plain page's key, so changing it renders pages again.

### How it works

- RCAS runs as native code on the CPU after a resample into a software bitmap, whichever engine resampled the page (`app/src/main/cpp/rcas.c`, NEON on arm64, in bands on the resampler's workers), at the CPU cost below.
- Where the native code is not available, `Rcas` in Kotlin runs. The native code matches it bit for bit.
- A page kept on the GPU (Android 13 and later; for sharpened pages only with `Calibration.KEEPS_SHARPENED`, off for now, or the bench's `gpukeep on`) is left unsharpened, and the page view sharpens it as it draws it (`PageShader`): at 1:1 from the pixel and its four neighbors, as the CPU sharpens a whole page.
- Enlarged (zoomed in, or a stand-in drawn larger), it draws from a copy of the page sharpened once that way on the GPU. The copy is made as a zoom starts (a double tap or pinch), or else at the first enlarged frame; until it lands, the page is enlarged unsharpened. Making it holds up one frame: on the test tablet the longest zoom frame was 38 ms, against 29 ms on the CPU path. It is let go of once the page has been drawn without enlarging for 150 ms.
- Each view holds one page-sized copy while enlarged (two for a zoomed joined spread), also while a settled detail covers the whole view.
- A region rendered alone (a zoomed detail, a band of a tall page) also resamples the one-pixel strips past its edges as their neighbors (its read holds their taps), so it joins the rest without a seam.
- The GPU zoom shader enlarges a sharpened bitmap as it is, never sharpening it twice.
- A bitmap no pass sharpened (a quick stand-in, or a page kept on the GPU when its sharpened copy cannot be made) is sharpened by the zoom shader as it enlarges, the same way (five filtered samples from one window).

### Sharpening as the page is drawn

Against the CPU path, on synthetic pages (JVM, the host's Skia running the shaders; strength 100, Lanczos3):

- At 1:1 the result matches the CPU's within 1 code per channel, edges included: past a page's own edges both repeat the edge pixels.
- A page cut from a larger picture (a half of a spread, a crop) has no source pixels past its edges, so its outermost pixels are sharpened against themselves; the CPU reads the pixels just past the cut.
- Zoomed in before the detail lands, both enlarge a sharpened page: the CPU's, or the copy sharpened on the GPU. Once the zoom settles, the detail drawn over the page is sharpened on the CPU either way.
- Sharpening the enlargement at screen pixels every frame instead (1.25x to 2.5x) differs from that by 2-3 codes on average and looks about as sharp (the mean step between neighbors within 3 %), but on the test tablet one full-screen frame at 2.5x took 45.8 ms against 11.4 ms enlarging plainly (off-screen draws, medians of 15). It is drawn only where the copy cannot be made.
- While a page is drawn shrunk (the old page standing in for a new size), it is drawn unsharpened.
- Below Android 13 there are no runtime shaders: sharpened pages are never kept on the GPU there.
- A page or sharpening shader that cannot run is logged, and sharpened pages go back to the CPU path for the rest of the process; a page shown at that moment stays unsharpened until it is decoded again.
- Frames cost more at 1:1. On the test tablet at strength 100 (kept pages against the CPU path, 3 rounds): page-turn frames median 19.2 against 11.7 ms; continuous scrolling median 9.5 against 5.8 ms, 40 % of frames late against 12 %, janky frames about equal (2.8 against 2.3 %). How much of that is the sharpening and how much drawing a hardware page through a runtime shader at all was not measured.

### Cost

Sharpening a synthetic page on the reference tablet (bench build, thermal status 0, medians of 15, strength 50 and 100 alike), on the workers pages use there (8 unpinned, as calibration chose them) and on one core:

| Page | Workers pages use | One core |
|---|---|---|
| 2160x3840 | 27 ms (104 ms of CPU) | 67 ms |
| 1848x2960 | 18 ms (69 ms of CPU) | 44 ms |

The overshoot clamp costs nothing measurable: before it, one core took 67 and 45 ms.

## Page previews and per-book caches

### Previews

- Page previews (`PreviewStore`) live in `cacheDir/page-previews` as JPEGs named after the book's ID.
- They are keyed by the book's ID, the page and the preview size.
- The least recently used are evicted past 128 MiB.
- Every page source leaves one per loaded page (`PreviewingSource`), made on a background writer.
- JPEG and WebP previews are made from the page's bytes. Other formats use the full-size decode, halved once before any crop. A page never decoded gets a quick preview where its format has one (JPEG, WebP, JPEG 2000, AVIF).
- Detail (zoom) loads leave none.

### Page sizes and seams

- Page sizes (`PageSizes`) and seams with pages seen (`PageSeams`) are kept as one small file per book, named after its ID.
- Each file is marked used when read.
- The least recently read go past 32 MiB each.

## GPU path

The GPU path (`app/src/main/cpp/resample_gpu.c`) runs on an offscreen context of its own, one job at a time.

### Chunks

- Output rows go in chunks of equal size.
- Two chunks are in flight, or one when a page fits in one chunk. Each has its own buffers and a fence (`resample_chunks.c`).
- While the GPU filters one chunk, its calling thread copies the one before out and the next in.

### Across pass

- The across pass runs one GPU thread per output column over 8 source rows.
- Its tap loop is unrolled to the most taps any column reads.
- There is a program per tap count up to 32 and per anti-ringing setting, compiled on first use.
- Wider axes share a looping program per anti-ringing setting.

### Calling thread

- The calling thread is placed as calibration timed it best: pinned to the large cores or left to the system.
- The context's first use runs a small GPU job unpinned, so driver threads started lazily inherit no pinning.

### Buffers and programs

- Buffers stay from job to job and grow as pages need.
- Buffers are freed on a memory trim or when the UI hides, 60 s after the last GPU job, or when the engine leaves the GPU.
- Compiled programs stay through the 60 s trim and go with the others.
- A trim arriving during a job is done as the job closes.
- Every trim runs off the main thread.

### Waiting and failures

- The path waits on the GPU in 100 ms slices, asking between them whether the page is still wanted.
- A chunk not done within 10 s, or three failed jobs in a row, turn the path off for the process.
- GPU jobs then go straight to the CPU path. This is logged once, and `CalibrationActivity` (debug and bench builds) says so.

## Per-device calibration

Calibration (`Calibrator`, choices in `Calibration`) times decoding and scaling setups on the device and keeps the best ones.

### When it runs

- Once per system build and calibration version. `Calibration.VERSION` is bumped when the setups or the method change; app updates alone don't recalibrate.
- When the user lets it (`CalibrationScreenActivity`, the library's `CalibrationBanner`; rules in `CalibrationPrompts`).
- While the app is in front but not reading, cool and otherwise idle.

### What it times

| Work | Setups | Synthetic page |
|---|---|---|
| Resampler on the CPU | 1, 2, one-per-large-core and one-per-core workers | 2000x3000 |
| Resampler on the GPU | calling thread pinned to the large cores (where there are any) and not | 2000x3000 |
| Resampler on the GPU, output kept on the GPU | placed alike, where the GPU can keep its output | 2000x3000 |
| The same, then drawn once at 1:1 through the sharpening shader, off screen | placed alike, where the GPU can keep its output, on Android 13 and later, with `KEEPS_SHARPENED` | 2000x3000 |
| Sharpening on the CPU | the resampler's CPU worker setups, with `KEEPS_SHARPENED` | the target |
| Native JPEG XL decodes | 2, one-per-large-core and one-per-core threads | 4000x6000 |
| Platform JPEG decodes | pinned and not | 4000x6000 |

The 4000x6000 page is 4K class, as image decode timings use. Pages read ahead get the same setup.

On Android 13 and later, each resample into a software bitmap (CPU, or GPU copying its output back) is timed with the immutable copy the reader makes of every software page it shows. Output kept on the GPU makes no copy.

### How a run goes

1. It starts once the app is idle, waiting 3 s at most.
2. It draws and encodes its pages on a thread of their own.
3. Heat is checked before timing starts.
4. Each sample follows a rest of a third of the one before (100-300 ms), as decodes at reading pace do. Back to back, the run's own load lowers the large cores' clock caps and skews setups unevenly.

Heat:

- The check uses the thermal status, or the battery temperature where there is no thermal HAL: 40 °C counts as light, 42 °C as moderate throttling.
- A run that reaches moderate throttling while timing is ended.
- Battery temperature comes from the last battery broadcast, which can be minutes or hours old, so it may end a run late or not at all.

Timings made again:

- A timing the app's own decodes overlapped.
- A timing during which any other of the app's threads used over a tenth of a core. This is per-thread CPU time from `/proc/self/task`, not counting calibration's own threads, the UI's or the runtime's housekeeping.

CPU times leave out the UI threads.

### How the winner is picked

- Of the setups within 20% of the fastest, or behind it by no more than its own spread, the one using the least CPU time, weighed by the cores it ran on, wins. A slower setup's own spread never counts.
- Native bands and JPEG XL threads charge their own CPU time to the core they run on at each band or group (`core_ledger.c`).
- A ms on a core counts the square of its `cpu_capacity`/1024, as on chips with large and little cores raw CPU time overstates what the little ones cost.
- Squared capacity matches a battery measurement on a 2 large + 6 little chip, where 8 JPEG XL threads used 19% less energy than the 2 large cores for 2.1x the CPU time. Capacity alone would have picked the large cores.
- Each kind of output gets its own pick between the GPU and the CPU, always beyond both spreads (`Tuning.engine`, `Tuning.screen`). Among the GPU's own setups (its calling thread pinned or not), the rule above picks.
  - Every software bitmap: the CPU, unless the GPU copying its output back is over 20% faster than every CPU setup (`gpuWins`, `Calibration.TOLERANCE`).
  - Plain pages: the GPU keeping its output, unless the CPU's pick (the setup the GPU falls back to) is more than 1.7x as fast (`cpuWins`, `Calibration.CPU_FASTER`), or the GPU copying back takes software bitmaps and is over 20% faster (`keptHolds`, `Calibration.KEPT_BAND`). They then go as software bitmaps do. Kept output makes no copy back and no freeze copy.
  - Sharpened pages: the same as software bitmaps. With `KEEPS_SHARPENED` (off for now), also the GPU keeping its output, by the software bitmaps' rule against the CPU and the plain pages' against the copy, each way with what its sharpening costs: a CPU setup pays its own resample and its workers' sharpening; the GPU copying back pays the sharpening of the CPU setup picked; the GPU keeping its output pays one sharpened draw of the page. Frames drawn after the first (page turns, panning) are not counted, though they cost more for kept pages (see Sharpening as the page is drawn).
- Battery saver: the GPU takes every kind unless the CPU's pick is more than 2x as fast (`SAVER_CPU_FASTER`); plain pages still go to the copy only by the rule above. These picks are kept as `Tuning.saver` where they differ from the normal ones. They apply while battery saver is on (`Calibrator` follows `ACTION_POWER_SAVE_MODE_CHANGED`), which it logs: `Calibration: Profile: saver`, `Profile: normal` (with "(same picks)" when there are none apart). A change while a benchmark or check holds calibration off (`Calibrator.hold`) applies once it ends.
- Why fixed bars: energy is not measured on each device, and the GPU uses far less of it. On the reference tablet on battery, the CPU used 2.2-2.8x the energy per page of the GPU copying its output back, and the GPU keeping its output 8-22% less than the copy. The bars themselves are decisions, not fitted to measurements.
- On the reference tablet, five calibrations timed the copy at 1.17-1.37x the CPU's pick, also its fastest setup, and the GPU keeping its output at 0.77-1.01x. Each gives the same split: the CPU for software bitmaps and sharpened pages (the copied GPU under battery saver), the GPU keeping its output for plain pages. At 20% for plain pages too, two of them disagreed.
- The reader logs how each class is resampled, once per change: `NativeResampler: Pages shown plain: gpu kept big`.
- Platform JPEG decodes stay pinned unless, left to the system, they run on several threads and over 5% faster.
- Each calibration picks on its own timings, with no regard to the setup in effect, so a setup near the edge may change from one calibration to the next. Six in a row on the reference tablet picked 4 threads five times and 2 once: 2 threads ran 34% slower than the fastest, 8 unpinned threads, but within their 16.5 ms spread.

### Where winners are kept

- Winners are kept in `noBackupFilesDir`, never restored onto another device.
- Until the first calibration ends, the one-per-large-core rule applies.
- After a system update the previous winners stay until new ones are established.

### Calibration screens

- The calibration screen's page is `PanelTunerView`: a `PanelPage` of gutter lines with locked angles and moving offsets. The panels are the quads between them.
- Each panel's halftone is drawn once per size into an alpha mask fixed to the page and clipped by its quad each frame.
- It draws at 20 fps at most, none while hidden, and is still with animations off.
- Debug and bench builds show calibration and recalibrate in `CalibrationActivity` (shell only).
