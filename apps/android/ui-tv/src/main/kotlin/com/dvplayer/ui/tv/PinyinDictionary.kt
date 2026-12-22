package com.dvplayer.ui.tv

/**
 * 屏幕拼音候选层的纯逻辑：词典解析、候选生成、分页与键位口径。
 *
 * 全部是无状态纯函数，[TvKeyboard] 的组合层只做接线；口径钉在
 * TvPinyinInputTest 里。数据在 [PinyinDictData]（内置公共领域常见字词典）。
 *
 * 词典格式（[PinyinDictData.RAW]，两节）：
 * - `## 词`：每行「拼音 汉字词」，拼音不带空格与声调（ü 写作 v，如 女=nv），
 *   行序即频率序（越靠前越常见）；
 * - `## 单字`：每行「音节 汉字连写」，汉字按频率序，作单字兜底。
 */

/** 一个词条：拼音（无声调、无空格）+ 汉字词。 */
internal data class PinyinWord(val pinyin: String, val hanzi: String)

/** 词典索引：词条表（频率序）+ 音节单字表。 */
internal data class PinyinIndex(
    val words: List<PinyinWord>,
    val singleChars: Map<String, String>,
) {
    companion object {
        /** 内置词典：首次用到才解析（lazy，进程内一份）。 */
        val BUILTIN: PinyinIndex by lazy { PinyinDictionaryParser.parse(PinyinDictData.RAW) }
    }
}

/** 词典解析器：容错口径——坏行跳过，不抛错（数据是内置的，坏了也只是少几个候选）。 */
internal object PinyinDictionaryParser {

    private const val WORD_SECTION = "词"
    private const val CHAR_SECTION = "单字"

    fun parse(raw: String): PinyinIndex {
        val words = mutableListOf<PinyinWord>()
        val singleChars = mutableMapOf<String, String>()
        var section = 0
        raw.lineSequence().forEach { rawLine ->
            val line = rawLine.trim()
            if (line.isEmpty()) return@forEach
            if (line.startsWith("##")) {
                section = when (line.removePrefix("##").trim()) {
                    WORD_SECTION -> 1
                    CHAR_SECTION -> 2
                    else -> 0
                }
                return@forEach
            }
            val parts = line.split(Regex("\\s+"), limit = 2)
            if (parts.size != 2) return@forEach
            val head = parts[0]
            if (!head.all { it in 'a'..'z' }) return@forEach
            when (section) {
                1 -> if (parts[1].isNotBlank()) words.add(PinyinWord(head, parts[1]))
                2 -> singleChars[head] = parts[1]
            }
        }
        return PinyinIndex(words, singleChars)
    }
}

/** 候选总量上限：分页最多 60/8 = 8 页，够用且不让翻页变马拉松。 */
internal const val PINYIN_CANDIDATE_LIMIT = 60

/** 每页候选数：候选键 1 列（70dp）+ 拼音页码键 2 列（147dp），满页恰铺满键盘最宽行 763dp。 */
internal const val CANDIDATE_PAGE_SIZE = 8

/** 前缀音节兜底时每个音节最多取几个字：防止短前缀（如「a」）刷出满屏。 */
private const val PREFIX_CHAR_PER_SYLLABLE = 4

/**
 * 按拼音前缀生成候选，顺序即展示顺序：
 * 1. 拼音全等于前缀的词条（频率序）；
 * 2. 拼音以前缀开头的词条（频率序）——搜「zhan」先出「战狼」这类整词；
 * 3. 前缀恰为音节的单字（频率序）；
 * 4. 以前缀开头的音节的单字（每音节限 [PREFIX_CHAR_PER_SYLLABLE] 个）。
 * 去重后截到 [limit]。空前缀返回空表（没有拼音就没有候选）。
 */
internal fun pinyinCandidates(
    prefix: String,
    index: PinyinIndex,
    limit: Int = PINYIN_CANDIDATE_LIMIT,
): List<String> {
    val p = prefix.lowercase().filter { it in 'a'..'z' }
    if (p.isEmpty()) return emptyList()
    val out = LinkedHashSet<String>()
    index.words.forEach { if (it.pinyin == p) out.add(it.hanzi) }
    index.words.forEach { if (it.pinyin != p && it.pinyin.startsWith(p)) out.add(it.hanzi) }
    index.singleChars[p]?.forEach { out.add(it.toString()) }
    index.singleChars.forEach { (syllable, chars) ->
        if (syllable != p && syllable.startsWith(p)) {
            chars.take(PREFIX_CHAR_PER_SYLLABLE).forEach { out.add(it.toString()) }
        }
    }
    return out.take(limit).toList()
}

/** 总页数：0 个候选也留 1 页（行内显示空态，不出现除零）。 */
internal fun candidatePageCount(total: Int, pageSize: Int = CANDIDATE_PAGE_SIZE): Int =
    if (total <= 0) 1 else (total + pageSize - 1) / pageSize

/** 取第 [page] 页切片；页码越界时夹到合法范围（候选变少时不空白）。 */
internal fun candidatePage(
    items: List<String>,
    page: Int,
    pageSize: Int = CANDIDATE_PAGE_SIZE,
): List<String> {
    val safePage = page.coerceIn(0, candidatePageCount(items.size, pageSize) - 1)
    return items.drop(safePage * pageSize).take(pageSize)
}

// ------------------------------------------------------------------ 键位口径（纯函数，单测钉住）

/**
 * 「中」键切换：字段支持中文层（[chinese]=true）才可翻转；中文层与符号层
 * 互斥——开中文必关符号，关中文回原符号层状态。返回（中文层，符号层）。
 * [chinese]=false 时恒为关（切换键本就不渲染，双保险，同 [toggleSymbolMode] 口径）。
 */
internal fun toggleChineseLayer(
    chinese: Boolean,
    chineseOn: Boolean,
    symbolOn: Boolean,
): Pair<Boolean, Boolean> = when {
    !chinese -> false to symbolOn
    chineseOn -> false to symbolOn
    else -> true to false
}

/**
 * 「符号」键（含中文层交互的新口径）：中文层开着时符号键直接切到符号层
 * （中文层同关，由调用方落状态）；其余情况沿用 [toggleSymbolMode] 原语义。
 */
internal fun toggleSymbolLayer(symbols: Boolean, symbolMode: Boolean, chineseOn: Boolean): Boolean =
    if (chineseOn) symbols else toggleSymbolMode(symbols, symbolMode)

/**
 * 字段切换后的中文层复位：字段不支持中文层时必须复位回英文
 * （同 [resetSymbolMode] 的口径——否则层开着、切换键却不渲染，困在中文层）。
 * 支持时保留当前层状态。
 */
internal fun resetChineseMode(chinese: Boolean, chineseOn: Boolean): Boolean =
    if (chinese) chineseOn else false

/**
 * 大小写切换键口径：非中文态下翻转字母层大小写（字母层渲染大写 / 小写两套键）。
 * 中文态恒不翻转——中文层的字母是拼音、本就该小写，大小写键在中文态不渲染
 * （调用方按 [chineseOn] 双保险：即便被调到也维持原状）。
 * 符号层不受大小写影响：符号行没有字母，[toggleSymbolMode] 与这里互不干涉。
 */
internal fun toggleCaseLayer(chineseOn: Boolean, capsOn: Boolean): Boolean =
    if (chineseOn) capsOn else !capsOn

/**
 * 退格口径：中文层且拼音缓冲非空 → 退格删缓冲（还没上屏的拼音）；
 * 否则删目标文本（现有语义）。
 */
internal fun backspaceHitsBuffer(chineseOn: Boolean, bufferNotEmpty: Boolean): Boolean =
    chineseOn && bufferNotEmpty

/**
 * 待上屏口径：中文层且拼音缓冲非空时，空格 / 数字 / 确认键先把第一个
 * 候选上屏再执行本键语义——拼音不能直接进目标文本，也不能默默丢掉。
 */
internal fun pendingCommit(chineseOn: Boolean, bufferNotEmpty: Boolean): Boolean =
    chineseOn && bufferNotEmpty

/**
 * 字母键路由：中文层下的单字母进拼音缓冲；数字等其余键直入目标文本。
 * 大小写不敏感——拼音本就小写，大写键漏进中文层（如大小写层状态未复位的
 * 边界）也照进缓冲，由调用方落缓冲时转小写；不让大写字母绕过拼音直入文本。
 */
internal fun isPinyinLetter(chineseOn: Boolean, key: String): Boolean =
    chineseOn && key.length == 1 && key[0].lowercaseChar() in 'a'..'z'
