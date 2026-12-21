package com.dvplayer.app.tv

import android.app.Activity
import android.view.KeyEvent
import android.view.Window

/**
 * Activity 层按键根拦截。
 *
 * 为什么不直接覆写 ComponentActivity.dispatchKeyEvent：androidx.core 1.17 起
 * 该方法标注了 @RestrictTo(LIBRARY_GROUP_PREFIX)（lint RestrictedApi），应用侧
 * （groupId=dvplayer-android，非 androidx 前缀）不能再覆写或调用它。
 *
 * 等效拦截位（API 36 平台源码核过的键事件链）：
 * ViewRootImpl.processKeyEvent → DecorView.dispatchKeyEvent →
 * Window.Callback.dispatchKeyEvent（Activity.attach 里 mWindow.setCallback(this)，
 * Activity 自己就是默认 callback）→ View 树 / Compose。给 window.callback 包一
 * 层正好落在原覆写的位置上，语义逐条对齐：
 * - [onKey] 返回 true：事件被吃掉、不进默认链——和旧代码 `return true` 一致，
 *   平台 Activity.dispatchKeyEvent 不执行（onUserInteraction 同样不触发）；
 * - [onKey] 返回 false：放给原 callback（Activity），走 androidx
 *   ComponentActivity → KeyEventDispatcher → 平台 Activity.dispatchKeyEvent 的
 *   默认链——和旧代码 `super.dispatchKeyEvent(event)` 完全同一条路。
 *
 * @param onKey 按键拦截器；返回 true 消费该事件，false 放行进默认分发链。
 *
 * 注意：`KeyEvent.KEYCODE_MEDIA_*`（快进 / 快退 / 播放暂停 / 停止 / 下一集）在走
 * `input keyevent` 注入时 source = `KEYBOARD | DPAD`（0x101）而不是 `MEDIA` 类，
 * 它们到达 Activity 窗口回调前会先被平台做一次 keycode→source 匹配，只有
 * `MEDIA` 源才保证原样送达。实测注入时把 source 改成 `InputDevice.SOURCE_MEDIA`
 * 能复现真实媒体键路由（`KEYCODE_MEDIA_FAST_FORWARD` 的快进 / 回片头 bug 属
 * 注入源失真，不是 `routeTvKey` 逻辑问题）。
 */
internal fun Activity.wrapWindowKeys(onKey: (KeyEvent) -> Boolean) {
    val original = window.callback ?: return
    window.callback = object : Window.Callback by original {
        override fun dispatchKeyEvent(event: KeyEvent): Boolean =
            if (onKey(event)) true else original.dispatchKeyEvent(event)
    }
}
