package com.dvplayer.ui.phone.data

import com.dvplayer.core.SourceConfig

/**
 * 编辑已有媒体源时类型锁定：保存沿用原类型，只有新增才采用界面选择的类型。
 *
 * 编辑抽屉里类型只读展示；保存时再走一次这条规则，界面状态被绕过也不会改掉
 * 已有源的类型（类型决定适配器、地址含义和凭据字段，改了等于换成另一个源）。
 */
fun lockedSourceKind(existing: SourceConfig?, selected: String): String =
    existing?.kind ?: selected
