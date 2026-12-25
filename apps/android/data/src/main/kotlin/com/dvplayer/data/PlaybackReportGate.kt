package com.dvplayer.data

/**
 * 播放回写门控：只有真正发生过播放才回写「最后播放 / 续播点」。
 *
 * 口径：成功播放某个资源才算「最后播放」。只打开播放器没播就退出（位置还是 0，
 * 或时长没解析出来）不能回写——否则服务端 / 本地记录会凭空多出一条没有播放的
 * 「最后播放」，源卡「最后播放 X 前」就和实际播放情况对不上。浏览 / 打开源
 * 本身不碰任何记录，天然不在回写路径上。
 *
 * 桌面端 Windows / macOS 的关窗上报本就按位置 > 0 门控（Windows
 * `PlayWindow` 关窗、macOS `PlayerSession.report`），手机 / TV 以前漏了位置
 * 门控：打开播放器不起播就退出也会报停止，这里统一成同一口径。
 */
fun shouldReportPlayback(positionMs: Long, durationMs: Long): Boolean =
    positionMs > 0 && durationMs > 0