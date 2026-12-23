package minty.emanata.ai

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Job
import minty.emanata.R
import minty.emanata.net.Metered
import minty.emanata.net.MeteredStart
import minty.emanata.net.NetPolicy
import minty.emanata.net.NetRules
import minty.emanata.testing.Waits
import minty.emanata.ui.ModelText
import minty.emanata.testing.awaitJob
import minty.emanata.testing.awaitUntil
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/** App-wide downloads: state while running, installed when done, a failure kept to show, deletes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ModelDownloadsTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var store: ModelStore
    private val files = HashMap<String, ByteArray>()

    /** Holds every answer until counted down. */
    private var gate = CountDownLatch(0)

    /** Requests received; the nth waits for holds[n], when there is one. */
    private val requests = AtomicInteger()
    private val holds = ArrayList<CountDownLatch>()

    /** Paths requested, in order. */
    private val paths: MutableList<String> = Collections.synchronizedList(ArrayList())

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                paths += request.path.orEmpty()
                holds.getOrNull(requests.getAndIncrement())?.await()
                gate.await()
                val data = files[request.path] ?: return MockResponse().setResponseCode(404)
                return MockResponse().setBody(Buffer().write(data))
            }
        }
        server.start()
        store = ModelStore(tmp.newFolder("models"))
        // Most cases are about other things: nothing asks for the user's OK.
        NetPolicy.rules = NetRules(askModels = false)
    }

    @After
    fun tearDown() {
        NetPolicy.rules = NetRules()
        Metered.probe = { Metered.Link(connected = true, notMetered = true, activeMetered = false) }
        Metered.forget()
        gate.countDown()
        holds.forEach { it.countDown() }
        server.shutdown()
    }

    private fun sha256(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    private fun model(id: String, missing: Boolean = false): CatalogModel {
        fun serve(name: String, n: Int): ModelFile {
            val data = Random(name.hashCode()).nextBytes(n)
            if (!missing) files["/$name"] = data
            return ModelFile(name, server.url("/$name").toString(), n.toLong(), sha256(data))
        }
        return CatalogModel(id, id, AiStep.UPSCALE, 2, ModelSource.OPENCOMIC, serve("$id.param", 100), serve("$id.bin", 50_000))
    }

    private fun waitForRequests(n: Int) = awaitUntil("request $n") { requests.get() >= n }

    /** Waits for [job], [model]'s download, then checks it installed [model] and left the state. */
    private fun assertInstalls(model: CatalogModel, job: Job?) {
        awaitJob("${model.id}'s download", job!!)
        val state = ModelDownloads.state.value
        assertTrue("installed and gone from $state", model.id !in state.states && store.installed(model))
    }

    @Test
    fun aDownloadGivenNoClientUsesTheStandIn() {
        val asked = AtomicInteger()
        ModelDownloads.client = { OkHttpClient.Builder().addInterceptor { asked.incrementAndGet(); throw IOException("refused") }.build() }
        try {
            val m = model("dl-stand-in")
            awaitJob("the stand-in's refusal", ModelDownloads.start(store, m)!!)
            assertTrue(ModelDownloads.state.value.states[m.id] is DownloadState.Failed)
            assertTrue(asked.get() > 0)
            assertEquals(0, server.requestCount)
            ModelDownloads.cancel(m.id)
        } finally {
            ModelDownloads.client = { ModelDownloader.defaultClient }
        }
    }

    @Test
    fun aDownloadRunsThenInstallsAndLeavesTheState() {
        val m = model("dl-ok")
        val generation = ModelDownloads.state.value.generation
        gate = CountDownLatch(1)
        val job = ModelDownloads.start(store, m)!!
        assertTrue(ModelDownloads.state.value.states[m.id] is DownloadState.Running)
        // Asking again while it runs starts nothing new: it hands back the job on its way.
        assertSame(job, ModelDownloads.start(store, m))
        gate.countDown()
        awaitJob("the download", job)
        val state = ModelDownloads.state.value
        assertTrue("installed and gone from $state", m.id !in state.states && state.generation > generation)
        assertTrue(store.installed(m))
        assertNull("nothing runs for a model in place", ModelDownloads.start(store, m))
    }

    @Test
    fun aFailedDownloadStaysShownUntilRetried() {
        val m = model("dl-missing", missing = true)
        awaitJob("the download", ModelDownloads.start(store, m)!!)
        assertTrue(ModelDownloads.state.value.states[m.id] is DownloadState.Failed)
        assertEquals(DownloadFailure.SERVER, (ModelDownloads.state.value.states[m.id] as DownloadState.Failed).failure)
        assertFalse(store.installed(m))
    }

    @Test
    fun anOptionalDownloadIsSkippedOnAMeteredConnectionAndAnAskedOneIsNot() {
        Metered.probe = { Metered.Link(connected = true, notMetered = false, activeMetered = true, cellular = true) }
        Metered.forget()
        val m = model("dl-metered")
        ModelDownloads.start(store, m, optional = true)
        assertEquals(DownloadState.Failed(DownloadFailure.METERED), ModelDownloads.state.value.states[m.id])
        assertEquals(0, requests.get())
        // Asked again for each page: the state stays the same object, so nobody hears a change.
        val skipped = ModelDownloads.state.value
        ModelDownloads.start(store, m, optional = true)
        assertTrue(skipped === ModelDownloads.state.value)
        // The app may try again by itself, as it may not after another failure.
        assertTrue(ModelDownloads.mayStartBySelf(ModelDownloads.state.value, m.id))
        assertFalse(ModelDownloads.mayStartBySelf(Downloads(mapOf(m.id to DownloadState.Failed(DownloadFailure.SERVER))), m.id))
        assertInstalls(m, ModelDownloads.start(store, m))
    }

    private fun metered(on: Boolean) {
        Metered.probe = { Metered.Link(connected = true, notMetered = !on, activeMetered = on, cellular = on) }
        Metered.forget()
    }

    private fun failure(m: CatalogModel) = (ModelDownloads.state.value.states[m.id] as? DownloadState.Failed)?.failure

    @Test
    fun anAskedDownloadOnAMeteredConnectionFollowsTheActionsChoice() {
        metered(true)
        // Block: never, however often asked; the app may start it by itself once allowed.
        NetPolicy.rules = NetRules(askModels = false, started = MeteredStart.BLOCK)
        val blocked = model("dl-block")
        assertNull(ModelDownloads.start(store, blocked))
        assertNull(ModelDownloads.start(store, blocked))
        assertEquals(DownloadFailure.BLOCKED, failure(blocked))
        assertTrue(ModelDownloads.mayStartBySelf(ModelDownloads.state.value, blocked.id))
        val context = ApplicationProvider.getApplicationContext<Application>()
        assertEquals(context.getString(R.string.ai_download_failed_blocked), ModelText.failure(context, DownloadFailure.BLOCKED))
        assertEquals(context.getString(R.string.ai_model_blocked, ModelNames.short(blocked)), ModelText.choice(context, blocked, false, ModelDownloads.state.value.states[blocked.id]))
        // None blocks it whatever the choice.
        NetPolicy.rules = NetRules(askModels = false, started = MeteredStart.ALLOW, meteredNone = true)
        val none = model("dl-none")
        assertNull(ModelDownloads.start(store, none))
        assertEquals(DownloadFailure.BLOCKED, failure(none))
        // Ask: one larger than the size is held; asked for again, it downloads.
        NetPolicy.rules = NetRules(askModels = false, started = MeteredStart.ASK, largeMb = 0)
        val large = model("dl-large")
        assertNull(ModelDownloads.start(store, large))
        assertEquals(DownloadFailure.LARGE, failure(large))
        assertEquals(context.getString(R.string.ai_download_failed_large), ModelText.failure(context, DownloadFailure.LARGE))
        assertEquals(context.getString(R.string.ai_model_large, ModelNames.short(large)), ModelText.choice(context, large, false, ModelDownloads.state.value.states[large.id]))
        assertEquals(0, requests.get())
        assertInstalls(large, ModelDownloads.start(store, large))
        // Ask, below the size, and Allow: at once.
        NetPolicy.rules = NetRules(askModels = false, started = MeteredStart.ASK)
        val small = model("dl-small")
        assertInstalls(small, ModelDownloads.start(store, small))
        NetPolicy.rules = NetRules(askModels = false, started = MeteredStart.ALLOW, largeMb = 0)
        val allowed = model("dl-allow")
        assertInstalls(allowed, ModelDownloads.start(store, allowed))
        // Off a metered connection, Block lets it run.
        metered(false)
        NetPolicy.rules = NetRules(askModels = false, started = MeteredStart.BLOCK)
        assertInstalls(blocked, ModelDownloads.start(store, blocked))
    }

    /** What the reader and Settings do for a chosen model: start it by themselves when the state lets them. */
    private fun bySelf(m: CatalogModel): Job? =
        if (ModelDownloads.mayStartBySelf(ModelDownloads.state.value, m.id)) ModelDownloads.start(store, m, optional = true) else null

    @Test
    fun aDownloadHeldByAnAskIsNotStartedByTheAppAndDownloadsWhenAskedAgain() {
        metered(true)
        // Limited: the app's own start would be skipped as metered.
        NetPolicy.rules = NetRules(askModels = false, started = MeteredStart.ASK, largeMb = 0)
        val limited = model("dl-held-limited")
        assertNull(ModelDownloads.start(store, limited))
        assertNull(bySelf(limited))
        assertEquals(DownloadFailure.LARGE, failure(limited))
        assertInstalls(limited, ModelDownloads.start(store, limited))
        // Full: the app's own start would run unasked.
        NetPolicy.rules = NetRules(askModels = false, metered = emptySet(), started = MeteredStart.ASK, largeMb = 0)
        val full = model("dl-held-full")
        assertNull(ModelDownloads.start(store, full))
        assertNull(bySelf(full))
        assertEquals(DownloadFailure.LARGE, failure(full))
        assertInstalls(full, ModelDownloads.start(store, full))
        // Blocked: stays blocked; off a metered connection the app starts it.
        NetPolicy.rules = NetRules(askModels = false, metered = emptySet(), started = MeteredStart.BLOCK)
        val blocked = model("dl-held-blocked")
        assertNull(ModelDownloads.start(store, blocked))
        assertNull(bySelf(blocked))
        assertEquals(DownloadFailure.BLOCKED, failure(blocked))
        metered(false)
        assertInstalls(blocked, bySelf(blocked))
    }

    @Test
    fun noneStopsARunningDownloadOnceTheConnectionTurnsMetered() {
        NetPolicy.rules = NetRules(askModels = false, meteredNone = true)
        val m = model("dl-none-running")
        val first = CountDownLatch(1)
        holds += first
        val job = ModelDownloads.start(store, m)!!
        waitForRequests(1)
        metered(true)
        first.countDown()
        awaitJob("the stopped download", job)
        assertEquals(DownloadFailure.BLOCKED, failure(m))
        assertFalse(store.installed(m))
        metered(false)
        assertInstalls(m, ModelDownloads.start(store, m))
    }

    @Test
    fun theDetectorsDownloadTellsAHoldApartAndEndsOnceInPlace() {
        val m = model("dl-detector")
        val ends = java.util.concurrent.LinkedBlockingQueue<Boolean>()
        val client = ModelDownloads.client()
        Metered.probe = { Metered.Link(connected = true, notMetered = false, activeMetered = true, cellular = true) }
        Metered.forget()
        assertFalse("held back", DetectorModel.download(store, m, optional = true, done = { ends += it }, client = client))
        assertEquals(0, requests.get())
        assertTrue("no end told for a hold", ends.isEmpty())
        Metered.probe = { Metered.Link(connected = true, notMetered = true, activeMetered = false) }
        Metered.forget()
        gate = CountDownLatch(1)
        assertTrue(DetectorModel.download(store, m, optional = true, done = { ends += it }, client = client))
        assertTrue("told only once it ends", ends.isEmpty())
        gate.countDown()
        assertEquals(true, ends.poll(Waits.LIVENESS_MS, TimeUnit.MILLISECONDS))
        assertTrue(store.installed(m))
        // In place: told at once, nothing downloaded.
        val before = requests.get()
        assertTrue(DetectorModel.download(store, m, optional = true, done = { ends += it }, client = client))
        assertEquals(true, ends.poll())
        assertEquals(before, requests.get())
    }

    @Test
    fun theDetectorsFailedDownloadEndsWithoutItsModel() {
        val m = model("dl-detector-missing", missing = true)
        val ends = java.util.concurrent.LinkedBlockingQueue<Boolean>()
        assertTrue(DetectorModel.download(store, m, optional = false, done = { ends += it }, client = ModelDownloads.client()))
        assertEquals(false, ends.poll(Waits.LIVENESS_MS, TimeUnit.MILLISECONDS))
    }

    @Test
    fun anOptionalDownloadRunsUnmetered() {
        val m = model("dl-unmetered")
        assertInstalls(m, ModelDownloads.start(store, m, optional = true))
    }

    @Test
    fun deleteStopsAndRemovesAModel() {
        val m = model("dl-delete")
        assertInstalls(m, ModelDownloads.start(store, m))
        val generation = ModelDownloads.state.value.generation
        ModelDownloads.delete(store, m)
        awaitUntil("the delete") { ModelDownloads.state.value.generation > generation }
        assertFalse(store.installed(m))
        assertFalse(store.dir(m).exists())
    }

    @Test
    fun deleteDropsAWaitingDownloadBeforeItRuns() {
        val running = model("dl-ahead")
        val waiting = model("dl-waiting")
        val first = CountDownLatch(1)
        holds += first
        ModelDownloads.start(store, running)
        waitForRequests(1)
        ModelDownloads.start(store, waiting)
        ModelDownloads.delete(store, waiting)
        assertFalse("cleared at once", waiting.id in ModelDownloads.state.value.states)
        first.countDown()
        afterQueued()
        assertTrue(store.installed(running))
        awaitUntil("the delete") { !store.dir(waiting).exists() }
        assertFalse(waiting.id in ModelDownloads.state.value.states)
        assertTrue("never asked: $paths", paths.none { it.contains(waiting.id) })
    }

    @Test
    fun deleteStopsARunningDownloadAtOnce() {
        val m = model("dl-delete-running")
        val first = CountDownLatch(1)
        holds += first
        ModelDownloads.start(store, m)
        waitForRequests(1)
        ModelDownloads.delete(store, m)
        assertFalse("cleared at once", m.id in ModelDownloads.state.value.states)
        first.countDown()
        afterQueued()
        assertFalse(m.id in ModelDownloads.state.value.states)
        awaitUntil("the delete") { !store.dir(m).exists() }
    }

    @Test
    fun aDeleteDoesNotWaitForOtherDownloads() {
        val installed = model("dl-gone")
        assertInstalls(installed, ModelDownloads.start(store, installed))
        val ahead = model("dl-slow")
        val queued = model("dl-queued")
        gate = CountDownLatch(1)
        val slow = ModelDownloads.start(store, ahead)
        waitForRequests(3)
        ModelDownloads.start(store, queued)
        store.dir(queued).mkdirs()
        val generation = ModelDownloads.state.value.generation
        ModelDownloads.delete(store, installed)
        // One queued behind the download at work is gone at once too.
        ModelDownloads.delete(store, queued)
        awaitUntil("both deletes") { ModelDownloads.state.value.generation == generation + 2 }
        assertFalse(store.dir(installed).exists() || store.dir(queued).exists())
        gate.countDown()
        assertInstalls(ahead, slow)
    }

    @Test
    fun aModelPickedAgainWhileItsDeleteWaitsIsDownloadedAfterIt() {
        val m = model("dl-again")
        val first = CountDownLatch(1)
        holds += first
        ModelDownloads.start(store, m)
        waitForRequests(1)
        // In place already, as its files will seem until the delete, which waits for the download at work.
        for (f in m.files) {
            store.target(m, f).writeBytes(files["/${f.name}"]!!)
            store.stamped(m, f)
        }
        ModelDownloads.delete(store, m)
        val again = ModelDownloads.start(store, m)
        assertTrue("its files are on their way out", again != null)
        first.countDown()
        assertInstalls(m, again)
    }

    /** Queues [m] ([optional] or asked for) behind a download at work, turns the connection metered, and waits for [m]'s turn to end. */
    private fun turnsMeteredWhileWaiting(m: CatalogModel, optional: Boolean) {
        metered(false)
        val hold = CountDownLatch(1)
        gate = hold
        val before = requests.get()
        val ahead = ModelDownloads.start(store, model("${m.id}-ahead"))!!
        waitForRequests(before + 1)
        val job = ModelDownloads.start(store, m, optional = optional)!!
        metered(true)
        hold.countDown()
        awaitJob("the download ahead", ahead)
        awaitJob("${m.id}'s turn", job)
    }

    @Test
    fun aDownloadWhoseTurnComesOnAMeteredConnectionFollowsTheMeteredChoices() {
        NetPolicy.rules = NetRules(askModels = false, started = MeteredStart.BLOCK)
        val asked = model("dl-turn-asked")
        turnsMeteredWhileWaiting(asked, optional = false)
        assertEquals(DownloadFailure.BLOCKED, failure(asked))
        val own = model("dl-turn-own")
        turnsMeteredWhileWaiting(own, optional = true)
        assertEquals(DownloadFailure.METERED, failure(own))
        assertTrue("neither asked: $paths", paths.none { it == "/${asked.id}.param" || it == "/${own.id}.param" })
        // Larger than the large-book size: held once, then downloaded when asked for again.
        NetPolicy.rules = NetRules(askModels = false, started = MeteredStart.ASK, largeMb = 0)
        val large = model("dl-turn-large")
        turnsMeteredWhileWaiting(large, optional = false)
        assertEquals(DownloadFailure.LARGE, failure(large))
        assertInstalls(large, ModelDownloads.start(store, large))
        // Allowed: it goes on.
        NetPolicy.rules = NetRules(askModels = false, started = MeteredStart.ALLOW)
        val allowed = model("dl-turn-allowed")
        turnsMeteredWhileWaiting(allowed, optional = false)
        assertTrue(store.installed(allowed))
    }

    /** Returns once everything queued so far ran: downloads run one at a time in the order asked. */
    private fun afterQueued() {
        val last = model("dl-last-${System.nanoTime()}")
        assertInstalls(last, ModelDownloads.start(store, last))
    }

    @Test
    fun cancelKeepsWhatArrivedAndClearsTheState() {
        val m = model("dl-cancel")
        gate = CountDownLatch(1)
        val job = ModelDownloads.start(store, m)!!
        ModelDownloads.cancel(m.id)
        assertFalse(m.id in ModelDownloads.state.value.states)
        gate.countDown()
        awaitJob("the canceled download", job)
        assertFalse(m.id in ModelDownloads.state.value.states)
    }

    @Test
    fun aCanceledDownloadEndingLateLeavesItsSuccessorCancelable() {
        val m = model("dl-recancel")
        val first = CountDownLatch(1)
        val second = CountDownLatch(1)
        holds += listOf(first, second)
        ModelDownloads.start(store, m)
        waitForRequests(1)
        ModelDownloads.cancel(m.id)
        val successor = ModelDownloads.start(store, m)!!
        // The first download ends on its canceled answer, then the second asks.
        first.countDown()
        waitForRequests(2)
        assertTrue(ModelDownloads.state.value.states[m.id] is DownloadState.Running)
        ModelDownloads.cancel(m.id)
        second.countDown()
        awaitJob("the canceled successor", successor)
        assertFalse(store.installed(m))
        assertFalse(m.id in ModelDownloads.state.value.states)
    }

    @Test
    fun whileAskingOnlyAConfirmedOrBegunDownloadRuns() {
        NetPolicy.rules = NetRules(askModels = true)
        // Unconfirmed, the app's own or not: held for the user's OK, nothing fetched; the app may try again by itself.
        val m = model("dl-ask")
        assertNull(ModelDownloads.start(store, m, optional = true))
        assertEquals(DownloadFailure.UNCONFIRMED, failure(m))
        assertNull(ModelDownloads.start(store, m))
        assertEquals(DownloadFailure.UNCONFIRMED, failure(m))
        assertTrue(ModelDownloads.mayStartBySelf(ModelDownloads.state.value, m.id))
        assertFalse(ModelDownloads.confirmedBefore(ModelDownloads.state.value, m.id))
        val context = ApplicationProvider.getApplicationContext<Application>()
        assertEquals(context.getString(R.string.ai_download_failed_unconfirmed), ModelText.failure(context, DownloadFailure.UNCONFIRMED))
        assertEquals(context.getString(R.string.ai_model_unconfirmed, ModelNames.short(m)), ModelText.choice(context, m, false, ModelDownloads.state.value.states[m.id]))
        assertEquals(0, requests.get())
        // Confirmed: it runs.
        assertInstalls(m, ModelDownloads.start(store, m, confirmed = true))
        // Begun (parts kept): it goes on unasked, even started by the app.
        val begun = model("dl-ask-begun")
        store.dir(begun).mkdirs()
        store.part(begun, begun.files.first()).writeBytes(ByteArray(16))
        assertInstalls(begun, ModelDownloads.start(store, begun, optional = true))
        // Never ask: the app's own start runs.
        NetPolicy.rules = NetRules(askModels = false)
        val never = model("dl-never")
        assertInstalls(never, ModelDownloads.start(store, never, optional = true))
    }

    @Test
    fun whileAskingAConfirmedDownloadStillFollowsTheMeteredChoices() {
        NetPolicy.rules = NetRules(askModels = true, started = MeteredStart.ASK, largeMb = 0)
        metered(true)
        val m = model("dl-ask-metered")
        assertNull(ModelDownloads.start(store, m, confirmed = true))
        assertEquals(DownloadFailure.LARGE, failure(m))
        // Held after an OK: no second OK asked for.
        assertTrue(ModelDownloads.confirmedBefore(ModelDownloads.state.value, m.id))
        assertEquals(0, requests.get())
    }

    @Test
    fun whileAskingTheDetectorWaitsForItsDownloadTapAndThenDownloads() {
        NetPolicy.rules = NetRules(askModels = true)
        val m = model("dl-detector-ask")
        val client = ModelDownloads.client()
        // The production detector's own wiring: a cover's need asks as optional work, Download as the user's.
        val detector = DetectorModel(
            installed = { store.installed(m) },
            start = { optional, done -> DetectorModel.download(store, m, optional, done, client) },
            arrived = {}
        )
        assertFalse(detector.ready())
        assertEquals(DownloadFailure.UNCONFIRMED, failure(m))
        assertEquals(0, requests.get())
        // The Models screen's Download tap.
        detector.fetch()
        awaitUntil("the detector's download") { store.installed(m) }
        assertTrue(detector.ready())
    }
}
