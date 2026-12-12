package com.example.mediacenter.ui.player

import com.example.mediacenter.data.ContentCategory
import com.example.mediacenter.data.MediaRepositoryApi
import com.example.mediacenter.data.PlaybackOption
import com.example.mediacenter.data.PlaybackPages
import com.example.mediacenter.data.PlaybackResult
import com.example.mediacenter.data.ProviderInfo
import com.example.mediacenter.data.QualityOption
import com.example.mediacenter.data.SearchResponse
import com.example.mediacenter.data.VideoCollectionInfo
import com.example.mediacenter.data.VideoCollectionResponse
import com.example.mediacenter.data.VideoSummary
import com.example.mediacenter.data.VideosResponse
import com.example.mediacenter.data.PlaybackPrefetcher
import com.example.mediacenter.testutil.MainDispatcherRule
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PlayerViewModelTest {
    @get:Rule
    val mainDispatcher = MainDispatcherRule()

    @Before
    fun setUp() {
        // 预取器是进程级单例:上一条用例解析过的视频会被下一条命中,导致
        // "同一 VM 解析了几次"的断言失真。每个用例前清空。
        PlaybackPrefetcher.clearForTest()
    }

    private class FakeRepository(
        private val playback: PlaybackResult,
        private val collection: VideoCollectionResponse = VideoCollectionResponse(),
    ) : MediaRepositoryApi {
        override var currentProvider: String = "bilibili"
        val resolvedIds = mutableListOf<String>()
        val resolvedQns = mutableListOf<Int?>()

        override fun setProvider(provider: String) { currentProvider = provider }
        override suspend fun providers(): List<ProviderInfo> = emptyList()
        override suspend fun refreshCredentials() = Unit
        override suspend fun categories(): List<ContentCategory> = emptyList()
        override suspend fun catalogPage(
            categoryId: String, page: Int, pageSize: Int, minDurationSeconds: Long?, maxDurationSeconds: Long?,
        ): VideosResponse = VideosResponse()

        // 模拟服务端:合集队列里当前集的下标随请求的 videoId 变化。
        override suspend fun collectionFor(videoId: String): VideoCollectionResponse {
            val items = collection.items.orEmpty()
            return collection.copy(currentIndex = items.indexOfFirst { it.id == videoId })
        }

        override suspend fun search(query: String, page: Int, pageSize: Int): SearchResponse = SearchResponse()
        override suspend fun youtubeSearch(query: String): SearchResponse = SearchResponse()

    override suspend fun bilibiliSearch(query: String, page: Int): SearchResponse = SearchResponse()
        override suspend fun resolvePlayback(videoId: String, qn: Int?): PlaybackResult {
            resolvedIds += videoId
            resolvedQns += qn
            return playback
        }
    }

    private fun playback(currentPage: Int, totalPages: Int): PlaybackResult = PlaybackResult(
        options = listOf(
            PlaybackOption(id = "opt", kind = "vod", label = "1080P", url = "https://x/v", qn = 1080),
        ),
        pages = PlaybackPages(currentPage = currentPage, totalPages = totalPages, pageDurations = List(totalPages) { 60 }),
        availableQualities = listOf(
            QualityOption(qn = 1080, label = "1080P"),
            QualityOption(qn = 720, label = "720P"),
            QualityOption(qn = 480, label = "480P"),
        ),
    )

    /** YouTube 风格的多档结果(服务端按清晰度降序返回,首档是最高档)。 */
    private fun multiQualityPlayback(): PlaybackResult {
        val qns = listOf(2160, 1080, 720, 480)
        return PlaybackResult(
            options = qns.map { qn ->
                PlaybackOption(id = "q$qn", kind = "vod", label = "${qn}P", url = "https://x/$qn", qn = qn)
            },
            availableQualities = qns.map { QualityOption(qn = it, label = "${it}P") },
        )
    }

    /** 带码率的多档结果(YouTube 风格,码率取常见值:2160≈16000、1080≈4500、720≈2600、480≈1300、360≈800)。 */
    private fun multiQualityPlaybackWithBitrates(): PlaybackResult {
        val bitrates = linkedMapOf(2160 to 16_000, 1080 to 4_500, 720 to 2_600, 480 to 1_300, 360 to 800)
        return PlaybackResult(
            options = bitrates.map { (qn, kbps) ->
                PlaybackOption(
                    id = "q$qn", kind = "vod", label = "${qn}P", url = "https://x/$qn", qn = qn,
                    bitrateKbps = kbps,
                )
            },
            availableQualities = bitrates.keys.map { QualityOption(qn = it, label = "${it}P") },
        )
    }

    private fun collection(vararg ids: String): VideoCollectionResponse = VideoCollectionResponse(
        collection = VideoCollectionInfo(id = "season", title = "合集", total = ids.size),
        currentIndex = 0,
        items = ids.map { VideoSummary(id = it, title = it) },
    )

    @Test
    fun `多P优先于合集，片尾切换到下一页`() = runTest {
        val repo = FakeRepository(playback(0, 2), collection("A", "B"))
        val vm = PlayerViewModel("BV1", repository = repo)
        advanceUntilIdle()
        assertTrue(vm.uiState.value.next is PlaybackNext.Page)

        assertEquals(true, vm.onPlaybackEnded())
        advanceUntilIdle()
        // 第二次解析的是 _p2(第 2 页)。
        assertEquals(listOf("BV1", "BV1_p2"), repo.resolvedIds)
        assertNull(vm.uiState.value.error)
    }

    @Test
    fun `单P片尾无缝切到合集下一集`() = runTest {
        val repo = FakeRepository(playback(0, 0), collection("A", "B"))
        val vm = PlayerViewModel("A", repository = repo)
        advanceUntilIdle()
        assertEquals("A", vm.uiState.value.videoId)
        assertEquals(PlaybackNext.Episode(VideoSummary(id = "B", title = "B")), vm.uiState.value.next)

        assertEquals(true, vm.onPlaybackEnded())
        advanceUntilIdle()

        // 页内无缝切集:同一个 ViewModel 解析下一集,不重建播放页/播放服务。
        assertEquals("B", vm.uiState.value.videoId)
        assertEquals("B", vm.uiState.value.title)
        assertEquals(listOf("A", "B"), repo.resolvedIds)
        assertNull("B 已是最后一集", vm.uiState.value.next)
        assertNull(vm.uiState.value.error)
    }

    @Test
    fun `连续播放失败时降一档清晰度重试`() = runTest {
        val repo = FakeRepository(playback(0, 0))
        val vm = PlayerViewModel("A", repository = repo)
        advanceUntilIdle()

        assertTrue(vm.fallbackToLowerQuality())
        advanceUntilIdle()

        assertEquals(listOf("A", "A"), repo.resolvedIds)
        // 1080P 起播,失败后降一档到 720P 重新解析。
        assertEquals(listOf(null, 720), repo.resolvedQns)
    }

    @Test
    fun `没有更低清晰度时降级返回 false`() = runTest {
        val repo = FakeRepository(
            PlaybackResult(
                options = listOf(
                    PlaybackOption(id = "q480", kind = "vod", label = "480P", url = "https://x/v", qn = 480),
                ),
                availableQualities = listOf(QualityOption(qn = 480, label = "480P")),
            ),
        )
        val vm = PlayerViewModel("A", repository = repo)
        advanceUntilIdle()

        assertFalse(vm.fallbackToLowerQuality())
        advanceUntilIdle()
        assertEquals(listOf("A"), repo.resolvedIds)
    }

    @Test
    fun `自动选档按上限收敛且手动切档不受限`() = runTest {
        val repo = FakeRepository(multiQualityPlayback())
        val vm = PlayerViewModel("A", repository = repo, maxInitialQualityQn = 720)
        advanceUntilIdle()

        // 自动选档:最高档 2160 被收敛到 720。
        assertEquals(720, vm.uiState.value.playbackResult?.options?.firstOrNull()?.qn)

        // 手动切档不受上限约束,且全部档位仍在(供菜单继续切换),无需重新解析。
        vm.selectQuality(2160)
        advanceUntilIdle()
        assertEquals(2160, vm.uiState.value.playbackResult?.options?.firstOrNull()?.qn)
        assertEquals(
            setOf(2160, 1080, 720, 480),
            vm.uiState.value.playbackResult?.options?.mapNotNull { it.qn }?.toSet(),
        )
        assertEquals(listOf("A"), repo.resolvedIds)
    }

    @Test
    fun `未知屏幕高度时不收敛自动选档`() = runTest {
        val repo = FakeRepository(multiQualityPlayback())
        val vm = PlayerViewModel("A", repository = repo)
        advanceUntilIdle()

        assertEquals(2160, vm.uiState.value.playbackResult?.options?.firstOrNull()?.qn)
    }

    @Test
    fun `没有下一页或下一集时不连播`() = runTest {
        val repo = FakeRepository(playback(0, 0))
        val vm = PlayerViewModel("A", repository = repo)
        advanceUntilIdle()
        assertNull(vm.uiState.value.next)
        assertEquals(false, vm.onPlaybackEnded())
    }

    @Test
    fun `播放失败重试强制重新解析而不命中预取缓存`() = runTest {
        val repo = FakeRepository(playback(0, 0))
        val vm = PlayerViewModel("A", repository = repo)
        advanceUntilIdle()
        assertEquals(listOf("A"), repo.resolvedIds)

        // 首次解析结果已回填预取缓存:普通重试直接命中,不再打 repository。
        vm.resolvePlayback()
        advanceUntilIdle()
        assertEquals(listOf("A"), repo.resolvedIds)

        // 播放错误后的重试必须绕过 5 分钟预取缓存:缓存里是同一批失效直链,
        // 不重新解析会让「重试」变成死循环。
        vm.resolvePlayback(forceRefresh = true)
        advanceUntilIdle()
        assertEquals(listOf("A", "A"), repo.resolvedIds)
    }

    @Test
    fun `详情页选定的清晰度作为起播档位且不受自动上限收敛`() = runTest {
        val repo = FakeRepository(multiQualityPlayback())
        val vm = PlayerViewModel(
            "A",
            repository = repo,
            maxInitialQualityQn = 720,
            initialQualityQn = 1080,
        )
        advanceUntilIdle()

        // 手动选档:首解析就按 1080P 请求,不再被自动选档上限(720)收敛。
        assertEquals(listOf(1080), repo.resolvedQns)
        assertEquals(1080, vm.uiState.value.playbackResult?.options?.firstOrNull()?.qn)
    }

    @Test
    fun `起播自适应按上次估计选档且不越自动上限`() = runTest {
        val slowRepo = FakeRepository(multiQualityPlaybackWithBitrates())
        val slowVm = PlayerViewModel(
            "A", repository = slowRepo, maxInitialQualityQn = 720,
            initialBandwidthEstimateKbps = 3_000,
        )
        advanceUntilIdle()

        // 3Mbps:720P 需要 3380 不够,起播 480P;全部档位保留供菜单切换。
        assertEquals(480, slowVm.uiState.value.playbackResult?.options?.firstOrNull()?.qn)
        assertEquals(
            setOf(2160, 1080, 720, 480, 360),
            slowVm.uiState.value.playbackResult?.options?.mapNotNull { it.qn }?.toSet(),
        )

        val fastRepo = FakeRepository(multiQualityPlaybackWithBitrates())
        val fastVm = PlayerViewModel(
            "B", repository = fastRepo, maxInitialQualityQn = 720,
            initialBandwidthEstimateKbps = 10_000,
        )
        advanceUntilIdle()

        // 10Mbps 足够但不越自动选档上限:720P 起播(不直接 1080P)。
        assertEquals(720, fastVm.uiState.value.playbackResult?.options?.firstOrNull()?.qn)
    }

    @Test
    fun `自动升档逐档且受冷却与缓冲门槛约束`() = runTest {
        var nowMs = 100_000L
        val repo = FakeRepository(multiQualityPlaybackWithBitrates())
        val vm = PlayerViewModel(
            "A", repository = repo, maxInitialQualityQn = 720,
            initialBandwidthEstimateKbps = 3_000,
            elapsedRealtimeMs = { nowMs },
        )
        advanceUntilIdle()
        assertEquals(480, vm.uiState.value.playbackResult?.options?.firstOrNull()?.qn)

        // 缓冲不足 4s:不升档(浅缓冲下切档转圈最容易被看到)。
        vm.onBandwidthSample(sampleKbps = 20_000, bufferedMs = 1_000, canSwitch = true)
        assertEquals(480, vm.uiState.value.playbackResult?.options?.firstOrNull()?.qn)

        // 缓冲足够:逐档升到 720P(不一步到顶)。
        vm.onBandwidthSample(sampleKbps = 20_000, bufferedMs = 10_000, canSwitch = true)
        assertEquals(720, vm.uiState.value.playbackResult?.options?.firstOrNull()?.qn)

        // 冷却内(20s)不再动作:保持 720P,不会立刻继续升到 1080P。
        vm.onBandwidthSample(sampleKbps = 20_000, bufferedMs = 10_000, canSwitch = true)
        assertEquals(720, vm.uiState.value.playbackResult?.options?.firstOrNull()?.qn)

        // 冷却过后再次采样:再升一档到 1080P;全程本地换源,不重新解析。
        nowMs += 21_000
        vm.onBandwidthSample(sampleKbps = 20_000, bufferedMs = 10_000, canSwitch = true)
        assertEquals(1080, vm.uiState.value.playbackResult?.options?.firstOrNull()?.qn)
        assertEquals(listOf("A"), repo.resolvedIds)
    }

    @Test
    fun `手动选档后暂停自动升降档`() = runTest {
        var nowMs = 100_000L
        val repo = FakeRepository(multiQualityPlaybackWithBitrates())
        val vm = PlayerViewModel(
            "A", repository = repo, maxInitialQualityQn = 720,
            initialBandwidthEstimateKbps = 3_000,
            elapsedRealtimeMs = { nowMs },
        )
        advanceUntilIdle()
        assertEquals(480, vm.uiState.value.playbackResult?.options?.firstOrNull()?.qn)

        // 手动选 720P(本地换源)。
        vm.selectQuality(720)
        assertEquals(720, vm.uiState.value.playbackResult?.options?.firstOrNull()?.qn)

        // 之后即使带宽充足且缓冲足够,也不再自动改档。
        nowMs += 30_000
        vm.onBandwidthSample(sampleKbps = 20_000, bufferedMs = 10_000, canSwitch = true)
        advanceUntilIdle()
        assertEquals(720, vm.uiState.value.playbackResult?.options?.firstOrNull()?.qn)
    }

    @Test
    fun `详情页手动选档带入后不自动调档`() = runTest {
        val repo = FakeRepository(multiQualityPlaybackWithBitrates())
        val vm = PlayerViewModel(
            "A", repository = repo, maxInitialQualityQn = 720,
            initialQualityQn = 720,
            initialBandwidthEstimateKbps = 3_000,
            elapsedRealtimeMs = { 100_000L },
        )
        advanceUntilIdle()

        // 手动档优先,不被慢网估计改成 480P;采样充足也不自动升到 1080P。
        assertEquals(720, vm.uiState.value.playbackResult?.options?.firstOrNull()?.qn)
        vm.onBandwidthSample(sampleKbps = 20_000, bufferedMs = 10_000, canSwitch = true)
        assertEquals(720, vm.uiState.value.playbackResult?.options?.firstOrNull()?.qn)
    }

    @Test
    fun `播放失败降档后仍可自动升档`() = runTest {
        var nowMs = 100_000L
        val repo = FakeRepository(multiQualityPlaybackWithBitrates())
        val vm = PlayerViewModel(
            "A", repository = repo, maxInitialQualityQn = 720,
            initialBandwidthEstimateKbps = 10_000,
            elapsedRealtimeMs = { nowMs },
        )
        advanceUntilIdle()
        assertEquals(720, vm.uiState.value.playbackResult?.options?.firstOrNull()?.qn)

        assertTrue(vm.fallbackToLowerQuality())
        advanceUntilIdle()

        // 系统降档一档到 480P 且强制重新解析(与原有失败恢复行为一致)。
        assertEquals(480, vm.uiState.value.playbackResult?.options?.firstOrNull()?.qn)
        assertEquals(listOf(null, 480), repo.resolvedQns)

        // 系统降档不算手动选档:冷却过后带宽充足仍能自动升回 720P。
        nowMs += 21_000
        vm.onBandwidthSample(sampleKbps = 20_000, bufferedMs = 10_000, canSwitch = true)
        assertEquals(720, vm.uiState.value.playbackResult?.options?.firstOrNull()?.qn)
    }

    @Test
    fun `带宽持续不足时自动降一档`() = runTest {
        var nowMs = 100_000L
        val repo = FakeRepository(multiQualityPlaybackWithBitrates())
        val vm = PlayerViewModel(
            "A", repository = repo,
            initialBandwidthEstimateKbps = 10_000,
            elapsedRealtimeMs = { nowMs },
        )
        advanceUntilIdle()

        // 无自动选档上限时,10Mbps 起播 1080P(2160 需要 20800 不够)。
        assertEquals(1080, vm.uiState.value.playbackResult?.options?.firstOrNull()?.qn)

        // 样本 1000 连续喂入把 EMA 拉低:10000 → 6400 → 4240 → 2944;
        // 1080P 的降档阈值是码率的 85%(3825),第三次采样后跌破 → 自动降到 720P。
        repeat(3) {
            nowMs += 21_000
            vm.onBandwidthSample(sampleKbps = 1_000, bufferedMs = 10_000, canSwitch = true)
        }
        assertEquals(720, vm.uiState.value.playbackResult?.options?.firstOrNull()?.qn)
    }
}