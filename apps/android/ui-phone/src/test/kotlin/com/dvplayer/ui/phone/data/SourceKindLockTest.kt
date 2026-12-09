package com.dvplayer.ui.phone.data

import com.dvplayer.core.SourceConfig
import org.junit.Assert.assertEquals
import org.junit.Test

/** [lockedSourceKind]：编辑已有源时保存不能改类型，新增才用界面选的类型。 */
class SourceKindLockTest {

    private val existing = SourceConfig(
        id = "s-1",
        name = "客厅",
        kind = "plex",
        base = "http://127.0.0.1:32400",
    )

    @Test
    fun `editing keeps the original kind`() {
        assertEquals("plex", lockedSourceKind(existing, "local"))
        assertEquals("plex", lockedSourceKind(existing, "emby"))
        // 老配置里的别名原样保留，不被保存时顺手迁移。
        assertEquals("feiniu", lockedSourceKind(existing.copy(kind = "feiniu"), "fnos"))
    }

    @Test
    fun `new source uses the selected kind`() {
        assertEquals("emby", lockedSourceKind(null, "emby"))
    }
}
