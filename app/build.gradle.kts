import com.android.build.api.artifact.SingleArtifact
import com.android.build.api.variant.ApplicationVariant
import com.android.build.api.variant.BuiltArtifactsLoader
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.process.ExecOperations
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.io.ByteArrayOutputStream
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Duration
import java.util.Properties
import java.util.zip.ZipFile
import javax.inject.Inject

plugins {
    id("com.android.application")
}

// App version: VERSION holds versionName, MAJOR.MINOR or MAJOR.MINOR.PATCH (minor and patch under 100);
// versionCode is MAJOR * 10000 + MINOR * 100 + PATCH, so it rises with each release and a commit
// always builds the same pair.
val appVersionName = providers.fileContents(rootProject.layout.projectDirectory.file("VERSION")).asText.get().trim()
val appVersionCode = Regex("""(\d{1,5})\.(\d{1,2})(?:\.(\d{1,2}))?""").matchEntire(appVersionName)?.destructured
    ?.let { (major, minor, patch) -> major.toInt() * 10000 + minor.toInt() * 100 + (patch.toIntOrNull() ?: 0) }
    ?: error("VERSION must be MAJOR.MINOR or MAJOR.MINOR.PATCH, minor and patch under 100: \"$appVersionName\"")

// Release signing from outside the repository. Each value comes from the first that is set of:
// the environment variable EMANATA_SIGNING_<NAME>, the Gradle property emanata.signing.<name> (e.g. in
// the user's ~/.gradle/gradle.properties), and keystore.properties in the project root (git-ignored).
// A blank value counts as unset (CI passes an unset secret as ""), so the next source is read.
// Names: STORE_FILE / storeFile, STORE_PASSWORD / storePassword, KEY_ALIAS / keyAlias, KEY_PASSWORD / keyPassword.
// None set: the release APK is left unsigned. assembleRelease fails when some but not all are set, or
// when none are and EMANATA_SIGNING_REQUIRED (or emanata.signing.required) is true.
val keystorePropsFile = rootProject.file("keystore.properties")
val keystoreProps = Properties().apply {
    if (keystorePropsFile.exists()) {
        FileInputStream(keystorePropsFile).use { load(it) }
    }
}
fun String?.nonBlank(): String? = this?.takeIf { it.isNotBlank() }
fun signingValue(env: String, key: String): String? =
    providers.environmentVariable("EMANATA_SIGNING_$env").orNull.nonBlank()
        ?: providers.gradleProperty("emanata.signing.$key").orNull.nonBlank()
        ?: keystoreProps.getProperty(key).nonBlank()
val signing = mapOf(
    "storeFile" to signingValue("STORE_FILE", "storeFile"),
    "storePassword" to signingValue("STORE_PASSWORD", "storePassword"),
    "keyAlias" to signingValue("KEY_ALIAS", "keyAlias"),
    "keyPassword" to signingValue("KEY_PASSWORD", "keyPassword"),
)
val releaseSigned = signing.values.all { it != null }
val signingRequired = (providers.environmentVariable("EMANATA_SIGNING_REQUIRED").orNull.nonBlank()
    ?: providers.gradleProperty("emanata.signing.required").orNull.nonBlank()).toBoolean()
// Why assembleRelease must stop, or null; names the missing values, never their contents.
val signingProblem: String? = when {
    releaseSigned -> null
    signing.values.any { it != null } ->
        "Release signing partly configured; missing: ${signing.filterValues { it == null }.keys.joinToString()}"
    signingRequired -> "Release signing required but not configured (docs/development.md, Release signing)"
    else -> null
}

// The languages shipped: English (res/values) and one per res/values-<language> folder holding strings.xml.
// The folder alone adds its language to the Language setting (util/Languages.kt); docs/translating.md has the rest.
val languageFolders = file("src/main/res").list().orEmpty()
    .filter { it.startsWith("values-") && file("src/main/res/$it/strings.xml").exists() }.map { it.removePrefix("values-") }.sorted()
val languageTags = listOf("en-US") + languageFolders.map { if (it.startsWith("b+")) it.drop(2).replace('+', '-') else it.replace("-r", "-") }

android {
    namespace = "minty.emanata"
    compileSdk = 37
    ndkVersion = "30.0.16248370"

    defaultConfig {
        applicationId = "minty.emanata"
        minSdk = 26
        targetSdk = 34
        versionCode = appVersionCode
        versionName = appVersionName
        vectorDrawables { useSupportLibrary = true }
        // 64-bit ARM devices and x86_64 emulators; 32-bit libraries only add size.
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
        // Trace sections (util/Traces.kt) for profiling; off in release builds, where R8 then drops them.
        buildConfigField("boolean", "TRACES", "true")
        buildConfigField("String", "LANGUAGES", "\"${languageTags.joinToString(",")}\"")
    }

    buildFeatures { buildConfig = true }

    // Libraries' texts in languages the app lacks stay out: a screen is never in two languages, and Android
    // picks the first of the device's languages the app has.
    androidResources { localeFilters += listOf("en") + languageFolders }

    signingConfigs {
        if (releaseSigned) {
            create("release") {
                storeFile = rootProject.file(signing.getValue("storeFile")!!)
                storePassword = signing.getValue("storePassword")
                keyAlias = signing.getValue("keyAlias")
                keyPassword = signing.getValue("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
                "proguard-release.pro"
            )
            buildConfigField("boolean", "TRACES", "false")
            if (releaseSigned) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
        // Installs beside a release build instead of replacing it.
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
            // Every text accented and a third longer (en-XA), and mirrored (ar-XB): PseudoLocaleTest lays screens out in both.
            isPseudoLocalesEnabled = true
        }
        // Release code with the debug build's checks and benchmarks, debug-signed: installs over
        // the debug build, keeping its data, to time what a release build does (not debuggable).
        create("bench") {
            initWith(getByName("release"))
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-bench"
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += "release"
            // Keeps trace sections: the release rules without proguard-release.pro.
            buildConfigField("boolean", "TRACES", "true")
            proguardFiles.clear()
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    sourceSets.getByName("bench") {
        kotlin.directories += "src/debug/java"
        res.directories += "src/debug/res"
        manifest.srcFile("src/debug/AndroidManifest.xml")
    }

    // AVIF decoding (libavif, dav1d) and Book IDs (xxHash), fetched and built by CMake (src/main/cpp).
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "4.1.2"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
        // Robolectric bitmaps live on the test JVM's heap; the 512 MB default runs out (-PtestHeap, default 2g).
        // A fresh JVM every 100 classes: each start costs its Robolectric sandboxes anew, 5 to 10 s apiece.
        // Screens tests leave open are closed as each test ends (TestApp), so what stays in memory grows
        // slowly: 453 MB in use after 122 classes, 443 MB after another 348, each group in one JVM.
        // Test JVMs in parallel: -PtestForks (default 2). A run past -PtestTimeoutMin minutes (default 30)
        // fails instead of hanging.
        unitTests.all {
            // Longer searches of RandomLibraryDataTest, as -Demanata.library.runs=500.
            it.systemProperties(providers.systemPropertiesPrefixedBy("emanata.library.").get())
            it.maxHeapSize = providers.gradleProperty("testHeap").getOrElse("2g")
            it.forkEvery = 100
            it.maxParallelForks = providers.gradleProperty("testForks").map(String::toInt).getOrElse(2)
            it.timeout.set(Duration.ofMinutes(providers.gradleProperty("testTimeoutMin").map(String::toLong).getOrElse(30)))
            // Java thread priorities ignored: Windows runs a below-normal thread only when no normal one
            // waits, so on a busy machine the app's background readers (similar books, analysis) stall
            // for minutes; Android's scheduler only weighs them less.
            it.jvmArgs("-XX:-UseThreadPriorities")
            // conscrypt and Robolectric's native runtime call System::load: allowed, not warned of (a later JDK blocks it).
            it.jvmArgs("--enable-native-access=ALL-UNNAMED")
            // Longer searches of RandomScreensTest, as -Demanata.screens.minutes=13.
            it.systemProperties(providers.systemPropertiesPrefixedBy("emanata.screens.").get())
            // Longer searches of RandomFileOperationsTest, as -Demanata.files.runs=500.
            it.systemProperties(providers.systemPropertiesPrefixedBy("emanata.files.").get())
            // Longer searches of ViewerActivityRandomReadingTest, as -Demanata.reading.minutes=13.
            it.systemProperties(providers.systemPropertiesPrefixedBy("emanata.reading.").get())
            // Longer searches of RandomShareReadingTest, as -Demanata.shares.runs=500.
            it.systemProperties(providers.systemPropertiesPrefixedBy("emanata.shares.").get())
            // Longer searches of RandomConversionsTest, as -Demanata.conversions.minutes=13.
            it.systemProperties(providers.systemPropertiesPrefixedBy("emanata.conversions.").get())
        }
    }

    // A language chosen in the app must be in it: a bundle would leave out all but the device's own.
    bundle { language { enableSplit = false } }

    packaging {
        resources.excludes += setOf(
            "META-INF/DEPENDENCIES",
            "META-INF/LICENSE*",
            "META-INF/NOTICE*",
            "META-INF/*.kotlin_module",
            // OkHttp's public suffix list (MPL-2.0): read only for cookies and topPrivateDomain(), neither used.
            "okhttp3/internal/publicsuffix/**",
            // Bouncy Castle's Picnic signature tables and Commons Codec's phonetic rules: R8 removes the code that reads them.
            "org/bouncycastle/pqc/legacy/picnic/**",
            "org/apache/commons/codec/language/**"
        )
    }

    // Per-check settings are in lint.xml. Fatal checks also run in lintVitalRelease and
    // lintVitalBench, so assembleRelease and assembleBench fail on them. lintDebug (CI)
    // fails on any error, these warnings raised to errors included.
    lint {
        fatal += setOf(
            "NewApi", "MissingTranslation", "ExtraTranslation", "MissingQuantity",
            "StringFormatCount", "StringFormatInvalid", "StringFormatMatches"
        )
        error += setOf(
            "StaticFieldLeak", "InlinedApi", "UnclosedTrace",
            "DataExtractionRules", "InsecureBaseConfiguration", "UnusedResources"
        )
        abortOnError = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

// Writes the group:name of every module the release APK bundles, one per line;
// NoticesTest checks each one has a notice on the About screen.
val releaseModules = tasks.register("releaseModules") {
    val out = layout.buildDirectory.file("notices/release-modules.txt")
    outputs.file(out)
    outputs.upToDateWhen { false }
    doLast {
        val modules = configurations.getByName("releaseRuntimeClasspath")
            .incoming.resolutionResult.allComponents
            .mapNotNull { it.id as? ModuleComponentIdentifier }
            .map { "${it.group}:${it.module}" }
            .distinct().sorted()
        out.get().asFile.apply { parentFile.mkdirs() }.writeText(modules.joinToString("\n", postfix = "\n"))
    }
}
// Reads a release or bench APK's dex files: a release APK must hold no android.os.Trace calls
// and none of the probe section names, a bench APK all of them (so the probes stay current).
// assembleRelease and assembleBench run it.
abstract class TraceSectionCheck : DefaultTask() {
    @get:InputFiles
    abstract val apkDir: DirectoryProperty

    @get:Internal
    abstract val loader: Property<BuiltArtifactsLoader>

    @get:Input
    abstract val traced: Property<Boolean>

    @get:Input
    abstract val probes: ListProperty<String>

    @TaskAction
    fun verify() {
        val apks = loader.get().load(apkDir.get())?.elements?.map { File(it.outputFile) }.orEmpty()
        check(apks.isNotEmpty()) { "No APK in ${apkDir.get()}" }
        val strings = HashSet<String>()
        val traceCalls = HashSet<String>()
        for (apk in apks) ZipFile(apk).use { zip ->
            zip.entries().asSequence().filter { it.name.matches(Regex("""classes\d*\.dex""")) }.forEach { entry ->
                val dex = Dex(zip.getInputStream(entry).use { it.readBytes() })
                strings += dex.strings
                traceCalls += dex.methodRefs().filter { it.first == "Landroid/os/Trace;" }.map { it.second }
            }
        }
        val names = probes.get().filter { it in strings }
        if (traced.get()) {
            val missing = probes.get() - names.toSet()
            check(missing.isEmpty() && traceCalls.isNotEmpty()) {
                "Trace sections missing from ${apks.joinToString { it.name }}: names $missing, android.os.Trace calls $traceCalls"
            }
        } else {
            check(names.isEmpty() && traceCalls.isEmpty()) {
                "Trace sections left in ${apks.joinToString { it.name }}: names $names, android.os.Trace calls $traceCalls"
            }
        }
    }

    /** The string and method tables of one dex file. */
    private class Dex(bytes: ByteArray) {
        private val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val strings: List<String> = List(buf.getInt(0x38)) { i -> string(buf.getInt(buf.getInt(0x3C) + 4 * i)) }

        /** (class descriptor, method name) of every method the dex refers to. */
        fun methodRefs(): List<Pair<String, String>> {
            val types = buf.getInt(0x44)
            return List(buf.getInt(0x58)) { i ->
                val at = buf.getInt(0x5C) + 8 * i
                strings[buf.getInt(types + 4 * (buf.getShort(at).toInt() and 0xFFFF))] to strings[buf.getInt(at + 4)]
            }
        }

        // MUTF-8 after a ULEB128 length in UTF-16 units; plain UTF-8 decoding suffices for ASCII names.
        private fun string(off: Int): String {
            var at = off
            while (buf.get(at).toInt() and 0x80 != 0) at++
            at++
            var end = at
            while (buf.get(end).toInt() != 0) end++
            return String(buf.array(), at, end - at, Charsets.UTF_8)
        }
    }
}

// Reads a release APK: the languages in it must be those shipped, and no native library may hold OpenMP's
// source locations, which are paths on the build machine. assembleRelease runs it.
abstract class ReleaseContentsCheck : DefaultTask() {
    @get:InputFiles
    abstract val apkDir: DirectoryProperty

    @get:Internal
    abstract val loader: Property<BuiltArtifactsLoader>

    @get:Internal
    abstract val aapt2: RegularFileProperty

    @get:Input
    abstract val languages: ListProperty<String>

    @get:Inject
    abstract val exec: ExecOperations

    @TaskAction
    fun verify() {
        val apks = loader.get().load(apkDir.get())?.elements?.map { File(it.outputFile) }.orEmpty()
        check(apks.isNotEmpty()) { "No APK in ${apkDir.get()}" }
        val problems = apks.flatMap { apk -> (languageProblems(apk) + locationProblems(apk)).map { "${apk.name}: $it" } }
        check(problems.isEmpty()) { problems.joinToString("\n") }
    }

    /** aapt2 lists the locales that have resources, "--_--" for those without one (the English). */
    private fun languageProblems(apk: File): List<String> {
        val out = ByteArrayOutputStream()
        exec.exec {
            commandLine(aapt2.get().asFile.path, "dump", "badging", apk.path)
            standardOutput = out
        }
        val line = checkNotNull(out.toString(Charsets.UTF_8).lines().singleOrNull { it.startsWith("locales:") }) { "No locales listed for ${apk.name}" }
        val found = Regex("'([^']*)'").findAll(line).map { it.groupValues[1] }.toSet() - "--_--"
        val shipped = languages.get()
        // A filter for zh-CN lets libraries' zh in too: the same language.
        val extra = found.filter { tag -> shipped.none { it == tag || it.startsWith("$tag-") } }
        val missing = shipped - "en-US" - found
        return listOfNotNull(
            extra.takeIf { it.isNotEmpty() }?.let { "languages not shipped: $it" },
            missing.takeIf { it.isNotEmpty() }?.let { "languages missing: $it" }
        )
    }

    /** OpenMP's source locations (";<file>;<function>;<line>;<column>;;"). */
    private fun locationProblems(apk: File): List<String> = ZipFile(apk).use { zip ->
        val location = Regex(""";[^;\u0000]{1,1024}\.(?:c|cc|cpp|cxx|h|hpp);[^;\u0000]*;\d+;\d+;;""")
        zip.entries().asSequence().filter { it.name.endsWith(".so") }.mapNotNull { entry ->
            val text = zip.getInputStream(entry).use { it.readBytes() }.toString(Charsets.ISO_8859_1)
            val locations = location.findAll(text).count()
            if (locations > 0) "${entry.name} holds $locations source locations" else null
        }.toList()
    }
}

// Fails a release build up front when signingProblem says so (release signing, top of this file).
// Only tasks that package a release depend on it; unit tests, which compile the release code for
// NoticesTest and checkReleaseMinified, do not. When both run, it runs before release compiling starts.
val checkReleaseSigning = tasks.register("checkReleaseSigning") {
    val problem = signingProblem
    doLast { if (problem != null) throw GradleException(problem) }
}
tasks.matching { it.name in setOf("assembleRelease", "bundleRelease", "packageRelease", "packageReleaseBundle") }
    .configureEach { dependsOn(checkReleaseSigning) }
tasks.matching { it.name == "preReleaseBuild" }.configureEach { mustRunAfter(checkReleaseSigning) }

// Section names from util/Traces.kt callers, one per kind of call site.
val traceProbes = listOf("book open", "freeze copy", "open: book id", "Resize shown", "processed read")

androidComponents {
    // The pseudo-locales. Debug builds only: the filter for ar-XB lets libraries' Arabic in too.
    onVariants(selector().withBuildType("debug")) { it.androidResources.localeFilters.addAll("en-rXA", "ar-rXB") }
    onVariants(selector().withBuildType("release")) { variant ->
        traceCheck(variant, traced = false)
        val check = tasks.register<ReleaseContentsCheck>("checkReleaseContents") {
            apkDir.set(variant.artifacts.get(SingleArtifact.APK))
            loader.set(variant.artifacts.getBuiltArtifactsLoader())
            aapt2.set(sdkComponents.aapt2.flatMap { it.executable })
            languages.set(languageTags)
        }
        tasks.matching { it.name == "assembleRelease" }.configureEach { dependsOn(check) }
    }
    onVariants(selector().withBuildType("bench")) { variant -> traceCheck(variant, traced = true) }
}

fun traceCheck(variant: ApplicationVariant, traced: Boolean) {
    val name = variant.name.replaceFirstChar { it.uppercase() }
    val check = tasks.register<TraceSectionCheck>("check${name}TraceSections") {
        apkDir.set(variant.artifacts.get(SingleArtifact.APK))
        loader.set(variant.artifacts.getBuiltArtifactsLoader())
        this.traced.set(traced)
        probes.set(traceProbes)
    }
    tasks.matching { it.name == "assemble$name" }.configureEach { dependsOn(check) }
}

tasks.withType<Test>().matching { it.name.endsWith("UnitTest") }.configureEach {
    inputs.files(releaseModules)
    // DocsTest and NoticesTest read the root Markdown, docs/ and LICENSE files: a doc-only change reruns them.
    inputs.files(rootProject.fileTree(rootDir) { include("*.md", "docs/**/*.md", "LICENSE*") })
        .withPropertyName("docs").withPathSensitivity(PathSensitivity.RELATIVE)
    // WorkflowsTest reads the CI workflows.
    inputs.files(rootProject.fileTree(".github/workflows"))
        .withPropertyName("workflows").withPathSensitivity(PathSensitivity.RELATIVE)
    // NoticesTest reads the Java resources the release APK packs, under this build directory.
    dependsOn("mergeReleaseJavaResource")
    systemProperty("emanata.buildDir", layout.buildDirectory.get().asFile.absolutePath)
    filter.excludeTestsMatching("*.MinifiedOutputsCheck")
}

// Checks a minified build against r8-survivors.txt (MinifiedOutputsCheck): R8's mapping and dex
// files, and the classes R8 read. assembleBench, assembleRelease and check run it.
for (variant in listOf("bench", "release")) {
    val cap = variant.replaceFirstChar { it.uppercase() }
    val minifiedCheck = tasks.register<Test>("check${cap}Minified") {
        group = "verification"
        description = "Checks R8 kept in the $variant build what code reaches unseen (r8-survivors.txt)."
        val unitTests = tasks.named<Test>("testDebugUnitTest").get()
        testClassesDirs = unitTests.testClassesDirs
        classpath = unitTests.classpath
        filter.includeTestsMatching("*.MinifiedOutputsCheck")
        maxHeapSize = "1g"
        val r8 = files(tasks.named("minify${cap}WithR8"))
        val compiled = files(tasks.named("compile${cap}Kotlin"), tasks.named("compile${cap}JavaWithJavac"))
        val rules = file("r8-survivors.txt")
        inputs.files(r8).withPropertyName("r8")
        inputs.files(compiled).withPropertyName("compiled")
        inputs.file(rules).withPropertyName("rules")
        doFirst {
            systemProperty("emanata.r8.outputs", r8.files.joinToString(File.pathSeparator))
            systemProperty("emanata.r8.compiled", compiled.files.joinToString(File.pathSeparator))
            systemProperty("emanata.r8.rules", rules.absolutePath)
        }
    }
    tasks.matching { it.name == "assemble$cap" }.configureEach { dependsOn(minifiedCheck) }
    if (variant == "bench") tasks.named("check") { dependsOn(minifiedCheck) }
}
// The full suite (testDebugUnitTest without --tests) checks the bench build too; filtered runs skip building it.
val testFilters = gradle.startParameter.taskRequests.any { r -> r.args.any { it == "--tests" || it.startsWith("--tests=") } }
if (!testFilters) tasks.matching { it.name == "testDebugUnitTest" }.configureEach { dependsOn("checkBenchMinified") }

// aapt2 for each system the app is built on: a build downloads only its own, but writing the checksums
// (gradle/verification-metadata.xml) resolves every configuration. The version is the Android Gradle plugin's.
val aapt2Systems = configurations.create("aapt2Systems") { isCanBeConsumed = false }

dependencies {
    for (system in listOf("linux", "osx", "windows")) aapt2Systems("com.android.tools.build:aapt2:9.4.1-15978811:$system")

    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.viewpager2:viewpager2:1.1.0")
    implementation("androidx.preference:preference-ktx:1.2.1")
    implementation("androidx.activity:activity-ktx:1.9.2")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.6")
    implementation("androidx.documentfile:documentfile:1.0.1")
    implementation("androidx.browser:browser:1.10.0")         // search results over the app (Custom Tabs)
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // Archive support
    implementation("org.apache.commons:commons-compress:1.26.2") // 7z / CB7
    implementation("commons-io:commons-io:2.16.1")
    implementation("org.tukaani:xz:1.9")
    implementation("org.slf4j:slf4j-nop:2.0.18")              // silences SMBJ's SLF4J logging
    // JPEG XL decoding, and the libjxl.so lossless compaction calls (jxl_jni.c): it must
    // stay libjxl 0.12.x, the headers CMakeLists.txt pins, or compaction turns itself off.
    implementation("io.github.awxkee:jxl-coder:2.6.1")
    // JPEG 2000 pages and their regions (OpenJPEG 2.5.4); needs compileSdk 37.
    implementation("io.github.michaldvorak-gemalto:jp2-android:1.1.0")
    implementation("com.google.zxing:core:3.5.3")             // barcodes on wraparound covers
    implementation("com.hierynomus:smbj:0.15.0")              // SMB 2/3 network shares
    implementation("com.squareup.okhttp3:okhttp:4.12.0")      // WebDAV network shares
    // PDF uses the platform android.graphics.pdf.PdfRenderer (no dependency)

    // LiteRT, a second AI engine timed beside ncnn by AiCheckService (debug and bench builds only;
    // Apache-2.0). Without its dependencies: Guava, lifecycle and Play AI packs serve only its
    // model download and NPU selection, which the compiled-model path does not use.
    for (conf in listOf("debugImplementation", "benchImplementation")) {
        for (artifact in listOf("litert", "litert-api", "litert-gpu")) {
            conf("com.google.ai.edge.litert:$artifact:2.3.2") { isTransitive = false }
        }
    }

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.18.1")
    testImplementation("androidx.test:core-ktx:1.6.1")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("com.squareup.okhttp3:okhttp-tls:4.12.0")    // HTTPS for the test server
}
