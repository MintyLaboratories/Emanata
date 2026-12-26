package minty.emanata.ui

import minty.emanata.ai.AiModel
import minty.emanata.ai.AiStep
import minty.emanata.ai.ModelNames
import minty.emanata.ai.ModelRatings
import minty.emanata.ai.Models
import minty.emanata.ai.RatingCategory

/**
 * A row of an AI step's picker ([ModelPicker]): none ([models] empty), one model, or a
 * family's levels behind one slider, lightest or weakest first, named [levelNames]. [name] is
 * short: without what the step's name already says. [sizes]: the levels are sizes of one
 * network, so the family's ratings are those of its largest level, which it offers "up to";
 * else each level is a strength with ratings of its own. [group] names the model or family
 * whatever levels are offered ([PickerLevels]).
 */
data class PickerRow(
    val name: String,
    val models: List<AiModel>,
    val levelNames: List<String> = emptyList(),
    val sizes: Boolean = false,
    val group: String = models.firstOrNull()?.id.orEmpty()
) {
    /** Names the row across rebuilt pickers: its first model's id; empty for none. */
    val key: String get() = models.firstOrNull()?.id.orEmpty()

    /** True for a family: its levels behind one slider. */
    val family: Boolean get() = models.size > 1

    /** The level of model [id] (0 for a single model); -1 when it is not this row's. */
    fun indexOf(id: String?): Int = models.indexOfFirst { it.id == id }

    /** The level a family shows while none of its levels is picked or remembered ([PickerLevels]): the largest, which its ratings describe. */
    val firstLevel: Int get() = models.lastIndex

    /** The model whose ratings the row shows at [level]: the largest of sizes, else the level's own. */
    fun rated(level: Int): AiModel = if (sizes) models.last() else models[level]

    /** The by-eye ratings shown at [level] ([ModelRatings.of]); empty when never rated. */
    fun ratings(level: Int): Map<RatingCategory, Int> = ModelRatings.of(rated(level))

    /**
     * Speed in half stars at [level], from its page time as [pageMs] gives it (pickers pass this
     * device's, [minty.emanata.ai.PageTimes.estimate]), against the fastest one's [fastestMs]
     * ([ModelRatings.speed]); an imported model's too, its time being this device's.
     */
    fun speed(level: Int, fastestMs: Long = ModelRatings.fastestMs(), pageMs: (AiModel) -> Long = AiModel::statedMs): Int? =
        ModelRatings.speed(pageMs(models[level]), fastestMs)
}

/** The rows of AI steps' pickers: short names, and a family's levels on one row. */
object PickerRows {
    /** Models in strengths of one kind, picked on one row: [ids], weakest first, named [names]. */
    private class Strengths(val id: String, val name: String, val ids: List<String>, val names: List<String>)

    private val STRENGTHS = listOf(
        Strengths("waifu2x-denoise", "waifu2x denoise 2×", (0..3).map { "waifu2x-upconv7-2x-denoise$it" }, (0..3).map { "$it" }),
        // Auto last: a row shows its last level while none is picked. Its level is named in the app's language ([ModelPicker]).
        Strengths("waifu2x-art", "waifu2x art", (0..3).map { "waifu2x-vgg7-art-noise$it" } + "waifu2x-vgg7-art-auto", (0..3).map { "$it" } + "")
    )

    private fun strengthsOf(m: AiModel): Strengths? = STRENGTHS.firstOrNull { m.id in it.ids }

    /** No model: [name]. */
    fun none(name: String) = PickerRow(name, emptyList())

    /**
     * [step]'s rows: none (named [noneName]), then the models it offers ([Models.offered]),
     * fastest first by [pageMs], each family on one row where its fastest offered level is.
     */
    fun of(step: AiStep, keepSimple: Boolean, current: String?, noneName: String, pageMs: (AiModel) -> Long = AiModel::statedMs): List<PickerRow> {
        val groups = LinkedHashMap<String, MutableList<AiModel>>()
        for (m in Models.offered(step, keepSimple, current, pageMs)) {
            val key = m.level?.let { "size:${it.family}" } ?: strengthsOf(m)?.let { "strength:${it.id}" } ?: "model:${m.id}"
            groups.getOrPut(key) { ArrayList() } += m
        }
        return listOf(none(noneName)) + groups.map { (group, models) -> row(group, models) }
    }

    private fun row(group: String, models: List<AiModel>): PickerRow {
        val m = models[0]
        if (models.size == 1) return PickerRow(ModelNames.short(m), models, group = group)
        m.level?.let { l ->
            val sorted = models.sortedBy { it.level!!.index }
            return PickerRow(l.familyName, sorted, sorted.map { it.level!!.name }, sizes = true, group = group)
        }
        val s = strengthsOf(m)!!
        val sorted = models.sortedBy { s.ids.indexOf(it.id) }
        return PickerRow(s.name, sorted, sorted.map { s.names[s.ids.indexOf(it.id)] }, group = group)
    }
}
