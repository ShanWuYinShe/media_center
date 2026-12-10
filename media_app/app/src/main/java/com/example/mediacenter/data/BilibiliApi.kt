package com.example.mediacenter.data

import com.example.mediacenter.log.AppLog
import com.example.mediacenter.net.AppHttpClient
import com.example.mediacenter.util.DevicePerformance
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.time.Duration

class BilibiliApiException(override val message: String) : Exception(message)

/**
 * B 站 HTTP 非 2xx 的用户可读原因:原始响应体可能是一整页 HTML,直接展示
 * (旧实现取前 200 字符)既难看也无法操作;原始 body 只进日志。
 */
private fun biliHttpMessage(statusCode: Int): String = when (statusCode) {
    403, 412 -> "B 站暂时限制访问，请稍后重试"
    404 -> "视频不存在或已下架"
    429 -> "请求过于频繁，请稍后重试"
    in 500..599 -> "B 站服务暂不可用，请稍后重试"
    else -> statusCode.toFriendlyHttpMessage()
}

/**
 * 拼装 B 站业务错误的用户可见文案。风控类业务码(-352/-412)的真实原因在
 * 上游 message 字段,透出有诊断价值;而内容类业务码(-403/-404/62002/62012)
 * 的上游 message 是 B 站的俏皮话("啥都木有")或纯数字,对电视用户没有信息量,
 * 统一映射为可读原因——原始 code/message 由调用处 AppLog 记录(见 fetchView)。
 */
private fun biliError(where: String, code: Int, message: String?): String = when (code) {
    -403, -404, 62002, 62012 -> "该视频已下架或暂时不可见"
    else -> message?.takeIf { it.isNotBlank() }?.let { "$where 失败($code): $it" }
        ?: "${where}接口返回 code=$code"
}

/**
 * WBI 签名失效类业务码:-352/-412 为风控校验类,-403 在签名链路中同样可能是签名/权限被拒。
 * 命中时只允许强制刷新密钥重试一次(见 fetchView/fetchPlayUrl 的一次性重试),避免死循环。
 */
internal fun isWbiSignatureFailureCode(code: Int): Boolean =
    code == -352 || code == -403 || code == -412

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
    private val client: OkHttpClient = AppHttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(15))
        .readTimeout(Duration.ofSeconds(15))
        .build(),
    private val json: Json = Json {
        ignoreUnknownKeys = true
    },
) {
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
        } else {
            // 凭据被服务端撤销后由调用方传入空 map,记录一次便于确认旧 Cookie 已清。
            AppLog.i("Bili", "credentials cleared")
        }
    }

    /**
     * 解析某 bvid 的可播放直链。返回(播放选项, 多P信息)。
     * 多P信息包含总页数和各页 cid,供切换分页用;id 支持 "bvid_pN" 格式
     * (多P分条目录),自动提取页码。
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
        // (与 legacy 变体行为一致,避免 UI 显示页码与实际播放内容不符)。
        if (pageIndex !in allCids.indices) {
            throw BilibiliApiException("页面越界:共 $totalPages 页,请求第 ${pageIndex + 1} 页")
        }
        val targetCid = allCids[pageIndex]
        val pageTitles = pages.map { it.part ?: "" }
        if (totalPages > 1) {
            AppLog.i("Bili", "multi-page video: $bvid has $totalPages pages, requesting cid=$targetCid (page=$pageIndex) quality=$qn")
        }
        val payload = fetchPlayUrl(bvid, targetCid, quality = qn)
        if (payload.code != 0) throw BilibiliApiException(biliError("playurl", payload.code, payload.message))

        val (options, qualities) = buildPlaybackOptions(bvid, pageIndex, payload)
        if (options.isEmpty()) throw BilibiliApiException("B 站未返回播放流(可能触发风控)")
        // 日志放在这里而不是纯解析函数里:解析函数被 JVM 单测直接调用,
        // 不应依赖 android.util.Log。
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
            availableQualities = qualities,
        )
    }

    /**
     * 解析 playurl 响应,构建播放选项与可切换清晰度列表。
     *
     * 不使用 DASH(.m4s 分片不能直接作为 Progressive 流播放);播放统一使用
     * durl(完整 MP4,已混流音视频)。durl 只有请求 qn 对应的**一条**真实流,
     * 因此 options 恒为单个选项;accept_quality/accept_description 描述的
     * 其它清晰度不能复用同一条 url,而是通过 [resolvePlayback] 按新 qn 重新
     * 解析获取,这里只把它们作为可切换列表暴露给 UI。
     */
    internal fun buildPlaybackOptions(
        bvid: String,
        pageIndex: Int,
        payload: BiliPlayUrlResponse,
    ): Pair<List<PlaybackOption>, List<QualityOption>> {
        val data = payload.data ?: return emptyList<PlaybackOption>() to emptyList<QualityOption>()
        // durl 可能有多段(个别老视频按时间切片提供)。全部保留并交给播放器
        // 顺序拼接(ConcatenatingMediaSource);只播第一段会直接截断剩余内容。
        val segmentUrls = data.durl.orEmpty()
            .mapNotNull { it.url?.takeIf(String::isNotBlank) }
            .distinct()
        val firstUrl = segmentUrls.firstOrNull()
            ?: return emptyList<PlaybackOption>() to buildAvailableQualities(data)
        val option = PlaybackOption(
            id = "bili-$bvid-p$pageIndex-q${data.quality}",
            kind = "vod",
            label = qualityLabel(data.quality),
            url = firstUrl,
            segments = segmentUrls.takeIf { it.size > 1 },
            mimeType = "video/mp4",
            headers = DIRECT_HEADERS,
            qn = data.quality,
        )
        return listOf(option) to buildAvailableQualities(data)
    }

    private fun buildAvailableQualities(data: BiliPlayUrlResponse.PlayUrlData): List<QualityOption> {
        val acceptQn = data.acceptQuality ?: return emptyList()
        val acceptDesc = data.acceptDescription ?: return emptyList()
        if (acceptQn.isEmpty() || acceptQn.size != acceptDesc.size) return emptyList()
        return acceptQn.zip(acceptDesc)
            .sortedByDescending { it.first }
            .map { (qn, desc) -> QualityOption(qn, desc.ifBlank { qualityLabel(qn) }) }
    }

    // 调 B 站 view API 拿 bvid/cid/pages。
    private suspend fun fetchView(bvid: String): BiliViewResponse {
        var retriedWithFreshKeys = false
        while (true) {
            val keys = ensureWbiKeys()
            val signed = signWbiParams(mapOf("bvid" to bvid), keys.first, keys.second)
            val url = buildUrl("https://api.bilibili.com/x/web-interface/wbi/view", signed)
            val payload = getJson<BiliViewResponse>(url)
            val data = payload.data
            if (data != null && !data.bvid.isNullOrEmpty()) {
                if ((data.cid ?: 0) == 0L) {
                    AppLog.w("Bili", "view returned no cid: bvid=$bvid")
                    throw BilibiliApiException("该视频已下架或暂时不可见")
                }
                return payload
            }
            // 签名失效类业务码:缓存密钥可能已被上游轮换,强制刷一次密钥后重试(仅一次防循环)。
            if (!retriedWithFreshKeys && isWbiSignatureFailureCode(payload.code)) {
                AppLog.w("Bili", "view signature failure code=${payload.code}, refreshing WBI keys and retrying once: bvid=$bvid")
                invalidateWbiKeys()
                retriedWithFreshKeys = true
                continue
            }
            // 技术细节只进日志:播放页会把异常 message 直接展示给电视用户,
            // "view 失败(-404): 啥都木有 (bvid=...)" 对用户不可读(与 legacy 一致)。
            AppLog.w("Bili", "view failed: code=${payload.code} bvid=$bvid")
            throw BilibiliApiException(biliError("view", payload.code, payload.message))
        }
    }

    private suspend fun fetchPlayUrl(bvid: String, cid: Long, quality: Int): BiliPlayUrlResponse {
        var retriedWithFreshKeys = false
        while (true) {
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
            val payload = getJson<BiliPlayUrlResponse>(url)
            if (payload.code == 0 || retriedWithFreshKeys || !isWbiSignatureFailureCode(payload.code)) {
                return payload
            }
            // 与 fetchView 同口径:签名失效类业务码只强制刷密钥重试一次,防死循环。
            AppLog.w("Bili", "playurl signature failure code=${payload.code}, refreshing WBI keys and retrying once: bvid=$bvid")
            invalidateWbiKeys()
            retriedWithFreshKeys = true
        }
    }

    /** 置过期时间让下次 ensureWbiKeys 强制重拉 nav 密钥(签名失效重试入口)。 */
    private fun invalidateWbiKeys() {
        keyExpiryMillis = 0L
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
                throw BilibiliApiException(biliError("nav", payload.code, payload.message) + ": 未拿到 WBI 密钥")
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
        val parsed = base.toHttpUrlOrNull() ?: throw BilibiliApiException("invalid url: $base")
        val builder = parsed.newBuilder()
        params.forEach { (k, v) -> builder.addQueryParameter(k, v) }
        return builder.build().toString()
    }

    private fun preferredQuality(): Int = when {
        // 低端盒子默认 ≤720P(无凭证 480P):1080P+/4K 首播在弱解码/弱网下容易
        // 先卡缓冲;用户仍可在播放页清晰度菜单手动切更高档(按新 qn 重新解析)。
        DevicePerformance.isLowEnd && cookieFields.isNotEmpty() -> LOW_END_QUALITY_WITH_COOKIE
        DevicePerformance.isLowEnd -> LOW_END_QUALITY_NO_COOKIE
        cookieFields.isNotEmpty() -> PREFERRED_QUALITY_WITH_COOKIE
        else -> DEFAULT_QUALITY
    }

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
                // url 含 w_rid 签名参数,只记 host+path 不记查询串(redactUrl 丢弃整个 query)。
                AppLog.w("Bili", "GET ${AppLog.redactUrl(url)} IO error, retry ${attempt + 1}/$MAX_RETRIES: ${e.message}")
                delay(RETRY_BACKOFF_MS[attempt])
                attempt++
            }
        }
    }

    private suspend inline fun <reified T> getJsonOnce(url: String): T {
        val request = Request.Builder()
            .url(url)
            .apply { DIRECT_HEADERS.forEach { (k, v) -> header(k, v) } }
            .apply {
                val cookie = buildCookieHeader()
                if (cookie.isNotEmpty()) {
                    header("Cookie", cookie)
                }
            }
            .get()
            .build()
        // 请求与 body 读取放 IO;协程取消会 cancel Call(见 Call.await)。
        val body = withContext(Dispatchers.IO) {
            val response = client.newCall(request).await()
            response.use {
                val text = it.body.string()
                if (!it.isSuccessful) {
                    AppLog.w("BilibiliApi", "http ${it.code} body=${text.take(200)}")
                    throw BilibiliApiException(biliHttpMessage(it.code))
                }
                text
            }
        }
        // JSON 解码是 CPU 活,放 Default(与 MediaApi 一致),不占 IO 线程。
        return withContext(Dispatchers.Default) { json.decodeFromString<T>(body) }
    }

    companion object {
        // 无凭证时默认清晰度:80 = 1080P。
        private const val DEFAULT_QUALITY = 80
        // 有凭证(如 SESSDATA)时首选清晰度:127 = 8K,B 站自动降级到视频可用的最高质量。
        private const val PREFERRED_QUALITY_WITH_COOKIE = 127
        // 低端机默认清晰度上限:64 = 720P(有凭证)/ 32 = 480P(无凭证,保底可用)。
        private const val LOW_END_QUALITY_WITH_COOKIE = 64
        private const val LOW_END_QUALITY_NO_COOKIE = 32
        private const val WBI_KEY_TTL_MILLIS = 10L * 60 * 1000
        // 瞬时网络错误重试:1 次,800ms 退避(播放解析是用户主动操作,容忍一次重试)。
        private const val MAX_RETRIES = 1
        private val RETRY_BACKOFF_MS = longArrayOf(800L)

        // B 站反爬要求:必须带 PC 端 User-Agent + Referer 才能拿到 playurl。
        // CDN 必需头单一来源已下沉到 net 层(BilibiliCdn.kt),data/player/图片加载共同引用。
        private val DIRECT_HEADERS = com.example.mediacenter.net.BILI_CDN_HEADERS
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
