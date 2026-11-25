# Formats and rendering

Which files open, how pages decode and how they are scaled.

| Extension | Handler | Library |
|---|---|---|
| jpg/jpeg/png/gif/bmp/webp/heic/heif | `ImageSource` | platform `ImageDecoder` (`BitmapFactory` below API 28) |
| avif | `ImageSource` | libavif with dav1d, built from source (`app/src/main/cpp`) |
| jxl | `ImageSource` | libjxl as jxl-coder ships it, through our JNI binding (`jxl_page.c`); jxl-coder itself for images without an sRGB rendering |
| tif/tiff | `ImageSource` | built-in `Tiff` (strips/tiles; none, PackBits, LZW, Deflate; JPEG via the platform) |
| zip / cbz | `ArchiveSource` + `ZipReader` | `java.util.zip` |
| rar / cbr | `ArchiveSource` + `RarReader` | libarchive, built from source from a pinned commit of its fork that reads solid RAR 4 (RAR 4 and 5; see RAR limits below) |
| 7z / cb7 | `ArchiveSource` + `SevenZipReader` | Apache Commons Compress |
| tar / cbt | `ArchiveSource` + `TarReader` | Apache Commons Compress |
| pdf | `PdfSource` | platform `PdfRenderer` |

- The backend is picked from the file's magic bytes (`ArchiveKind`), the
  extension only when they match nothing.
- RAR limits: these do not open ("Cannot open this file"):
  - RAR 5 with any entry's dictionary over 64 MiB (libarchive's limit;
    WinRAR's default is 32 MB);
  - encrypted RAR (entries or headers).
- Every image, in an archive or not, decodes through `Decoders`, which picks the
  decoder from the magic bytes (`ImageKind`). PNG, JPEG XL and TIFF sizes come
  from the header alone (`ImageHeaders`, `Tiff`).
- The reader's pages the platform decodes (JPEG, PNG, WebP, HEIF; one thread
  each), shown or read ahead, run with their thread pinned to the large cores
  (`PlatformPages`): left to the system, such a decode often starts on a little
  core and stays slower there. Covers, previews and scans stay with the system.
- JPEG XL pages decode straight into the bitmap that shows them, 8-bit RGBA from
  libjxl's own output stage (`JxlPages`, `src/main/cpp/jxl_page.c`), on one
  thread per large core pinned to those cores (`jxl_runner.c`), and stop
  between steps once the page is no longer wanted. Images libjxl cannot give
  in sRGB without a color manager (lossless with an ICC profile) and HDR ones
  go to jxl-coder.
- Images decode at full resolution, then Lanczos3 scales them to the exact size
  they are shown at: native code (`NativeResampler`, `src/main/cpp/resample*.c`),
  NEON on arm64, reading and writing the bitmaps' own pixels, on one thread per
  large core (`CpuCores`, from the cores' capacities at runtime), pinned to
  those cores; or, where it cannot load, `Resampler` in Kotlin, which also models
  the native code for JVM tests. OpenGL ES 3.1 compute shaders on the GPU
  take over where calibration finds them clearly faster (not on the reference
  tablet, where they tie the chosen CPU setup; see Benchmarks). All three
  filter in fp32 and agree within one code. Only a source over
  50 MP is first reduced by the decoder's own power-of-two sampling, to bound
  memory.
- **Sharpen after scaling** (advanced, 0-100 %, off by default): RCAS, the
  sharpening pass of AMD FidelityFX Super Resolution 1 (MIT), runs over every
  page and zoom detail just resampled, in place: native code on the CPU
  (`src/main/cpp/rcas.c`, NEON on arm64, in bands on the resampler's workers)
  whichever engine resampled it, else `Rcas` in Kotlin, which it matches bit
  for bit. After the GPU engine too it runs on the CPU (there is no GPU pass
  yet), at the CPU cost below; the cost is the same for every engine, so
  calibration leaves it out. Renders at exactly 1:1 (whole-pixel crops) are
  sharpened as well, so no zoom level shows a plain page. A region rendered
  alone (a zoomed detail, a band of a tall page) also resamples the one-pixel
  strips past its edges as their neighbors (its read holds their taps), so it
  joins the rest without a seam. The GPU zoom shader enlarges a sharpened
  bitmap as it is, never sharpening it twice; only a bitmap no pass sharpened
  (a quick stand-in) it sharpens as it enlarges, the same way (five filtered
  samples from one window). Thumbnails, covers and
  pages an AI model made are never sharpened, so the strength is not part of a
  processed page's key; it is part of every plain page's, so changing it
  renders pages again. On a Snapdragon 8 Gen 1 (bench build, thermal status 0)
  sharpening a synthetic 2160x3840 page took 32 ms (111 ms of CPU) on 4 large
  cores, 67 ms on one; a 1848x2960 one 20 ms (68 ms of CPU) and 45 ms.
- The GPU path (`src/main/cpp/resample_gpu.c`) runs on an offscreen context of
  its own, one job at a time. Output rows go in chunks of equal size, two in
  flight (one when a page fits in one chunk) on their own buffers with a fence
  each (`resample_chunks.c`): while the GPU filters one, its calling thread
  copies the one before out and the next in. The across pass runs one GPU
  thread per output column over 8 source rows, its tap loop unrolled to the
  most taps any column reads (a program per count up to 32 and per
  anti-ringing setting, compiled on first use; wider axes share a looping
  program per anti-ringing setting). The calling thread is placed as
  calibration timed it best: pinned to the large cores or left to the system;
  the context's first use runs a small GPU job unpinned, so driver threads
  started lazily inherit no pinning. Buffers stay from job to job,
  grown as pages need, and are freed on a memory trim or when the UI hides, 60 s
  after the last GPU job, or when the engine leaves the GPU; compiled programs
  stay through the 60 s trim and go with the others. A trim arriving during a
  job is done as the job closes, and every trim runs off the main thread. The
  path waits on the GPU in 100 ms slices, asking between them whether the page
  is still wanted. A chunk not done within 10 s, or three failed jobs in a row,
  turn the path off for the process: GPU jobs then go straight to the CPU path,
  logged once, and `CalibrationActivity` (debug and bench builds) says so.
- Per-device calibration (`Calibrator`, choices in `Calibration`): once per
  system build and calibration version (`Calibration.VERSION`, bumped when the
  setups or the method change; app updates alone don't recalibrate), when the
  user lets it (`CalibrationScreenActivity`, the library's `CalibrationBanner`;
  rules in `CalibrationPrompts`), while the app is in front but not reading,
  cool and otherwise idle, it times
  the resampler on 1, 2, one-per-large-core and one-per-core workers and on the
  GPU, its calling thread pinned to the large cores (where there are any) and
  not, on a synthetic 2000x3000 page, native JPEG XL decodes on 2,
  one-per-large-core and one-per-core threads and platform JPEG decodes pinned
  and not on a synthetic 4000x6000 one (4K class, as image decode timings
  use). It starts once the app is idle (waiting 3 s at most), then draws and
  encodes its pages on a thread of their own; each sample follows a rest of a
  third of the one before (100-300 ms), as decodes at reading pace do (back to
  back, the run's own load lowers the large cores' clock caps and skews setups
  unevenly);
  heat is checked before timing starts (thermal status, or battery temperature
  where there is no thermal HAL: 40 °C counts as light, 42 °C as moderate
  throttling) and, by thermal status, ends a run that heats up (battery
  temperature comes from the last battery broadcast, which can be minutes or
  hours old, so it is a check at the start only). Pages read ahead get the same
  setup. A timing the app's own decodes overlapped, or during which any other
  of the app's threads (per-thread CPU time from `/proc/self/task`; not
  calibration's own, the UI's or the runtime's housekeeping) used over a tenth
  of a core, is made again; CPU times leave out the UI threads. Of the setups
  within 20% of the fastest, the one using the least CPU time weighed by the
  cores it ran on wins: native bands and JPEG XL threads charge their own CPU
  time to the core they run on at each band or group (`core_ledger.c`), and a
  ms on a core counts the square of its `cpu_capacity`/1024, as on chips with
  large and little cores raw CPU time overstates what the little ones cost
  (squared capacity matches a battery measurement on a 2 large + 6 little chip,
  where 8 JPEG XL threads used 19% less energy than the 2 large cores for 2.1x
  the CPU time; capacity alone would have picked the large cores). The
  GPU wins only when more than 20% faster than every CPU setup, since its own
  power is not measured. Platform JPEG decodes stay pinned unless, left to
  the system, they run on several threads and over 5% faster. Each
  calibration picks on its own timings, with no regard to the setup in effect,
  so a setup near the edge may change from one calibration to the next.
  Winners are kept in `noBackupFilesDir`
  (never restored onto another
  device); until the first calibration ends the one-per-large-core rule
  applies, and after a system update the previous winners stay until new ones
  are established. The calibration screen's page is `PanelTunerView`: a
  `PanelPage` of gutter lines with locked angles and moving offsets, panels the
  quads between them, each panel's halftone drawn once per size into an alpha
  mask fixed to the page and clipped by its quad each frame (20 fps at most,
  none while hidden, still with animations off). Debug and bench builds show
  calibration and recalibrate in `CalibrationActivity` (shell only).
- Pages sort naturally per path component (`NaturalOrder`): `156` < `156b` <
  `157`, padding ignored, a folder before its longer-named siblings.
- Page previews (`PreviewStore`) live in `cacheDir/page-previews` as JPEGs named
  after the book's ID, keyed by it, the page and the preview size; least
  recently used evicted past 128 MiB. Page sizes (`PageSizes`) and seams with
  pages seen (`PageSeams`) are kept one small file per book, named after its ID,
  each marked used when read; the least recently read go past 32 MiB each.
  Every page source leaves one per loaded page
  (`PreviewingSource`), made on a background writer: JPEG and WebP from the
  page's bytes, other formats from the full-size decode halved once before any
  crop. Detail (zoom) loads leave none.
- Nested archives (up to two levels) are copied to `cacheDir/nested`
  (`NestedArchives`): reused across opens, least recently used evicted past
  2 GiB (never while a book holds them), inner archives over 1 GiB or past the
  per-book budget skipped. They sort by file name among their siblings. Covers
  copy only the inner archive holding the first page.
- A copy that fails for lack of storage fails the whole open, so a book never
  opens with pages missing. Copies stop when the open is canceled; the
  long-strip prefetch uses cached copies only.
- At most four inner archives stay open per book; others reopen from their
  copies when read.
