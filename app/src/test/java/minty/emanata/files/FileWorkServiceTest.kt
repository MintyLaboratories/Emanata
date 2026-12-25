package minty.emanata.files

import android.app.Application
import android.content.Intent
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import minty.emanata.testing.awaitUntil
import minty.emanata.testing.idleUntil
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowPowerManager
import java.util.concurrent.Semaphore

/** The service that keeps file operations running in the background: notification, wake lock, Cancel, stopping. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FileWorkServiceTest {

    private lateinit var context: Application

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        FileWork.reset()
    }

    @After
    fun tearDown() {
        FileWork.reset()
    }

    @Test
    fun startingAnOperationStartsTheServiceWhichHoldsTheDeviceAwakeUntilItEnds() {
        val started = ArrayList<Unit>()
        val before = FileWork.onStart
        FileWork.onStart = { started += Unit }
        val go = Semaphore(0)
        try {
            FileWork.start(FileWork.Kind.COPY, "big.cbz") { p ->
                p.report(1, 4)
                go.acquire()
                FileWork.Outcome.Done(null)
            }
        } finally {
            FileWork.onStart = before
        }
        assertEquals(1, started.size)

        val controller = Robolectric.buildService(FileWorkService::class.java, Intent(context, FileWorkService::class.java)).create().startCommand(0, 1)
        val service = controller.get()
        // The operation holds until go: starting the service put it in the foreground and took the wake lock.
        shadowOf(Looper.getMainLooper()).idle()
        assertNotNull(shadowOf(service).lastForegroundNotification)
        val lock = ShadowPowerManager.getLatestWakeLock()
        assertTrue(lock.isHeld)
        assertFalse(shadowOf(service).isStoppedBySelf)

        go.release()
        idleUntil("the service to stop itself") { shadowOf(service).isStoppedBySelf }
        assertFalse(lock.isHeld)
        assertTrue(shadowOf(service).isForegroundStopped)
    }

    @Test
    fun aPauseThatEndsByItselfKeepsTheDeviceAwakeHoweverLongAndOthersLetItSleep() {
        val service = Robolectric.buildService(FileWorkService::class.java, Intent(context, FileWorkService::class.java)).create()
        val notifications = shadowOf(context.getSystemService(android.app.NotificationManager::class.java))
        fun text() = notifications.allNotifications.lastOrNull()?.extras?.getString(android.app.Notification.EXTRA_TEXT)
        val pauses = java.util.concurrent.LinkedBlockingQueue<java.util.Optional<FileWork.Pause>>()
        val id = FileWork.start(FileWork.Kind.COMPACT, "big.cbz") { p ->
            while (true) p.paused(pauses.take().orElse(null) ?: break)
            p.paused(null)
            pauses.take()
            FileWork.Outcome.Done(null)
        }
        service.startCommand(0, 1)
        fun pause(why: FileWork.Pause?) {
            pauses.put(java.util.Optional.ofNullable(why))
            idleUntil("the pause told") { FileWork.operations.value.first { it.id == id }.let { it.running && it.paused == why } }
            // The service hears it on the main thread, maybe a little later.
            idleUntil("the pause shown") { text() == FileWorkService.textOf(context, FileWork.operations.value.first { it.id == id }, 0) }
        }
        fun acquired() = ShadowPowerManager.getLatestWakeLock().let { shadowOf(it).timesHeld }

        pause(FileWork.Pause.HEAT)
        assertTrue(text(), text()!!.endsWith("Paused until the device cools down"))
        assertTrue(ShadowPowerManager.getLatestWakeLock().isHeld)
        // Longer than the lock lasts without progress: taken anew meanwhile.
        val before = acquired()
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(3 * FileWorkService.WAKE_MS))
        assertTrue("taken anew", acquired() >= before + 5)
        assertTrue(ShadowPowerManager.getLatestWakeLock().isHeld)

        // The reader's last AI page ends it, with the screen perhaps off by then.
        pause(FileWork.Pause.READER)
        assertTrue(ShadowPowerManager.getLatestWakeLock().isHeld)
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(3 * FileWorkService.WAKE_MS))
        assertTrue(ShadowPowerManager.getLatestWakeLock().isHeld)

        pause(FileWork.Pause.BOOK_OPEN)
        assertFalse(ShadowPowerManager.getLatestWakeLock().isHeld)
        pause(FileWork.Pause.SAVER)
        assertTrue(text(), text()!!.endsWith("Paused while battery saver is on"))
        assertFalse(ShadowPowerManager.getLatestWakeLock().isHeld)
        val asleep = acquired()
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(FileWorkService.WAKE_MS))
        assertEquals("left alone", asleep, acquired())

        pause(null)
        assertEquals("big.cbz", text())
        assertTrue("awake for the work", ShadowPowerManager.getLatestWakeLock().isHeld)
        pauses.put(java.util.Optional.empty())
        idleUntil("the service to stop itself") { shadowOf(service.get()).isStoppedBySelf }
        assertFalse(ShadowPowerManager.getLatestWakeLock().isHeld)
    }

    @Test
    fun aLockScreenHidingPrivateContentShowsWhatRunsWithoutTheName() {
        val go = Semaphore(0)
        FileWork.start(FileWork.Kind.COMPACT, "big.cbz") { p ->
            p.report(1, 4)
            p.paused(FileWork.Pause.HEAT)
            go.acquire()
            FileWork.Outcome.Done(null)
        }
        awaitUntil("it pauses") { FileWork.operations.value.single().paused != null }
        val service = Robolectric.buildService(FileWorkService::class.java, Intent(context, FileWorkService::class.java)).create().startCommand(0, 1).get()
        val shown = shadowOf(service).lastForegroundNotification
        assertEquals(android.app.Notification.VISIBILITY_PRIVATE, shown.visibility)
        assertTrue("big.cbz" in shown.extras.getString(android.app.Notification.EXTRA_TEXT)!!)
        val public = shown.publicVersion.extras
        assertEquals("Compacting", public.getString(android.app.Notification.EXTRA_TITLE))
        assertEquals("Paused until the device cools down", public.getString(android.app.Notification.EXTRA_TEXT))
        assertEquals(shown.extras.getInt(android.app.Notification.EXTRA_PROGRESS), public.getInt(android.app.Notification.EXTRA_PROGRESS))
        assertFalse(public.keySet().any { "big.cbz" in public.get(it).toString() })
        go.release()
        idleUntil("the service to stop itself") { shadowOf(service).isStoppedBySelf }
    }

    @Test
    fun oneItemAloneOffersCancelWhereItMayTakeLong() {
        for ((kind, offered) in listOf(FileWork.Kind.EMBED to true, FileWork.Kind.RENAME to false)) {
            FileWork.reset()
            val go = Semaphore(0)
            FileWork.start(kind, "big.cbz") {
                go.acquire()
                FileWork.Outcome.Done(null)
            }
            awaitUntil("it runs") { FileWork.operations.value.single().running }
            val service = Robolectric.buildService(FileWorkService::class.java, Intent(context, FileWorkService::class.java)).create().startCommand(0, 1).get()
            val actions = shadowOf(service).lastForegroundNotification.actions.orEmpty().map { it.title.toString() }
            assertEquals("$kind", if (offered) listOf("Cancel") else emptyList<String>(), actions)
            go.release()
            idleUntil("the service to stop itself") { shadowOf(service).isStoppedBySelf }
        }
    }

    @Test
    fun aPageThatTakesLongIsUpscaledWithTheDeviceAwake() {
        fun heldAfter(kind: FileWork.Kind, ms: Long): Boolean {
            FileWork.reset()
            val go = Semaphore(0)
            FileWork.start(kind, "big.cbz") { p ->
                p.report(1, 4)
                go.acquire()
                FileWork.Outcome.Done(null)
            }
            awaitUntil("its progress") { FileWork.current?.total == 4L }
            val service = Robolectric.buildService(FileWorkService::class.java, Intent(context, FileWorkService::class.java)).create().startCommand(0, 1).get()
            shadowOf(Looper.getMainLooper()).idle()
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(ms))
            val held = ShadowPowerManager.getLatestWakeLock().isHeld
            go.release()
            idleUntil("the service to stop itself") { shadowOf(service).isStoppedBySelf }
            return held
        }
        assertTrue("nothing told until it is done", heldAfter(FileWork.Kind.UPSCALE, minty.emanata.ai.ReaderAi.WHOLE_PAGE_MS))
        assertFalse("stalled", heldAfter(FileWork.Kind.UPSCALE, FileWorkService.PAGE_WAKE_MS + 1_000))
        assertFalse(heldAfter(FileWork.Kind.COMPACT, FileWorkService.WAKE_MS + 1_000))
    }

    /** What Cancel in the notification of [service] sends. */
    private fun cancelOf(service: FileWorkService): Intent = shadowOf(shadowOf(service).lastForegroundNotification.actions.single().actionIntent).savedIntent

    @Test
    fun cancelTappedAsTheNextOperationStartsLeavesThatAlone() {
        val go = Semaphore(0)
        FileWork.start(FileWork.Kind.COPY, "one.cbz") {
            go.acquire()
            FileWork.Outcome.Done(null)
        }
        val next = FileWork.start(FileWork.Kind.COPY, "two.cbz") { p ->
            go.acquire()
            if (p.alive) FileWork.Outcome.Done(null) else throw java.util.concurrent.CancellationException()
        }
        awaitUntil("the first") { FileWork.current?.name == "one.cbz" }
        val controller = Robolectric.buildService(FileWorkService::class.java, Intent(context, FileWorkService::class.java)).create().startCommand(0, 1)
        val cancel = cancelOf(controller.get())
        go.release()
        awaitUntil("the second") { FileWork.current?.id == next }
        controller.withIntent(cancel).startCommand(0, 2)
        go.release()
        awaitUntil("both ended") { !FileWork.busy }
        assertEquals(FileWork.Outcome.Done(null), FileWork.operations.value.last().outcome)
    }

    @Test
    fun cancelFromTheNotificationCancelsTheOperation() {
        FileWork.start(FileWork.Kind.COPY, "big.cbz") { p ->
            awaitUntil("the cancel") { !p.alive }
            throw java.util.concurrent.CancellationException()
        }
        val controller = Robolectric.buildService(FileWorkService::class.java, Intent(context, FileWorkService::class.java)).create().startCommand(0, 1)
        controller.withIntent(cancelOf(controller.get())).startCommand(0, 2)
        idleUntil("the operation to end") { FileWork.operations.value.firstOrNull()?.outcome != null }
        assertEquals(FileWork.Outcome.Canceled(), FileWork.operations.value.firstOrNull()?.outcome)
    }

    @Test
    fun aServiceStartedAfterTheOperationEndedStopsAtOnce() {
        val service = Robolectric.buildService(FileWorkService::class.java, Intent(context, FileWorkService::class.java)).create().startCommand(0, 1).get()
        assertTrue(shadowOf(service).isStoppedBySelf)
    }

    /** Android ends an app that stops a service whose newest start is still to be answered: it is told which start was. */
    @Test
    fun itStopsOnlyForTheStartsItHeardOf() {
        val go = Semaphore(0)
        FileWork.start(FileWork.Kind.COPY, "big.cbz") {
            go.acquire()
            FileWork.Outcome.Done(null)
        }
        val controller = Robolectric.buildService(FileWorkService::class.java, Intent(context, FileWorkService::class.java)).create().startCommand(0, 1)
        controller.withIntent(Intent(context, FileWorkService::class.java)).startCommand(0, 7)
        go.release()
        idleUntil("the service to stop itself") { shadowOf(controller.get()).isStoppedBySelf }
        assertEquals(7, shadowOf(controller.get()).stopSelfId)
    }

    @Test
    fun tappingTheNotificationReturnsToTheLibraryOpen() {
        val go = Semaphore(0)
        FileWork.start(FileWork.Kind.COPY, "big.cbz") {
            go.acquire()
            FileWork.Outcome.Done(null)
        }
        val service = Robolectric.buildService(FileWorkService::class.java, Intent(context, FileWorkService::class.java)).create().startCommand(0, 1).get()
        shadowOf(Looper.getMainLooper()).idle()
        assertReturnsToTheLibrary(shadowOf(service).lastForegroundNotification!!)
        go.release()
        idleUntil("the service to stop itself") { shadowOf(service).isStoppedBySelf }
    }

    @Test
    fun whatChangesRightAfterAnUpdateShowsOnceItsTimeComes() {
        val notifications = shadowOf(context.getSystemService(android.app.NotificationManager::class.java))
        fun shown() = notifications.allNotifications.last().extras
        val next = Semaphore(0)
        val go = Semaphore(0)
        FileWork.start(FileWork.Kind.MOVE, "one.cbz", count = 2) { p ->
            p.item("one.cbz", 0, 2)
            next.acquire()
            // Tells nothing more until it is done, as a rename or a server's own copy.
            p.item("two.cbz", 1, 2)
            go.acquire()
            FileWork.Outcome.Done(null)
        }
        val waiting = FileWork.start(FileWork.Kind.DELETE, "three.cbz") { FileWork.Outcome.Done(null) }
        awaitUntil("the first item") { FileWork.current?.count == 2 }
        val before = FileWork.clock
        val now = FileWork.clock()
        FileWork.clock = { now }
        try {
            val service = Robolectric.buildService(FileWorkService::class.java, Intent(context, FileWorkService::class.java)).create().startCommand(0, 1).get()
            shadowOf(Looper.getMainLooper()).idle()
            assertNotNull(shown().getCharSequence(android.app.Notification.EXTRA_SUB_TEXT))
            next.release()
            awaitUntil("the second item") { FileWork.current?.name == "two.cbz" }
            FileWork.cancel(waiting)
            FileWork.acknowledge(waiting)
            shadowOf(Looper.getMainLooper()).idle()
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(2))
            assertEquals("two.cbz (2 of 2)", shown().getString(android.app.Notification.EXTRA_TEXT))
            assertEquals(null, shown().getCharSequence(android.app.Notification.EXTRA_SUB_TEXT))
            go.release()
            idleUntil("the service to stop itself") { shadowOf(service).isStoppedBySelf }
        } finally {
            FileWork.clock = before
            next.release()
            go.release()
        }
    }
}
