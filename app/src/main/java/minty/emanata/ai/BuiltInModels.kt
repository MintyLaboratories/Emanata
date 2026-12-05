package minty.emanata.ai

/**
 * A filter the app runs itself, with nothing to download: [name] for people, at [step], 1x, on
 * the whole page. [jpegOnly]: it runs on JPEG pages decoded at full size only (the file's
 * tables tell it how). [pageMs]: estimated for a 1000 x 1500 page on the reference tablet until
 * measured. [version] keys the pages it made ([fingerprint]): a change to the filter bumps it.
 */
data class BuiltInModel(
    override val id: String,
    override val name: String,
    override val step: AiStep,
    override val pageMs: Long,
    val version: Int,
    val blurb: ModelBlurb,
    val jpegOnly: Boolean = false
) : AiModel {
    override val scale: Int get() = 1

    override val bytes: Long get() = 0

    override val fingerprint: String get() = "builtin$version"
}

/** The filters built into the app. */
object BuiltInModels {
    /**
     * The light de-JPEG filter ([DeJpeg]), on the CPU, at Artifact removal. Runs only on JPEG
     * pages decoded at full size; other pages skip it.
     */
    val JPEG_CLEANUP = BuiltInModel("quick-jpeg-cleanup", "Quick JPEG cleanup", AiStep.ARTIFACTS, pageMs = 400, version = 2, blurb = ModelBlurb.JPEG_CLEANUP, jpegOnly = true)

    /**
     * The classical descreen ([QuickDescreen]), GPU passes after a screen search on the CPU, at
     * Descreen. A page with no print screen, or where the GPU cannot run it, passes as it is.
     */
    val QUICK_DESCREEN = BuiltInModel("quick-descreen", "Emanata Quick Descreen", AiStep.DESCREEN, pageMs = 200, version = 3, blurb = ModelBlurb.QUICK_DESCREEN)

    val all: List<BuiltInModel> = listOf(JPEG_CLEANUP, QUICK_DESCREEN)

    fun byId(id: String?): BuiltInModel? = all.firstOrNull { it.id == id }

    /** [step]'s filters. */
    fun forStep(step: AiStep): List<BuiltInModel> = all.filter { it.step == step }
}
