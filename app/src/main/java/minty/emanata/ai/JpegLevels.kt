package minty.emanata.ai

import kotlin.math.roundToInt

/** A JPEG's quality on the IJG scale (1 to 100, as libjpeg's encoder takes it), estimated from its luma table. */
object JpegQuality {
    /** The IJG example luma table (quality 50), in natural order like [JpegTables.luma]. */
    private val BASE = intArrayOf(
        16, 11, 10, 16, 24, 40, 51, 61,
        12, 12, 14, 19, 26, 58, 60, 55,
        14, 13, 16, 24, 40, 57, 69, 56,
        14, 17, 22, 29, 51, 87, 80, 62,
        18, 22, 37, 56, 68, 109, 103, 77,
        24, 35, 55, 64, 81, 104, 113, 92,
        49, 64, 78, 87, 103, 121, 120, 101,
        72, 92, 95, 98, 112, 100, 103, 99
    )

    /**
     * The quality whose IJG table is nearest [luma] (64 steps, natural order): the table's scale
     * against [BASE] in percent, from the sums of both over the steps libjpeg did not clamp (1
     * and 255 are its limits), turned back into a quality as libjpeg turns a quality into a
     * scale (5000 / q below 50, 200 - 2q from 50). Tables of other encoders get the IJG quality
     * of the same overall coarseness.
     */
    fun of(luma: FloatArray): Int {
        require(luma.size == 64) { "${luma.size} steps" }
        val free = luma.indices.filter { luma[it] > 1f && luma[it] < 255f }
        val scale = when {
            free.isNotEmpty() -> 100.0 * free.sumOf { luma[it].toDouble() } / free.sumOf { BASE[it] }
            luma.all { it <= 1f } -> 0.0
            else -> 5000.0
        }
        val q = if (scale <= 100) (200 - scale) / 2 else 5000 / scale
        return q.roundToInt().coerceIn(1, 100)
    }
}

/**
 * A model in levels of JPEG damage, the level a page runs picked from its file's quality
 * ([levelFor]): [levels] weakest first, each for files of at least its [minQuality] (one fewer
 * than levels: the last takes the rest); pages without a JPEG's tables ([PageTables]) run level [otherLevel]. All
 * levels download together as one set into one folder. [version] keys the pages it made with
 * the rule that picked their level ([fingerprint]): a change to the rule, or to the pages it reads a quality of, bumps it.
 */
data class JpegLevelModel(
    override val id: String,
    override val name: String,
    override val step: AiStep,
    val source: ModelSource,
    val levels: List<CatalogModel>,
    val minQuality: List<Int>,
    val otherLevel: Int,
    val version: Int,
    val blurb: ModelBlurb
) : AiModel, FileSet {
    init {
        require(levels.size >= 2 && minQuality.size == levels.size - 1) { "${levels.size} levels, ${minQuality.size} bounds" }
        require(minQuality == minQuality.sortedDescending() && minQuality.distinct().size == minQuality.size) { "bounds $minQuality" }
        require(otherLevel in levels.indices && levels.all { it.step == step && it.scale == levels[0].scale })
    }

    override val scale: Int get() = levels[0].scale

    /** The slowest level's: a page may need any. */
    override val pageMs: Long get() = levels.maxOf { it.pageMs }

    override val files: List<ModelFile> get() = levels.flatMap { it.files }

    override val bytes: Long get() = files.sumOf { it.bytes }

    override val fingerprint: String get() = "q$version:" + levels.joinToString(",") { it.fingerprint }

    /** The level for a file of [quality] ([JpegQuality]); null: no JPEG, and none held. */
    fun indexFor(quality: Int?): Int {
        if (quality == null) return otherLevel
        val i = minQuality.indexOfFirst { quality >= it }
        return if (i >= 0) i else levels.lastIndex
    }

    /** The level for a page whose file has [tables]; null: no JPEG, or one that does not read. */
    fun levelFor(tables: JpegTables?): CatalogModel = levels[indexFor(tables?.let { JpegQuality.of(it.luma) })]
}
