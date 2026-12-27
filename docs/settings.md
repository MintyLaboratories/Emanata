# Settings

The settings screen and what each section holds.

## Using the screen

### Sections

- Sections, General included, fold under their headers. A tap on a header folds or unfolds it.
- Sections start unfolded, and folded sections stay folded.
- **Collapse all** folds every section while any is expanded. Otherwise the same button reads **Expand all**.

### Keep it simple

**Keep it simple** (General, under Language; on by default) hides advanced settings. When it is off, their titles show in the accent color. A section with advanced settings only, such as Performance, is hidden whole.

### Search

**Search** (toolbar) finds settings by title, description or any of a list's options, typed with or without accents and special letters ("ecran" for "Écran", "groesse" or "grosse" for "Größe").

- It ignores case and accents, and lists title matches first.
- Each result shows its section, and its heading there. A step shows its chain.
- Tapping a result expands its section, scrolls to it and tints it briefly.
- With Keep it simple on, matching advanced settings are listed too. The one opened shows until Keep it simple changes or you leave Settings; nothing is turned on.

### When changes apply

Changes apply at once, also to a reader or library open under Settings: each screen checks the stored settings when it shows again.

- Gestures change on the pages shown, without building them again.
- Settings about opening a book (resume, repack offer, large-book warning) apply to the next book opened.
- Startup settings apply to the next start.

After a restore or Clear library data, a book open under Settings opens again at the page it showed. This also holds when a language change or the system closed the reader meanwhile.

- The page is wherever the book's hidden pages and filename charset, as stored now, put it.
- The book opens with its own settings as stored now.
- Cleared favorites show cleared in its menu.

## General

- **Theme** opens the Theme screen; the row shows the theme and appearance ("Infinity · System"). Settings search finds it by the appearances, theme names and key color names.
  - **Appearance:** System / Light / Dark, for any theme.
  - **Themes:** Infinity (the original colors), Strawberry, System (the wallpaper's colors, Android 12+), Emanata, Newsprint, Ink, Pumpkin, Anaglyph, then your own. Built-ins keep their colors; Save as… copies one; turning the device keeps the name typed. Your own can be renamed, deleted, exported and imported as JSON (`"format": "emanata-theme"`; a file with one mode gets the other made from it). Names are unique, the built-ins' included: an import named like one gets " (2)". Reset all settings keeps your own themes and returns to Infinity.
  - **Preview:** real components in the theme's light and dark, side by side; in a narrow window, one under the other.
  - **Key colors**, light and dark: Primary, Secondary, Tertiary; Background; Error, Read, In progress; Folders, Archives, PDFs, Recent. Every other color is derived from them in OKLab and kept readable: text at least 4.5:1 on what it sits on (Primary, Tertiary and Error count as text: they color headers, links and buttons), other accents, icons and outlines 3:1 against the surfaces. A copy of Infinity keeps its exact colors until a key changes; changing Background derives all of that mode anew, as every color must read on the new surfaces (dark mode's also changes the reader's accent, which both modes share). A key's button opens the color picker: hexagon swatches, a lightness × chroma square with a hue strip, a hex field (`#RRGGBB` or `#RGB`), a row of the last 8 colors picked and the mode's key colors, and the key's contrast against the mode's background (none for Background itself; the derived color may be moved to reach the ratios above). OK applies it; Cancel or Back changes nothing; turning the device keeps the picker and what was typed. On a keyboard, left and right change the square's chroma; Enter makes up and down change its lightness, and Enter again lets them move on.
  - **Background image:** a picture behind the library, and around the pages where [Image background](reader.md#image-background) is Theme, for any theme, built-ins included (no copy needed). It belongs to the theme: Save as… copies it, and export and import carry it.
    - **Image:** none; one of the app's drawings (every built-in comes with its own, System with none); or **Add a picture…** (JPEG, PNG, WebP, AVIF or JPEG XL, at most 210 megapixels; 40 for WebP, AVIF, JPEG XL, progressive JPEG and interlaced PNG, which decode whole). The app keeps a private copy: at most 3840 pixels a side and 2 MB, without location or other metadata. It never reads the original again, and deletes the copy once no theme shows it. Once picked, it is added even if you turn the device or leave the Theme screen, unless you choose another image, none or **Theme's own** meanwhile.
    - **Opacity:** 0-100%, 25% by default (Emanata's 12%).
    - **Size** (Fill the screen, Fit the screen, Original size, Tile) and **Position** (nine points).
    - **Adjust…** opens the library to place the image over it: drag to move, two fingers to scale and turn (it snaps to upright), a double tap to reset; **Done** keeps it. By keyboard: arrows, + and −, [ and ] to turn, 0 to reset, Enter for the buttons; screen readers have the same steps as actions. The place is relative to the screen, so it holds in both orientations. A new Size or Position drops it. A book open under Settings closes; the app asks first.
    - **Theme's own** brings a built-in's drawing and place back, as does Reset all settings.
    - Text keeps its contrast, whatever the picture: cards let it through only as far as their text still has 4.5:1 against any color, and text on no card (section headers, "Empty folder") gets a veil of the background color by the same rule. The status bar keeps the plain background color. The stronger the opacity, the more opaque both get.
    - Backups include the pictures, up to 16 MB of them.
  - A change applies at once: the screen shown is made again behind a short fade, the screens behind it before they show again. An open book changes in place, keeping its page and zoom.
  - Themes other than Infinity need Android 11 or later (resource loaders); before that the screen offers Appearance and the background image only.
- **Pure black in dark mode** (off by default): with the dark theme, backgrounds turn black. Cards, sheets, dialogs and the library's top bar stay on slightly lighter near-blacks. The reader is black either way; its sheets and dialogs follow at once.
- **Font:** System, or Narrow (Roboto Condensed), which fits about an eighth more text on a line. Until you pick one, a phone (a screen under 600 dp at its smaller side) shows Narrow and a tablet System; split screen does not change that, folding a foldable may.
  - It shows in every screen, dialog and menu and in the reader's own text, never in the pages. License texts and color codes stay monospaced; toasts, tooltips and notifications, drawn by the system, keep its font.
  - Korean, Japanese, Chinese and other letters the narrow font lacks show in the system font; it has the Latin ones with their accents (pinyin and Vietnamese too), Cyrillic and Greek.
  - A change applies at once. A book already open takes it when opened again.
- **Language:** the system's, or one of [those the app is translated into](translating.md): English (Simplified, en-US, or Pirate), Spanish, French, German, Polish, Ukrainian, Korean, Japanese and Simplified Chinese. All but the English ones are machine translations; an asterisk, explained under the setting and its list, marks them, Polish aside. From Android 13 the system's settings offer the same choice, Pirate aside.
- **[Keep it simple](#keep-it-simple)** (on).
- **Archive filename charset** (advanced): Auto (default), UTF-8, CP437, Windows-1252, Windows-1251, CP949, Shift_JIS, GBK or Big5. An open book stays on its page when the new names reorder its pages.

## Appearance

- **Titles:** [Title display and Shorten repeated prefixes](library.md#title-display).
- **Show path bar**, **Show status bar in the library** and **Show the grid/list button** (all on).
- **Buttons and menus** (advanced): [Toolbar buttons](library.md#toolbar-buttons), the [grid/list button's tap](file-operations.md#floating-button) and [view ring](file-operations.md#view-ring), [Selection menu (⋮)](file-operations.md#the--menu), [Page menu](reader.md#page-menu), and the [button with one or several items selected](file-operations.md#floating-button).
- **Handedness** (right by default): the side the floating button and operation bubbles are on, and the way [Rotate image](reader.md#wide-pages-in-portrait) turns wide pages.

## Reader

- **[Resume where I left off](reader.md#resume-where-i-left-off):** Ask (default), Yes or No.
- **Auto next chapter** (on): the next chapter opens when one ends.
- **Previous chapter on repeated back** (advanced): 2 (default) or 3 backs on a first page open the previous chapter, or none do.
- **Default reading direction** (left to right), **page flow** (paged), **fit** (fit screen) and **page filter** (none; advanced), and **Page gap** (0).
  - Direction and page flow change together: Continuous sets Top to bottom, Paged brings the direction from before back, and Left to right or Right to left sets Paged.
  - With Continuous as the default, a book whose own data or detection says left or right still opens paged.
- **Detect reading direction** (advanced, on): [how](reader.md#detect-reading-direction).
- **Hide scanner tag pages** (advanced, off) at a book's end.
- **Auto-crop margins** (off).
- **Per-folder layout** (on): a folder keeps its own direction, or whole layout.
- **Preload pages** (advanced): off, 1, 2 (default), 4 or 6 pages ahead.
- **[Auto-scroll](reader.md#auto-scroll) speed:** 3 screen heights per minute by default.

### Linear-light scaling

**Linear-light scaling** (advanced, off by default) shrinks pages and thumbnails in linear light, so halftones and screentones keep their brightness. Thin dark lines come out lighter. Enlarging stays in sRGB.

### Scaling

All advanced:

- **Scaling** of pages at rest, of zoom, and of thumbnails: Hermite, Bicubic, Lanczos3 (default) or Lanczos6.
- **Anti-ringing** when enlarging (0%) and when shrinking (50%): holds back the halos sharp filters leave beside hard edges.
- **[Sharpen after scaling](formats.md#sharpen-after-scaling)** (0%).

### Tall page threshold

**Tall page threshold** (advanced, 1.20 by default): how much taller than the screen's shape a page must be to count as [tall](reader.md#tall-pages).

### Page grouping

- **Spreads** (Merge), **Two-page spread** (off) and **Wide pages in portrait** (Rotate image): [Spreads](reader.md#spreads).
- **First page alone** (on): two-page reading shows the first page on its own. A book's own **First page alone (this book)** in the reader sheet overrides it.
- **Join spreads by their edges** (on), **Inserted pages (like 156b)** (show alone), **Pair variant covers** (off) and **Wraparound covers: front only** (off), all advanced: [Spreads](reader.md#spreads), [covers and inserted pages](reader.md#covers-and-inserted-pages).

## Screen

- **[Screen brightness](reader.md#screen-brightness)**: **Auto** (on), and a slider (50%) for a brightness of your own while reading.
- **Swipe vertically to change brightness** (off): changes Screen brightness and turns its Auto off.
- **Start in fullscreen** (on).
- **Keep the screen lit** (off) while reading.
- **[Image background](reader.md#image-background)** (Black): what shows around the page. The picture behind the library is **Background image**, in [Theme](#general).

### Default adjustments

**Brightness**, **Contrast** and **Saturation** (all 0) of every book's pages. They change the page's colors, not the screen.

## Image processing

**Image processing** is off by default.

### Chains and steps

There are two default chains:

- **Manga:** black-and-white pages with dot patterns.
- **Everything else:** color, and black-and-white without dots.

Each chain has a model per step, or none. The steps run in this order:

1. Artifact removal (none by default in both chains; choices include [Emanata Quick, Emanata Quick Manga and Emanata Quick Strong](ai-engine.md#emanata-quick), built in, [waifu2x art](ai-engine.md#waifu2x-art-by-jpeg-quality), its strength by each page's JPEG quality, and [Anime4K Restore and Restore Soft](ai-engine.md#anime4k-restore-alone), sizes S to UL)
2. Descreening (none by default; choices include [Emanata Quick Descreen](ai-engine.md#emanata-quick-descreen), built in, on devices with OpenGL ES 3.1)
3. Upscaling (waifu2x UpConv7 2× by default in both chains)

Only a choice is stored, so a step never chosen follows a later default.

Advanced: Manga's Artifact removal and Everything else's Descreening. The switch's summary shows both chains, hidden steps included.

### More upscaling choices

Upscaling also offers:

| Family | Choices |
|---|---|
| Anime4K's GPU shaders | Modes A, B and C, Upscale, Upscale + Denoise, in every size from S to UL |
| CuNNy DS | Seven sizes: faster, fast, 4x12, 4x16, 4x24, 4x32, 8x32 |
| ArtCNN DS | Two sizes: C4F16, C4F32 |
| NomosUni | 2×; removes JPEG artifacts while it upscales |
| [xBRZ](ai-engine.md#xbrz-for-pixel-art), for pixel art | 2×, 4×; built in |

xBRZ is only used where you pick it: for a book, a folder or a default chain. The app does not tell pixel art from other pages. Pick it for lossless pages (PNG, GIF, lossless WebP); on JPEG pages it does much less, and so it does after an Artifact removal or Descreen model.

### Load estimate

Under each chain's pickers a load estimate bar sums its models' page times on a scale to 30 s.

- Green below 10 s, yellow to 20 s, red past it.
- It shows no unit or numbers. TalkBack reads it as light, moderate or heavy.
- When a chain's load estimate is red, the switch's summary notes that heat or battery saver may pause image processing. It names heat alone while **Pause image processing** is off.

Where a model's page time comes from:

- **A model the reader has run:** this device's time as the reader measured it. Each page moves the model's time a quarter of the way.
- **NomosUni, OpenComic 2×, OpenComic Artifact Removal Fast v2 and Descreen Hard Fast v2, not run yet:** the reference tablet's time while reading, 22, 15.7, 14.8 and 14.8 s. It is shortened on a device that runs the measured models faster than the reference tablet's cool times outside the reader, never lengthened: a slower or slightly faster device shows these times until it has run the model.
- **Any other model not run yet:** the reference tablet's time, scaled by how the measured models of its engine (ncnn or GPU shaders) compare with theirs. Before any model of its engine is measured, it is scaled by the other engine's.
- **An imported model not run yet:** its own time, measured on this device at import.

Every place that states a model's speed uses this time: the load estimate, the pickers' order and stars, the "Slow" line in pickers and Models, and the heat note in the switch's summary. The [Upscale](file-operations.md#the-sheet) sheet uses it too.

### Picking a model

A step's picker lists your imported models first, then the catalog's. Each group comes fastest first, by the page times the load estimate uses.

- Equal times keep the catalog's order.
- Imported models go by their own time, and show even with **Keep it simple** on.
- A family sits where its fastest level falls.
- Exception: in Artifact removal, Anime4K Restore and Restore Soft come after the JPEG cleanups, though faster. They are not JPEG cleanups.

A tap on a row picks it and closes the picker.

#### What a row shows

- **A short name**, without the step's own words, e.g. OpenComic 2×.
- **Its speed in stars.**
  - Five stars up to 1 s a page, or up to the fastest model's time when that is longer.
  - One star from 10 s a page.
  - In between, linear in page time on this device.
- **An info button** that shows, and on a second tap hides:
  - its full name and size
  - its star ratings by eye: Crisp (makes blurry or artifacted art crisp), Color, Detail, Desharp, Lines
  - what it fits best, then its biggest downside

In the ratings an empty star means the model makes that worse. Models not compared yet show none.

#### Families and level sliders

A family takes one row with a level slider:

- The sizes of Anime4K's modes, CuNNy and ArtCNN. Their ratings are their largest size's ("up to").
- waifu2x's denoise strengths, each with its own ratings.

Slider behavior:

- A tap or a sideways drag moves a slider. A vertical swipe that starts on one never does, here and on every other slider in a list or page.
- Letting go of a slider picks that level and keeps the picker open. Moved by keyboard or screen reader, letting it rest half a second does the same.
- A family's slider keeps the level picked last for that step while another row is picked. This is shown only: it picks and downloads nothing until moved or tapped.

#### Where the picker opens

A step's picker, in Settings or the reader's sheet, opens where it was last left while the app runs. It is scrolled only as far as needed to show the picked row whole.

#### Names

Every other place names models by these short names too: Settings' summaries, the reader sheet's step buttons and notes, Page info and Models. Only a picker's info, a Models row opened and About's model notices give the full name.

#### Slow models

Models that take 10 s or more for a 1000×1500 page on this device are marked slow with that time, e.g. "Slow (~25 s per page)".

Models that take 16 s or more on the reference tablet are offered only with Keep it simple off (or once chosen, in Models once downloaded), in Settings, the reader's sheet, the Upscale sheet and Models alike. Of the catalog that is NomosUni alone (22 s while reading). This list does not change with this device's times.

### Downloads and the Models list

A chosen model downloads at once, after asking first while **Model downloads** says so (below).

- A slider's level downloads as the picker closes.
- A level passed over on the way stops what the pages shown fetched for it. That is deleted as the picker closes unless it was there or on its way before.
- A download cut short with the app resumes as Settings open.

#### Model downloads

**Model downloads** (Settings → Image processing) is for models and the cover text detector:

- **Ask before each download** (default): a download you did not just confirm asks first.
  - Choosing a model in Settings or the reader, or turning image processing on, shows one dialog naming the models and their size: **Download** or **Not now**.
  - **Not now** keeps the choice. The model shows as waiting for your OK until you choose it again or tap Download in Models.
  - Downloads the app would start by itself wait the same way: chosen models as Settings open, the cover text detector when a cover needs it.
  - Models the reader's pages need (your chains, the 2× fallback) are asked for in the reader: one dialog naming all that a page misses, once per model each time you open the reader. After **Not now**, those pages show unprocessed until the next time.
  - **Page info** of such a page names the models waiting for your OK; **Allow** downloads them.
  - After your OK, metered connection settings still apply.
  - Download in Models is your OK: it never asks.
  - A download already begun (cut short with the app) goes on without asking.
- **Never ask**: models download when chosen, the cover text detector when a cover needs it.

Metered connections still follow their own settings ([Locations](locations.md#metered-connections-and-slow-shares)). A download you confirmed and a metered connection then holds asks no second OK.

**Models** shows each model with what it does and its progress.

- Tapping a row shows its full name, size, license and source.
- Models can be deleted there.
- Models an update drops are deleted at the next start.

### Importing your own model

**Import a model…** in Models takes your own ncnn model: a `.param` and its `.bin`, converted on a computer, e.g. with pnnx. Nothing is converted on the device. Only import models you trust: the app checks that one runs, not what its files are made to do.

1. The pair is copied into the app, checked as catalog models are and timed on a test page.
2. It shows what the model makes of three test pictures, before and after, judging nothing. Choose **Continue** or **Discard**.
3. The model is named and given its step: 1× models remove artifacts or descreen, larger ones upscale. A warning says that heavy models may be too slow to run live.

The test pictures:

- They are clean art with gradients, JPEG-compressed art, and art with dot patterns, each cut to what the model runs in one tile.
- Before and after show at the same size. The before is zoomed 2×, or to an upscaler's output.
- The after is never shrunk. Pixels are repeated, not blended.
- They show side by side, or stacked in a narrow window, still the same size.

Limits:

- A model taking over 30 s a page goes on only after **Import anyway**. Cancel drops it.
- A model past the reader's 120 s a page, or one the engine can't run safely, is refused with the reason.

Imported models are marked as such (no license is claimed), are offered at their step ahead of catalog ones, and can be deleted.

### Battery

Battery saver pauses image processing unless **Pause image processing** is off. Pages processed before still show.

### In the reader

A page shows at once, then its processed version takes its place at the same size when ready.

- The page read is processed first, once the next screen has decoded. This waits only at opening, after a jump, or when turning faster than pages decode.
- The next screen's pages follow once the pages read ahead have decoded, one at a time.
- When pages are turned faster than they are processed, the work skips ahead to pages it can finish in time.
- While you flip through pages (two turns in a row under 1.5 s each) it waits until a page has stayed up a little longer than the last turn, at most 1.5 s. Flipping steadily starts no new page.

### Which chain a book runs

A book read right to left runs the Manga chain, others Everything else.

- Reader settings → Image processing → **Default chain** can pick one for the book's whole folder (**Same for the whole folder**, on by default) or for the book alone. Both are kept with the library's data.
- **This book** gives the book its own models, kept with its other data. They run even while image processing is off.
- **This folder** gives models to every book in the folder without its own, kept with the library's data.
  - Only the steps picked there are the folder's (**None** included). The others follow the default chain, later changes to it too.
  - They wait while image processing is off. Picking one turns it on. Removing the last one turns it off when no default chain or other folder has a model.
- **Default** follows Settings, and a change there changes that default chain.
  - From **This book** it goes back to the folder's models, when it has some.
  - From **This folder** it removes the folder's models, for every book in it.

The reader's sheet shows the load estimate of the chain the book runs under its pickers, with the same note when it is red.

### Processed-page cache

Processed pages are kept on disk with the models' full-size output for zooms. A page descreened at its reading size has none until you zoom in on it: it is then made again at full size, and shows enlarged, softer but without dots, until that is done.

- The limit is up to 1 GB and a tenth of the free space.
- The zoom outputs take at most half of it. They are written only for books you have zoomed in, and those nearest each book's bookmark are kept longest.
- Clear cache clears it.

### Skip small pages

**Skip small pages** (Settings → Image processing, advanced) leaves models out on pages shown much smaller than they are, which gain little from them. It is one slider with two handles on a page's [reading size](#reading-size), given as a share of the page's pixel size (its side, of the part left after a crop): 100% is one screen pixel per page pixel. Models run on the page at full size, but for a Descreen model that runs last: it takes the page at its reading size when that is smaller, which is several times faster on large pages (see [How image processing runs](ai-engine.md#descreen-at-the-reading-size)). Pages over 32 MP are left unprocessed.

| Handle | What it gates | Default | Range |
|---|---|---|---|
| Upscale | Upscaling models run above it | 100% | Never below 50%, where an upscale is always resampled away |
| Clean up | Artifact removal and descreen run above it | 50% | Down to Always |

- The handles may cross. A line for each under the slider says what it does.
- Descreen follows the Clean up handle, like artifact removal.
- A 3x or 4x upscaler whose result would pass 32 MP runs as its 2x version when that fits, else as *Fallback upscaler for large pages* says (see [How image processing runs](ai-engine.md#output-over-32-mp)).
- With Keep it simple on, sizes set away from the defaults show in the image processing switch's summary.

#### Reading size

The reading size is the size a page shows at as it fits, unless reaching its printed size takes more than a 1.15x zoom. Then it is that printed size, as a phone is zoomed and a large tablet rarely is. The zoom in use does not count.

#### Printed size

The printed size comes from the screen's physical pixels per inch (never from DPI stored in image files) and the book's class. The class is decided from the book's direction and median page shape, with covers, spreads and wide pages left out.

| Class | Decided by | Printed size |
|---|---|---|
| Manga | Read right to left, or marked manga by its ComicInfo | B6, 12.8 cm wide |
| Web | Read top to bottom, or a median aspect outside 0.60-0.78 | Its pixels / 96 inches |
| Franco-Belgian | Median aspect 0.73-0.755 | 21.5 cm |
| US comics | The rest | 16.8 cm |

A spread prints at the height of the book's pages.

### Fallback upscaler for large pages

**Fallback upscaler for large pages** (Settings → Image processing, advanced; one under each chain's Upscale) is for pages already too large to upscale: the upscaled result would pass 32 MP, and the upscaler has no smaller 2× version of its own that fits. Pages are never reduced before an upscaler runs.

| Choice | What happens |
|---|---|
| None, skip (default) | The page is not upscaled; its other steps still run. Page info says why. |
| Run main upscaler anyway (slow!) | The chosen upscaler runs on the whole page; its result is reduced to 32 MP as it is made. Takes as long as the full-size result would. |
| A 2× model | That model upscales the page instead, downloaded when first needed. Its result is reduced to 32 MP where it would pass it. |

- Only 2× models are offered: a 3× result passes 32 MP from pages of about 3.7 MP.
- A 4× upscaler reaches 32 MP from pages of about 2.1 MP; any upscaler, its 2× version included, from about 8.4 MP.
- A 2× version whose download failed counts as none.
- Changing it makes the pages it applies to again.
- With Keep it simple on, a choice other than None shows in the image processing switch's summary.

### Processing indicator

**Processing indicator** (Settings → Image processing, advanced; off by default) is a small teal dot outlined in magenta in the reader's bottom right corner. It shows while models work on a page of the open book, read-ahead included.

- It shows after 0.3 s of work.
- It hides once the queue is done, put off (heat, battery saver) or gave up.
- Pages read back from disk don't show it.
- It stays inside the screen's insets and rounded corner, clear of the bars.
- On a page drawn turned (*Rotate image*) it moves to the corner that is the page's bottom right as it is read: the screen's bottom left, or its top right when left-handed.

### Warn when processing can't keep up

**Warn when processing can't keep up** (Settings → Image processing; on by default) lets the reader say when pages are turned before they are processed. Off, it never does.

- The note is a bar at the bottom of the reader for 8 s: "Processing can't keep up with your reading pace (4 of the last 10 pages)". It has two buttons:
  - **Turn off for this folder** leaves every book in the folder unprocessed, except books with their own models. It picks **None** at every step for the folder, so **This folder** in the reader sheet shows it and changes it back. For a book with its own models, or one opened from another app, it reads **Turn off for this book** and does the same for that book alone. Image processing itself stays on.
  - **Change models** opens the reader settings sheet at full height, scrolled to image processing.
- It comes when fewer than 7 of the last 10 pages read were finished. Which pages count: [How image processing runs](ai-engine.md#when-processing-cant-keep-up).
- At most once an hour, across books and app restarts. A change of the models that run (other models picked, or a book opened whose models differ: its own or its folder's, Manga or Everything else) starts the count and the hour over.

### Suggest models

**Suggest models** (Settings → Image processing; needs image processing on) covers books of JPEG pages below quality 90 that nothing cleans up yet, also once Losslessly compact made them JPEG XL. The reader suggests **Emanata Quick Manga** for a book on the Manga chain and **Emanata Quick** for any other. Both are built in, so nothing downloads.

- **Ask** (default): a bar at the bottom of the reader offers the model with three buttons.
  - **Use** picks it for the book's folder at Artifact removal. The other steps still follow the default chain.
  - **No** leaves the folder as it is and never asks about it again.
  - **Always** is Use, and sets this setting to Auto.
- **Auto**: the model is picked for the folder as a book there opens. The bar says so; **Undo** takes it back, and the folder is left alone from then on.
- **Off**: nothing is suggested.

Good to know:

- The answer holds for every book in the folder without its own models. **This folder** in the reader sheet shows and changes it.
- Three pages from the middle of the book are judged by their first 64 KB, once its first page shows; a compacted JPEG page is read whole. At least two must be JPEGs below quality 90 (in a book of one or two pages, all of them).
- Nothing is suggested when the book or its folder has models of its own, or for PDFs, solid archives and documents opened from another app.
- Nothing is read for it while battery saver pauses scans, or from a share whose background reads are held back ([Metered connections and slow shares](locations.md#metered-connections-and-slow-shares)).
- The bar leaves after 8 s. A folder left unanswered is asked about again the next time you open the reader.
- **No**, **Undo**, and **Default** tapped in the reader sheet while the folder has models all mark the folder as not to be asked about. The mark goes with the folder's other data in backups, moves and Clear library data; no other setting shows or removes it. You can still pick models for the folder yourself.

## Gestures & controls

- Tap zone layout (or off), width (5 to 33% of the screen, 15% by default; grayed while off) and right-to-left mirroring.
- **Use volume keys to turn pages** (off).
- **Double-tap to zoom** (on), and **Double-tap to zoom anywhere** (advanced, off): taps in the tap zones wait for a possible second tap, which zooms.
- **Momentum scrolling** (advanced, on by default): zoomed pages keep gliding after a flick and stop at their edges.

## Library

- [Startup tab, Startup location and Resume reading at startup](library.md#startup-and-resuming).
- **Output location** (advanced): where converted books go that can't go beside their original ([details](locations.md#output-location)).
- **Show hidden files** (advanced, off).
- **Show thumbnails** (on) in lists and grids. Off, icons show.
- [Suggest repacking solid archives](file-operations.md#solid-archives) (advanced, on).
- [Thumbnail shape, Thumbnail fit, Keep when cropping (advanced) and Thumbnail spacing](library.md#shape-fit-and-spacing).
- **Browse**, **Favorites**, **History** and **Bookmarks view**: each tab's [view options](library.md#view-options).
- [Sections in Favorites](library.md#favorites) and [Pinch to peek](library.md#peek).

### Search sites

**Search sites** lists the websites you can search for a book. Each site has a name and a URL in which `{q}` stands for what you search for, for example `https://example.com/search?q={q}`.

- The checkbox turns a site on or off. A site that is off stays listed but is not offered when searching.
- Tap a site to edit or delete it (turning the device keeps what you typed); drag its handle to reorder (a screen reader moves it with the handle's **Move up** and **Move down** actions, a keyboard with Alt or Ctrl and the up and down keys on the focused handle, as in every list with handles); **Add site** adds one at the end.
- The URL must start with `http://` or `https://` and contain `{q}` after the site's address (in the path or query, so a search never changes the site asked), with no user name before an `@` (in `https://comics.example@other.example/`, the site asked is `other.example`). Names must differ. URLs are read as browsers read them: `[]`, `|`, `^`, braces and international domain names are accepted, except ones a browser would read as a different address (with `ß`, a final `ς`, invisible joiners, or letters newer than Unicode 3.2: type those in their `xn--` form). A stored URL that fails these rules shows in red and is not offered until fixed.
- **Lists series only** (off for a site you add) is for a site with pages for series but none for single issues or volumes, where a number finds nothing or other titles: [Search…](file-operations.md#search) and [Drop…](library.md#drop) then leave a book's number out. What you type yourself is sent as typed.
- The search is URL-encoded into `{q}`; spaces become `%20`. Other characters a web address cannot hold are encoded too, and an international domain name is sent in its ASCII form.
- **Open search results in:** an overlay over the app (Custom Tabs, default), or the browser app.
- Sites show their icons where you pick one: the search field's list of where to search, and **Search…**. A site's icon is its own (its favicon, or an icon its home page names, which may be on another server the site uses), kept on the device. A site without one shows its first letter, or, with **Site icons from DuckDuckGo** on (advanced, off by default), DuckDuckGo's icon for it; that tells DuckDuckGo which sites you search (never a site on your own network or private: an address, a name without a dot, `.local`, `.lan`, `.home.arpa`, `.test`, `.onion`, Tailscale names…). Icons are fetched when one of those lists opens, and again once they are 90 days old or Clear cache deleted them, only where "Skip on metered connections" allows other background use: the site's home page and icon files, never a search or a book's name; at most 256 KB each; plain `http` only within your own network (a public `http://` site's icon is asked for over `https`); never from `https` to `http`, nor from a public site (a public name or address) into your own network, checked by name and by the address each request actually reaches (an address link or redirect before any connection); the site's own name is exempt, as it may lead into your network; never to an address no site serves (0.0.0.0, `::`, multicast); never from an `.onion` site. Through a system HTTP proxy the app connects to the proxy, so where a public site's requests lead is not checked. The app never asks Google's icon service.
- Presets, removable like any site: League of Comic Geeks, ComicVine, Grand Comics Database, MangaUpdates, AniList and Goodreads (on), Internet Archive and DuckDuckGo (off). MangaUpdates and AniList are set to list series only.
- Backups include the sites.

### Drop

**Drop** is what [Drop…](library.md#drop) does unless a folder keeps its own choice: **Mark as Dropped** (default) or **Delete the file**, after **Search for the book to rate it** on one of the enabled search sites (off by default). A site renamed in **Search sites** stays the one Drop searches, in folders too. Backups include it.

## Network

[Metered connections and slow shares](locations.md#metered-connections-and-slow-shares), the [Network cache](locations.md#reading-books-from-a-share) and the [Network timeout](locations.md#waiting-for-a-server). **Find duplicate files on network shares** (advanced, off) lets [Find duplicate files](library.md#duplicate-file-finder) work in folders on shares.

## Battery

Each acts only while Android's battery saver is on. All are on by default, and all but Pause image processing are advanced.

| Setting | While battery saver is on |
|---|---|
| **Thumbnails from the first layer only** | Thumbnails of layered images stay at their quick first layer |
| **Preload fewer pages** | At most one screen is preloaded, and nothing from the network |
| **Pause background scans** | Page sizes, folder facts and seams beyond nearby pages wait |
| **Pause image processing** | No new pages are processed. Pages processed before still show |

## Performance

At first launch, once the library shows, a full-screen calibration times how fast the device decodes and resizes pages. It keeps the setup that is fast without wasting battery.

- It takes about 40 s. A comic page whose gutters slide one at a time keeps it company.
- The screen stays on while it runs.
- No charger is needed.

### First-launch questions

The first calibration's screen also asks:

| Question | Choices | Later |
|---|---|---|
| **Where are your comics?** | A folder on the device, or a new one: the device's [Location](locations.md#adding-and-naming) | Long-press the device in the Locations sheet |
| **Model downloads** | Ask before each download (default) / Never ask | Settings → Image processing |
| **Background network use on metered connections** | None / Limited (default) / Full, and whether to ask before large books and models (on by default; off allows them) | Settings → Network |

- Each answer counts at once.
- The screen stays after the run until **Done**. The library then opens at the folder picked.
- Leaving the screen in any way (Cancel, Continue in background, Done, Back) is the last time it asks.

### Choices while it runs

| Button | Effect |
|---|---|
| **Cancel** | Keeps what is in effect (the defaults the first time) and asks again at the next launch |
| **Keep old calibration** | Not on the first run. Keeps the previous one until the next system update or Recalibrate |
| **Continue in background** | Lets it run unseen while the app is open and idle |

### Running it again

- After a system update a banner in the library offers it again ("Optimize for this device (~N s)": Start, Later, Skip).
- **Recalibrate** (advanced) runs it any time.

### Heat and battery

- Too warm or under 20% battery, it says so and stops.
- With battery saver on it offers saver's settings or **Measure anyway**. That measurement is replaced by the next run without saver.

## Data

- **Reading statistics:** [what they count](library.md#statistics). **Clear** there sets them back to zero; read marks stay.
- **Export backup** and **Restore backup:** [what a backup holds](library.md#backup-and-restore), and [what is sealed in it](locations.md#passwords-and-backups).
- **Forget missing books** (advanced): [finds books that are gone](file-operations.md#forget-missing-books) and forgets those you choose.

### Clear and reset

Each asks first. All but Clear cache are advanced. Clear library data, Clear all favorites, Export backup and Restore backup first wait for marks and favorites still on their way to a slow share, and say so.

| Action | What it clears | Notes |
|---|---|---|
| **Clear cache** | Thumbnails, page previews, processed pages, page sizes, seams and pages seen, book facts, the Book ID index, network copies, share listings, nested archives, search sites' icons, the finished pages of an upscale that was stopped and work files of conversions the app was stopped in | Shows the space the cache takes. All are made again as needed. The Book ID index keeps where it found books the library keeps data for. The books listed in online catalogs stay until the catalog is removed. |
| **Clear library data** | Everything kept about your books and folders, shared-book links and the last folder browsed, but not reading statistics | Offers Export first and clears only once "Delete them for good" is ticked. |
| **Clear all favorites** | Favorites | |
| **Clear all history** | History, with the page each book was left on | |
| **Clear all bookmarks** | Every bookmark in every book | |
| **Reset all settings** | Settings | Books' own adjustments, reading progress and your own themes stay. |

"Everything kept about your books and folders" is: favorites, read and Dropped marks, history, bookmarks, hidden pages, books' and folders' own settings, tall-page answers, and which pages a downloaded copy lacks.

## About

About shows the version, source, upstream credit, the license, feedback buttons, a tip link (Ko-fi, in your browser), third-party licenses, and the AI models' authors and licenses.

**Feedback on GitHub** opens a new issue in your browser, prefilled; edit anything before submitting:

| Button | Title | Prefilled |
|---|---|---|
| **Report bug** | `bug/` | App version and build, Android version, device, screen size and density, app language; sections for steps, expected and actual results, workaround, suggested fix |
| **Suggest feature** | `feat/` | App and Android versions; sections for the idea, why, an example |
| **Submit translation** | `lang/<language>: ` | The app's language and version; a place for the changes, and a link to the app's [string file](../app/src/main/res/values/strings.xml) ([how to translate](translating.md)) |

Filing from the website offers the same three as issue templates.
