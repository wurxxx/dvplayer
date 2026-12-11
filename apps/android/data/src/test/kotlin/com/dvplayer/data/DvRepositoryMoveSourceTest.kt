package com.dvplayer.data

import android.content.Context
import com.dvplayer.core.SourceConfig
import com.dvplayer.core.config.SourceStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * `DvRepository.moveSource` 拖动排序的边界语义（item 239）。
 *
 * 这一层对 `configs` 做扁平重排：相同 id、无效 id 一律无操作（不抛异常），
 * 命中则 `removeAt(from)` + `add(to, item)` 后经 `saveInPlace` 写回。
 * 「只在同组内拖动」由 UI 层 `SourceReorderState.sameGroup` 守卫
 * （见 SourceListScreen：按 `SourceAddress.supportsLines` 分组），repository
 * 不检查分组——跨组用例验证的就是这个分工。
 *
 * 存储是 SharedPreferences + JSON，用 Robolectric 的真实现；源一律用非网盘
 * kind（plex / local），凭据留在 Keystore 的路径不经过。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DvRepositoryMoveSourceTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()

    private fun source(id: String, kind: String = "plex") = SourceConfig(
        id = id,
        name = id.uppercase(),
        kind = kind,
        base = "http://127.0.0.1:8096",
    )

    /** SourceStore 落盘的那份 JSON；无操作时它也必须原样不动。 */
    private fun storedJson(): String? =
        context.getSharedPreferences("dv_sources", Context.MODE_PRIVATE)
            .getString("sources_json", null)

    @Before
    fun clearStore() {
        context.getSharedPreferences("dv_sources", Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    /** 按给定顺序入库；addSource 走 upsert 追加，configs 即插入顺序。 */
    private fun repoWith(vararg sources: SourceConfig): DvRepository {
        val repo = DvRepository(context)
        sources.forEach { repo.addSource(it) }
        return repo
    }

    @Test
    fun `moving to the same id changes nothing`() {
        val repo = repoWith(source("s-1"), source("s-2"), source("s-3"))
        val before = repo.configs
        val storedBefore = storedJson()

        repo.moveSource("s-2", "s-2")

        assertEquals(before, repo.configs)
        // from==to 在写盘之前就返回：存储一个字节都不该动。
        assertEquals(storedBefore, storedJson())
    }

    @Test
    fun `unknown ids change nothing`() {
        val repo = repoWith(source("s-1"), source("s-2"))
        val before = repo.configs
        val storedBefore = storedJson()

        // from 不存在 / to 不存在 / 两个都不存在：都静默无操作，不抛异常。
        repo.moveSource("ghost", "s-2")
        repo.moveSource("s-1", "ghost")
        repo.moveSource("ghost", "phantom")

        assertEquals(before, repo.configs)
        assertEquals(storedBefore, storedJson())
    }

    @Test
    fun `single element list stays put`() {
        val repo = repoWith(source("s-1"))
        val before = repo.configs

        repo.moveSource("s-1", "s-1")
        // 唯一元素挪向不存在的目标：to 找不到，同样无操作。
        repo.moveSource("s-1", "s-2")

        assertEquals(before, repo.configs)
        assertEquals(listOf("s-1"), repo.configs.map { it.id })
    }

    @Test
    fun `move reorders flatly and persists`() {
        val repo = repoWith(source("s-1"), source("s-2"), source("s-3"))

        // 往前挪：s-1 落到 s-3 的原位置，其余前移。
        repo.moveSource("s-1", "s-3")
        assertEquals(listOf("s-2", "s-3", "s-1"), repo.configs.map { it.id })
        // saveInPlace 已写回：新开一个 store 读到的就是新顺序。
        assertEquals(
            listOf("s-2", "s-3", "s-1"),
            SourceStore(context).load().map { it.id },
        )

        // 往后挪（from > to）：从当前 [s-2, s-3, s-1] 把 s-1（下标 2）挪到
        // s-2 的原位置（下标 0）：removeAt(2) 后 add(0)，其余后移。
        repo.moveSource("s-1", "s-2")
        assertEquals(listOf("s-1", "s-2", "s-3"), repo.configs.map { it.id })
    }

    @Test
    fun `repository does not enforce groups`() {
        // emby 与 local 分属 UI 的两个拖动组（supportsLines 一真一假），
        // 拖动界面不会让这对换位；repository 层不检查，照样扁平重排。
        assertTrue(
            "用例前提：两个 kind 必须分属不同 UI 组",
            SourceAddress.supportsLines("emby") != SourceAddress.supportsLines("local"),
        )
        val repo = repoWith(
            source("emby-a", "emby"),
            source("local-b", "local"),
            source("emby-c", "emby"),
        )

        repo.moveSource("emby-a", "local-b")

        assertEquals(listOf("local-b", "emby-a", "emby-c"), repo.configs.map { it.id })
        assertEquals(
            listOf("local-b", "emby-a", "emby-c"),
            SourceStore(context).load().map { it.id },
        )
    }
}