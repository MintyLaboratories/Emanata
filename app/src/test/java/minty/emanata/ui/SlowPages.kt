package minty.emanata.ui

import kotlinx.coroutines.CoroutineDispatcher
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/** Holds the decodes [adapter] asks for from now on until [release], as pages slow to load. */
internal class SlowPages(adapter: PageAdapter) : CoroutineDispatcher() {
    private val queue = adapter.decodeQueue
    private var held: ArrayList<Runnable>? = ArrayList()

    init {
        adapter.decodeQueue = this
    }

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        if (synchronized(this) { held?.add(block) } == null) queue.dispatch(context, block)
    }

    fun release() {
        val waiting = synchronized(this) { held.orEmpty().also { held = null } }
        for (block in waiting) queue.dispatch(EmptyCoroutineContext, block)
    }
}
