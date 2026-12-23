package minty.emanata.theme

import org.json.JSONObject

/** How a background image takes the screen's space before it is adjusted. */
enum class BackgroundFit(val id: String) {
    /** Covers the screen, cut where it is longer. */
    FILL("fill"),

    /** All of it, as large as fits. */
    FIT("fit"),

    /** One image pixel per screen pixel; the app's own art, one unit per dp. */
    ORIGINAL("original"),

    /** At its original size, repeated over the screen. */
    TILE("tile");

    companion object {
        fun of(id: String): BackgroundFit? = entries.firstOrNull { it.id == id }
    }
}

/** The point of the screen the image keeps to: [x] and [y] are shares of the space left over, or cut off. */
enum class BackgroundAnchor(val id: String, val x: Double, val y: Double) {
    TOP_LEFT("top-left", 0.0, 0.0),
    TOP("top", 0.5, 0.0),
    TOP_RIGHT("top-right", 1.0, 0.0),
    LEFT("left", 0.0, 0.5),
    CENTER("center", 0.5, 0.5),
    RIGHT("right", 1.0, 0.5),
    BOTTOM_LEFT("bottom-left", 0.0, 1.0),
    BOTTOM("bottom", 0.5, 1.0),
    BOTTOM_RIGHT("bottom-right", 1.0, 1.0);

    companion object {
        fun of(id: String): BackgroundAnchor? = entries.firstOrNull { it.id == id }
    }
}

/**
 * The image moved, turned and scaled by hand from where fit and anchor put it: its center moved by
 * [dx] of the screen's width and [dy] of its height, [scale] times the size, turned by [angle] degrees.
 * Relative to the screen, so it holds in both orientations.
 */
data class BackgroundAdjust(val dx: Double = 0.0, val dy: Double = 0.0, val scale: Double = 1.0, val angle: Double = 0.0) {
    /** Within what the editor allows; a number that is none reads as not adjusted. */
    fun bounded(): BackgroundAdjust {
        if (!listOf(dx, dy, scale, angle).all { it.isFinite() }) return NONE
        val turn = ((angle + 180).mod(360.0)) - 180
        return BackgroundAdjust(
            dx.coerceIn(-MAX_MOVE, MAX_MOVE), dy.coerceIn(-MAX_MOVE, MAX_MOVE), scale.coerceIn(MIN_SCALE, MAX_SCALE), if (turn == -180.0) 180.0 else turn
        )
    }

    /** Turned upright, or to a quarter turn, when within [SNAP_DEGREES] of it. */
    fun snapped(): BackgroundAdjust {
        val quarter = Math.round(angle / 90) * 90.0
        return if (kotlin.math.abs(angle - quarter) <= SNAP_DEGREES) copy(angle = quarter).bounded() else this
    }

    companion object {
        val NONE = BackgroundAdjust()
        const val MAX_MOVE = 1.5
        const val MIN_SCALE = 0.1
        const val MAX_SCALE = 10.0
        const val SNAP_DEGREES = 3.0
    }
}

/** What a background shows: a drawing of the app's own, or a picture the user added. */
sealed interface BackgroundImage {
    /** As settings and theme files hold it: "art/ink", "file/<name>". */
    val key: String

    data class Art(val art: BackgroundArt) : BackgroundImage {
        override val key get() = "art/${art.id}"
    }

    /** A private copy kept by [BackgroundImages], by its [name]. */
    data class File(val name: String) : BackgroundImage {
        override val key get() = "file/$name"
    }

    companion object {
        /** The image [key] names, or null. A file's name is checked, as it comes from files others made. */
        fun of(key: String): BackgroundImage? = when (key.substringBefore('/')) {
            "art" -> BackgroundArt.of(key.substringAfter('/'))?.let(::Art)
            "file" -> key.substringAfter('/').takeIf(BackgroundImages::isName)?.let(::File)
            else -> null
        }
    }
}

/** A theme's image behind the library, drawn at [opacity] percent over the theme's background color. */
data class ThemeBackground(
    val image: BackgroundImage,
    val opacity: Int = DEFAULT_OPACITY,
    val fit: BackgroundFit = BackgroundFit.FILL,
    val anchor: BackgroundAnchor = BackgroundAnchor.CENTER,
    val adjust: BackgroundAdjust = BackgroundAdjust.NONE,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("image", image.key)
        put("opacity", opacity)
        put("fit", fit.id)
        put("anchor", anchor.id)
        if (adjust != BackgroundAdjust.NONE) {
            put("adjust", JSONObject().put("dx", adjust.dx).put("dy", adjust.dy).put("scale", adjust.scale).put("angle", adjust.angle))
        }
    }

    companion object {
        const val DEFAULT_OPACITY = 25

        /** The opacity an image taking [background]'s place takes over; null where it would not show. */
        fun shownOpacity(background: ThemeBackground?): Int? = background?.opacity?.takeIf { it > 0 }

        /** The background in [json], out-of-range values bounded and unknown ones defaulted; null without an image it knows. */
        fun of(json: JSONObject?): ThemeBackground? {
            val image = json?.optString("image")?.let(BackgroundImage::of) ?: return null
            val adjust = json.optJSONObject("adjust")?.let {
                BackgroundAdjust(it.optDouble("dx", 0.0), it.optDouble("dy", 0.0), it.optDouble("scale", 1.0), it.optDouble("angle", 0.0)).bounded()
            }
            return ThemeBackground(
                image,
                json.optInt("opacity", DEFAULT_OPACITY).coerceIn(0, 100),
                BackgroundFit.of(json.optString("fit")) ?: BackgroundFit.FILL,
                BackgroundAnchor.of(json.optString("anchor")) ?: BackgroundAnchor.CENTER,
                adjust ?: BackgroundAdjust.NONE,
            )
        }
    }
}
