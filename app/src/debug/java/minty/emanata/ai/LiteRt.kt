package minty.emanata.ai

import android.graphics.Bitmap
import android.util.Log
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Environment
import com.google.ai.edge.litert.TensorBuffer
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * LiteRT (Google's TensorFlow Lite runtime) through its compiled-model API, beside [LibNcnn]:
 * debug and bench builds only, for AiCheckService's timing. Opens a model's
 * [ModelFiles.tflite], converted on a PC for one tile size (`tools/litert/convert.py`), on the
 * GPU (OpenCL or OpenGL ES, as LiteRT picks) or the CPU. Tiles go through float tensors
 * ([TensorPixels]). Every call runs on one thread of its own ([OneThread]).
 */
internal object LiteRt : InferenceRuntime {
    private const val TAG = "LiteRt"

    /** The name of the thread every LiteRT call runs on. */
    const val THREAD = "ai-litert"

    private val worker = OneThread(THREAD)

    private val environment: Environment? by lazy {
        worker.run { runCatching { Environment.create() }.onFailure { Log.w(TAG, "LiteRT does not load", it) }.getOrNull() }
    }

    override val available: Boolean get() = environment != null

    /** Whether LiteRT's GPU accelerator loaded. */
    val gpuLoaded: Boolean by lazy {
        val env = environment ?: return@lazy false
        worker.run { runCatching { Accelerator.GPU in env.getAvailableAccelerators() }.getOrDefault(false) }
    }

    /**
     * The GPU as ncnn found it (the same device), when LiteRT's GPU accelerator loaded. Its
     * memory budget and buffer limit are ncnn's: LiteRT reports neither.
     */
    override fun gpu(): GpuInfo? = if (gpuLoaded) LibNcnn.gpu() else null

    /**
     * [files]' `.tflite` on the GPU when [gpu] and LiteRT's GPU accelerator loaded, in fp16
     * when [fp16]; else on [threads] CPU threads. Null without a `.tflite`, or when it does
     * not compile for that accelerator.
     */
    override fun open(files: ModelFiles, gpu: Boolean, threads: Int, fp16: Boolean): TileModel? {
        val file = files.tflite ?: return null
        val env = environment ?: return null
        val onGpu = gpu && gpuLoaded
        return worker.run {
            try {
                val options = if (onGpu) {
                    CompiledModel.Options(Accelerator.GPU).apply {
                        gpuOptions = CompiledModel.GpuOptions(
                            precision = if (fp16) CompiledModel.GpuOptions.Precision.FP16 else CompiledModel.GpuOptions.Precision.FP32
                        )
                    }
                } else {
                    CompiledModel.Options(Accelerator.CPU).apply { cpuOptions = CompiledModel.CpuOptions(numThreads = threads) }
                }
                val model = CompiledModel.create(file.path, options, env)
                val inputs = model.createInputBuffers()
                val outputs = model.createOutputBuffers()
                val inSide = inputs.singleOrNull()?.let { side(it.readFloat().size) }
                val outSide = outputs.singleOrNull()?.let { side(it.readFloat().size) }
                if (inSide == null || outSide == null) {
                    Log.w(TAG, "${file.name}: not one square RGB input and output")
                    (inputs + outputs).forEach { it.close() }
                    model.close()
                    null
                } else {
                    Opened(model, inputs.single(), outputs.single(), inSide, outSide, onGpu, files, worker)
                }
            } catch (e: Exception) {
                Log.w(TAG, "${file.name} does not open on the ${if (onGpu) "GPU" else "CPU"}", e)
                null
            }
        }
    }

    /** The side of a square RGB tensor of [values] floats; null when it is not one. */
    internal fun side(values: Int): Int? {
        if (values <= 0 || values % 3 != 0) return null
        val s = sqrt((values / 3).toDouble()).toInt()
        return if (s * s * 3 == values) s else null
    }

    /** A model compiled for [inSide] px tiles, writing [outSide] px ones, on thread [worker]. */
    private class Opened(
        private var model: CompiledModel?,
        private val input: TensorBuffer,
        private val output: TensorBuffer,
        private val inSide: Int,
        private val outSide: Int,
        override val onGpu: Boolean,
        private val files: ModelFiles,
        private val worker: OneThread
    ) : TileModel {
        override val fixedSize: Int get() = inSide

        private val values = FloatArray(inSide * inSide * 3)
        private val region = IntArray(inSide * inSide)
        private val cropped = IntArray(outSide * outSide)

        override fun run(src: Bitmap, input: Box, dst: Bitmap?, crop: Box?, dx: Int, dy: Int): Dims? = worker.run {
            val m = model
            if (m == null) {
                Log.w(TAG, "tile $input: model closed")
                return@run null
            }
            if (input.width != inSide || input.height != inSide) {
                Log.w(TAG, "tile $input: compiled for $inSide px only")
                return@run null
            }
            val x0 = max(0, input.x)
            val y0 = max(0, input.y)
            val box = Box(x0, y0, min(src.width, input.x + inSide) - x0, min(src.height, input.y + inSide) - y0)
            if (box.width <= 0 || box.height <= 0) return@run null
            try {
                src.getPixels(region, 0, box.width, box.x, box.y, box.width, box.height)
                TensorPixels.pack(region, box, input, files.inScale, values)
                this.input.writeFloat(values)
                m.run(listOf(this.input), listOf(output))
                if (dst != null && crop != null) {
                    TensorPixels.unpack(output.readFloat(), outSide, crop, files.outScale, cropped)
                    dst.setPixels(cropped, 0, crop.width, dx, dy, crop.width, crop.height)
                }
                Dims(outSide, outSide)
            } catch (e: Exception) {
                Log.w(TAG, "tile $input failed", e)
                null
            }
        }

        override fun trim() = Unit

        override fun close() = worker.run {
            val m = model ?: return@run
            model = null
            input.close()
            output.close()
            m.close()
        }
    }
}
