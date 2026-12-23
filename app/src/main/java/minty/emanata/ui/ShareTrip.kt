package minty.emanata.ui

import android.content.Context
import minty.emanata.data.Prefs
import minty.emanata.files.BookDelivery
import minty.emanata.files.BookPlan
import minty.emanata.files.ConvertEstimate
import minty.emanata.files.ConvertOp
import minty.emanata.files.FileWork

/**
 * The way of one job's items on shares: each fetched, worked on here and [delivery]ed, [p]
 * told how far the one under way is ([start]).
 */
internal class ShareTrip(context: Context, prefs: Prefs, private val p: FileWork.Progress) {
    private var journey = Journey(p, 0, 0.0, 1.0, 0.0)

    val delivery = BookDelivery(context, prefs, object : BookDelivery.Hears {
        override val alive: Boolean get() = p.alive

        override fun report(back: Boolean, done: Long, total: Long) = if (back) journey.delivered(done, total) else journey.fetched(done, total)

        override fun stoppable(can: Boolean) = p.stoppable(can)
    })

    /** Starts on [item], [op] expected to take [seconds] in all, its travels as [estimate] says; not known when null. */
    fun start(item: BookPlan, op: ConvertOp, estimate: ConvertEstimate, seconds: Double?) {
        val (fetch, deliver) = estimate.travel(op, item)
        // Never nothing: a book taken to be done already may convert after all.
        val work = ((seconds ?: 0.0) - fetch - deliver).coerceAtLeast((fetch + deliver) / 10)
        journey = Journey(p, item.bytes, fetch, work, deliver)
    }

    /** [done] of [total] of the work on the item is done. */
    fun worked(done: Long, total: Long) = journey.converted(done, total)

    /** Tells [p] how far an item of [bytes] on a share is: its fetching, converting and delivering each count as the seconds they are expected to take. */
    private class Journey(private val p: FileWork.Progress, bytes: Long, private val fetch: Double, private val work: Double, private val deliver: Double) {
        private val total = bytes.coerceAtLeast(1)
        private val all = (fetch + work + deliver).takeIf { it > 0 } ?: 1.0
        private var told = 0L

        fun fetched(done: Long, of: Long) = report(0.0, fetch, done, of)

        fun converted(done: Long, of: Long) = report(fetch, work, done, of)

        fun delivered(done: Long, of: Long) = report(fetch + work, deliver, done, of)

        @Synchronized
        private fun report(before: Double, step: Double, done: Long, of: Long) {
            val part = if (of > 0) (done.toDouble() / of).coerceIn(0.0, 1.0) else 0.0
            told = maxOf(told, (total * ((before + step * part) / all).coerceIn(0.0, 1.0)).toLong())
            p.report(told, total)
        }
    }
}
