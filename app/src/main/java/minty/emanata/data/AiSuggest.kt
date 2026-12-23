package minty.emanata.data

/** "Suggest AI models": what the reader does with a model that would help a folder's books ([minty.emanata.ai.AiSuggestion]). */
enum class AiSuggest(val key: String) {
    /** Offers it in a bar. */
    ASK("ask"),

    /** Uses it, saying so in a bar with Undo. */
    AUTO("auto"),

    /** Suggests nothing. */
    OFF("off");

    companion object {
        val DEFAULT = ASK

        fun of(key: String?): AiSuggest = entries.firstOrNull { it.key == key } ?: DEFAULT
    }
}
