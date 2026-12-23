package minty.emanata.data

/** What two-page reading makes of pages inserted among a book's numbered ones (`156b`), and whether paged reading shows them. */
enum class InsertedPages(val key: String) {
    /** Paired like any page; the pages after them move on by one. */
    NORMAL("normal"),

    /** Each on a screen of its own; the pages around them pair by their numbers. */
    ALONE("alone"),

    /** Left out of paged reading. */
    HIDE("hide");

    companion object {
        /** The choice stored as [key]; alone when unknown. */
        fun of(key: String?): InsertedPages = entries.firstOrNull { it.key == key } ?: ALONE
    }
}
