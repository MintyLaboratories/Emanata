package minty.emanata.ai

import java.io.File
import java.util.Properties

/** A model a step can run: from the catalog ([CatalogModel]), a shader chain ([ShaderModel]), or imported by the user ([UserModel]). */
sealed interface AiModel {
    val id: String
    val name: String
    val step: AiStep

    /** Times larger out than in. */
    val scale: Int

    /**
     * Its time for a synthetic 1000 x 1500 page at its own scale: for catalog models
     * ([CatalogModel.pageMs]) and shader chains ([ShaderModel.pageMs]), started cool on the
     * reference tablet's GPU, in the tiles picked for them there; for built-in filters
     * ([BuiltInModel.pageMs]), upper bounds for the reference tablet's CPU, some only estimated; for imported ones,
     * measured once on this device as it was taken in, at the heat the device had then
     * ([UserModel.pageHeadroom]), so rougher. [PageTimes] scales each basis apart.
     */
    val pageMs: Long

    /**
     * Its time for that page while reading on the reference tablet, where timed; null for others.
     * The reader's smaller tiles and background priority are in it, so it never scales by a pace
     * learned in the reader as [pageMs] does ([PageTimes.estimate]).
     */
    val readingMs: Long? get() = null

    /** A page's time while reading as known before any is learned here: [readingMs], else [pageMs]. */
    val statedMs: Long get() = readingMs ?: pageMs

    /** Bytes of its files. */
    val bytes: Long

    /** What identifies its files' content, part of the key of every page it made ([AiChain.signature]). */
    val fingerprint: String

    /** True for a neural network, as every model is but the app's own filters. */
    val neural: Boolean get() = true

    /** True when a page takes it [ModelCatalog.SIMPLE_HIDES_PAGE_MS] or longer ([statedMs]): Keep it simple hides it. */
    val slow: Boolean get() = statedMs >= ModelCatalog.SIMPLE_HIDES_PAGE_MS

    /** [pageMs] in whole seconds. */
    val pageSeconds: Long get() = (pageMs + 500) / 1000

    /** Its place among the sizes of one network ([ModelLevel]); null for a model that comes in one size. */
    val level: ModelLevel? get() = null
}

/**
 * A model's place in a family: the same network in sizes, lightest first ([names]), this one
 * at [index]. The family is [family] (an id shared by its levels), shown as [familyName].
 */
data class ModelLevel(val family: String, val familyName: String, val index: Int, val names: List<String>) {
    init {
        require(index in names.indices) { "Level $index of ${names.size}" }
    }

    /** The level's own name, as the family names its sizes. */
    val name: String get() = names[index]
}

/**
 * A model the user imported ([ModelImports]): ncnn files they converted elsewhere, named by
 * them, run at the [step] they chose, its [scale] and [pageMs] measured on this device when
 * it was taken in, the latter at thermal headroom [pageHeadroom] (NaN: unknown). No license
 * or source is known or claimed.
 */
data class UserModel(
    override val id: String,
    override val name: String,
    override val step: AiStep,
    override val scale: Int,
    override val pageMs: Long,
    val paramBytes: Long,
    val binBytes: Long,
    val paramSha256: String,
    val binSha256: String,
    val pageHeadroom: Float = Float.NaN
) : AiModel {
    override val bytes: Long get() = paramBytes + binBytes

    override val fingerprint: String get() = "${paramSha256.take(16)}:${binSha256.take(16)}"

    /** As kept beside its files. */
    internal fun toProperties() = Properties().apply {
        setProperty(NAME, name)
        setProperty(STEP, step.key)
        setProperty(SCALE, scale.toString())
        setProperty(PAGE_MS, pageMs.toString())
        setProperty(PARAM_SHA, paramSha256)
        setProperty(BIN_SHA, binSha256)
        if (!pageHeadroom.isNaN()) setProperty(PAGE_HEADROOM, pageHeadroom.toString())
    }

    companion object {
        private const val NAME = "name"
        private const val STEP = "step"
        private const val SCALE = "scale"
        private const val PAGE_MS = "pageMs"
        private const val PARAM_SHA = "paramSha256"
        private const val BIN_SHA = "binSha256"
        private const val PAGE_HEADROOM = "pageHeadroom"

        /** The longest name kept. */
        const val MAX_NAME = 60

        /** The model kept in [dir] as [p], its files [param] and [bin]; null when anything is missing or unreadable. */
        internal fun from(dir: File, p: Properties, param: File, bin: File): UserModel? {
            val name = p.getProperty(NAME)?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val step = AiStep.entries.firstOrNull { it.key == p.getProperty(STEP) } ?: return null
            val scale = p.getProperty(SCALE)?.toIntOrNull()?.takeIf { it >= 1 } ?: return null
            val pageMs = p.getProperty(PAGE_MS)?.toLongOrNull()?.takeIf { it >= 0 } ?: return null
            val paramSha = p.getProperty(PARAM_SHA) ?: return null
            val binSha = p.getProperty(BIN_SHA) ?: return null
            if (!param.isFile || !bin.isFile) return null
            val headroom = p.getProperty(PAGE_HEADROOM)?.toFloatOrNull() ?: Float.NaN
            return UserModel(dir.name, name, step, scale, pageMs, param.length(), bin.length(), paramSha, binSha, headroom)
        }
    }
}

/** The models the user imported, as last read from the store ([load]); any thread. */
object UserModels {
    @Volatile
    var all: List<UserModel> = emptyList()
        private set

    /** Reads the imported models from [store] again. Blocking (a few small files). */
    fun load(store: ModelStore) {
        all = store.userModels()
    }

    fun byId(id: String?): UserModel? = if (id == null) null else all.firstOrNull { it.id == id }
}

/** Every model a step can run: the catalog's, its shader chains ([ShaderCatalog]), then the user's imported ones ([UserModels]). */
object Models {
    fun all(): List<AiModel> = BuiltInModels.all + ModelCatalog.jpegLevels + ModelCatalog.all + ShaderCatalog.all + UserModels.all

    fun byId(id: String?): AiModel? =
        BuiltInModels.byId(id) ?: ModelCatalog.jpegLevels.firstOrNull { it.id == id } ?: ModelCatalog.byId(id) ?: ShaderCatalog.byId(id) ?: UserModels.byId(id)

    /** The model [id] picked at [step]; null for none, for an id no model has or of another step, and for one this device can't run ([DeviceModels]). */
    fun at(step: AiStep, id: String?): AiModel? = byId(id)?.takeIf { it.step == step && DeviceModels.runs(it) }

    /**
     * [m]'s 2x choice: the same network, or built-in scaler, at 2x, run in its place on a page
     * whose output at its own scale would pass the output cap ([AiPages.steps]); null for a model without one.
     */
    fun twoX(m: AiModel): AiModel? = BuiltInModels.twoX(m) ?: ModelCatalog.twoX(m)

    /** [step]'s models: the built-in filters, the catalog's sets in levels, its models in order, its shader chains, then the imported ones. */
    fun forStep(step: AiStep): List<AiModel> =
        BuiltInModels.forStep(step) + ModelCatalog.jpegLevels.filter { it.step == step } + ModelCatalog.forStep(step) + ShaderCatalog.forStep(step) +
            UserModels.all.filter { it.step == step }

    /**
     * [step]'s models a picker offers, fastest first by [pageMs] ([bySpeed]): every imported one first
     * (the user took it in themselves, slow or not), then the built-in ones, the catalog's sets in levels and
     * models ([ModelCatalog.offered]) and its shader chains, every level; each group fastest first.
     * Artifact removal's shader chains (Anime4K Restore, not JPEG cleanups) form a group of their own, after the cleanups.
     * One this device can't run ([DeviceModels]) is among them, for the picker to say so.
     */
    fun offered(step: AiStep, keepSimple: Boolean, current: String?, pageMs: (AiModel) -> Long = AiModel::statedMs): List<AiModel> {
        val shaders = ShaderCatalog.forStep(step)
        val shadersApart = step == AiStep.ARTIFACTS
        return bySpeed(UserModels.all.filter { it.step == step }, pageMs) +
            bySpeed(
                BuiltInModels.forStep(step) + ModelCatalog.jpegLevels.filter { it.step == step } + ModelCatalog.offered(step, keepSimple, current) +
                    (if (shadersApart) emptyList() else shaders),
                pageMs
            ) +
            (if (shadersApart) bySpeed(shaders, pageMs) else emptyList())
    }

    /**
     * [models] fastest first by their page times [pageMs] (pickers pass this device's,
     * [PageTimes.estimate]); equal times keep their order in [models], and models of unknown
     * time (0 or less) go last, in their order.
     */
    fun bySpeed(models: List<AiModel>, pageMs: (AiModel) -> Long): List<AiModel> =
        models.map { it to pageMs(it) }.sortedBy { (_, ms) -> if (ms > 0) ms else Long.MAX_VALUE }.map { it.first }
}
