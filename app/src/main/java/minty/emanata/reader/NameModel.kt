package minty.emanata.reader

import java.nio.charset.Charset
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.ln

/**
 * How likely file names are in one script: the language model of a naive Bayes charset detector
 * ([NameCharset.guess]). Each character has a probability from its rank in a list of the script's
 * most used ones, times one for the characters beside it. As the models read the same bytes, their
 * sums compare: an accented letter and a plain one weigh against the one ideograph they also make.
 */
internal sealed class NameModel {

    /** The natural logarithm of the probability of [name], a file or folder name. */
    fun score(name: String): Double {
        val words = Words(name)
        var sum = 0.0
        for (i in name.indices) sum += ln(if (name[i].code < 0x80) plain(name[i]) else foreign(name, i, words))
        return sum
    }

    /** The probability of the character at [i] of [s], which is beyond ASCII; [words] are those of [s]. */
    protected abstract fun foreign(s: String, i: Int, words: Words): Double

    /** The word, a run of letters, around the letter at [i] of [s]. */
    protected class Word(s: String, i: Int) {
        val first = wordStart(s, i)
        val end = wordEnd(s, i)
        val text = s.substring(first, end)
        val lower = text.lowercase()
        val capitals = text.none { it.isLowerCase() }
        val consonants = text.none(Cyrillic::isVowel)
    }

    /** The words of [s], the last one asked for kept, as its letters are read in order. */
    protected class Words(private val s: String) {
        private var last: Word? = null

        /** The word around the letter at [i]. */
        fun at(i: Int): Word = last?.takeIf { i in it.first until it.end } ?: Word(s, i).also { last = it }
    }

    /** That of an ASCII character; those that are never part of a two-byte character are left out of the sum. */
    private fun plain(c: Char): Double = when {
        c < '@' -> 1.0
        isPlain(c) -> PLAIN[c.lowercaseChar()] ?: ODD
        c == '_' || c == '[' || c == ']' -> 0.003
        else -> 1e-4
    }

    /** Names in Latin letters, some of them accented. */
    object Latin : NameModel() {
        private val LETTERS = ranked(0.15, "éèàüöäóñíáçêãåôøâúîæëûßïõùòìœýðþšžÿ")

        private const val VOWELS = "aeiouyàáâãäåæèéêëìíîïòóôõöøœùúûüýÿ"

        /** The words an apostrophe shortens before a vowel, the endings one starts, the single letters one may join, and the words one begins. */
        private val ELIDED = setOf(
            "l", "d", "j", "n", "s", "c", "m", "t", "qu", "o", "un", "all", "dell", "nell", "sull", "dall",
            "sant", "aujourd", "jusqu", "lorsqu", "puisqu", "quelqu"
        )
        private val ENDINGS = setOf("s", "t", "re", "ll", "ve", "d", "m")
        private const val LAST = "nlaeiou"
        private val CUT = setOf("tis", "twas", "til", "em", "cause", "bout", "round")

        /** Words of two letters whose first is accented. */
        private val SHORT = setOf("ÇA", "Ça", "ça", "él", "és", "Às", "às", "år", "än", "är", "Öl", "Øl", "én")

        override fun foreign(s: String, i: Int, words: Words): Double {
            val c = s[i]
            val base = LETTERS[c.lowercaseChar()] ?: return symbol(s, i)
            val around = words.at(i)
            val first = around.first
            val word = around.text
            val at = i - first
            val lower = around.lower
            var p = base
            val capitals = word.length > 1 && around.capitals
            when {
                c.isUpperCase() -> p *= if (capitals) 0.5 else if (at == 0) 0.3 else 0.001
                // A small letter before a capital, or after two.
                word.getOrNull(at + 1)?.isUpperCase() == true || (at > 1 && word[at - 1].isUpperCase() && word[at - 2].isUpperCase()) -> p *= RARE
            }
            val before = lower.getOrElse(at - 1) { ' ' }
            val after = lower.getOrElse(at + 1) { ' ' }
            if (before.code >= 0x80 && before != 'ç' && before != lower[at] && lower[at] != 'ß') p *= 0.03
            if (word.length == 1) p *= if (lower in "àéèóöåø") 0.3 else RARE
            if (word.length == 2 && at == 0 && word !in SHORT) p *= RARE
            return p * when (lower[at]) {
                'á' -> if (after in "aeio") 0.05 else if (before in "aeou") 0.3 else 1.0
                'ß' -> if (before !in VOWELS) 0.001 else if (after in VOWELS || after == ' ') 1.0 else 0.2
                'à' -> if (c.isUpperCase()) 1.0 else if (after.isLetter()) 0.2 else if (at == 0 || before in "tlrijspvç") 1.0 else 0.05
                'è' -> if (c.isLowerCase() && at == 0 && after.isLetter() && after != 'r' && !s.getOrElse(first - 1) { ' ' }.isDigit()) 0.005 else 1.0
                'ù' -> if (after == ' ') 2.0 else 0.05
                'ï' -> if (before in VOWELS) 1.0 else 0.1
                'œ' -> if (after == 'u' || after == 'i') 3.0 else 0.1
                'î' -> if (after == 'u' || after == 'i') 0.05 else 1.0
                else -> 1.0
            }
        }

        /** The probability of the character at [i] of [s] that is no letter of [LETTERS]. */
        fun symbol(s: String, i: Int): Double {
            val before = s.getOrElse(i - 1) { ' ' }
            val after = s.getOrElse(i + 1) { ' ' }
            val starts = !before.isLetterOrDigit() && after.isLetterOrDigit()
            val ends = !after.isLetterOrDigit() && !before.isWhitespace()
            return when (s[i]) {
                '\u2019' -> apostrophe(s, i) ?: if (ends && s.lastIndexOf('\u2018', i) >= 0) 0.1 else 2e-5
                '\u2018' -> if (starts) opening(s, i, "\u2019") else 1e-6
                '\u201E' -> if (starts) opening(s, i, "\u201C\u201D") else 1e-6
                '\u201C' -> if (ends && s.lastIndexOf('\u201E', i) >= 0) 0.1 else if (starts) opening(s, i, "\u201D") else 1e-6
                '\u201D' -> if (ends && (s.lastIndexOf('\u201C', i) >= 0 || s.lastIndexOf('\u201E', i) >= 0)) 0.1 else 1e-6
                '«' -> if (starts || after == ' ' || after == '\u00A0') opening(s, i, "»") else 1e-6
                '‹' -> if (starts) opening(s, i, "›") else 1e-6
                '»' -> if (s.lastIndexOf('«', i) >= 0) 0.1 else 1e-6
                '›' -> if (s.lastIndexOf('‹', i) >= 0) 0.1 else 1e-6
                '\u2013', '\u2014' -> when {
                    before == ' ' && after == ' ' && i > 0 -> 3e-3
                    before.isDigit() && after.isDigit() -> 3e-3
                    before.isLetter() && after.isLetter() -> 2e-4
                    else -> 1e-5
                }
                '\u2026' -> if (!ends) 1e-5 else if (before.isLetterOrDigit()) 8e-4 else 2e-4
                '¡', '¿' -> if (starts) 1e-3 else 1e-6
                '°', 'º', 'ª' -> if (before.isLetterOrDigit()) 5e-4 else 1e-5
                '½', '²', '³', '·', '•', '©', '®', '™', '€', '£', '×', '\u00A0' -> 1e-5
                else -> ODD
            }
        }

        /** The probability of the opening quote at [i] of [s]: more when one of [closing] follows. */
        private fun opening(s: String, i: Int, closing: String): Double = if (s.indexOfAny(closing.toCharArray(), i) >= 0) 5e-4 else 1e-5

        /** The probability of the apostrophe at [i] of [s] in, before or after a word; null where none belongs. */
        private fun apostrophe(s: String, i: Int): Double? {
            val first = wordStart(s, i)
            val end = wordEnd(s, i)
            val before = s.substring(first, i)
            val after = s.substring(i + 1, end)
            val capitals = before.none { it.isLowerCase() } && after.none { it.isLowerCase() }
            val fits = if (before.isEmpty()) {
                begins(s.getOrElse(i - 1) { ' ' }, after, s.getOrElse(end) { ' ' })
            } else {
                joins(before, after, capitals, s.getOrNull(first - 1) == '\u2019')
            }
            return if (!fits) null else if (capitals) 1e-2 else 2.5e-2
        }

        /** True when an apostrophe after [last], no letter, may begin the word or number [after], which [next] follows. */
        private fun begins(last: Char, after: String, next: Char): Boolean = when {
            last.isDigit() -> after == "s"
            after.isEmpty() -> next.isDigit()
            after.equals("n", ignoreCase = true) -> next == '\u2019'
            else -> after.lowercase() in CUT
        }

        /**
         * True when an apostrophe may stand between the letters [before] and [after] it: anywhere in a word, but where
         * its byte and the next one are as likely a kanji (one letter after it) or an Æ of IBM437 (all [capitals]) only
         * in common forms. [again]: another apostrophe stands ahead of [before].
         */
        private fun joins(before: String, after: String, capitals: Boolean, again: Boolean): Boolean {
            val left = before.lowercase()
            val right = after.lowercase()
            return when {
                right.isEmpty() -> (left.length > 2 && left.endsWith('s')) || (again && left == "n")
                right.length > 1 && !capitals -> true
                right.length > 1 && left in ELIDED && (right[0] in VOWELS || right[0] == 'h') -> true
                right == "t" -> left.endsWith('n')
                right in ENDINGS -> again || left.any { it in VOWELS }
                capitals -> again || left.last() in VOWELS || right[0] in "aiou" || right == "n"
                else -> right in LAST && before.last().isLowerCase() && after[0].isLowerCase() && (again || left.any { it in VOWELS })
            }
        }
    }

    /** Names in Cyrillic letters. */
    object Cyrillic : NameModel() {
        private val LETTERS = ranked(1.0, "оеаинтсрвлкмдпуяыьгзбчйхжшюцщэфъё") + ranked(0.01, "іїєґўјљњћђџ")

        private const val VOWELS = "оеаиуяыюэёіїє"

        fun isVowel(c: Char): Boolean = c.lowercaseChar() in VOWELS

        override fun foreign(s: String, i: Int, words: Words): Double {
            val c = s[i]
            val before = s.getOrElse(i - 1) { ' ' }
            val after = s.getOrElse(i + 1) { ' ' }
            var p = LETTERS[c.lowercaseChar()] ?: return if (c == '№') 2e-3 else Latin.symbol(s, i)
            if (isPlain(before)) p *= 0.001
            if (isPlain(after)) p *= 0.001
            if (c.isUpperCase() && before.isLowerCase()) p *= RARE
            if (c.isLowerCase() && after.isUpperCase()) p *= RARE
            if (c.isLowerCase() && before.isUpperCase() && s.getOrElse(i - 2) { ' ' }.isUpperCase()) p *= RARE
            val word = words.at(i)
            val first = word.first
            val abbreviation = word.consonants
            // Two vowels or three consonants together.
            if (i > first && !abbreviation && isVowel(c) == isVowel(before) && (isVowel(c) || (i > first + 1 && !isVowel(s[i - 2])))) p *= 0.2
            if (i > first) return p
            // Once a word: a single letter, only consonants, two letters and capitals are rare.
            return p * when {
                word.text.length == 1 -> 3e-4
                abbreviation -> if (word.capitals) 4e-3 else 1e-3
                word.text.length == 2 -> 0.03
                word.capitals -> 0.2
                else -> 1.0
            }
        }
    }

    /**
     * Names in the ideographs, syllables and kana of one East Asian [charset]: the probability of
     * each of the [listed], and by its bytes ([others]) that of any other character.
     */
    class EastAsian(private val charset: Charset, private val listed: Map<Char, Double>, private val others: (Int, Int) -> Double) : NameModel() {
        override fun foreign(s: String, i: Int, words: Words): Double {
            val c = s[i]
            if (c in HALF_WIDTH) return if (s.getOrElse(i - 1) { ' ' } in HALF_WIDTH) 0.01 else 1e-6
            var p = listed[c] ?: rest(c)
            if (isPlain(s.getOrElse(i - 1) { ' ' })) p *= 0.1
            if (isPlain(s.getOrElse(i + 1) { ' ' })) p *= 0.002
            return p
        }

        private fun rest(c: Char): Double {
            if (c in '\u3040'..'\u30FF') return 1e-6
            if (c !in '\u4E00'..'\uD7A3') return ODD
            val bytes = c.toString().toByteArray(charset)
            return if (bytes.size == 2) others(bytes[0].toInt() and 0xFF, bytes[1].toInt() and 0xFF) else ODD
        }
    }

    companion object {
        /** What a character that no name should have gets. */
        private const val ODD = 1e-7

        /** What a letter in an unlikely place is multiplied by. */
        private const val RARE = 0.01

        private val HALF_WIDTH = '\uFF61'..'\uFF9F'

        private val PLAIN = ranked(1.0, "eaionrstldcumpghbfvkyzwjxq")

        /** Where the letters before [i] in [s] start. */
        private fun wordStart(s: String, i: Int): Int {
            var first = i
            while (first > 0 && s[first - 1].isLetter()) first--
            return first
        }

        /** Where the letters after [i] in [s] end, exclusive. */
        private fun wordEnd(s: String, i: Int): Int {
            var end = i + 1
            while (end < s.length && s[end].isLetter()) end++
            return end
        }

        private fun isPlain(c: Char) = c in 'a'..'z' || c in 'A'..'Z'

        /** [characters], the most used first, sharing the probability [share] by Zipf's law. */
        private fun ranked(share: Double, characters: String): Map<Char, Double> {
            val distinct = characters.toList().distinct()
            val sum = distinct.indices.sumOf { 1.0 / (it + RANK_OFFSET) }
            return distinct.withIndex().associate { (rank, c) -> c to share / (rank + RANK_OFFSET) / sum }
        }

        private const val RANK_OFFSET = 8.0

        // The characters of each script, the most used first, with those of page and chapter names ahead.
        private const val KANA =
            "のンーいスルトリシアイラクたしとなにるレロマタフてをプはっがかコジドテサグバメカニもりきムオこでまうパキれらさナミウあくすチデエツブおセダわんハけボよつビそゃモホガどだャみちワソめえじょュノせひむゆャほへふやねごろげばャザポヴネョケギゲベヒィッユヘペゼごぎゅずぶびァェォべぐぞぼづぜぬぴぷぱゾヌヨヤ"

        private const val KANJI =
            "話第一巻二章三本表紙人日大上下年四五六七八九十月編前後中目次夜小女子作者全集画版国生会出学時間東京生心手物語新風花山空海行見気分地高長" +
                "事自社同立場金員入選開米力問代明実円関決動目戦経通外最言現理調体化田当約主題首意法不来性的要用制治度務強成期公野協取都和統以機平総加思家世受区領多県続進正安設保改数記院初北午指権心界支産結百点教報済書府活原先共得解名交資予川向際査勝面委告軍文反元重近千考判認参売利組知案道信策在件団別側任引使求所水半品昨論計死官増係感特情投示変打男基私各始島直両朝革価式確村提運終果西勢減台広容必応演電歳住争談能無再位置企真流格有疑口過局少放税検藤町常校料沢裁状工建球営空職証土与急止送援供可役構木割聞身費付由説転食比難防補車優夫研収断井何南石足違消境神番規術護展態導鮮備宅害配副算視条幹独警宮究育席輸訪楽起万着乗店述残想線率病農州武声質念待試族象銀域助労例衛然早張映限親額監環験追葉義伝働形景落担好退準賀訴辺造英被株頭技低毎医復仕去姿味負閣渡失移差衆個門写評課末守若脳極種美岡影命含福蔵量望松非撃佐核観察整段横融型白深字答製票況音申様財港識注" +
                "付奥裏扉絵漫特別外伝終完友猫犬鳥魚星雪雨雲森林緑青赤黒色光闇火炎竜龍王姫騎士剣魔世旅冒険秘密恋愛春夏秋冬朝昼夕今昔父母兄弟姉妹娘君僕俺誰夢幻影鬼妖怪霊死血涙笑顔声歌遠足図館室屋敷駅船号探偵事件学園祭温泉料理弁当卒業再誕永久紅桜月鏡花町隣嵐虹翼刀"

        private const val SIMPLIFIED =
            "第话一章卷回二三的集十四五六七八九本上下中大人小全册封面页目录番外图画漫是不了在有我他这个们来为和国地到以说时要就出会可也你对生能而子那得于着自之年过发后作里用道行所然家种事成方多经么去法学如都同现当没动起看定天分还进好部其些主样理心她前开但因只从想实日军者意无力它与长把机民公此已工使情明性知又关点正业将两高间由问很最重并物手应战向头文体政美相见被利什等产或新己制身果加西斯月合特代内信表化老给世位次度门任常先海通教儿原东声提立及比员解水名真论处走义各入几口认条平系气题活尔更别打女变神总何电数安少报才结反受太量再感建务做接必场件计管期市直德资命山金指克许统区保至队形社便空决治展马科司基眼书非则听白却界达光放强即像难且权思王象完设式色路记南品住告类求据程北边死张该交规万取拉格望觉术领共确传师观清今切院让识候带导争运笔" +
                "节篇部终完始序附彩版前后记夜星雪风雨云花鸟鱼猫狗龙虎火炎冰剑刀魔鬼妖怪仙侠武林森春夏秋冬红蓝绿黑白银梦幻影爱恋情泪血笑颜歌舞旅程冒险秘密公主骑士父母兄弟姐妹朋友男孩城市学校历史世界古船贼盗侦探案件语言正确" +
                "府称谈转越快注找官满华坐研究随围青算底早吃错病客读楼钱收号失班双热苦药千英足拿帝伤须跟医敢虽落台参周食引刚奇际阿巴尼亚兰罗布瓦伊卡纳诺摩洛哥朗印波土耳葡萄牙匈丹麦芬挪威典岛希腊埃澳洲欧泰柬埔寨缅甸蒙韩朝港湾湖江河沙漠丘陵村镇街桥店园厅房屋室窗床桌椅灯钟杯碗茶酒咖啡糖饭菜肉蛋米草叶根枝树木竹松柏梅桃李杏荷莲菊玫瑰蔷薇樱蝴蝶蜂虫蛇鼠牛羊猪鸡鸭兔熊狼狐狮猴鹿鲸鲨龟宝石珠玉铁铜钢刃弓箭枪炮弹甲盾旗帽衣服裤鞋裙袋包箱盒伞镜笛琴鼓戏剧棋牌球赛跑跳飞泳攻击防守胜败敌仇恨怒悲喜乐哭喊叫唱讲课考试答徒仆奴隶皇妃宫殿塔庙寺墓洞穴矿井泉瀑谷崖峰岩砂泥灰尘雾霜雷闪晴阴晨晚午昨零整半另每忆念忘醒睡绘纸赠短续休刊载连未待旧译修嵌字扫描汉组订单" +
                "赵孙吴郑冯陈卫蒋沈杨朱秦尤吕施孔曹严魏陶姜戚谢邹喻窦苏潘葛范彭鲁韦昌苗凤俞袁柳鲍唐费廉薛贺倪汤滕殷毕郝傅皮齐康伍余元顾孟黄穆萧尹姚邵汪祁毛狄贝戴宋庞纪舒屈项祝董梁杜阮席季麻贾娄危童郭盛徐邱骆蔡田樊胡凌霍虞柯卢莫宗丁宣邓郁洪诸左崔吉龚邢裴陆荣翁段富焦侯仲甘符刘景温乔谭牧隆冀尚农柴瞿阎习容易慎戈廖步耿寇广禄沃巩聂冷辛简饶曾丰质织率维护持控督策划益环境专营销售价货币商户职责培训练惯例继编排值标准测验评议审批获奖励独递送迎招欢庆福幸健疾疗养育播贫穷借贷款付额增减倍乘除码钥锁链型模仿佛刑罚遇创造筑备份甜酸辣咸淡浓厚薄宽窄深浅粗细软硬轻紧急忙碌懒惰勤劳勇胆怯聪慧愚蠢善恶丑俊丽漂亮优雅贵贱珍凡普遍稀罕巨微尖锐钝圆滑糙肤骨液脑胸腹背腰腿脚肩膀脸嘴唇舌齿鼻朵眉汗湿干燥旱涝灾祸乱混杂纯净洁污染"

        private const val TRADITIONAL =
            "第話一章卷回二三的集十四五六七八九本上下中大人小全冊封面頁目錄番外圖畫漫是不了在有我他這個們來為和國地到以說時要就出會可也你對生能而子那得於著自之年過發後作裡用道行所然家種事成方多經麼去法學如都同現當沒動起看定天分還進好部其些主樣理心她前開但因只從想實日軍者意無力它與長把機民公此已工使情明性知又關點正業將兩高間由問很最重並物手應戰向頭文體政美相見被利什等產或新己制身果加西斯月合特代內信表化老給世位次度門任常先海通教兒原東聲提立及比員解水名真論處走義各入幾口認條平系氣題活爾更別打女變神總何電數安少報才結反受太量再感建務做接必場件計管期市直德資命山金指克許統區保至隊形社便空決治展馬科司基眼書非則聽白卻界達光放強即像難且權思王象完設式色路記南品住告類求據程北邊死張該交規萬取拉格望覺術領共確傳師觀清今切院讓識候帶導爭運筆" +
                "節篇終始序附彩版夜星雪風雨雲花鳥魚貓狗龍虎火炎冰劍刀魔鬼妖怪仙俠武林森春夏秋冬紅藍綠黑銀夢幻影愛戀淚血笑顏歌舞旅冒險秘密騎士父母兄弟姐妹朋友男孩城校歷史古船賊盜偵探案語言步" +
                "府稱談轉越快注找官滿華坐研究隨圍青算底早吃錯病客讀樓錢收號失班雙熱苦藥千英足拿帝傷須跟醫敢雖落台參周食引剛奇際阿巴尼亞蘭羅布瓦伊卡納諾摩洛哥朗印波土耳葡萄牙匈丹麥芬挪威典島希臘埃澳洲歐泰柬埔寨緬甸蒙韓朝港灣湖江河沙漠丘陵村鎮街橋店園廳房屋室窗床桌椅燈鐘杯碗茶酒咖啡糖飯菜肉蛋米草葉根枝樹木竹松柏梅桃李杏荷蓮菊玫瑰薔薇櫻蝴蝶蜂蟲蛇鼠牛羊豬雞鴨兔熊狼狐獅猴鹿鯨鯊龜寶石珠玉鐵銅鋼刃弓箭槍炮彈甲盾旗帽衣服褲鞋裙袋包箱盒傘鏡笛琴鼓戲劇棋牌球賽跑跳飛泳攻擊防守勝敗敵仇恨怒悲喜樂哭喊叫唱講課考試答徒僕奴隸皇妃宮殿塔廟寺墓洞穴礦井泉瀑谷崖峰岩砂泥灰塵霧霜雷閃晴陰晨晚午昨零整半另每憶念忘醒睡短續休刊載連未待舊譯修嵌字掃描漢組訂單" +
                "趙孫吳鄭馮陳衛蔣沈楊朱秦尤呂施孔曹嚴魏陶姜戚謝鄒喻蘇潘葛范彭魯韋昌苗鳳俞袁柳唐費廉薛賀倪湯滕殷畢郝傅皮齊康伍余元顧孟黃穆蕭尹姚邵汪祁毛狄貝戴宋龐紀舒屈項祝董梁杜阮席季麻賈婁危童郭盛徐邱駱蔡田樊胡凌霍虞柯盧莫宗丁宣鄧郁洪諸左崔吉龔邢裴陸榮翁段富焦侯仲甘符劉景喬譚牧隆冀尚農柴瞿閻習容易慎戈廖耿寇廣沃鞏聶冷辛簡饒曾豐質織率維護持控督策划益環境專營銷售價貨幣商戶職責培訓練慣例繼編排值標準測驗評議審批獲獎勵獨遞送迎招歡慶福幸健疾療養育播貧窮借貸款付額增減倍乘除碼鑰鎖鏈型模仿佛刑遇創造築備份甜酸辣咸淡濃厚薄寬窄深淺粗細軟硬輕鬆緊急忙碌懶惰勤勞勇膽怯聰慧愚蠢善惡醜俊麗漂亮優雅貴賤珍凡普遍稀罕巨微尖鈍圓滑糙膚骨液腦胸腹背腰腿腳肩膀臉嘴唇舌齒鼻朵眉鬚汗乾燥旱澇災禍亂混雜純淨潔污染"

        private const val HANGUL =
            "화제권이다의가는에을고지하한로사기은도어리자아대일인정시서나를그보수스부장전과해여주으상구원문경조소동안라들있우신비성마유공표본편후만치간국세계실무생오방관발선물미연중개진분영위학말거음년회내단결작명설용요모재심적체너당게와면할행운라드바트러프크레니르합강남북산천중최초종완특별외인물용책목차호판양식속합출집감금달별꽃밤빛검왕녀친구랑노래여행모험비밀꿈길집불물땅하늘피눈손얼굴야려던려저더데테파포카코타토차처추키티히허호후배반번변복봉뒤앞터임입있잎작점접족존죽즐증직질짐짜찾채책철청체총축출충취층칠침칼컬케큰탄탐태택통투특틀판패펴평폭품풍필함항향험형혜호혼홍확환활황획효흑흥희" +
                "독섬벌벽병빈뿔빨빠뽀쁜쁘뻐쓰쓴씨씬써싸쌍썰뜨뜻떠떤뛰딸땀때또뚜꼬꼭끝끼깨까깊껍께꺼커켜컵컴콜콘쿠퀴캐캠쿄킹클킬텔템텐톤톱톨툰튼팀팁팔팽펜펠폴퐁풀풋퓨핀핑핫햄햇헌헤헬헨휴흔흙흡힘힐넘넷넬네놀농높놓눅뉴뉘능닌님닝덕덜덮덴델돈돌돕될된두둑둘둥듯등디딘딜딩뜬랄람랍랜램량럼럽렁렇렌렐력련렬렸령례록론롤롬롯료룡루룩룬룸류륙률륨른름릉린릴림립링막맛망맞맡매맥맨맵맹머먹먼멀멈멍메멘멜멤며멸몰몸못몽묘묵묶뭐뭔므민믿및밑박밖받밝밥밭백밴뱀버벅범법베벤벨벼볍볼봄봐붉붙브블빌빔빗숲숙순술숨숫숭쉬쉽슈슨슬슴습승싱싶십샤샘샵새색샌샐섞섯센셀셋셔션셜셰솔솜송쇄쇠쇼웃웅워월웨웹윈윗윤율융응읽잃잠잡잔잘잭쟁젊젖젝젠젤져졸좀좁좋죄쥐즈쳐쳤첫첸첼쵸춘춤춥츠측흰흘흐휘홀혹홈훈훔훨훌"

        private const val WIDE = "・、。！？（）「」　：～＆【】『』《》，．０１２３４５６７８９"

        private val made = ConcurrentHashMap<String, NameModel>()

        /** The model for [name], one of those [NameCharset.guess] tries, which stands for [charset]. */
        fun of(name: String, charset: Charset): NameModel = made.getOrPut(name) { make(name, charset) }

        private fun make(name: String, charset: Charset): NameModel = when (name) {
            "Shift_JIS" -> EastAsian(charset, ranked(0.01, WIDE) + ranked(0.4, KANA) + ranked(0.5, KANJI)) { lead, trail ->
                // The common ones (level 1) end at 0x9872, the rare ones (level 2) at 0xEAA4.
                if (lead < 0x98 || (lead == 0x98 && trail <= 0x72)) 0.08 / 2400 else if (lead <= 0xEA) 0.03 / 3390 else ODD
            }
            "GBK" -> EastAsian(charset, ranked(0.01, WIDE) + ranked(0.8, SIMPLIFIED)) { lead, trail ->
                if (trail < 0xA1 || lead < 0xB0) 0.005 / 14000 else if (lead < 0xD8) 0.15 / 2650 else 0.01 / 3008
            }
            "Big5" -> EastAsian(charset, ranked(0.01, WIDE) + ranked(0.8, TRADITIONAL)) { lead, _ ->
                if (lead < 0xC9) 0.15 / 4300 else 0.01 / 7652
            }
            "CP949" -> EastAsian(charset, ranked(0.01, WIDE) + ranked(0.95, HANGUL)) { lead, trail ->
                if (lead < 0xA1 || trail < 0xA1) 0.0005 / 8822 else if (lead < 0xC9) 0.03 / 1765 else 0.002 / 4888
            }
            "windows-1251" -> Cyrillic
            else -> Latin
        }
    }
}
