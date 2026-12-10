package minty.emanata.ai

/** A step of AI processing; pages go through the chosen steps in this order. */
enum class AiStep(val key: String) {
    /** Removes compression artifacts (JPEG blocks and ringing), at 1x. */
    ARTIFACTS("artifacts"),

    /** Removes halftone screens (the dots of print), at 1x. */
    DESCREEN("descreen"),

    /** Enlarges the page. */
    UPSCALE("upscale")
}

/**
 * Whose models these are and the terms they are used under, as shown in About: [title], by
 * [author], under [license], from [url]; [texts] are the license files under
 * `assets/licenses/`. Their files download from [repository]; [conversion], where set, says
 * the files are a conversion made for the app and where its source is.
 */
enum class ModelSource(
    val title: String,
    val author: String,
    val license: String,
    val url: String,
    val texts: List<String>,
    val repository: String = ModelCatalog.REPOSITORY,
    val conversion: String? = null
) {
    OPENCOMIC(
        "OpenComic AI", "Oleguer Llopart Mora", "CC BY 4.0", "https://github.com/ollm/opencomic-ai-training",
        listOf("opencomic-ai-models.txt", "cc-by-4.0.txt")
    ),
    REAL_ESRGAN(
        "Real-ESRGAN", "Xintao Wang; ncnn conversion by Xintao Wang and nihui", "BSD 3-Clause License", "https://github.com/xinntao/Real-ESRGAN",
        listOf("real-esrgan.txt")
    ),
    WAIFU2X(
        "waifu2x", "nagadomi; ncnn conversion by nihui", "MIT License", "https://github.com/nagadomi/waifu2x",
        listOf("waifu2x.txt")
    ),
    HELAMAN(
        "Helaman's models", "Philip Hofmann (Helaman)", "CC BY 4.0", "https://github.com/Phhofm/models",
        listOf("cc-by-4.0.txt")
    ),
    CUNNY(
        "CuNNy", "funnyplanter", "LGPL 3.0 or later", "https://github.com/funnyplanter/CuNNy",
        listOf("cunny.txt", "lgpl-3.0.txt", "gpl-3.0.txt"), ModelCatalog.HOSTED_REPOSITORY,
        "ncnn conversions of the mpv shaders CuNNy-<size>-DS, made for this app: the same weights, with RGB in and out " +
            "and edges repeated before every layer. Their source, the unmodified shaders and the conversion scripts, is " +
            "in the same repository at the same revision."
    ),
    ARTCNN(
        "ArtCNN", "João Chrisóstomo (Artoriuz)", "MIT License", "https://github.com/Artoriuz/ArtCNN",
        listOf("artcnn.txt"), ModelCatalog.HOSTED_REPOSITORY,
        "ncnn conversions of the ONNX releases of ArtCNN C4F16 DS and C4F32 DS, made for this app: the same weights, " +
            "with RGB in and out. The originals and the conversion scripts are in the same repository at the same revision."
    ),
    WAIFU2X_VGG7(
        "waifu2x vgg_7", "nagadomi", "MIT License", "https://github.com/nagadomi/waifu2x",
        listOf("waifu2x-vgg7.txt"), ModelCatalog.HOSTED_REPOSITORY,
        "ncnn conversions of waifu2x's vgg_7 art noise models (JSON), made for this app: the same weights. The originals " +
            "and the conversion script are in the same repository at the same revision."
    ),
    ANIME4K(
        "Anime4K", "bloc97", "MIT License", "https://github.com/bloc97/Anime4K",
        listOf("anime4k.txt"), ShaderCatalog.REPOSITORY
    );

    /** The catalog's models from this source, sets in levels and shader chains included. */
    val models: List<AiModel>
        get() = ModelCatalog.jpegLevels.filter { it.source == this } + ModelCatalog.all.filter { it.source == this } +
            ShaderCatalog.all.filter { it.source == this }
}

/** What a model does to a page, in a few words shown beside it where it is picked ([CatalogModel.blurb], [ShaderModel.blurb]). */
enum class ModelBlurb {
    WAIFU2X,
    WAIFU2X_DENOISE,
    OPENCOMIC_UPSCALE,
    REAL_ESRGAN_ANIME,
    DESCREEN_V2,
    DESCREEN_V3,
    ARTIFACT_REMOVAL,
    ARTIFACT_REMOVAL_V3,
    JPEG_QUICK,
    JPEG_QUICK_MANGA,
    JPEG_QUICK_SMOOTH,
    QUICK_DESCREEN,
    WAIFU2X_ART,
    WAIFU2X_ART_AUTO,
    LSDIR,
    CUNNY,
    ARTCNN,
    ANIME4K_A,
    ANIME4K_B,
    ANIME4K_C,
    ANIME4K_UPSCALE,
    ANIME4K_UPSCALE_DENOISE,
    ANIME4K_RESTORE,
    ANIME4K_RESTORE_SOFT
}

/**
 * A 1x model run untiled where a page fits ([Sessions.attempt]): one whose reach, [reach] input
 * pixels, is too wide for the usual tiles. Its tiles, for pages past the GPU's memory, keep
 * that much margin.
 */
data class Untiled(val reach: Int)

/** One file of a model: stored as [name], downloaded from [url], [bytes] long with SHA-256 [sha256] (lowercase hex). */
data class ModelFile(val name: String, val url: String, val bytes: Long, val sha256: String)

/** Files downloaded together into one folder of [ModelStore], named by [id]: [files], fetched in order. */
interface FileSet {
    val id: String
    val files: List<ModelFile>

    /** Bytes to download. */
    val bytes: Long get() = files.sumOf { it.bytes }
}

/**
 * A model the app offers to download: [name] for people, run at [step], [scale] times larger
 * out than in, from [source]. Its ncnn files are [param] and [bin]. [pageMs]: its time for a
 * synthetic 1000 x 1500 page on the reference tablet's GPU, at its own scale, started cool, in
 * the tiles the reader picks for it there ([tiles]; where its picks differ, the slower).
 * [blurb]: what it does, where known. [tiles]: the GPU tile sizes each device chooses among
 * for it by timing ([TileTuning]), where they fit; empty: [TileSizing.DEFAULT_MAX] at most, or
 * for an [untiled] model the largest of [TileSizing.SIZES] that fits.
 * [level]: its size in a family of one network's sizes; null for a model in one size.
 * [untiled]: run untiled where a page fits; null for tiles always.
 */
data class CatalogModel(
    override val id: String,
    override val name: String,
    override val step: AiStep,
    override val scale: Int,
    val source: ModelSource,
    val param: ModelFile,
    val bin: ModelFile,
    override val pageMs: Long = 0,
    val blurb: ModelBlurb? = null,
    val tiles: List<Int> = TileSizing.CANDIDATES,
    override val level: ModelLevel? = null,
    val untiled: Untiled? = null
) : AiModel, FileSet {
    override val files: List<ModelFile> get() = listOf(param, bin)

    /** Bytes to download. */
    override val bytes: Long get() = param.bytes + bin.bytes

    override val fingerprint: String get() = "${param.sha256.take(16)}:${bin.sha256.take(16)}"
}

/**
 * A model the app runs for itself, not on pages: [name] for people, its ncnn files [param] and
 * [bin], downloaded into [ModelStore] like the catalog's models.
 */
data class ToolModel(override val id: String, val name: String, val param: ModelFile, val bin: ModelFile) : FileSet {
    override val files: List<ModelFile> get() = listOf(param, bin)
}

/**
 * The models the app offers: ncnn conversions that load and run in the tile engine
 * ([Sessions]) and, started cool (thermal headroom below 0.7), take a synthetic 1000 x 1500
 * page through in at most [MAX_PAGE_MS] on the reference tablet's GPU ([CatalogModel.pageMs];
 * warm, up to about 1.5 times as long, within [PageLimits.DEFAULT_TIMEOUT_MS]; in the reader, at
 * background priority, a page may take [ReaderAi.WARM] times as long), under licenses
 * that let a free app download and run them (with attribution in About). All are fetched unchanged from
 * a pinned revision ([ModelSource.repository]): OpenComic AI's model repository, or, for
 * conversions made for the app, [HOSTED_REPOSITORY]; so their checksums hold. Pickers list
 * models fastest first ([Models.bySpeed]); models of equal time keep this order: the default
 * first, the faithful before the enhancing, the slow ([CatalogModel.slow]) last.
 */
object ModelCatalog {
    /** The repository the files come from, and the commit they are fetched at. */
    const val REPOSITORY = "https://github.com/ollm/opencomic-ai-models"
    const val COMMIT = "334cc9806f22110633989fe2e8f341872dfa5477"
    const val BASE = "https://raw.githubusercontent.com/ollm/opencomic-ai-models/$COMMIT/models/"

    /** The repository of conversions made for the app, with their sources, and the revision they are fetched at. */
    const val HOSTED_REPOSITORY = "https://huggingface.co/MadameMinty/Emanata"
    const val HOSTED_REVISION = "463aa564f2700ca8cf31cffbda36ae29fcd769fe"
    const val HOSTED_BASE = "$HOSTED_REPOSITORY/resolve/$HOSTED_REVISION/"

    private fun file(path: String, bytes: Long, sha256: String) = ModelFile(path.substringAfterLast('/'), BASE + path, bytes, sha256)

    private fun hosted(path: String, bytes: Long, sha256: String) = ModelFile(path.substringAfterLast('/'), HOSTED_BASE + path, bytes, sha256)

    /**
     * ArtCNN DS's sizes, lightest first: 4 blocks of 16 or 32 filters. Page times in the tiles
     * the reader's tile timing ([TileTiming]) picked in two tunings, the slower where picks
     * differed (bench build, GPU fp16, thermal status 0, median of 10 pages of 1000x1500): C4F16
     * 2.03 s (picked 384 and 512 px tiles: 1.05 to 2.03 s), C4F32 2.06 s (512 and 192 px: 1.60
     * to 2.06 s).
     */
    val ARTCNN_LEVELS = listOf("C4F16", "C4F32")

    /**
     * CuNNy DS's sizes, lightest first: upstream's two fast ones, then layers x channels, each
     * about twice the work per pixel of the one before (from 1,500 to 75,000 multiply-adds).
     * Timed as [ARTCNN_LEVELS] are: faster 0.71 s (384 px), fast 0.83 (384), 4x12 1.05 (384),
     * 4x16 1.23 (384 and 512: 1.13 to 1.23 s), 4x24 1.45 (192 and 512: 1.42 to 1.45), 4x32 1.49
     * (512), 8x32 3.30 (256, timed before [TileTiming.TIMED_MS]; since, picks of 512 and 192 px
     * ran 2.35 to 3.39 s). Picks differ where sizes run a page within about 10 % of each other
     * or the GPU's clock at a size differs from run to run. 8x32 runs a page in 1.2 to 2.4 s in
     * 384 px tiles, but its timing finds those tiles at 170 to 230 ms, the GPU clocked lower
     * than for pages. Within [TileTiming.TIMED_MS] 384 px is picked and its pages hold it to
     * [TileTiming.TILE_MS] ([TileChoice.proving]); in one session its pages then had the sizes
     * timed again for 512 px ([TileTiming.roomGrew]), picked at 200 ms with 205 ms tiles in
     * pages (before pages held such a pick to [TileTiming.TILE_MS]). Past it, 384 px goes on
     * trial; within it but behind a 192 px timing faster than its pages, 512 px goes on trial and
     * failed (178 to 205 ms a tile in pages).
     */
    val CUNNY_LEVELS = listOf("faster", "fast", "4x12", "4x16", "4x24", "4x32", "8x32")

    /** ArtCNN [level] DS 2×, at [level] of [ARTCNN_LEVELS], its ncnn files [param] and [bin]. */
    private fun artcnn(level: String, param: ModelFile, bin: ModelFile, pageMs: Long) = CatalogModel(
        "artcnn-${level.lowercase()}-ds", "ArtCNN $level DS 2×", AiStep.UPSCALE, 2, ModelSource.ARTCNN, param, bin,
        pageMs = pageMs, blurb = ModelBlurb.ARTCNN, level = ModelLevel("artcnn-ds", "ArtCNN 2×", ARTCNN_LEVELS.indexOf(level), ARTCNN_LEVELS)
    )

    /** CuNNy [level] DS 2× with edges repeated before every layer, at [level] of [CUNNY_LEVELS], its ncnn files [param] and [bin]. */
    private fun cunny(level: String, param: ModelFile, bin: ModelFile, pageMs: Long) = CatalogModel(
        "cunny-$level-ds-rp", "CuNNy $level DS 2×", AiStep.UPSCALE, 2, ModelSource.CUNNY, param, bin,
        pageMs = pageMs, blurb = ModelBlurb.CUNNY, level = ModelLevel("cunny-ds", "CuNNy 2×", CUNNY_LEVELS.indexOf(level), CUNNY_LEVELS)
    )

    /**
     * waifu2x vgg_7 art noise [level] 1×, its ncnn files [param] and [bin]: 7 unpadded
     * convolutions, so a tile loses 7 px a side. [pageMs] estimated from its work per pixel
     * (half the OpenComic artifact removal's) until timed on the reference tablet.
     */
    private fun vgg7(level: Int, param: ModelFile, bin: ModelFile) = CatalogModel(
        "waifu2x-vgg7-art-noise$level", "waifu2x vgg_7 art, noise $level", AiStep.ARTIFACTS, 1, ModelSource.WAIFU2X_VGG7, param, bin,
        pageMs = 3_200, blurb = ModelBlurb.WAIFU2X_ART
    )

    private const val VGG7_PARAM = "85c461e772dae8f950af5146f5b3612eb932f1047f2b9994a7051d90caea636d"

    /** waifu2x vgg_7 art's noise levels, weakest first. */
    val VGG7_LEVELS: List<CatalogModel> = listOf(
        "29a3d3790913a57c7c4394727c5c7b35f755e097505fd4a25d50545c684e7bc9",
        "f57387ddbf1c1792432d2590a31c7a9a5a0014557ebdd3e782d45a357c599f58",
        "41ca84e9b4bbbe7cc85d2d701089cd1863bd1183b0b2325c337c5862e011ce3a",
        "39bb3b78c08e71c3ba0c203e3108f44dd944a631fd772a5c5564175cf7893284"
    ).mapIndexed { n, bin ->
        vgg7(
            n,
            hosted("waifu2x-vgg7-art/waifu2x-vgg7-art-noise$n.param", 703, VGG7_PARAM),
            hosted("waifu2x-vgg7-art/waifu2x-vgg7-art-noise$n.bin", 1_161_896, bin)
        )
    }

    /**
     * waifu2x vgg_7 art at the noise level each page's JPEG quality calls for: 0 from quality
     * 80, 1 from 60, 2 from 40, 3 below; 1 for other formats (from PC tests at qualities 85, 70
     * and 50, where those levels did best).
     */
    val VGG7_AUTO = JpegLevelModel(
        "waifu2x-vgg7-art-auto", "waifu2x vgg_7 art, noise level by JPEG quality", AiStep.ARTIFACTS, ModelSource.WAIFU2X_VGG7,
        VGG7_LEVELS, minQuality = listOf(80, 60, 40), otherLevel = 1, version = 1, blurb = ModelBlurb.WAIFU2X_ART_AUTO
    )

    /** The models whose level each page's JPEG quality picks. */
    val jpegLevels: List<JpegLevelModel> = listOf(VGG7_AUTO)

    val all: List<CatalogModel> = VGG7_LEVELS + listOf(
        CatalogModel(
            "opencomic-ai-artifact-removal-compact-v2", "OpenComic AI Artifact Removal Fast v2", AiStep.ARTIFACTS, 1, ModelSource.OPENCOMIC,
            file("artifact-removal/models/opencomic-ai-artifact-removal-compact-v2.param", 2875, "0c40c98b871c693facbd34d01f44753ef25a00bd76d4b150b3983a16307d178e"),
            file("artifact-removal/models/opencomic-ai-artifact-removal-compact-v2.bin", 1195348, "319f91018d86181803ca9b51bbaeb954519f20d5028c9f6236b8010f4b91c500"),
            pageMs = 5_100,
            blurb = ModelBlurb.ARTIFACT_REMOVAL
        ),
        // Reach 90-120 px (24 blocks at a quarter of the size, after a pixel unshuffle): untiled where a page fits.
        // pageMs: a page in one go; a page past one GPU buffer runs in a few pieces ([Session.pieces]); in 512 px tiles with the 120 px margin a page takes about 4 times as long.
        CatalogModel(
            "opencomic-ai-artifact-removal-balanced-v3-ps", "OpenComic AI Artifact Removal Balanced v3", AiStep.ARTIFACTS, 1, ModelSource.OPENCOMIC,
            file("artifact-removal/models/opencomic-ai-artifact-removal-balanced-v3-ps.param", 34_114, "5a2be4c0f4b55fdf5aa325ec7549d07e843d9c2e3ef88eb5432f92221120c858"),
            file("artifact-removal/models/opencomic-ai-artifact-removal-balanced-v3-ps.bin", 8_435_508, "d17639ba6b5e1a38d5de2b1699dedccbd43f970b892ba82b0d3245790dd526db"),
            pageMs = 3_000,
            blurb = ModelBlurb.ARTIFACT_REMOVAL_V3,
            tiles = emptyList(),
            untiled = Untiled(reach = 120)
        ),
        CatalogModel(
            "opencomic-ai-descreen-hard-compact-v2", "OpenComic AI Descreen Hard Fast v2", AiStep.DESCREEN, 1, ModelSource.OPENCOMIC,
            file("descreen/models/opencomic-ai-descreen-hard-compact-v2.param", 2875, "0c40c98b871c693facbd34d01f44753ef25a00bd76d4b150b3983a16307d178e"),
            file("descreen/models/opencomic-ai-descreen-hard-compact-v2.bin", 1195348, "a23ba0d45fb6497479c9c2a74ae3a032bf4ea75439b4bb72aabef92bbfba674c"),
            pageMs = 5_100,
            blurb = ModelBlurb.DESCREEN_V2
        ),
        CatalogModel(
            "opencomic-ai-descreen-hard-fast-v3-256", "OpenComic AI Descreen Hard Fast v3", AiStep.DESCREEN, 1, ModelSource.OPENCOMIC,
            file("descreen/models/opencomic-ai-descreen-hard-fast-v3-256.param", 22760, "6d3bdd193effcf56ab5bde4ae09ebb25d914bd14484b97fbdd2719142dda5d54"),
            file("descreen/models/opencomic-ai-descreen-hard-fast-v3-256.bin", 1426400, "35689df85b1a56bbd248f6b2f1aec3bce7fdca6aaa97c4937e7fc1c2bdf95abb"),
            pageMs = 15_400,
            blurb = ModelBlurb.DESCREEN_V3
        ),
        CatalogModel(
            "waifu2x-upconv7-2x", "waifu2x UpConv7 2×", AiStep.UPSCALE, 2, ModelSource.WAIFU2X,
            file("upscale/waifu2x/models-upconv_7_anime_style_art_rgb/scale2.0x_model.param", 1047, "413195ffde05b4d43807792c6c020c916cecdf25dcf002ee83f5e28d5cc246c6"),
            file("upscale/waifu2x/models-upconv_7_anime_style_art_rgb/scale2.0x_model.bin", 1106248, "27d880903ff81390a3b4a900b67af3381c465279e34297546c9a58781855f7ef"),
            pageMs = 3_400,
            blurb = ModelBlurb.WAIFU2X
        ),
        CatalogModel(
            "waifu2x-upconv7-2x-denoise0", "waifu2x UpConv7 2×, denoise 0", AiStep.UPSCALE, 2, ModelSource.WAIFU2X,
            file("upscale/waifu2x/models-upconv_7_anime_style_art_rgb/noise0_scale2.0x_model.param", 1047, "413195ffde05b4d43807792c6c020c916cecdf25dcf002ee83f5e28d5cc246c6"),
            file("upscale/waifu2x/models-upconv_7_anime_style_art_rgb/noise0_scale2.0x_model.bin", 1106248, "e1d2c4d91be98e72c0d48d08626cbe7d879aa2b80f740133dcc0d860eabb4189"),
            pageMs = 3_400,
            blurb = ModelBlurb.WAIFU2X_DENOISE
        ),
        CatalogModel(
            "waifu2x-upconv7-2x-denoise1", "waifu2x UpConv7 2×, denoise 1", AiStep.UPSCALE, 2, ModelSource.WAIFU2X,
            file("upscale/waifu2x/models-upconv_7_anime_style_art_rgb/noise1_scale2.0x_model.param", 1047, "413195ffde05b4d43807792c6c020c916cecdf25dcf002ee83f5e28d5cc246c6"),
            file("upscale/waifu2x/models-upconv_7_anime_style_art_rgb/noise1_scale2.0x_model.bin", 1106248, "536fd7070b023463d30bd105f675acf301760dce539f2fb974bd06906045514f"),
            pageMs = 3_400,
            blurb = ModelBlurb.WAIFU2X_DENOISE
        ),
        CatalogModel(
            "waifu2x-upconv7-2x-denoise2", "waifu2x UpConv7 2×, denoise 2", AiStep.UPSCALE, 2, ModelSource.WAIFU2X,
            file("upscale/waifu2x/models-upconv_7_anime_style_art_rgb/noise2_scale2.0x_model.param", 1047, "413195ffde05b4d43807792c6c020c916cecdf25dcf002ee83f5e28d5cc246c6"),
            file("upscale/waifu2x/models-upconv_7_anime_style_art_rgb/noise2_scale2.0x_model.bin", 1106248, "435f9082425c4520d3586757411ac409b1d67e428ed37ec571feb06f823e245e"),
            pageMs = 2_700,
            blurb = ModelBlurb.WAIFU2X_DENOISE
        ),
        CatalogModel(
            "waifu2x-upconv7-2x-denoise3", "waifu2x UpConv7 2×, denoise 3", AiStep.UPSCALE, 2, ModelSource.WAIFU2X,
            file("upscale/waifu2x/models-upconv_7_anime_style_art_rgb/noise3_scale2.0x_model.param", 1047, "413195ffde05b4d43807792c6c020c916cecdf25dcf002ee83f5e28d5cc246c6"),
            file("upscale/waifu2x/models-upconv_7_anime_style_art_rgb/noise3_scale2.0x_model.bin", 1106248, "3e783a9117d4564fbd0cc376375b29d7eb05bd2e457f748898e82eefb1ace2f1"),
            pageMs = 2_700,
            blurb = ModelBlurb.WAIFU2X_DENOISE
        ),
        CatalogModel(
            "opencomic-ai-upscale-2x-compact-v2", "OpenComic AI Upscale Fast v2 2×", AiStep.UPSCALE, 2, ModelSource.OPENCOMIC,
            file("upscale/models/opencomic-ai-upscale-2x-compact-v2.param", 2974, "7f14c50fc5a5ca3bd2c46aad97cd0cb0ca5d56e7774b12fbd7d90988fbfdd6c9"),
            file("upscale/models/opencomic-ai-upscale-2x-compact-v2.bin", 1205752, "f6266cfb0582a60e537bf157bd5a46d8aa022b7e72b098edffe589b7b6e322c0"),
            pageMs = 5_500,
            blurb = ModelBlurb.OPENCOMIC_UPSCALE
        ),
        CatalogModel(
            "opencomic-ai-upscale-3x-compact-v2", "OpenComic AI Upscale Fast v2 3×", AiStep.UPSCALE, 3, ModelSource.OPENCOMIC,
            file("upscale/models/opencomic-ai-upscale-3x-compact-v2.param", 2975, "467b4698b5ce5530c58bb03bbc1e00b510fb9cbe650fe296e7ab33ac00caacd9"),
            file("upscale/models/opencomic-ai-upscale-3x-compact-v2.bin", 1223092, "626ed87f77ecf1e1639692265cf35ad5d7414419b221beb38fa6400c02075a51"),
            pageMs = 8_300,
            blurb = ModelBlurb.OPENCOMIC_UPSCALE
        ),
        CatalogModel(
            "opencomic-ai-upscale-4x-compact-v2", "OpenComic AI Upscale Fast v2 4×", AiStep.UPSCALE, 4, ModelSource.OPENCOMIC,
            file("upscale/models/opencomic-ai-upscale-4x-compact-v2.param", 2975, "d35d3bba1528d153f496a8433bfb55fcc383cde80cd0ac1dc2a6c9aea04a935e"),
            file("upscale/models/opencomic-ai-upscale-4x-compact-v2.bin", 1247368, "43c7baba3229c34e101e95e4d46c577a90ab4aba00287291f1e16f63edc57f23"),
            pageMs = 8_500,
            blurb = ModelBlurb.OPENCOMIC_UPSCALE
        ),
        artcnn(
            "C4F16",
            hosted("artcnn-c4f16-ds/artcnn-c4f16-ds.param", 1448, "ee35e748bd44595bb2201516cf7cad7953bee9c8e18bfdcf8a0e6549071427aa"),
            hosted("artcnn-c4f16-ds/artcnn-c4f16-ds.bin", 49436, "ec3189b6dbf50cb250f63c66decaf5d39cd6dbd8a2e4271ac3914a12483fb8ca"),
            pageMs = 2_030
        ),
        artcnn(
            "C4F32",
            hosted("artcnn-c4f32-ds/artcnn-c4f32-ds.param", 1449, "9370c1573e7dc880d168f63c1b890338afd1f6364bcdcfb14cf941649320328f"),
            hosted("artcnn-c4f32-ds/artcnn-c4f32-ds.bin", 190940, "71dbfbd804f2d5f2703a961bcaf41fef311f6d79f619701058ffb8e6f81f9cc9"),
            pageMs = 2_060
        ),
        cunny(
            "faster",
            hosted("cunny-faster-ds-rp/cunny-faster-ds-rp.param", 1458, "86d83d5a7c98a867aa441dcddd3fb2994339b577485b9ff208d0420f80e02505"),
            hosted("cunny-faster-ds-rp/cunny-faster-ds-rp.bin", 6224, "40b515fd9458ae45a7cf81720945404b5b011adb4959e3e6ad9f5701e87d5c08"),
            pageMs = 710
        ),
        cunny(
            "fast",
            hosted("cunny-fast-ds-rp/cunny-fast-ds-rp.param", 1462, "4adeb2f53460759798b806bf7167b15a5bf683a7ae0e987c82d372ca7f21c0d5"),
            hosted("cunny-fast-ds-rp/cunny-fast-ds-rp.bin", 10432, "98ca28c8b6ca64d9356785c1bf793a4a4a7ac1b009c363daa63d87521463c801"),
            pageMs = 830
        ),
        cunny(
            "4x12",
            hosted("cunny-4x12-ds-rp/cunny-4x12-ds-rp.param", 1949, "89bd52cd23a1a303023e6115c4d8b4b83f0661db89e2512695576593ee7e3614"),
            hosted("cunny-4x12-ds-rp/cunny-4x12-ds-rp.bin", 23224, "1eadee888b5190bf548f02e0e7fa6cc80a2e0e4067fda2bbb83fa9c3163b7f79"),
            pageMs = 1_050
        ),
        cunny(
            "4x16",
            hosted("cunny-4x16-ds-rp/cunny-4x16-ds-rp.param", 1949, "6d5cf8a3895387e365c29ab00a2072928e3a7a51b0002a4fc7629f192d604046"),
            hosted("cunny-4x16-ds-rp/cunny-4x16-ds-rp.bin", 40152, "35a434299b24a58cc8c625aa2565e7f1ccc4463d37b67178ee71eba39e7ff393"),
            pageMs = 1_230
        ),
        cunny(
            "4x24",
            hosted("cunny-4x24-ds-rp/cunny-4x24-ds-rp.param", 1949, "7eb6fb62bf5b1a9d083d13e1dfb1857522d2e368345fcd5f1a5a099a75e5133a"),
            hosted("cunny-4x24-ds-rp/cunny-4x24-ds-rp.bin", 87832, "04e7cbcadc5fa10a2eb3b5cba8cc8f0431140807dd84e5cb1108c514224912d4"),
            pageMs = 1_450
        ),
        cunny(
            "4x32",
            hosted("cunny-4x32-ds-rp/cunny-4x32-ds-rp.param", 1950, "fe856a60fbc4a3d13b20ee945fae4a94d6421d14c60925a1c7b70c9178e8dd99"),
            hosted("cunny-4x32-ds-rp/cunny-4x32-ds-rp.bin", 153944, "cdc10dd38b3cee8b0dbfc50ea3d34953a4c8538a996e6020fcb9915c788577d2"),
            pageMs = 1_490
        ),
        cunny(
            "8x32",
            hosted("cunny-8x32-ds-rp/cunny-8x32-ds-rp.param", 2710, "9c87e55c67fdcb88c9b1c0a5d5db2d5392c8a8b86569c885270dc77d471a9e2e"),
            hosted("cunny-8x32-ds-rp/cunny-8x32-ds-rp.bin", 301928, "a28337ff2ea4b8a6bd3458251a62f2f94391d9ac64087dd16d57a022b85cae4f"),
            pageMs = 3_300
        ),
        CatalogModel(
            "realesr-animevideov3-x2", "Real-ESRGAN AnimeVideo v3 2×", AiStep.UPSCALE, 2, ModelSource.REAL_ESRGAN,
            file("upscale/models/realesr-animevideov3-x2.param", 3173, "b88ff4f00ebf019a7fdac17fdd45a7fd3665d37509efc5baf2e4da2e24420a04"),
            file("upscale/models/realesr-animevideov3-x2.bin", 1247368, "548a36f9c3f4ab8da56cd3b13badf23968bee207b396dad14d04b830e5f2ab2d"),
            pageMs = 10_800,
            blurb = ModelBlurb.REAL_ESRGAN_ANIME
        ),
        CatalogModel(
            "realesr-animevideov3-x3", "Real-ESRGAN AnimeVideo v3 3×", AiStep.UPSCALE, 3, ModelSource.REAL_ESRGAN,
            file("upscale/models/realesr-animevideov3-x3.param", 3173, "d1a5755008791d09b57e3425fc9dd0bd26b00fdf79c606210bc0e693f8230881"),
            file("upscale/models/realesr-animevideov3-x3.bin", 1247368, "548a36f9c3f4ab8da56cd3b13badf23968bee207b396dad14d04b830e5f2ab2d"),
            pageMs = 11_100,
            blurb = ModelBlurb.REAL_ESRGAN_ANIME
        ),
        CatalogModel(
            "realesr-animevideov3-x4", "Real-ESRGAN AnimeVideo v3 4×", AiStep.UPSCALE, 4, ModelSource.REAL_ESRGAN,
            file("upscale/models/realesr-animevideov3-x4.param", 3077, "850a248e7c14c27e5bd8cf7265113a9441036a7db63963bb8aa5169d788a435e"),
            file("upscale/models/realesr-animevideov3-x4.bin", 1247368, "548a36f9c3f4ab8da56cd3b13badf23968bee207b396dad14d04b830e5f2ab2d"),
            pageMs = 14_000,
            blurb = ModelBlurb.REAL_ESRGAN_ANIME
        ),
        CatalogModel(
            "4x-lsdir-compact-c3", "LSDIR Compact C3 4×", AiStep.UPSCALE, 4, ModelSource.HELAMAN,
            file("upscale/models/4xLSDIRCompactC3.param", 2767, "6e3795fb5b6c68b2c39822e78bf83b575c918f96e9db6c36934a79e7d491d5e1"),
            file("upscale/models/4xLSDIRCompactC3.bin", 1247368, "692aa5e70c86522ce2d72b94f372751339a2fee65f515d06da5d496d8cf93667"),
            pageMs = 14_000,
            blurb = ModelBlurb.LSDIR
        ),
    )

    /** The covers' text detector's project, its authors and its license. */
    const val DETECTOR_SOURCE = "https://github.com/PaddlePaddle/PaddleOCR"
    const val DETECTOR_AUTHOR = "the PaddlePaddle authors"
    const val DETECTOR_LICENSE = "Apache License 2.0"

    /** The repository the covers' text detector comes from, and the revision it is fetched at. */
    const val DETECTOR_REPOSITORY = "https://huggingface.co/qefro/pp-OCRv5-6-ncnn"
    const val DETECTOR_REVISION = "aa770c1e01b22010522bfaebe3f9bc4d239984fc"
    private const val DETECTOR_BASE = "$DETECTOR_REPOSITORY/resolve/$DETECTOR_REVISION/"

    /**
     * The covers' text detector ([TextDetector]): PP-OCRv5 mobile det (Apache-2.0), an ncnn
     * conversion with fp16 weights, as the repository (Apache-2.0) takes it from the
     * PaddleOCR-ncnn-CPP release archive (MIT), fetched unchanged. It has the layers, biases and
     * weights of the conversion by `tools/text-detector/convert.py`, but computes its
     * squeeze-and-excite steps as 1 x 1 convolutions plus two reshapes (there, inner products).
     */
    val TEXT_DETECTOR = ToolModel(
        "ppocrv5-mobile-det", "PP-OCRv5 mobile text detector",
        ModelFile("PP_OCRv5_mobile_det.param", DETECTOR_BASE + "PP_OCRv5_mobile_det.param", 23_816, "c08d6d1e9627ef6ca9d9acde8a51959fdc892e5f0419c662a63e4c22fbe47464"),
        ModelFile("PP_OCRv5_mobile_det.bin", DETECTOR_BASE + "PP_OCRv5_mobile_det.bin", 2_357_216, "1fc0f1151e5fa63328316333581869b69de226270d3cd8fce89fb1c260b3e7b5")
    )

    /** The app's own models. */
    val tools: List<ToolModel> = listOf(TEXT_DETECTOR)

    /** Every file set the store keeps ([ModelStore.prune]): the catalog's models, its sets in levels, its shader chains and the app's own. */
    val sets: List<FileSet> get() = all + jpegLevels + ShaderCatalog.all + tools

    /** The longest [CatalogModel.pageMs] the catalog takes, and the budget of a whole chain ([AiChain.slow]). */
    const val MAX_PAGE_MS = PageLimits.DEFAULT_TIMEOUT_MS * 2 / 3

    /** The [CatalogModel.pageMs] from which a model is slow ([AiModel.slow]): offered only with advanced settings shown. */
    const val SLOW_PAGE_MS = 10_000L

    /** The model Upscale runs until another is chosen: the fastest that works well. */
    const val DEFAULT_UPSCALE = "waifu2x-upconv7-2x"

    /** The model [step] runs until another is chosen; null for none (Artifact removal and Descreen). */
    fun defaultFor(step: AiStep): String? = when (step) {
        AiStep.UPSCALE -> DEFAULT_UPSCALE
        AiStep.ARTIFACTS, AiStep.DESCREEN -> null
    }

    /** True for a model a step runs until another is chosen ([defaultFor]). */
    fun isDefault(id: String?): Boolean = id != null && AiStep.entries.any { defaultFor(it) == id }

    fun byId(id: String?): CatalogModel? = all.firstOrNull { it.id == id }

    /** The 2x model of each 3x and 4x one's family, by the larger one's id ([twoX]). */
    private val TWO_X = mapOf(
        "opencomic-ai-upscale-3x-compact-v2" to "opencomic-ai-upscale-2x-compact-v2",
        "opencomic-ai-upscale-4x-compact-v2" to "opencomic-ai-upscale-2x-compact-v2",
        "realesr-animevideov3-x3" to "realesr-animevideov3-x2",
        "realesr-animevideov3-x4" to "realesr-animevideov3-x2"
    )

    /**
     * [m]'s 2x choice: the same network at 2x, run in its place on a page whose output at its
     * own scale would pass the output cap ([AiPages.steps]); null for a model without one.
     */
    fun twoX(m: AiModel): CatalogModel? = TWO_X[m.id]?.let(::byId)

    /** [step]'s models, in catalog order. */
    fun forStep(step: AiStep): List<CatalogModel> = all.filter { it.step == step }

    /** [step]'s models a picker offers: with [keepSimple] on, the slow ones only when [current] (a catalog id). */
    fun offered(step: AiStep, keepSimple: Boolean, current: String?): List<CatalogModel> =
        forStep(step).filter { !keepSimple || !it.slow || it.id == current }
}
