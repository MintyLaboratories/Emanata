package minty.emanata.ai

import android.app.ActivityManager
import android.content.Context

/**
 * Which models this device can run at all: [BuiltInModels.QUICK_DESCREEN] needs OpenGL ES 3.1.
 * One it can't run is shown by the pickers, but not picked there; picked elsewhere, as by a
 * restored backup, it counts as none ([Models.at]) and stays kept.
 */
object DeviceModels {
    private const val GLES_3_1 = 0x00030001

    /** The device's OpenGL ES as the system tells it, the major version in the upper 16 bits; 0 untold. */
    @Volatile
    internal var gles = 0

    /** Asks the system for the device's OpenGL ES. */
    fun init(context: Context) {
        gles = context.getSystemService(ActivityManager::class.java)?.deviceConfigurationInfo?.reqGlEsVersion ?: 0
    }

    /** False for a model this device can't run: by the version the system tells, or once the GPU was found [lacking][DescreenGpu.lacking]. */
    fun runs(m: AiModel): Boolean = m != BuiltInModels.QUICK_DESCREEN || (gles == 0 || gles >= GLES_3_1) && !GlesDescreen.lacking
}
