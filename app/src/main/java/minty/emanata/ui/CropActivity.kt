package minty.emanata.ui

import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.Rect
import android.os.Bundle
import android.widget.ProgressBar
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import minty.emanata.R
import minty.emanata.data.Prefs
import minty.emanata.reader.Decoders
import minty.emanata.reader.Fit
import minty.emanata.reader.Target
import minty.emanata.util.AppDispatchers
import com.google.android.material.appbar.MaterialToolbar
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Crops an image (or a rendered page) and saves the result with the device's pictures ([PictureSaver]).
 * The crop and rotation go on through a rotated screen and a resized window, which the manifest leaves to this screen.
 */
class CropActivity : ThemedActivity() {

    private lateinit var cropView: CropView
    private lateinit var progress: ProgressBar
    private var bitmap: Bitmap? = null
    private var sourcePath: String? = null
    private var saving: Job? = null
    private val pictures = PictureSaver(this)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ReaderBrightness.apply(window, Prefs(this).screenBrightness)
        setContentView(R.layout.activity_crop)

        val toolbar = findViewById<MaterialToolbar>(R.id.crop_toolbar)
        setSupportActionBar(toolbar)
        toolbar.setNavigationOnClickListener { finish() }

        cropView = findViewById(R.id.crop_view)
        progress = findViewById(R.id.crop_progress)

        findViewById<android.view.View>(R.id.crop_rotate).setOnClickListener { rotate() }
        findViewById<android.view.View>(R.id.crop_save).setOnClickListener { pictures.whenAllowed(::save) }

        sourcePath = intent.getStringExtra(EXTRA_PATH)
        if (sourcePath == null) {
            finish()
            return
        }
        load()
    }

    override fun onThemeTaken() = Recolor.by(this, findViewById(android.R.id.content), R.layout.activity_crop)

    private fun load() {
        val path = sourcePath ?: return
        progress.visibility = android.view.View.VISIBLE
        lifecycleScope.launch {
            val decoded = withContext(AppDispatchers.io) { decodeCapped(path, 3000) }
            progress.visibility = android.view.View.GONE
            if (decoded == null) {
                toast(R.string.error_open)
                finish()
            } else {
                bitmap = decoded
                cropView.setBitmap(decoded)
            }
        }
    }

    private fun rotate() {
        val current = bitmap ?: return
        val matrix = Matrix().apply { postRotate(90f) }
        val rotated = Bitmap.createBitmap(current, 0, 0, current.width, current.height, matrix, true)
        bitmap = rotated
        cropView.setBitmap(rotated)
    }

    /** Saves the crop and closes; a tap while that goes on saves no second one. */
    private fun save() {
        val current = bitmap ?: return
        if (saving?.isActive == true || isFinishing) return
        val rect: Rect = cropView.bitmapCropRect()
        progress.visibility = android.view.View.VISIBLE
        saving = lifecycleScope.launch {
            val failure = withContext(NonCancellable + AppDispatchers.io) { runCatching { cropAndSave(current, rect) }.exceptionOrNull() }
            progress.visibility = android.view.View.GONE
            if (failure == null) {
                toast(R.string.page_saved)
                setResult(RESULT_OK)
                finish()
            } else {
                Toast.makeText(this@CropActivity, PictureSaver.failure(this@CropActivity, R.string.crop_failed, failure), Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun cropAndSave(source: Bitmap, rect: Rect) {
        val safe = Rect(
            rect.left.coerceIn(0, source.width - 1),
            rect.top.coerceIn(0, source.height - 1),
            rect.right.coerceIn(1, source.width),
            rect.bottom.coerceIn(1, source.height)
        )
        val cropped = Bitmap.createBitmap(source, safe.left, safe.top, safe.width(), safe.height())
        try {
            pictures.save(cropped, "crop")
        } finally {
            if (cropped !== source) cropped.recycle()
        }
    }

    private fun decodeCapped(path: String, maxDim: Int): Bitmap? =
        runCatching { Decoders.decode(File(path), Target(maxDim, maxDim, Fit.SHRINK)) }.getOrNull()

    private fun toast(res: Int) = Toast.makeText(this, res, Toast.LENGTH_SHORT).show()

    companion object {
        const val EXTRA_PATH = "extra_path"
    }
}
