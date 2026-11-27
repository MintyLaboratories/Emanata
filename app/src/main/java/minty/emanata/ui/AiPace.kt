package minty.emanata.ui

import android.os.SystemClock

/**
 * The reader's pace: the median time between its last [SAMPLES] turns to the next item, and
 * how long it has been on the item read now. A jump or a turn back starts over, as such a
 * pace says nothing of what comes next. Main thread only.
 */
internal class TurnPace(private val clock: () -> Long = SystemClock::uptimeMillis) {
    private val gaps = ArrayDeque<Long>()
    private var at = NO_ITEM
    private var since = 0L

    /** True when the item read came right after the one read before; false after opening, a jump or a turn back. */
    var follows = false
        private set

    /** Notes that item [item] is read from now. */
    fun turned(item: Int) {
        if (item == at) return
        val now = clock()
        follows = at != NO_ITEM && item == at + 1
        if (follows) {
            gaps.addLast(now - since)
            if (gaps.size > SAMPLES) gaps.removeFirst()
        } else {
            gaps.clear()
        }
        at = item
        since = now
    }

    /** Milliseconds a page is read lately; null until [MIN_SAMPLES] turns in a row say. */
    val paceMs: Long? get() = if (gaps.size < MIN_SAMPLES) null else gaps.sorted()[gaps.size / 2]

    /** Milliseconds on the item read now. */
    val dwellMs: Long get() = clock() - since

    /** Milliseconds between the last turns in a row, oldest first; at most [SAMPLES]. */
    val gapsMs: List<Long> get() = gaps.toList()

    companion object {
        const val SAMPLES = 3
        const val MIN_SAMPLES = 2
        private const val NO_ITEM = Int.MIN_VALUE
    }
}

/** Where AI work starts when the reader turns pages faster than they are processed. */
internal object AiLead {
    /** The most items AI work starts past the one read. */
    const val MAX = 4

    /**
     * Items past the one read to process first, so a page taking [pageMs] shows processed for
     * most of the time it is read: 0 while it is done before the reader, at [paceMs] a page and
     * [dwellMs] into this one, moves on (and with no pace known, or once the reader stays past
     * its pace); else the item read when it is done, if it then still shows for half a pace
     * or more, or the one after; at most [MAX] on.
     */
    fun of(pageMs: Long, paceMs: Long?, dwellMs: Long): Int {
        if (pageMs <= 0 || paceMs == null || paceMs <= 0 || dwellMs >= paceMs) return 0
        val left = paceMs - dwellMs
        if (pageMs <= left) return 0
        // Read when the page is done, and for how long after.
        val then = 1 + (pageMs - left) / paceMs
        val shown = left + then * paceMs - pageMs
        val lead = if (2 * shown >= paceMs) then else then + 1
        return lead.toInt().coerceAtMost(MAX)
    }
}

/** How long AI work holds off while the reader flips through pages. */
internal object AiHold {
    /** Turns sooner than this are flipping, whatever a page takes; also the longest hold. */
    const val FLIP_MS = 1_500L

    /**
     * Milliseconds AI work still holds off on the item read, [dwellMs] into it; 0 when not held.
     * Held after the last two turns in a row ([gapsMs], oldest first) each came sooner than
     * [FLIP_MS] and than a page takes ([pageMs]), until the item has stayed up for the last
     * turn's interval plus a fifth, at most the lesser of the two. That outlasts the last
     * turn's interval, so while flipping steadily the next turn always comes while held.
     */
    fun of(pageMs: Long, gapsMs: List<Long>, dwellMs: Long): Long {
        if (pageMs <= 0 || gapsMs.size < 2) return 0
        val flip = minOf(pageMs, FLIP_MS)
        val last = gapsMs[gapsMs.size - 1]
        if (last >= flip || gapsMs[gapsMs.size - 2] >= flip) return 0
        return (minOf(last + last / 5, flip) - dwellMs).coerceAtLeast(0)
    }
}

/**
 * An item read, as a sample of whether AI keeps up with the reader ([AiKeepUp]): of [chain], up
 * from [since]. It counts only when it [follows] the item read before (not opened, jumped to or
 * turned back to: nothing could be made ahead for it), stays up at least [AiHold.FLIP_MS], nothing
 * else held AI back meanwhile ([excluded]), and a page of it needed a model run.
 */
internal class AiSample(val chain: String, private val since: Long, private val follows: Boolean) {
    /** True once something other than the chain's speed held AI back while the item was up: the reader hidden, battery saver, pages redone. */
    var excluded = false

    /**
     * Judges the item as the reader leaves it at [now], given for each of its pages that needed a
     * model run when its processed version showed (null: never). Null when it is no sample; else
     * whether it finished: each such page showed processed for more than [SEEN_MS], or all
     * already showed processed when it came up.
     */
    fun end(now: Long, shownAt: List<Long?>): Boolean? {
        if (!follows || excluded || now - since < AiHold.FLIP_MS || shownAt.isEmpty()) return null
        if (shownAt.all { it != null && it <= since }) return true
        return shownAt.all { it != null && now - maxOf(it, since) > SEEN_MS }
    }

    companion object {
        /** How long a processed page must show to count as looked at. */
        const val SEEN_MS = 3_000L
    }
}

/** The last alert that AI can't keep up ([AiKeepUp]): the chain it was for, and when, on [AiKeepUp]'s clock. */
internal data class AiAlert(val chain: String, val at: Long)

/**
 * Whether AI keeps up with the reader, over the last [WINDOW] samples ([AiSample]) of the chain
 * read: fewer than [MIN_FINISHED] finished calls for an alert, unless the last one ([lastAlert],
 * kept by [keep]) was less than [QUIET_MS] ago on [clock]. An alert due starts the window over.
 * An item read ([reading]) or sampled of another chain than the one before, or than the last
 * alert's, or a [reset], starts both the window and the hour over. Main thread only.
 */
internal class AiKeepUp(
    private val lastAlert: () -> AiAlert?,
    private val keep: (AiAlert?) -> Unit,
    private val clock: () -> Long
) {
    private var chain: String? = null
    private val window = ArrayDeque<Boolean>()

    /**
     * Notes that an item of [chain] is read, sample or not: a chain other than the one read before
     * starts the window and the hour over. The first chain read (as after a restart) keeps the hour
     * of an alert for its own chain.
     */
    fun reading(chain: String) {
        if (chain == this.chain) return
        val first = this.chain == null
        window.clear()
        this.chain = chain
        if (!first || lastAlert()?.chain != chain) keep(null)
    }

    /** Takes a sample of [chain], [finished] or not; the number finished in the window when an alert is due, else null. */
    fun sample(chain: String, finished: Boolean): Int? {
        reading(chain)
        window.addLast(finished)
        if (window.size > WINDOW) window.removeFirst()
        if (window.size < WINDOW) return null
        val done = window.count { it }
        if (done >= MIN_FINISHED) return null
        val last = lastAlert()
        if (last != null && clock() - last.at in 0 until QUIET_MS) return null
        window.clear()
        return done
    }

    /** Notes that the alert due for [chain] showed: none again within [QUIET_MS] while [chain] is read. */
    fun shown(chain: String) = keep(AiAlert(chain, clock()))

    /** Starts the window over, the hour left as it is: while alerts are switched off. */
    fun clear() = window.clear()

    /** Starts the window and the hour over: the chain read changed. */
    fun reset() {
        window.clear()
        chain = null
        keep(null)
    }

    companion object {
        /** Samples judged together. */
        const val WINDOW = 10

        /** The fewest finished in a full window that keep quiet. */
        const val MIN_FINISHED = 7

        /** The least time between two alerts while one chain is read. */
        const val QUIET_MS = 60 * 60 * 1000L
    }
}
