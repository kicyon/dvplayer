package com.dvplayer.ui.tv

import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.junit4.createComposeRule
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * TvKeyboard 渲染层的 UI 联动试点（层切换纯函数已有 [TvKeyboardLayerTest] /
 * [TvPinyinInputTest] 9+19 条，这里补「点击 → 渲染联动 → 回调」一层）。
 *
 * Robolectric 触摸模式下 clickable 键不可聚焦（见冒烟测试注释），交互
 * 验证走 performClick——与真机「焦点落键上按 OK」是同一条 onClick 通路。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w1280dp-h720dp")
class TvKeyboardUiTest {

    @get:Rule
    val compose = createComposeRule()

    private fun clickKey(text: String) = compose.onNodeWithText(text).performClick()

    @Test
    fun `letter and number keys type into callback`() {
        val typed = mutableListOf<String>()
        compose.setContent {
            TvKeyboard(onType = { typed += it }, onBackspace = {}, onClear = {}, onSearch = {})
        }
        // 默认层：数字行 + 字母三行 + 功能行都在。
        compose.onNodeWithText("1").assertExists()
        compose.onNodeWithText("0").assertExists()
        compose.onNodeWithText("q").assertExists()
        compose.onNodeWithText("m").assertExists()
        compose.onNodeWithText("空格").assertExists()
        compose.onNodeWithText("清空").assertExists()
        compose.onNodeWithText("ABC").assertExists()
        compose.onNodeWithText("搜索").assertExists()
        clickKey("1")
        clickKey("q")
        clickKey("m")
        assertEquals(listOf("1", "q", "m"), typed)
    }

    @Test
    fun `abc key toggles the letter case layer`() {
        val typed = mutableListOf<String>()
        compose.setContent {
            TvKeyboard(onType = { typed += it }, onBackspace = {}, onClear = {}, onSearch = {})
        }
        clickKey("ABC")
        // 字母层换大写键；切换键标签是「按下后得到的形态」abc。
        compose.onNodeWithText("Q").assertExists()
        compose.onNodeWithText("q").assertDoesNotExist()
        compose.onNodeWithText("abc").assertExists()
        clickKey("Q")
        assertEquals(listOf("Q"), typed)
        // 再按一次回小写层。
        clickKey("abc")
        compose.onNodeWithText("q").assertExists()
        compose.onNodeWithText("Q").assertDoesNotExist()
    }

    @Test
    fun `symbol key swaps letter rows for the symbol row`() {
        val typed = mutableListOf<String>()
        compose.setContent {
            TvKeyboard(
                onType = { typed += it },
                onBackspace = {},
                onClear = {},
                onSearch = {},
                symbols = true,
            )
        }
        compose.onNodeWithText("符号").assertExists()
        compose.onNodeWithText("q").assertExists()
        clickKey("符号")
        // 符号行出现、字母行撤下、切换键标签变「字母」。
        compose.onNodeWithText(".").assertExists()
        compose.onNodeWithText("/").assertExists()
        compose.onNodeWithText("+").assertExists()
        compose.onNodeWithText("q").assertDoesNotExist()
        compose.onNodeWithText("字母").assertExists()
        clickKey(".")
        clickKey("/")
        assertEquals(listOf(".", "/"), typed)
        clickKey("字母")
        compose.onNodeWithText("q").assertExists()
        compose.onNodeWithText(".").assertDoesNotExist()
    }

    @Test
    fun `symbol layer covers the standard two-row symbol set`() {
        val typed = mutableListOf<String>()
        compose.setContent {
            TvKeyboard(
                onType = { typed += it },
                onBackspace = {},
                onClear = {},
                onSearch = {},
                symbols = true,
            )
        }
        clickKey("符号")
        // 两行 × 10 键全在（标准 IME 符号页口径，含密码常用符号）。
        SYMBOL_ROWS.flatten().forEach { compose.onNodeWithText(it).assertExists() }
        // 符号键即插入字符：点按直入回调（映射随集合纯扩展，路由不变）。
        clickKey("*")
        clickKey("?")
        clickKey("\"")
        assertEquals(listOf("*", "?", "\""), typed)
    }

    @Test
    fun `chinese layer buffers pinyin and commits candidates`() {
        val typed = mutableListOf<String>()
        compose.setContent {
            TvKeyboard(
                onType = { typed += it },
                onBackspace = {},
                onClear = {},
                onSearch = {},
                chinese = true,
            )
        }
        clickKey("中")
        // 层开关标签翻成「英」。
        compose.onNodeWithText("英").assertExists()
        // 字母键进拼音缓冲（不直接上屏）。
        clickKey("n")
        clickKey("i")
        // 候选行浮出：第一个候选在组合里（页码后缀只影响缓冲键标签）。
        val expected = pinyinCandidates("ni", PinyinIndex.BUILTIN).first()
        compose.onNodeWithText(expected).assertExists()
        clickKey(expected)
        assertEquals(listOf(expected), typed)
        // 上屏后缓冲清空、候选行撤下。
        compose.onNodeWithText(expected).assertDoesNotExist()
    }

    @Test
    fun `candidate row pages through long pinyin results`() {
        val typed = mutableListOf<String>()
        compose.setContent {
            TvKeyboard(
                onType = { typed += it },
                onBackspace = {},
                onClear = {},
                onSearch = {},
                chinese = true,
            )
        }
        // 找候选超过一页（页大小 8）的拼音前缀；词典变了就响亮失败，不静默跳过。
        val prefix = listOf("yi", "shi", "ji", "wu", "yu").firstOrNull {
            pinyinCandidates(it, PinyinIndex.BUILTIN).size > CANDIDATE_PAGE_SIZE
        }
        requireNotNull(prefix) { "内置词典没有超过一页候选的前缀，分页用例失效" }
        val candidates = pinyinCandidates(prefix, PinyinIndex.BUILTIN)
        val pageCount = candidatePageCount(candidates.size)
        val pageOne = candidatePage(candidates, 0)
        val pageTwo = candidatePage(candidates, 1)
        clickKey("中")
        prefix.forEach { clickKey(it.toString()) }
        // 候选行行首页码键：「拼音 1/N」，第一页候选在组合里。
        compose.onNodeWithText("$prefix 1/$pageCount").assertExists()
        pageOne.forEach { compose.onNodeWithText(it).assertExists() }
        // 翻页：页码翻到 2/N，第二页候选上、第一页候选撤下。
        clickKey("$prefix 1/$pageCount")
        compose.onNodeWithText("$prefix 2/$pageCount").assertExists()
        pageTwo.forEach { compose.onNodeWithText(it).assertExists() }
        pageOne.forEach { compose.onNodeWithText(it).assertDoesNotExist() }
    }
}