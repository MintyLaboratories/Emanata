# How image processing runs

How the app runs models, shader chains and built-in filters on pages, and where the models come from.

## Overview

A book's chain (its own picks in the library, else its folder's laid over the global ones) is a list of models that run on each page in turn. A model is one of three kinds:

| Kind | Files | Runs on | Section |
| --- | --- | --- | --- |
| ncnn model | `.param` and `.bin` | GPU through Vulkan, else CPU | [How a model runs](#how-a-model-runs) |
| Shader chain | mpv-style GLSL hook shaders (Anime4K) | GPU through OpenGL ES 3 | [GPU shader chains](#gpu-shader-chains) |
| Built-in filter | none: part of the app | CPU; GPU through OpenGL ES 3.1 for the descreen | [Emanata Quick](#emanata-quick), [Emanata Quick Descreen](#emanata-quick-descreen), [xBRZ](#xbrz-for-pixel-art) |

Each model has a step: artifact removal, descreen or upscale.

Which picks a book goes by (`AiChain.forBook`):

- Its own (`Library.aiPicks`), which run even while image processing is off.
- Else its folder's (`Library.folderAiPicks`), which hold only the steps picked for the folder. The other steps follow the default chain, later changes to it included. **None** picked for the folder runs nothing at that step.
- Else the default chain of its kind (Manga or Everything else).
- Folder picks and default chains wait while image processing is off. In the reader sheet, None picked for the last model, or a folder's last models dropped (**Default**), turns it off once neither default chain nor any folder picks one.
- A folder packed into a book hands it the folder's picks as they are: over the default chain, waiting while image processing is off (`AiPicks.pauses`).

ncnn models and shader chains cut the page into tiles and run through the same tile engine, so they share its stops, pacing, thresholds, gray pages and processed-page cache. Only one page or model check runs at a time in the process. A built-in filter runs on the whole page and shares the rest.

Models are downloaded on demand or imported by the user. None is bundled; the built-in filters are code. The catalog's ncnn models and shader chains are neural networks, the built-in filters are not.

## In the reader

Classes: `ReaderAi`, `AiQueue`.

### Which pages are processed

- Once a page of a book with a chain shows plain, it is queued.
- By default an upscaling model does not run for a page shown no larger than it is.
- A page none of whose models would run is skipped before it is decoded.
- Vector books and pages drawn in bands are not processed. A zoom renders their detail from the plain page.
- Pages must be readable `ARGB_8888` and opaque. The pixels are read when the bitmap says it has alpha.
- Only a descreen model runs on a reduced page, at its [reading size](#descreen-at-the-reading-size). Pages over 32 MP (what the page shows of it, after a box or half) are not processed; Page info says they are too large.
- Output is capped at 32 MP. See [Output over 32 MP](#output-over-32-mp).

### Which models run at which size

`AiThresholds` decides from the page's display size:

| Step | Runs |
| --- | --- |
| Upscale | Above the upscale threshold: 100% by default, never below 50% |
| Artifact removal, descreen | Above the cleanup threshold: 50% by default, or always |

The display size is the side of the reading size over the side of the page, times the scale of the models before it (`Judged`).

- The reading size (`ReadSize`) is the shown size, or the printed size of the book's `PageClass` past a 1.15x zoom.
- The page's side is its own, after any crop: the page is decoded at full size, as the plain page is drawn from every source pixel.
- The size is decided for each render at its size.

The reader tells each open book's class (`BookShape`) as its direction, ComicInfo and page sizes become known. When the class changes:

- Only the pages it gives another class or other models (`ReaderAi.replanned`) show anew and let go of their zoom details.
- The page under way goes on unless it is one of them.

When the thresholds move, the reader shows its pages again through the models their sizes call for.

### Descreen at the reading size

A descreen model (OpenComic Descreen v2 and v3, an imported 1x model at Descreen) takes the page at its reading size when that is smaller than the page (`AiPages.atReading`). A 3456 x 4921 page fit to 1848 x 2631 has 3.5 times fewer pixels to work through.

- The reading size is the one the thresholds judge the page at (`Judged`), so it follows the layout:

  | Layout | Reading size |
  | --- | --- |
  | Fit screen, width or height | The page as fitted |
  | Stretched | The larger of the two axes' scales, for both |
  | A page of a pair | The page as it fits its half of the screen |
  | Half of a spread in one file, a crop | That part as it fits |
  | Continuous | The page at the column's width |
  | A turned screen or image | The page as it fits then |
  | Any, where reading needs more than a 1.15x zoom | The printed size |

- It must run last on the page. With an upscaler after it that runs too, it takes the whole page, so no upscaler sees a reduced one. Artifact removal before it takes the whole page; its output is what is reduced.
- The page is reduced by the app's resampler, unsharpened, on its 8-bit values even where pages are shrunk in linear light, as the test below did. In linear light, dots too fine to stay apart would turn into a lighter tone.
- The output is resampled to the shown size as any other. At a reading size that is the shown size, that changes nothing.
- A zoom enlarges the descreened page through the zoom filter, softer but without dots, and has the page made again, every model on the whole page ([Zoom details](#zoom-details)). That starts with the zoom. Its result takes over in place, at the same zoom and spot. The plain page never shows over a descreened one: a page zoomed while still plain gives up its sharp tile as its descreened version arrives.
- Where the page is not made whole (past its time limit, or a model failed), it stays enlarged: the plain page would bring the dots back. Put off for heat, battery saver or a download, it is made once that ends.
- A page made at its printed size has more pixels than it shows. That output is its zoom detail, held in memory only, so a zoom up to that size is sharp with no model run. Only a zoom past it has the page made whole. Read back from disk, such a page zooms as the others do.
- At a new fit or rotation the page is made anew for its new size, or read back from disk, unless a zoom's detail of it is still held.
- Its time limit, expected time and learned pace go by the reduced pixels. The page made for a zoom goes by the whole page's and does not count as the pace of pages read (`ReaderAi.pageMs`). One that would pass its time is not made, and the page as it fits stays processed.
- Whole books have no reading size: every model takes the whole page.
- [Emanata Quick Descreen](#emanata-quick-descreen) always takes the whole page: it is quick, and it finds dot screens by their period at full size.

Tested on a PC with v2: synthetic 45° dot screens of 2.5 to 7.5 px at 40 to 80% of the page. At the reading size at most 2.2 levels of the screen were left (8-bit, standard deviation), 3.5 for the 2.5 px one; from the whole page 2.0 and 2.2. Moiré was within 0.5 levels of descreening the whole page in 28 of 30 cases, and at most 2.0 in the other two.

There is no size from which the whole page is better. A second test, also with v2, took dot screens at 0, 15, 30, 45 and 75°, 2.5 to 15 px apart, and four comic pages with a screen laid over, gray and in four inks, at 40 to 98% of the page. What was left of the dots, moiré included, at the reading size against the whole page:

- **Dots up to 8 px apart, from 90% on:** medians within 0.3 levels, at most 1.4 more. A faint pattern seen there is the model's own: a whole page with dots 8 px apart keeps one too.
- **Dots up to 8 px apart, below 90%:** the median is 0.4 levels less on the synthetic screens and 0.1 more on gray comic pages, at most 3.2 and 1.5 more. Comic pages in four inks can keep more: the median is even at 40%, 1.1 levels more at 60% and 0.5 at 80%, at most 5.2 (at 40%).
- **Dots 10 to 15 px apart:** v2 leaves many of them on the whole page. The reading size leaves fewer at every size, by the median.

Not tested: v3, imported models, and sizes below 40%.

### Output over 32 MP

No upscaler runs on a reduced input. A model whose output of the page would pass 32 MP (`AiPages.steps`, `PageLimits.maxOutputPixels`) runs as follows:

| Model | Runs |
| --- | --- |
| 3x or 4x with a 2x of its own (OpenComic Upscale Fast v2, Real-ESRGAN AnimeVideo v3, xBRZ), where the 2x output fits | That 2x in its place, downloaded when first needed (`Models.twoX`) |
| Any other: no 2x of its own (LSDIR 4x, an imported model), its 2x download failed, or even the 2x output passes 32 MP (pages over about 8.4 MP) | As the chain's fallback upscaler says (`Prefs.aiFallback`, `Oversize`) |

The fallback upscaler, one for the manga chain and one for everything else (Settings › Image processing, advanced):

| Choice | Runs |
| --- | --- |
| None, skip (default) | Nothing: the upscaler is left out; the chain's other models still run |
| A 2x model (from the catalog, imported, or xBRZ 2×) | That model in the upscaler's place, downloaded when first needed |
| Run main upscaler anyway (slow!) | The upscaler itself on the whole page, its output reduced to 32 MP as it is made |

- A fallback whose own output passes 32 MP has it reduced as it is made: each tile's output is resampled into a 32 MP page before the next tile runs (`TileEngine.Shrink`), so no full-size output is ever held. Tiles keep wider margins so the resampler never reads past what a tile computed; the result matches resampling the whole output at once.
- A 4x model passes 32 MP on pages over about 2.1 MP, a 3x one over about 3.7 MP, a 2x one over about 8.4 MP.
- The page waits while a 2x model downloads, as for any model of its chain. The upscaler it replaces is not waited for, nor opened for that page. Upscaling whole books goes by the same rule.
- Processed pages are kept by the models that ran: a fallback run is kept apart from the upscaler's own and from other fallbacks', so changing the setting makes those pages again.
- Page info names the models run at 2x, left out, replaced by the fallback, or with their output reduced (`AiNote`).

### How a page is processed

1. The page is decoded again at full size.
2. It runs through the models its display size calls for, in turn (`AiPages.steps`, `AiPages.chain`), a last descreen model on the page [at its reading size](#descreen-at-the-reading-size). Each model's output replaces its input, which is let go of at once.
3. The result is resampled to exactly the plain page's size and crop, so it swaps in without a jump.
4. It replaces the plain page in the page cache.

Pages over 8 MP get the same page time as any other; when their models take longer than readers turn pages, "Processing can't keep up" says so.

### Memory of a large page

A 23 MP page (4000 x 5750) takes 88 MB as ARGB (MB here is 2^20 bytes). What a 1x model in 384 px tiles (waifu2x vgg_7, fp16) holds while it makes one, on the reference tablet:

| Held | MB | Where |
| --- | --- | --- |
| The decoded page, let go of once the model's output replaces it | 88 | Native heap |
| The model's output, filled tile by tile | 88 | Native heap |
| The zoom detail of the page read | 88 | Native heap |
| The rest: ncnn, the driver, free space in the heap (not told apart) | about 30 | Native heap |
| Tile buffers (feature maps and scratch), shared | 222 | Graphics |
| The rest: staging buffers, textures of pages replaced (not told apart) | about 40 | Graphics |

- Measured with both savings below, in one run of five pages, each read for 130 s: the most seen was 921 MB, 423 MB of native heap and 498 MB of graphics memory.
- Without them, two runs: 1,073 MB (510 and 562) and 1,089 MB (529 and 560). Of the 152 MB less than the first, 87 are native heap (the zoom detail let go of earlier) and 64 are graphics memory (tile buffers shared).
- The same pages read unprocessed took up to 129 and 219 MB.
- That is no ceiling: graphics memory still rose by about 19 MB with each page read, processed or not, so a longer run may take more.
- While a page's output is being made, its zoom detail counts in the budget as if held (`DetailStore.coming`), so the details it will push out go then and not only once it is done. A page stopped or failed halfway leaves them gone; one no model changes takes none.
- A page made two or more items ahead (a reader turning pages about as fast as they are made) ranks farthest at first. The details of the page read and the next both stay until the turn, so up to then the native heap holds up to 88 MB more: about 511 MB, 1,009 MB in all, computed from the 921 MB above. The turn lets go of the detail of the page before.
- The tiles of a page this large share their GPU buffers ([below](#shared-tile-buffers)). They are freed after every page.
- Smaller tiles take less: 95 MB at 256 px, computed. Their margins cost about 10% more pixels to work through.
- A 4x model run anyway on such a page holds the 88 MB page and its output reduced to 32 MP, 128 MB.

### Shared tile buffers

ncnn's own pool gives each buffer the first free range that is large enough. A model whose layers widen outgrows its first blocks, and they stay behind: 304 MB held where a tile uses 220 MB at once. Tiles can instead share buffers laid out largest first by when each is in use (`BufferPlan`; "greedy by size", Pisarchyk and Lee 2020), which hold 223 MB.

Pages take the pool, except where memory needs the smaller layout (`Session.shares`):

- a page that takes 128 MB or more with its output: from 16.8 MP at 1x, 6.7 MP at 2x, 3.4 MP at 3x and 2 MP at 4x, or with an output reduced to 32 MP,
- tiles, or pieces of a page run untiled, that fit the memory budget but may pass it with what the pool holds for them, taken as 1.6 times what they use. The GPU's largest single buffer does not count here: the pool makes none larger.

The 1.6 is a cautious guess, not a measured limit. On a PC's GPU the pool held 1.4 times the shared layout for waifu2x vgg_7 at 384 px, 1.2 times for compact models at 256 px and as much at 192 px. Computed for vgg_7, it holds 1.3 to 1.4 times what a tile uses at 512 to 256 px and more than 1.6 only for tiles of 51 MB or less. Other models were not measured.

How it works:

- The first run of each input shape, usually in the check at a model's opening, takes the pool and is recorded. Later runs of the shape can share.
- A run that asks for other buffers than recorded gets them from the pool, and so does its shape from then on.
- The check at a model's opening runs its first page on the pool and the second, shifted one in shared buffers, then compares the two. A GPU that goes wrong with shared buffers fails it as with any wrong output: smaller tiles, fp32, then the CPU. The check runs the model's tiles, not the larger pieces of an untiled model.
- On a PC's GPU both ways gave the same output to the bit: five models with the layout as first built, and waifu2x vgg_7 alone with the code as it is now. Not compared on the tablet's GPU.

**Speed.** One run suggests that sharing slows pages by about 9%. It is not settled whether sharing does. Measured on the reference tablet: the same book of 23 MP pages, model (waifu2x vgg_7, 384 px tiles) and pace, one run a row, in this order:

| Tile buffers | First page | Next four pages | Most memory |
| --- | --- | --- | --- |
| Pool | 30.5 s | 30.7-31.1 s | 1,073 MB |
| Shared | 30.3 s | 33.4-33.8 s | 921 MB |
| Pool | 30.6 s | 30.7-31.3 s | 1,089 MB |

Times are the model's part of each page. The builds also differed in when zoom details are let go of, in ncnn's debug info, and in code this chain does not run.

What speaks against sharing itself:

- The first page of the shared run already shared (its graphics memory was 65 MB lower) and was as fast as the pool's. Every page takes its buffers anew, in the same layout.
- On a PC's GPU both ways ran the same 25 dispatches and 51 barriers for a tile of this model. With the pool 18 of the barriers wait for nothing, with sharing all wait, but every dispatch has another wait before it either way: no work ran in parallel that sharing serializes.
- There a tile of this model took the same GPU time at 384 and 256 px (median ratio 1.00, 24 pages each way in turns) and 7% less with sharing at 192 px. Leaving out the added waits changed nothing. Memory type, staging buffers and descriptors were the same.

These two PC results are for waifu2x vgg_7 only, a plain chain of layers. Models with branches were not measured for barriers or time; there the pool may let work run in parallel that sharing serializes.

Ruled out from the code and the log: the pace held for a tile size only picks sizes and adds no waits; zoom details let go of earlier free memory before a page and leave its tiles alone; CPU time was the same.

Still open:

- Whether the tablet's GPU ran at a lower clock in that run. It was not logged, and ncnn's times on this GPU have differed by more between sessions with no change of code.
- Whether where the buffers lie in memory costs time on that GPU. The 192 px result shows that it can matter by several percent.
- Whether the added barriers cost time on that GPU. With sharing, 18 more barriers a tile name a write to make visible, which can cost cache work, depending on the driver. That was timed on the PC's GPU only. The fast first page of the shared run speaks against a fixed cost a tile, but it is one page.

`AiCheckService --es do a3 --ez buffers true` times one page both ways in turns, with the clocks, in one session ([development.md](development.md#ai-models)). Reading it:

- As fast both ways at the same GPU clock: sharing does not cost time, and the slow run had another cause.
- Slower with sharing at the same GPU clock: sharing costs time. This does not tell the buffers' place from the barriers. A build that gives the pool's buffers the same access flags as shared ones would: it adds the barriers and leaves the buffers in the pool.
- Different GPU clocks: no answer; run again.

### Gray pages

A page's source is gray when its chroma averages to about zero (`GrayPages`): red and blue each average within 1.5 codes of green over the page, and within 8 codes over each 64-pixel block. Single pixels may differ.

- On a gray page each model's output is collapsed to gray (luma) before the next model or the resampling reads it, so no model adds color to it.
- Chroma noise and color fringes of a scanned black-and-white page average out, so the scan counts as gray.
- A paper tint (sepia) is a steady offset and counts as color, as does a colored area in a block (a title, a panel); these keep what the models make.

### Queue order

- The queue works on the item being read, then the next one.
- Pages [kept on disk](#processed-page-cache) are read back on a thread of their own, one at a time in the same order, so none waits for a model opening or for another page's tiles.
- Models run on one page at a time on one background thread; a page no longer wanted stops. A model opening for that page [opens first](#when-an-opening-stops), and the page wanted next runs in it.
- The item read's models wait while the next screen (both pages of a spread) is being decoded or measured for its crop (`PageAdapter.aiRead`). So at opening, after a jump, or when turns outrun the read-ahead, the order is: decode the item read, decode the next screen, then process the item read. The rest of the read-ahead decodes beside that work. In steady reading the next screen is decoded already and nothing waits.
- That wait ends when the next screen's decode ends, fails, or is stopped. Pages kept on disk of the item read are read back without it.
- Until the item read's kept pages show, the models start on no page past it.
- Work past the item read waits while a page read ahead is being decoded or measured for its crop (`PageAdapter.aiAhead`), and while a page of the item read waits.
- During these waits the pages under way go on. So do the read-backs from disk of the items a skip-ahead passes and of a hold (both below).
- Tiles wait while the reader is touched or scrolling, so the GPU leaves its frames alone.
- The queue pauses while the reader is out of sight.

### When the reader turns faster than a page takes

`TurnPace` and `AiLead` compare the median of the last three turns against the chain's measured page time. When turns are faster:

- The work starts at the first page the reader will see processed for at least half a turn.
- Pages kept on disk are read back first.
- The page under way goes on while the reader has not passed it.

While the reader flips through pages, the queue holds (`AiHold`). Flipping means the last two turns each came sooner than 1.5 s and than the chain's page time (as measured on this device, else from the catalog):

- No new page starts until the item read has stayed up for the last turn's interval plus a fifth.
- That wait is at most 1.5 s, or the chain's page time if shorter.
- So while flipping steadily, each turn comes while held.
- Reading slower than that is never held, however slow the chain; the skip-ahead above decides alone.
- Meanwhile only pages kept on disk of the item read and the next item are read back.
- The page under way goes on while the reader has not passed it.

### When processing can't keep up

Each item read (a page or a spread) can be a sample (`AiSample`, `PageAdapter`) of whether processing keeps up with the reader (`AiKeepUp`). It is a sample when:

- at least one of its pages needs a model run under the chain read now: not read back from the processed-page cache, and not skipped as needing no model at its size, too large, translucent or failed (a page that ran out of time does count);
- it stayed up at least 1.5 s;
- it came by a turn to the next item: not the first after opening the book, a jump or a turn back, and not a sample already since the book was laid out or its chain changed;
- nothing else held processing back while it was up: battery saver, a model downloading or short of memory, the reader hidden, pages made again after a relayout or a chain change. Heat does not: it counts as slowness, unless a [whole book](#whole-books) is being upscaled, whose doing it may be.

The item finished when the processed version of each page that needed a run showed for more than 3 s before the reader turned away. An item whose pages were all processed when it came up finished however briefly it stayed.

- Once 10 samples are in, fewer than 7 finished brings the note (Settings → Image processing → **Warn when processing can't keep up**). The window then starts over.
- The last note's chain and time are kept (`Prefs.aiPaceAlert`, not backed up). No other note comes within the hour while that chain is read, across books and app restarts.
- An item of another chain read, sample or not (a book opened or reached that runs other models), or a change of the book's chain in settings, starts the window and the hour over: one chain at a time is remembered. A book with image processing off changes nothing.
- A note due while a sheet, dialog or menu is open is dropped: the window starts over and the hour is not spent.
- The note is the reader's own bar (`ReaderNote`): one at a time, 8 s (longer where the system's accessibility settings ask for it), above the bottom bar or the preview strip. The end card and the hint move above it. Opening the sheet or another book, or rolling into the next chapter, takes it away. So does coming back from Settings with the warning off or other models running.
- Its **Turn off for this folder** stores None at every step as the folder's picks, or as the book's own when it has its own picks or no folder.

### Suggested models

`ViewerActivity.suggestAi` judges a book once its first page shows, and a chapter rolled into as it is reached (`AiSuggestion`).

- `PageSource.pageHead` reads the first 64 KB of three pages from the middle on. On a share, zip, RAR and tar books fetch little more than that per page; a 7z's reads grow as any stream's.
- A JPEG XL page holding a JPEG, as Compact makes them, is read whole and [its JPEG rebuilt](#jpeg-xl-pages-holding-a-jpeg). Judging stops once the pages left can't change the answer.
- `JpegTables` and `JpegQuality` estimate each page's quality from its luma table. More than half must be below 90. A page that is no JPEG and holds none, or whose tables lie past its first 64 KB, counts as fine. The limit of 90 is a chosen one.
- The direction may still be found after the book opens; the suggestion waits for it, since it decides the default chain and so the cleanup. Found after a page was turned, it holds from the next open on, and so already for the suggestion.
- A model used is stored as the folder's pick at artifact removal (`Library.folderAiPicks`). A folder row with no step picked does not count as models of its own. No and Undo set `Library.aiSuggestDeclined`.
- The checks run again when the bar can show: it waits while the window has no focus or another bar is up. An offer up while Settings is open is checked on return, and goes when nothing, or another cleanup, is to be suggested by then.

### Time limits

A page's time is 30 s. For a slower chain it is 2.5x the catalog's cool time for its input, up to 120 s. The factor covers warmth and the background priority of the models' thread. Every step shares this time, descreen included.

- Each model keeps back what the models after it are expected to take.
- A chain expected to run past its time at the rates measured on the device falls back before any model opens, and before the page is decoded, where the page's size is known.
- Those rates drift back toward the catalog's with each page refused so.
- A run cut short after four tiles, or half of them if fewer, counts as its whole input: its first tile once, the rest at their pace. One cut shorter teaches nothing.
- Nor does an input under 187,500 pixels (an eighth of the reference page), as a banner or a logo: it takes a whole tile for its few pixels. The page's time is not learned from it either.
- Nor does a thin strip that takes over 1.5 times the reference page's tiles for its pixels.
- A page the reader turns past is such a run too. So a model slower than its catalog time is known as slow even while no page finishes, and the skip-ahead starts far enough ahead.
- A page that times out or fails keeps its plain rendering.

### Page times

What a model takes for a 1000x1500 page, in the order `PageTimes.estimate` looks for it:

1. The time the reader learned on this device.
2. For an imported model, its time at import.
3. The catalog's time while reading (`AiModel.readingMs`), where one was measured: 22 s for 2xNomosUni, 15.7 s for OpenComic 2x, 14.8 s for OpenComic Artifact Removal Fast v2 and Descreen Hard Fast v2. Smaller tiles and background priority are in it, so the pace learned from other models never lengthens it: on the reference tablet itself, single models ran at 0.7 to 2.3 times their catalog time, most above 1. Under a pace of 1 it is shortened. So a device slower than that tablet, or only a little faster, is told the tablet's time until it has run the model.
4. The catalog's time alone (`pageMs`), times that pace: the median of learned over catalog time, of the models learned on the same engine.

- The pickers, the load bar and the "Slow" line go by it. Keep it simple hides a model from 16 s by the catalog alone (`AiModel.slow`): 2xNomosUni.
- The skip-ahead starts from the same estimate, until the reader has measured a page itself.
- The [time limit](#time-limits) goes by the time alone.
- The Upscale sheet and its estimates go by `PageTimes.estimate` too: a job opens models with the reader's tile choices, 200 ms bound and background priority. Upscaling books with waifu2x 2x took about 5 s a page in the models: its time while reading (5.2 s), not its time alone (3.4 s). No job was timed with 2xNomosUni or OpenComic 2x.
- Only these two have a time while reading. Until this device has learned a pace, other models show their time alone, so one listed as faster can be slower in the reader: LSDIR shows 14 s and took 26 s.

### Heat, battery saver and downloads

Heat or battery saver (`AiConditions`) or a model still downloading puts the queue off for 15 s, doubling to 2 min.

- A page waits only for the models it runs: at a size its chain's upscaler skips, it is cleaned up without that upscaler. Where a 2x model runs in the upscaler's place ([output cap](#output-over-32-mp)), the page waits for that one alone.
- A page wanted first meanwhile is tried at once.
- A model download ending or failing wakes the queue.
- A failed download is not retried until picked again.

### A model that does not open

What is free changes, so a model can be refused for memory as it opens.

1. Its pages are put off.
2. It is tried once more with them, no sooner than the queue's first back-off (15 s).
3. If it is refused again, its pages show without it until the reader closes its models (left, or its book's chain changed).
4. Pages it skipped are tried again once the reader returns.

The reader sheet says which model did not open and why.

### Zoom details

A processed page keeps the last model's output at full size as its zoom detail (`DetailStore.offer`). Zooms render from it with the same resampler, never sharpened. A page descreened [at its reading size](#descreen-at-the-reading-size) has none until it is zoomed, unless it was made at its printed size.

Held details:

- A detail is reduced evenly to the page's share of the detail budget: a sixteenth of RAM, 32-200 MB, halved for each page of a spread.
- Details are kept for the item read, the one before it and up to five items after it, and none further.
- While the details held exceed the budget, the farthest is let go of first. The detail of a page being made counts from when its output is begun, at every turn until it is done. The zoomed page's is never let go of while it is zoomed; the other page of its spread goes before it.
- At a new fit or rotation a page whose detail is held is drawn from it, with no model run.

On disk:

- Each detail is also written to disk beside its processed page, as reduced, once its book has been zoomed in. A book never zoomed in writes none.
- The first zoom of a book (a zoom held still, past the fit) is remembered for that book, also after a restart. The details of the book still held are written then, the zoomed page's first.
- At most two writes wait, each holding its bitmap. One past that, or one that fails, is not kept.
- A page read back from disk brings its detail along. The detail is read from disk at its first zoom (reduced again if its share is smaller now) and counted in the budget from the start.
- A zoomed processed page whose detail was let go of reads it back from disk at once, off the models' thread, so it never waits on a page being made (`PageEnhancer.readBack`).
- A zoomed processed page with no detail on disk zooms from the plain page (one descreened at its reading size: from itself, enlarged) while its detail is made again, every model on the whole page. It goes before the pages read ahead: a page read ahead under way stops and is made again after. The zoom redraws once the detail is there. When the models skip it, the zoom keeps what it shows and the page read ahead runs again; the detail is tried again like any skipped page.
- Turning on stops making a zoomed page's detail; turning back starts it again. In a continuous column, a zoomed page still in view beside the page read has its detail made once no other page waits.
- A detail on disk that no longer reads is deleted and made again at the next zoom.

### Processed-page cache

Processed pages are kept in `cache/ai-pages` (`ProcessedStore`) as lossless JPEG XL at effort 1, or PNG where libjxl is missing. They show even while image processing is paused.

Reading back (`PageEnhancer.readKept`):

- It has its own thread at background priority, which libjxl's threads for it take over, so the page read decodes first.
- A read stops between the decoder's steps once its page is turned past, its chain changes or the reader hides. The file stays.
- A page whose file is gone, trimmed meanwhile or does not read goes to the models.
- A page models already work on stays theirs.

A page is keyed by:

- Book ID, page, size and crop.
- The chain with its models' checksums.
- Which of its models ran, and whether a descreen model ran at the reading size. This is decided from the page's size before its decode, so thresholds that run the same models share a page. Where the size is not known before, the handles, book class and ppi are used instead.

Trimming:

- Pages are trimmed least recently read first to 1 GB and a tenth of the free space.
- Zoom details are trimmed first, to half of that, and go with their page.
- Details farthest from their book's bookmark go first: the page open now for the book being read, else the page its history keeps. A page after the bookmark stays before one as far before it. Details of books with no bookmark go first; ties go least recently read first.

### When models close

- Models close when no open book runs them. One still [opening](#when-an-opening-stops) for a page turned past stops.
- Models of a reader that hides or closes stay open 15 s (`HeldModels`), longer while the next reader's book loads. Coming back or opening the next book with the same models then skips their setup. Their weights and GPU memory are kept that long on purpose; once the app is on the background list they close at once.
- Once that book is open, the models it does not run close.
- All close once the app is on the background list.

### Whole books

Upscaling a book ([Upscale](file-operations.md#upscale)) uses the same models, tiles and output cap as the reader (`ReaderAi.upscale`), with these differences:

- Every model of the chain runs on every page, whatever size the page would show at. The last one's output is kept as it comes, never resampled and never put in the processed-page cache.
- A page whose upscaler is left out for the [output cap](#output-over-32-mp) is not made at all, so none is only cleaned and stored lossily.
- A page may take an hour. Nobody waits on it.
- How long its pages take is not kept as the models' page times (`PageTimes`): it works with the app away too, several times slower.
- A model short of memory is waited for, unless it needs more than the device ever gives one (`ModelMemory.most`).
- Its models live on a thread of their own (`JobAi`), apart from the readers'.

The reader goes first (`AiTurns`):

- When a page read needs models, the job's page stops within a tile and its models close before the reader's open. The page is made from its start later.
- The job goes on once the reader has needed no model for 15 s. A page begun between two of the reader's would only be thrown away.
- Each page thrown away all the same doubles that wait, up to 2 min, until one is finished. So a reader turning steadily leaves the device idle, not busy for nothing.
- A page read that heat put off goes first too: the job waits until it was tried again, 2 min and 5 s at most, and so leaves the reader the first cool moment.
- While a reader is touched or scrolls, image processing on or off, the job waits between tiles.
- Its models also close at each pause for heat or battery saver, and when memory runs low.

## Where models come from

Models are downloaded on demand, never bundled, all fetched unchanged at a pinned revision.

### Catalogs

`ModelCatalog` lists ncnn files:

- OpenComic AI's (CC BY 4.0), and others under MIT, BSD, CC BY or LGPL licenses.
- They come from OpenComic AI's model repository.
- The ncnn conversions made for this app (CuNNy, ArtCNN, waifu2x vgg_7) come from the [Emanata model repository](https://huggingface.co/MadameMinty/Emanata) instead, which also holds their originals and the conversion scripts.
- So does Helaman's 2xNomosUni compact multijpg (CC BY 4.0), the author's own ncnn files, which OpenComic AI's repository does not have.

`ShaderCatalog` lists Anime4K's GLSL shaders (MIT), fetched from [bloc97/Anime4K](https://github.com/bloc97/Anime4K) at the v4.0.1 commit and run as chains on the GPU. Shader files two chains share download once and are copied between them.

In both catalogs:

- Each entry has its step (artifact removal, descreen, upscale), scale, size, license, URL and SHA-256.
- `tools/models/check_catalog.py` downloads every file of both catalogs and checks its size and SHA-256, including files whose names the catalog builds in code (each level of a set). `--list` lists them without downloading. It prints size and SHA-256 for new files.

### Storage and download

- `ModelStore` keeps each model in its own folder in `noBackupFilesDir/ai-models`. The folder is not backed up and not cleared with the cache.
- `ModelDownloads` runs downloads one at a time in the app's process, so they go on when Settings is left. A delete runs beside them; it waits only for that model's own download to stop.
- While **Model downloads** asks (`NetRules.askModels`), a download not confirmed is held as `UNCONFIRMED` with nothing fetched, unless its parts are already there. `DownloadAsk` shows the dialog for picks in Settings and the reader and starts the confirmed ones; Download in Models and the detector's Download are confirmations themselves. The app may start a held download by itself again; it stays held while asking.
- On a metered connection a download the user asks for follows **Actions I start on metered connections** (`NetPolicy.start`): Block holds it as blocked; Ask holds one larger than **Large book size** until asked for again. The app does not start a held download by itself while asking would still hold it. A download that waited its turn is judged again as it comes. Under **None** a running download stops between chunks, its parts kept.

`ModelDownloader` fetches each file in these steps:

1. It downloads the file into a `.part`.
2. After a break it resumes with an HTTP Range, starting over when a server sends the whole file.
3. It checks size and SHA-256. A part that does not match is deleted.
4. It renames the file into place.

### The covers' text detector

The covers' text detector (`ModelCatalog.TEXT_DETECTOR`) is stored and downloaded the same way, from a pinned Hugging Face revision. Its folder does not count toward the models' space.

`DetectorModel` starts its download when a cover first needs it (`CoverArt.focusOf`). A cover needs the text of a wraparound cover for two things:

- To pick its front in the library when it has no readable barcode.
- To confirm its barcode's front when the book's direction is settled, in the library and the reader.

The download is optional work (`NetPolicy`):

- It never runs twice at once and starts at most every 15 minutes.
- After 3 failed downloads it does not start until the app starts again or Download in the Models screen asks for it.
- A request the network settings or **Model downloads** hold back is no failed download and is asked again a minute later.

Thumbnails made while the detector is missing are kept on disk under their own name (`-waiting`). They are served only while it is still missing and deleted once it is there.

`tools/text-detector/convert.py` builds the app's own conversion of the official weights, for a host of its own.

## Imported models

Classes: `ModelImports`, `ModelCheck`, `UserModels`.

### The check

1. The picked files are told apart by name, else by the `.param`'s first line.
2. They are copied into a staging folder. The `.param` may be at most 4 MB and the `.bin` at most 512 MB.
3. The model is opened as in [How a model runs](#how-a-model-runs), within the model memory.
4. It is run on the first test picture.
5. It is timed on a synthetic 1000×1500 page.
6. Only once fit, it is run on the other two test pictures.
7. The user sees all three before and after.

How the output looks is never judged.

Test pictures:

- Each picture is cut to the middle square that fits one tile, so each runs as one tile.
- Gray output is collapsed to gray as in the reader.

Timing:

- The page is timed whole while it takes at most 20 s, else from its first six tiles, the first counted once.
- It is one measurement at the device's heat then. Its thermal headroom is kept beside it.

### Limits

| Case | Result |
| --- | --- |
| A page past 30 s | Warned of, going on only on **Import anyway** |
| A page past 120 s (the most the reader gives one) | Refused |
| A check past 2 minutes, counted once no reader page holds the engine | Refused |

Imported models keep the 192 px tile cap (see [Larger GPU tiles for catalog models](#larger-gpu-tiles-for-catalog-models)).

### After the check

- While a check runs a marker names the model. It is read at the next start before the model folder is cleaned, so a check that ends the app is reported.
- A taken-in model keeps its files and what was measured beside them.
- Its processed pages are keyed by its files' checksums like catalog ones.

## How a model runs

Image processing (`ai/`) uses ncnn with Vulkan. ncnn is built from source (`app/src/main/cpp/Ncnn.cmake`, `ai_ncnn.cpp`) into a library of its own (`libaincnn.so`), loaded on first use.

### Tiles

A model (`.param`/`.bin`) runs over a page in fixed-size square tiles (`TilePlan`), one page or model check at a time in the process (`TileEngine`).

- Tile cores are whole 8-pixel steps starting at multiples of 8, so GPU kernels working on pixel blocks round each pixel alike in every tile.
- Tiles keep only pixels that saw all their context.

### Untiled pages

Some 1x models see too far for the usual tiles. The catalog marks them, with their reach (`Untiled`): today OpenComic AI Artifact Removal Balanced v3, reach 120 px (it works at a quarter of the size after a pixel unshuffle).

- The probe takes that reach where it cannot settle its own, instead of refusing the model.
- On the GPU, a page runs in one go when its working memory fits the share one tile may take: the measured bytes per input pixel (the CPU probe's, or the GPU check's when more) times the page's pixels. Its largest feature map must also fit one GPU buffer: the GPU check's largest buffer per input pixel times the page's pixels (all its working memory where the driver does not tell).
- Its input is the page widened and heightened to a multiple of 8 px by repeating the far edges: a model working after a pixel unshuffle gives wrong output on other sizes. The extra output is dropped.
- A larger page runs in the fewest large pieces that each fit by the same two measures (`TilePlan.pieces`), so their count follows what the device reports, not a size fixed for one device. A 5 % share of the buffer is kept spare: the largest buffer per pixel, measured on a 512 px tile, came out slightly larger on a 2.5 MP input. On the reference tablet a 2000 x 3000 page takes 4 pieces (2 x 2) and a 2480 x 3508 page 5 (full-width strips).
  - Each axis is cut evenly at multiples of 8 px into piece cores that abut. A piece reads the reach (rounded up to 8 px) past each cut and the page's edges as a whole page does, so every pixel it keeps saw all its context.
  - The join is a crop, as with tiles: each output pixel comes from the one piece whose core holds it; the rest is dropped. Nothing is blended.
  - Of the layouts with the fewest pieces, the one reading the fewest pixels in all is taken.
  - Pieces run one after another; each piece's buffers are freed before the next runs. Only the page's output is held between them.
  - Between pieces a run stops as between tiles: for a cancel, a page turn, heat, battery saver or its time.
  - A page's expected time and its time limit count the pixels its pieces read, overlaps included.
- A page whose pieces would read more pixels in all than its tiles runs in the largest tiles that fit by the measured bytes per pixel, up to 512 px, with the reach as margin. No tile sizes are timed for these models.
- A run whose feature map still passes the GPU's largest buffer is run again in smaller pieces, or in tiles once pieces no longer pay. Inputs that large run in smaller pieces from then on.
- A whole page or piece is one run: a cancel or page turn waits for it to end.
- On the CPU, such a model always runs in tiles.

### Opening: the CPU probe

Each model is first opened on the CPU, in fp32, and measured (`ModelProbe`):

- Its scale and edge trim, from two input sizes.
- Its context. Busy strips (a row and a column, 64 pixels thick) are run whole and cut. The context is how far from the cut the output changes by more than 2 codes.

A model is refused when:

- Its output still changes 64 pixels from the cut, unless the catalog gives its reach ([Untiled pages](#untiled-pages)).
- Its `.param` has layers mixing the whole tile: global pooling as in Real-CUGAN's squeeze-excitation, reductions, per-image normalization.

### When an opening stops

Opening a model can take longer than a page is up: several seconds while its tile sizes are timed and checked. It runs once and serves every page after it:

- A page turned past while a model opens for it ends once that model is open. It opens no other model and runs no tile. The model stays open for the page wanted next.
- An opening whose page was turned past stops only when nobody can use the model any more: the reader closed or hid, or no open book runs the model (another chain, or image processing off). It stops before its next run, and nothing of the model stays open.
- The same goes for every model of a chain, a 2x choice or fallback opened in the middle of a page, and shader chains.
- In a [whole book](#whole-books), an opening stops with its page: canceled, or for a reader or a calibration that goes first. The job's models close then anyway, and it starts again only once the reader has been quiet for a while.
- Its probe and checks run on while the reader moves. Its timings wait, so the GPU is left to the page turn and its clock is not misread. So does a shader chain's seam check, whose runs are its timings. Each wait lasts as long as the movement, and a size is settled again at most 3 times, so turns delay an opening but do not start it over.
- Everything else on the models' thread waits for it. Pages kept on disk [don't](#processed-page-cache): they are read back meanwhile.

Opening again a model whose tile size and engine are settled costs the CPU probe, loading its weights on the GPU and one check of the chosen size: about 2.4 s for waifu2x art in 384 px tiles on the reference tablet (0.13, 0.75 and 1.5 s, added up from logged steps).

### Memory

The model's share of memory (`ModelMemory`) is an eighth of the device's memory, at most half of what is free, weights included.

- Every probe run counts the working memory the model holds: feature maps and scratch, on the GPU and the CPU, through counting allocators in `ai_ncnn.cpp`.
- A run that would need more than the model's share at the bytes per pixel measured so far is not started, and the model is refused. Heavy 4× upscalers work at output resolution, and strips keep the largest probe near a tile's cost.
- Weights count as loading them grew the native heap and the GPU's memory. ncnn's fast 3×3 convolutions hold several times the file.
- While the GPU is checked, the CPU's and the GPU's copies of the weights count together.
- Tiles are then sized by the larger of the estimate and the measured bytes per pixel.
- A GPU tile size whose check held more than its budget is passed over.

### Tile size

Tiles are the largest size up to 192 that meets both conditions below. They are larger when the margins would keep less than half of a tile.

- Its estimated working memory fits a quarter of the GPU's memory budget (256 MB on the CPU).
- Its largest feature map fits one GPU buffer (`maxStorageBufferRange`). Past it the output comes back wrong without an error.

### The GPU check

On the GPU the model is then checked at that size:

- A page tiled two ways must agree within 2 codes.
- The output must match the CPU's fp32 output apart from rounding noise.

Precision:

- A GPU that supports fp16 storage or packed fp16 (pairs in 32-bit words, computed in fp32) is checked in fp16 first, with only the fp16 modes it supports turned on.
- ncnn reports packed fp16 on every Vulkan GPU, so every model is checked in fp16 once.

Failures:

- Seams from fp16 rounding widen the margin by 8 pixels, at most 3 times and while fp16 stays the cheaper per pixel. Then fp32 is tried; for a model whose pages explore tile sizes, a smaller size first ([below](#larger-gpu-tiles-for-catalog-models)).
- Other failures try the next smaller size.
- A model that fails in fp16 at every size opens in fp32 on that GPU from then on, until a system update, new model files or a new `TileTuning.VERSION`.

### Larger GPU tiles for catalog models

Catalog models may take larger GPU tiles (`TileTuning`): 192, 256, 384 or 512 px. Real pages choose among them on each device. A synthetic timing cannot: the GPU's clock governor gives a timing burst a different clock than real pages, in both directions and differently from session to session (CuNNy 8x32: 384 px tiles timed at 190-230 ms ran about 96 ms in pages; 192 px tiles timed at 9-18 ms ran 14-27 ms in pages). So the timing only screens, and pages decide: explore each size on real pages, commit to the best, explore again on drift. This applies to every tiled catalog model: CuNNy, ArtCNN, waifu2x (art and UpConv7), OpenComic AI's models except the untiled Artifact Removal Balanced v3, Real-ESRGAN and LSDIR. Catalog times other than CuNNy's and ArtCNN's were measured before pages chose.

Screen, at a model's first open:

- Each size is timed as a page loads the GPU: smallest first, its tiles back to back, untimed for the first 0.5 s, then in windows of at least 3 tiles and 150 ms until two windows in a row agree within 15% (or 2 ms; at most 6 windows). No run starts while the reader turns a page or zooms; a size it interrupted settles again, up to 3 times. The last size's buffers are freed first.
- A size passes when it runs, its timed tile takes at most 300 ms, 1.5 times the pages' 200 ms bound (deliberately loose: in seven bench sessions timed tiles ran up to 2.1 times slower than the same size's exploring page tiles, though no size whose pages ran within 200 ms timed past 239 ms; in four sessions on AC power 8x32's 512 px, whose exploring page tiles ran 203-225 ms, timed 201-300 ms), it fits the tile memory budget and one GPU buffer, and then passes the GPU check above. The timing does not rank.
- A size whose fp16 check shows seams is checked again at a margin 8 px wider, as above, while that pays for that size; it then runs at its own margin. The other sizes keep theirs.
- A smaller size (128 px, below the 192 px cap) is checked, at the measured margin, only in two cases:
  - No screened size passes at any margin. Those with seams then leave the exploration, and the smaller size is chosen unless a size short of memory still waits.
  - Every size that passes needed a wider margin, and the smaller size may take a page through sooner (`TileTiming.maySooner`): its tiles at the measured margin, at the time per pixel of the smallest size timed, against the larger sizes' timed tiles at their margins. Once it passes, pages explore it with the others and decide.
  - Example, OpenComic AI's compact artifact remover on the reference tablet: 192 px (timed 140 ms) and 256 px (255 ms) show seams at the measured 8 px margin, 128 px does not. At 16 px a 1000x1500 page would take 9.8 s and 8.9 s in them, against 7.8 s at best in 128 px tiles, so 128 px is explored too. Whether 16 px hides the seams there is not measured yet.
  - That best case assumes 192 px's time per pixel. A compact 2x upscaler there took about twice that in 128 px tiles (a page took 11.8 s, against 5.4 s in 192 px); at that ratio the example would take about 15 s. Exploring 128 px then costs a few slower pages and one check more per open until a size is chosen, and pages choose a larger one.
- Extra checks when opening: none for a model whose screened sizes pass at the measured margin. Each size with seams adds one check per wider margin tried (at most 3), and the smaller size one; where no screened size passes at any margin and the smaller one shows seams too, it is widened as well (at most 3 more). In the example a check took 0.7 s (128 px) to 1.8 s (256 px): 5 checks instead of 3 if 16 px is enough, at most 9, as 128 px passes. With seams in every size at every margin it would be 11, then fp32. Once a counted page ran in a size at a wider margin, later opens check that size from that margin on.
- A size is not timed when the least time per pixel of the sizes below puts it past 450 ms (the highest estimate in seven bench sessions: 391 ms, for 8x32's 512 px, timed at 201 ms). Past 300 ms a timed size ends the climb. A timed tile holds up a page turn at a first open for as long as it runs: timed tiles ran 0.51 to 1.93 times their estimate, so a size estimated just under 450 ms may hold one up for about 870 ms.

Explore, on the pages the reader runs:

- The session holds every size that passed, checked, and runs each page in the size being explored: first the size the 192 px cap would give, then the others smallest first.
- After a switch of size the first page with a pace is not counted (the GPU's clock ramps); then 2 pages are, or 3 when the two's times per tile differ by more than 15%: the median of three then sets it, so one page off the rest cannot (one CuNNy faster page at 10 ms tiles among pages at 15-16 ms put 192 px under 384 px; its next 10 pages ran 15% slower than 384 px's). In four bench sessions, 14 of 144 explored sizes had two pages that disagreed so. A page's pace is the median of its tiles past the first; a page with fewer than 3 such tiles, a page that stopped before its last tile, a page run in pieces, a page shrunk as it is made (wider margins, a resample in each tile's time) and a canceled page do not count.
- A size whose first counted page runs past 300 ms a tile is dropped at once. So is a size whose pages run out of their time before their last tile 5 times in a row with none of its pages counted between: an exploration never waits on a size whose pages never end. Only running out of time counts, each size on its own count: a page paused by heat or battery saver, or whose model failed, counts toward nothing. When every size is dropped so, none is chosen: the exploration does not count toward the three, and a later open explores afresh.
- What was explored is kept after every counted page, so an exploration goes on across opens and survives the app's end. A size short of memory at an open (not one with seams) waits for a later open: nothing is chosen while it waits, and pages run in the best size explored so far. At the third open short of memory it leaves the exploration, its counted pages dropped with it, and the sizes explored choose: its pages are not enough to choose it when two disagree (the case a third page settles), and a size an open often cannot hold would often not run once chosen.
- Two pages: in two bench sessions of 10 pages per model at one size, two pages' median was within 6% of all pages' in 15 of 18 series; the other three were runs of several pages at another GPU clock, which three pages did not catch either. Against the 10 pages that followed at the size chosen, a page time from two explored pages came within 0-11% in 17 of 18 series; in one (4x16's 512 px, a ramping clock) the 10 pages ran 29% slower. That is wider than the 5% tie below: of two sizes within about 10%, either may win.

Commit:

- Once every size is explored, dropped or left out: of the sizes explored and not dropped whose tile pace in pages is within 200 ms (where a run stops for a cancel or a page turn), the one that takes a 1000x1500 page through soonest: its pages' time per tile past the first, all between tiles included, times the tiles that page needs at that size and at the margin its pages ran at (kept with each page, so a size not checked at this open counts at its own margin). The tiles' median alone favored small tiles: CuNNy 4x12's 192 px tiles at 22 ms (whole ms) came within 5% of 384 px, though 192 px pages took 14% longer. Page times within 5% go to the smaller size. With none within 200 ms, the smallest size.
- 200 ms bounds the median tile of a size's pages, not single tiles: in four bench sessions on AC power, single tiles of a committed size ran up to 201 ms, and a page's first tile up to 314 ms.
- 200 ms, not the 150 ms shader chains keep: a chain runs alike in tiles of any size, so smaller tiles cost it little; an ncnn model's smaller tiles can cost seconds a page (CuNNy 8x32: 384 px tiles at 140-172 ms in pages, 1.92 s a page; 192 px, 4.09 s).
- The choice is kept per GPU, precision, model files, OS build and rule (`TileTuning.VERSION` 6), with each size's paces. Later opens check the chosen size alone.

Drift:

- A size whose explored pages (2, or 3) ran within 200 ms at their median is held to that bound from its first page once chosen: every page past 200 ms a tile counts. Only explored pages set this: a size chosen without being explored within the bound (the smallest, with none within it, or the only size whose check passed) is held to the 25% below alone, whatever its later pages run at.
- Its first 4 counted pages once chosen also join its explored pages; its pace is the median of the 6 (7 with a third explored page). The explored pages may come while the GPU's clock still ramps: in a cool bench session, 4x16's 512 px pages explored at 84 ms, then ran at a 101 ms median, some pages at 106-116 ms.
- After them, a page more than 25% slower than that pace counts too; a page that does not count clears the count. Those first pages set only the 25% baseline: a size explored at 190 ms whose next pages run 210 ms is not let off the bound by a pace of 210.
- 3 such pages in a row start a new exploration (screen and pages) at the next open; the size runs on until then. Three explorations at most per key. A new OS build or rule explores afresh.

A size that fails to run, or a failed check, may take the last size left to explore out of an exploration; the sizes explored then choose at the next counted page or open.

Cost: each size explored costs 3 pages (1 while the clock ramps, 2 counted; 4 when a third counts), so 12 to 16 pages for the 4 sizes, once per model and key. While exploring, a page may run a size whose tiles run slow, and a cancel or a page turn waits for the running tile: 300 ms bounds an exploring size's timed tile and its first counted page's median tile, not single tiles, which ran up to 355 ms (426 ms a page's first tile) in seven bench sessions. Pages in an unfavorable size run slower (in one reader session waifu2x art's 192 px pages took 4.3 s against 2.2 s at the 384 px it chose). While exploring, every screened size not dropped is checked at each open; a size that ran in the timing or on pages is not marked as being tried at its check.

A size that is too large:

- A size is remembered as too large when it fails to run (an allocation past the GPU's memory), at the check or on a page, or when the app ended while trying it first.
- The model then opens again in smaller tiles; sizes at or past it leave the exploration.
- A failure of the default size too, or of the CPU reference, is not blamed on the larger size.

Imported models keep the 192 px cap.

### GPU or CPU

A model no GPU setup passes, or every model without a usable Vulkan device, runs on the CPU.

- It runs with one thread per large core, in fp32.
- The CPU's fp16 kernels differ by tile shape enough to show as seams.

In the reader, the first GPU setup that passes its checks is then timed against the CPU (`EngineTiming`), once per GPU, precision, OS build and set of model files. As for tile sizes, a timing screens and pages decide: where the timing picks the CPU, the CPU's own pages confirm it or give the model back to the GPU. A GPU setup that fails its checks still sends the model to the CPU at once.

- When: at the model's first open; where pages explore its GPU tile sizes, at the first open after the size they chose has its pace (its explored pages and 4 more).
- Timing: both engines run tiles of one noise input back to back: one untimed run, untimed runs until 0.5 s from the start, then at least 3 timed tiles over at least 300 ms. A run around which the reader held (a page turn) is not counted, and settling starts over once it lets go, up to 3 times. Each engine's time for a 1000x1500 page is its timed tiles' mean times the tiles that page takes; its CPU time (the process's) likewise. A mean over 300 ms or more keeps the ms clock's rounding under 1 %.
- The GPU's figure, where pages chose its size, is its pages' time in that size; else its timing's, in the size whose screened tiles take that page through soonest. The GPU is timed in that size either way, for its CPU time (about 0.8-1.4 s on the reference tablet).
  - Why in that size: in one its pages did not choose, 512 px, CuNNy 8x32 timed at 3.2 s a page on the reference tablet, while its 384 px pages ran 1.7-2.1 s, and the CPU (2.1 s timed, 2.3-2.5 s in pages) won wrongly.
  - In the size pages chose, GPU timings came within -7 to +12 % of the pages that followed for 3 of 4 models; for the fourth, 27 % short in one session and 5 % over in the other. The pages' figure (from 2-3 explored pages) ran 2 % under to 48 % over them. Which of the two estimates the GPU better is not established (2 sessions); waiting for the size's pace narrows the pages' spread.
- The CPU runs in its own size (below).
- Rule: the CPU wins when its page is at least 1.7x as fast as the GPU's (`EngineTiming.CPU_FASTER`); short of that the GPU runs, whatever either's CPU time.
  - Why a fixed bar: energy is not measured on each device, and the GPU uses far less of it. Resampling on the reference tablet on battery used 2.2-2.8x the energy per page on the CPU, and processed pages there took 3-23x less CPU time on the GPU, which also leaves the large cores to the reader's decodes. Calibration holds the CPU to the same bar for plain pages ([formats.md](formats.md#how-the-winner-is-picked)). The bar is a decision, not fitted to measurements.
  - So the light upscaler CuNNy faster stays on the GPU of the reference tablet, though its pages ran 1.63x as fast on the CPU (438 against 712 ms).
- Cut-off: the CPU's timing stops once it falls behind: after its first run when that run alone (not held) takes past the GPU's page over 1.7, else once 3 tiles are timed, after each at their mean so far. No CPU pages run on trial unless the timing already finds the CPU 1.7x as fast. Its settling tiles do not judge it: on the reference tablet its first tiles at a cold clock took about twice as long as settled ones (CuNNy faster: 12 ms against 5-10 ms).
  - A CPU cut off after its first run costs that run.
  - Else a CPU that falls behind costs at most its first run, settling to 0.5 s plus the tile running then (longer after a hold), and 3 timed tiles.
  - A CPU that keeps up runs at most a page's tiles.
- Trial: a CPU the timing picks runs the model's next pages on trial.
  - Each session's first page is not counted (the clock ramps); the next 2 that run all their tiles are.
  - Their median time per tile, all between tiles included, times the tiles of a 1000x1500 page is the CPU's page time. The same rule decides.
  - 5 pages in a row that run out of time give the model back to the GPU.
  - Why: on the reference tablet the CPU's timing ran 12-19 % faster than its pages for two models and 30-70 % slower for a third. Its pages count all between tiles, as the GPU's do.
- Two trials: the CPU is kept only once two trials held, at least an hour apart (`EngineTiming.TRIAL_GAP_MS`, by the time of day; a clock set back counts as passed).
  - After the first holds, the model goes back to the GPU from its next open (the CPU session that ran the trial keeps it until it closes). The first open an hour or more later times both engines again, the GPU by a timing at that open in the size its pages chose, not by its pages' figure from before; where the CPU is 1.7x as fast again, its pages go on trial again. Either step failing keeps the GPU for good under the key.
  - Why: a GPU's clock for a model can stay low for a while. On the reference tablet two sessions 30 minutes apart both ran OpenComic AI Upscale 2x compact's GPU pages at 285-350 MHz (13.0-13.8 s a page), one 88 minutes later at 421 MHz (8.1-10.3 s); the CPU's pages took 11.0-11.6 s in each.
  - While the size's pages explore again, the second trial waits, the GPU running.
- Kept: with the tile choices (`no_backup/tile-choices`, key `GPU|precision|engine v$EngineTiming.VERSION|v$TileTuning.VERSION|$Build.FINGERPRINT|$model`; raising either version has every choice made afresh). Later opens go straight to the engine kept: while the CPU is on trial or kept, the GPU is not opened or checked.
- Where its pages keep the CPU, the GPU's tile choice for the model is forgotten (its ceiling kept), so a later GPU run explores its sizes afresh. Where they give the model back, the GPU's choice is as it was. CPU tiles never take the GPU's choice: they are the largest up to 192 px in the CPU's 256 MB.
- A timing that fails other than by a cancel or an interrupt keeps the GPU, untimed: later opens go straight to it, as for a GPU timed faster. An error that is not an exception (other than running out of memory) closes the GPU and passes on.
- Untiled models are not timed: their GPU pages run whole.
- A GPU now failing fp16 runs fp32, a different setup: it is timed afresh.

### When a run stops

Between tiles a run stops in these cases. The page then gets its plain Lanczos3 rendering (`AiPages`).

- It is canceled. A model still opening for the page [opens first](#when-an-opening-stops).
- Battery saver is on.
- The device reaches thermal status moderate, or its thermal headroom forecast 10 s ahead reaches 0.9 (`AiConditions`).
- Its time (30 s by default) is up.
- From the fifth tile, the pace of the tiles after the first says its time will be up. The first tile carries the GPU's warm-up.

Heat is read as calibration reads it:

- The thermal status cannot be trusted before Android 10, or with no thermal headroom reading.
- There a battery at 42 °C counts as moderate until it cools below 40 °C (on Android 10 the higher of both).
- It is read at most every 10 s.

### Threads

- Every ncnn call on a model runs on the thread it opened on. That thread lives as long as the process: its OpenMP runtime aborts when started again.
- The pages the reader's models make share one thread, and a whole book's have another. Their ncnn calls still run on one thread, a page at a time. Kept pages are read back on a third, where no model runs.
- The covers' text detector has its own, CPU only, so neither waits for the other.
- Each thread's ncnn threads are placed on the large cores before each CPU run and let go before each GPU run.

## Emanata Quick

Classes: `DeJpeg`, `JpegTables`, `BuiltInModels`.

Three Artifact removal choices, one classical filter that cleans JPEG block edges and ringing using the quantization steps stored in the page's own file. Own code from published ideas (Nosratinia 2001, POCS, the bilateral filter, He et al.'s guided filter).

| Choice | What it is for | How it differs |
| --- | --- | --- |
| Emanata Quick | Quick and passable JPEG cleanup with little blur | Texture half cleaned (step 3) |
| Emanata Quick Manga | Quick and effective manga JPEG cleanup | Emanata Quick, then the level stretch (step 7) |
| Emanata Quick Strong | Quick and thorough JPEG cleanup for simple yet heavily artifacted sources | Step 2's output taken everywhere; step 3 left out |

### Which pages

- JPEG pages, and [JPEG XL pages holding a JPEG](#jpeg-xl-pages-holding-a-jpeg): the JPEG's header (its DQT and frame header) is read before the decode. Other pages skip the filter, before they are decoded when nothing else of the chain runs.
- Decoded at full size, as every page models run on is.
- The file's 8 x 8 grid is found in the decoded pixels: the offset (and quarter turn) under which the luma's DCT coefficients sit closest to whole multiples of the file's steps, pure black and white first let past the limits the decoder clipped them to. A crop, a half of a spread or a turned page still fits. A page with no clear grid (resized, color-managed, or not from that file) is left alone.
- Not run: lossless, hierarchical or 12-bit JPEG, CMYK, RGB-stored JPEG, and files whose four lowest-frequency luma steps average below 2 (quality 94 and up with the standard tables), told before the decode.
- It follows the cleanup threshold, as every artifact remover does.

### JPEG XL pages holding a JPEG

[Losslessly compact](file-operations.md#compact) turns a JPEG page into a JPEG XL that holds it (a `jbrd` box). `PageTables` reads the tables such a page was made with:

- libjxl gives them out only as part of the JPEG, so the JPEG is rebuilt whole in memory, on one thread, read and let go of. The filter runs on the JPEG XL's own pixels, where the 8 x 8 grid still lies.
- The rebuild takes about as long as decoding the page on one thread: on a PC, medians of 28 ms at 1000 x 1500, 86 ms at 2000 x 3000 and 264 ms at 4000 x 5750. On the reference tablet it took 17, 56 and 187 ms at those sizes, 5 to 7% of decode, rebuild and filter together (`DecodeCheckService`, `tables`).
- One JPEG is rebuilt at a time in the whole app. A rebuild can't be stopped midway: a canceled page stops right after it, or while it still waits for another's.
- The pixels aren't exactly the JPEG's: libjxl decodes them with rounding of its own.
- A JPEG XL without a JPEG inside (lossless or lossy), one over 40 megapixels and one whose JPEG can't be rebuilt skip the filter, as other formats do.

### What it does

1. Luma: the mean of 16 shifted 8 x 8 DCTs (every second pixel each way), each dropping AC coefficients below 0.4 times their step.
2. A 7 x 7 bilateral filter: range sigma 1.5 times the mean of the four lowest-frequency luma steps, spatial sigma 2.5.
3. The filtered luma is kept in full only beside ink and in plain areas, so texture (grain, painted or hatched backgrounds) keeps its detail:
   - Beside ink: within 2 px of a step of at least 16 between neighbors of a 5 x 5 mean of the luma, so grain does not count; feathered by a 5 x 5 mean.
   - Plain: the standard deviation of step 1's luma over 7 x 7 is at most 3 (in full), falling to nothing at 8.
   - Elsewhere the luma lies half way between the decoded luma and step 1's.
4. Each coefficient on the file's grid is put back into the step the file stored (quantization constraint).
5. Chroma follows the cleaned luma through a guided filter (radius 1; regularization 64 for subsampled chroma, 16 for full).
6. Gray pages stay gray.
7. Emanata Quick Manga only: each color channel stretched so levels 0 to 246 span 0 to 255 (v becomes min(255, v x 255 / 246, rounded half up)): artifacts blurred into a light gray become white again.

- Works in strips of 128 rows with 24 rows of margin, on the reader's CPU threads.
- On the reference tablet: 207 to 223 ms for a 1000 x 1500 page (medians). All three are listed at 230 ms (`BuiltInModel.pageMs`), so pickers keep them in the order above.
- Each choice's pages are keyed by its own version, so a change to a filter never shows pages made the old way.
- Reference: `tools/dejpeg/reference.py` (numpy, every variant); `tools/dejpeg/fixtures.py` writes the parity fixtures the tests compare with.

## Emanata Quick Descreen

Classes: `QuickDescreen`, `ScreenFinder` (`screen_find.c`), `DescreenPlan`, `DescreenShaders`, `GlesDescreen`.

A Descreen choice, never a default: print halftone dots taken out classically, without a model. Luma is descreened and chroma kept, so gray pages stay gray. A page with no dot screen is left as it is, and so is everything outside a dot tone.

### Finding the screens (CPU)

- Half-overlapping 128 px tiles of luma: Hann window, FFT magnitude, each bin over the median of its frequency ring.
- A tile votes for the longest period (2.2-16 px) whose peak reaches 0.3 of the tile's strongest and 8 times its ring, and whose 90° rotation is a peak too (0.7 of it): a dot lattice, not hatching or text.
- A near-flat tile (luma deviating under 3/255) does not vote: faint noise on solid ink or paper would look like a lattice once each ring is divided by its median.
- Votes within 10 % in period and 10° in angle make a screen, the densest first: the vote with the most free votes in its reach takes them, so a few stray coarser votes cannot split a screen. 2 tiles at least, and 10 % of the most voted screen's votes. Screens under 2.5 px are dropped.
- Coarsest screen first. The coarsest, the most voted and those from 5 px run; other screens under 5 px are left out (often dense hatching voting as a screen).
- Native code with single-precision FFTs over whole rows, on the reader's CPU threads; Kotlin where the library is not loaded (the same votes).

### The passes (GPU)

An offscreen OpenGL ES 3.1 context of its own, on a thread of its own, at low priority where the driver allows. Per screen:

1. Line mask M: grayscale openings of K = 1 - luma by segments of 0.65 P (P the period) in the directions off the lattice axes.
2. Demodulation at the lattice's two fundamentals, Gaussian sigma P, on a grid of P / 3 px read back bilinearly: each pixel's nearest dot center, the tone without lines, the lattice's clarity.
3. Lattice rules: dots touching a line leave M unless the line goes on past the dot; in mid and dark tones the holes of the mesh decide. The result is M2.
4. From 5 px periods, the tone region R: dark pixels closed by a disc of 0.8 P; a cell check (a dot where the lattice predicts one, isolated in light tones); rounded; gated to areas with clear dots within 2 P or dense dark areas with a clear lattice; dark dot pixels at its edge joined; antialiased.
5. The tone, in linear light (the eye blends unresolved dots as light, so the tone matches the screen's brightness): a Gaussian (0.45 P) of linear luma L over R without lines, the plain mean in a dense mesh; out L = M2 L + (1 - M2) (R tone + (1 - R) L), encoded back to sRGB. Masks, lattice and region come from K as drawn. Below 5 px: the tone over the whole page, claimed where plain K's lattice is clear.
6. Each pixel goes to the coarsest screen that claims it.

- The context and all it holds are let go of when the reader closes, after a minute without a page, and once the app hides or memory runs low. The next page makes it again, shaders included.
- About 20 passes a screen, half-float textures, masks as bit sets; a page past 256 MB of textures runs in tiles of full rows with 13 P + 24 px of overlap.
- The upload and the luma pass run while the CPU looks for screens, on pages that run as one tile with any one screen. A page whose screens need tiles drops that upload.
- On the reference tablet: about 0.2 s for a 1000 x 1500 page, 0.5 s for 2000 x 2700, 1.5 s for 3450 x 4913, about a quarter of it the screen search. It is listed at 190 ms, from a median of 183 ms.
- Its pages are keyed by its version.

### When it cannot run

- No OpenGL ES 3.1: it can't be picked. The pickers and Models show it saying that it doesn't run on this device. One picked elsewhere, as in a restored backup, counts as None and stays kept (`DeviceModels`).
- The version is the one the system tells. A device that tells none, tells more than its context offers or has no float textures to draw into is found out at the first page: that page shows as it is, and from then on, until the app restarts, the same holds.
- A page the GPU fails passes as it is, on to the models after the descreen. So does one whose context can't be made. It is not kept on disk, so it is made whole another time. Page info says that it failed on the page or, where no other model runs, that a model failed. In [Upscale](file-operations.md#pages-not-enlarged) it counts as failed.
- Three failed in a row, or a group of passes not done within 10 s, turn the descreen off until the app restarts. Pages with dot screens then count as failed too; the others need none and are kept.
- A canceled page stops within a group of 4 passes.

## xBRZ for pixel art

Classes: `PixelArt`, `Xbrz`, `BuiltInModels`.

Two Upscale choices, never a default: xBRZ 2× and xBRZ 4×. xBRZ ("scale by rules", by Zenju, GPL 3.0) looks at the pixels around each corner and draws the edge it finds as a smooth line, without blur. The user picks it for a book, a folder or a default chain. Nothing in the app looks for pixel art or suggests it.

### Undoing an enlargement

Pixel art is often published enlarged, each pixel a square block. xBRZ needs the art's own pixels, so the blocks are undone first (`PixelArt.cells`):

- The block size is the largest k for which every k x k block of the page is one color. It is exact: no tolerance.
- Each side needs at least 16 places where colors change. With fewer, the edges of a title card or of a few panels drawn at round coordinates would pass for huge blocks, and their corners would be rounded off. So art with almost nothing on it is not brought back: it keeps its stairs.
- The blocks need not start at the page's edges: a page cropped or split through them still fits.
- A page enlarged unevenly counts by its largest square block. One enlarged by a factor that is not whole, or smoothly, has none.
- The search stops at the first proof that no k above 1 fits, for most pages within a few rows.

**JPEG noise hides the blocks.** One pixel off by one code is enough to end the search at k = 1. xBRZ then runs on the page's pixels as they are:

- Art that was enlarged in blocks keeps its stairs: each step is several pixels wide, and only its very corner is rounded.
- The noise around edges is treated as drawn, and may come out as small blends.
- An artifact removal step before it makes the page cleaner, not exact, so it does not bring the blocks back.

**Another model before it hides them too, on lossless pages as well.** Upscale runs last, on what Artifact removal and Descreen made of the page, and a model there changes pixels everywhere, if only by one code. For pixel art, turn those steps off. The built-in ones do no harm where they leave the page alone: the Emanata Quick filters on pages that are not JPEG and hold none, Emanata Quick Descreen on pages where it finds no dot screen.

So xBRZ is for lossless pages: PNG, GIF, lossless WebP or JPEG XL. An upscaler for compressed art suits JPEG pages better.

### Scaling

- The result is always 2 or 4 times the page's size, so the reader, whole books, estimates and the [output cap](#output-over-32-mp) treat it as any upscaler's. xBRZ 4× steps down to 2× where its output would pass 32 MP.
- xBRZ's factor is that scale times k: blocks of 2 at 2× run at 4x, blocks of 3 at 6x. Its largest is 6. Beyond that it runs twice (`PixelArt.passes`), at 6x, then at the least factor that reaches the size: blocks of 6 at 2× at 6x, then 2x. Two runs reach 36x.
- Where that is not the size itself (blocks of 4 at 2×: 12x for 8x), each output pixel is the mean of the area it covers, not a Lanczos resample: no halos. At 2× and 4×, edges between the art's pixels stay sharp, since they fall between two output pixels. Slanted and round edges are softer the larger the blocks: their blend is about a sixth of an art pixel wide, 1 to 2 output pixels at 8x and 7 at 40x.
- With *Run main upscaler anyway*, a result past 32 MP is reduced the same way as it is made, a strip of rows at a time.
- The upscale threshold and the output cap count the page's pixels, not the art's: a page enlarged 4 times and shown no larger than it is keeps its plain look, as with every upscaler.
- Gray pages stay gray. Pages with transparency are left as they are.

### Why on the CPU, in Kotlin

- The rules branch at every pixel on exact color matches, and most of a page is flat and skipped: work for a CPU. A shader would run every rule everywhere, in several passes, and float differences between GPUs would move its thresholds.
- `Xbrz` is a translation of xBRZ 1.9's C++. It needs no native build, no copies between Java and C, and the JVM tests run the very code the app ships. It works in strips on the reader's CPU threads.
- The original looks color distances up in a 64 MB table. Here they are worked out, to the same values. The distance across a corner weighs in five corners' decisions and is worked out once (`Xbrz.Diagonals`).
- Its output is the original's, bit for bit: `XbrzTest` compares 96 synthetic sprites at 2x to 6x with what `tools/xbrz/golden.cpp`, built with the published source, prints.
- **Times.** Reference tablet, debug build, a 1000 x 1500 JPEG page with grain at every pixel, shown at 1848 x 2772: median 1218 ms at 2× and 1210 ms at 4× (14 pages each, at most 1259 ms), of which reducing the result to the screen is about 100 and 145 ms. Both cost the same because the rules weigh every pixel of the art, as many at 2× as at 4×; painting the larger blocks adds little.
- Those times are without the shared corner distances, which save up to 14% (below). A bench build has not timed xBRZ yet; it makes a page with the Quick filters about 3 times as fast as a debug build.
- Pickers and estimates start from 0.5 s at 2× and 1 s at 4× until the reader has measured its own. Both are estimates for a release build: a third of the debug build's time and some room, twice that at 4× for art in blocks of 2, the slowest.
- On a PC (JVM, 4 threads, the pages of `PixelArtBench`) a 1000 x 1500 page takes 45 to 110 ms at 2× and 75 to 280 ms at 4×, noise at every pixel included; the slowest is art in blocks of 2 at 4×, made at 12x and reduced to 8x. Sharing the distances saves 11 to 14% on pages with grain or noise and up to 9% on pixel art (medians of 15, with and without them in turns).

## waifu2x art by JPEG quality

Classes: `JpegLevelModel`, `JpegQuality`, `ModelCatalog`.

An Artifact removal choice: waifu2x vgg_7 art (MIT, nagadomi), its four noise levels converted to ncnn for this app, the level picked for each page from its file's quality.

- The quality: the IJG quality (1 to 100) whose luma table is nearest the file's, from the steps the encoder did not clamp. Other encoders' tables get the IJG quality of the same coarseness.
- The level: noise 0 from quality 80, 1 from 60, 2 from 40, 3 below; 1 for other formats and JPEGs whose header does not read. A [JPEG XL page holding a JPEG](#jpeg-xl-pages-holding-a-jpeg) runs the level of that JPEG. On PC tests these levels did best at qualities 85, 70 and 50.
- The file's tables are read once, before the decode, unless the page's size already rules the step out or a model is still downloading.
- The four levels download together, 4.6 MB, into one folder. Each runs as its own session, opened from there.
- Each level is also offered alone ("waifu2x art 0" to "3"), on one picker row with the automatic choice.
- Its pages are keyed by the levels' files and the version of the rule, so a change to either never shows pages made the old way.
- The network: 7 unpadded 3 x 3 convolutions, so a tile loses 7 px a side.

## Anime4K Restore alone

Classes: `ShaderCatalog`.

Artifact removal choices: Anime4K's Restore and Restore Soft networks, the ones modes A and B run before upscaling, alone at 1x on the [GPU shader path](#gpu-shader-chains).

- Each in sizes S to UL, on one picker row with a level slider.
- They clean and slightly thicken lines; they are not a JPEG cleanup.
- Listed after the JPEG cleanups though faster, fastest first among themselves, in pickers (`Models.offered`) and the Models screen.
- The network alone, without the highlight clamp modes A and B add.
- Page times: about two thirds (S) to five sixths (VL) of Anime4K Upscale's at the same size, though they write a quarter of its output pixels.

## GPU shader chains

Classes and files: `ShaderHooks`, `ShaderChain`, `ShaderSessions`, `GlesShaders`, `shader_gles.c`.

mpv-style hook shaders (Anime4K) run as models through the same tile engine, so they share its stops, pacing, thresholds, gray pages and processed-page cache.

### Reading the shader files

- The headers are read as mpv's manual describes them: `HOOK`, `BIND`, `SAVE`, `DESC`, `WIDTH`, `HEIGHT`, `COMPONENTS`, `WHEN`, with sizes and conditions in reverse Polish notation.
- Stages MAIN and PREKERNEL run in that order. MAIN, bound at PREKERNEL, is the MAIN stage's result.
- Each pass keeps the channels its `COMPONENTS` says.
- Each pass gets mpv's names for the textures it binds (`HOOKED_tex`, `NAME_pos`, `NAME_pt`, `NAME_texOff`…).

Chains are refused when:

- Their files use what the runner lacks: compute passes, embedded textures, parameters, other stages.
- Their files do not compile.
- Neither 16-bit nor 32-bit float targets are renderable.

### Rendering

- Each pass is a fragment shader drawing into an RGBA16F texture, or RGBA32F where 16-bit float targets are not renderable.
- Textures are sampled bilinearly. A texture is reused once no later pass reads it.
- Every pass's samples are clamped at the page's edge as mpv clamps them at the image's, so a tile at a page edge computes what the whole page would.
- Each pass samples a 1/1024 pixel past pixel centers, so the GPU's filter rounding gives the same output at every tile size.
- The OpenGL ES 3 context is the runner's own, at low priority where the driver allows.
- A tile's passes go to the GPU eight at a time.

### Measuring and tile size

A chain is measured on the GPU. Its passes compute every pixel alike wherever it sits in a tile, so its whole reach is found exactly: strips are changed past a point and compared bit for bit.

It is then checked for seams (at most 1 code) at its largest tile:

- Up to 512 by default.
- Its textures within a quarter of the model memory.
- Smaller when its tiles took over 150 ms there. They are timed only while the reader leaves the GPU alone, as ncnn tile sizes are, and an opening outlasts its page [as theirs does](#when-an-opening-stops).

Each page then takes the tile size up to that which leaves the least work. Anime4K A UL takes a 1000×1500 page in twelve 410 px tiles rather than twelve of 512, a third fewer pixels.

### Compiled-pass cache

Compiled passes are kept as program binaries in the app's cache, with what was measured.

- The eight chains used last are kept.
- Each is keyed by its sources, the GPU driver and the runner's version.
- A chain opened again loads in milliseconds instead of compiling and measuring for up to seconds.
- Its tiles are timed again when the time kept had made them smaller.

### Failures

A GPU run past 10 s, or three failed runs in a row, turn the shader path off for the process. Its pages then show without it.
