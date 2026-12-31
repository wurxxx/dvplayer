package com.dvplayer.data

import android.content.Context
import com.dvplayer.core.MediaHub
import com.dvplayer.core.SourceConfig
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * [DvRepository.hubOpener] 是主 hub 打开动作的注入口（生产路径 = [MediaHub.open]；
 * MediaHub 是 JNI 终态类，JVM 上构造不出来）。这里覆写它返回 null，钉住
 * 「核心打不开」时 [DvRepository.connect] 的降级状态机：错误原因落
 * [DvRepository.lastError]、busy 标记终会释放、[DvRepository.ready] 置位——
 * 首页不会停在永久「正在连接」。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DvRepositoryHubOpenerTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Before
    fun clearStore() {
        context.getSharedPreferences("dv_sources", Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    /** 核心打不开：hubOpener 回 null（JVM 注入路径）。 */
    private class NoCoreRepo(context: Context) : DvRepository(context) {
        override val hubOpener: suspend () -> MediaHub? = { null }
    }

    @Test
    fun connectWithoutCoreDegradesCleanly() {
        runBlocking {
            val repo = NoCoreRepo(context)
            repo.addSource(
                SourceConfig(
                    id = "s1",
                    name = "S1",
                    kind = "emby",
                    base = "http://10.0.0.13:8096",
                ),
            )

            repo.connect()

            assertEquals("配置照常加载", listOf("s1"), repo.configs.map { it.id })
            assertFalse("核心打不开也必须释放 connecting，否则整页停在「正在连接」", repo.connecting)
            assertTrue("ready 照常置位，首页退出加载态", repo.ready)
            assertEquals("核心未加载", repo.lastError)
        }
    }
}
