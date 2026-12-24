package minty.emanata.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.browser.customtabs.CustomTabsIntent
import minty.emanata.R

/** The one way out to a browser: links the app opens in another app, http and https only, whoever wrote them. */
internal object WebLinks {
    /** True for an address a browser opens: http or https, with a host. */
    fun isWeb(uri: Uri): Boolean =
        (uri.scheme.equals("https", ignoreCase = true) || uri.scheme.equals("http", ignoreCase = true)) && !uri.host.isNullOrEmpty()

    /**
     * Opens [link] in the browser app, or [over] this one (Custom Tabs). Says so when it is no web
     * address, which nothing is asked to open, and says [none] when no app can open it.
     */
    fun open(context: Context, link: String, over: Boolean = false, none: String = context.getString(R.string.search_no_browser)) {
        val uri = Uri.parse(link)
        if (!isWeb(uri)) return Toast.makeText(context, R.string.link_not_web, Toast.LENGTH_SHORT).show()
        try {
            if (over) CustomTabsIntent.Builder().setShowTitle(true).build().launchUrl(context, uri)
            else context.startActivity(Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(context, none, Toast.LENGTH_LONG).show()
        }
    }
}
