package com.dvplayer.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DolbyVisionProbeTest {

    private fun probeBytes(data: ByteArray): DolbyVisionProbe.Info? =
        DolbyVisionProbe.probe(
            readAt = { offset, buffer, count ->
                if (offset >= data.size) {
                    0
                } else {
                    val n = minOf(count.toLong(), data.size - offset).toInt()
                    System.arraycopy(data, offset.toInt(), buffer, 0, n)
                    n
                }
            },
            size = data.size.toLong(),
        )

    /** 在 [at] 处放一个 `dvcC`/`dvvC` 配置记录（version 1.0 + profile/level）。 */
    private fun dvRecord(
        tag: String = "dvcC",
        profile: Int,
        level: Int,
        at: Int = 16,
        total: Int = 64,
    ): ByteArray {
        val data = ByteArray(total)
        val name = tag.toByteArray(Charsets.US_ASCII)
        name.copyInto(data, at)
        val record = at + 4
        data[record] = 1
        data[record + 1] = 0
        val bits = (profile shl 1) or ((level shr 5) and 0x01)
        data[record + 2] = bits.toByte()
        data[record + 3] = ((level and 0x1f) shl 3).toByte()
        return data
    }

    @Test
    fun `识别 P8 配置记录`() {
        val info = probeBytes(dvRecord(profile = 8, level = 6))
        assertEquals(8, info?.profile)
        assertEquals(6, info?.level)
    }

    @Test
    fun `识别 P5 与 dvvC`() {
        val info = probeBytes(dvRecord(tag = "dvvC", profile = 5, level = 9))
        assertEquals(5, info?.profile)
        assertEquals(9, info?.level)
    }

    @Test
    fun `四字符码后面的版本不是 01 00 时不误判`() {
        val data = dvRecord(profile = 8, level = 6)
        data[20] = 2 // record[0] = 2
        assertNull(probeBytes(data))
    }

    @Test
    fun `profile 越界时不误判`() {
        val data = dvRecord(profile = 8, level = 6)
        data[22] = 0x7e // profile = 63
        assertNull(probeBytes(data))
    }

    @Test
    fun `非 DV 文件返回 null`() {
        assertNull(probeBytes(ByteArray(4096)))
    }

    @Test
    fun `空文件返回 null`() {
        assertNull(DolbyVisionProbe.probe({ _, _, _ -> 0 }, 0))
    }

    // —— 起播前远端探测的候选判定（needsRemoteProbe）——

    @Test
    fun `网络源且核心没给 profile 但条目级标记是 DV 时才远端探测`() {
        assertTrue(
            DolbyVisionProbe.needsRemoteProbe("https://nas/media/range/abc", null, true),
        )
    }

    @Test
    fun `核心已给出 profile 时不再探测`() {
        assertFalse(
            DolbyVisionProbe.needsRemoteProbe("https://nas/media/range/abc", 5, true),
        )
    }

    @Test
    fun `没有 DV 嫌疑的网络源不付探测延迟`() {
        assertFalse(
            DolbyVisionProbe.needsRemoteProbe("https://nas/media/range/abc", null, false),
        )
    }

    @Test
    fun `本地文件不走远端探测`() {
        assertFalse(
            DolbyVisionProbe.needsRemoteProbe("/storage/emulated/0/Movies/dv.mkv", null, true),
        )
    }

    // —— 服务器报 SDR、流实为 DV 的漏网组合 ——
    //
    // 条目级 DV 标志来自服务器元数据，服务器会撒谎（VideoRangeType 报 SDR）。
    // 标志为 false 时 HEVC 家族编码是仅剩的嫌疑信号：DV 的载体几乎全是 HEVC，
    // 探不出（真 SDR HEVC）落回补判，无副作用。

    @Test
    fun `服务器报 SDR 但编码是 HEVC 家族时仍探测`() {
        // 服务器把 DV 片报成 SDR：标志 false，但编码 hevc 触发探测。
        assertTrue(
            DolbyVisionProbe.needsRemoteProbe(
                "https://emby.example/Videos/x/stream?Static=true", null, false, "hevc",
            ),
        )
        for (codec in listOf("hvc1", "hev1", "h265")) {
            assertTrue(
                "编码 $codec 应触发探测",
                DolbyVisionProbe.needsRemoteProbe(
                    "https://emby.example/Videos/x/stream?Static=true", null, false, codec,
                ),
            )
        }
    }

    @Test
    fun `编码别名大小写不敏感`() {
        assertTrue(
            DolbyVisionProbe.needsRemoteProbe(
                "https://nas/media/range/abc", null, false, "HEVC",
            ),
        )
        assertTrue(
            DolbyVisionProbe.needsRemoteProbe(
                "https://nas/media/range/abc", null, false, "DvH1",
            ),
        )
    }

    @Test
    fun `非 HEVC 编码的无标志源仍不探测`() {
        for (codec in listOf("h264", "av1", "vp9", "mpeg2", "")) {
            assertFalse(
                "编码 $codec 不应触发探测",
                DolbyVisionProbe.needsRemoteProbe(
                    "https://nas/media/range/abc", null, false, codec,
                ),
            )
        }
    }

    @Test
    fun `编码嫌疑不越过 profile 已知与本地文件两条硬边界`() {
        // profile 已知：不需要探测（编码再像 HEVC 也不探）。
        assertFalse(
            DolbyVisionProbe.needsRemoteProbe(
                "https://nas/media/range/abc", 7, false, "hevc",
            ),
        )
        // 本地文件：起播前已有本地探测，不走远端。
        assertFalse(
            DolbyVisionProbe.needsRemoteProbe(
                "/storage/emulated/0/Movies/dv.mkv", null, false, "hevc",
            ),
        )
    }
}
