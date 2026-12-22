package com.dvplayer.player

import android.util.Log
import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * Dolby Vision 探测（A7 路由用）。
 *
 * 设备没有 DV 解码器时 mpv 会把 DV 片源整形（RPU 元数据 + BL 解码）输出 HDR/SDR，
 * Media3 / 平台解码器只会当普通 HEVC 播、把 DV 元数据丢掉。所以路由要先知道
 * 片源是不是 DV。
 *
 * DV 的配置记录（dvcC / dvvC）在 MP4 里是 `stsd` 下的一个 box，在 MKV 里由
 * ffmpeg 写进 CodecPrivate，两者都会出现 `dvcC` / `dvvC` 四字符码；记录本身以
 * `version_major=1, version_minor=0` 开头，所以只认「四字符码 + 01 00」的组合，
 * 避免把普通字节误判成 DV。
 *
 * 只看本地文件；网络流 / 原盘里的 DV 由 mpv 自己在解复用时判断。
 */
object DolbyVisionProbe {

    private const val TAG = "DvDovi"

    data class Info(val profile: Int, val level: Int)

    private val TAGS = arrayOf("dvcC", "dvvC")

    /**
     * HEVC 家族编码别名（含 DV 载体 fourcc）：DV 的载体主流是 HEVC，见
     * [needsRemoteProbe]。dvh1 / dvhe / dvav 并非 HEVC（dvav 还是 AVC 基底），
     * 列入只为旧核心 DV 标志未带出时双保险兜底。
     */
    private val HEVC_FAMILY = setOf("hevc", "hvc1", "hev1", "h265", "dvh1", "dvhe", "dvav")

    /**
     * 起播前是否值得做远端探测（[probeRemote]）：网络源 + 核心没给出 profile +
     * 条目级标记说它是 DV，**或**视频编码属于 HEVC 家族。
     *
     * 为什么要看编码：条目级 DV 标记来自服务器元数据（Emby / Jellyfin 的
     * VideoRangeType / DvProfile），服务器会撒谎——字段缺失或报 SDR、流实为 DV。这时标记
     * 为 false，起播前探测被旁路，只剩起播后的补判窗兜底；补判一旦落空（容器
     * DV 标记没被内核报出）就整片按普通 HEVC 硬解、色彩映射全错。HEVC 是 DV 的
     * 绝对多数载体（P5 / P7 / P8 全是 HEVC），把「HEVC 家族」也当嫌疑信号，
     * H.264 / AV1 等源仍不付探测延迟。探测本身无副作用：探不出落回补判。
     */
    fun needsRemoteProbe(
        url: String,
        dvProfile: Int?,
        dolbyVisionFlag: Boolean,
        videoCodec: String? = null,
    ): Boolean = url.contains("://") && dvProfile == null &&
        (dolbyVisionFlag || isHevcFamily(videoCodec))

    /**
     * HEVC 家族的编码别名（各服务器对同一编码给的写法不统一）。dvh1 / dvhe /
     * dvav 是 DV 专用 fourcc，核心 [is_dolby_vision] 已直接判 DV（标志为真）；
     * 列在这里是双保险——核心是旧版本、标志还没带出来时，编码嫌疑仍能触发探测。
     */
    private fun isHevcFamily(codec: String?): Boolean =
        codec?.lowercase() in HEVC_FAMILY

    /**
     * 探测本地文件的 DV 配置记录。找到返回 profile/level；不是 DV 返回 null。
     *
     * 扫文件头 1MB（MKV 的 CodecPrivate 与 faststart 的 MP4 都在这里），
     * 没找到再扫尾部 2MB（moov 在末尾的 MP4）。
     */
    fun probe(path: String): Info? {
        val file = File(path)
        if (!file.isFile) return null
        return try {
            RandomAccessFile(file, "r").use { raf ->
                probe(
                    { offset, buffer, count ->
                        if (offset >= raf.length()) {
                            0
                        } else {
                            raf.seek(offset)
                            raf.read(buffer, 0, minOf(count.toLong(), raf.length() - offset).toInt())
                        }
                    },
                    raf.length(),
                )
            }
        } catch (t: Throwable) {
            Log.w(TAG, "探测失败：$path", t)
            null
        }
    }

    /**
     * 探测网络流的 DV 配置记录：HTTP Range 读头 1MB / 尾 2MB，复用同一套随机读探测。
     * 源站得支持 Range（流媒体后端都支持）；探测失败（不支持 Range、证书被拒、
     * 超时）返回 null，调用方保持原路由，不产生副作用。
     *
     * 不走源代理：需要代理的源探测失败就回原路由。起播前同步跑，头尾共十来次
     * Range 请求，局域网 / CDN 下约一秒内。
     */
    fun probeRemote(
        url: String,
        headers: List<Pair<String, String>> = emptyList(),
        allowSelfSigned: Boolean = true,
        timeoutMs: Int = 5_000,
    ): Info? {
        return try {
            val probe = openRangeConn(url, headers, allowSelfSigned, timeoutMs)
            probe.setRequestProperty("Range", "bytes=0-0")
            when (probe.responseCode) {
                206 -> {
                    val size = probe.getHeaderField("Content-Range")
                        ?.substringAfterLast('/', "")?.toLongOrNull()
                    probe.disconnect()
                    size?.let { probe({ o, b, c -> remoteReadAt(url, headers, allowSelfSigned, timeoutMs, o, c, b) }, it) }
                }
                // 源站不吃 Range（直接 200 全量）：只能顺序读头 1MB 扫一遍。
                200 -> {
                    val contentLength = probe.getHeaderField("Content-Length")
                        ?.trim()?.toLongOrNull() ?: -1L
                    val want = minOf(1L shl 20, contentLength.coerceIn(1L, 1L shl 20)).toInt()
                    val head = ByteArray(want)
                    var done = 0
                    probe.inputStream.use { input ->
                        while (done < want) {
                            val n = input.read(head, done, want - done)
                            if (n <= 0) break
                            done += n
                        }
                    }
                    probe.disconnect()
                    if (done <= 0) return null
                    probe(
                        { offset, buffer, count ->
                            if (offset >= done) {
                                0
                            } else {
                                val n = minOf(count, done - offset.toInt())
                                System.arraycopy(head, offset.toInt(), buffer, 0, n)
                                n
                            }
                        },
                        done.toLong(),
                    )
                }
                else -> {
                    probe.disconnect()
                    null
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "远端探测失败：$url", t)
            null
        }
    }

    private fun remoteReadAt(
        url: String,
        headers: List<Pair<String, String>>,
        allowSelfSigned: Boolean,
        timeoutMs: Int,
        offset: Long,
        count: Int,
        buffer: ByteArray,
    ): Int {
        val conn = openRangeConn(url, headers, allowSelfSigned, timeoutMs)
        conn.setRequestProperty("Range", "bytes=$offset-${offset + count - 1}")
        if (conn.responseCode != 206) {
            conn.disconnect()
            return -1
        }
        val input = conn.inputStream
        var done = 0
        while (done < count) {
            val n = input.read(buffer, done, count - done)
            if (n <= 0) break
            done += n
        }
        conn.disconnect()
        return done
    }

    private fun openRangeConn(
        url: String,
        headers: List<Pair<String, String>>,
        allowSelfSigned: Boolean,
        timeoutMs: Int,
    ): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            requestMethod = "GET"
            // 不透明转发：别让源站压缩，否则 Range 长度全乱。
            setRequestProperty("Accept-Encoding", "identity")
            // 源站鉴权头跟播放链路同一套，缺了会被挡成一页 JSON。
            headers.forEach { (name, value) -> setRequestProperty(name, value) }
            if (allowSelfSigned && this is HttpsURLConnection) {
                sslSocketFactory = trustAllSslSocketFactory
                hostnameVerifier = HostnameVerifier { _, _ -> true }
            }
        }

    private val trustAllManager = object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?) = Unit
        override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?) = Unit
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    private val trustAllSslSocketFactory: javax.net.ssl.SSLSocketFactory by lazy {
        SSLContext.getInstance("TLS").apply {
            init(null, arrayOf<TrustManager>(trustAllManager), SecureRandom())
        }.socketFactory
    }

    /**
     * 对任意随机读源探测（SMB / WebDAV 的 `VfsFile` 直接套进来）。播放器拿到的
     * 往往只是 `http://127.0.0.1` 的桥接地址，不能按本地路径判断。
     */
    fun probe(readAt: (offset: Long, buffer: ByteArray, count: Int) -> Int, size: Long): Info? {
        if (size <= 0) return null
        return try {
            findIn(readAt, 0, minOf(size, 1L shl 20))
                ?: findIn(readAt, maxOf(0, size - (2L shl 20)), size)
        } catch (t: Throwable) {
            Log.w(TAG, "探测失败（size=$size）", t)
            null
        }
    }

    private fun findIn(
        readAt: (offset: Long, buffer: ByteArray, count: Int) -> Int,
        start: Long,
        end: Long,
    ): Info? {
        val length = (end - start).toInt()
        if (length < 8) return null
        val buffer = loadRange(readAt, start, length) ?: return null
        for (tag in TAGS) {
            val needle = tag.toByteArray(Charsets.US_ASCII)
            var i = 0
            while (true) {
                val at = indexOf(buffer, needle, i)
                if (at < 0) break
                // MP4：size(4) + 'dvcC' + 记录，记录紧跟四字符码。
                // MKV：'dvcC' 是 BlockAddIDType，后面还有 EBML 长度字段，记录会晚几字节。
                // 在 +4..+12 里找以 01 00 开头的配置记录。
                for (delta in 4..12) {
                    val record = at + delta
                    if (record + 6 > buffer.size) break
                    if (buffer[record].toInt() != 1 || buffer[record + 1].toInt() != 0) continue
                    val bits = buffer[record + 2].toInt() and 0xff
                    val profile = (bits shr 1) and 0x7f
                    if (profile !in 1..9) continue
                    val levelBits = ((bits and 0x01) shl 5) or
                        ((buffer[record + 3].toInt() and 0xff) shr 3)
                    if (levelBits > 13) continue
                    return Info(profile, levelBits)
                }
                i = at + 1
            }
        }
        return null
    }

    private fun loadRange(
        readAt: (offset: Long, buffer: ByteArray, count: Int) -> Int,
        start: Long,
        length: Int,
    ): ByteArray? {
        val out = ByteArray(length)
        val chunk = ByteArray(minOf(length, 256 * 1024))
        var done = 0
        while (done < length) {
            val want = minOf(chunk.size, length - done)
            val n = readAt(start + done, chunk, want)
            if (n <= 0) return if (done == 0) null else out.copyOf(done)
            System.arraycopy(chunk, 0, out, done, n)
            done += n
        }
        return out
    }

    private fun indexOf(haystack: ByteArray, needle: ByteArray, from: Int): Int {
        val last = haystack.size - needle.size
        var i = from
        while (i <= last) {
            var j = 0
            while (j < needle.size && haystack[i + j] == needle[j]) j++
            if (j == needle.size) return i
            i++
        }
        return -1
    }
}
