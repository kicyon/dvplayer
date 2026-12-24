package com.dvplayer.data

import com.dvplayer.core.PlayRecord

/**
 * 「继续观看」卡进详情的目标 id，与 macOS `AppState.continueDetailId` /
 * Windows `ContinueDetailTarget.For` 同一规则：单集 / 季记录取季或剧父级，
 * 详情页再上溯整部剧并按记录选中那一集；电影等其余记录取记录自己
 * （parentId 是所在库 / 目录，跟过去会进目录浏览器）。
 *
 * 不能直接进记录自己的单集 id：自定义源的 `detail` 往往只认剧 id，传单集
 * id 会报「剧集 ID 无效」（红果「继续观看」实测）。
 */
fun PlayRecord.continueDetailId(): String {
    if ((episodeNumber ?: 0) > 0 || (seasonNumber ?: 0) > 0) {
        parentId?.takeIf { it.isNotBlank() }?.let { return it }
        seriesId?.takeIf { it.isNotBlank() }?.let { return it }
    }
    return itemId
}
