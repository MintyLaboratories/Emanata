package minty.emanata.ui

import android.content.Context
import minty.emanata.R
import minty.emanata.files.FileWork
import minty.emanata.files.FileWorkService
import minty.emanata.util.FileUtils
import minty.emanata.util.asSentence
import minty.emanata.util.listed

/**
 * What a file operation came to, in words: for the library screen that tells it ([FileActions]),
 * and for telling it with none there ([OutcomeNotices]).
 */
internal class OutcomeText(private val context: Context) {
    /** One thing told, under [title] if any: with one it takes a dialog that stays. */
    class Note(val title: String?, val text: String)

    /** All to tell of an operation, [notes], with which it was, [about]: for telling it some time after it ended. */
    class Ended(val about: String, val notes: List<Note>) {
        /** All of it in one text. */
        val whole: String get() = "$about\n" + notes.withIndex().joinToString("\n\n") { (i, note) -> if (i == 0 || note.title == null) note.text else "${note.title}\n${note.text}" }
    }

    /** Which operation [status] is of: "Compacting: A.cbz", or for several items "Compacting 3 books". */
    fun about(status: FileWork.Status): String =
        if (status.count > 1 || status.kind == FileWork.Kind.RENAME) FileWorkService.whatOf(context, status)
        else context.getString(R.string.op_named, context.getString(FileWorkService.titleOf(status.kind)), status.name)

    /** What [status] ended as, [outcome], for telling it some time after. */
    fun ended(status: FileWork.Status, outcome: FileWork.Outcome) = Ended(about(status), notes(status.kind, outcome))

    /** What [outcome] of an operation of [kind] did, or why it failed, in a line: how many were done when not all. */
    fun short(kind: FileWork.Kind, outcome: FileWork.Outcome): String {
        return when (outcome) {
            is FileWork.Outcome.Done -> when (kind) {
                FileWork.Kind.COPY -> withMissing(counted(R.string.file_copied, R.plurals.copied_count, outcome.count), outcome)
                FileWork.Kind.MOVE ->
                    if (outcome.sourceLeft && outcome.changed.isEmpty()) context.getString(R.string.file_source_left)
                    else withLeft(counted(R.string.file_moved, R.plurals.moved_count, outcome.count), outcome)
                FileWork.Kind.DELETE -> context.resources.getQuantityString(R.plurals.deleted_format, outcome.count, outcome.count)
                FileWork.Kind.RENAME -> context.getString(R.string.renamed)
                FileWork.Kind.COMPACT, FileWork.Kind.COMPATIBLE, FileWork.Kind.REPACK -> rebuilt(kind, outcome)
                FileWork.Kind.EMBED -> embedded(outcome)
                FileWork.Kind.PACK -> packed(outcome)
                FileWork.Kind.UPSCALE -> upscaled(outcome)
            }
            is FileWork.Outcome.Canceled -> withMissing(withLeft(canceled(kind, outcome), outcome), outcome)
            is FileWork.Outcome.Failed ->
                if (outcome.done > 0) {
                    val text = context.getString(R.string.file_failed_part, withLeft(part(kind, outcome.done, outcome.count, outcome.summary), outcome), describe(outcome.error))
                    if (outcome.missing.isEmpty()) text else "${text.asSentence(context)}\n${lacking(outcome)}"
                } else context.getString(R.string.file_failed, describe(outcome.error))
        }
    }

    /** All to tell of [outcome], told [short]: that and where new files went, then the pages it could not make anew, also when other books failed or it was canceled. */
    fun notes(kind: FileWork.Kind, outcome: FileWork.Outcome, short: String = short(kind, outcome)): List<Note> {
        val summary = outcome.rebuilt
        val full = if (summary == null) short else withPlaces(short, kind, summary)
        // It may have run for hours: a passing note could go unseen.
        if (kind == FileWork.Kind.UPSCALE && outcome is FileWork.Outcome.Failed) return listOf(stopped(full, outcome))
        val pages = summary?.let { pagesText(it, kind) }?.let { Note(context.getString(if (kind == FileWork.Kind.UPSCALE) R.string.unenlarged_title else R.string.unconverted_title), it) }
        return listOfNotNull(Note(null, full), pages)
    }

    /** [text] naming the files whose new versions a move left at their source, and saying when it could not delete an original, as [outcome] tells. */
    private fun withLeft(text: String, outcome: FileWork.Outcome): String {
        val changed = outcome.changed
        val out = if (changed.isEmpty()) text else context.resources.getQuantityString(R.plurals.file_sources_changed, changed.size, text, changed.size, changed.listed(context))
        return if (outcome.sourceLeft) context.getString(R.string.file_originals_left, out) else out
    }

    /** [text] naming what copied folders lack, as [outcome] tells. */
    private fun withMissing(text: String, outcome: FileWork.Outcome): String =
        if (outcome.missing.isEmpty()) text else context.getString(R.string.file_failed_part, text, lacking(outcome))

    /** That the items folders of [outcome] lack couldn't be read. */
    private fun lacking(outcome: FileWork.Outcome): String = context.getString(R.string.file_not_read, outcome.missing.listed(context))

    /** What a canceled operation did; for a move, how many items it did not reach are back as a Paste. */
    private fun canceled(kind: FileWork.Kind, outcome: FileWork.Outcome.Canceled): String {
        val back = outcome.givenBack
        return when {
            back > 0 && outcome.done > 0 -> context.resources.getQuantityString(R.plurals.file_canceled_back_part, back, part(kind, outcome.done, outcome.count), back)
            back > 0 -> context.resources.getQuantityString(R.plurals.file_canceled_back, back, back)
            outcome.done > 0 -> context.getString(R.string.file_canceled_part, part(kind, outcome.done, outcome.count, outcome.summary))
            else -> context.getString(R.string.file_canceled)
        }
    }

    /**
     * What rebuilding books did: how many, the bytes Compact saved, how many were left as
     * they were, and how many pages could not be made anew; or why nothing was done.
     */
    private fun rebuilt(kind: FileWork.Kind, outcome: FileWork.Outcome.Done): String {
        val res = context.resources
        val compatible = kind == FileWork.Kind.COMPATIBLE
        val count = outcome.count
        val summary = outcome.summary ?: FileWork.Summary(0)
        val failed = summary.failedPages
        val unchanged = summary.unchanged
        var text = when {
            count == 0 && failed > 0 -> res.getQuantityString(R.plurals.rebuild_failed_only, failed, failed)
            count == 0 && summary.nested > 0 && summary.nested == unchanged -> res.getQuantityString(R.plurals.rebuild_nested, unchanged, unchanged)
            count == 0 && summary.already > 0 && summary.already == unchanged && kind != FileWork.Kind.REPACK ->
                res.getQuantityString(if (compatible) R.plurals.compatible_already else R.plurals.compact_already, unchanged, unchanged)
            count == 0 && kind == FileWork.Kind.REPACK -> context.getString(R.string.repack_nothing)
            count == 0 -> context.getString(if (compatible) R.string.compatible_nothing else R.string.compact_nothing)
            kind == FileWork.Kind.REPACK -> res.getQuantityString(R.plurals.repacked_count, count, count)
            compatible -> res.getQuantityString(R.plurals.compatible_count, count, count)
            else -> res.getQuantityString(R.plurals.compacted_count, count, count, FileUtils.formatSize(context, summary.saved.coerceAtLeast(0)))
        }
        if (count > 0 && unchanged > 0) text = res.getQuantityString(R.plurals.rebuild_unchanged, unchanged, text, unchanged)
        text = withReencoded(text, summary)
        if (count > 0 && failed > 0) text = res.getQuantityString(R.plurals.rebuild_failed_pages, failed, text, failed)
        return withInfoKept(text, summary)
    }

    /** What upscaling books did: how many, how many were left as they were, and how many pages were not enlarged; or why nothing was done. */
    private fun upscaled(outcome: FileWork.Outcome.Done): String {
        val res = context.resources
        val count = outcome.count
        val summary = outcome.summary ?: FileWork.Summary(0)
        val kept = summary.failedPages
        val unchanged = summary.unchanged
        if (count == 0) {
            return when {
                kept > 0 -> res.getQuantityString(R.plurals.upscaled_kept_only, kept, kept)
                summary.already > 0 && summary.already == unchanged -> res.getQuantityString(R.plurals.upscaled_already, unchanged, unchanged)
                summary.nested > 0 && summary.nested == unchanged -> res.getQuantityString(R.plurals.rebuild_nested, unchanged, unchanged)
                else -> context.getString(R.string.upscaled_nothing)
            }
        }
        var text = res.getQuantityString(R.plurals.upscaled_count, count, count)
        if (unchanged > 0) text = res.getQuantityString(R.plurals.rebuild_unchanged, unchanged, text, unchanged)
        if (kept > 0) text = res.getQuantityString(R.plurals.upscaled_kept_pages, kept, text, kept)
        return withInfoKept(text, summary)
    }

    /** What embedding metadata in place did: how many books, and those whose ComicInfo.xml could not be read. */
    private fun embedded(outcome: FileWork.Outcome.Done): String {
        val count = outcome.count
        val text = if (count == 0) context.getString(R.string.embed_nothing) else context.resources.getQuantityString(R.plurals.embedded_count, count, count)
        return withInfoKept(text, outcome.summary)
    }

    /** What packing folders did: how many, the bytes Pack compacted saved, and the new files named anew as their name was taken. */
    private fun packed(outcome: FileWork.Outcome.Done): String {
        var text = context.resources.getQuantityString(R.plurals.packed_count, outcome.count, outcome.count)
        val saved = outcome.summary?.saved ?: 0L
        if (saved > 0) text = context.getString(R.string.rebuild_saved, text, FileUtils.formatSize(context, saved))
        val kept = outcome.summary?.keptBoth.orEmpty()
        if (kept.isNotEmpty()) text = context.resources.getQuantityString(R.plurals.pack_kept_both, kept.size, text, kept.size, kept.listed(context))
        return withInfoKept(text, outcome.summary)
    }

    /** [text] naming the new files whose ComicInfo.xml [summary] says could not be read and was kept as it was, if any. */
    private fun withInfoKept(text: String, summary: FileWork.Summary?): String {
        val kept = summary?.infoKept.orEmpty()
        return if (kept.isEmpty()) text else context.resources.getQuantityString(R.plurals.rebuild_info_kept, kept.size, text, kept.size, kept.listed(context))
    }

    /** [text] saying where new files of books on shares went on the device, and which books, or folders packed, could not be deleted whole there, or stay as their data could not be stored, as [summary] of [kind] tells. */
    private fun withPlaces(text: String, kind: FileWork.Kind, summary: FileWork.Summary): String {
        // A reason's closing period goes after all of it.
        if (text.last() in ".。") return withPlaces(text.dropLast(1), kind, summary).asSentence(context)
        val res = context.resources
        val kept = summary.originalsKept
        val left = if (kind == FileWork.Kind.PACK) R.plurals.pack_folders_kept else R.plurals.rebuild_originals_kept
        var out = if (kept.isEmpty()) text else res.getQuantityString(left, kept.size, text, kept.size, kept.listed(context))
        val unstored = summary.unstored
        if (unstored.isNotEmpty()) out = res.getQuantityString(R.plurals.pack_folders_unstored, unstored.size, out, unstored.size, unstored.listed(context))
        val device = summary.onDevice ?: return out
        val folder = FolderPicker.describe(context, device.folder)
        val saved = device.files.size - device.instead
        if (saved > 0) out = res.getQuantityString(R.plurals.rebuild_saved_in, saved, out, saved, folder)
        if (device.instead > 0) out = res.getQuantityString(R.plurals.rebuild_saved_instead, device.instead, out, device.instead, folder)
        return if (device.fellBack) context.getString(R.string.rebuild_fell_back, out) else out
    }

    /** [text] with how many pages [summary] re-encoded, if any. */
    private fun withReencoded(text: String, summary: FileWork.Summary?): String {
        val pages = summary?.reencoded?.values?.sumOf { it.size } ?: 0
        return if (pages > 0) context.resources.getQuantityString(R.plurals.rebuild_reencoded, pages, text, pages) else text
    }

    /** The pages a rebuild of [kind] could not make anew, by book; those re-encoded are only counted ([withReencoded]). For Upscale, those the AI models or the encoder failed on apart from those left out by rule. Null for none. */
    private fun pagesText(summary: FileWork.Summary, kind: FileWork.Kind): String? {
        fun list(message: Int, pages: Map<String, List<String>>): String? = if (pages.isEmpty()) null else
            context.getString(message) + "\n\n" + pages.entries.joinToString("\n") { (book, names) -> context.getString(R.string.reencoded_book, book, names.listed(context)) }
        if (kind != FileWork.Kind.UPSCALE) return list(R.string.unconverted_compact, summary.failed)
        val ruled = summary.failed.mapValues { (book, names) -> names - summary.broken[book].orEmpty().toSet() }.filterValues { it.isNotEmpty() }
        return listOfNotNull(list(R.string.unenlarged_message, ruled), list(R.string.unenlarged_broken, summary.broken)).ifEmpty { return null }.joinToString("\n\n")
    }

    /** That an Upscale ended as [outcome], [text] saying the first failure: then why each other book was given up, and the pages not enlarged of those done. */
    private fun stopped(text: String, outcome: FileWork.Outcome.Failed): Note {
        val others = outcome.summary?.stopped.orEmpty().filter { it !== outcome.error }.map(::describe).distinct()
        val pages = outcome.summary?.let { pagesText(it, FileWork.Kind.UPSCALE) }
        val why = if (others.isEmpty() && pages == null) listOf(text) else (listOf(text) + others).map { it.asSentence(context) }
        return Note(context.getString(R.string.upscale_stopped_title), (why + listOfNotNull(pages)).joinToString("\n\n"))
    }

    /**
     * How many of [count] items an operation of [kind] did: "Deleted 3 of 5 items"; for
     * Compact, with the bytes its [summary] saved.
     */
    private fun part(kind: FileWork.Kind, done: Int, count: Int, summary: FileWork.Summary? = null): String {
        val text = context.resources.getQuantityString(
            when (kind) {
                FileWork.Kind.COPY -> R.plurals.copied_part
                FileWork.Kind.MOVE -> R.plurals.moved_part
                FileWork.Kind.DELETE, FileWork.Kind.RENAME -> R.plurals.deleted_part
                FileWork.Kind.COMPACT -> R.plurals.compacted_part
                FileWork.Kind.COMPATIBLE -> R.plurals.compatible_part
                FileWork.Kind.PACK -> R.plurals.packed_part
                FileWork.Kind.REPACK -> R.plurals.repacked_part
                FileWork.Kind.EMBED -> R.plurals.embedded_part
                FileWork.Kind.UPSCALE -> R.plurals.upscaled_part
            },
            count, done, count
        )
        val saved = summary?.saved ?: 0L
        if ((kind == FileWork.Kind.COMPACT || kind == FileWork.Kind.PACK) && saved > 0) {
            return withInfoKept(context.getString(R.string.rebuild_saved, text, FileUtils.formatSize(context, saved)), summary)
        }
        return withInfoKept(withReencoded(text, summary), summary)
    }

    /** [one] for a single item, else [many] counting [count]. */
    private fun counted(one: Int, many: Int, count: Int): String =
        if (count == 1) context.getString(one) else context.resources.getQuantityString(many, count, count)

    private fun describe(error: Throwable): String = FileProblemText.of(context, error)
}
