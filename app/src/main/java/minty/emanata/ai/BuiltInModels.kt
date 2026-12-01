package minty.emanata.ai

/**
 * A filter the app runs itself on the CPU, with nothing to download: [name] for people, at
 * [step], 1x. [pageMs]: estimated for a 1000 x 1500 page on the reference tablet until
 * measured. [version] keys the pages it made ([fingerprint]): a change to the filter bumps it.
 */
data class BuiltInModel(
    override val id: String,
    override val name: String,
    override val step: AiStep,
    override val pageMs: Long,
    val version: Int,
    val blurb: ModelBlurb
) : AiModel {
    override val scale: Int get() = 1

    override val bytes: Long get() = 0

    override val fingerprint: String get() = "builtin$version"
}

/** The filters built into the app. */
object BuiltInModels {
    /**
     * The light de-JPEG filter ([DeJpeg]): Artifact removal's default. Runs only on JPEG pages
     * decoded at full size; other pages skip it.
     */
    val JPEG_CLEANUP = BuiltInModel("quick-jpeg-cleanup", "Quick JPEG cleanup", AiStep.ARTIFACTS, pageMs = 400, version = 1, blurb = ModelBlurb.JPEG_CLEANUP)

    val all: List<BuiltInModel> = listOf(JPEG_CLEANUP)

    fun byId(id: String?): BuiltInModel? = all.firstOrNull { it.id == id }

    /** [step]'s filters. */
    fun forStep(step: AiStep): List<BuiltInModel> = all.filter { it.step == step }
}
