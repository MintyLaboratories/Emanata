# How AI processing runs

How the app runs AI models and shader chains on pages, and where the models come from.

- AI processing (`ai/`): ncnn with Vulkan, built from
  source (`src/main/cpp/Ncnn.cmake`, `ai_ncnn.cpp`) into a library of its own
  (`libaincnn.so`) loaded on first use. A model (`.param`/`.bin`) runs over a
  page in fixed-size square tiles (`TilePlan`), one page or model check at a
  time in the process (`TileEngine`). Tile cores are whole 8-pixel steps
  starting at multiples of 8, so GPU kernels working on pixel blocks round each
  pixel alike in every tile. Each model is first opened on the CPU, in fp32, and
  measured (`ModelProbe`): its scale and edge trim from two input sizes, and its
  context by running busy strips (a row and a column, 64 pixels thick) whole and
  cut and finding how far from the cut the output changes by more than 2 codes;
  tiles keep only pixels that saw all their context. Every probe run counts the
  working memory the model holds
  (feature maps and scratch, on the GPU and the CPU, through counting
  allocators in `ai_ncnn.cpp`); a run that would need more than the model's
  share of memory (`ModelMemory`: an eighth of the device's memory, at most
  half of what is free, weights included) at the bytes per pixel measured so
  far is not started and the model is refused: heavy 4× upscalers work at
  output resolution, and strips keep the largest probe near a tile's cost.
  Weights count as loading them grew the native heap and the GPU's memory
  (ncnn's fast 3×3 convolutions hold several times the file), the CPU's and
  the GPU's copies together while the GPU is checked. Tiles are
  then sized by the larger of the estimate and the measured bytes per pixel,
  and a GPU tile size whose check held more than its budget is passed over.
  A model whose output still changes 64 pixels from the cut, or
  whose `.param` has layers mixing the whole tile (global pooling as in
  Real-CUGAN's squeeze-excitation, reductions, per-image normalization), is
  refused. Tiles are the largest size up to 192 (larger when the margins would
  keep less than half of a tile) whose estimated working memory fits a quarter
  of the GPU's memory budget (256 MB on the CPU) and whose largest feature map
  fits one GPU buffer (`maxStorageBufferRange`; past it the output comes back
  wrong without an error). On the GPU the model is then checked at that size: a
  page tiled two ways must agree within 2 codes, and must match the CPU's fp32
  output apart from rounding noise. A GPU that supports fp16 storage or packed
  fp16 (pairs in 32-bit words, computed in fp32) is checked in fp16 first, with
  only the fp16 modes it supports turned on. Seams from fp16 rounding widen the margin by
  8 pixels (at most 3 times, while fp16 stays the cheaper per pixel), then fp32
  is tried; other failures try the next smaller size. A model that fails in
  fp16 at every size opens in fp32 on that GPU from then on, until a system
  update or new model files (ncnn reports packed fp16 on every Vulkan GPU, so
  every model is checked in fp16 once). Catalog models may take
  larger GPU tiles (`TileTuning`): at a model's first open each device times
  192, 256, 384 and 512 px tiles where they fit (smallest first, in three
  rounds taken in turn, so speed drifting over minutes hits every size alike;
  each timed run follows an untimed one of its size, as a page's tiles follow
  tiles of their shape, and the last size's buffers are freed first; runs
  wait while the reader turns a page or zooms, and a run it interrupted is
  timed again) and takes the size whose tiles cost the least per pixel kept,
  among those whose tiles ended within 150 ms at the median and 300 ms at
  worst (tiles are where a run stops for a cancel or a page turn) and within
  the tile memory budget; costs within 5% go to the smaller size. That size
  then passes the same check and is kept per GPU, precision, model files and
  OS build; a precision where no size passes is kept as such, so it is not
  timed again. When pages later run fast enough that a larger size left out
  for its tiles' time would now end them within 150 ms (a choice timed while
  the device was slow), or a size past 192 px runs past 300 ms a tile for
  three pages in a row (the device runs slower now), the sizes are timed
  again at the next open, three times at most in all. A size that fails to
  run (an allocation past the GPU's memory), at the check or on a page, or
  that the app ended on while trying it first, is remembered as too large:
  the model opens again in smaller tiles. A failure of the default size too,
  or of the CPU reference, is not blamed on the larger size. Imported models
  keep the 192 px cap. A model no GPU setup
  passes, or every model without a usable Vulkan device, runs on the CPU: one
  thread per large core, in fp32 (the CPU's fp16 kernels differ by tile shape
  enough to show as seams). Opening is cancelable between runs. Between tiles a
  run stops when canceled, when battery saver is on, the device reaches thermal
  status moderate or its thermal headroom forecast 10 s ahead reaches 0.9
  (`AiConditions`; heat is read as calibration reads it: where the thermal
  status cannot be trusted (before Android 10, or with no thermal headroom
  reading), a battery at 42 °C counts as moderate until it cools below 40 °C
  (on Android 10 the higher of both), read at most every 10 s),
  and when its time (30 s by default) is up or, from the
  fifth tile, the pace of the tiles after the first (which carries the GPU's
  warm-up) says it will be; the page then gets its plain Lanczos3 rendering
  (`AiPages`).
  By default an upscaling model does not run for a page shown no larger than
  it is.
  Output is capped at 32 MP, pages must be readable ARGB_8888 and opaque (pixels
  read when the bitmap says it has alpha), and the model's buffers are freed
  after every page. Every ncnn call on a model runs on the thread it opened on,
  which lives as long as the process: its OpenMP runtime aborts when started
  again. AI pages share one; the covers' text detector has its own, CPU only, so
  neither waits for the other. Each thread's ncnn threads are placed on the
  large cores before each CPU run and let go before each GPU run.
- GPU shader chains (`ShaderHooks`, `ShaderChain`, `ShaderSessions`,
  `GlesShaders`, `shader_gles.c`): mpv-style hook shaders (Anime4K) run as
  models through the same tile engine, so they share its stops, pacing,
  thresholds, gray pages and processed-page cache. The headers (`HOOK`,
  `BIND`, `SAVE`, `DESC`, `WIDTH`, `HEIGHT`, `COMPONENTS`, `WHEN`, sizes and
  conditions in reverse Polish notation) are read as mpv's manual describes
  them; stages MAIN and PREKERNEL run in that order (MAIN, bound at
  PREKERNEL, is the MAIN stage's result), each pass keeps the channels its
  `COMPONENTS` says, and each pass gets mpv's names for the textures it binds
  (`HOOKED_tex`, `NAME_pos`, `NAME_pt`, `NAME_texOff`…). Each pass is a
  fragment shader drawing into an RGBA16F texture (RGBA32F where 16-bit
  float targets are not renderable; neither, and chains are refused),
  sampled bilinearly, every pass's samples clamped at the page's edge as mpv
  clamps them at the image's, so a tile at a page edge computes what the
  whole page would; a texture is reused once no later pass reads it. The OpenGL ES 3 context is the runner's own, at low
  priority where the driver allows; a tile's passes go to the GPU eight at a
  time. A chain is measured on the GPU: its passes compute every pixel alike
  wherever it sits in a tile, so its whole reach is found exactly (strips
  changed past a point, compared bit for bit). It is then checked for seams
  (at most 1 code) at its largest tile (up to 512 by default, its textures
  within a quarter of the model memory, smaller when its tiles took over
  150 ms there, timed only while the reader leaves the GPU alone, as ncnn
  tile sizes are); each page then takes the tile size up to that which leaves
  the least work (Anime4K A UL takes a 1000×1500 page in twelve 410 px tiles
  rather than twelve of 512, a third fewer pixels). Each pass samples a
  1/1024 pixel past pixel centers, so the GPU's filter rounding gives the
  same output at every tile size.
  Chains are refused when their files use what the runner lacks (compute
  passes, embedded textures, parameters, other stages) or do not compile.
  Compiled passes are kept as program binaries in the app's cache (the eight
  chains used last, each keyed by its sources, the GPU driver and the
  runner's version), with what was measured, so a chain opened again loads
  in milliseconds instead of compiling and measuring for up to seconds (its
  tiles timed again when the time kept had made them smaller). A
  GPU run past 10 s, or three failed runs in a row, turn the shader path off
  for the process: its pages then show without it. Shader files two chains
  share download once and are copied between them.
- Imported models (`ModelImports`, `ModelCheck`, `UserModels`): the picked
  files are told apart by name (else by the `.param`'s first line), copied
  into a staging folder (at most 4 MB and 512 MB), opened as above within the
  model memory, run on the first test picture (each picture cut to the middle
  square that fits one tile, so each runs as one tile; gray output collapsed
  to gray as in the reader), timed on a synthetic 1000×1500 page (whole while it
  takes at most 20 s, else from its first six tiles, the first counted once;
  one measurement at the device's heat then, its thermal headroom kept beside
  it), then, only once fit, run on the other two; the user sees all three
  before and after. A page past 120 s (the most the reader gives one), or a
  check past 2 minutes (counted once no reader page holds the engine), is
  refused; a page past 30 s is warned of, going on only on **Import anyway**.
  How the output looks is never judged.
  While a check runs a marker names the model, read at the next start before
  the model folder is cleaned, so a check that ends the app is reported.
  A taken-in model keeps its files and what was measured beside them; its
  processed pages are keyed by its files' checksums like catalog ones.
- AI in the reader (`ReaderAi`, `AiQueue`): once a page of a book with a chain
  (its own picks in the library, else the global ones) shows plain, it is
  queued; the queue works on the item being read, then the next one, one page
  at a time on one background thread, and stops a page no longer wanted. Work
  past the item read waits while a page read ahead is being decoded or
  measured for its crop (`PageAdapter.aiAhead`); the page under way goes on,
  and so do the read-backs from disk of the items a skip-ahead passes and of
  a hold (below). When
  the reader turns faster than a page takes (`TurnPace`, `AiLead`: the median
  of the last three turns against the chain's measured page time), the work
  starts at the first page the reader will see processed for at least half a
  turn, pages kept on disk are read back first, and the page under way goes on
  while the reader has not passed it. After the last two turns each came
  sooner than a page takes (`AiHold`), no new page starts until the item read
  has stayed up for the last turn's interval plus a fifth, at most the chain's
  page time (as measured on this device, else from the catalog), so at a
  steady pace faster than a page each turn comes while held; only pages kept
  on disk of it and the next item are read back meanwhile, and the page under
  way goes on while the reader has not passed it. A page
  is decoded again at full detail (up to 8 MP), run through the models its
  display size calls for, in turn
  (`AiPages.steps`, `AiPages.chain`), and resampled to exactly the
  plain page's size and crop, so it swaps in without a jump; it replaces the
  plain page in the page cache. The display size is the reading size's side
  (`ReadSize`: the shown size, or the printed size of the book's `PageClass`
  past a 1.15x zoom) over the side of the model's input (after the 8 MP
  reduction and any model before it), decided for each render at its size;
  the reader tells each open book's class (`BookShape`) as its direction,
  ComicInfo and page sizes become known; when it changes, only the pages it
  gives another class or other models (`ReaderAi.replanned`) show anew and
  let go of their zoom details, and the page under way goes on unless it is
  one of them. An
  upscaler runs above the upscale threshold (100 % by default, never below
  50 %), an artifact-removal model
  above the cleanup threshold (50 % by default, or always), and a descreen
  model at every size (`AiThresholds`). On a page whose source is gray (every
  pixel's red, green and blue within a code), each model's output is collapsed
  to gray (luma) before the next model or the resampling reads it, so no model
  adds color to it; a scan with a paper tint or chroma noise counts as color
  and keeps what the models make (`GrayPages`). A page none of whose models
  would run is skipped before it is decoded. A model refused for memory as it
  opens (what is free changes) puts its pages off and is tried once more with
  them, no sooner than the queue's first back-off (15 s), before its pages
  show without it until the reader closes its models (left, or its book's
  chain changed); pages it skipped are tried again once the reader returns.
  The AI sheet says which model did not open and why. A page's time is 30 s,
  or for a slower chain 2.5x the catalog's cool time for its input (warmth,
  and the background priority of the AI thread), up to 120 s; each model keeps
  back what the models after it are expected to take, and a chain expected to
  run past its time at the rates measured on the device falls back before any
  model runs (a run cut short after four tiles or more counts as its whole
  input: its first tile once, the rest at their pace; one cut shorter teaches
  nothing; those rates drift back toward the catalog's with each such page).
  Tiles wait while the reader is touched or scrolling, so the GPU leaves its
  frames alone. Heat or battery saver (`AiConditions`) or a model still
  downloading puts the queue off for 15 s, doubling to 2 min (a page wanted
  first meanwhile is tried at once, a model download ending or failing wakes
  it, and a failed download is not retried until picked again); a page that
  times out or fails keeps its plain rendering. Vector books and pages drawn
  in bands are not processed; a zoom renders their detail from the plain page.
  A processed page keeps the last model's output at full size as its zoom
  detail (`DetailStore.offer`), reduced evenly to the page's share of the
  detail budget (a sixteenth of RAM, 32-200 MB, halved for each page of a
  spread), and zooms render from it with the same resampler, never
  sharpened. Such details are kept for the item read, the one before it and
  up to five items after it, the farthest let go of first while the
  details held exceed the budget, and none further. Each detail is also
  written to disk beside its processed page, as reduced (at most two writes
  waiting, each holding its bitmap; one past that, or one that fails, is not
  kept). A page read back from disk brings its detail along, read from disk
  at its first zoom (reduced again if its share is smaller now) and counted
  in the budget from the start. A processed page whose detail was let go of
  reads it back from disk the same way; one with none on disk zooms from the
  plain page while its detail is made again in the background; the zoom
  redraws from it once made. A detail on disk that no longer reads is
  deleted and made again at the next zoom. At a new fit or rotation a page
  whose detail is held is drawn from it, with no model run.
  The queue pauses while the reader is out of sight; models close when no open
  book runs them. Models of a reader that hides or closes stay open 15 s
  (`HeldModels`), longer while the next reader's book loads, so coming back or
  opening the next book with the same models skips their setup; once that book
  is open, those it does not run close, as do all once the app is on the
  background list. Processed pages are kept in
  `cache/ai-pages` (`ProcessedStore`) as lossless JPEG XL at effort 1 (PNG
  where libjxl is missing), keyed by Book ID, page, size, crop, the chain with
  its models' checksums and which of its models ran (decided from the page's
  size before its decode, so thresholds that run the same models share a
  page; where the size is not known before, the handles, book class and ppi
  instead), trimmed least recently read first to 1 GB and a tenth of the free
  space; zoom details first to half of that, and with their page. They show
  even while AI is paused. When the thresholds move, the reader shows its
  pages again through the models their sizes call for.
- AI models are downloaded on demand, never bundled, all fetched unchanged
  at a pinned revision. `ModelCatalog` lists ncnn files: OpenComic AI's
  (CC BY 4.0) and others under MIT, BSD, CC BY or LGPL licenses, from
  OpenComic AI's model repository, or, for the ncnn conversions made for this
  app (CuNNy, ArtCNN), from the
  [Emanata model repository](https://huggingface.co/MadameMinty/Emanata),
  which also holds their originals and the conversion scripts.
  `ShaderCatalog` lists Anime4K's GLSL shaders (MIT), fetched from
  [bloc97/Anime4K](https://github.com/bloc97/Anime4K) at the v4.0.1 commit
  and run as chains on the GPU. Each entry has its step (artifact removal,
  descreen, upscale), scale, size, license, URL and SHA-256. `ModelStore` keeps each
  model in its own folder in `noBackupFilesDir/ai-models` (not backed up, not
  cleared with the cache); `ModelDownloader` fetches each file into a `.part`,
  resumes it with an HTTP Range after a break (starting over when a server
  sends the whole file), checks size and SHA-256, and renames it into place; a
  part that does not match is deleted. `ModelDownloads` runs downloads one at
  a time in the app's process, so they go on when Settings is left.
  `tools/models/check_catalog.py` downloads every file of both catalogs and
  checks its size and SHA-256 (and prints both for new files). The covers' text detector
  (`ModelCatalog.TEXT_DETECTOR`) is stored and downloaded the same way, from a
  pinned Hugging Face revision; `DetectorModel` starts its download when a
  cover first needs it (`CoverArt.focusOf`: the text of a wraparound cover,
  to pick its front in the library when it has no readable
  barcode and to confirm its barcode's front when the book's direction is
  settled, in the library and the reader), as optional work (`NetPolicy`), never twice at
  once, at most every 15 minutes, and not after 3 failed downloads until the
  app starts again or Download in the Models screen asks for it; a request the
  network settings hold back is no failed download and is asked again a minute
  later. Covers made while it is missing are kept on disk under their own name
  (`-waiting`), served only while it is still missing and deleted once it is
  there. Its folder does not count toward the AI models' space.
  `tools/text-detector/convert.py` builds the app's own conversion of the
  official weights, for a host of its own.
