package minty.emanata.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Picture
import android.os.Build
import androidx.annotation.RequiresApi

/**
 * Draws on the GPU, off screen, into a new [width] x [height] hardware bitmap through the app's
 * renderer, as views are drawn ([Bitmap.createBitmap] of a recorded [Picture]), which returns
 * once the GPU has drawn it: to time what a draw costs ([draw]) or read what it made ([drawn]).
 * Each draw allocates its own buffer.
 */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
class OffscreenDraw(val width: Int, val height: Int) : AutoCloseable {
    /** Draws what [record] puts on a canvas the buffer's size, then lets go of the result; false when it could not. */
    fun draw(record: (Canvas) -> Unit): Boolean {
        val drawn = rendered(record) ?: return false
        drawn.recycle()
        return true
    }

    /** As [draw], then reads the pixels drawn back into a new immutable ARGB_8888 bitmap; null when it could not. */
    fun drawn(record: (Canvas) -> Unit): Bitmap? {
        val drawn = rendered(record) ?: return null
        return try {
            drawn.copy(Bitmap.Config.ARGB_8888, false)
        } finally {
            drawn.recycle()
        }
    }

    /** As [draw], keeping what was drawn: a new hardware bitmap; null when it could not be made. */
    fun hardware(record: (Canvas) -> Unit): Bitmap? = rendered(record)

    /** The hardware bitmap [record] drew; null when it could not be made. */
    private fun rendered(record: (Canvas) -> Unit): Bitmap? {
        // A picture of its own each time, so none holds the last draw's bitmaps.
        val picture = Picture()
        val canvas = picture.beginRecording(width, height)
        try {
            record(canvas)
        } finally {
            picture.endRecording()
        }
        return runCatching { Bitmap.createBitmap(picture, width, height, Bitmap.Config.HARDWARE) }.getOrNull()
    }

    override fun close() = Unit
}
