# Translating

Every text is in [`app/src/main/res/values/strings.xml`](../app/src/main/res/values/strings.xml) and [`strings_color_picker.xml`](../app/src/main/res/values/strings_color_picker.xml), in American English. A language is a folder beside it, `values-<language>`, with the same two files.

Only finished languages are listed in the app. Today that is English.

## Correcting or adding texts

**About → Submit translation** opens an issue for it, or send a pull request.

- Keep the names (`name="…"`) and translate what is between the tags.
- The comment above a text says where it shows, what fills its placeholders and how much room it has. It often covers the texts below it too.
- Leave out texts marked `translatable="false"`, and all arrays: these list texts defined elsewhere.
- Placeholders (`%1$s`, `%2$d`, `^1`) must all be there, in any order. `%%` is a percent sign.
- Write `\'` for an apostrophe, `&amp;` for &, `\n` for a new line.
- Use the language's own quotation marks where the English has “…”.
- A text may name a setting or button ("See Settings › Network"). Use the words that setting has in your language.
- Names stay as they are: models, file formats, licenses, sites.

### Plurals

A `<plurals>` text has a form for each kind of number the language tells apart. Give all of them, however many the English has:

| Language | Forms |
|---|---|
| English, Spanish, French, German | `one`, `other` |
| Polish, Ukrainian | `one`, `few`, `many`, `other` |
| Korean, Japanese, Chinese | `other` |

- `other` is always needed. In Polish and Ukrainian it is for fractions.
- Where `one` also stands for 21, 31 and so on (Ukrainian), keep the number in it: "%1$d file", not "the file".

## Adding a language to the app

1. Add `app/src/main/res/values-<language>/strings.xml` and `strings_color_picker.xml`: `values-pl`, `values-zh-rCN`.
2. Add its tag to [`locales_config.xml`](../app/src/main/res/xml/locales_config.xml), which the system's settings read.
3. Unless it is there, add its line to `util/Languages.kt`: the tag, its own name, its word for "Language".

The folder puts the language in **Settings → General → Language** and lets libraries' texts in it into the app. `TranslationsTest` fails while a step or a text is missing.

A variety of English (`values-en-rGB`) needs only the texts that differ; the rest show in American English. Android also gives a region's texts to related regions: en-GB's to en-AU. For one that only its choosers should see, use a private script code (`values-b+en+Qaaa`) and leave it out of `locales_config.xml`: the system has no name for it.

## What is checked

- `TranslationsTest`, in every test run: no text missing or left over, placeholders and markup as in the English, every plural form the language's whole numbers take. It also keeps the English translatable: numbered placeholders, no counted noun outside a plural.
- `EnglishTextTest`: the English texts' contractions, percent signs, On and Off, and closing periods.
- Android lint, in `lintDebug` and in release builds: `MissingTranslation`, `ExtraTranslation`, `MissingQuantity` and the format checks are fatal, for the languages in `locales_config.xml`.
- `PseudoLocaleTest`: screens in two made-up languages, on a phone and a tablet. No text may be cut or leave its place, and none in Settings may be plain English.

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
- A sentence is one text with placeholders. Joining is for whole parts: `listed()` for lists, `two_sentences`, " · " between facts.
- Numbers go through `Locales` (`decimal`, `count`, `megabytes`) or `getString`, sizes through `Formatter.formatShortFileSize`. `Locale.getDefault()` is the device's language, not always the app's.
- Outside an activity, take texts from `Locales.localized(context)`.
- English texts use contractions ("can't"), "40%" without a space, and On and Off. One sentence or less ends without a period, several end with one; `asSentence` adds it to a text shown beside others.
- Say in a comment what a translator cannot see: a word's part of speech, what a placeholder holds, a tight space.
