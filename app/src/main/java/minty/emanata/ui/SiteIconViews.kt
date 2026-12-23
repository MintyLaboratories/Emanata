package minty.emanata.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import minty.emanata.data.SearchSite
import minty.emanata.net.Metered
import minty.emanata.net.NetPolicy
import minty.emanata.net.NetWork
import minty.emanata.net.SiteIcons
import minty.emanata.util.AppDispatchers
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Search sites' icons on screen: the icon kept for a site ([SiteIcons]), else a [LetterIcon].
 * Missing ones are fetched while optional network use may run ([NetPolicy], [NetWork.OTHER])
 * and the device is online. Touched on the main thread only.
 */
object SiteIconViews {
    private const val DIR = "site-icons"

    /** Icons read or fetched, by origin. */
    private val bitmaps = HashMap<String, Bitmap>()

    /** Origins being read or fetched now; let go of as each ends, canceled ones too. */
    private val loading: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** One caller of [load] waiting for an icon: its screen's [scope], whether it allows DuckDuckGo, and what runs once the icon came. */
    private class Waiter(val scope: CoroutineScope, val ddg: Boolean, val arrived: () -> Unit)

    /** Who waits for each origin in [loading]. */
    private val waiting = HashMap<String, MutableList<Waiter>>()

    /** The folder icons are kept in. */
    fun dir(context: Context): File = File(context.filesDir, DIR)

    /** [site]'s icon as read so far: its own, else a letter icon. */
    fun drawable(context: Context, site: SearchSite): Drawable =
        site.origin?.let { bitmaps[it] }?.let { BitmapDrawable(context.resources, it) } ?: LetterIcon(context, site.name)

    /** True when [site] shows its own icon, not a letter icon. */
    fun hasIcon(site: SearchSite): Boolean = site.origin?.let { it in bitmaps } == true

    /**
     * Reads the kept icons of [sites] not read yet, in [scope], and fetches those missing where the
     * network rules allow, DuckDuckGo's service only when [ddg]; [arrived] runs on the main thread
     * after each icon that came, also one another caller was already loading, while [scope] is
     * active. A load runs in its first caller's scope and stops between requests once that scope is
     * canceled; then it starts again in the scope of a caller still waiting, if any. A kept icon
     * shows at once; one due again ([SiteIcons.wanted]) is then fetched for the lists drawn later.
     */
    fun load(context: Context, scope: CoroutineScope, sites: List<SearchSite>, ddg: Boolean, arrived: () -> Unit) {
        val dir = dir(context)
        for (origin in sites.mapNotNull { it.origin }.distinct()) {
            if (origin in bitmaps) continue
            val waiter = Waiter(scope, ddg, arrived)
            val first = synchronized(waiting) {
                val others = waiting[origin]
                others?.add(waiter)
                if (others == null) waiting[origin] = mutableListOf(waiter)
                others == null
            }
            if (first) start(dir, origin, waiter)
        }
    }

    /** Reads or fetches [origin]'s icon in [by]'s scope; once canceled, starts again for a waiter whose scope is still active. */
    private fun start(dir: File, origin: String, by: Waiter) {
        loading.add(origin)
        by.scope.launch {
            val kept = withContext(AppDispatchers.io) {
                // A kept icon that no longer decodes is fetched again.
                SiteIcons.kept(dir, origin)?.let { bytes -> decode(bytes) ?: null.also { SiteIcons.drop(dir, origin) } }
            }
            if (kept != null) came(origin, kept)
            val fetched = withContext(AppDispatchers.io) {
                val may = { isActive && mayFetch() }
                var found: Bitmap? = null
                if (may() && SiteIcons.wanted(dir, origin, by.ddg)) SiteIcons.fetch(dir, origin, by.ddg, { bytes -> decode(bytes)?.also { found = it } != null }, may)
                found
            }
            if (fetched != null) came(origin, fetched)
        }.invokeOnCompletion { cause ->
            val next = synchronized(waiting) {
                val active = waiting[origin]?.filter { it.scope.isActive }.takeIf { cause is CancellationException }
                if (active.isNullOrEmpty()) null.also { waiting.remove(origin) } else active.first().also { waiting[origin] = active.toMutableList() }
            }
            if (next != null) start(dir, origin, next) else loading.remove(origin)
        }
    }

    /** Shows [bitmap] as [origin]'s icon from now on, and tells who waits for it. */
    private fun came(origin: String, bitmap: Bitmap) {
        bitmaps[origin] = bitmap
        synchronized(waiting) { waiting.remove(origin) }?.forEach { if (it.scope.isActive) it.arrived() }
    }

    /** True while a fetch nobody asked for may use the network. */
    private fun mayFetch(): Boolean = Metered.now() != Metered.Verdict.OFFLINE && NetPolicy.may(NetWork.OTHER)

    /** The longest side an icon is decoded at (shown at 24 dp); a larger one is sampled down. */
    private const val SHOWN_PX = 256

    /** The longest side an icon may have; a larger one is not decoded. */
    private const val MAX_SIDE = 4096

    /** The power-of-two sample that brings a [width] × [height] icon to at most [SHOWN_PX] a side; null when it is not decoded. */
    @VisibleForTesting
    internal fun sampleFor(width: Int, height: Int): Int? {
        if (width <= 0 || height <= 0 || width > MAX_SIDE || height > MAX_SIDE) return null
        var sample = 1
        while (maxOf(width, height) / sample > SHOWN_PX) sample *= 2
        return sample
    }

    /** [bytes] as an icon, its size read first: sampled down to [SHOWN_PX], null when over [MAX_SIDE] or not an image. */
    @VisibleForTesting
    internal fun decode(bytes: ByteArray): Bitmap? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        sampleFor(bounds.outWidth, bounds.outHeight)?.let { sample ->
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
        }
    }.getOrNull()

    /** True while icons are read or fetched. */
    @VisibleForTesting
    val busy: Boolean get() = loading.isNotEmpty()

    /** Forgets the icons read, so they are read again, and the reads under way (a test's screen gone with its looper). */
    @VisibleForTesting
    fun forget() {
        bitmaps.clear()
        loading.clear()
        synchronized(waiting) { waiting.clear() }
    }
}
