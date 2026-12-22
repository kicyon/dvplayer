package com.dvplayer.core.config

import android.content.Context
import com.dvplayer.core.SourceConfig
import com.dvplayer.core.credential.CredentialStore
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/**
 * 源配置的本地存储。
 *
 * 只存「连哪、用哪个适配器、用户名」这类非机密字段；网盘凭据在
 * [com.dvplayer.core.credential.CredentialStore] 里用 Keystore 加密单独存。
 *
 * 现在是 SharedPreferences + JSON：源列表很短，改一个源要整表重写也没关系。
 * 以后设置页、浏览页、播放页都从这里读，保证只有一份配置。
 *
 * **线程**：读写都很轻，允许主线程；但登录 / 浏览仍然必须放工作线程。
 */
class SourceStore(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    private val credentials = CredentialStore(context)

    private val json = jsonFormat

    /** 已保存的源；坏数据跳过，不让一条脏记录毁掉整个列表。 */
    fun load(): List<SourceConfig> {
        val raw = prefs.getString(KEY_SOURCES, null) ?: return emptyList()
        return runCatching {
            json.decodeFromString(ListSerializer(SourceConfig.serializer()), raw)
        }.getOrDefault(emptyList()).map(::withCredential)
    }

    fun save(sources: List<SourceConfig>) {
        val stored = sources.map(::sanitize)
        prefs.edit()
            .putString(KEY_SOURCES, json.encodeToString(ListSerializer(SourceConfig.serializer()), stored))
            .apply()
    }

    /**
     * 原样写列表：只剥离凭据、不重写 Keystore。
     *
     * 给排序、删除这类「结构性」重写用——凭据没变、已经躺在 Keystore 里，
     * 没必要再加密存一遍；走 [save] 的话，Keystore 一时抖动会把排序 / 删除
     * 一起拖失败。
     */
    fun saveInPlace(sources: List<SourceConfig>) {
        val stored = sources.map { config ->
            if (isCloud(config.kind)) config.copy(credential = "") else sanitize(config)
        }
        prefs.edit()
            .putString(KEY_SOURCES, json.encodeToString(ListSerializer(SourceConfig.serializer()), stored))
            .apply()
    }

    /** 同 id 覆盖，否则追加。 */
    fun upsert(config: SourceConfig) {
        val list = load().toMutableList()
        val index = list.indexOfFirst { it.id == config.id }
        if (index >= 0) list[index] = config else list.add(config)
        save(list)
    }

    fun remove(id: String) {
        credentials.removeSecret(cloudScope(id))
        // 剩下的源凭据没变，别借机重写 Keystore（见 saveInPlace）。
        saveInPlace(load().filterNot { it.id == id })
    }

    fun clear() {
        prefs.edit().remove(KEY_SOURCES).apply()
    }

    /// 网盘凭据从 Keystore 加密存储读回内存；普通配置里没有 Cookie。
    private fun withCredential(config: SourceConfig): SourceConfig {
        if (!isCloud(config.kind)) return emptyCredential(config)
        val secret = credentials.loadSecret(cloudScope(config.id)) ?: return config
        return config.copy(credential = secret)
    }

    /// 写普通配置前把凭据剥离，先写进 Keystore；返回的副本可以安全落盘。
    ///
    /// Keystore 写失败直接抛：[save] / [upsert] 会原样传播异常、prefs 一点不动，
    /// 由调用方提示用户。否则源落了盘、凭据丢了，用户看到一个「已保存」
    /// 却用不了的网盘源。
    private fun storeCredential(config: SourceConfig): SourceConfig {
        if (!isCloud(config.kind)) return emptyCredential(config)
        if (config.credential.isNotEmpty()) {
            if (!credentials.saveSecret(cloudScope(config.id), config.credential)) {
                error("凭据写入安全存储失败，请检查系统权限后重试")
            }
        }
        return config.copy(credential = "")
    }

    /** 落盘的普通配置不携带明文凭据；自定义源不再保存导入密钥。 */
    private fun sanitize(config: SourceConfig): SourceConfig =
        if (isCloud(config.kind)) storeCredential(config) else emptyCredential(config)

    private fun emptyCredential(config: SourceConfig): SourceConfig =
        if (config.credential.isEmpty()) config else config.copy(credential = "")

    /** 读网盘凭据（安全存储）；用于同步导出 / 远程缺失时保留本机凭据。 */
    fun cloudCredential(id: String): String? = credentials.loadSecret(cloudScope(id))

    /** 删除网盘凭据（同步删除云盘源时清安全存储，避免留下无主密钥）。 */
    fun removeCloudCredential(id: String) {
        credentials.removeSecret(cloudScope(id))
    }

    private fun isCloud(kind: String): Boolean =
        kind.equals("p115", true) || kind.equals("quark", true)

    private fun cloudScope(id: String) = "cloud://$id"

    companion object {
        private const val PREF_NAME = "dv_sources"
        private const val KEY_SOURCES = "sources_json"

        private val jsonFormat = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            explicitNulls = false
        }

        /**
         * 解析命令行 / 剪贴板里的 `SourceConfig` JSON。
         *
         * 放在这里而不是让调用方各自建 `Json`：字段默认值和 `dataDir` 的补全规则
         * 必须和落盘的那份一致。
         */
        fun parse(raw: String): SourceConfig? =
            runCatching { jsonFormat.decodeFromString(SourceConfig.serializer(), raw) }.getOrNull()
    }
}
