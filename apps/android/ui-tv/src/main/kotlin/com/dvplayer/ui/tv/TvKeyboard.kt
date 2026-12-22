package com.dvplayer.ui.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.material3.Text
import com.dvplayer.design.DvTheme

/**
 * TV 屏幕键盘：搜索等输入场景的 DPAD 全程可操作输入，不依赖 IME。
 *
 * 布局照 TV 端常见虚拟键盘：数字行 + QWERTY 三行 + 功能行（空格 / 清空 / 搜索）。
 * 每个键都是焦点目标：方向键移焦、OK 落键；焦点环 2dp 主色永不隐藏
 * （搜索键是主色填充，焦点环改用白色才看得见，是唯一例外）。
 *
 * 字母层默认小写 + 数字行；功能行的「ABC / abc」键粘性切换字母层大小写
 * （凭据类输入要能打出混合大小写）。大小写键只在字母层出现：中文层的
 * 字母是拼音、本就该小写（进中文层时大小写复位），符号层没有字母、不受影响。
 *
 * 全键盘共用一套网格对齐规范（[gridKeyWidth]）：数字行 10 列是基准宽，
 * 所有键宽取列宽整数倍（1 / 2 / 3 / 7 列），整行居中——总宽恰为 10 列的
 * 行（数字行、符号层退格+空格行、字母层第三行、底排英文态、候选行满页）
 * 铺满且逐列对齐，其余行（符号行、底排中文态等）整行居中，键宽节奏与
 * 网格一致。符号层与字母层同规范：符号行键宽同字母键，退格两页同宽
 * （3 列），底排同名键列数一致，切层不跳动。
 *
 * [symbols] 给地址 / 目录 / 凭据类输入加一层符号开关（功能行的「符号」键）：
 * 打开后字母三行换成两行符号集（[SYMBOL_ROWS]，对齐标准 IME 符号页口径），
 * 再按回「字母」。
 * [confirmLabel] 是主键文案（搜索页是「搜索」，表单里是「完成」）。
 *
 * [chinese] 给名称类字段开屏上拼音候选层（功能行的「中」键切换，英/中两态）：
 * 中文态下字母键敲进拼音缓冲，字母行下方浮出候选行——「拼音+页码」键 OK 翻页、
 * 候选键左右移焦 OK 上屏；退格先删缓冲、清空连缓冲一起清；空格 / 数字 / 确认键
 * 遇到未上屏的拼音先落第一个候选再走本键语义（拼音不能进目标文本，也不能丢）。
 * 中文层与符号层互斥，字段不支持时切字段自动复位（口径见 [toggleChineseLayer] /
 * [resetChineseMode]，纯函数有单测钉住）。候选来自内置词典 [PinyinIndex.BUILTIN]。
 */
@Composable
fun TvKeyboard(
    onType: (String) -> Unit,
    onBackspace: () -> Unit,
    onClear: () -> Unit,
    onSearch: () -> Unit,
    modifier: Modifier = Modifier,
    symbols: Boolean = false,
    chinese: Boolean = false,
    confirmLabel: String = "搜索",
) {
    val keyWidth = keyGridUnit
    val keyHeight = 50.dp
    val gap = 7.dp
    // 初始焦点落第一个键：进搜索页 / 点开输入时焦点已经在键盘上，少按一次键。
    val firstKey = remember { FocusRequester() }
    androidx.compose.runtime.LaunchedEffect(Unit) {
        runCatching { firstKey.requestFocus() }
    }
    // 符号层开关：只在 [symbols] 场景出现；关掉键盘后状态随组合销毁。
    var symbolMode by remember { mutableStateOf(false) }
    // 切到不开符号层的字段（如端口）时复位符号层：否则层还开着，
    // 切换键却不渲染（symbols=false），按键又被字母层过滤，回不去。
    // 口径钉在纯函数 [resetSymbolMode]（有单测钉住，行为零变化）。
    androidx.compose.runtime.LaunchedEffect(symbols) {
        symbolMode = resetSymbolMode(symbols, symbolMode)
    }
    // 字母层大小写开关（功能行「ABC / abc」键粘性切换）：只在字母层生效，
    // 切中文层时复位（拼音本就该小写），符号层与它互不干涉。
    // 口径钉在纯函数 [toggleCaseLayer]（有单测钉住）。
    var capsMode by remember { mutableStateOf(false) }
    // 中文层开关与拼音缓冲：只在 [chinese] 场景出现；中文态的键路由见下。
    var chineseMode by remember { mutableStateOf(false) }
    var pinyin by remember { mutableStateOf("") }
    var candidatePage by remember { mutableIntStateOf(0) }
    // 切到不开中文层的字段时复位中文层与缓冲（同符号层复位的口径，见 [resetChineseMode]）。
    androidx.compose.runtime.LaunchedEffect(chinese) {
        chineseMode = resetChineseMode(chinese, chineseMode)
        if (!chinese) {
            pinyin = ""
            candidatePage = 0
        }
    }
    // 候选行消失（上屏 / 退格删空缓冲）时焦点兜底落「中」键：
    // 候选键随之离开组合，不兜底焦点就悬空，方向键失灵。
    val zhKey = remember { FocusRequester() }
    androidx.compose.runtime.LaunchedEffect(chineseMode, pinyin.isEmpty()) {
        if (chineseMode && pinyin.isEmpty()) runCatching { zhKey.requestFocus() }
    }
    // 当前缓冲的候选（拼音一变即重算；口径见 [pinyinCandidates]）。
    val candidates = remember(pinyin) { pinyinCandidates(pinyin, PinyinIndex.BUILTIN) }
    val candidateVisible = chineseMode && pinyin.isNotEmpty()
    val pageCount = candidatePageCount(candidates.size)
    val safePage = candidatePage.coerceIn(0, pageCount - 1)

    // ------------------------------------------------------------ 键路由（中文层增量态）

    /** 候选上屏：有候选落第一个，没有落拼音原文——输入不静默丢弃。 */
    fun commitPending() {
        if (pinyin.isEmpty()) return
        onType(candidates.firstOrNull() ?: pinyin)
        pinyin = ""
        candidatePage = 0
    }

    /** 字母 / 数字 / 符号键：中文层下单字母进拼音缓冲，其余键直入目标文本。 */
    fun typeKey(key: String) {
        if (isPinyinLetter(chineseMode, key)) {
            // 拼音缓冲恒小写：大小写层漏进来的大写字母也转小写再进缓冲。
            pinyin += key.lowercase()
            candidatePage = 0
        } else {
            // 数字等键与未上屏的拼音冲突：先落第一个候选再输入本键（见 [pendingCommit]）。
            if (pendingCommit(chineseMode, pinyin.isNotEmpty())) commitPending()
            onType(key)
        }
    }

    /** 退格：中文层先删拼音缓冲，缓冲空了才删目标文本（见 [backspaceHitsBuffer]）。 */
    fun backspaceKey() {
        if (backspaceHitsBuffer(chineseMode, pinyin.isNotEmpty())) {
            pinyin = pinyin.dropLast(1)
            candidatePage = 0
        } else {
            onBackspace()
        }
    }

    /** 清空：中文层连缓冲一起清。 */
    fun clearKey() {
        if (chineseMode) {
            pinyin = ""
            candidatePage = 0
        }
        onClear()
    }

    /** 确认（搜索 / 完成）：未上屏的拼音先落第一个候选再走原语义。 */
    fun confirmKey() {
        if (pendingCommit(chineseMode, pinyin.isNotEmpty())) commitPending()
        onSearch()
    }

    /** 空格：中文层有缓冲时落第一个候选，否则照旧输入空格。 */
    fun spaceKey() {
        if (pendingCommit(chineseMode, pinyin.isNotEmpty())) commitPending() else onType(" ")
    }

    /** 字母行按大小写开关出两套键；大小写只改字母层，符号行 / 数字行不受影响。 */
    fun letters(keys: List<String>): List<String> =
        if (capsMode) keys.map { it.uppercase() } else keys

    Column(
        modifier,
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        TvKeyRow(
            keys = listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0"),
            width = keyWidth,
            height = keyHeight,
            gap = gap,
            firstFocusRequester = firstKey,
            onKey = ::typeKey,
        )
        Spacer(Modifier.height(gap))
        if (symbolMode) {
            // 符号层：两行 × 10 列对齐标准 IME 符号页口径，每行恰铺满 10 列
            // 网格（键宽同字母键，与数字行同规范）。
            TvKeyRow(
                keys = SYMBOL_ROWS[0],
                width = keyWidth,
                height = keyHeight,
                gap = gap,
                onKey = ::typeKey,
            )
            Spacer(Modifier.height(gap))
            TvKeyRow(
                keys = SYMBOL_ROWS[1],
                width = keyWidth,
                height = keyHeight,
                gap = gap,
                onKey = ::typeKey,
            )
        } else {
            TvKeyRow(
                keys = letters(listOf("q", "w", "e", "r", "t", "y", "u", "i", "o", "p")),
                width = keyWidth,
                height = keyHeight,
                gap = gap,
                onKey = ::typeKey,
            )
            Spacer(Modifier.height(gap))
            TvKeyRow(
                keys = letters(listOf("a", "s", "d", "f", "g", "h", "j", "k", "l")),
                width = keyWidth,
                height = keyHeight,
                gap = gap,
                onKey = ::typeKey,
            )
        }
        Spacer(Modifier.height(gap))
        if (symbolMode) {
            // 符号模式第三行：退格 3 列 + 空格 7 列，合计恰为数字行 10 列宽——
            // 整行铺满、逐列对齐；退格与字母层退格同宽（3 列）。
            Row(horizontalArrangement = Arrangement.spacedBy(gap), verticalAlignment = Alignment.CenterVertically) {
                TvKey(label = "⌫", width = gridKeyWidth(3, keyWidth, gap), height = keyHeight, onClick = ::backspaceKey)
                TvKey(label = "空格", width = gridKeyWidth(7, keyWidth, gap), height = keyHeight, onClick = ::spaceKey)
            }
        } else {
            // 最后一行字母 + 退格：退格 3 列（224dp），与数字行右缘对齐，
            // 遥控器上误触少；符号层退格同宽。
            Row(horizontalArrangement = Arrangement.spacedBy(gap), verticalAlignment = Alignment.CenterVertically) {
                TvKeyRow(
                    keys = letters(listOf("z", "x", "c", "v", "b", "n", "m")),
                    width = keyWidth,
                    height = keyHeight,
                    gap = gap,
                    onKey = ::typeKey,
                )
                Spacer(Modifier.width(gap))
                TvKey(
                    label = "⌫",
                    width = gridKeyWidth(3, keyWidth, gap),
                    height = keyHeight,
                    onClick = ::backspaceKey,
                )
            }
        }
        // 行 3 与底排之间的行缝两层共用：原先写在字母层分支里，符号层
        // 第三行会贴着底排（回归点，截图核过）。
        Spacer(Modifier.height(gap))
        if (candidateVisible) {
            // 拼音候选行：拼音页码键翻页 + 候选键上屏（DPAD 全程可操作）。
            TvCandidateRow(
                pinyinText = pinyin,
                items = candidatePage(candidates, safePage),
                page = safePage,
                pageCount = pageCount,
                height = keyHeight,
                gap = gap,
                onCommit = { word ->
                    onType(word)
                    pinyin = ""
                    candidatePage = 0
                },
                onPageNext = { candidatePage = (safePage + 1) % pageCount },
            )
            Spacer(Modifier.height(gap))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(gap), verticalAlignment = Alignment.CenterVertically) {
            // 底排：独立分组整行居中，键宽取网格整数列——空格 / 清空 / 层切换键
            // 2 列，ABC / 中 1 列，主键 2 列。字母层英文态合计恰为数字行 10 列宽
            // （铺满对齐）；符号层 / 中文态等键少的行居中，键宽节奏仍与网格一致。
            // 符号层与字母层同名键列数一致，切层底排不跳动。
            if (!symbolMode) {
                TvKey(
                    label = "空格",
                    width = gridKeyWidth(2, keyWidth, gap),
                    height = keyHeight,
                    onClick = ::spaceKey,
                )
            }
            TvKey(label = "清空", width = gridKeyWidth(2, keyWidth, gap), height = keyHeight, onClick = ::clearKey)
            if (!chineseMode) {
                // 大小写切换键：标签是「按下后得到的形态」（同 符号/字母 键口径）。
                // 中文层不渲染——字母是拼音、本就该小写（口径见 [toggleCaseLayer]）。
                TvKey(
                    label = if (capsMode) "abc" else "ABC",
                    width = keyWidth,
                    height = keyHeight,
                    onClick = { capsMode = toggleCaseLayer(chineseMode, capsMode) },
                )
            }
            if (chinese) {
                TvKey(
                    label = if (chineseMode) "英" else "中",
                    width = keyWidth,
                    height = keyHeight,
                    focusRequester = zhKey,
                    onClick = {
                        val (nextChinese, nextSymbol) = toggleChineseLayer(chinese, chineseMode, symbolMode)
                        chineseMode = nextChinese
                        symbolMode = nextSymbol
                        pinyin = ""
                        candidatePage = 0
                        // 进中文层复位大小写：拼音恒小写，别把大写层带进去。
                        if (nextChinese) capsMode = false
                    },
                )
            }
            if (symbols) {
                TvKey(
                    label = if (symbolMode) "字母" else "符号",
                    width = gridKeyWidth(2, keyWidth, gap),
                    height = keyHeight,
                    onClick = {
                        val nextSymbol = toggleSymbolLayer(symbols, symbolMode, chineseMode)
                        // 中文层上按符号键：中文层同关（互斥），缓冲一并清。
                        if (chineseMode) {
                            chineseMode = false
                            pinyin = ""
                            candidatePage = 0
                        }
                        symbolMode = nextSymbol
                    },
                )
            }
            TvKey(label = confirmLabel, width = gridKeyWidth(2, keyWidth, gap), height = keyHeight, accent = true, onClick = ::confirmKey)
        }
    }
}

/**
 * 符号层两行符号集（对齐标准 IME 符号页口径）：行 1 标点与常用符号，
 * 行 2 密码 / 凭据常用符号。每行 10 键恰铺满 10 列网格；键即插入字符，
 * 路由走 [TvKeyboard] 的 typeKey（符号键非拼音字母，直入目标文本）。
 */
internal val SYMBOL_ROWS: List<List<String>> = listOf(
    listOf(".", ",", ":", ";", "!", "?", "'", "\"", "(", ")"),
    listOf("$", "&", "@", "#", "%", "*", "+", "-", "_", "/"),
)

/**
 * 键盘网格单位：单列键宽。数字行（10 列）是基准宽，全键盘键宽取它的
 * 整数列倍，宽键按 [gridKeyWidth] 折算（含列内缝）。
 */
private val keyGridUnit = 70.dp

/**
 * 网格对齐规范：n 列宽键的宽度 = n × [unit] + (n-1) × 列缝。总宽恰为
 * 10 列的行铺满且逐列对齐，其余行整行居中（规范见 [TvKeyboard]）。
 */
private fun gridKeyWidth(cols: Int, unit: Dp, gap: Dp): Dp = unit * cols + gap * (cols - 1)

/**
 * 拼音候选行：行首「拼音 + 页码」键（OK 翻下一页，单页时无操作），
 * 后随本页候选键（OK 上屏）。键宽走网格规范：页码键 2 列、候选键 1 列，
 * 满页 8 候选时合计恰为数字行 10 列宽（铺满对齐）。
 */
@Composable
private fun TvCandidateRow(
    pinyinText: String,
    items: List<String>,
    page: Int,
    pageCount: Int,
    height: Dp,
    gap: Dp,
    onCommit: (String) -> Unit,
    onPageNext: () -> Unit,
) {
    Row(horizontalArrangement = Arrangement.spacedBy(gap), verticalAlignment = Alignment.CenterVertically) {
        TvKey(
            label = if (pageCount > 1) "$pinyinText ${page + 1}/$pageCount" else pinyinText,
            width = gridKeyWidth(2, keyGridUnit, gap),
            height = height,
            onClick = onPageNext,
        )
        items.forEach { word ->
            TvKey(label = word, width = keyGridUnit, height = height, onClick = { onCommit(word) })
        }
    }
}

/**
 * 符号层「符号 / 字母」切换键的纯口径：字段支持符号层（[symbols]=true）
 * 才翻转，不支持恒为关（该场景切换键本就不渲染，这里是双保险）。
 * 有单测钉住，防止回归。
 */
internal fun toggleSymbolMode(symbols: Boolean, symbolMode: Boolean): Boolean =
    if (symbols) !symbolMode else false

/**
 * [symbols] 参数变化后的符号层复位纯口径：字段不支持符号层时层必须复位
 * ——否则层还开着、切换键却不渲染（symbols=false），按键又被字母层过滤，
 * 用户回不到字母层（回归点，单测钉住）。
 * 字段支持时保留当前层状态：实际流转里离开无符号层字段时层已复位，
 * 进入有符号层字段时这里拿到的恒是 false，行为与原 `symbolMode = false` 一致。
 */
internal fun resetSymbolMode(symbols: Boolean, symbolMode: Boolean): Boolean =
    if (symbols) symbolMode else false

@Composable
private fun TvKeyRow(
    keys: List<String>,
    width: Dp,
    height: Dp,
    gap: Dp,
    onKey: (String) -> Unit,
    firstFocusRequester: FocusRequester? = null,
) {
    Row(horizontalArrangement = Arrangement.spacedBy(gap), verticalAlignment = Alignment.CenterVertically) {
        keys.forEachIndexed { index, key ->
            TvKey(
                label = key,
                width = width,
                height = height,
                onClick = { onKey(key) },
                focusRequester = firstFocusRequester?.takeIf { index == 0 },
            )
        }
    }
}

/**
 * 单个键：玻璃底 + 焦点态 2dp 主色环（永不隐藏）。accent 键（搜索）是
 * 主色填充，焦点环改白色描边——主色环压主色底看不见。
 */
@Composable
private fun TvKey(
    label: String,
    width: Dp,
    height: Dp,
    onClick: () -> Unit,
    accent: Boolean = false,
    focusRequester: FocusRequester? = null,
) {
    val palette = DvTheme.palette
    var focused by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(10.dp)
    Box(
        Modifier
            .then(focusRequester?.let { Modifier.focusRequester(it) } ?: Modifier)
            .width(width)
            .height(height)
            .onFocusChanged { focused = it.isFocused }
            .clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
            .background(
                when {
                    accent -> palette.accent
                    focused -> palette.glassPill
                    else -> palette.glass
                },
                shape,
            )
            .then(
                if (focused) {
                    Modifier.border(2.dp, if (accent) Color.White else palette.accent, shape)
                } else {
                    Modifier
                },
            ),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            color = if (accent) palette.onAccent else palette.text,
            fontSize = if (accent || label.length == 1) 17.sp else 13.sp,
            fontWeight = if (focused) FontWeight.SemiBold else FontWeight.Normal,
        )
    }
}
