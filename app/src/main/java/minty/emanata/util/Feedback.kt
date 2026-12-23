package minty.emanata.util

import java.net.URLEncoder

/** What a feedback issue says the app runs on. */
data class FeedbackEnv(
    val version: String,
    val buildType: String,
    val androidRelease: String,
    val sdk: Int,
    val device: String,
    val screen: String,
    val language: String,
) {
    /** "Emanata 1.3 (release)". */
    val app: String get() = "Emanata $version ($buildType)"

    /** "Emanata 1.3 (release), Android 14 (API 34)". */
    val versions: String get() = "$app, Android $androidRelease (API $sdk)"

    /** [versions], then the device, screen and app language. */
    val full: String get() = "$versions, $device, $screen, $language"
}

/**
 * Prefilled GitHub issues for About's feedback buttons: `<SOURCE_URL>/issues/new?title=…&body=…`.
 * The bodies match `.github/ISSUE_TEMPLATE`; everything stays editable on GitHub.
 */
object Feedback {
    const val BUG_TITLE = "bug/"
    const val FEATURE_TITLE = "feat/"

    fun translationTitle(languageName: String) = "lang/$languageName: "

    fun bugBody(env: FeedbackEnv) = """
        **Environment:** ${env.full}

        ## Steps
        1.
        2.

        **Expected:**

        **Actual:**

        ## Workaround

        ## Suggested fix
    """.trimIndent() + "\n"

    fun featureBody(env: FeedbackEnv) = """
        **Environment:** ${env.versions}

        ## Idea

        ## Why

        ## Example
    """.trimIndent() + "\n"

    /** The app's English texts, by key, in the public source. */
    const val STRINGS_URL = "${Notices.SOURCE_URL}/blob/main/app/src/main/res/values/strings.xml"

    fun translationBody(env: FeedbackEnv, languageTag: String, languageName: String) = """
        **Language:** $languageTag ($languageName)

        **App version:** ${env.app}

        ## Changes


        List each key with its new text. The keys and the English texts: $STRINGS_URL
    """.trimIndent() + "\n"

    fun bugUrl(env: FeedbackEnv) = issueUrl(BUG_TITLE, bugBody(env))

    fun featureUrl(env: FeedbackEnv) = issueUrl(FEATURE_TITLE, featureBody(env))

    fun translationUrl(env: FeedbackEnv, languageTag: String, languageName: String) =
        issueUrl(translationTitle(languageName), translationBody(env, languageTag, languageName))

    fun issueUrl(title: String, body: String) =
        "${Notices.SOURCE_URL}/issues/new?title=${encode(title)}&body=${encode(body)}"

    private fun encode(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
}
