# Rendering constants

The numbers that decide which engine, size or quality a page gets.

- **Decision:** chosen, not fitted to measurements.
- **No recorded measurement:** nothing on record supports the number.
- **Not listed:** filter and descreen tuning, timing lengths and retries, preview sizes, seam, spread and tall-page detection, buffer sizes and UI timings. Printed page widths: [Settings](settings.md#printed-size).

## Calibration

| Constant | Value | Decides | Rests on |
| --- | --- | --- | --- |
| `Calibration.TOLERANCE` (the 20% rule) | 0.20 | CPU workers and JPEG XL threads: setups within 20% of the fastest, or within its own spread, count as fast; the one using the least weighted CPU time wins. Software bitmaps and sharpened pages: the GPU must be over 20% faster than every CPU setup, beyond both spreads | GPU use: decision. Band: on a tablet with 4 large and 4 little cores, 8 JPEG XL threads were about 10% faster than 4 for 40-60% more CPU time |
| `Calibration.CPU_FASTER` | 1.7 | Plain pages: the CPU takes them from the GPU keeping its output only when more than 1.7x as fast, beyond both spreads | Decision. Check: in five calibrations of the reference tablet that GPU setup took 0.77-1.01x the CPU's time; on battery the CPU used 2.3-3.4x its energy |
| `Calibration.KEPT_BAND` | 0.20 | Plain pages: where the GPU copying its output back takes software bitmaps, it must also be over 20% faster, beyond both spreads, to replace the GPU keeping its output | That kept output wins ties: decision. Width: taken from `TOLERANCE`. Check: kept output took 0.65-0.73x the copy's time in five calibrations |
| `Calibration.SAVER_CPU_FASTER` | 2.0 | Battery saver: the CPU takes any page from the GPU only when more than 2x as fast, beyond both spreads | Decision. Check: the GPU copying back took 1.17-1.37x the CPU's time in five calibrations |
| `Calibration.coreWeight` | (capacity / top)² | What CPU time on a slower core costs when setups are compared | One battery measurement on a chip with 2 large and 6 little cores: 8 JPEG XL threads used 19% less energy than 2 for 2.1x the CPU time |
| `Calibration.JPEG_MARGIN` | 0.05 | System JPEG decodes leave the large cores only when over 5% faster, beyond their spread | No recorded measurement for 5% |
| `Calibration.JPEG_THREADED` | 1.5 | CPU time over wall time from which a system JPEG decode counts as multithreaded; only then can it be left unpinned | No recorded measurement |
| `Calibration.ROUNDS` | 5 | Samples behind each setup's median | No recorded measurement |
| `Calibration.SPREAD_MADS` | 3.0 | Noise: a setup's spread is 3 median absolute deviations; leads within it do not count | Statistics: about two standard deviations of steady runs |
| `Calibration.OTHERS_SHARE`, `OTHERS_FLOOR_MS` | 0.10, 2 ms | Noise: a sample is redone when the app's other threads use more than the larger of a tenth of a core and 2 ms (one clock tick more where times come in ticks) | No recorded measurement |
| `Calibration.REST_SHARE`, `REST_MIN_MS`, `REST_MAX_MS` | 0.3, 100 ms, 300 ms | Rest before each sample, as a share of the one before | Measured on the reference tablet: every setup within 5% of a fixed 300 ms rest, in 37 s instead of 44 s; with no rest the large cores fell from 0.95-1.05x to 1.14x the time of 8 threads |
| `Calibration.HOT`, `LIGHT` | thermal status 2, 1 | Heat: calibration waits at moderate or above, then until below light. Reaching moderate while timing ends the run; where only the battery's temperature is known, often late | Android's thermal scale |
| `Calibration.BATTERY_HOT_C`, `BATTERY_LIGHT_C` | 42 °C, 40 °C | Battery temperatures that stand for those statuses where there is no reliable thermal status. Image processing pauses and resumes by the same pair | 40 °C: common charging limits; the reference tablet stayed at 27-32 °C on a fast charger. 42 °C: no recorded measurement |
| `CpuCores.CAPACITY_SHARE`, `CLOCK_SHARE` | 0.5, 0.7 | Which cores count as large: at least half the fastest's capacity, or 70% of its clock where capacity is unknown | No recorded measurement |

## Pages

| Constant | Value | Decides | Rests on |
| --- | --- | --- | --- |
| `Scaling.DEFAULT_DOWN_RING` | 50% | Default anti-ringing when shrinking; none when enlarging | Decision after comparing by eye. Measured cost on the reference tablet: 10-19 ms a page on 4 CPU threads, 5-12 ms on the GPU |
| `Rcas.LIMIT` | 0.1875 | The strongest sharpening at 100% | AMD's RCAS: 1/4 - 1/16 |
| `Target.DEFAULT_CAP_PIXELS` | 50 MP | Larger sources are reduced by the decoder before scaling | Memory: 200 MB as ARGB. No recorded measurement |
| `Jp2.heapPixels` | Java heap / 16 pixels | Larger JPEG 2000 pages are decoded at a lower resolution level, or refused where the lowest is still larger | Memory: a quarter of the heap at 4 bytes a pixel. No recorded measurement |
| `Jp2.MAX_PREVIEW_RATIO`, `QUICK_LEVELS` | 16, 3 | A JPEG 2000 page whose coarsest usable level holds more than this many times its preview's pixels, with fewer than this many levels skipped, has no quick preview | 3 levels leave 1/64 of the page's pixels. No recorded measurement |
| `QuickPreviews.JP2_SPARE` | 3 | How many more JPEG 2000 pages of a book may lack a quick preview than have one before no more are read for theirs | No recorded measurement |
| `IccProfile.MAX_BYTES` | 4 MB | Larger color profiles are not used | No recorded measurement |
| `Avif.MAX_PIXELS`, `Decoders.MAX_JXL_PIXELS` | 40 MP | Larger AVIF and JPEG XL images are refused, so the 50 MP cap never applies to them. Compact leaves larger pages in their own format | Memory: their decoders hold the whole image. No recorded measurement |
| `PixelLimits.WHOLE`, `BY_ROWS` | 210 MP, 1,000 MP | Larger images of the other formats are refused by their header: those the decoder holds whole, and those it decodes a few rows at a time. Make compatible leaves pages over the first as they are | Decision: above a 200-megapixel photo, and above an A0 sheet at 600 dpi (558 MP). By calculation, a WebP of 210 MP takes 840 MB while it decodes. No recorded measurement |
| `Target.MAX_OUTPUT_PIXELS`, `MAX_OUTPUT_SIDE` | 26.2 MP, 16,384 px | The largest page drawn as one bitmap; larger ones are drawn in bands where the layout allows, else reduced | Platform limits: 100 MiB per drawn bitmap; largest texture side |
| `Target.BASE_PIXELS`, `BASE_DECODE_PIXELS` | 4 MP, 16 MP | Size of the stand-in under a page drawn in bands, and the largest source it is decoded from; larger ones are sampled down | Memory: 16 MB as ARGB. No recorded measurement |
| `Decoders.REGION_DETAIL_PIXELS` | 16 MP | Above this a page's zoom detail is read a rectangle at a time where the format allows, not decoded whole | No recorded measurement |
| `RegionRead.MAX_READ_PIXELS` | 16 MP | The most one read of part of a page may take (zoom details and bands of pages read a rectangle at a time); more is sampled down | No recorded measurement |
| `DetailStore.budget` | RAM / 16, 32-200 MiB | Memory for zoom details. Those decoded whole are reduced to fit their share; those read a rectangle at a time are not | Upper limit: two of the largest bitmaps drawn. The rest: no recorded measurement |

## GPU failures

| Constant | Value | Decides | Rests on |
| --- | --- | --- | --- |
| `WAIT_LIMIT_NS`, `FAILURES_OFF` (`resample_gpu.c`, `shader_gles.c`); `GlesRunner.WAIT_LIMIT_MS`, `FAILURES_OFF` | 10 s, 3 | After one wait this long, or this many failures in a row, until the app restarts: resampling moves to the CPU; shader chains and the built-in descreen, which need the GPU, stop running. A first GPU context that cannot be made does so at once; the descreen counts one it cannot make again as a failure | No recorded measurement |
| `NativeResampler.KEEP_FAILURES_OFF` | 3 | Failures in a row after which output is no longer kept on the GPU | As `FAILURES_OFF`. No recorded measurement |

## Whether a model runs

| Constant | Value | Decides | Rests on |
| --- | --- | --- | --- |
| `AiThresholds.UPSCALE_DEFAULT`, `UPSCALE_FLOOR` | 100%, 50% | Upscalers run only on pages shown larger than this share of their side; the setting stops at the floor | Decision. At half size a 2x result is always scaled away |
| `AiThresholds.CLEANUP_DEFAULT` | 50% | Artifact removal and descreen run only on pages shown larger than this | Decision |
| `ReadSize.ZOOM_FREE` | 1.15 | Beyond this zoom to printed size, processing thresholds judge the page at its printed size | Decision |
| `PageClass` aspects | web below 0.60 or above 0.78; album 0.73-0.755 | Which printed size a book is judged at | Decision, around the album format's 0.741 |
| `GrayPages.PAGE_MEAN`, `BLOCK_MEAN`, `BLOCK` | 1.5 codes, 8 codes, 64 px | Whether a page is gray, so a model's output is kept gray | Synthetic pages: scanner fringes reached 7.3 codes in 64 px blocks, 14.7 in 32 px ones |
| `ModelCatalog.VGG7_AUTO` | JPEG quality 80, 60, 40 | The noise level waifu2x art runs at | PC tests at qualities 85, 70 and 50. The exact bounds: no recorded measurement |
| `EngineTiming.CPU_FASTER` (the models' CPU bar) | 1.7 | Tiled models that work on both: the CPU runs them only when its page is at least 1.7x as fast as the GPU's. Without a usable GPU setup, the CPU runs them at any speed | Decision; a test holds it equal to calibration's. Check: a light upscaler at 1.63x (438 against 712 ms) stays on the GPU |
| `EngineTiming.TRIAL_PAGES`, `TRIAL_GAP_MS` | 2 pages, 1 hour | A CPU pick must hold in two trials of 2 pages, an hour apart | Gap: one model's GPU pages stayed slow across 30 minutes and were faster 88 minutes later. Pages: as `EXPLORE_PAGES` |
| `AiConditions.MAX_HEADROOM` | 0.9 | Image processing stops at this forecast thermal headroom, or at thermal status moderate | Set below 1.0, Android's severe throttling. In one nonstop run it was reached after 112 s, at status none |
| `PageLimits.DEFAULT_TIMEOUT_MS`, `ReaderAi.WARM`, `MAX_TIMEOUT_MS` | 30 s, 2.5x, 120 s | Time a page's models get, by their catalog time, before the plain page stays | 2.5x: models took up to 1.5x as long warm, and one took 5.2 s in the reader against 3.4 s alone. 30 and 120 s: no recorded measurement |
| `TileEngine.PACE_AFTER` | 4 tiles | Tiles run before their pace may predict that a page will miss its time | Reasoning: the first tile, left out, carries the GPU's warm-up. No recorded measurement |
| `PageLimits.DEFAULT_MAX_OUTPUT_PIXELS` | 32 MP (32 x 2²⁰) | Largest model input and output. Larger input: no model runs. Larger output: a 3x or 4x model runs as its 2x version where that fits, else the fallback setting decides (default: skip) | Memory: 128 MiB as ARGB. No recorded measurement |
| `ModelMemory.SHARE`, `AVAILABLE_SHARE` | 1/8 of RAM, 1/2 of free memory | The most a model may take; past it, it is refused | Models that opened to 2 GB and more got the app ended. The shares: no recorded measurement |
| `QuickDescreen.MAX_BYTES` | 256 MiB | GPU memory the built-in descreen may hold; a larger page runs in tiles | Decision |
| `PixelArt.GRID_CHANGES` | 16 | Places where colors change that each page side needs before xBRZ undoes blocks | Reasoning: 16 places on one grid by chance are about 1 in 2^15, and the frames of a page drawn at round coordinates rarely have as many. No recorded measurement |

## Model tiles

| Constant | Value | Decides | Rests on |
| --- | --- | --- | --- |
| `TileSizing.DEFAULT_MAX` | 192 px | Tile cap for imported models and on the CPU; larger only when margins need it | GPU, fp16, on the reference tablet: a 2x model's page took 5.4 s at 192 px, 11.8 s at 128, 5.8 s at 256, 6.0 s at 384. CPU, on four other devices: 256 and 384 px were slower than 192 on all, 128 px 1-11% faster |
| `TileSizing.CANDIDATES` | 192, 256, 384, 512 px | GPU tile sizes a tiled catalog model tries | Measured: the fastest size differs by model |
| `TileSizing.GPU_SHARE`, `CPU_BUDGET_BYTES` | 1/4, 256 MiB | The largest tile memory allows: a quarter of the GPU's memory budget for ncnn models, of the model's allowance for shader chains; 256 MiB on the CPU. For ncnn models never more than the weights leave of the allowance | No recorded measurement |
| `TileSizing.MIN_KEPT` | 0.5 | Tiles pass the cap when margins would leave less than half their area | No recorded measurement |
| `TileTiming.TILE_MS` | 200 ms | Only tile sizes whose median tile in pages stays within this can win; with none, the smallest wins | Decision. One model's page took 1.92 s in 384 px tiles (140-172 ms each), 4.09 s in 192 px ones |
| `TileTiming.SCREEN_MS` | 300 ms | Tile sizes timed slower, or whose first counted page is slower, are dropped | 1.5x `TILE_MS`. In seven sessions no size within 200 ms in pages timed past 239 ms |
| `TileTiming.SKIP_MS` | 450 ms | Tile sizes estimated slower are not timed | 1.5x `SCREEN_MS`. Highest estimate in seven sessions: 391 ms |
| `TileTiming.EXPLORE_PAGES`, `AGREE` | 2 pages, 0.15 | Pages that judge a tile size; a third when two differ by over 15% | Two pages came within 6% of ten in 15 of 18 series. 15%: no recorded measurement |
| `TileTiming.TIE` | 0.05 | Tile sizes within 5% of the fastest page tie; the smaller wins | No recorded measurement for 5%; it is narrower than two pages' own error |
| `TileTiming.BASE_PAGES`, `DRIFT`, `SLOW_PAGES` | 4 pages, 0.25, 3 pages | A chosen size is explored again after 3 pages in a row over 200 ms a tile (if explored within it) or 25% slower than its pace, which its first 4 pages help set | 4 pages: one model explored at 84 ms a tile, then ran at 101 ms. 25% and 3 pages: no recorded measurement |
| `TileTiming.STOPPED_PAGES` | 5 pages | Pages in a row out of time that drop a tile size, or end a CPU trial in the GPU's favor | No recorded measurement |
| `TileTiming.MAX_TIMINGS`, `WAIT_OPENS` | 3, 3 | Explorations of a model's tile sizes on a device, at most; opens at which a size could not be held before it is left out | No recorded measurement |
| `ModelProbe.TOLERANCE` | 2 codes | Differences up to this do not count as seams | No recorded measurement |
| `ModelProbe.NOISE_MEAN`, `NOISE_MAX` | 1.5, 32 codes | Whether a GPU result counts as rounding noise or as wrong, which sends the model to smaller tiles, then fp32 | Average: models that pass differ by up to 1.41, those that fail in fp16 by 1.6-2.1. 32 codes: no recorded measurement |
| `Sessions.FP16_SPEEDUP`, `MAX_WIDENINGS` | 2.0, 3 | How far fp16 margins may widen before fp32 is used | Measured on the reference tablet: fp16 tiles 1.95x as fast. 3: no recorded measurement |
| `Sessions.BUFFER_SHARE` | 0.95 | Share of the largest GPU buffer an untiled page may fill | Measured: a 2.5 MP input needed slightly more per pixel than a 512 px tile. 5%: no recorded measurement |
| `TileSizing.POOL_GROWTH` | 1.6 | Tiles share GPU buffers when 1.6 times what one uses would pass the memory budget | On a PC's GPU ncnn's pool held 1.4 times the shared layout for one model, 1.2 times or less for compact ones ([ai-engine.md](ai-engine.md#shared-tile-buffers)). 1.6: a guess with some room |
| `Session.LARGE_PIXELS` | 32 MP | A page and its output of this many pixels together (128 MB) share GPU buffers whatever the budget | Decision |

## Shader chains

| Constant | Value | Decides | Rests on |
| --- | --- | --- | --- |
| `ShaderSessions.DEFAULT_MAX` | 512 px | Largest shader tile; larger only when margins need it | Estimate: about 60 MB of textures for the heaviest chain |
| `ShaderSessions.TILE_MS` | 150 ms | Slower shader tiles are made smaller | No recorded measurement |
| `ShaderSessions.TILE_COST_PIXELS` | 128 x 128 | Fixed cost per tile when a page's shader tile size is picked | No recorded measurement |
| `ShaderSessions.SEAM_MAX` | 1 code | Largest seam allowed before margins widen | Reasoning: only the GPU's rounding of sampling positions is left. No recorded measurement supports 1; two chains differed by up to 2 codes between tile sizes, a different comparison |
| `ShaderSessions.MAX_WIDENINGS` | 3 | Times a chain's margins widen for seams before it is refused | No recorded measurement |

## See also

- [How a calibration run goes](formats.md#how-a-run-goes) and [how the winner is picked](formats.md#how-the-winner-is-picked)
- Models: [which models run at which size](ai-engine.md#which-models-run-at-which-size), [GPU or CPU](ai-engine.md#gpu-or-cpu), [tile sizes](ai-engine.md#larger-gpu-tiles-for-catalog-models), [shader tiles](ai-engine.md#measuring-and-tile-size)
- [Benchmarks](development.md#benchmarks)
