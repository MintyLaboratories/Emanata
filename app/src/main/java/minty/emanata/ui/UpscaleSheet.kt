package minty.emanata.ui

import android.annotation.SuppressLint
import android.content.DialogInterface
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import minty.emanata.R
import minty.emanata.ai.AiLoad
import minty.emanata.ai.AiStep
import minty.emanata.ai.DownloadFailure
import minty.emanata.ai.DownloadState
import minty.emanata.ai.FileSet
import minty.emanata.ai.ModelDownloads
import minty.emanata.ai.ModelStore
import minty.emanata.ai.Models
import minty.emanata.ai.Oversize
import minty.emanata.ai.PageTimes
import minty.emanata.ai.UpscaleChain
import minty.emanata.compact.LossyJxl
import minty.emanata.data.Prefs
import minty.emanata.files.ConvertRates
import minty.emanata.files.FileWork
import minty.emanata.util.AppDispatchers
import minty.emanata.util.FileUtils
import minty.emanata.util.asSentence
import java.io.File

/**
 * "Convert › Upscale" for [books]: the models each goes through, a pick made here counting for
 * all of them and this run only; the time, the size and the pages kept as they are, worked out
 * as the pages' headers are read; quality and effort while Keep it simple is off, or when not
 * as they come; and In place, Skip hidden pages and Embed metadata as the other Convert
 * sheets have them, but In place off each time, their choice left alone: what goes here cannot be
 * got back. It cannot be confirmed while a book has no model that enlarges, or when no
 * page would be enlarged. Models not downloaded are asked for as it is confirmed
 * ([DownloadAsk]); it goes on once each is there or on its way.
 */
internal class UpscaleSheet(
    private val activity: AppCompatActivity,
    private val prefs: Prefs,
    private val jobs: FileJobs,
    private val sources: EmbedSources,
    private var books: List<UpscaleBook>,
    /** Hears what was confirmed. */
    private val confirmed: (Choice) -> Unit
) {
    /** What to upscale [with], [inPlace] or beside, hidden pages left out with [skipHidden], embedding as [embed] says. */
    class Choice(val with: FileJobs.Upscale, val inPlace: Boolean, val skipHidden: Boolean, val embed: FileJobs.Embed?)

    /** The models picked here, by step (null: none). */
    private val changed = HashMap<AiStep, String?>()

    private val store = ModelStore.of(activity)
    private val times = PageTimes.of(activity)
    @SuppressLint("InflateParams") // A sheet's content has no parent yet.
    private val view = activity.layoutInflater.inflate(R.layout.dialog_upscale, null)
    private val inPlace = view.findViewById<MaterialSwitch>(R.id.compact_in_place)
    private val skipHidden = view.findViewById<MaterialSwitch>(R.id.compact_skip_hidden)
    private val quality = view.findViewById<Slider>(R.id.upscale_quality)
    private val effort = view.findViewById<Slider>(R.id.upscale_effort)
    private val embed = EmbedRow(activity, view, prefs, sources, books.map { it.path }, books.filter { it.folder }.mapTo(HashSet()) { it.path })
    private lateinit var dialog: AlertDialog
    private val work = ArrayList<Job>()
    private var telling: Job? = null

    /** What was last worked out of the books; null before, and while their models change. */
    private var forecast: UpscaleForecast? = null

    fun show() {
        val first = File(books.first().path).name
        val title = if (books.size == 1) activity.getString(R.string.upscale_title_one, first)
        else activity.resources.getQuantityString(R.plurals.upscale_title, books.size, books.size)
        view.findViewById<TextView>(R.id.compact_in_place_hint).text = listOfNotNull(
            activity.getString(R.string.compact_in_place_hint).takeIf { books.any { !it.folder } },
            activity.getString(R.string.upscale_in_place_folder_hint).takeIf { books.any { it.folder } }
        ).joinToString("\n")
        if (books.all { it.folder }) for (id in listOf(R.id.compact_skip_hidden, R.id.compact_skip_hidden_hint)) view.findViewById<View>(id).visibility = View.GONE
        view.findViewById<TextView>(R.id.upscale_models_hint).setText(if (books.size == 1) R.string.upscale_models_hint_one else R.string.upscale_models_hint_many)
        bindSlider(quality, R.id.upscale_quality_label, R.string.upscale_quality, prefs.upscaleQuality)
        bindSlider(effort, R.id.upscale_effort_label, R.string.upscale_effort, prefs.upscaleEffort)
        val advanced = !prefs.keepSimple || prefs.upscaleQuality != LossyJxl.QUALITY || prefs.upscaleEffort != LossyJxl.EFFORT
        view.findViewById<View>(R.id.upscale_advanced).visibility = if (advanced) View.VISIBLE else View.GONE
        for ((step, ids) in STEPS) view.findViewById<View>(ids.first).setOnClickListener { pick(step) }
        dialog = AlertDialog.Builder(activity)
            .setTitle(title)
            .setView(view)
            .setPositiveButton(R.string.more_upscale, null)
            .setNegativeButton(R.string.cancel, null)
            .setOnDismissListener {
                work.forEach { it.cancel() }
                telling?.cancel()
            }
            .show()
        // Its own click, as models may be asked for before the sheet closes.
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener { confirm() }
        skipHidden.setOnCheckedChangeListener { _, _ -> tell() }
        syncModels()
        tell()
        work += activity.lifecycleScope.launch { ModelDownloads.state.collect { syncModels() } }
        work += activity.lifecycleScope.launch { read() }
    }

    private fun bindSlider(slider: Slider, label: Int, text: Int, value: Int) {
        val name = view.findViewById<TextView>(label)
        fun say() {
            name.text = activity.getString(text, slider.value.toInt())
            slider.contentDescription = name.text
        }
        slider.value = value.toFloat().coerceIn(slider.valueFrom, slider.valueTo)
        say()
        slider.addOnChangeListener { _, _, _ ->
            say()
            tell()
        }
    }

    /** Reads the pages of one book after another, telling more of them at most once a second. */
    private suspend fun read() {
        var told = System.nanoTime()
        for (i in books.indices) {
            val book = withContext(AppDispatchers.io) { jobs.upscales.read(books[i]) { isActive } }
            books = books.toMutableList().also { it[i] = book }
            if (i < books.lastIndex && System.nanoTime() - told < TELL_NANOS) continue
            told = System.nanoTime()
            tell()
        }
    }

    private fun chains(): List<UpscaleChain> = books.map { it.chain(prefs, changed) }

    /** The books to be upscaled: those that were not before. */
    private fun ahead(): List<UpscaleBook> = books.filterNot { it.done }

    /** Shows each step's model, or that the books' differ, the load of the heaviest chain in a job ([PageTimes.alone]), and whether AI redraws the pages. */
    private fun syncModels() {
        val states = ModelDownloads.state.value.states
        for ((step, ids) in STEPS) {
            val picked = ahead().map { b -> b.chain(prefs, changed).models.firstOrNull { it.step == step } }.distinctBy { it?.id }
            val one = picked.singleOrNull()
            view.findViewById<MaterialButton>(ids.first).text = if (picked.size > 1) activity.getString(R.string.upscale_each_own)
            else ModelText.choice(activity, one, one != null && store.installed(one), one?.let { states[it.id] })
            val shown = !prefs.keepSimple || picked.any { it != null } || books.any { !AdvancedSettings.aiStep(step, it.kind) }
            for (id in listOf(ids.first, ids.second)) view.findViewById<View>(id).visibility = if (shown) View.VISIBLE else View.GONE
        }
        val neural = ahead().map { it.chain(prefs, changed) }.any { c -> (c.models + c.alternates).any { it.neural } }
        view.findViewById<TextView>(R.id.dialog_message).setText(if (neural) R.string.upscale_warning_neural else R.string.upscale_warning)
        view.findViewById<AiLoadBar>(R.id.ai_load_bar).pageMs = chains().maxOfOrNull { AiLoad.pageMs(it.models, times::alone) } ?: 0
    }

    /** Opens [step]'s picker: what is picked runs for every book, this time alone; nothing is downloaded yet. */
    private fun pick(step: AiStep) {
        val current = books.map { it.chain(prefs, changed).models.firstOrNull { m -> m.step == step }?.id }.distinct().singleOrNull()
        var picking: AlertDialog? = null
        val picker = ModelPicker.of(activity, step, prefs.keepSimple, current, pageMs = times::alone) { id, done ->
            if (done) picking?.dismiss()
            changed[step] = Models.byId(id)?.id
            syncModels()
            tell()
        }
        picking = AlertDialog.Builder(activity)
            .setTitle(ModelText.step(activity, step))
            .setView(picker.view)
            .setNegativeButton(R.string.close, null)
            .setOnDismissListener { picker.flush() }
            .show()
    }

    /** Works out anew what to expect and shows it; [forecast] holds it then. */
    private fun tell() {
        telling?.cancel()
        forecast = null
        val chains = chains()
        val ready = ahead().isNotEmpty() && books.indices.all { books[it].done || chains[it].enlarges }
        val button = dialog.getButton(DialogInterface.BUTTON_POSITIVE)
        button.isEnabled = ready
        if (!ready) {
            line(R.id.convert_estimate, null)
            line(R.id.upscale_size, null)
            return line(R.id.upscale_kept, activity.getString(if (ahead().isEmpty()) R.string.rebuild_why_upscaled else R.string.upscale_no_model))
        }
        val now = books
        val q = quality.value.toInt()
        val e = effort.value.toInt()
        val skip = skipHidden.isChecked
        telling = activity.lifecycleScope.launch {
            val f = withContext(AppDispatchers.io) { jobs.upscales.forecast(now, chains, q, e, skip) }
            forecast = f
            if (f.pages > 0) {
                val seconds = f.seconds.sum()
                line(R.id.convert_estimate, TimeText.takes(activity, seconds, seconds * ConvertRates.slowdown(FileWork.Kind.UPSCALE)))
            } else {
                line(R.id.convert_estimate, activity.getString(R.string.takes_estimating).takeIf { !f.complete })
            }
            line(R.id.upscale_size, f.after?.let { activity.getString(R.string.upscale_size, FileUtils.formatSize(activity, it), FileUtils.formatSize(activity, f.before)) })
            line(R.id.upscale_kept, keptText(f, chains))
            button.isEnabled = !f.complete || f.kept < f.pages
        }
    }

    /** How many pages stay as they are, and what would enlarge more; that they are being checked until all are read. */
    private fun keptText(f: UpscaleForecast, chains: List<UpscaleChain>): String? = when {
        !f.complete -> activity.getString(R.string.upscale_checking)
        f.kept == 0 && f.pages > 0 -> null
        else -> listOfNotNull(
            if (f.pages == 0) activity.getString(R.string.upscaled_nothing)
            else activity.resources.getQuantityString(R.plurals.upscale_kept, f.kept, f.kept, f.pages),
            activity.getString(R.string.upscale_kept_fallback).takeIf { f.tooLarge && chains.any { it.over == Oversize.Skip } }
        ).joinToString("\n")
    }

    private fun line(id: Int, text: String?) {
        val line = view.findViewById<TextView>(id)
        if (line.text.toString() != text.orEmpty()) line.text = text
        line.visibility = if (text == null) View.GONE else View.VISIBLE
    }

    /** Asks for the models not there, then hands over what was chosen once each is there or on its way. */
    private fun confirm() {
        val chains = chains()
        // Before the pages are known, whatever they may need.
        val needs = forecast?.needs ?: books.indices.filterNot { books[it].done }.flatMap { chains[it].models + chains[it].alternates }
        val missing = needs.filter { !store.installed(it) }.filterIsInstance<FileSet>().distinctBy { it.id }
        val choice = Choice(
            FileJobs.Upscale(books.indices.associate { books[it].path to chains[it] }, quality.value.toInt(), effort.value.toInt(), books),
            inPlace.isChecked, skipHidden.isChecked && books.any { !it.folder }, null
        )
        fun go() {
            val waits = missing.firstOrNull { !store.installed(it) && ModelDownloads.job(it.id) == null }
            if (waits != null) {
                val why = (ModelDownloads.state.value.states[waits.id] as? DownloadState.Failed)?.failure
                val text = why?.takeIf { it != DownloadFailure.UNCONFIRMED }?.let { ModelText.failure(activity, it) } ?: activity.getString(R.string.upscale_model_missing)
                return Toast.makeText(activity, activity.getString(R.string.upscale_not_started, text.asSentence(activity)), Toast.LENGTH_LONG).show()
            }
            prefs.upscaleQuality = choice.with.quality
            prefs.upscaleEffort = choice.with.effort
            val embedding = embed.confirmed()
            dialog.dismiss()
            confirmed(Choice(choice.with, choice.inPlace, choice.skipHidden, embedding))
        }
        if (!DownloadAsk.start(activity, prefs, store, missing, answered = ::go)) go()
    }

    private companion object {
        /** Each step's button and label. */
        val STEPS = linkedMapOf(
            AiStep.ARTIFACTS to (R.id.upscale_artifacts to R.id.upscale_artifacts_label),
            AiStep.DESCREEN to (R.id.upscale_descreen to R.id.upscale_descreen_label),
            AiStep.UPSCALE to (R.id.upscale_upscale to R.id.upscale_upscale_label)
        )

        const val TELL_NANOS = 1_000_000_000L
    }
}
