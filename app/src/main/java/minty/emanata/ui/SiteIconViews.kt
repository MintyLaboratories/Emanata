package minty.emanata.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import minty.emanata.data.SearchSite
import minty.emanata.net.Metered
import minty.emanata.net.NetPolicy
import minty.emanata.net.NetWork
import minty.emanata.net.SiteIcons
import minty.emanata.util.AppDispatchers
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.min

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
     * after each icon that came.
     */
    fun load(context: Context, scope: CoroutineScope, sites: List<SearchSite>, ddg: Boolean, arrived: () -> Unit) {
        val dir = dir(context)
        for (origin in sites.mapNotNull { it.origin }.distinct()) {
            if (origin in bitmaps || !loading.add(origin)) continue
            scope.launch {
                val bitmap = withContext(AppDispatchers.io) {
                    SiteIcons.kept(dir, origin)?.let(::decode)
                        ?: if (mayFetch() && SiteIcons.wanted(dir, origin, ddg)) SiteIcons.fetch(dir, origin, ddg, { decode(it) != null }, ::mayFetch)?.let(::decode) else null
                }
                if (bitmap != null) {
                    bitmaps[origin] = bitmap
                    arrived()
                }
            }.invokeOnCompletion { loading.remove(origin) }
        }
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
    }
}

/**
 * A round icon holding [name]'s first letter or digit in white, on a color the name picks: a
 * search site with no icon of its own.
 */
class LetterIcon(context: Context, name: String) : Drawable() {
    val letter: String = name.trim().firstOrNull { it.isLetterOrDigit() }?.toString()?.uppercase(Locale.getDefault()) ?: "?"
    private val size = (SIZE_DP * context.resources.displayMetrics.density).toInt()
    private val circle = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = PALETTE[Math.floorMod(name.trim().lowercase(Locale.ROOT).hashCode(), PALETTE.size)] }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
    }

    /** The circle's color. */
    val color: Int get() = circle.color

    override fun getIntrinsicWidth() = size

    override fun getIntrinsicHeight() = size

    override fun draw(canvas: Canvas) {
        val b = bounds
        val r = min(b.width(), b.height()) / 2f
        canvas.drawCircle(b.exactCenterX(), b.exactCenterY(), r, circle)
        text.textSize = r * 1.1f
        canvas.drawText(letter, b.exactCenterX(), b.exactCenterY() - (text.descent() + text.ascent()) / 2, text)
    }

    override fun setAlpha(alpha: Int) {
        circle.alpha = alpha
        text.alpha = alpha
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        circle.colorFilter = colorFilter
        text.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT

    private companion object {
        const val SIZE_DP = 24

        /** Dark enough for white letters (contrast at least 4.5:1). */
        val PALETTE = intArrayOf(
            0xFF303F9F.toInt(), 0xFF00796B.toInt(), 0xFF7B1FA2.toInt(), 0xFFC2185B.toInt(),
            0xFF6D4C41.toInt(), 0xFF455A64.toInt(), 0xFF2E7D32.toInt(), 0xFFBF360C.toInt()
        )
    }
}
