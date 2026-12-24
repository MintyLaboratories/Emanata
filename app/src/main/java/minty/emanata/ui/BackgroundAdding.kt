package minty.emanata.ui

import android.content.Context
import android.net.Uri
import android.widget.Toast
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import minty.emanata.R
import minty.emanata.theme.BackgroundImage
import minty.emanata.theme.BackgroundImages
import minty.emanata.theme.ThemeBackground
import minty.emanata.theme.ThemeStore
import minty.emanata.util.AppDispatchers
import minty.emanata.util.Locales

/** Adds a picture to a theme as its background, going on while the Theme screen is made again, as by turning the device, or closed. */
class BackgroundAdding : ViewModel() {
    /** The picture being added; null when none is. */
    var job: Job? = null
        get() = field?.takeIf { it.isActive }
        private set

    /** Keeps a copy of the picture at [uri] and sets it behind theme [id], unless another image, or none, was picked since, or tells that it can't. */
    fun add(context: Context, uri: Uri, id: String) {
        val app = context.applicationContext
        val store = ThemeStore(app)
        val asked = store.askBackground(id)
        job = viewModelScope.launch {
            val name = withContext(NonCancellable) {
                withContext(AppDispatchers.io) {
                    runCatching { app.contentResolver.openInputStream(uri)?.use(BackgroundImages(app)::keep) }.getOrNull()
                }?.also {
                    store.setBackground(id, ThemeBackground(BackgroundImage.File(it), ThemeBackground.shownOpacity(store.background(id)) ?: ThemeBackground.DEFAULT_OPACITY), asked)
                }
            }
            ensureActive()
            if (name == null) Toast.makeText(app, Locales.localized(app).getText(R.string.theme_background_failed), Toast.LENGTH_LONG).show()
        }
    }
}
