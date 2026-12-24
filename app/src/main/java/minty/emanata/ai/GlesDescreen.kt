package minty.emanata.ai

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES30
import android.os.Process
import android.os.SystemClock
import android.util.Log
import minty.emanata.util.Traces
import java.nio.ByteBuffer
import java.util.concurrent.CancellationException
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

/** What runs [DescreenPlan]s: [GlesDescreen] on the device; JVM tests stand in their own. */
internal interface DescreenGpu {
    /**
     * Why it cannot run now (no OpenGL ES 3, no float textures to draw into, no context made this time,
     * turned off after failures); null while it can. Throws [CancellationException] when interrupted.
     */
    val unusable: String?

    /** True where it is [unusable] as the device's OpenGL ES lacks what it needs: another page or time changes nothing. The default: never. */
    val lacking: Boolean get() = false

    /** The longest texture side the GPU allows. */
    val maxSide: Int

    /** The float format screens after the first blend into. */
    val accumulator: DescreenPlan.Format

    /**
     * [tiles] run on the page [rgba] holds ([width] x [height], RGBA bytes), the result written
     * to [out] (the same layout); false when the GPU failed. Throws [CancellationException] once [canceled].
     */
    fun run(tiles: List<DescreenPlan.Tile>, rgba: ByteBuffer, out: ByteBuffer, width: Int, height: Int, canceled: () -> Boolean, split: DescreenSplit? = null): Boolean

    /**
     * Starts the page [rgba] holds on its way to the GPU (upload and luma) while the screens are
     * searched for on the CPU; [run] on the same page as one tile takes it from there, any other
     * call lets it go. Optional: the default does nothing.
     */
    fun prepare(rgba: ByteBuffer, width: Int, height: Int) {}

    /** Lets go of what [prepare] made, as the page needs no run. */
    fun discard() {}

    /** Lets go of the GPU memory it holds, after any page in progress; the next page makes it anew. Any thread; the default does nothing. */
    fun release() {}
}

/** Milliseconds a page spent in each part ([QuickDescreen]): CPU screen search, then upload, passes and readback on the GPU. */
class DescreenSplit {
    var screens = 0L
    var upload = 0L
    var passes = 0L
    var readback = 0L
    var setup = 0L
    var tiles = 0
    var peakBytes = 0L

    override fun toString() = "screens $screens, setup $setup, upload $upload, passes $passes, readback $readback ms; $tiles tiles, ${peakBytes shr 20} MB"
}

/** Holds one thing made ahead until a run takes it ([take]); [free] lets go of each one held that is not taken. */
internal class AheadSlot<T : Any>(private val free: (T) -> Unit) {
    private var held: T? = null

    /** Holds [t], freeing what it held. */
    fun put(t: T) {
        drop()
        held = t
    }

    /** What it holds, when [fits] it; else null, what it held freed. Empty after either. */
    fun take(fits: (T) -> Boolean): T? {
        val t = held ?: return null
        held = null
        if (fits(t)) return t
        free(t)
        return null
    }

    /** Frees what it holds. */
    fun drop() {
        val t = held ?: return
        held = null
        free(t)
    }
}

/**
 * [DescreenPlan]s on OpenGL ES 3.1 through an offscreen context of its own, on a thread of its own
 * that keeps it current: made at the first page and reused, let go of [idleReleaseMs] after the
 * last one or when asked ([release]), as a driver may keep memory for a context that sits idle,
 * its textures deleted; the next page makes it again, shaders included. Each pass draws
 * one triangle into its outputs (a framebuffer of up to 3 targets); textures come from a pool
 * by kind and are let go of after each page. Work goes to the GPU in groups of [GROUP] passes,
 * at most two in flight, so a cancel stops it within a group; a group or a context the GPU has not
 * done in [WAIT_LIMIT_MS], [FAILURES_OFF] pages failed in a row (one whose context could not be
 * made counts), or an OpenGL ES that [lacks][lacking] what it needs turn it off for the process.
 */
internal open class GlesRunner(private val idleReleaseMs: Long) : DescreenGpu {
    private val executor = ScheduledThreadPoolExecutor(1) { r ->
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            r.run()
        }, "descreen-gl").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }

    @Volatile
    private var off: String? = null

    /** True once the device's OpenGL ES was found to lack what the passes need ([Lack]). */
    @Volatile
    final override var lacking = false
        private set
    private val failures = AtomicInteger()

    /** GL thread state; EGL14 is touched only there (JVM tests have none), its context current on that thread while it lasts. */
    private var display: EGLDisplay? = null
    private var context: EGLContext? = null
    private var surface: EGLSurface? = null
    private var idle: ScheduledFuture<*>? = null
    private var vao = 0
    private var fbo = 0
    private var vertex = 0
    private val programs = HashMap<String, Program>()
    private val pool = HashMap<String, ArrayDeque<Int>>()
    private val sizes = IntArray(1)
    private var acc = DescreenPlan.Format.RGBA16F

    /** True while the context is there, false once the device was found [lacking]; null while there is none. */
    @Volatile
    private var ready: Boolean? = null

    /** Debug checks: nanoseconds by program, each pass finished before the next (slower in all). */
    @Volatile
    var profile: MutableMap<String, Long>? = null

    /** Debug checks: hears each pass's outputs, read back as float RGBA, after the pass ran (slow). */
    @Volatile
    var probe: ((DescreenPlan.Pass, Int, DescreenPlan.Tex, java.nio.FloatBuffer) -> Unit)? = null

    private class Program(val id: Int, val locations: HashMap<String, Int>)

    /** What the device's OpenGL ES lacks; any other failure to make a context may pass. */
    private class Lack(what: String) : Exception(what)

    @Volatile
    private var heldOff = false

    /** [block] run with the GPU path held off, as failures turn it off (debug checks of the fallback). */
    fun <T> whileOff(block: () -> T): T {
        heldOff = true
        try {
            return block()
        } finally {
            heldOff = false
        }
    }

    override val unusable: String?
        get() {
            if (heldOff) return "held off"
            off?.let { return it }
            if (ready != null) return off
            return try {
                executor.submit(Callable { setup() }).get(WAIT_LIMIT_MS, TimeUnit.MILLISECONDS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw CancellationException("descreen interrupted")
            } catch (e: Exception) {
                "setup: ${e.cause ?: e}".also { off = it }
            }
        }

    /** Counts a failed page; [FAILURES_OFF] in a row turn the runner off. */
    private fun failed(why: Any?) {
        val n = failures.incrementAndGet()
        if (n >= FAILURES_OFF) off = "failed $n pages in a row: $why"
    }

    override val maxSide: Int get() = sizes[0]

    override val accumulator: DescreenPlan.Format get() = acc

    override fun release() {
        if (ready == true) executor.execute(::letGo)
    }

    /** Lets go of the context, with all it holds, [idleReleaseMs] from now unless called again before. GL thread. */
    private fun releaseWhenIdle() {
        idle?.cancel(false)
        idle = executor.schedule(::letGo, idleReleaseMs, TimeUnit.MILLISECONDS)
    }

    /** Destroys the context: its shaders, framebuffer and vertex array go with it. GL thread. */
    private fun letGo() {
        idle?.cancel(false)
        if (ready != true) return
        ready = null
        prepared.drop()
        trim()
        programs.clear()
        // Each error is asked for at once: the next call replaces it.
        val errors = ArrayList<String>()
        fun tell(call: String, ok: Boolean) {
            if (!ok) errors += "$call 0x${EGL14.eglGetError().toString(16)}"
        }
        // A context left current is destroyed only once it no longer is, though its destroy succeeds.
        tell("eglMakeCurrent", EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT))
        if (surface != EGL14.EGL_NO_SURFACE) tell("eglDestroySurface", EGL14.eglDestroySurface(display, surface))
        tell("eglDestroyContext", EGL14.eglDestroyContext(display, context))
        surface = null
        context = null
        if (errors.isEmpty()) Log.i(TAG, "let go of") else Log.w(TAG, "not let go of: ${errors.joinToString()}")
    }

    /** Makes the context when there is none; why it could not, else null. A [Lack] sets [off], any other failure counts as a failed page. GL thread. */
    private fun setup(): String? {
        if (ready != null) return off
        ready = false
        var display: EGLDisplay? = null
        var context: EGLContext? = null
        var surface: EGLSurface? = null
        try {
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            val version = IntArray(2)
            check(display != EGL14.EGL_NO_DISPLAY && EGL14.eglInitialize(display, version, 0, version, 1)) { "no EGL display" }
            val configs = arrayOfNulls<EGLConfig>(1)
            val found = IntArray(1)
            val attrs = intArrayOf(EGL14.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT, EGL14.EGL_NONE)
            check(EGL14.eglChooseConfig(display, attrs, 0, configs, 0, 1, found, 0)) { "configs not told" }
            if (found[0] <= 0) throw Lack("no OpenGL ES 3 config")
            val extensions = EGL14.eglQueryString(display, EGL14.EGL_EXTENSIONS).orEmpty()
            val low = "EGL_IMG_context_priority" in extensions
            val plain = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE)
            val lowAttrs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL_CONTEXT_PRIORITY_LEVEL_IMG, EGL_CONTEXT_PRIORITY_LOW_IMG, EGL14.EGL_NONE)
            context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT, if (low) lowAttrs else plain, 0)
            if (context == EGL14.EGL_NO_CONTEXT && low) context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT, plain, 0)
            check(context != EGL14.EGL_NO_CONTEXT) { "no OpenGL ES 3 context" }
            surface = EGL14.EGL_NO_SURFACE
            if ("EGL_KHR_surfaceless_context" !in extensions) {
                surface = EGL14.eglCreatePbufferSurface(display, configs[0], intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
                check(surface != EGL14.EGL_NO_SURFACE) { "no pbuffer" }
            }
            check(EGL14.eglMakeCurrent(display, surface, surface, context)) { "context not made current" }
            val major = IntArray(1)
            val minor = IntArray(1)
            GLES30.glGetIntegerv(GLES30.GL_MAJOR_VERSION, major, 0)
            GLES30.glGetIntegerv(GLES30.GL_MINOR_VERSION, minor, 0)
            // textureGather needs 3.1.
            if (major[0] < 3 || major[0] == 3 && minor[0] < 1) throw Lack("OpenGL ES ${major[0]}.${minor[0]}")
            GLES30.glGetIntegerv(GLES30.GL_MAX_TEXTURE_SIZE, sizes, 0)
            for (f in listOf(DescreenPlan.Format.R16F, DescreenPlan.Format.RG16F, DescreenPlan.Format.RGBA16F, DescreenPlan.Format.R8)) {
                if (!renderable(f)) throw Lack("$f not renderable")
            }
            if (renderable(DescreenPlan.Format.RGBA32F)) acc = DescreenPlan.Format.RGBA32F
            val ids = IntArray(1)
            GLES30.glGenVertexArrays(1, ids, 0)
            vao = ids[0]
            GLES30.glGenFramebuffers(1, ids, 0)
            fbo = ids[0]
            vertex = shader(GLES30.GL_VERTEX_SHADER, DescreenShaders.VERTEX, "vertex")
            check(GLES30.glGetError() == GLES30.GL_NO_ERROR) { "GL error in setup" }
            this.display = display
            this.context = context
            this.surface = surface
            Log.i(TAG, "ready: ${GLES30.glGetString(GLES30.GL_VERSION)}, max side ${sizes[0]}, accumulator $acc${if (low) ", low priority" else ""}")
            ready = true
            releaseWhenIdle()
            return null
        } catch (e: Exception) {
            val why = e.message ?: e.toString()
            Log.w(TAG, "unusable: $why")
            // Nothing will run on what was made: let it go (the display stays initialized for the app's other users).
            if (display != null && display != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (context != null && context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
                if (surface != null && surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface)
            }
            if (e is Lack) {
                lacking = true
                off = why
            } else {
                ready = null
                failed(why)
            }
            return why
        }
    }

    /** Whether a texture of [f] can be drawn into; throws where memory ran out, which tells nothing of [f]. */
    private fun renderable(f: DescreenPlan.Format): Boolean {
        val ids = IntArray(1)
        GLES30.glGenTextures(1, ids, 0)
        val tex = ids[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex)
        GLES30.glTexStorage2D(GLES30.GL_TEXTURE_2D, 1, internal(f), 4, 4)
        GLES30.glGenFramebuffers(1, ids, 0)
        val fb = ids[0]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fb)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, tex, 0)
        val error = GLES30.glGetError()
        check(error != GLES30.GL_OUT_OF_MEMORY) { "GL out of memory in setup" }
        val ok = error == GLES30.GL_NO_ERROR && GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) == GLES30.GL_FRAMEBUFFER_COMPLETE
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glDeleteFramebuffers(1, intArrayOf(fb), 0)
        GLES30.glDeleteTextures(1, intArrayOf(tex), 0)
        while (GLES30.glGetError() != GLES30.GL_NO_ERROR) Unit
        return ok
    }

    private fun internal(f: DescreenPlan.Format): Int = when (f) {
        DescreenPlan.Format.RGBA8 -> GLES30.GL_RGBA8
        DescreenPlan.Format.R8 -> GLES30.GL_R8
        DescreenPlan.Format.R16F -> GLES30.GL_R16F
        DescreenPlan.Format.RG16F -> GLES30.GL_RG16F
        DescreenPlan.Format.RGBA16F -> GLES30.GL_RGBA16F
        DescreenPlan.Format.RGBA32F -> GLES30.GL_RGBA32F
    }

    private fun shader(type: Int, source: String, label: String): Int {
        val s = GLES30.glCreateShader(type)
        GLES30.glShaderSource(s, source)
        GLES30.glCompileShader(s)
        val ok = IntArray(1)
        GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) {
            val why = GLES30.glGetShaderInfoLog(s)
            GLES30.glDeleteShader(s)
            throw IllegalStateException("$label: compile failed: $why")
        }
        return s
    }

    private fun program(name: String): Program = programs.getOrPut(name) {
        val fs = shader(GLES30.GL_FRAGMENT_SHADER, DescreenShaders.source(name), name)
        val p = GLES30.glCreateProgram()
        GLES30.glAttachShader(p, vertex)
        GLES30.glAttachShader(p, fs)
        GLES30.glLinkProgram(p)
        GLES30.glDetachShader(p, fs)
        GLES30.glDeleteShader(fs)
        val ok = IntArray(1)
        GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0) {
            val why = GLES30.glGetProgramInfoLog(p)
            GLES30.glDeleteProgram(p)
            throw IllegalStateException("$name: link failed: $why")
        }
        Program(p, HashMap())
    }

    private fun location(p: Program, name: String): Int = p.locations.getOrPut(name) { GLES30.glGetUniformLocation(p.id, name) }

    /** A page uploaded ahead ([prepare]): its buffer, source and luma textures, and the ms it took. GL thread. */
    private class Prepared(val rgba: ByteBuffer, val width: Int, val height: Int, val textures: HashMap<Int, Int>, val ms: Long)

    /** The page uploaded ahead; its textures go back to the pool unless a run takes it. GL thread. */
    private val prepared = AheadSlot<Prepared> { p -> p.textures.values.forEach { free(it) } }

    override fun prepare(rgba: ByteBuffer, width: Int, height: Int) {
        // No context made for it: the run makes one, or counts that it could not.
        if (heldOff || off != null || ready != true || width > maxSide || height > maxSide) return
        executor.execute {
            // Let go of since the check above: the run makes it again.
            if (ready != true) return@execute
            val textures = HashMap<Int, Int>()
            try {
                prepared.drop()
                val t0 = SystemClock.elapsedRealtime()
                val pre = DescreenPlan.prelude(width, height)
                upload(pre, textures, rgba, width)
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
                GLES30.glBindVertexArray(vao)
                draw(pre.passes.single(), textures)
                GLES30.glFlush()
                prepared.put(Prepared(rgba, width, height, textures, SystemClock.elapsedRealtime() - t0))
            } catch (e: Exception) {
                Log.w(TAG, "prepare: $e")
                textures.values.forEach { free(it) }
            }
            releaseWhenIdle()
        }
    }

    override fun discard() {
        if (ready == true) executor.execute {
            if (ready != true) return@execute
            prepared.drop()
            trim()
            releaseWhenIdle()
        }
    }

    override fun run(tiles: List<DescreenPlan.Tile>, rgba: ByteBuffer, out: ByteBuffer, width: Int, height: Int, canceled: () -> Boolean, split: DescreenSplit?): Boolean {
        if (unusable != null) return false
        val stop = java.util.concurrent.atomic.AtomicBoolean(false)
        val job: Future<Boolean> = executor.submit(Callable { runNow(tiles, rgba, out, width, canceled = { stop.get() }, split) })
        val start = SystemClock.elapsedRealtime()
        while (true) {
            try {
                val ok = job.get(50, TimeUnit.MILLISECONDS)
                if (stop.get()) throw CancellationException("descreen canceled")
                return ok
            } catch (e: TimeoutException) {
                if (canceled()) stop.set(true)
                if (SystemClock.elapsedRealtime() - start > HANG_MS) {
                    off = "a page took over ${HANG_MS / 1000} s"
                    Log.w(TAG, "turned off: $off")
                    stop.set(true)
                    return false
                }
            } catch (e: InterruptedException) {
                stop.set(true)
                Thread.currentThread().interrupt()
                throw CancellationException("descreen interrupted")
            } catch (e: ExecutionException) {
                val cause = e.cause
                if (cause is CancellationException) throw cause
                Log.w(TAG, "page failed: $cause")
                failed(cause)
                return false
            }
        }
    }

    /** GL thread: runs [tiles]; throws [CancellationException] once [canceled]. */
    private fun runNow(tiles: List<DescreenPlan.Tile>, rgba: ByteBuffer, out: ByteBuffer, width: Int, canceled: () -> Boolean, split: DescreenSplit?): Boolean {
        // Let go of since the caller checked: made again.
        if (setup() != null) return false
        val textures = HashMap<Int, Int>()
        val fences = ArrayDeque<Long>()
        try {
            // A page uploaded ahead serves its only tile: its source and luma are there, the luma pass done.
            val pre = prepared.take { p -> tiles.size == 1 && p.rgba === rgba && p.width == tiles[0].width && p.height == tiles[0].height }
            pre?.let { textures.putAll(it.textures) }
            for (tile in tiles) {
                if (canceled()) throw CancellationException("descreen canceled")
                var t0 = SystemClock.elapsedRealtime()
                var first = 0
                if (pre != null) {
                    first = 1
                    split?.let { it.upload += pre.ms }
                } else {
                    Traces.section("descreen upload") {
                        upload(tile, textures, rgba, width)
                        GLES30.glFinish()
                    }
                }
                var t1 = SystemClock.elapsedRealtime()
                split?.let { it.upload += t1 - t0 }
                Traces.section("descreen passes") {
                    GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
                    GLES30.glBindVertexArray(vao)
                    for ((i, pass) in tile.passes.withIndex()) {
                        if (i < first) continue
                        val p0 = if (profile != null) SystemClock.elapsedRealtimeNanos() else 0L
                        draw(pass, textures)
                        profile?.let { times ->
                            GLES30.glFinish()
                            times.merge(pass.program, SystemClock.elapsedRealtimeNanos() - p0, Long::plus)
                        }
                        probe?.let { hear -> probeNow(pass, i, textures, hear) }
                        for (t in pass.inputs.map { it.second } + pass.outputs) {
                            if (tile.lastUse[t.id] == i && t.id != tile.result.id && t.id != tile.source.id) release(t, textures)
                        }
                        if (i % GROUP == GROUP - 1) {
                            fences.addLast(GLES30.glFenceSync(GLES30.GL_SYNC_GPU_COMMANDS_COMPLETE, 0))
                            GLES30.glFlush()
                            while (fences.size > 1) await(fences.removeFirst(), canceled)
                        }
                    }
                    fences.addLast(GLES30.glFenceSync(GLES30.GL_SYNC_GPU_COMMANDS_COMPLETE, 0))
                    GLES30.glFlush()
                    while (fences.isNotEmpty()) await(fences.removeFirst(), canceled)
                    check(GLES30.glGetError() == GLES30.GL_NO_ERROR) { "GL error in passes" }
                }
                t0 = SystemClock.elapsedRealtime()
                split?.let { it.passes += t0 - t1 }
                Traces.section("descreen readback") { readback(tile, textures.getValue(tile.result.id), out, width) }
                t1 = SystemClock.elapsedRealtime()
                split?.let { it.readback += t1 - t0 }
                for (id in textures.keys.toList()) textures.remove(id)?.let { free(it) }
            }
            failures.set(0)
            return true
        } finally {
            for (f in fences) GLES30.glDeleteSync(f)
            for (tex in textures.values) free(tex)
            trim()
            while (GLES30.glGetError() != GLES30.GL_NO_ERROR) Unit
            releaseWhenIdle()
        }
    }

    /** [tile]'s pixels of the page [rgba] ([width] px rows) into its source texture. */
    private fun upload(tile: DescreenPlan.Tile, textures: HashMap<Int, Int>, rgba: ByteBuffer, width: Int) {
        val src = texture(tile.source, textures)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, src)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 4)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ROW_LENGTH, width)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_SKIP_PIXELS, tile.left)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_SKIP_ROWS, tile.top)
        rgba.position(0)
        GLES30.glTexSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, tile.width, tile.height, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, rgba)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ROW_LENGTH, 0)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_SKIP_PIXELS, 0)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_SKIP_ROWS, 0)
    }

    /** The pixel pack buffer the result goes through on its way back, kept while its size holds. */
    private var pbo = 0
    private var pboBytes = 0L

    /** [tile]'s core of [result] into [out] (the page's RGBA, [width] px rows), through [pbo]: the GPU lays it out, the CPU only copies. */
    private fun readback(tile: DescreenPlan.Tile, result: Int, out: ByteBuffer, width: Int) {
        val (cx, cy, cw, ch) = tile.core.toList()
        val bytes = cw.toLong() * ch * 4
        if (pbo == 0) {
            val ids = IntArray(1)
            GLES30.glGenBuffers(1, ids, 0)
            pbo = ids[0]
        }
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, pbo)
        if (pboBytes < bytes) {
            GLES30.glBufferData(GLES30.GL_PIXEL_PACK_BUFFER, bytes.toInt(), null, GLES30.GL_STREAM_READ)
            pboBytes = bytes
        }
        try {
            GLES30.glFramebufferTexture2D(GLES30.GL_READ_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, result, 0)
            GLES30.glReadBuffer(GLES30.GL_COLOR_ATTACHMENT0)
            GLES30.glPixelStorei(GLES30.GL_PACK_ALIGNMENT, 4)
            GLES30.glReadPixels(cx, cy, cw, ch, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, 0)
            val mapped = GLES30.glMapBufferRange(GLES30.GL_PIXEL_PACK_BUFFER, 0, bytes.toInt(), GLES30.GL_MAP_READ_BIT) as? ByteBuffer
                ?: throw IllegalStateException("readback buffer not mapped")
            try {
                val row = cw * 4
                if (cw == width) {
                    mapped.position(0).limit(bytes.toInt())
                    out.position((tile.top + cy) * width * 4)
                    out.put(mapped)
                } else {
                    for (r in 0 until ch) {
                        mapped.limit(r * row + row).position(r * row)
                        out.position(((tile.top + cy + r) * width + tile.left + cx) * 4)
                        out.put(mapped)
                    }
                }
            } finally {
                GLES30.glUnmapBuffer(GLES30.GL_PIXEL_PACK_BUFFER)
            }
            check(GLES30.glGetError() == GLES30.GL_NO_ERROR) { "GL error in readback" }
        } finally {
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
        }
    }

    private fun probeNow(pass: DescreenPlan.Pass, index: Int, textures: HashMap<Int, Int>, hear: (DescreenPlan.Pass, Int, DescreenPlan.Tex, java.nio.FloatBuffer) -> Unit) {
        for (t in pass.outputs) {
            GLES30.glFramebufferTexture2D(GLES30.GL_READ_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, textures.getValue(t.id), 0)
            GLES30.glReadBuffer(GLES30.GL_COLOR_ATTACHMENT0)
            val float = t.format != DescreenPlan.Format.RGBA8 && t.format != DescreenPlan.Format.R8
            val n = t.width * t.height * 4
            val buf = java.nio.ByteBuffer.allocateDirect(n * (if (float) 4 else 1)).order(java.nio.ByteOrder.nativeOrder())
            GLES30.glReadPixels(0, 0, t.width, t.height, GLES30.GL_RGBA, if (float) GLES30.GL_FLOAT else GLES30.GL_UNSIGNED_BYTE, buf)
            val out = java.nio.FloatBuffer.allocate(n)
            for (k in 0 until n) out.put(if (float) buf.getFloat(k * 4) else (buf.get(k).toInt() and 255) / 255f)
            out.rewind()
            hear(pass, index, t, out)
        }
        // The draw framebuffer's attachment 0 is set again by the next pass.
        GLES30.glReadBuffer(GLES30.GL_COLOR_ATTACHMENT0)
    }

    private fun await(fence: Long, canceled: () -> Boolean) {
        val start = SystemClock.elapsedRealtime()
        try {
            while (true) {
                val r = GLES30.glClientWaitSync(fence, GLES30.GL_SYNC_FLUSH_COMMANDS_BIT, 20_000_000L)
                if (r == GLES30.GL_ALREADY_SIGNALED || r == GLES30.GL_CONDITION_SATISFIED) return
                check(r != GLES30.GL_WAIT_FAILED) { "fence wait failed" }
                if (canceled()) throw CancellationException("descreen canceled")
                if (SystemClock.elapsedRealtime() - start > WAIT_LIMIT_MS) {
                    off = "the GPU did not finish a group of passes in ${WAIT_LIMIT_MS / 1000} s"
                    throw IllegalStateException(off)
                }
            }
        } finally {
            GLES30.glDeleteSync(fence)
        }
    }

    private fun draw(pass: DescreenPlan.Pass, textures: HashMap<Int, Int>) {
        val p = program(pass.program)
        GLES30.glUseProgram(p.id)
        // Outputs first: making a texture binds it to the active unit, which would take an input's place.
        val targets = pass.outputs.map { texture(it, textures) }
        for ((unit, input) in pass.inputs.withIndex()) {
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0 + unit)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texture(input.second, textures))
            val loc = location(p, input.first)
            if (loc >= 0) GLES30.glUniform1i(loc, unit)
        }
        for ((name, v) in pass.uniforms) {
            val loc = location(p, name)
            if (loc < 0) continue
            val f = v.floats
            val n = (f?.size ?: v.ints!!.size) / v.size
            if (f != null) {
                when (v.size) {
                    1 -> GLES30.glUniform1fv(loc, n, f, 0)
                    2 -> GLES30.glUniform2fv(loc, n, f, 0)
                    4 -> GLES30.glUniform4fv(loc, n, f, 0)
                    else -> error("uniform size ${v.size}")
                }
            } else {
                val iv = v.ints!!
                when (v.size) {
                    1 -> GLES30.glUniform1iv(loc, n, iv, 0)
                    2 -> GLES30.glUniform2iv(loc, n, iv, 0)
                    4 -> GLES30.glUniform4iv(loc, n, iv, 0)
                    else -> error("uniform size ${v.size}")
                }
            }
        }
        val outs = pass.outputs
        for (i in 0 until 3) {
            val tex = targets.getOrElse(i) { 0 }
            GLES30.glFramebufferTexture2D(GLES30.GL_DRAW_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0 + i, GLES30.GL_TEXTURE_2D, tex, 0)
        }
        GLES30.glDrawBuffers(outs.size, DRAW_BUFFERS, 0)
        GLES30.glViewport(0, 0, outs[0].width, outs[0].height)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
    }

    /** The GL texture of [t], from the pool or made. */
    private fun texture(t: DescreenPlan.Tex, textures: HashMap<Int, Int>): Int = textures.getOrPut(t.id) {
        pool[DescreenPlan.kind(t)]?.removeFirstOrNull() ?: run {
            val ids = IntArray(1)
            GLES30.glGenTextures(1, ids, 0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, ids[0])
            GLES30.glTexStorage2D(GLES30.GL_TEXTURE_2D, 1, internal(t.format), t.width, t.height)
            val filter = if (t.linear) GLES30.GL_LINEAR else GLES30.GL_NEAREST
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, filter)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, filter)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            kinds[ids[0]] = DescreenPlan.kind(t)
            ids[0]
        }
    }

    private val kinds = HashMap<Int, String>()

    /** [t]'s texture back to the pool, for a later texture of its kind. */
    private fun release(t: DescreenPlan.Tex, textures: HashMap<Int, Int>) {
        val id = textures.remove(t.id) ?: return
        pool.getOrPut(DescreenPlan.kind(t)) { ArrayDeque() }.addLast(id)
    }

    private fun free(id: Int) {
        kinds[id]?.let { pool.getOrPut(it) { ArrayDeque() }.addLast(id) }
    }

    /** Lets go of every pooled texture and the readback buffer. */
    private fun trim() {
        if (pbo != 0) {
            GLES30.glDeleteBuffers(1, intArrayOf(pbo), 0)
            pbo = 0
            pboBytes = 0
        }
        val ids = pool.values.flatten().toIntArray()
        if (ids.isNotEmpty()) GLES30.glDeleteTextures(ids.size, ids, 0)
        ids.forEach { kinds.remove(it) }
        pool.clear()
    }

    private companion object {
        const val TAG = "GlesDescreen"
        const val GROUP = 4
        const val WAIT_LIMIT_MS = 10_000L
        const val FAILURES_OFF = 3

        /** How long a page may take before the caller stops waiting and turns the runner off. */
        const val HANG_MS = 60_000L

        val DRAW_BUFFERS = intArrayOf(GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_COLOR_ATTACHMENT1, GLES30.GL_COLOR_ATTACHMENT2)
        const val EGL_OPENGL_ES3_BIT = 0x40
        const val EGL_CONTEXT_PRIORITY_LEVEL_IMG = 0x3100
        const val EGL_CONTEXT_PRIORITY_LOW_IMG = 0x3103
    }
}

/** The app's one [GlesRunner]; its context goes after a minute without a page, as the GPU resampler's buffers do. */
internal object GlesDescreen : GlesRunner(idleReleaseMs = 60_000L)
