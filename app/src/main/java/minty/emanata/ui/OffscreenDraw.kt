package minty.emanata.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorSpace
import android.graphics.HardwareRenderer
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.RenderNode
import android.hardware.HardwareBuffer
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.SystemClock
import androidx.annotation.RequiresApi

/**
 * Draws on the GPU, off screen, into a [width] x [height] buffer of its own through the app's
 * renderer ([HardwareRenderer], as views are drawn), and waits until the GPU has finished: to
 * time what a draw costs ([draw]) or read what it made ([drawn]). Used from one thread at a
 * time; [close] lets go of the buffers.
 */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
class OffscreenDraw(val width: Int, val height: Int) : AutoCloseable {
    private val reader = ImageReader.newInstance(
        width, height, PixelFormat.RGBA_8888, 2, HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE or HardwareBuffer.USAGE_GPU_COLOR_OUTPUT
    )
    private val node = RenderNode("offscreen").apply { setPosition(0, 0, width, height) }
    private val renderer = HardwareRenderer().apply {
        setSurface(reader.surface)
        setContentRoot(node)
        isOpaque = false
    }

    /** Draws what [record] puts on a canvas the buffer's size, cleared first, and waits for the GPU to finish; false when it could not. */
    fun draw(record: (Canvas) -> Unit): Boolean {
        val image = rendered(record) ?: return false
        image.close()
        return true
    }

    /** As [draw], then reads the pixels drawn back into a new immutable ARGB_8888 bitmap; null when it could not. */
    fun drawn(record: (Canvas) -> Unit): Bitmap? = rendered(record)?.use { image ->
        image.hardwareBuffer?.use { buffer ->
            Bitmap.wrapHardwareBuffer(buffer, ColorSpace.get(ColorSpace.Named.SRGB))?.let { wrapped ->
                wrapped.copy(Bitmap.Config.ARGB_8888, false).also { wrapped.recycle() }
            }
        }
    }

    /** The image [record] drew, once the GPU finished it; null when the frame was not drawn. */
    private fun rendered(record: (Canvas) -> Unit): Image? {
        val canvas = node.beginRecording(width, height)
        try {
            canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
            record(canvas)
        } finally {
            node.endRecording()
        }
        val sync = renderer.createRenderRequest().setWaitForPresent(true).syncAndDraw()
        if (sync and NOT_DRAWN != 0) return null
        val image = next() ?: return null
        val fence = image.fence
        if (fence.isValid && !fence.awaitForever()) {
            image.close()
            return null
        }
        return image
    }

    /** The frame just queued, waiting [QUEUE_MS] at most for it to arrive. */
    private fun next(): Image? {
        val until = SystemClock.uptimeMillis() + QUEUE_MS
        while (true) {
            reader.acquireLatestImage()?.let { return it }
            if (SystemClock.uptimeMillis() >= until) return null
            Thread.sleep(1)
        }
    }

    override fun close() {
        renderer.destroy()
        node.discardDisplayList()
        reader.close()
    }

    private companion object {
        /** [HardwareRenderer.syncAndDraw] results meaning no frame came of it. */
        const val NOT_DRAWN = HardwareRenderer.SYNC_LOST_SURFACE_REWARD_IF_FOUND or HardwareRenderer.SYNC_CONTEXT_IS_STOPPED or
            HardwareRenderer.SYNC_FRAME_DROPPED

        const val QUEUE_MS = 500L
    }
}
