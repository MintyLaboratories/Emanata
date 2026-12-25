package minty.emanata.ai

import minty.emanata.data.Prefs

/**
 * A model per step by id ([Models]), null running none: a global default chain ([of]), a book's
 * own ([minty.emanata.data.Library.aiPicks]) or a folder's
 * ([minty.emanata.data.Library.folderAiPicks]). A step missing is not picked: it follows the
 * default chain these are laid [over]. A default chain and picks made for a book hold every step.
 */
data class AiPicks(
    val ids: Map<AiStep, String?> = emptyMap(),
    /** True for a book's picks that run only while image processing is on, as a folder's do: those it took over from the folder it was packed from. */
    val pauses: Boolean = false
) {
    /** [step]'s model id; null for none, and for a step not picked. */
    fun id(step: AiStep): String? = ids[step]

    /** These picks with the steps not picked here as [base] has them. */
    fun over(base: AiPicks): AiPicks = AiPicks(base.ids + ids)

    /** The models picked, in step order; an id no model has (a model dropped or deleted), or of another step, runs none, nor does one this device can't run. */
    val models: List<AiModel>
        get() = AiStep.entries.mapNotNull { step -> Models.at(step, ids[step]) }

    /** These picks with [step] running [id] (null: none). */
    fun with(step: AiStep, id: String?): AiPicks = copy(ids = ids + (step to id))

    companion object {
        /** No model at any step: a book read without AI. */
        val NONE = AiPicks(AiStep.entries.associateWith { null })

        /** The models chosen per step in Settings for [kind]'s default chain, whether image processing is on or not. */
        fun of(prefs: Prefs, kind: ChainKind = ChainKind.OTHER): AiPicks = AiPicks(AiStep.entries.associateWith { prefs.aiModel(it, kind) })
    }
}

/**
 * The models pages go through, in [AiStep] order: a book's own, or, while image processing is on,
 * its folder's laid over those chosen in Settings for the book's [ChainKind].
 */
object AiChain {
    /**
     * Version of how a chain renders a page ([AiPages.chain]); part of every processed page's
     * key ([signature]), so a change to it never shows pages processed the old way.
     */
    const val ENGINE = 4

    /** [prefs]' chosen models of [kind]'s default chain, one per step at most; empty while image processing is off. */
    fun chosen(prefs: Prefs, kind: ChainKind = ChainKind.OTHER): List<AiModel> =
        if (!prefs.aiEnabled) emptyList() else AiPicks.of(prefs, kind).models

    /**
     * The picks a book of [kind] goes by, whether image processing is on or not ([runs]): its [own]
     * when it has them, else its [folder]'s, over [kind]'s default chain.
     */
    fun picks(prefs: Prefs, own: AiPicks?, kind: ChainKind = ChainKind.OTHER, folder: AiPicks? = null): AiPicks {
        val default = AiPicks.of(prefs, kind)
        return (own ?: folder)?.over(default) ?: default
    }

    /** True when a book with these [own] picks (null: none) runs its chain now: only picks made for the book run while image processing is off. */
    fun runs(prefs: Prefs, own: AiPicks?): Boolean = prefs.aiEnabled || own?.pauses == false

    /** The models a book's pages go through: its [picks] while it [runs] them. */
    fun forBook(prefs: Prefs, own: AiPicks?, kind: ChainKind = ChainKind.OTHER, folder: AiPicks? = null): List<AiModel> =
        if (runs(prefs, own)) picks(prefs, own, kind, folder).models else emptyList()

    /** The picks a book of [kind] in a folder with [folder]'s starts from when given its own: those it runs now, none while image processing is off. */
    fun startingPicks(prefs: Prefs, kind: ChainKind = ChainKind.OTHER, folder: AiPicks? = null): AiPicks =
        if (prefs.aiEnabled) picks(prefs, null, kind, folder) else AiPicks.NONE

    /** True when neither a default chain nor any of [others], which run only while image processing is on too, picks a model: it has nothing to run. */
    fun noneChosen(prefs: Prefs, others: List<AiPicks> = emptyList()): Boolean =
        (ChainKind.entries.map { AiPicks.of(prefs, it) } + others).all { it.models.isEmpty() }

    /**
     * What identifies [models]' output: the [ENGINE], then each model's id and its files'
     * checksums ([AiModel.fingerprint]), and its 2x choice's after ">" ([Models.twoX]),
     * so a model replaced never shows pages its old files made.
     */
    fun signature(models: List<AiModel>): String =
        "e$ENGINE;" + models.joinToString(";") { m -> "${m.id}:${m.fingerprint}" + (Models.twoX(m)?.let { ">${it.fingerprint}" } ?: "") }

    /** [models]' time together for a page ([AiModel.pageMs]). */
    fun pageMs(models: List<AiModel>): Long = models.sumOf { it.pageMs }

    /**
     * True for a chain that takes [pageMs] a page, past [ModelCatalog.MAX_PAGE_MS] (where the
     * load bar turns red, [AiLoad.HEAVY_MS]): each page takes long and costs battery, and the
     * reader may run past even the longer time it gives such a chain ([ReaderAi.limitsFor]) and
     * show it without AI.
     */
    fun slow(pageMs: Long): Boolean = pageMs > ModelCatalog.MAX_PAGE_MS
}
