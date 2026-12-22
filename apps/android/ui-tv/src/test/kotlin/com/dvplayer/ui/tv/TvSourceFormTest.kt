package com.dvplayer.ui.tv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 源管理纯逻辑的单测：本地目录校验（[checkLocalDir]）、网盘校验口径
 * （[TvSourceKinds] / [cloudSubmitError] / [cloudReloginMessage]）。
 * 这些决定表单里「保存前拦下什么、提示什么」，文案变化会被这里钉住。
 */
class TvSourceFormTest {

    @get:Rule
    val tmp = TemporaryFolder()

    // ------------------------------------------------------------ 本地目录校验

    @Test
    fun `空目录报不能为空`() {
        assertEquals("目录不能为空", checkLocalDir(""))
        assertEquals("目录不能为空", checkLocalDir("   "))
    }

    @Test
    fun `相对路径报需绝对路径`() {
        val error = checkLocalDir("Movies")
        assertTrue("应为：$error", error!!.startsWith("目录需为以 / 开头"))
    }

    @Test
    fun `不存在的路径报不存在并指向可读目录`() {
        val error = checkLocalDir("/definitely/not/here")
        assertTrue("应为：$error", error!!.startsWith("目录不存在"))
        assertTrue(error.contains("可读目录"))
    }

    @Test
    fun `可读目录通过校验`() {
        assertNull(checkLocalDir(tmp.root.absolutePath))
    }

    @Test
    fun `文件不是目录报不可读`() {
        val file = tmp.newFile("movies.txt")
        val error = checkLocalDir(file.absolutePath)
        assertTrue("应为：$error", error!!.startsWith("目录不可读"))
    }

    // ------------------------------------------------------------ 类型口径

    @Test
    fun `本地类类型包含 local 与 strm`() {
        assertTrue(TvSourceKinds.isLocal("local"))
        assertTrue(TvSourceKinds.isLocal("strm"))
        assertTrue(!TvSourceKinds.isLocal("emby"))
        assertTrue(!TvSourceKinds.isLocal("fnos"))
    }

    @Test
    fun `服务器类型名称可留空`() {
        assertTrue(TvSourceKinds.usesServerName("emby"))
        assertTrue(TvSourceKinds.usesServerName("jellyfin"))
        assertTrue(TvSourceKinds.usesServerName("plex"))
        // fnos 登录后核心不回报服务器名，名称必填。
        assertTrue(!TvSourceKinds.usesServerName("fnos"))
        assertTrue(!TvSourceKinds.usesServerName("local"))
    }

    @Test
    fun `可添加类型是手机目录的 TV 子集`() {
        // 网盘（p115 / quark）仅扫码：TV 出码、手机 App 扫、不做 Cookie 兜底；
        // IPTV 没有 TV 屏仍不在集合里。
        // 这个集合变了要重新对齐交付说明。
        assertEquals(
            listOf("fnos", "emby", "jellyfin", "plex", "p115", "quark", "local", "strm", "custom"),
            TvSourceKinds.ids,
        )
        assertTrue(TvSourceKinds.isCustom("custom"))
        assertTrue(!TvSourceKinds.isCustom("emby"))
        assertTrue(!TvSourceKinds.isLocal("custom"))
        assertTrue(!TvSourceKinds.isCloud("custom"))
        assertTrue(!TvSourceKinds.usesServerName("custom"))
    }

    @Test
    fun `网盘类型是 p115 与 quark`() {
        assertTrue(TvSourceKinds.isCloud("p115"))
        assertTrue(TvSourceKinds.isCloud("quark"))
        assertTrue(!TvSourceKinds.isCloud("emby"))
        assertTrue(!TvSourceKinds.isCloud("plex"))
        assertTrue(!TvSourceKinds.isCloud("local"))
        assertTrue(!TvSourceKinds.isCloud("strm"))
    }

    @Test
    fun `网盘提交要名称与凭据都非空`() {
        // 同手机侧 AddSourceSheet 口径：名称非空且 credential 非空才能提交。
        assertNull(cloudSubmitError("115 网盘", "{\"v\":1}"))
        assertEquals("请先扫码登录网盘", cloudSubmitError("115 网盘", ""))
        assertEquals("请先扫码登录网盘", cloudSubmitError("夸克网盘", "   "))
        assertEquals("名称不能为空", cloudSubmitError("", "{\"v\":1}"))
        assertEquals("名称不能为空", cloudSubmitError("  ", "{\"v\":1}"))
    }

    @Test
    fun `AUTH_EXPIRED 给专门的重扫文案`() {
        // 核心报 AUTH_EXPIRED 时明确指向重新扫码，不套通用测连失败文案。
        val hint = cloudReloginMessage("AUTH_EXPIRED: 登录会话不存在或已过期，请重新获取二维码")
        assertTrue("应为：$hint", hint!!.contains("重新扫码"))
        assertTrue(hint.contains("已保存"))
        // 非凭据失效错误返回 null，走通用文案。
        assertNull(cloudReloginMessage("连不上服务器，检查地址和网络"))
        assertNull(cloudReloginMessage(null))
        assertNull(cloudReloginMessage(""))
    }

    @Test
    fun `cloudAuthExpired 只认 AUTH_EXPIRED`() {
        // 动作菜单按它把「粘贴 Cookie」话术换成指向扫码的文案。
        assertTrue(cloudAuthExpired("AUTH_EXPIRED: 还没有登录网盘，请先扫码或粘贴 Cookie"))
        assertTrue(cloudAuthExpired("AUTH_EXPIRED: 登录会话不存在或已过期"))
        assertTrue(!cloudAuthExpired("连不上服务器，检查地址和网络"))
        assertTrue(!cloudAuthExpired(null))
        assertTrue(!cloudAuthExpired(""))
    }

    // ------------------------------------------------------------ 提交 id 复用

    @Test
    fun `测连失败后再提交复用已落盘的 id`() {
        // 新增首提落盘成功后测连失败，再提交若重新生成 UUID，
        // upsert 会加出一条重复源；复用 savedId 才是更新。
        assertEquals("s-abc12345", submitSourceId("s-abc12345", null))
    }

    @Test
    fun `编辑时用目标源的 id`() {
        assertEquals("s-oldid01", submitSourceId(null, "s-oldid01"))
    }

    @Test
    fun `savedId 优先于 initialId`() {
        assertEquals("s-saved01", submitSourceId("s-saved01", "s-init01"))
    }

    @Test
    fun `首次新增生成 s- 前缀的 8 位新 id 且不重复`() {
        val a = submitSourceId(null, null)
        val b = submitSourceId(null, null)
        assertTrue("id 形态应为 s- + 8 位：$a", a.startsWith("s-") && a.length == 10)
        assertTrue("两次新增不应撞 id", a != b)
    }

    // ------------------------------------------------------------ 目录浏览器

    @Test
    fun `目录浏览只列非隐藏子目录并按名字排序`() {
        val base = tmp.newFolder("base")
        val b = base.resolve("Beta").apply { mkdirs() }
        val a = base.resolve("alpha").apply { mkdirs() }
        base.resolve(".hidden").apply { mkdirs() }
        base.resolve("notes.txt").apply { writeText("x") }
        val entries = tvFolderEntries(base)
        assertEquals(listOf(a, b), entries)
    }

    @Test
    fun `读不到的目录返回空表而不是抛错`() {
        val missing = tmp.root.toPath().resolve("definitely-not-here").toFile()
        assertTrue(tvFolderEntries(missing).isEmpty())
    }

    @Test
    fun `空目录返回空表`() {
        val empty = tmp.newFolder("empty")
        assertTrue(tvFolderEntries(empty).isEmpty())
    }
}