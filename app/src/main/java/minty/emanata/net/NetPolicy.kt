package minty.emanata.net

import androidx.annotation.VisibleForTesting
import java.util.concurrent.CopyOnWriteArrayList

/** Network work nobody asked for, by what the skip choices ([NetSkip]) say of it. */
enum class NetWork {
    /** A cover of a book on a share, its row on screen. */
    COVER,

    /** A cover of a book on a share whose row is not on screen (bound ahead of a scroll). */
    COVER_OFF_SCREEN,

    /** Reading share books for their hashes: similar books, exact copies. */
    HASHING,

    /** Share bytes fetched before they are read, beyond the page being read. */
    READ_AHEAD,

    /** A model or detector download the app starts or resumes by itself. */
    DOWNLOAD,

    /** Any other background network use: folder facts, page sizes and ComicInfo read from shares; search sites' icons. */
    OTHER
}

/** One choice in "Skip on metered connections" or "On slow shares, skip", stored by [key]. */
enum class NetSkip(val key: String) {
    COVERS("covers"),
    HASHING("hashing"),
    READ_AHEAD("read_ahead"),
    DOWNLOADS("downloads"),

    /** Any network use the user did not start: every other choice, and [NetWork.OTHER]. */
    ANY("any");

    companion object {
        /** The choices [stored] names, comma-separated; unknown names are left out. */
        fun parse(stored: String): Set<NetSkip> =
            stored.split(',').mapNotNullTo(LinkedHashSet()) { name -> entries.firstOrNull { it.key == name.trim() } }

        /** [skips] as [parse] reads them, in declaration order. */
        fun format(skips: Set<NetSkip>): String = entries.filter { it in skips }.joinToString(",") { it.key }

        /** The choices offered for metered connections. */
        val METERED_CHOICES = listOf(COVERS, HASHING, READ_AHEAD, DOWNLOADS, ANY)

        /** The choices offered for slow shares: downloads come from the internet, not shares. */
        val SLOW_CHOICES = listOf(COVERS, HASHING, READ_AHEAD, ANY)

        /**
         * [current] after the user ticks ([checked]) or unticks [choice] among [offered]: ticking
         * [ANY] ticks every choice, unticking another unticks [ANY] too.
         */
        fun toggle(current: Set<NetSkip>, choice: NetSkip, checked: Boolean, offered: List<NetSkip>): Set<NetSkip> = when {
            choice == ANY && checked -> offered.toSet()
            checked -> current + choice
            else -> current - choice - ANY
        }
    }
}

/** "Actions I start on metered connections": what opening a book on a share, a Download or a Compare tap does there. */
enum class MeteredStart(val key: String) {
    /** Never runs on a metered connection. */
    BLOCK("block"),

    /** Asks first when it moves more than the large-book size ([NetRules.largeMb]). */
    ASK("ask"),

    /** Always runs. */
    ALLOW("allow");

    companion object {
        /** The choice stored as [key]; null when none is. */
        fun of(key: String?): MeteredStart? = entries.firstOrNull { it.key == key }
    }
}

/** "Background network use on metered connections": a preset of the other metered choices. */
enum class MeteredUse(val key: String) {
    /** Nothing uses the network on a metered connection, not even what the user starts ([NetRules.meteredNone]). */
    NONE("none"),

    /** Every "Skip on metered connections" choice ticked. */
    LIMITED("limited"),

    /** No "Skip on metered connections" choice ticked. */
    FULL("full");

    companion object {
        /** The choice stored as [key]; null when none is. */
        fun of(key: String?): MeteredUse? = entries.firstOrNull { it.key == key }

        /** The preset [rules] match; null when the skip choices were changed by hand to neither. */
        fun of(rules: NetRules): MeteredUse? = when {
            rules.meteredNone -> NONE
            NetSkip.ANY in rules.metered || rules.metered.containsAll(NetSkip.METERED_CHOICES) -> LIMITED
            rules.metered.isEmpty() -> FULL
            else -> null
        }
    }
}

/**
 * What is skipped on a metered connection ([metered]) and on a slow share ([slow]); [meteredNone]:
 * every transfer on a metered connection is blocked, background or user-started; [started]: what
 * an action the user starts does on a metered connection otherwise, asking above [largeMb];
 * [askModels]: "AI model downloads" asks before each model or detector download the user did not
 * just confirm (minty.emanata.ai.ModelDownloads).
 */
data class NetRules(
    val metered: Set<NetSkip> = METERED_DEFAULT,
    val slow: Set<NetSkip> = SLOW_DEFAULT,
    val meteredNone: Boolean = false,
    val started: MeteredStart = MeteredStart.ASK,
    val largeMb: Int = LARGE_MB_DEFAULT,
    val askModels: Boolean = true
) {
    /** The bytes above which [MeteredStart.ASK] asks. */
    val largeBytes: Long get() = largeMb.toLong() * 1_000_000

    companion object {
        /** Every optional item on metered connections. */
        val METERED_DEFAULT: Set<NetSkip> = NetSkip.METERED_CHOICES.toSet()

        /** Background hashing, read-ahead beyond the page shown, covers of rows not on screen. */
        val SLOW_DEFAULT: Set<NetSkip> = setOf(NetSkip.COVERS, NetSkip.HASHING, NetSkip.READ_AHEAD)

        /** "Large book size", in MB (10^6 bytes). */
        const val LARGE_MB_DEFAULT = 100
    }
}

/**
 * Decides whether optional network work may run now: not on a metered connection ([Metered]) when
 * the user skips it there, not on a slow share ([ShareSpeeds]) when skipped there. Actions the user
 * starts (opening a book on a share, a Download or Compare tap) follow [start]; under
 * [NetRules.meteredNone] nothing reaches a share on a metered connection ([blocksAll]).
 */
object NetPolicy {
    /** Why work was held back: the connection is metered, or the share slow. */
    enum class Why { METERED, SLOW }

    /** What an action the user started does now: runs, asks first, or does not run. */
    enum class Start { RUN, ASK, BLOCK }

    /** The skip choices; the settings set them. */
    @Volatile
    var rules: NetRules = NetRules()
        set(value) {
            val old = field
            field = value
            if (old != value) changed()
        }

    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    /** Calls [listener], on any thread, whenever work held back may run now, or the reverse ([changed]). */
    fun listen(listener: () -> Unit) {
        listeners += listener
    }

    /** Stops calling [listener]. */
    fun unlisten(listener: () -> Unit) {
        listeners -= listener
    }

    /** Tells the listeners: the connection turned metered or not, a share fast or slow, or the rules changed. */
    fun changed() {
        for (listener in listeners) listener()
    }

    /**
     * Why [work] is held back under [rules] on a [metered] connection, on a [slow] share; null
     * when it may run. [NetSkip.ANY] holds back everything; on slow shares, [NetSkip.COVERS]
     * holds back only covers not on screen, those shown being fetched as they are needed.
     */
    fun why(work: NetWork, metered: Boolean, slow: Boolean, rules: NetRules): Why? = when {
        metered && (rules.meteredNone || skips(rules.metered, work, slowShare = false)) -> Why.METERED
        slow && skips(rules.slow, work, slowShare = true) -> Why.SLOW
        else -> null
    }

    private fun skips(chosen: Set<NetSkip>, work: NetWork, slowShare: Boolean): Boolean {
        if (NetSkip.ANY in chosen) return true
        return when (work) {
            NetWork.COVER -> !slowShare && NetSkip.COVERS in chosen
            NetWork.COVER_OFF_SCREEN -> NetSkip.COVERS in chosen
            NetWork.HASHING -> NetSkip.HASHING in chosen
            NetWork.READ_AHEAD -> NetSkip.READ_AHEAD in chosen
            NetWork.DOWNLOAD -> NetSkip.DOWNLOADS in chosen
            NetWork.OTHER -> false
        }
    }

    /** Why [work] on share [shareId] (none: not on a share) is held back now, under [rules]; null when it may run. */
    fun whyNot(work: NetWork, shareId: String? = null, rules: NetRules = this.rules): Why? =
        why(work, Metered.now() == Metered.Verdict.METERED, shareId != null && ShareSpeeds.slow(shareId), rules)

    /** True when [work] on share [shareId] may run now ([whyNot]). */
    fun may(work: NetWork, shareId: String? = null): Boolean = whyNot(work, shareId) == null

    /** Why [work] on the file at [path] is held back now, under [rules]; null when it may run, always for one on the device. */
    fun whyNotAt(work: NetWork, path: String, rules: NetRules = this.rules): Why? = Remotes.idOf(path)?.let { whyNot(work, it, rules) }

    /** True when [work] on the file at [path] may run now under [rules] ([whyNotAt]). */
    fun mayAt(work: NetWork, path: String, rules: NetRules = this.rules): Boolean = whyNotAt(work, path, rules) == null

    /**
     * What an action the user started, moving [bytes] (0: not known, or nothing to weigh), does
     * on a [metered] connection under [rules]: off one it runs; [NetRules.meteredNone] and
     * [MeteredStart.BLOCK] block it; [MeteredStart.ASK] asks above [NetRules.largeBytes].
     */
    fun start(metered: Boolean, bytes: Long, rules: NetRules): Start = when {
        !metered -> Start.RUN
        rules.meteredNone || rules.started == MeteredStart.BLOCK -> Start.BLOCK
        rules.started == MeteredStart.ASK && bytes > rules.largeBytes -> Start.ASK
        else -> Start.RUN
    }

    /** What an action the user started, moving [bytes], does now ([start]). */
    fun startNow(bytes: Long, rules: NetRules = this.rules): Start = start(Metered.now() == Metered.Verdict.METERED, bytes, rules)

    /** True when nothing may reach a share or the internet now: [NetRules.meteredNone] on a metered connection. */
    fun blocksAll(rules: NetRules = this.rules): Boolean = rules.meteredNone && Metered.now() == Metered.Verdict.METERED
}
