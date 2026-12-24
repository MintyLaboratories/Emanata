package minty.emanata.testing

import android.os.Looper
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import minty.emanata.data.AskedWrites
import minty.emanata.util.AppDispatchers
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import java.util.concurrent.CountDownLatch
import kotlin.coroutines.EmptyCoroutineContext

/** Runs [block] with every thread of [AppDispatchers.io] taken, as under heavy load: work handed there meanwhile starts only after. */
fun <T> withIoBusy(block: () -> T): T {
    val threads = maxOf(64, Runtime.getRuntime().availableProcessors())
    val taken = CountDownLatch(threads)
    val free = CountDownLatch(1)
    repeat(threads) {
        AppDispatchers.io.dispatch(EmptyCoroutineContext, Runnable {
            taken.countDown()
            free.await()
        })
    }
    try {
        awaitUntil("every I/O thread taken") { taken.count == 0L }
        return block()
    } finally {
        free.countDown()
    }
}

/** Closes this screen, shown until now, for good. */
fun ActivityController<*>.close() {
    pause().stop().destroy()
}

/** Does [tap] with nothing yet able to start in the background, and closes this screen at once. */
fun ActivityController<*>.closeRightAfter(tap: () -> Unit) = withIoBusy {
    tap()
    shadowOf(Looper.getMainLooper()).idle()
    close()
}

/** Runs [block] with [write] of [kind] about [path] waiting, and so those asked for after it, until [block] calls what it is given or ends. */
fun withHeldWrite(kind: AskedWrites.Kind, path: String, write: () -> Unit = {}, block: (release: () -> Unit) -> Unit) {
    val hold = CompletableDeferred<Unit>()
    CoroutineScope(AppDispatchers.main).launch { AskedWrites.make(kind.at(listOf(path)), read = { hold.await() }) { write() } }
    try {
        block { hold.complete(Unit) }
    } finally {
        hold.complete(Unit)
    }
}

/** Does [tap] while [write] of [kind] about [path] is still on its way, with time for what wrongly does not wait for it; returns once all is made. */
fun whileOnItsWay(kind: AskedWrites.Kind, path: String, write: () -> Unit, tap: () -> Unit) {
    withHeldWrite(kind, path, write) {
        tap()
        repeat(25) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }
    }
    idleUntil("all asked for made") { !AskedWrites.busy }
}
