package minty.emanata.ai

/**
 * A filter the app runs itself on the CPU, with nothing to download: [name] for people, at
 * [step], 1x. [pageMs]: estimated for a 1000 x 1500 page on the reference tablet until
 * measured. [version] keys the pages it made ([fingerprint]), unique across the built-in filters:
 * a change to a filter takes a number none has used. [variant]: how [DeJpeg] runs.
 */
data class BuiltInModel internal constructor(
    override val id: String,
    override val name: String,
    override val step: AiStep,
    override val pageMs: Long,
    val version: Int,
    val blurb: ModelBlurb,
    internal val variant: DeJpeg.Variant
) : AiModel {
    override val scale: Int get() = 1

    override val bytes: Long get() = 0

    override val fingerprint: String get() = "builtin$version"
}

/** The filters built into the app. */
object BuiltInModels {
    /*
     * The light de-JPEG filters ([DeJpeg]), at Artifact removal. They run only on JPEG pages
     * decoded at full size; other pages skip them.
     */

    /** Little blur: texture half cleaned. Keeps the id of the single filter it replaced, so a pick of that one is this one. */
    val QUICK = BuiltInModel("quick-jpeg-cleanup", "Emanata Quick", AiStep.ARTIFACTS, pageMs = 400, version = 3, blurb = ModelBlurb.JPEG_QUICK, variant = DeJpeg.Variant.HALF)

    /** [QUICK] with manga's grayed whites stretched back to white. */
    val QUICK_MANGA = BuiltInModel("quick-jpeg-manga", "Emanata Quick Manga", AiStep.ARTIFACTS, pageMs = 400, version = 4, blurb = ModelBlurb.JPEG_QUICK_MANGA, variant = DeJpeg.Variant.MANGA)

    /** Smooths everything: for simple, heavily artifacted art. */
    val QUICK_SMOOTH = BuiltInModel("quick-jpeg-smooth", "Emanata Quick Smooth", AiStep.ARTIFACTS, pageMs = 400, version = 1, blurb = ModelBlurb.JPEG_QUICK_SMOOTH, variant = DeJpeg.Variant.SMOOTH)

    val all: List<BuiltInModel> = listOf(QUICK, QUICK_MANGA, QUICK_SMOOTH)

    fun byId(id: String?): BuiltInModel? = all.firstOrNull { it.id == id }

    /** [step]'s filters. */
    fun forStep(step: AiStep): List<BuiltInModel> = all.filter { it.step == step }
}
