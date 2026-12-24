package minty.emanata.testing

import minty.emanata.util.AppDispatchers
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
