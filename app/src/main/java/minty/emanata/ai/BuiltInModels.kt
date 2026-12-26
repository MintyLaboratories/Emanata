package minty.emanata.ai

/**
 * A filter the app runs itself, with nothing to download: [name] for people, at [step], [scale]
 * times larger out than in, on the whole page. [variant]: the [DeJpeg] filter it runs, on pages decoded at full size whose file is a JPEG or holds one, only
 * ([jpegOnly]; its tables tell it how: [PageTables]); null for others. [pageMs]: just above the medians of the
 * filter alone on a 1000 x 1500 page, with the reference tablet's CPU (bench build, thermal status 0,
 * medians of 24 pages: the three de-JPEG filters 207 to 223 ms, one time for all three; of 10, Quick Descreen 183 ms;
 * xBRZ by the debug build alone, its bounds are estimates from that: docs/ai-engine.md).
 * [version] keys the pages it made with its [id] ([fingerprint]): a change to the filter, or to the pages it runs on, bumps it.
 */
data class BuiltInModel internal constructor(
    override val id: String,
    override val name: String,
    override val step: AiStep,
    override val pageMs: Long,
    val version: Int,
    val blurb: ModelBlurb,
    internal val variant: DeJpeg.Variant? = null,
    override val scale: Int = 1
) : AiModel {
    val jpegOnly: Boolean get() = variant != null

    override val bytes: Long get() = 0

    override val neural: Boolean get() = false

    override val fingerprint: String get() = "builtin$version"
}

/**
 * The filters built into the app: at Artifact removal the light de-JPEG filters ([DeJpeg]), on
 * the CPU, which run only on JPEG pages, or JPEG XL holding a JPEG, decoded at full size (other pages skip them); at
 * Descreen the classical descreen ([QUICK_DESCREEN]); at Upscale xBRZ, for pixel art
 * ([PixelArt]), on the CPU, only ever picked by the user: nothing tells pixel art from other pages.
 */
object BuiltInModels {
    /** The de-JPEG filters' page time, shared so that pickers keep them in their order here. */
    private const val JPEG_MS = 230L

    /** Little blur: texture half cleaned. Keeps the id of the single filter it replaced, so a pick of that one is this one. */
    val QUICK = BuiltInModel("quick-jpeg-cleanup", "Emanata Quick", AiStep.ARTIFACTS, pageMs = JPEG_MS, version = 4, blurb = ModelBlurb.JPEG_QUICK, variant = DeJpeg.Variant.HALF)

    /** [QUICK] with manga's grayed whites stretched back to white. */
    val QUICK_MANGA = BuiltInModel("quick-jpeg-manga", "Emanata Quick Manga", AiStep.ARTIFACTS, pageMs = JPEG_MS, version = 2, blurb = ModelBlurb.JPEG_QUICK_MANGA, variant = DeJpeg.Variant.MANGA)

    /** Smooths everything: for simple, heavily artifacted art. */
    val QUICK_STRONG = BuiltInModel("quick-jpeg-smooth", "Emanata Quick Strong", AiStep.ARTIFACTS, pageMs = JPEG_MS, version = 2, blurb = ModelBlurb.JPEG_QUICK_STRONG, variant = DeJpeg.Variant.SMOOTH)

    /**
     * The classical descreen ([QuickDescreen]), GPU passes after a screen search on the CPU, at
     * Descreen. A page with no print screen, or that the GPU fails, passes as it is. Not for devices without OpenGL ES 3.1 ([DeviceModels]).
     */
    val QUICK_DESCREEN = BuiltInModel("quick-descreen", "Emanata Quick Descreen", AiStep.DESCREEN, pageMs = 190, version = 3, blurb = ModelBlurb.QUICK_DESCREEN)

    /** xBRZ to twice the page's size, whatever its art was enlarged by before ([PixelArt.cells]). */
    val XBRZ_2X = BuiltInModel("xbrz-2x", "xBRZ 2×", AiStep.UPSCALE, pageMs = 500, version = 1, blurb = ModelBlurb.PIXEL_ART, scale = 2)

    /** xBRZ to four times the page's size; [XBRZ_2X] where that passes the output cap. */
    val XBRZ_4X = BuiltInModel("xbrz-4x", "xBRZ 4×", AiStep.UPSCALE, pageMs = 1_000, version = 1, blurb = ModelBlurb.PIXEL_ART, scale = 4)

    val all: List<BuiltInModel> = listOf(QUICK, QUICK_MANGA, QUICK_STRONG, QUICK_DESCREEN, XBRZ_2X, XBRZ_4X)

    fun byId(id: String?): BuiltInModel? = all.firstOrNull { it.id == id }

    /** [m]'s 2x choice when it is built in ([Models.twoX]); null without one. */
    fun twoX(m: AiModel): BuiltInModel? = XBRZ_2X.takeIf { m == XBRZ_4X }

    /** [step]'s filters. */
    fun forStep(step: AiStep): List<BuiltInModel> = all.filter { it.step == step }
}
