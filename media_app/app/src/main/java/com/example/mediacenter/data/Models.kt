package com.example.mediacenter.data

import kotlinx.serialization.Serializable

@Serializable
data class ProviderInfo(
    val id: String,
    val name: String? = null,
)

@Serializable
data class ProvidersResponse(
    val items: List<ProviderInfo>? = null,
)

@Serializable
data class ProviderCredential(
    val provider: String,
    val fields: Map<String, String>? = null,
)

@Serializable
data class CredentialsResponse(
    val credentials: List<ProviderCredential>? = null,
)

@Serializable
data class ContentCategory(
    val id: String,
    val title: String,
    val description: String? = null,
)

@Serializable
data class CategoriesResponse(
    val items: List<ContentCategory>? = null,
)

// /providers/{provider}/bootstrap 的响应:首页启动一次拿到 providers 与当前
// provider 的分类,省掉冷启动串行两次 RTT。
@Serializable
data class ProviderBootstrapResponse(
    val provider: String? = null,
    val providers: List<ProviderInfo>? = null,
    val categories: List<ContentCategory>? = null,
)

@Serializable
data class VideoSummary(
    val id: String,
    val title: String,
    val description: String? = null,
    // 卡片尺寸缩略图(服务端对 B 站图床下发 ~640px 变体,弱网首屏带宽关键)。
    val thumbnailUrl: String? = null,
    // 详情页大图;旧服务端不返回时回退 thumbnailUrl。
    val thumbnailUrlLarge: String? = null,
    val durationSeconds: Long? = null,
    // 发布年份(目录数据才有;youtube 实时搜索可能为空)。
    val year: String? = null,
)

@Serializable
data class VideosResponse(
    val category: ContentCategory? = null,
    val page: Int = 1,
    val pageSize: Int = 20,
    val total: Int = 0,
    val items: List<VideoSummary>? = null,
)

// /api/search 的响应:在 approved 目录中按关键词搜索(服务端排序与去重)。
// YouTube 实时搜索(/api/providers/youtube/search)复用本结构;
// nextPageToken 仅 youtube 端点返回(TV 搜索每键即时出结果,当前未消费)。
@Serializable
data class SearchResponse(
    val query: String = "",
    val total: Int = 0,
    val items: List<VideoSummary>? = null,
    val nextPageToken: String? = null,
)

// 合集(如 B 站 ugc_season)元信息;total 是已审核剧集数量。
@Serializable
data class VideoCollectionInfo(
    val id: String,
    val title: String = "",
    val total: Int = 0,
)

// /providers/{provider}/videos/{id}/collection 的响应:
// items 只含已审核剧集,currentIndex 是当前视频在 items 中的下标(-1=不在队列)。
@Serializable
data class VideoCollectionResponse(
    val collection: VideoCollectionInfo? = null,
    val currentIndex: Int = -1,
    val items: List<VideoSummary>? = null,
)

// PlaybackOption 表示一条真实可播放的流(BilibiliApi 按指定 qn 解析后产出;
// YouTube 由 server 解析后一次返回全部清晰度档位,见 YouTubeApi)。
// 每个选项的 url 都是对应 qn 的实际流地址;B 站切清晰度需按新 qn 重新解析,
// YouTube 则直接在 options 内本地换源。
@Serializable
data class PlaybackOption(
    val id: String,
    val kind: String,
    val label: String,
    val url: String,
    // 多段 durl(B 站个别老视频):按顺序拼接播放;单段时为 null。
    val segments: List<String>? = null,
    val audioUrl: String? = null,
    // 音视频分离时音轨的容器类型(audio/mp4、audio/webm);直链常无扩展名,
    // 显式声明可让 ExoPlayer 直接选对提取器。
    val audioMimeType: String? = null,
    val mimeType: String? = null,
    val headers: Map<String, String> = emptyMap(),
    val qn: Int = 0,
    // 该档播放需要的总码率(Kbit/s,服务端 youtube resolve 下发;B 站等未提供时为 0)。
    // 0 表示「码率未知」,自适应起播/自动升降档会跳过该档,不据此猜测;带默认值
    // 保证旧服务端响应缺少该字段时向后兼容。
    val bitrateKbps: Int = 0,
)

// PlaybackPages 记录视频的多P信息:当前播放第几页、总共几页、所有分页的 cid 和时长。
data class PlaybackPages(
    val currentPage: Int = 0,
    val totalPages: Int = 0,
    val pageCids: List<Long> = emptyList(),
    val pageTitles: List<String> = emptyList(),
    val pageDurations: List<Long> = emptyList(),
) {
    val currentPageDurationSeconds: Long? get() = pageDurations.getOrNull(currentPage)
}

// 视频可切换的清晰度列表(标签 + qn 编码),由 playurl 响应的 accept_quality 派生
// (bilibili);youtube 时 qn 为视频高度、由 server 随解析结果一并返回。
@Serializable
data class QualityOption(
    val qn: Int,
    val label: String,
)

// PlaybackResult 是解析播放地址的完整结果:当前清晰度的真实流 + 多P信息 + 可切换清晰度列表。
data class PlaybackResult(
    val options: List<PlaybackOption>,
    val pages: PlaybackPages = PlaybackPages(),
    val availableQualities: List<QualityOption> = emptyList(),
)

@Serializable
data class AppUpdateInfo(
    val versionCode: Int,
    val versionName: String,
    val apkUrl: String,
    val sizeBytes: Long,
    val sha256: String,
    val releaseNotes: String? = null,
    val publishedAt: String? = null,
)
