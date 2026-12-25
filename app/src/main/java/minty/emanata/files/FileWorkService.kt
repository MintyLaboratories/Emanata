package minty.emanata.files

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import minty.emanata.R
import minty.emanata.ai.ReaderAi
import minty.emanata.ui.ListActivity
import minty.emanata.ui.TimeText
import minty.emanata.util.Locales

/**
 * Keeps the app running while file operations wait or run ([FileWork]), so a copy goes on
 * with the app in the background or the screen off: a foreground service (data sync)
 * showing the progress of the one under way, its time left when known, and how many wait,
 * with Cancel while canceling can stop it, and a partial wake lock that lapses after
 * [WAKE_MS] without progress, or [PAGE_WAKE_MS] while pages are upscaled. An operation waiting by itself says why in place of its time
 * left, and keeps the device awake or lets it sleep ([FileWork.Pause.awake]). Stops as the last one ends.
 */
class FileWorkService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var watching: Job? = null
    private var wake: PowerManager.WakeLock? = null

    /** The last start heard of: one asked for since is not stopped, as it must be answered in the foreground. */
    private var started = 0

    /** When the notification was last updated, by [FileWork.clock], and the operation it showed. */
    private var shownAt = 0L
    private var shownId: Long? = null
    private var shownPause: FileWork.Pause? = null

    /** Shows what changed too soon after the last update, once its time comes. */
    private var late: Job? = null

    /** Keeps the device awake through a wait that reports nothing ([FileWork.Pause.awake]). */
    private var awake: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        started = startId
        if (intent?.action == ACTION_CANCEL) {
            FileWork.cancel(intent.getLongExtra(EXTRA_ID, 0))
            return START_NOT_STICKY
        }
        val operations = FileWork.operations.value
        // Started as a foreground service: in the foreground at once, even to stop.
        try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification(operations), TYPE)
        } catch (e: IllegalStateException) {
            // Refused (the app went to the background first): the operations run unkept.
            stopSelf(started)
            return START_NOT_STICKY
        }
        if (operations.none { it.outcome == null }) {
            finish()
            return START_NOT_STICKY
        }
        hold(operations)
        if (watching == null) watching = scope.launch { FileWork.operations.collect(::follow) }
        return START_NOT_STICKY
    }

    private fun follow(operations: List<FileWork.Status>) {
        if (operations.none { it.outcome == null }) return finish()
        hold(operations)
        val now = FileWork.clock()
        val running = operations.firstOrNull { it.running }
        // Another operation starting shows at once, as does one pausing or going on.
        if (now - shownAt < UPDATE_MS && running?.id == shownId && running?.paused == shownPause) {
            if (late == null) late = scope.launch {
                delay(UPDATE_MS - (now - shownAt))
                show(FileWork.operations.value)
            }
            return
        }
        show(operations)
    }

    private fun show(operations: List<FileWork.Status>) {
        late?.cancel()
        late = null
        if (operations.none { it.outcome == null }) return
        val running = operations.firstOrNull { it.running }
        shownAt = FileWork.clock()
        shownId = running?.id
        shownPause = running?.paused
        getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, notification(operations))
    }

    /** Keeps the device awake for [WAKE_MS] more ([PAGE_WAKE_MS] for Upscale), or all through a pause that asks for it; lets it sleep in any other. */
    private fun hold(operations: List<FileWork.Status>) {
        val running = operations.firstOrNull { it.running }
        val pause = running?.paused
        if (pause?.awake != true) {
            awake?.cancel()
            awake = null
        } else if (awake == null) {
            awake = scope.launch {
                while (true) {
                    delay(WAKE_MS / 2)
                    hold()
                }
            }
        }
        if (pause == null || pause.awake) hold(if (running?.kind == FileWork.Kind.UPSCALE) PAGE_WAKE_MS else WAKE_MS) else wake?.takeIf { it.isHeld }?.release()
    }

    private fun hold(ms: Long = WAKE_MS) {
        val lock = wake ?: getSystemService(PowerManager::class.java)
            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_TAG)
            ?.apply { setReferenceCounted(false) }
            ?.also { wake = it }
        lock?.acquire(ms)
    }

    private fun finish() {
        watching?.cancel()
        watching = null
        late?.cancel()
        late = null
        awake?.cancel()
        awake = null
        wake?.takeIf { it.isHeld }?.release()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf(started)
    }

    /** Android 15+ ends a data sync service after 6 hours a day: the operation goes on, unkept. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        finish()
    }

    override fun onDestroy() {
        scope.cancel()
        wake?.takeIf { it.isHeld }?.release()
        super.onDestroy()
    }

    /** The notification for the operation under way among [operations], saying how many more wait. */
    private fun notification(operations: List<FileWork.Status>): Notification {
        val status = operations.firstOrNull { it.running } ?: operations.firstOrNull { it.waiting }
        val more = operations.count { it.waiting && it.id != status?.id }
        val text = Locales.localized(this)
        val now = FileWork.clock()
        val fraction = status?.fraction
        fun showing(line: String?) = builder(this, text, status?.kind)
            .setContentTitle(text.getString(titleOf(status?.kind)))
            .setContentText(line)
            .setSubText(if (more > 0) text.resources.getQuantityString(R.plurals.file_more_waiting, more, more) else null)
            .setProgress(if (fraction != null) PROGRESS_STEPS else 0, ((fraction ?: 0f) * PROGRESS_STEPS).toInt(), fraction == null)
        val builder = showing(status?.let { textOf(text, it, now) })
            // Without the item's name, for a lock screen that hides private content.
            .setPublicVersion(showing(status?.let { leftOf(text, it, now) }).build())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_DEFERRED)
        val lasting = status?.kind in LONG_KINDS
        // Several items stop between two.
        if ((lasting || (status?.count ?: 1) > 1) && status?.stoppable == true && status.running) {
            val cancel = PendingIntent.getService(
                // One of its own: tapped just as the next operation starts, it still means this one.
                this, status.id.toInt(), Intent(this, FileWorkService::class.java).setAction(ACTION_CANCEL).putExtra(EXTRA_ID, status.id),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            builder.addAction(0, text.getString(R.string.cancel), cancel)
        }
        return builder.build()
    }

    companion object {
        /** What an operation of [kind] is doing, as a title: "Copying". */
        fun titleOf(kind: FileWork.Kind?): Int = when (kind) {
            FileWork.Kind.MOVE -> R.string.file_moving
            FileWork.Kind.DELETE -> R.string.file_deleting
            FileWork.Kind.RENAME -> R.string.file_renaming
            FileWork.Kind.COMPACT -> R.string.file_compacting
            FileWork.Kind.COMPATIBLE -> R.string.file_making_compatible
            FileWork.Kind.PACK -> R.string.file_packing
            FileWork.Kind.REPACK -> R.string.file_repacking
            FileWork.Kind.EMBED -> R.string.file_embedding
            FileWork.Kind.UPSCALE -> R.string.file_upscaling
            else -> R.string.file_copying
        }

        /** What [status] does: "Copying 3 items into Comics". */
        fun whatOf(context: Context, status: FileWork.Status): String {
            val res = context.resources
            val count = status.count
            fun moved(plain: Int, into: Int) =
                status.into?.let { res.getQuantityString(into, count, count, it) } ?: res.getQuantityString(plain, count, count)
            return when (status.kind) {
                FileWork.Kind.COPY -> moved(R.plurals.op_copying, R.plurals.op_copying_into)
                FileWork.Kind.MOVE -> moved(R.plurals.op_moving, R.plurals.op_moving_into)
                FileWork.Kind.DELETE -> res.getQuantityString(R.plurals.op_deleting, count, count)
                FileWork.Kind.RENAME -> context.getString(R.string.op_renaming, status.name)
                FileWork.Kind.COMPACT -> res.getQuantityString(R.plurals.op_compacting, count, count)
                FileWork.Kind.COMPATIBLE -> res.getQuantityString(R.plurals.op_making_compatible, count, count)
                FileWork.Kind.PACK -> res.getQuantityString(R.plurals.op_packing, count, count)
                FileWork.Kind.REPACK -> res.getQuantityString(R.plurals.op_repacking, count, count)
                FileWork.Kind.EMBED -> res.getQuantityString(R.plurals.op_embedding, count, count)
                FileWork.Kind.UPSCALE -> res.getQuantityString(R.plurals.op_upscaling, count, count)
            }
        }

        /** The notification's icon for an operation of [kind]. */
        private fun iconOf(kind: FileWork.Kind?): Int = when (kind) {
            FileWork.Kind.MOVE -> R.drawable.ic_drive_file_move
            FileWork.Kind.COMPACT -> R.drawable.ic_compress
            FileWork.Kind.COMPATIBLE -> R.drawable.ic_unfold_more
            FileWork.Kind.PACK, FileWork.Kind.REPACK -> R.drawable.ic_archive
            FileWork.Kind.EMBED -> R.drawable.ic_edit
            FileWork.Kind.UPSCALE -> R.drawable.ic_zoom_in
            else -> R.drawable.ic_content_copy
        }

        /** A silent notification about an operation of [kind], in the language of [text]; tapping it opens the library. A lock screen that hides private content shows its public version. */
        private fun builder(context: Context, text: Context, kind: FileWork.Kind?): NotificationCompat.Builder {
            // Made again each time: only its name changes, to the app's language.
            context.getSystemService(NotificationManager::class.java)
                ?.createNotificationChannel(NotificationChannel(CHANNEL, text.getString(R.string.file_work_channel), NotificationManager.IMPORTANCE_LOW))
            val open = PendingIntent.getActivity(
                context, 0, ListActivity.returning(context),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            return NotificationCompat.Builder(context, CHANNEL).setSmallIcon(iconOf(kind)).setContentIntent(open).setSilent(true)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
        }

        /** Shows under [tag] what an operation of [kind] came to, until dismissed, tapped or let go ([hideEnded]): [title] and [line], and all of it, [whole], once opened up; where private content is hidden, only that one ended. */
        fun showEnded(context: Context, tag: String, kind: FileWork.Kind, title: String, line: String, whole: String) {
            val text = Locales.localized(context)
            val notification = builder(context, text, kind)
                .setContentTitle(title)
                .setContentText(line)
                .setStyle(NotificationCompat.BigTextStyle().bigText(whole))
                .setAutoCancel(true)
                .setCategory(NotificationCompat.CATEGORY_STATUS)
                .setPublicVersion(
                    builder(context, text, kind).setContentTitle(text.getString(R.string.file_work_channel)).setContentText(text.getString(R.string.file_work_ended)).build()
                )
                .build()
            context.getSystemService(NotificationManager::class.java)?.notify(tag, ENDED_ID, notification)
        }

        /** Takes down what [showEnded] shows under [tag]. */
        fun hideEnded(context: Context, tag: String) {
            context.getSystemService(NotificationManager::class.java)?.cancel(tag, ENDED_ID)
        }

        /** Operations that take a while even for one item: Cancel shows for them alone too. */
        private val LONG_KINDS = setOf(
            FileWork.Kind.COPY, FileWork.Kind.MOVE, FileWork.Kind.COMPACT, FileWork.Kind.COMPATIBLE, FileWork.Kind.PACK, FileWork.Kind.REPACK, FileWork.Kind.EMBED,
            FileWork.Kind.UPSCALE
        )

        private const val CHANNEL = "file_work"
        private const val NOTIFICATION_ID = 7301
        private const val ENDED_ID = 7302
        private const val ACTION_CANCEL = "cancel"
        private const val EXTRA_ID = "id"
        private const val WAKE_TAG = "emanata:file-work"

        /** How long the device stays awake after the last progress: a stalled operation lets it sleep. */
        const val WAKE_MS = 10 * 60_000L

        /** The same for Upscale, which tells of a page only once it is finished: the longest its models may take on one, and the encoder. */
        const val PAGE_WAKE_MS = ReaderAi.WHOLE_PAGE_MS + WAKE_MS

        /** How often the notification shows progress. */
        private const val UPDATE_MS = 1_000L
        private const val PROGRESS_STEPS = 1000

        private val TYPE = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0

        /** What [status] works on: the item's name, and which of how many when there are several. */
        fun nameOf(context: Context, status: FileWork.Status): String =
            if (status.count > 1) context.getString(R.string.file_item_of, status.name, status.index + 1, status.count) else status.name

        /** The notification's text for [status] at [now] (by [FileWork.clock]): what it works on ([nameOf]), then its time left when known, or why it waits. */
        fun textOf(context: Context, status: FileWork.Status, now: Long): String {
            val name = nameOf(context, status)
            return context.getString(R.string.op_with_left, name, leftOf(context, status, now) ?: return name)
        }

        /** The time left of [status] at [now] as shown, or why it waits by itself; null when neither tells. */
        fun leftOf(context: Context, status: FileWork.Status, now: Long): String? =
            status.paused?.let { context.getString(textOf(it)) } ?: status.secondsLeft(now)?.let { TimeText.left(context, it) }

        private fun textOf(pause: FileWork.Pause): Int = when (pause) {
            FileWork.Pause.HEAT -> R.string.op_paused_heat
            FileWork.Pause.SAVER -> R.string.op_paused_saver
            FileWork.Pause.READER -> R.string.op_paused_reader
            FileWork.Pause.BOOK_OPEN -> R.string.op_paused_book
            FileWork.Pause.MODEL -> R.string.op_paused_model
            FileWork.Pause.MEMORY -> R.string.op_paused_memory
            FileWork.Pause.CALIBRATION -> R.string.op_paused_calibration
        }

        /** Starts the service for the operation just queued; ignored where Android refuses it. */
        fun start(context: Context) {
            runCatching { ContextCompat.startForegroundService(context, Intent(context, FileWorkService::class.java)) }
        }
    }
}
