package com.example.mediacenter.data

import com.example.mediacenter.log.AppLog
import com.example.mediacenter.net.AppHttpClient
import com.example.mediacenter.ui.config.BiliCdnHeaders
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class BilibiliApiException(message: String) : Exception(message)
/** B 站 HTTP 非 2xx 的用户可读原因:原始 body 只进日志,不直接展示。 */
private fun friendlyBilibiliHttpMessage(statusCode: Int): String = when (statusCode) {
    403, 412 -> "B 站暂时限制访问，请稍后重试"
    404 -> "视频不存在或已下架"
    429 -> "请求过于频繁，请稍后重试"
    in 500..599 -> "B 站服务暂不可用，请稍后重试"
    else -> "B 站请求失败（HTTP $statusCode），请稍后重试"
}


/**
 * B 站官方 API 客户端:让 App 端拿到 catalog 的 bvid 后**自己**解析播放地址,
 * 避免 server 端做上游调用(限流 / 带宽压力 / 重复签名)。
 *
 * **调用链**:
 *  1. `/x/web-interface/nav` 拿 WBI 签名密钥(`imgKey` + `subKey`),本地缓存 10 分钟
 *  2. `/x/web-interface/wbi/view` 拿 cid(分 P 标识)
 *  3. `/x/player/wbi/playurl` 用 cid + bvid 拿 durl(真实播放直链)
 *
 * 第 1、2、3 步均需 WBI 签名(见 [signWbiParams])。
 * 配置了 provider 凭证(如 SESSDATA)时,自动注入 Cookie 以获取会员高分辨率;
 * 未配置时降级为免费 1080P。
 */
class BilibiliApi(
    // 客户端按需构建:newBuilder() 会等待后台 TLS 初始化,构造本类必须廉价(主线程也会构造),
    // 首次访问 effectiveClient 发生在 withContext(IO) 的请求路径上。
    private val client: OkHttpClient? = null,
    private val json: Json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    },
) {
    private val effectiveClient: OkHttpClient by lazy {
        client ?: AppHttpClient.newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()
    }
    private val keysMutex = Mutex()
    @Volatile private var imgKey: String = ""
    @Volatile private var subKey: String = ""
    @Volatile private var keyExpiryMillis: Long = 0L
    // Provider 凭证(由 MediaRepository 从 server 拉取后注入)。
    // 非空时自动附加 Cookie header 并请求更高清晰度。
    @Volatile private var cookieFields: Map<String, String> = emptyMap()

    fun updateCredentials(fields: Map<String, String>) {
        cookieFields = fields
        if (fields.isNotEmpty()) {
            AppLog.i("Bili", "credentials updated: ${fields.size} field(s)")
        }
    }

    /**
     * 解析某 bvid 的可播放直链。返回(播放选项, 多P信息)。
     * 多P信息包含总页数和各页 cid,供 playNext/playPrevious 切换分页用。
     */
    /**
     * 解析某 bvid 的可播放直链。返回(播放选项, 多P信息)。
     * id 支持 "bvid_pN" 格式(多P分条目录),自动提取页码。
     */
    suspend fun resolvePlayback(id: String): PlaybackResult = resolvePlayback(id, preferredQuality())

    suspend fun resolvePlayback(id: String, qn: Int): PlaybackResult = withContext(Dispatchers.IO) {
        val (bvid, pageIndex) = parsePageId(id)
        val viewPayload = fetchView(bvid)
        val pages = viewPayload.data?.pages ?: emptyList()
        val allCids = if (pages.isNotEmpty()) pages.map { it.cid }
            else listOf(viewPayload.data?.cid ?: throw BilibiliApiException("无 cid"))
        val totalPages = allCids.size
        // 目录里的 bvid_pN 可能过期(视频被删页):越界时报错,不静默播放第 1 页
        // (与 media_app 变体行为一致,避免 UI 显示页码与实际播放内容不符)。
        if (pageIndex !in allCids.indices) {
            throw BilibiliApiException("页面越界:共 $totalPages 页,请求第 ${pageIndex + 1} 页")
        }
        val targetCid = allCids[pageIndex]
        val pageTitles = pages.map { it.part }
        if (totalPages > 1) {
            AppLog.i("Bili", "multi-page video: $bvid has $totalPages pages, requesting cid=$targetCid (page=$pageIndex) quality=$qn")
        }
        val payload = fetchPlayUrl(bvid, targetCid, quality = qn)
        if (payload.code != 0) {
            AppLog.w("Bili", "playurl failed: code=${payload.code} bvid=$bvid cid=$targetCid")
            throw BilibiliApiException(biliCodeMessage(payload.code))
        }

        val options = buildPlaybackOptions(bvid, pageIndex, payload)
        if (options.isEmpty()) throw BilibiliApiException("B 站未返回播放流(可能触发风控)")
        // 多段日志放调用方(与新版一致):纯解析函数被 JVM 单测直接调用,不应依赖 android.util.Log。
        options.firstOrNull()?.segments?.takeIf { it.size > 1 }?.let { segments ->
            AppLog.i("Bili", "multi-segment durl (${segments.size} segments), will concatenate: $bvid")
        }

        val pageDurations = if (pages.isNotEmpty()) pages.map { it.duration } else emptyList()
        PlaybackResult(
            options,
            PlaybackPages(
                currentPage = pageIndex,
                totalPages = totalPages,
                pageCids = allCids,
                pageTitles = pageTitles,
                pageDurations = pageDurations,
            ),
            buildAvailableQualities(payload.data),
        )
    }

    /**
     * 解析某 bvid 指定分页的播放地址。id 支持 "bvid_pN" 格式。
     */
    suspend fun resolvePagePlayback(id: String, pageIndex: Int): List<PlaybackOption> = withContext(Dispatchers.IO) {
        val bvid = parsePageId(id).first
        val viewPayload = fetchView(bvid)
        val pages = viewPayload.data?.pages ?: emptyList()
        val cids = if (pages.isNotEmpty()) pages.map { it.cid }
            else listOf(viewPayload.data?.cid ?: throw BilibiliApiException("无 cid"))
        if (pageIndex < 0 || pageIndex >= cids.size) {
            throw BilibiliApiException("pageIndex $pageIndex out of bounds (${cids.size} pages)")
        }
        val payload = fetchPlayUrl(bvid, cids[pageIndex], quality = preferredQuality())
        if (payload.code != 0) {
            AppLog.w("Bili", "playurl failed: code=${payload.code} bvid=$bvid cid=${cids[pageIndex]}")
            throw BilibiliApiException(biliCodeMessage(payload.code))
        }
        val options = buildPlaybackOptions(bvid, pageIndex, payload)
        if (options.isEmpty()) throw BilibiliApiException("B 站未返回播放流(可能触发风控)")
        options
    }

    /**
    * 解析 playurl 响应，构建播放选项。
    *
     * durl 是 B 站针对**所请求 qn** 返回的一条真实可播放流(完整 MP4，已混流音视频),
     * 每个清晰度对应**不同的 durl URL**,不能复用同一条 url。因此这里恒返回**单个选项**,
     * 用所请求 qn 对应的标签标注;accept_quality 列出的其它清晰度需通过 [resolvePagePlayback]
     * 按新 qn 重新解析获取真实流，而不是把同一个 durl 贴上多个 qn 标签(此前实现即如此,
     * 导致「切清晰度」实际播放的始终是同一条流,且每次切换都触发无意义的重新解析)。
     * 例外:个别老视频的 durl 是按时间切片的多段 URL——全段按序保留在
     * [PlaybackOption.segments](与新版 media_app 同口径),播放时用
     * ConcatenatingMediaSource 串联;只播第一段会把后半截视频直接截断。
    */
    // internal 而非 private:与新版一致可被 JVM 单测直接调用(payload 构造不依赖 Android)。
    internal fun buildPlaybackOptions(bvid: String, pageIndex: Int, payload: BiliPlayUrlResponse): List<PlaybackOption> {
        val data = payload.data
        // durl 可能有多段:过滤空 URL 并去重(同一分片偶有重复下发),保序。
        val segmentUrls = data.durl.mapNotNull { it.url.takeIf(String::isNotBlank) }.distinct()
        val firstUrl = segmentUrls.firstOrNull() ?: return emptyList()
        val qn = data.quality
        // 标签优先用 accept_description 中对应 qn 的描述,缺失时回退到 qualityLabel。
        val label = data.acceptDescription.getOrNull(data.acceptQuality.indexOf(qn))
            ?.takeIf { it.isNotBlank() }
            ?: qualityLabel(qn)
        // 本函数是纯逻辑(多段日志在调用方 resolvePlayback 里打),以便 JVM 单测直接调用,不依赖 android.util.Log。
        return listOf(
            PlaybackOption(
                id = "bili-$bvid-p$pageIndex-q$qn",
                kind = "vod",
                label = label,
                url = firstUrl,
                // 单段时为 null(保持旧序列化形态);多段才填充,播放层据此串联。
                segments = segmentUrls.takeIf { it.size > 1 },
                mimeType = "video/mp4",
                headers = BiliCdnHeaders,
                qn = qn,
            ),
        )
    }

    // 可用清晰度列表:accept_quality 与 accept_description 一一对应(顺序通常从高
    // 到低),描述缺失时回退 qualityLabel。播放页清晰度切换弹窗的数据源。
    private fun buildAvailableQualities(data: BiliPlayUrlResponse.PlayUrlData): List<PlaybackQuality> =
        data.acceptQuality.mapIndexedNotNull { index, qn ->
            val label = data.acceptDescription.getOrNull(index)
                ?.takeIf { it.isNotBlank() }
                ?: qualityLabel(qn)
            PlaybackQuality(qn, label)
        }

    // B 站业务错误码 → 用户可读文案(原始 code 与 bvid 由调用方写入日志)。
    private fun biliCodeMessage(code: Int): String = when (code) {
        -404, -403 -> "该视频已下架或暂时不可见"
        else -> "暂时无法获取播放地址，请稍后重试"
    }

    // 调 B 站 view API 拿 bvid/cid/pages。
    private suspend fun fetchView(bvid: String): BiliViewResponse {
        val keys = ensureWbiKeys()
        val signed = signWbiParams(mapOf("bvid" to bvid), keys.first, keys.second)
        val url = buildUrl("https://api.bilibili.com/x/web-interface/wbi/view", signed)
        val payload = getJson<BiliViewResponse>(url)
        if (payload.code != 0 || payload.data == null || payload.data.bvid.isEmpty()) {
            // 技术细节只进日志:详情页会把异常 message 直接展示给电视用户,
            // "view 接口返回 code=-404 找不到 bvid=..." 对用户不可读。
            AppLog.w("Bili", "view failed: code=${payload.code} bvid=$bvid")
            throw BilibiliApiException(biliCodeMessage(payload.code))
        }
        if (payload.data.cid == 0L) {
            throw BilibiliApiException("视频信息不完整，暂时无法播放")
        }
        return payload
    }

    private suspend fun fetchPlayUrl(bvid: String, cid: Long, quality: Int): BiliPlayUrlResponse {
        val keys = ensureWbiKeys()
        val signed = signWbiParams(
            mapOf(
                "bvid" to bvid,
                "cid" to cid.toString(),
                "fnval" to "0",
                "qn" to quality.toString(),
                "fourk" to "1",
            ),
            keys.first,
            keys.second,
        )
        val url = buildUrl("https://api.bilibili.com/x/player/wbi/playurl", signed)
        return getJson<BiliPlayUrlResponse>(url)
    }

    private suspend fun ensureWbiKeys(): Pair<String, String> {
        val now = System.currentTimeMillis()
        if (now < keyExpiryMillis && imgKey.isNotEmpty() && subKey.isNotEmpty()) {
            return imgKey to subKey
        }
        return keysMutex.withLock {
            // double-check:其他并发请求可能已刷新
            if (System.currentTimeMillis() < keyExpiryMillis && imgKey.isNotEmpty() && subKey.isNotEmpty()) {
                return@withLock imgKey to subKey
            }
            val payload = getJson<BiliNavResponse>("https://api.bilibili.com/x/web-interface/nav")
            val newImg = extractKeyFromUrl(payload.data?.wbiImg?.imgUrl ?: "")
            val newSub = extractKeyFromUrl(payload.data?.wbiImg?.subUrl ?: "")
            if (newImg.isEmpty() || newSub.isEmpty()) {
                throw BilibiliApiException("无法从 nav 接口拿到 WBI 密钥(code=${payload.code})")
            }
            imgKey = newImg
            subKey = newSub
            keyExpiryMillis = System.currentTimeMillis() + WBI_KEY_TTL_MILLIS
            AppLog.i("Bili", "refreshed WBI keys (ttl=${WBI_KEY_TTL_MILLIS}ms)")
            newImg to newSub
        }
    }

    private fun extractKeyFromUrl(url: String): String {
        val file = url.substringAfterLast("/")
        return file.substringBeforeLast(".")
    }

    private fun qualityLabel(qn: Int): String = when {
        qn >= 120 -> "4K"
        qn >= 116 -> "1080P60"
        qn >= 112 -> "1080P+"
        qn >= 80 -> "1080P"
        qn >= 64 -> "720P"
        qn >= 32 -> "480P"
        else -> "360P"
    }

    private fun buildUrl(base: String, params: Map<String, String>): String {
        val parsed = HttpUrl.parse(base) ?: throw BilibiliApiException("invalid url: $base")
        val builder = parsed.newBuilder()
        params.forEach { (k, v) -> builder.addQueryParameter(k, v) }
        return builder.build().toString()
    }

    /**
     * 默认清晰度:legacy 只跑在 API19 老盒子上,弱解码/弱网下默认起播最高档
     * (有凭证时 8K、无凭证 1080P)容易先卡缓冲,默认收敛到 720P/480P;
     * 用户仍可在播放页清晰度菜单手动切更高档(按新 qn 重新解析)。
     */
    private fun preferredQuality(): Int =
        if (cookieFields.isNotEmpty()) LOW_END_QUALITY_WITH_COOKIE else LOW_END_QUALITY_NO_COOKIE

    private fun buildCookieHeader(): String {
        if (cookieFields.isEmpty()) return ""
        return cookieFields.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    // 对瞬时网络错误(IOException)做一次退避重试:B 站 API 偶发超时/连接重置,
    // 直接失败会让播放页一次报错;业务错误(BilibiliApiException)与取消不重试。
    private suspend inline fun <reified T> getJson(url: String): T {
        var attempt = 0
        while (true) {
            try {
                return getJsonOnce<T>(url)
            } catch (e: IOException) {
                if (attempt >= MAX_RETRIES) throw e
                AppLog.w("Bili", "GET $url IO error, retry ${attempt + 1}/$MAX_RETRIES: ${e.message}")
                delay(RETRY_BACKOFF_MS[attempt])
                attempt++
            }
        }
    }

    private suspend inline fun <reified T> getJsonOnce(url: String): T {
        val request = Request.Builder()
            .url(url)
            .apply { BiliCdnHeaders.forEach { (k, v) -> header(k, v) } }
            .apply {
                val cookie = buildCookieHeader()
                if (cookie.isNotEmpty()) {
                    header("Cookie", cookie)
                }
            }
            .get()
            .build()
        // 用 suspendCancellableCoroutine 包裹:协程取消(切换清晰度/分P/退出播放页)
        // 时立即 call.cancel(),避免阻塞式 execute() 继续占用 IO 线程与连接
        // (老盒子 CPU 核数少,未取消的请求会占满 IO 线程拖慢后续解析)。
        val body = suspendCancellableCoroutine<String> { continuation ->
            val call = effectiveClient.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    // 原始 socket 异常(英文 dial tcp/timeout 串)不能直接展示给用户:
                    // 详情页/错误层会原样显示。统一转成分类中文文案,原始异常留作 cause。
                    if (continuation.isActive) {
                        continuation.resumeWithException(IOException(friendlyNetworkMessage(e), e))
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        response.use {
                            val text = it.body()?.string()
                                ?: throw BilibiliApiException("B 站响应体为空")
                            if (!it.isSuccessful) {
                                // 旧实现把 HTML 错误页前 200 字符直接展示给用户(如
                                // "B 站 API 412: <html>..."),既难看也不可操作。
                                // 状态码映射成可读原因,原始 body 只进日志便于排障。
                                AppLog.w(
                                    "BilibiliApi",
                                    "http ${it.code()} body=${text.take(200)}",
                                )
                                throw BilibiliApiException(friendlyBilibiliHttpMessage(it.code()))
                            }
                            if (continuation.isActive) {
                                // 只把原始 body 交给协程,解码放到下面 Default 执行,
                                // 避免 JSON 解析阻塞 OkHttp 回调线程池。
                                continuation.resume(text)
                            }
                        }
                    } catch (error: Throwable) {
                        if (continuation.isActive) {
                            continuation.resumeWithException(error)
                        }
                    }
                }
            })
        }
        // JSON 解码是 CPU 活,放 Default(与 MediaApi 一致),不占 OkHttp 线程。
        return withContext(Dispatchers.Default) { json.decodeFromString<T>(body) }
    }

    companion object {
        // 无凭证时默认清晰度:80 = 1080P。
        private const val DEFAULT_QUALITY = 80
        // 有凭证(如 SESSDATA)时首选清晰度:127 = 8K,B 站自动降级到视频可用的最高质量。
        private const val PREFERRED_QUALITY_WITH_COOKIE = 127
        // 低端(legacy 全量)默认清晰度:64 = 720P(有凭证)/ 32 = 480P(无凭证,保底可用)。
        private const val LOW_END_QUALITY_WITH_COOKIE = 64
        private const val LOW_END_QUALITY_NO_COOKIE = 32
        private const val WBI_KEY_TTL_MILLIS = 10L * 60 * 1000
        // 瞬时网络错误重试:1 次,800ms 退避(播放解析是用户主动操作,容忍一次重试)。
        private const val MAX_RETRIES = 1
        private val RETRY_BACKOFF_MS = longArrayOf(800L)
    }
}

/**
 * 解析 catalog id,支持 "bvid" (单视频) 和 "bvid_pN" (多P分条) 格式。
 * 返回 (真实bvid, 页码)。单视频页码为 0。
 */
internal fun parsePageId(id: String): Pair<String, Int> {
    val idx = id.lastIndexOf("_p")
    if (idx > 0) {
        val suffix = id.substring(idx + 2)
        val pageNum = suffix.toIntOrNull()
        if (pageNum != null && pageNum > 0) {
            return id.substring(0, idx) to (pageNum - 1)
        }
    }
    return id to 0
}

@Serializable
private data class BiliNavResponse(
    val code: Int = 0,
    val data: NavData? = null,
) {
    @Serializable
    data class NavData(
        @SerialName("wbi_img")
        val wbiImg: WbiImg? = null,
    ) {
        @Serializable
        data class WbiImg(
            @SerialName("img_url")
            val imgUrl: String = "",
            @SerialName("sub_url")
            val subUrl: String = "",
        )
    }
}

@Serializable
private data class BiliViewResponse(
    val code: Int = 0,
    val data: ViewData? = null,
) {
    @Serializable
    data class ViewData(
        val bvid: String = "",
        val cid: Long = 0,
        val pages: List<PageData> = emptyList(),
    ) {
        @Serializable
        data class PageData(
            val cid: Long = 0,
            val part: String = "",
            val duration: Long = 0,
        )
    }
}

@Serializable
// internal:buildPlaybackOptions 已 internal 供 JVM 单测,参数类型需同模块可见(与新版 BilibiliApiModels 一致)。
internal data class BiliPlayUrlResponse(
    val code: Int = 0,
    val data: PlayUrlData = PlayUrlData(),
) {
    @Serializable
    data class PlayUrlData(
        val quality: Int = 0,
        val durl: List<Durl> = emptyList(),
        @SerialName("accept_quality")
        val acceptQuality: List<Int> = emptyList(),
        @SerialName("accept_description")
        val acceptDescription: List<String> = emptyList(),
    ) {
        @Serializable
        data class Durl(
            val url: String = "",
            val size: Long = 0,
        )
    }
}
