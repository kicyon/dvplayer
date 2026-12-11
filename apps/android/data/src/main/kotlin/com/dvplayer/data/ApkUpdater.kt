package com.dvplayer.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * 新版本 APK 的下载与安装。
 *
 * 手机端是侧载包：下载到 `cacheDir/updates/`，再交给系统安装器覆盖安装。
 * 同版本的文件会复用（下载中断后重试不用从头来）。
 */
object ApkUpdater {

    private const val DIR = "updates"
    private const val USER_AGENT = "DVPlayer-Android"

    /** FileProvider 的 authority，要和 AndroidManifest 里的保持一致。 */
    fun authority(context: Context): String = "${context.packageName}.updates"

    fun folder(context: Context): File =
        File(context.applicationContext.cacheDir, DIR).apply { mkdirs() }

    /** 下载到本地的文件：直接用 Release 上的资产名，同版本多 ABI 不会撞名。 */
    fun apkFile(context: Context, release: UpdateChecker.Release): File =
        File(folder(context), fileName(release))

    private fun fileName(release: UpdateChecker.Release): String =
        release.apkName.ifBlank {
            buildString {
                append("DVPlayer-")
                append(release.target.fileLabel)
                append('-')
                append(release.version)
                release.abi?.let { append('-').append(it) }
                append(".apk")
            }
        }

    /**
     * 下载 APK。会阻塞网络，必须在工作线程（调用方用 `withContext(Dispatchers.IO)`）。
     *
     * [onProgress] 大约每 512 KB 回调一次（已下载字节, 总字节；总字节未知时为 0）。
     * 文件大小和 Release 里记录的一致时直接复用旧文件。
     *
     * 是 suspend 且每块检查取消：页面销毁 / 配置重建时协程取消，不再把整个
     * 48 MB 跑完、也不把取消当成「下载失败」。取消时 `.part` 留在原地（下次
     * `outputStream()` 会截断重写），不在这里删除——否则老协程醒来可能删掉
     * 重建后新一次下载正在写的文件。
     */
    suspend fun download(
        context: Context,
        release: UpdateChecker.Release,
        onProgress: (done: Long, total: Long) -> Unit = { _, _ -> },
    ): File {
        val target = apkFile(context, release)
        if (target.isFile && release.sizeBytes > 0 && target.length() == release.sizeBytes) {
            onProgress(target.length(), target.length())
            return target
        }

        val temp = File(target.parentFile, target.name + ".part")
        val conn = (URL(release.apkUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 30_000
            requestMethod = "GET"
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", USER_AGENT)
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw IOException("下载失败：HTTP $code")
            val total = conn.contentLengthLong.takeIf { it > 0 } ?: release.sizeBytes
            conn.inputStream.use { input ->
                temp.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var done = 0L
                    var reported = 0L
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        done += read
                        if (done - reported >= 512 * 1024) {
                            reported = done
                            onProgress(done, total)
                        }
                    }
                    output.flush()
                    onProgress(done, total)
                }
            }
        } finally {
            conn.disconnect()
        }

        commitDownload(temp, target, release.sizeBytes)
        return target
    }

    /**
     * 把下好的临时文件落到最终文件名。
     *
     * 空文件、大小与 Release 记录不符都直接报错，不留下半个包；`renameTo` 在
     * 同目录一般都会成功，失败时退回复制。抽成纯函数是为了能用临时目录测。
     */
    internal fun commitDownload(temp: File, target: File, expectedBytes: Long) {
        if (temp.length() <= 0) throw IOException("下载的文件是空的")
        if (expectedBytes > 0 && temp.length() != expectedBytes) {
            throw IOException("下载不完整（${temp.length()} / $expectedBytes 字节）")
        }
        target.delete()
        if (!temp.renameTo(target)) {
            temp.copyTo(target, overwrite = true)
            temp.delete()
        }
    }

    /** 系统是否允许这个应用安装 APK（Android 8+ 需要用户单独授权）。 */
    fun canInstall(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
            context.packageManager.canRequestPackageInstalls()

    /** 跳到「安装未知应用」授权页。 */
    fun openInstallPermission(context: Context) {
        val intent = Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${context.packageName}"),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }
            .recoverCatching {
                // 个别 ROM 没有这个页面，退到应用详情。
                context.startActivity(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:${context.packageName}"),
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
    }

    /** 把下载好的 APK 交给系统安装器（覆盖安装，保留数据）。 */
    fun install(context: Context, apk: File) {
        val uri = FileProvider.getUriForFile(context, authority(context), apk)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    /** 清掉不相关的安装包，只留当前这次要装的（含未下完的 `.part`）。 */
    fun prune(context: Context, keep: UpdateChecker.Release?) {
        pruneFolder(folder(context), keep?.let { apkFile(context, it).name })
    }

    /** [prune] 的目录版本，方便用临时目录测。 */
    internal fun pruneFolder(dir: File, keepName: String?) {
        if (keepName == null) {
            dir.listFiles()?.forEach { runCatching { it.delete() } }
            return
        }
        dir.listFiles()?.forEach { file ->
            if (file.name != keepName && file.name != "$keepName.part") {
                runCatching { file.delete() }
            }
        }
    }
}
