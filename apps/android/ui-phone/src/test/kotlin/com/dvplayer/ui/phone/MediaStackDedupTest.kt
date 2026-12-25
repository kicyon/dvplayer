package com.dvplayer.ui.phone

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 媒体栈压栈对栈顶相同路由的去重语义。
 *
 * 列表项连击（clickable 无防抖，第二击落在尚未换页的旧布局上）与从观看 /
 * 搜索标签再进已位于栈顶的同一详情，都会把同一路由压两次。媒体栈只渲染
 * 栈顶，多出来的一层是返回键第一下按不出反应的幻影层；同 id 的两层还会
 * 共享同一份寄存的页面状态（滚动 / 选中集等）。push 对与栈顶相同的路由
 * 直接丢弃。
 *
 * 去掉该去重时，「duplicate push」用例会失败（栈里会多出同 id 的一层）。
 */
class MediaStackDedupTest {

    @Test
    fun `duplicate push of route equal to top is dropped`() {
        val stack = MediaStack(PhoneRoute.Sources)
        stack.push(PhoneRoute.Detail("item-1"))
        // 模拟连击：第二次压栈到达时画面尚未换页。
        stack.push(PhoneRoute.Detail("item-1"))
        // Sources + 一层 Detail；没有去重时会多出一层（3）。
        assertEquals(2, stack.size)
    }

    @Test
    fun `different routes still stack`() {
        val stack = MediaStack(PhoneRoute.Sources)
        stack.push(PhoneRoute.Detail("item-1"))
        stack.push(PhoneRoute.Detail("item-2"))
        assertEquals(3, stack.size)
    }

    @Test
    fun `push after pop is allowed again`() {
        val stack = MediaStack(PhoneRoute.Sources)
        stack.push(PhoneRoute.Detail("item-1"))
        stack.pop()
        stack.push(PhoneRoute.Detail("item-1"))
        assertEquals(2, stack.size)
        assertEquals(PhoneRoute.Detail("item-1"), stack.routes.last())
    }

    @Test
    fun `dedup compares with top only`() {
        // 资源卡跨源切源可以造出 Detail(x) → Detail(y) → Detail(x) 的栈：
        // 同 id 两层不相邻，每一层退栈都有可见画面变化，没有幻影层；其状态
        // 沿用「重进记住位置」的寄存语义。去重只比栈顶，不做全栈去重——
        // 那需要退栈到已有层，会销毁中间的页面，改变导航语义。
        val stack = MediaStack(PhoneRoute.Sources)
        stack.push(PhoneRoute.Detail("x"))
        stack.push(PhoneRoute.Detail("y"))
        stack.push(PhoneRoute.Detail("x"))
        assertEquals(4, stack.size)
    }
}
