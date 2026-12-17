package minty.emanata.util

import minty.emanata.BuildConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The build takes versionName from the VERSION file and derives versionCode from it (app/build.gradle.kts). */
class AppVersionTest {

    private val name = File("../VERSION").readText().trim()

    @Test
    fun versionNameIsTheFilesWithTheBuildTypeSuffix() {
        assertEquals(name + SUFFIXES.getValue(BuildConfig.BUILD_TYPE), BuildConfig.VERSION_NAME)
    }

    private companion object {
        /** versionNameSuffix per build type, as app/build.gradle.kts sets them. */
        val SUFFIXES = mapOf("debug" to "-debug", "bench" to "-bench", "release" to "")
    }

    @Test
    fun versionCodeIsMajorMinorPatchInTwoDigitSteps() {
        val parts = name.split('.').map(String::toInt)
        assertTrue("MAJOR.MINOR or MAJOR.MINOR.PATCH: $name", parts.size in 2..3 && parts.drop(1).all { it < 100 })
        assertEquals(parts[0] * 10000 + parts[1] * 100 + parts.getOrElse(2) { 0 }, BuildConfig.VERSION_CODE)
    }
}
