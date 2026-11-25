# Settings

The settings screen and what each section holds.

- **Sections**, General included, fold under their headers: a tap on a header
  folds or unfolds it, and folded sections stay folded. They start unfolded.
- **Keep it simple** (General, under Language; on by default) hides advanced
  settings; off, they show tagged Advanced.
- **Search** (toolbar) finds settings by title, description or any of a list's
  options, ignoring case and accents, title matches first; each result shows
  its section (an AI step
  also its chain). Tapping one expands its section, scrolls to it and tints it
  briefly. With Keep it simple on, matching advanced settings are listed,
  tagged Advanced, and the one opened shows without turning anything on.
- **Collapse all** folds every section while any is expanded; otherwise the
  same button reads **Expand all**.
- **Changes apply at once**, also to a reader or library open under Settings:
  each screen checks the stored settings when it shows again. Gestures change
  on the pages shown, without building them again. Settings about opening a
  book (resume, repack offer, large-book warning) apply to the next book
  opened; startup settings to the next start. After a restore or Clear library
  data, a book open under Settings opens again at the page it showed (also when
  a language change or the system closed the reader meanwhile), wherever its
  hidden pages and filename charset as stored now put it, with its own settings
  as stored now; cleared favorites show cleared in its menu.
- Theme: system / light / dark.
- Per-app language: system or English (Simplified, en-US).
- Archive filename charset (UTF-8, CP949, Shift_JIS, GBK, Windows-1251). An
  open book stays on its page when the new names reorder its pages.
- Default reading direction, layout, fit, filter, page gap.
- Default adjustments (brightness, contrast, saturation) for every book.
- **Linear-light scaling** (off by default): pages and covers are shrunk in
  linear light, so halftones and screentones keep their brightness; thin dark
  lines come out lighter. Enlarging stays in sRGB.
- Reader: resume where I left off (ask, yes or no), open the next chapter
  automatically when a chapter ends, and how many backs on a first page open
  the previous one.
- Gestures (tap zone layout and right-to-left mirroring, volume keys, brightness
  drag, double-tap zoom, and **momentum scrolling**, on by default: zoomed
  pages keep gliding after a flick and stop at their edges).
- File-list options (title display, status bar, breadcrumb, quick button).
- **Clear cache** (showing the space it takes): covers, page previews, page
  sizes, seams and pages seen, book facts, the Book ID index, network copies,
  share listings and nested archives, all made again as needed. **Clear library
  data**: everything kept about your books and folders (favorites, read marks,
  history, bookmarks, hidden pages, books' and folders' own settings, tall-page
  answers) and shared-book links, but not reading statistics; it offers Export
  first and clears only once "Delete them for good" is ticked. **Clear reading
  statistics** (Settings → Your data, or Reading statistics in the library);
  read marks stay. Also clear history, clear bookmarks, reset
  all settings; every Clear or Reset asks first. Resetting settings keeps
  per-book adjustments and reading progress.
- **AI processing** (off by default): two default chains, **Manga**
  (black-and-white pages with dot patterns) and **Everything else** (color,
  and black-and-white without dots), each a model per step, or none, for
  artifact removal, then descreening, then upscaling (waifu2x UpConv7 2× by
  default in both; only a choice is stored, so a step never chosen follows a
  later default). Under each chain's pickers a load estimate bar sums its
  models' page times (this device's as the reader measured them, each page
  moving a model's time a quarter of the way; a model not run yet takes the
  reference tablet's time scaled by how the measured ones of its engine,
  ncnn or GPU shaders, compare with theirs, or before any of its engine by
  the other's, corrected for the shader times being warm upper bounds; an imported model its own
  time, measured on this device) on a scale to 30 s: green below 10 s, yellow to 20 s,
  red past it, with no unit or numbers; TalkBack reads it as light, moderate
  or heavy. Upscaling also offers Anime4K's GPU
  shaders (modes A, B and C, Upscale, Upscale + Denoise) in every size from
  S to UL, CuNNy DS in seven sizes (faster, fast, 4x12, 4x16, 4x24, 4x32,
  8x32) and ArtCNN DS in two (C4F16, C4F32). A step's picker lists its
  choices fastest first by the page times the load estimate uses (equal
  times in the catalog's order, imported models among them by their own
  time; a family where its fastest level falls), each by a short name (without the
  step's own words, e.g. OpenComic 2×), its speed in stars (five up to 1 s
  a page, or up to the fastest model's time when that is longer; one for
  slow models; linear in page time on the reference tablet in between; none
  for imported models, timed on this device) and
  an info button that shows, and on a second tap
  hides, its full name and size, its star ratings by eye (Crisp: makes
  blurry or artifacted art crisp; Color; Detail; Desharp; Lines; an empty
  star means it makes that worse; models not compared yet show none) and
  what it fits best, then its biggest downside. A family takes one row with
  a level slider: the sizes of Anime4K's modes, CuNNy and ArtCNN, whose
  ratings are their largest size's ("up to"), and waifu2x's denoise
  strengths, each with its own. A tap on a
  row picks it and closes; letting go of a slider (or, moved by keyboard or
  screen reader, letting it rest half a second) picks that level and keeps
  the picker open. A family's slider keeps the level picked last for that
  step while another row is picked (shown only: it picks and downloads
  nothing until moved or tapped). A step's picker, in Settings or the
  reader's sheet, opens where it was last left while the app runs, scrolled
  only as far as needed to show the picked row whole. Every other place names
  models by these short names too (Settings' summaries, the reader sheet's
  step buttons and notes, Page info, Models); only a picker's info, a
  Models row opened and About's model notices give the full name. Models that take 10 s or more for a 1000×1500
  page on the reference tablet are marked slow with their time, and are
  offered only with Keep it simple off (or once chosen), in Settings, the
  reader's sheet and Models alike. Artifact removal and descreen are advanced settings;
  the switch's summary shows both chains, hidden steps included, and, when
  one's load estimate is red, notes that heat or battery saver may pause AI
  processing (heat alone while **Pause AI processing** is off). A chosen model
  downloads at once (a slider's level as the picker closes; a level passed
  over on the way stops what the pages shown fetched for it, deleted as the
  picker closes unless it was there or on its way before), and one cut
  short with the app resumes as Settings open
  (Models shows each with what it does and its progress, its full name, size,
  license and source once its row is tapped, and deletes them; models an update drops
  are deleted at the next start). **Import a model…**
  in Models takes your own ncnn model (a `.param` and its `.bin`, converted
  on a computer, e.g. with pnnx; nothing is converted on the device): the
  pair is copied into the app, checked as catalog models are and timed on a
  test page, then shows what it makes of three test pictures (clean art with
  gradients, JPEG-compressed art, art with dot patterns, each cut to what
  the model runs in one tile), before and after at the same size (the
  before zoomed 2×, or to an upscaler's output; the after never shrunk,
  pixels repeated, not blended; side by side, or stacked in a narrow
  window, still the same size), judging nothing: **Continue** or **Discard**; then it is
  named and given its step (1× models remove artifacts or
  descreen, larger ones upscale), with a warning that heavy models may be too
  slow to run live. A model taking over 30 s a page goes on only after
  **Import anyway** (Cancel drops it); one past the reader's 120 s a page, or
  one the engine can't run safely, is refused with the reason. Imported
  models are marked as such (no license is claimed), are offered at their
  step like catalog ones, and can be deleted. Battery: battery
  saver pauses AI processing unless **Pause AI processing** is off; pages
  processed before still show. In the reader a page shows at once, then its
  processed version takes its place at the same size when ready: the page
  read first, then the next screen's once the pages read ahead have
  decoded, one at a time; turning pages faster
  than they are processed, the work skips ahead to pages it can finish in
  time, and after two such turns in a row it waits until a page has stayed
  up a little longer than the last turn (at most a page's processing time),
  so flipping steadily faster than that starts no new page. A book read right
  to left runs the Manga chain, others Everything else, unless Reader
  settings → AI processing → **Default chain** picks one
  for its whole folder (**Same for the whole folder**, on by default) or for
  the book alone; both kept with the library's data. Each book can also run
  its own models (**This book**), kept with its other data; **Default**
  follows Settings, and a change there changes that default chain. The sheet
  shows the load estimate of the chain the book runs under its pickers, with
  the same note when it is red. Processed pages are
  kept on disk with the models' full-size output for zooms (up to 1 GB and a
  tenth of the free space, the zoom outputs at most half of it, cleared by
  Clear cache).
- **Models by reading size** (Settings → AI processing, advanced): one slider
  with two handles on a page's reading size, as a share of its pixel size
  (its side, after the 8 MP reduction). The reading size is the size a page
  shows at as it fits, unless reaching its printed size takes more than a
  1.15x zoom: then it is that printed size, as a phone is zoomed and a large
  tablet rarely is. The printed size comes from the screen's physical pixels
  per inch (never from DPI stored in image files) and the book's class,
  decided from its direction and median page shape (covers, spreads and wide
  pages left out): manga (read right to left, or marked manga by its
  ComicInfo) at B6, 12.8 cm wide; web (read top to bottom,
  or a median aspect outside 0.60-0.78) at its pixels / 96 inches;
  Franco-Belgian (median aspect 0.73-0.755) at 21.5 cm; US comics (the rest)
  at 16.8 cm. A spread prints at the height of the book's pages.
  Upscaling models run on pages read above the upscale handle (100% by
  default, never below 50%, where an upscale is always resampled away);
  artifact removal runs above the cleanup handle (50% by default, down to
  Always). The handles may cross; a sentence under the slider says what they
  do. Descreen, when chosen, runs at every size. With Keep it simple on,
  sizes set away from the defaults show in the AI processing switch's
  summary.
- **AI indicator** (Settings → AI processing, advanced; off by default): a
  small teal dot outlined in magenta in the reader's bottom right corner
  while models work on a page of the open book, read-ahead included. It
  shows after 0.3 s of work and hides once the queue is done, put off (heat,
  battery saver) or gave up; pages read back from disk don't show it. It
  stays inside the screen's insets and rounded corner, clear of the bars. On
  a page drawn turned (*Rotate image*) it moves to the corner that is the
  page's bottom right as it is read: the screen's bottom left, or its top
  right when left-handed.
- **Optimizing for this device**: at first launch, once the library shows, a
  full-screen calibration times how fast the device decodes and resizes pages
  (about 40 s; a comic page whose gutters slide one at a time keeps it company)
  and keeps the setup that is fast without wasting battery. **Cancel** keeps
  what is in effect (the defaults the first time) and asks again at the next
  launch, **Keep old calibration** (not on the first run) keeps the previous one
  until the next system update or Recalibrate, **Continue in background** lets
  it run unseen while the app is open and idle. After a system update a banner
  in the library offers it again ("Optimize for this device (~N s)": Start, Later,
  Skip); **Settings → Performance → Recalibrate** runs it any time. No charger
  needed; too warm or under 20 % battery, it says so and stops; with battery
  saver on it offers saver's settings or **Measure anyway** (replaced by the
  next run without saver). The screen stays on while it runs.
- About: version, source, upstream credit, the license, third-party licenses,
  and the AI models' authors and licenses.
