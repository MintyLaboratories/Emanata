# Translating

Every text is in [`app/src/main/res/values/strings.xml`](../app/src/main/res/values/strings.xml) and [`strings_color_picker.xml`](../app/src/main/res/values/strings_color_picker.xml), in American English. A language is a folder beside it, `values-<language>`, with the same two files.

Only finished languages are listed in the app: English, English (Pirate), Spanish, French, German, Polish, Ukrainian, Korean, Japanese and Simplified Chinese. All but the two English ones were translated by machine; an asterisk marks these, Polish aside. Corrections are welcome.

## Correcting or adding texts

**About → Submit translation** opens an issue for it, or send a pull request.

- Keep the names (`name="…"`) and translate what is between the tags.
- The comment above a text says where it shows, what fills its placeholders and how much room it has. It often covers the texts below it too. In a plural, `%1$d` alone is the count.
- "Title", "button", "message" or "fragment" in a comment says what the text is. Keep narrow ones as short as the English.
- Use one word for one thing, as the [glossary](#glossary) does.
- Leave out texts marked `translatable="false"`, and all arrays: these list texts defined elsewhere.
- Placeholders (`%1$s`, `%2$d`, `^1`) must all be there, in any order. `%%` is a percent sign.
- Write `\'` for an apostrophe, `&amp;` for &, `\n` for a new line. `\u00AD` marks where a long word may break in a narrow place.
- Use the language's own quotation marks where the English has “…”.
- A text may name a setting or button ("See Settings › Network"). Use the words that setting has in your language.
- Names stay as they are: models, file formats, protocols, licenses, sites, Emanata. The top of `strings.xml` lists them.
- Buttons and menu items are actions: use the form your language gives to those.
- What fills a placeholder keeps its form. Where your language would inflect it, word the sentence so that it need not.
- Address the user as Android's own settings do in your language, the same way everywhere.
- Follow your language's typography: "40%" without a space is the English rule.

### Plurals

A `<plurals>` text has a form for each kind of number the language tells apart. Give all of them, however many the English has:

| Language | Forms |
|---|---|
| English, German | `one`, `other` |
| Spanish, French | `one`, `many`, `other` |
| Polish, Ukrainian | `one`, `few`, `many`, `other` |
| Korean, Japanese, Chinese | `other` |

- `other` is always needed. In Polish and Ukrainian it is for fractions.
- In Spanish and French, `many` is for whole millions ("1 000 000 de pages").
- Where `one` stands for more than the number 1 (0 in French; 21, 31 and so on in Ukrainian), keep the number in it: "%1$d file", not "the file".

## Glossary

The app's own terms. Choose one word for each and keep to it. Where your language's comic readers have a usual word, take that.

### Places and books

| Term | Meaning |
|---|---|
| book, comic | One thing to read: a file or a folder of images. The app says "book"; "comic" only for comics as such and the section Comics |
| archive | A file that holds other files, such as a ZIP. Not a collection of old things; Internet Archive is a name |
| solid archive | One packed in a single stream, so that a page can only be unpacked after those before it |
| library | The app's own screens for finding books, and what it keeps about them. Not a place with files |
| location | A place that holds books: the device, a card or drive, a network share, a folder from another app, an online catalog. All are in the list Locations |
| Location (of the device or a share) | The folder that location opens at: "Location…", "Device's Location". Another word is welcome, such as "start folder" |
| share, network share | A folder that another computer offers on the network. Not the action Share, which sends something to another app |
| catalog | An online list of books: the Internet Archive or an OPDS server |
| chapter | A book beside this one in its folder, which Next chapter goes on to; also a folder or archive inside one book |
| set | A folder of books that belong together, such as a series. The section Sets in Favorites |
| Libraries (in Favorites) | A section: whole locations, and folders that hold sets |
| metered connection | One whose data costs money or is limited. Use Android's word |
| reader | The app's screen for reading. Never a person |
| reader app | Another app that opens comics |

### Pictures

| Term | Meaning |
|---|---|
| thumbnail | The small picture of a book, folder or page in a list or grid |
| cover | A book's real cover page. Never the picture in the library, which is a thumbnail |
| wraparound cover | Front and back cover in one picture |
| variant cover | Another cover the same issue was sold with |
| layer | Part of an image file: the first shows a rough picture, the next ones sharpen it |

### Reading

| Term | Meaning |
|---|---|
| spread | Two facing pages shown side by side, or one picture across both |
| page flow | Whether pages turn one by one (Paged) or run on (Continuous) |
| strip | Pages one under another in a single column, to scroll through |
| tall page | A page clearly taller than the screen when it fills the width, read by scrolling down |
| slice | One of the pieces a long strip was cut into, saved as a page |
| seam | The line where two pages meet, when one picture runs on across it |
| page gap | The empty space between two pages |
| peek | To look into a book or folder by spreading two fingers on it, without opening it |
| preload | To get the next pages ready before they are turned to |
| tap zone | A part of the screen where a tap turns the page |
| view ring | The ring of buttons that opens around the grid/list button when it is held |

### What is done to books

| Term | Meaning |
|---|---|
| drop, Dropped | To give up on a book: it won't be read to the end. Undrop takes that back. Not to delete, not to let fall |
| compact | To make a book's file smaller without changing its pages |
| make compatible | To convert a book's pages to older formats, which every reader app opens |
| repack | To copy a book's files unchanged into another kind of archive (CBZ) |
| pack | To make one book (a CBZ) of a folder of loose images |
| embed | To write facts about a book, such as its reading direction, into its own file |
| in place | The new file replaces the old one |
| forget | To delete what the app keeps about a book. The file, if there is one, stays |
| hidden page | A page left out of reading. It stays in the file |
| Convert | The menu of the actions on a book's file: Pack, Compact, Make compatible, Upscale, Repack as CBZ and Embed metadata |
| operation | One job on files, such as a copy or a conversion, shown with its progress |

### Image processing

| Term | Meaning |
|---|---|
| image processing | Everything done to a page's picture by models. Not "AI": that word is only for neural networks |
| model | One such process, a neural network or not. Usually the word used for AI models fits |
| chain | The models a page passes through, one after another. The two default chains are Manga and Everything else |
| step | One of artifact removal, descreen and upscale: a chain has at most one model for each |
| artifact removal, clean up | To remove the blocks and halos that JPEG compression leaves |
| descreen | To turn the dot patterns of printed pages into even tones. "Screen" here is the printer's dot pattern, not the display |
| halftone, screentone | Dots that stand for gray: printed ones, and those manga is drawn with |
| upscale | To make a page's picture larger with more detail, by a model |
| fallback upscaler | The model used when the chosen one would make a page too large |
| sharpen | To make edges clearer after a page was resized |
| ringing | Halos beside sharp edges |
| calibration | Timing how fast the device handles pages, to pick the best setup |

## Adding a language to the app

1. Add `app/src/main/res/values-<language>/strings.xml` and `strings_color_picker.xml`: `values-pl`, `values-zh-rCN`.
2. Add its tag to [`locales_config.xml`](../app/src/main/res/xml/locales_config.xml), which the system's settings read.
3. Unless it is there, add its line to `util/Languages.kt`: the tag, its own name, its word for "Language".

The folder puts the language in **Settings → General → Language** and lets libraries' texts in it into the app. `TranslationsTest` fails while a step or a text is missing.

A variety of English (`values-en-rGB`) needs only the texts that differ; the rest show in American English. Android also gives a region's texts to related regions: en-GB's to en-AU. For one that only its choosers should see, use a private script code (`values-b+en+Qaaa`) and leave it out of `locales_config.xml`: the system has no name for it.

## What is checked

- `TranslationsTest`, in every test run: no text missing or left over, placeholders and markup as in the English, every plural form the language's whole numbers take. It also keeps the English translatable: placeholders numbered and explained, no counted noun outside a plural.
- `EnglishTextTest`: the English texts' contractions, percent signs, On and Off, and closing periods.
- Android lint, in `lintDebug` and in release builds: `MissingTranslation`, `ExtraTranslation`, `MissingQuantity` and the format checks are fatal, for the languages in `locales_config.xml`.
- `PseudoLocaleTest`: screens in two made-up languages, on a phone and a tablet. No text may be cut or leave its place, and none in Settings may be plain English.
- `LanguageFitTest`: the same screens, the view ring, dialog titles, buttons and menus in the languages the app has, at normal and at the largest text size. Every run looks at the longest language in each place; run it with `ALL_LANGUAGES=1` in the environment after a change to a language.
- `WholeWordsFitTest`: the popups for a tab's sort, filter and view in every language, from a 320 dp phone to a tablet, at text sizes up to the largest. No line may end inside a word, and no text may be cut. On a 360 and a 411 dp phone and a tablet, no line of the Theme and Models screens, the model pickers, the Convert sheets and the reader sheet may end inside a word either.
- `WholeWordsEverywhereTest`: the app's screens, layouts, dialogs, lists and menus in every language, on a 360 dp phone at the largest text size. No line may end inside a word. Dialog titles, buttons, lists and menus also get each language's 30 longest words: letters shrink there, at most to their normal size, until a word fits its line. A dialog's list may not scroll while its window has room, at normal text size either.
- `SettingsSearchLanguagesTest`: Settings are found by their titles typed without accents and special letters.
- `UiFontTest`: the narrow font has the letters of every language, and the system's fonts those of Korean, Japanese and Chinese.

## Pseudo-locales

Debug builds have both, for a look by eye:

| Tag | Shows |
|---|---|
| `en-XA` | accented, longer texts in brackets; a text without brackets is not in the resources |
| `ar-XB` | English turned right to left, layouts mirrored |

On Android 13 or later:

```bash
adb shell cmd locale set-app-locales minty.emanata.debug --locales en-XA   # --locales "" for the system's
```

## In code

- No text in code: strings and plurals only. A count with a noun is a plural.
- An exception's message is for the log. What the user reads is a string chosen by its kind, as `PageFailureText` and `FileProblemText` do.
- A sentence is one text with placeholders. Joining is for whole parts: `listed()` for lists, `two_sentences`, " · " between facts. No fragment is put into a sentence unless its comment says where.
- Numbers go through `Locales` (`decimal`, `count`, `megabytes`) or `getString`, sizes through `Formatter.formatShortFileSize`. `Locale.getDefault()` is the device's language, not always the app's.
- Outside an activity, take texts from `Locales.localized(context)`.
- English texts use contractions ("can't"), "40%" without a space, and On and Off. One sentence or less ends without a period, several end with one; `asSentence` adds it to a text shown beside others.
- Say in a comment what a translator cannot see: a word's part of speech, what every placeholder holds, a tight space.
- A new term of the app goes into the [glossary](#glossary).
