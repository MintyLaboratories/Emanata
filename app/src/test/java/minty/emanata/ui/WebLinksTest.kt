package minty.emanata.ui

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.browser.customtabs.CustomTabsIntent
import androidx.test.core.app.ApplicationProvider
import minty.emanata.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import java.io.File

/** Links leave the app one way, to a browser, and only http and https ones. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WebLinksTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val screen = Robolectric.buildActivity(AboutActivity::class.java).setup().get()

    @Test
    fun webLinksOpenInTheBrowserOrOverTheApp() {
        for (link in listOf("https://comics.example/a?b=c", "HTTP://comics.example/")) {
            WebLinks.open(screen, link)
            val sent = shadowOf(screen).nextStartedActivity
            assertEquals(Intent.ACTION_VIEW, sent.action)
            assertEquals(Uri.parse(link), sent.data)
            assertEquals(setOf(Intent.CATEGORY_BROWSABLE), sent.categories)
            assertFalse(sent.hasExtra(CustomTabsIntent.EXTRA_SESSION))
        }
        WebLinks.open(screen, "https://comics.example/", over = true)
        assertTrue(shadowOf(screen).nextStartedActivity.hasExtra(CustomTabsIntent.EXTRA_SESSION))
    }

    @Test
    fun anythingElseStartsNothingAndSaysSo() {
        val others = listOf(
            "intent://comics.example/#Intent;scheme=https;end", "file:///sdcard/a.html", "content://comics.example/1", "javascript:alert(1)", "tel:123",
            "market://details?id=a", "comics.example/a", "https:", "https:///a", ""
        )
        for (link in others) for (over in listOf(false, true)) {
            ShadowToast.reset()
            WebLinks.open(screen, link, over)
            assertNull(link, shadowOf(screen).nextStartedActivity)
            assertEquals(link, context.getString(R.string.link_not_web), ShadowToast.getTextOfLatestToast())
        }
    }

    /** Reads the sources: no screen starts a browser by itself. */
    @Test
    fun noOtherCodeOpensLinks() {
        val direct = Regex("""Intent\.ACTION_VIEW\b|\.launchUrl\(""")
        val files = File("src/main/java").walkTopDown().filter { it.extension == "kt" }.toList()
        assertTrue(files.size > 100)
        assertEquals(listOf("WebLinks.kt"), files.filter { direct.containsMatchIn(it.readText()) }.map { it.name })
    }
}
