package minty.emanata.ui

import android.content.Context
import androidx.appcompat.app.AlertDialog
import minty.emanata.R
import minty.emanata.ai.AiModel
import minty.emanata.ai.DownloadFailure
import minty.emanata.ai.Downloads
import minty.emanata.ai.FileSet
import minty.emanata.ai.ModelDownloads
import minty.emanata.ai.ModelNames
import minty.emanata.ai.ModelStore
import minty.emanata.data.Prefs
import minty.emanata.util.listed

/**
 * Starts downloads of models the user picked, asking first while "AI model downloads" asks
 * ([Prefs.modelAsk]): one dialog for them all, with their names and size. Download starts them
 * confirmed; Not now (or leaving the dialog) holds them for the user's OK
 * ([DownloadFailure.UNCONFIRMED]). Models in place or on their way are left as they are; begun
 * ones (parts kept) and ones a metered ask held after an OK start without asking.
 */
object DownloadAsk {
    /** The models of [models] whose download asks first now. */
    internal fun asking(prefs: Prefs, store: ModelStore, models: List<FileSet>, state: Downloads = ModelDownloads.state.value): List<FileSet> {
        if (!prefs.modelAsk) return emptyList()
        return models.filter { m ->
            !store.installed(m) && ModelDownloads.job(m.id) == null && store.bytesHeld(m) == 0L && !ModelDownloads.confirmedBefore(state, m.id)
        }
    }

    /**
     * Downloads [models] not in place, asking first for those [asking] names; [show] shows the
     * dialog, [answered] runs once it is answered. True when it asks.
     */
    fun start(
        context: Context, prefs: Prefs, store: ModelStore, models: List<FileSet>,
        answered: () -> Unit = {}, show: (AlertDialog.Builder) -> Unit = { it.show() }
    ): Boolean {
        val missing = models.distinctBy { it.id }.filter { !store.installed(it) }
        val ask = asking(prefs, store, missing)
        for (m in missing) if (m !in ask) ModelDownloads.start(store, m, confirmed = true)
        if (ask.isEmpty()) return false
        var ok = false
        show(
            AlertDialog.Builder(context)
                .setTitle(context.resources.getQuantityString(R.plurals.ai_download_ask_title, ask.size, ask.size))
                .setMessage(context.getString(R.string.ai_download_ask_msg, ask.listed(context) { (it as? AiModel)?.let { m -> ModelNames.short(context, m) } ?: it.id }, ModelText.size(context, ask.sumOf { it.bytes })))
                .setPositiveButton(R.string.ai_download) { _, _ ->
                    ok = true
                    for (m in ask) ModelDownloads.start(store, m, confirmed = true)
                }
                .setNegativeButton(R.string.not_now, null)
                // Unconfirmed: held, shown as waiting for the user's OK.
                .setOnDismissListener {
                    if (!ok) for (m in ask) ModelDownloads.start(store, m)
                    answered()
                }
        )
        return true
    }
}
