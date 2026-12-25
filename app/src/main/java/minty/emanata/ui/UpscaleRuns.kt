package minty.emanata.ui

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import minty.emanata.ai.FileSet
import minty.emanata.ai.ModelDownloads
import minty.emanata.ai.ModelStore
import minty.emanata.ai.Models
import minty.emanata.ai.UpscaleChain
import minty.emanata.compact.UpscaleStopped
import minty.emanata.files.FileWork
import minty.emanata.files.Node
import minty.emanata.files.UpscaleJournal
import java.io.File
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Future

/**
 * Queues Upscale runs ([FileJobs.upscale]), each kept until it ends or is canceled
 * ([UpscaleJournal]), and those the app was stopped in the middle of again when it opens next.
 */
internal object UpscaleRuns {
    /** Runs the app may be stopped in, one after another without a page finished between, before it is not started by itself again. */
    const val MAX_TRIES = 3

    /** Queues upscaling the books at [paths] and the folders of loose images [folders] names, as they are now, through [jobs]. */
    fun start(jobs: FileJobs, paths: List<String>, upscale: FileJobs.Upscale, inPlace: Boolean, skipHidden: Boolean, embed: FileJobs.Embed?, folders: List<FileJobs.PackPlan>) {
        if (paths.isEmpty() && folders.isEmpty()) return
        val chosen = jobs.look(paths)
        val chosenFolders = jobs.look(folders.map { it.folder })
        val kept = jobs.upscales.journal.begin()
        // Beside the queue, once what is there is looked up.
        val keeping = CompletableFuture.runAsync({
            fun item(path: String, was: Result<Node?>, folder: UpscaleJournal.Folder? = null) =
                (upscale.chains[path] ?: UpscaleChain(emptyList())).let { UpscaleJournal.Item(path, was.getOrNull(), it.ids, it.overId, folder) }
            val books = paths.zip(chosen.get()) { path, was -> item(path, was) }
            val dirs = folders.zip(chosenFolders.get()) { f, was -> item(f.folder, was, UpscaleJournal.Folder(f.name, f.unusual, f.unusualToo, f.keepFolder)) }
            val downloads = upscale.chains.values.flatMap { it.models + it.alternates }.map { it.id }.distinct().filter { ModelDownloads.job(it) != null }
            kept.keep(UpscaleJournal.Run(books + dirs, upscale.quality, upscale.effort, inPlace, skipHidden, embed?.reviewed, downloads))
        }, FileJobs.Looks.executor)
        val dirPaths = folders.map { it.folder }
        queue(kept, paths + dirPaths, jobs.staying(paths, inPlace) + dirPaths) { p ->
            // What the run does is told of what is kept of it.
            runCatching { keeping.get() }
            kept.starts()
            jobs.upscale(paths, upscale, inPlace, skipHidden, chosen, p, embed, folders, chosenFolders, kept)
        }
    }

    /**
     * Queues the runs the app was stopped in the middle of, as they were asked for, for what
     * they had not done: finished pages are found again, a book changed or gone since is left
     * out and said, and models still downloading then are downloaded on. A folder whose book was
     * just put in place is done with first ([FileJobs.finishFolder]), and one that stays told of. One the app was
     * stopped in [MAX_TRIES] times without finishing a page is only told of. Blocking.
     */
    fun resume(context: Context, jobs: FileJobs) {
        val left = jobs.upscales.journal.left().ifEmpty { return }
        // Their books' data first, where a new file just took its place.
        jobs.recover()
        for (l in left) {
            val (made, items) = l.run.items.partition(jobs::upscaledAt)
            for (item in made) {
                finish(jobs, item)
                l.job.done(item.path)
            }
            if (items.isEmpty()) {
                l.job.end()
                continue
            }
            val (books, dirs) = items.partition { it.folder == null }
            val originals = jobs.staying(books.map { it.path }, l.run.inPlace) + dirs.map { it.path }
            if (l.tries >= MAX_TRIES) {
                queue(l.job, items.map { it.path }, originals) {
                    FileJobs.WaitingDeletes.left(originals)
                    FileWork.Outcome.Failed(UpscaleStopped(UpscaleStopped.Why.APP_STOPPED), 0, items.size)
                }
                continue
            }
            val store = ModelStore.of(context)
            // Asked for and confirmed before.
            for (id in l.run.downloads) (Models.byId(id) as? FileSet)?.let { ModelDownloads.start(store, it, optional = true, confirmed = true) }
            // Left out where a model is no longer known: the pages would come out otherwise than those finished.
            val chains = items.mapNotNull { item -> UpscaleChain.of(item.models, item.over)?.let { item.path to it } }.toMap()
            val plans = dirs.map { d -> d.folder!!.let { FileJobs.PackPlan(d.path, it.name, unusual = it.unusual, unusualToo = it.unusualToo, keepFolder = it.keep) } }
            queue(l.job, items.map { it.path }, originals) { p ->
                l.job.starts()
                jobs.upscale(
                    books.map { it.path }, FileJobs.Upscale(chains, l.run.quality, l.run.effort), l.run.inPlace, l.run.skipHidden, chosen(books), p,
                    l.run.embed?.let(FileJobs::Embed), plans, chosen(dirs), l.job
                )
            }
        }
    }

    /** Finishes the folder [item] names ([FileJobs.finishFolder]); where it stays though it should have gone, an operation tells so, its book counted as made. */
    private fun finish(jobs: FileJobs, item: UpscaleJournal.Item) {
        val outcome = try {
            jobs.finishFolder(item)
        } catch (e: Exception) {
            FileWork.Outcome.Failed(e, 1, 1)
        } ?: return
        FileWork.start(FileWork.Kind.UPSCALE, File(item.path).name, paths = listOf(item.path)) { outcome }
    }

    /** What was at each of [items] when they were chosen, as [FileJobs.look] told it. */
    private fun chosen(items: List<UpscaleJournal.Item>): Future<List<Result<Node?>>> =
        CompletableFuture.completedFuture(items.map { item -> item.was?.let { Result.success(it) } ?: Result.failure(IOException("Not known")) })

    /** Queues [work] on the items at [paths], [kept] until it ends; not when an [Error] ends the app with it. Canceled before, it leaves [originals] without a new file ([FileJobs.WaitingDeletes]). */
    private fun queue(kept: UpscaleJournal.Job, paths: List<String>, originals: List<String>, work: (FileWork.Progress) -> FileWork.Outcome) {
        val asked = FileWork.nextOrder()
        fun unrun(): Int {
            kept.end()
            FileJobs.WaitingDeletes.left(originals, asked)
            return 0
        }
        FileWork.start(FileWork.Kind.UPSCALE, File(paths.first()).name, paths.size, unrun = ::unrun, canceled = kept::end, paths = paths) { p ->
            val outcome = try {
                work(p)
            } catch (e: Exception) {
                kept.end()
                throw e
            }
            kept.end()
            outcome
        }
    }

    /** Runs [go] once, when [app] first shows a screen: started for anything else, it could not keep running for long. */
    fun atFirstScreen(app: Application, go: () -> Unit) = app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
        override fun onActivityResumed(activity: Activity) {
            app.unregisterActivityLifecycleCallbacks(this)
            go()
        }

        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
        override fun onActivityStarted(activity: Activity) = Unit
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivityStopped(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) = Unit
    })
}
