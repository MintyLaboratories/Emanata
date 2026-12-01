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
    /** Longest issue URL made; GitHub refuses much longer ones. */
    const val MAX_URL = 8000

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

    /** [edits] inlined as a code block, or a note to attach the exported file when absent. */
    fun translationBody(env: FeedbackEnv, languageTag: String, languageName: String, edits: String?): String {
        val changes = if (edits == null) ATTACH else {
            val fence = "`".repeat(maxOf(3, (Regex("`+").findAll(edits).maxOfOrNull { it.value.length } ?: 0) + 1))
            "$fence\n${edits.trimEnd()}\n$fence"
        }
        return "**Language:** $languageTag ($languageName)\n\n**App version:** ${env.app}\n\n## Changes\n\n\n$changes\n"
    }

    /** Placeholder for translations too long to inline. */
    const val ATTACH = "Attach the exported file here."

    fun bugUrl(env: FeedbackEnv) = issueUrl(BUG_TITLE, bugBody(env))

    fun featureUrl(env: FeedbackEnv) = issueUrl(FEATURE_TITLE, featureBody(env))

    /** Inlines [edits] when the URL stays within [MAX_URL], else asks to attach the file. */
    fun translationUrl(env: FeedbackEnv, languageTag: String, languageName: String, edits: String? = null): String {
        val title = translationTitle(languageName)
        val inline = edits?.let { issueUrl(title, translationBody(env, languageTag, languageName, it)) }
        return inline?.takeIf { it.length <= MAX_URL }
            ?: issueUrl(title, translationBody(env, languageTag, languageName, null))
    }

    fun issueUrl(title: String, body: String) =
        "${Notices.SOURCE_URL}/issues/new?title=${encode(title)}&body=${encode(body)}"

    private fun encode(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
}
