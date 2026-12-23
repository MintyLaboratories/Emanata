package minty.emanata.files

import android.app.Notification
import android.content.Intent
import minty.emanata.ui.ListActivity
import org.junit.Assert.assertEquals
import org.robolectric.Shadows.shadowOf

/**
 * Asserts that a tap on [shown] brings back the library already in the app's task, closing
 * what is over it, and that a task it starts is the launcher's own, so the icon returns to it.
 */
internal fun assertReturnsToTheLibrary(shown: Notification) {
    val intent = shadowOf(shown.contentIntent).savedIntent
    assertEquals(ListActivity::class.java.name, intent.component?.className)
    assertEquals(Intent.ACTION_MAIN to setOf(Intent.CATEGORY_LAUNCHER), intent.action to intent.categories)
    val flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
    assertEquals(flags, intent.flags and flags)
}
