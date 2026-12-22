package com.dvplayer.data

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.InputStream

/**
 * 自定义源导入文件读取：Android 系统文档选择器返回 content URI，只能读内容流，
 * 不要求真实路径或全盘权限。读取上限留出加密容器头部余量，真正的大小上限由
 * 核心识别时再判定。
 */
data class CustomPickedSource(
    val name: String,
    val base64: String,
)

object CustomSourceIo {

    /** 5 MiB 明文源 + 加密容器头部 / 标签余量。 */
    const val MAX_PICK_BYTES: Int = 5 * 1024 * 1024 + 128 * 1024

    fun displayName(context: Context, uri: Uri): String {
        val queried = runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (index >= 0) cursor.getString(index) else null
                } else {
                    null
                }
            }
        }.getOrNull()
        return queried?.takeIf { it.isNotBlank() }
            ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
            ?: "custom-source"
    }

    /**
     * 读取系统选择器选中的文件并编码为 Base64（不写日志、不保留真实路径）。
     * 超过上限或读取失败返回失败，由界面显示原因。
     */
    fun readPicked(
        context: Context,
        uri: Uri,
        maxBytes: Int = MAX_PICK_BYTES,
    ): Result<CustomPickedSource> = runCatching {
        val stream = context.contentResolver.openInputStream(uri)
            ?: error("无法读取所选文件")
        val bytes = stream.use { readLimited(it, maxBytes) }
        if (bytes.isEmpty()) error("所选文件为空")
        CustomPickedSource(
            name = displayName(context, uri).take(200),
            base64 = Base64.encodeToString(bytes, Base64.NO_WRAP),
        )
    }

    private fun readLimited(stream: InputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val read = stream.read(buffer)
            if (read < 0) break
            if (out.size() + read > maxBytes) {
                error("文件超过 5 MiB 上限")
            }
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }
}
