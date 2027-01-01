package com.dvplayer.data.privacy

import android.content.Context
import com.dvplayer.core.ItemSource
import com.dvplayer.core.ListQuery
import com.dvplayer.core.MediaDetail
import com.dvplayer.core.MediaItem
import com.dvplayer.core.MediaLibrary
import com.dvplayer.core.Page
import com.dvplayer.core.PlayRecord
import com.dvplayer.core.SearchResult
import com.dvplayer.core.SourceConfig
import com.dvplayer.core.SourceConnection
import com.dvplayer.core.privacy.PrivacySourceRecord
import com.dvplayer.data.DvRepository
import com.dvplayer.data.HomeFeed
import com.dvplayer.data.LibraryCollageOptions
import com.dvplayer.data.discover.DiscoverItem
import com.dvplayer.data.discover.DiscoverKind
import com.dvplayer.data.discover.DiscoverStore
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DvRepositoryPrivacyTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Before
    fun clearStores() {
        context.getSharedPreferences("dv_private_sources", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("dv_sources", Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun cfg(id: String, kind: String = "emby") =
        SourceConfig(id = id, name = "Server-$id", kind = kind, base = "http://127.0.0.1:8096")

    private open class MountFakeRepo(
        context: Context,
        store: PrivacySourceStore? = null,
    ) : DvRepository(context, store) {
        var addSourceError: Exception? = null
        var mountHandler: suspend (SourceConfig) -> Pair<SourceConnection, List<MediaLibrary>>? =
            { cfg -> SourceConnection(cfg.id, cfg.name, cfg.kind, ok = true) to emptyList() }
        var versionRows: List<ItemSource> = emptyList()
        var itemSourceRows: List<ItemSource> = emptyList()
        var libraryMap: Map<String, List<MediaLibrary>> = emptyMap()
        var itemPages: Map<String, Page<MediaItem>> = emptyMap()
        var recordList: List<PlayRecord> = emptyList()
        var searchResult: SearchResult = SearchResult()
        val reconnectCalls = mutableListOf<String>()

        override suspend fun reconnect(sourceId: String) {
            reconnectCalls.add(sourceId)
        }

        override fun addSource(config: SourceConfig, coverOptions: LibraryCollageOptions?) {
            addSourceError?.let { throw it }
            super.addSource(config, coverOptions)
        }

        override suspend fun addPreparedToHub(config: SourceConfig): Pair<SourceConnection, List<MediaLibrary>>? =
            mountHandler(config)

        override suspend fun queryHubCurrentVersions(itemId: String): List<ItemSource> = versionRows
        override suspend fun queryHubItemSources(itemId: String): List<ItemSource> = itemSourceRows
        override suspend fun queryHubVersionDetail(itemId: String): MediaDetail =
            MediaDetail(id = itemId, title = "Detail", kind = "movie", tmdbId = "tmdb-1", releaseDate = "2024-01-01")

        override fun libraryOf(sourceId: String): List<MediaLibrary> = libraryMap[sourceId].orEmpty()

        override suspend fun items(
            libraryId: String,
            page: Int,
            pageSize: Int,
            query: ListQuery?,
        ): Page<MediaItem> = itemPages[libraryId] ?: Page(items = emptyList())

        override suspend fun records(): List<PlayRecord> = recordList

        override suspend fun search(query: String): SearchResult = searchResult
    }

    private class ToggleStore(context: Context) : PrivacySourceStore(context) {
        var failReads = false
        override fun loadAll(): PrivacyLoadResult =
            if (failReads) PrivacyLoadResult.Failed else super.loadAll()
    }

    private class CommitFailStore(context: Context) : PrivacySourceStore(context) {
        override fun save(sourceId: String, record: PrivacySourceRecord): Boolean = false
    }

    @Test
    fun coldStartStoreFailureHidesAllWithoutWritingAndRecoversOnReload() = runBlocking {
        val seedRepo = DvRepository(context)
        seedRepo.replaceSources(listOf(cfg("N"), cfg("H")))
        val hiddenRecord = PrivacySourceRecord.passwordless()
        assertTrue(seedRepo.privacyStore.save("H", hiddenRecord))
        val rawBefore = context.getSharedPreferences("dv_private_sources", Context.MODE_PRIVATE)
            .getString("H", null)

        val store = ToggleStore(context)
        val repo = DvRepository(context, store)
        // Populate repo.configs (as connect() would in production) while healthy, then simulate cold-start read failure.
        repo.replaceSources(listOf(cfg("N"), cfg("H")))
        store.failReads = true
        assertFalse(repo.reloadPrivacyRecords())
        assertFalse(repo.privacyStoreHealthy)
        assertTrue("failed reload keeps last confirmed in-memory map", repo.privacyRecords.containsKey("H"))
        assertTrue(repo.normalConfigs.isEmpty())
        assertTrue(repo.isPrivateSource("N"))
        assertTrue(repo.isPrivateSource("H"))
        assertTrue(repo.liveHiddenConfigs.isEmpty())
        assertEquals(
            rawBefore,
            context.getSharedPreferences("dv_private_sources", Context.MODE_PRIVATE).getString("H", null),
        )

        store.failReads = false
        assertTrue(repo.reloadPrivacyRecords())
        assertTrue(repo.privacyStoreHealthy)
        assertEquals(listOf("N"), repo.normalConfigs.map { it.id })
        assertFalse(repo.isPrivateSource("N"))
        assertTrue(repo.isPrivateSource("H"))
        assertEquals(listOf("H"), repo.liveHiddenConfigs.map { it.id })
    }

    @Test
    fun customSourcesCanBePrivateWithValidRecord() = runBlocking {
        val store = PrivacySourceStore(context)
        store.save("custom-1", PrivacySourceRecord.passwordless())
        val repo = DvRepository(context, store)
        repo.replaceSources(listOf(cfg("custom-1", kind = "custom"), cfg("normal-1")))
        assertTrue(repo.isPrivateSource("custom-1"))
        assertEquals(listOf("normal-1"), repo.normalConfigs.map { it.id })
        assertEquals(listOf("custom-1"), repo.liveHiddenConfigs.map { it.id })

        val result = repo.savePrivateSource(cfg("custom-2", kind = "custom"), "pw")
        assertTrue(result.isSuccess)
        assertNotNull(repo.privacyStore.get("custom-2"))
    }

    @Test
    fun savePrivateSourceIsTransactionalAndRollsBackPrivacyOnAddFailure() = runBlocking {
        val repo = MountFakeRepo(context)
        val original = cfg("A")
        repo.addSource(original)
        assertEquals(listOf("A"), repo.configs.map { it.id })

        // Failure before source config write: privacy store keeps prior state (no record).
        repo.addSourceError = IllegalStateException("keystore unavailable")
        val failed = repo.savePrivateSource(original, "pw-123")
        assertTrue(failed.isFailure)
        assertNull(repo.privacyStore.get("A"))
        assertFalse(repo.isPrivateSource("A"))
        assertEquals(listOf("A"), repo.configs.map { it.id })

        // Pre-existing record on same id is restored on failure.
        val priorRecord = PrivacySourceRecord.passwordProtected("old-pw", iterations = 1_000)
        assertTrue(repo.privacyStore.save("A", priorRecord))
        repo.reloadPrivacyRecords()
        assertTrue(repo.savePrivateSource(original, "another-fail").isFailure)
        assertEquals(priorRecord, repo.privacyStore.get("A"))

        // Success commits record, bumps revisions and hides source from normalConfigs.
        repo.addSourceError = null
        val revBefore = repo.privacyRevision
        val srcRevBefore = repo.sourcesRevision
        val ok = repo.savePrivateSource(original.copy(name = "New Name"), "new password")
        assertTrue(ok.isSuccess)
        assertTrue(repo.privacyRevision > revBefore)
        assertTrue(repo.sourcesRevision > srcRevBefore)
        assertTrue(repo.isPrivateSource("A"))
        assertTrue(repo.normalConfigs.isEmpty())
        assertEquals(listOf("A"), repo.liveHiddenConfigs.map { it.id })
        assertTrue(repo.privacyStore.get("A")!!.verify("new password"))
        assertEquals("New Name", repo.configs.single { it.id == "A" }.name)
    }

    @Test
    fun privacyCommitFailureSkipsSourceSave() = runBlocking {
        val store = CommitFailStore(context)
        val repo = MountFakeRepo(context, store)
        val result = repo.savePrivateSource(cfg("A"), "pw")
        assertTrue(result.isFailure)
        assertTrue(repo.configs.isEmpty())
        assertTrue(context.getSharedPreferences("dv_sources", Context.MODE_PRIVATE).getString("sources_json", null) == null)
    }

    @Test
    fun savePrivateSourceTracksMountedIdsForRebuildWithoutRemountingUnconnected() = runBlocking {
        val repo = MountFakeRepo(context)
        repo.addSource(cfg("A"))
        repo.addSource(cfg("B"))
        repo.connections["A"] = SourceConnection("A", "A", "emby", ok = true)

        assertTrue(repo.savePrivateSource(cfg("A"), "").isSuccess)
        assertTrue("A" in repo.unlockedPrivateIds)
        assertTrue(repo.savePrivateSource(cfg("B"), "pw").isSuccess)
        assertFalse("B" in repo.unlockedPrivateIds)

        val remountSet = PrivacyRules.hubMountConfigs(repo.configs, repo.privacyRecords.keys, repo.unlockedPrivateIds)
            .map { it.id }
        assertEquals(listOf("A"), remountSet)
    }

    @Test
    fun removeAndReplaceCleanOnlyAuthoritativelyRemovedIdsAndSurviveCorruptConfigLoad() = runBlocking {
        val repo = DvRepository(context)
        repo.replaceSources(listOf(cfg("A"), cfg("B"), cfg("C")))
        repo.privacyStore.save("A", PrivacySourceRecord.passwordless())
        repo.privacyStore.save("B", PrivacySourceRecord.passwordProtected("b-pw", iterations = 1_000))
        repo.reloadPrivacyRecords()

        // Same-id edit/upsert must not delete privacy records.
        repo.addSource(cfg("A").copy(name = "Edited"))
        assertNotNull(repo.privacyStore.get("A"))

        repo.replaceSources(listOf(cfg("A"), cfg("C")))
        assertNotNull(repo.privacyStore.get("A"))
        assertNull(repo.privacyStore.get("B"))
        assertTrue("A" in repo.privacyRecords.keys)

        repo.removeSource("A")
        assertNull(repo.privacyStore.get("A"))

        // Re-seed a record, then corrupt dv_sources so load() falls back to empty: must not wipe privacy store.
        repo.privacyStore.save("C", PrivacySourceRecord.passwordProtected("c-pw", iterations = 1_000))
        context.getSharedPreferences("dv_sources", Context.MODE_PRIVATE)
            .edit().putString("sources_json", "{corrupt").commit()
        val fresh = DvRepository(context)
        assertNotNull(fresh.privacyStore.get("C"))
        fresh.connect()
        assertNotNull(fresh.privacyStore.get("C"))
    }

    @Test
    fun managementActionsAndVerificationUseLatestStoredRecord() = runBlocking {
        val repo = MountFakeRepo(context)
        repo.addSource(cfg("H"))
        assertTrue(repo.savePrivateSource(cfg("H"), "first").isSuccess)

        assertTrue(repo.verifyPrivatePassword("H", "first"))
        assertFalse(repo.verifyPrivatePassword("H", "first "))
        assertFalse(repo.verifyPrivatePassword("H", "wrong"))

        // External direct store change must be picked up by verification (latest record).
        repo.privacyStore.save("H", PrivacySourceRecord.passwordProtected("changed-elsewhere", iterations = 1_000))
        assertTrue(repo.verifyPrivatePassword("H", "changed-elsewhere"))
        assertFalse(repo.verifyPrivatePassword("H", "first"))

        assertFalse(repo.updatePrivatePassword("H", ""))
        assertTrue(repo.updatePrivatePassword("H", "next-pw"))
        assertTrue(repo.privacyStore.get("H")!!.verify("next-pw"))
        assertTrue(repo.isPrivateSource("H"))

        assertTrue(repo.clearPrivatePassword("H"))
        assertFalse(repo.privacyStore.get("H")!!.hasPassword)
        assertTrue(repo.isPrivateSource("H"))
        assertTrue(repo.verifyPrivatePassword("H", ""))

        // Corrupted password record fails closed, never treated as passwordless.
        context.getSharedPreferences("dv_private_sources", Context.MODE_PRIVATE)
            .edit().putString("H", "{\"v\":1,\"hasPassword\":true,\"salt\":\"zz\",\"iterations\":0,\"hash\":\"\"}").commit()
        assertFalse(repo.verifyPrivatePassword("H", ""))
        assertFalse(repo.verifyPrivatePassword("H", "next-pw"))
        assertTrue(repo.reloadPrivacyRecords())
        assertTrue(repo.liveHiddenConfigs.single().id == "H")

        assertTrue(repo.unhidePrivateSource("H"))
        assertFalse(repo.isPrivateSource("H"))
        assertNull(repo.privacyStore.get("H"))
        assertFalse("H" in repo.unlockedPrivateIds)
        assertEquals(listOf("H"), repo.normalConfigs.map { it.id })
    }

    @Test
    fun unlockPrivateSourceSingleFlightsAndReusesMountedConnection() = runBlocking {
        val repo = MountFakeRepo(context)
        val target = cfg("H")
        repo.replaceSources(listOf(target, cfg("N")))
        val calls = AtomicInteger(0)
        repo.mountHandler = { cfg ->
            calls.incrementAndGet()
            delay(120)
            SourceConnection(cfg.id, cfg.name, cfg.kind, ok = true) to
                listOf(MediaLibrary(id = "lib-${cfg.id}", title = "Movies", sourceId = cfg.id))
        }

        val results = listOf(async { repo.unlockPrivateSource(target) }, async { repo.unlockPrivateSource(target) })
        val first = results[0].await()
        val second = results[1].await()
        assertEquals(true, first?.ok)
        assertEquals(true, second?.ok)
        assertEquals(1, calls.get())
        assertEquals(true, repo.connections["H"]?.ok)
        assertTrue("H" in repo.unlockedPrivateIds)
        assertEquals(1, repo.libraries.count { it.id == "lib-H" })

        // Already unlocked and connected: reuse without a second mount attempt.
        repo.mountHandler = { throw AssertionError("should not remount unlocked source") }
        val cached = repo.unlockPrivateSource(target)
        assertEquals(true, cached?.ok)
        assertEquals(1, calls.get())
    }

    @Test
    fun unlockPrivateSourceFailureDoesNotMarkUnlocked() = runBlocking {
        val repo = MountFakeRepo(context)
        val target = cfg("H")
        repo.mountHandler = { cfg ->
            SourceConnection(cfg.id, cfg.name, cfg.kind, ok = false, error = "401 Unauthorized") to emptyList()
        }
        val result = repo.unlockPrivateSource(target)
        assertNotNull(result)
        assertFalse(result!!.ok)
        assertFalse("H" in repo.unlockedPrivateIds)
        assertEquals("401 Unauthorized", repo.connections["H"]?.error)
    }

    @Test
    fun detailVersionsAndItemSourcesFilterPrivateUnlessSessionMatches() = runBlocking {
        val repo = MountFakeRepo(context)
        repo.replaceSources(listOf(cfg("N"), cfg("H"), cfg("P")))
        repo.privacyStore.save("H", PrivacySourceRecord.passwordless())
        repo.privacyStore.save("P", PrivacySourceRecord.passwordProtected("pw", iterations = 1_000))
        repo.reloadPrivacyRecords()

        val rows = listOf(
            ItemSource(itemId = "N:1", sourceId = "N", sourceName = "N"),
            ItemSource(itemId = "H:1", sourceId = "H", sourceName = "H"),
            ItemSource(itemId = "P:1", sourceId = "P", sourceName = "P"),
        )
        repo.versionRows = rows
        repo.itemSourceRows = rows

        assertEquals(listOf("N:1"), repo.detailVersions("N:1", currentOnly = false).map { it.itemId })
        assertEquals(listOf("N:1"), repo.detailVersions("N:1", currentOnly = true).map { it.itemId })
        assertEquals(listOf("N:1"), repo.itemSources("H:1").map { it.itemId })

        assertEquals(
            listOf("N:1", "H:1"),
            repo.detailVersions("H:1", currentOnly = false, privateSessionSourceId = "H").map { it.itemId },
        )
        assertEquals(
            listOf("N:1", "H:1"),
            repo.itemSources("H:1", privateSessionSourceId = "H").map { it.itemId },
        )
        // Session source H cannot authorize viewing versions on another source's detail.
        assertEquals(
            listOf("N:1"),
            repo.detailVersions("N:9", currentOnly = false, privateSessionSourceId = "H").map { it.itemId },
        )
    }

    @Test
    fun reorderVisibleSourcesPersistsMergedOrder() {
        val repo = DvRepository(context)
        repo.replaceSources(listOf(cfg("A"), cfg("B"), cfg("C"), cfg("D")))
        repo.privacyStore.save("A", PrivacySourceRecord.passwordless())
        repo.privacyStore.save("C", PrivacySourceRecord.passwordless())
        repo.reloadPrivacyRecords()

        repo.reorderVisibleSources(listOf("D", "B"))
        assertEquals(listOf("A", "D", "C", "B"), repo.configs.map { it.id })
        assertEquals(
            listOf("A", "D", "C", "B"),
            com.dvplayer.core.config.SourceStore(context).load().map { it.id },
        )

        repo.reorderVisibleSources(listOf("B", "ghost"))
        assertEquals(listOf("A", "D", "C", "B"), repo.configs.map { it.id })
    }

    @Test
    fun homeFeedAndConnectedCountExcludePrivateEvenWhenMounted() = runBlocking {
        val repo = MountFakeRepo(context)
        repo.replaceSources(listOf(cfg("N"), cfg("H")))
        repo.privacyStore.save("H", PrivacySourceRecord.passwordless())
        repo.reloadPrivacyRecords()
        repo.connections["N"] = SourceConnection("N", "N", "emby", ok = true)
        repo.connections["H"] = SourceConnection("H", "H", "emby", ok = true)
        repo.libraryMap = mapOf(
            "N" to listOf(MediaLibrary("libN", "Movies", "N")),
            "H" to listOf(MediaLibrary("libH", "Private", "H")),
        )
        repo.itemPages = mapOf(
            "libN" to Page(items = listOf(MediaItem("N:i", "Normal Movie", "movie", "N", posterPath = null, backdropPath = null))),
            "libH" to Page(items = listOf(MediaItem("H:i", "Secret Movie", "movie", "H", posterPath = null, backdropPath = null))),
        )
        repo.recordList = listOf(
            PlayRecord("H:i", "Secret Movie", "H", positionSeconds = 50, durationSeconds = 100, lastPlayed = 20),
            PlayRecord("N:i", "Normal Movie", "N", positionSeconds = 50, durationSeconds = 100, lastPlayed = 10),
        )
        assertEquals(1, repo.connectedCount())

        val feed = HomeFeed(repo, activeSource = { "H" })
        feed.load()
        val allCards = feed.rows.flatMap { it.cards }
        assertTrue(allCards.isNotEmpty())
        assertTrue(allCards.none { it.sourceId == "H" })
        assertTrue(allCards.none { it.title.contains("Secret") })
    }

    @Test
    fun discoverMatchPicksNormalCandidateAndSkipsPrivateOnlyHit() = runBlocking {
        val repo = MountFakeRepo(context)
        repo.replaceSources(listOf(cfg("N"), cfg("H")))
        repo.privacyStore.save("H", PrivacySourceRecord.passwordless())
        repo.reloadPrivacyRecords()
        val store = DiscoverStore(context, repo)
        val wanted = DiscoverItem(id = "d1", title = "Same Movie", kind = DiscoverKind.Movie, source = "test", year = "2024")

        repo.searchResult = SearchResult(
            items = listOf(
                MediaItem(id = "H:m", title = "Same Movie", kind = "movie", sourceId = "H", year = 2024),
                MediaItem(id = "N:m", title = "Same Movie", kind = "movie", sourceId = "N", year = 2024),
            ),
        )
        val hit = store.matchOne(wanted)
        assertEquals("N:m", hit?.first)

        repo.searchResult = SearchResult(
            items = listOf(MediaItem(id = "H:m", title = "Same Movie", kind = "movie", sourceId = "H", year = 2024)),
        )
        assertNull(store.matchOne(wanted))
    }

    private class FailingUpdateSyncRepo(context: Context) : DvRepository(context) {
        var failSync = false
        override fun persistSourceSync(config: SourceConfig, coverOptions: LibraryCollageOptions?): Boolean =
            if (failSync) false else super.persistSourceSync(config, coverOptions)
    }

    @Test
    fun updatePrivateSourceConfigKeepsPasswordRecordAndDoesNotReconnectLockedSource() = runBlocking {
        val repo = MountFakeRepo(context)
        val source = cfg("H", kind = "custom")
        repo.addSource(source)
        val record = PrivacySourceRecord.passwordProtected("secret-pw", iterations = 1_000)
        assertTrue(repo.privacyStore.save("H", record))
        repo.reloadPrivacyRecords()

        val updated = source.copy(name = "Renamed", base = "asset-2")
        val result = repo.updatePrivateSourceConfig(updated)

        assertTrue(result.isSuccess)
        assertEquals("Renamed", repo.configs.first { it.id == "H" }.name)
        assertEquals("asset-2", repo.configs.first { it.id == "H" }.base)
        assertEquals(record, repo.privacyStore.get("H"))
        assertTrue(repo.isPrivateSource("H"))
        assertTrue(repo.normalConfigs.isEmpty())
        assertEquals(listOf("H"), repo.liveHiddenConfigs.map { it.id })
        assertTrue("locked private source must not reconnect into main hub", repo.reconnectCalls.isEmpty())
    }

    @Test
    fun updatePrivateSourceConfigKeepsPasswordlessRecord() = runBlocking {
        val repo = MountFakeRepo(context)
        val source = cfg("P")
        repo.addSource(source)
        assertTrue(repo.privacyStore.save("P", PrivacySourceRecord.passwordless()))
        repo.reloadPrivacyRecords()

        val result = repo.updatePrivateSourceConfig(source.copy(name = "FreeEntry"))

        assertTrue(result.isSuccess)
        val record = repo.privacyStore.get("P")
        assertNotNull(record)
        assertFalse(record!!.hasPassword)
        assertTrue(record.canEnterWithoutPassword)
        assertEquals("FreeEntry", repo.configs.first { it.id == "P" }.name)
    }

    @Test
    fun updatePrivateSourceConfigReconnectsUnlockedSource() = runBlocking {
        val repo = MountFakeRepo(context)
        val source = cfg("U")
        repo.addSource(source)
        val record = PrivacySourceRecord.passwordProtected("pw", iterations = 1_000)
        assertTrue(repo.privacyStore.save("U", record))
        repo.reloadPrivacyRecords()
        assertNotNull(repo.unlockPrivateSource(source))
        assertTrue("U" in repo.unlockedPrivateIds)

        val result = repo.updatePrivateSourceConfig(source.copy(base = "http://127.0.0.1:9001"))

        assertTrue(result.isSuccess)
        assertEquals(listOf("U"), repo.reconnectCalls)
        assertEquals("http://127.0.0.1:9001", repo.configs.first { it.id == "U" }.base)
        assertEquals(record, repo.privacyStore.get("U"))
        assertTrue(repo.isPrivateSource("U"))
    }

    @Test
    fun updatePrivateSourceConfigRollsBackOnWriteFailure() = runBlocking {
        val repo = FailingUpdateSyncRepo(context)
        val source = cfg("F")
        repo.addSource(source)
        val record = PrivacySourceRecord.passwordProtected("pw", iterations = 1_000)
        assertTrue(repo.privacyStore.save("F", record))
        repo.reloadPrivacyRecords()
        repo.failSync = true

        val result = repo.updatePrivateSourceConfig(source.copy(name = "Broken", base = "http://127.0.0.1:9999"))

        assertTrue(result.isFailure)
        assertEquals("Server-F", repo.configs.first { it.id == "F" }.name)
        assertEquals("http://127.0.0.1:8096", repo.configs.first { it.id == "F" }.base)
        assertEquals(source.name, com.dvplayer.core.config.SourceStore(context).load().first { it.id == "F" }.name)
        assertEquals(record, repo.privacyStore.get("F"))
        assertTrue(repo.isPrivateSource("F"))
    }
}
