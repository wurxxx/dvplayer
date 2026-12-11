package com.dvplayer.ui.phone.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 「添加」弹框类型注册表：桌面端（macOS / Windows）同一份 id、顺序、分组与文案；
 *  Android 暂缺 SMB / NFS / WebDAV（本测试锁 Android 这份）。 */
class SourceKindCatalogTest {
    @Test
    fun addableKindsKeepThreeEndOrder() {
        assertEquals(
            listOf("local", "p115", "quark", "strm", "fnos", "emby", "jellyfin", "plex", "iptv"),
            SourceKindCatalog.entries.map { it.id },
        )
        assertEquals(
            listOf("本地文件夹", "115 网盘", "夸克网盘", "STRM 文件夹", "飞牛影视", "Emby", "Jellyfin", "Plex", "IPTV"),
            SourceKindCatalog.entries.map { it.label },
        )
    }

    @Test
    fun groupsMatchProductCopy() {
        assertEquals(
            listOf("网盘与 NAS", "媒体服务器", "直播"),
            SourceKindGroup.entries.map { it.title },
        )
        assertEquals(
            listOf("local", "p115", "quark", "strm"),
            SourceKindCatalog.entries(SourceKindGroup.Storage).map { it.id },
        )
        assertEquals(
            listOf("fnos", "emby", "jellyfin", "plex"),
            SourceKindCatalog.entries(SourceKindGroup.Media).map { it.id },
        )
        assertEquals(listOf("iptv"), SourceKindCatalog.entries(SourceKindGroup.Live).map { it.id })
    }

    @Test
    fun unimplementedKindsStayHidden() {
        listOf("115", "webdav", "smb", "nfs", "sftp").forEach {
            assertNull(it, SourceKindCatalog.entry(it))
        }
    }

    @Test
    fun aliasesAndUnknownFallback() {
        assertEquals("fnos", SourceKindCatalog.normalize("feiniu"))
        assertEquals("fnos", SourceKindCatalog.normalize("FNOS"))
        assertEquals("fnos", SourceKindCatalog.normalize("future"))
        assertNull(SourceKindCatalog.entry("future"))
    }

    @Test
    fun pickerGroupsFollowTheEntry() {
        // 服务器页只开放 storage + media：直播组不进弹框，顺序仍按枚举。
        assertEquals(
            listOf(SourceKindGroup.Storage, SourceKindGroup.Media),
            SourceKindCatalog.groupsFor(setOf(SourceKindGroup.Storage, SourceKindGroup.Media))
                .map { it.first },
        )
        assertEquals(
            listOf(SourceKindGroup.Live),
            SourceKindCatalog.groupsFor(setOf(SourceKindGroup.Live)).map { it.first },
        )
        assertEquals(3, SourceKindCatalog.groupsFor(SourceKindGroup.entries.toSet()).size)
    }
}
