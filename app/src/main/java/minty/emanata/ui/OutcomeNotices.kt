package minty.emanata.ui

import android.content.Context
import androidx.annotation.VisibleForTesting
import minty.emanata.files.FileWork
import minty.emanata.files.FileWorkService
import minty.emanata.util.Locales
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * What operations came to that ended with no library screen there to tell it ([FileWork.onUntold]):
 * shown in a notification, and kept on the device until a screen tells it. One of this process is
 * told as any other ([told]); should Android end the app before, the next opening tells it ([left]).
 */
internal object OutcomeNotices {
    /** What an operation of an earlier process came to, kept in [file]. */
    class Left(val ended: OutcomeText.Ended, internal val file: File)

    /** The names under which outcomes of this process are kept and shown, by operation; also once told, as [left] is to leave them alone. */
    private val names = ConcurrentHashMap<Long, String>()

    /** Those of [names] a screen told. */
    private val told = ConcurrentHashMap.newKeySet<Long>()

    /** Shows and keeps the outcome of [status], once; not one canceled, as the user did that. Blocking. */
    fun untold(context: Context, status: FileWork.Status) {
        val outcome = status.outcome ?: return
        if (outcome is FileWork.Outcome.Canceled) return
        // In the order they ended.
        val name = "%013d-%d".format(System.currentTimeMillis(), status.id)
        if (names.putIfAbsent(status.id, name) != null) return
        val ended = OutcomeText(Locales.localized(context)).ended(status, outcome)
        val main = ended.notes.first()
        // On a full device it is only shown.
        runCatching { File(dirIn(context).apply { mkdirs() }, name).writeText(encode(ended)) }
        FileWorkService.showEnded(context, name, status.kind, main.title ?: ended.about, main.text, ended.notes.joinToString("\n\n") { it.text })
        // A screen told it meanwhile.
        if (FileWork.operations.value.none { it.id == status.id }) letGo(context, File(dirIn(context), name))
    }

    /** A screen tells the outcome of operation [id]: it is shown and kept no longer. Returns whether it was. */
    fun told(context: Context, id: Long): Boolean {
        letGo(context, File(dirIn(context), names[id] ?: return false))
        return told.add(id)
    }

    /** What is kept of operations of earlier processes, in the order they ended; damaged ones are dropped. Blocking. */
    fun left(context: Context): List<Left> = dirIn(context).listFiles().orEmpty().filter { it.name !in names.values }.sortedBy { it.name }.mapNotNull { file ->
        runCatching { Left(decode(file.readText()), file) }.getOrElse {
            file.delete()
            null
        }
    }

    /** Lets go of [left] for a screen to tell it; false when another took it. */
    fun take(context: Context, left: Left): Boolean = letGo(context, left.file)

    private fun letGo(context: Context, file: File): Boolean {
        FileWorkService.hideEnded(context, file.name)
        return file.delete()
    }

    /** Forgets what is of this process, as the app ending does. */
    @VisibleForTesting
    internal fun stopped() {
        names.clear()
        told.clear()
    }

    private fun dirIn(context: Context) = File(context.noBackupFilesDir, "untold-outcomes")

    private fun encode(ended: OutcomeText.Ended): String =
        JSONObject().put("about", ended.about).put("notes", JSONArray(ended.notes.map { JSONObject().putOpt("title", it.title).put("text", it.text) })).toString()

    private fun decode(text: String): OutcomeText.Ended = JSONObject(text).let { o ->
        val notes = o.getJSONArray("notes")
        OutcomeText.Ended(o.getString("about"), List(notes.length()) { i ->
            notes.getJSONObject(i).let { OutcomeText.Note(if (it.has("title")) it.getString("title") else null, it.getString("text")) }
        })
    }
}
