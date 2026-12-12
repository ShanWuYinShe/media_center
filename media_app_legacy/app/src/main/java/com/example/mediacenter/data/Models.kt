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

// /providers/{provider}/bootstrap 的响应:首页启动一次拿到 providers 与分类,
// 老盒子网络慢,聚合请求把首屏串行 RTT 从 2 次降到 1 次。
@Serializable
data class ProviderBootstrapResponse(
    val provider: String? = null,
    val providers: List<ProviderInfo>? = null,
    val categories: List<ContentCategory>? = null,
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

@Serializable
data class VideoSummary(
    val id: String,
    val title: String,
    val description: String? = null,
    // 卡片尺寸缩略图(服务端对 B 站图床下发 ~640px 变体)。
    val thumbnailUrl: String? = null,
    // 详情页大图;旧服务端不返回时回退 thumbnailUrl。
    val thumbnailUrlLarge: String? = null,
    val durationSeconds: Long? = null,
)

@Serializable
data class VideosResponse(
    val category: ContentCategory? = null,
    val page: Int = 1,
    val pageSize: Int = 20,
    val total: Int = 0,
    val items: List<VideoSummary>? = null,
)

// SearchResponse 是 Repository 兼容包装:新 server API 没有 search endpoint,
// Repository 用 categoryVideos 构造兼容结构,让 ViewModel 的分页逻辑不改。
@Serializable
data class SearchResponse(
    val query: String = "",
    val page: Int = 1,
    val pageSize: Int = 20,
    val total: Int = 0,
    val items: List<VideoSummary> = emptyList(),
)

// VideoDetails 是 VideoSummary 的 UI 扩展:加上播放选项(BilibiliApi 解析后填入)。
// 不再从 server 拿——server 只提供目录数据,播放地址由 App 端按 provider 自己解析。
@Serializable
data class VideoDetails(
    val id: String,
    val title: String,
    val description: String? = null,
    val thumbnailUrl: String? = null,
    // 详情页大图;为空时 UI 回退 thumbnailUrl。
    val thumbnailUrlLarge: String? = null,
    val durationSeconds: Long? = null,
    val playbackOptions: List<PlaybackOption> = emptyList(),
)

// 合集(如 B 站 ugc_season)元信息;total 是已审核剧集数量。与新版 media_app 同字段。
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

@Serializable
data class PlaybackOption(
    val id: String,
    val kind: String,
    val label: String,
    val url: String,
    // 多段 durl(B 站个别老视频):按顺序拼接播放;单段时为 null。与新版同字段。
    val segments: List<String>? = null,
    val audioUrl: String? = null,
    // 音视频分离时音轨的容器类型(audio/mp4、audio/webm);字段名与新版/服务端一致,
    // 服务端 youtube 解析下发,播放建源时用于音频 MediaItem 的 mimeType。
    val audioMimeType: String? = null,
    val mimeType: String? = null,
    val headers: Map<String, String> = emptyMap(),
    val qn: Int = 0,
    // 该档播放需要的总码率(Kbit/s,服务端 youtube resolve 下发;B 站等未提供时为 0)。
    // 0 表示「码率未知」,自适应起播/升档会跳过该档,不据此猜测。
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

// PlaybackResult 是解析播放地址的完整结果:播放选项列表 + 多P信息 + 可用清晰度。
data class PlaybackResult(
    val options: List<PlaybackOption>,
    val pages: PlaybackPages = PlaybackPages(),
    // 该视频全部可用清晰度(播放页清晰度切换弹窗用)。由 playurl 接口的
    // accept_quality/accept_description 得到,与 options 的当前单条 durl 无关;
    // 切换清晰度必须按新 qn 重新解析(见 BilibiliApi.buildPlaybackOptions 注释)。
    val availableQualities: List<PlaybackQuality> = emptyList(),
)

// 一个可选清晰度:qn 为 B 站 playurl 的清晰度编码,label 为显示文本(如 "1080P")。
// youtube provider 时由 server 随解析结果返回(qn 为视频高度),故需可序列化。
@Serializable
data class PlaybackQuality(
    val qn: Int,
    val label: String,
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
