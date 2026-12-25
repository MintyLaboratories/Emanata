package minty.emanata.ai

import android.app.Application
import android.content.ComponentCallbacks2
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.opengl.GLES30
import android.util.Log
import minty.emanata.App
import minty.emanata.testing.Waits
import minty.emanata.testing.awaitUntil
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowGLES20
import org.robolectric.shadows.ShadowLog
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter
import java.nio.Buffer
import java.nio.ByteBuffer
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

/** When [GlesRunner] makes its context and lets go of it, on a stand-in for GL that draws nothing; what a driver frees with it only a device shows. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, shadows = [GlesRunnerTest.Egl::class, GlesRunnerTest.Gles20::class, GlesRunnerTest.Gles30::class])
class GlesRunnerTest {
    private val rgba = ByteBuffer.allocateDirect(W * H * 4)
    private val out = ByteBuffer.allocateDirect(W * H * 4)

    private val runners = ArrayList<GlesRunner>()

    private fun runner(idleReleaseMs: Long) = GlesRunner(idleReleaseMs).also { runners += it }

    @Before
    fun setUp() {
        made.set(0)
        destroyed.set(0)
        refused.set(0)
        minor = 2
        gate = null
        stuck = false
        ShadowLog.clear()
    }

    /** Lets every context go, so none is counted in the next test. */
    @After
    fun tearDown() {
        runners.forEach { it.release() }
        awaitUntil("every context to go") { destroyed.get() == made.get() }
    }

    private fun page(gpu: GlesRunner): Boolean {
        assertNull(gpu.unusable)
        val tiles = DescreenPlan.tiles(W, H, listOf(Screen(7.5, 45.0, 10)), QuickDescreen.MAX_BYTES, gpu.maxSide, gpu.accumulator)
        return gpu.run(tiles, rgba, out, W, H, { false })
    }

    @Test(timeout = Waits.LIVENESS_MS)
    fun pagesShareOneContextUntilItIsLetGoOf() {
        val gpu = runner(idleReleaseMs = NEVER)
        assertTrue(page(gpu))
        assertTrue(page(gpu))
        assertEquals(1 to 0, made.get() to destroyed.get())
        gpu.release()
        awaitUntil("the context to go") { destroyed.get() == 1 }
        // The next page makes another.
        assertTrue(page(gpu))
        assertEquals(2 to 1, made.get() to destroyed.get())
    }

    @Test(timeout = Waits.LIVENESS_MS)
    fun aWhileWithoutAPageLetsGoOfTheContext() {
        val gpu = runner(idleReleaseMs = 50)
        assertTrue(page(gpu))
        awaitUntil("the idle context to go") { destroyed.get() == made.get() }
        assertTrue(page(gpu))
        awaitUntil("the next one to go") { destroyed.get() == made.get() }
        assertNull(gpu.unusable)
    }

    @Test(timeout = Waits.LIVENESS_MS)
    fun aPageUploadedAheadRunsThoughTheContextWentMeanwhile() {
        val gpu = runner(idleReleaseMs = NEVER)
        assertNull(gpu.unusable)
        gpu.prepare(rgba, W, H)
        gpu.release()
        awaitUntil("the context to go") { destroyed.get() == 1 }
        // As the caller goes on after the screen search, not asking again.
        val tiles = DescreenPlan.tiles(W, H, listOf(Screen(7.5, 45.0, 10)), QuickDescreen.MAX_BYTES, gpu.maxSide, gpu.accumulator)
        assertTrue(gpu.run(tiles, rgba, out, W, H, { false }))
        assertEquals(2 to 1, made.get() to destroyed.get())
    }

    @Test(timeout = Waits.LIVENESS_MS)
    fun aContextLetGoOfBetweenTheCheckAndTheRunIsMadeAgain() {
        // Each context is let go of as soon as the work that made it ends: before the run asked for after the check.
        assertTrue(page(runner(idleReleaseMs = 0)))
    }

    @Test(timeout = Waits.LIVENESS_MS)
    fun releasingWithoutAContextMakesNone() {
        runner(idleReleaseMs = NEVER).release()
        assertEquals(0, made.get())
    }

    /** Lets [gpu]'s context go; the driver then refuses the next [times] contexts asked for. */
    private fun refuseAgain(gpu: GlesRunner, times: Int) {
        gpu.release()
        awaitUntil("the context to go") { destroyed.get() == made.get() }
        refused.set(times)
    }

    @Test(timeout = Waits.LIVENESS_MS)
    fun aContextNotMadeAgainCostsOnlyItsPage() {
        val gpu = runner(idleReleaseMs = NEVER)
        assertTrue(page(gpu))
        refuseAgain(gpu, times = 2)
        // An upload ahead asks for no context, so a page counts once.
        repeat(3) { gpu.prepare(rgba, W, H) }
        repeat(2) { assertEquals("no OpenGL ES 3 context", gpu.unusable) }
        assertTrue(page(gpu))
        // That page ended the row: two more are not three.
        refuseAgain(gpu, times = 2)
        repeat(2) { assertEquals("no OpenGL ES 3 context", gpu.unusable) }
        assertTrue(page(gpu))
    }

    @Test(timeout = Waits.LIVENESS_MS)
    fun aContextNotMadeAgainForARunFailsThatRun() {
        val gpu = runner(idleReleaseMs = NEVER)
        assertNull(gpu.unusable)
        val tiles = DescreenPlan.tiles(W, H, listOf(Screen(7.5, 45.0, 10)), QuickDescreen.MAX_BYTES, gpu.maxSide, gpu.accumulator)
        refuseAgain(gpu, times = 1)
        assertFalse(gpu.run(tiles, rgba, out, W, H, { false }))
        assertTrue(gpu.run(tiles, rgba, out, W, H, { false }))
    }

    @Test(timeout = Waits.LIVENESS_MS)
    fun threeContextsInARowNotMadeAgainTurnItOff() {
        val gpu = runner(idleReleaseMs = NEVER)
        assertTrue(page(gpu))
        refuseAgain(gpu, times = 3)
        repeat(3) { gpu.unusable }
        assertEquals(0, refused.get())
        assertEquals("failed 3 pages in a row: no OpenGL ES 3 context", gpu.unusable)
        assertFalse("it may run another time", gpu.lacking)
        assertEquals(1, made.get())
    }

    @Test(timeout = Waits.LIVENESS_MS)
    fun aFirstContextNotMadeCostsOnlyItsPage() {
        val gpu = runner(idleReleaseMs = NEVER)
        refused.set(1)
        assertEquals("no OpenGL ES 3 context", gpu.unusable)
        assertFalse(gpu.lacking)
        assertTrue(page(gpu))
    }

    @Test(timeout = Waits.LIVENESS_MS)
    fun noContextInThreeTriesTurnsItOffThoughNothingIsLacking() {
        val gpu = runner(idleReleaseMs = NEVER)
        refused.set(3)
        repeat(3) { gpu.unusable }
        assertEquals("failed 3 pages in a row: no OpenGL ES 3 context", gpu.unusable)
        assertFalse(gpu.lacking)
        assertEquals(0, made.get())
    }

    @Test(timeout = Waits.LIVENESS_MS)
    fun anOpenGlTooOldIsLackingAndTriedOnce() {
        val gpu = runner(idleReleaseMs = NEVER)
        minor = 0
        repeat(2) { assertEquals("OpenGL ES 3.0", gpu.unusable) }
        assertTrue(gpu.lacking)
        assertEquals(1, made.get())
    }

    @Test(timeout = Waits.LIVENESS_MS)
    fun anInterruptedWaitForTheContextCancelsThePageOnly() {
        val gpu = runner(idleReleaseMs = NEVER)
        val held = CountDownLatch(1).also { gate = it }
        Thread.currentThread().interrupt()
        try {
            assertThrows(CancellationException::class.java) { gpu.unusable }
        } finally {
            assertTrue(Thread.interrupted())
            held.countDown()
        }
        assertTrue(page(gpu))
    }

    private fun logged(level: Int) = ShadowLog.getLogsForTag("GlesDescreen").filter { it.type == level }.map { it.msg }

    @Test(timeout = Waits.LIVENESS_MS)
    fun theLogTellsAContextGoneFromOneStillCurrent() {
        val gpu = runner(idleReleaseMs = NEVER)
        assertTrue(page(gpu))
        gpu.release()
        awaitUntil("the context to go") { "let go of" in logged(Log.INFO) }
        assertTrue(page(gpu))
        // The driver takes the destroy of a context still current, but frees it only later.
        stuck = true
        ShadowLog.clear()
        gpu.release()
        awaitUntil("the failure to be told") { logged(Log.WARN).isNotEmpty() }
        assertEquals(listOf("not let go of: eglMakeCurrent 0x3006"), logged(Log.WARN))
        assertFalse("let go of" in logged(Log.INFO))
    }

    @Suppress("DEPRECATION")
    @Test(timeout = Waits.LIVENESS_MS)
    fun theAppLetsGoOfTheContextOnceHiddenOrShortOfMemory() {
        val gpu = GlesDescreen
        // As the app starts, whatever an earlier test in this process left.
        for (name in listOf("off", "ready")) ReflectionHelpers.setField(GlesRunner::class.java, gpu, name, null)
        runners += gpu
        for (level in listOf(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN, ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW, ComponentCallbacks2.TRIM_MEMORY_BACKGROUND)) {
            assertTrue(page(gpu))
            App().onTrimMemory(level)
            awaitUntil("the context to go at level $level") { destroyed.get() == made.get() }
        }
        assertTrue(page(gpu))
        App().onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE)
        // Runs after any release asked for, on the context there.
        assertTrue(page(gpu))
        assertEquals(4 to 3, made.get() to destroyed.get())
    }

    /** EGL that gives what is asked, counting contexts, but refuses the next [refused]; it answers once [gate] opens, and leaves a context current while [stuck]. */
    @Implements(EGL14::class)
    class Egl {
        companion object {
            private inline fun <reified T> handle(id: Int): T = ReflectionHelpers.callConstructor(T::class.java, ClassParameter.from(Long::class.java, id.toLong()))

            @JvmStatic
            @Implementation
            fun eglGetDisplay(id: Int): EGLDisplay {
                gate?.await()
                return handle(1)
            }

            @JvmStatic
            @Implementation
            fun eglInitialize(display: EGLDisplay?, major: IntArray?, majorAt: Int, minor: IntArray?, minorAt: Int): Boolean = true

            @JvmStatic
            @Implementation
            fun eglChooseConfig(display: EGLDisplay?, attributes: IntArray?, at: Int, configs: Array<EGLConfig?>, configsAt: Int, size: Int, count: IntArray, countAt: Int): Boolean {
                configs[configsAt] = handle(2)
                count[countAt] = 1
                return true
            }

            @JvmStatic
            @Implementation
            fun eglCreateContext(display: EGLDisplay?, config: EGLConfig?, share: EGLContext?, attributes: IntArray?, at: Int): EGLContext? =
                if (refused.getAndUpdate { maxOf(it - 1, 0) } > 0) EGL14.EGL_NO_CONTEXT else handle(100 + made.incrementAndGet())

            @JvmStatic
            @Implementation
            fun eglCreatePbufferSurface(display: EGLDisplay?, config: EGLConfig?, attributes: IntArray?, at: Int): EGLSurface = handle(3)

            @JvmStatic
            @Implementation
            fun eglMakeCurrent(display: EGLDisplay?, draw: EGLSurface?, read: EGLSurface?, context: EGLContext?): Boolean =
                !(stuck && context == EGL14.EGL_NO_CONTEXT)

            @JvmStatic
            @Implementation
            fun eglGetError(): Int = if (stuck) EGL14.EGL_BAD_CONTEXT else EGL14.EGL_SUCCESS

            @JvmStatic
            @Implementation
            fun eglDestroySurface(display: EGLDisplay?, surface: EGLSurface?): Boolean = true

            @JvmStatic
            @Implementation
            fun eglDestroyContext(display: EGLDisplay?, context: EGLContext?): Boolean {
                destroyed.incrementAndGet()
                return true
            }
        }
    }

    /** OpenGL ES 3.[minor] that takes every call. */
    @Implements(GLES20::class)
    class Gles20 : ShadowGLES20() {
        companion object {
            @JvmStatic
            @Implementation
            fun glGetIntegerv(name: Int, params: IntArray, offset: Int) {
                params[offset] = when (name) {
                    GLES30.GL_MAJOR_VERSION -> 3
                    GLES30.GL_MINOR_VERSION -> minor
                    else -> 4096
                }
            }
        }
    }

    @Implements(GLES30::class)
    class Gles30 {
        companion object {
            @JvmStatic
            @Implementation
            fun glClientWaitSync(sync: Long, flags: Int, timeout: Long): Int = GLES30.GL_ALREADY_SIGNALED

            @JvmStatic
            @Implementation
            fun glMapBufferRange(target: Int, offset: Int, length: Int, access: Int): Buffer = ByteBuffer.allocateDirect(length)
        }
    }

    private companion object {
        const val W = 128
        const val H = 96
        const val NEVER = 3_600_000L
        val made = AtomicInteger()
        val destroyed = AtomicInteger()
        val refused = AtomicInteger()

        @Volatile
        var minor = 2

        @Volatile
        var gate: CountDownLatch? = null

        @Volatile
        var stuck = false
    }
}
