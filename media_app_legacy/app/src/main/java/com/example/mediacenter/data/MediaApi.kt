package com.example.mediacenter.data

import com.example.mediacenter.BuildConfig
import com.example.mediacenter.log.AppLog
import com.example.mediacenter.net.AppHttpClient
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.MediaType
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertificateExpiredException
import java.security.cert.CertificateNotYetValidException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

/** /preferred-ips 响应:Cloudflare 优选 IP 候选池(排序由客户端测速决定)。 */
@Serializable
data class PreferredIpsResponse(
    val items: List<String> = emptyList(),
    val updatedAt: String? = null,
    val cacheSeconds: Int = 0,
)

class MediaApi(
    val baseUrl: String,
    // 客户端按需构建:AppHttpClient.newBuilder() 会等待后台 TLS 初始化(awaitInit),
    // 构造 MediaApi 本身必须廉价(Application/Activity 主线程都会构造它),真正的等待
    // 发生在首个请求所在的 IO 线程(见 effectiveClient 的访问点)。
    private val client: OkHttpClient? = null,
    private val json: Json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    },
) {
    private val apiRoot = HttpUrl.parse(baseUrl)
        ?: throw IllegalArgumentException("MEDIA_SERVER_URL must be a valid URL")
    private val baseUrlIncludesApiPrefix = apiRoot.pathSegments().any { it.isNotEmpty() }

    // 统一业务客户端:15s 连接/读超时 + 20s 整体 callTimeout(覆盖 DNS/连接/读完整响应,
    // 弱网下避免单请求无限期挂起拖住首屏)。
    private val effectiveClient: OkHttpClient by lazy {
        client ?: AppHttpClient.newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .build()
    }

    // HTTPS 握手失败时的明文降级通道(最后兜底):
    // 主链路已由 Conscrypt 解决(见 AppHttpClient 类注释)——TLS 1.2/1.3 + 现代
    // 套件 + 内置 GTS Root R4 在 4.4.2 上即可正常握手。此降级仅用于极端场景
    // (Conscrypt 原生库无法加载的罕见 ABI、被网络设备劫持等),保证老设备 100%
    // 能连上。仅当 HTTPS 失败原因是 TLS 握手时触发,不影响正常 HTTPS 流量。
    private val httpClient: OkHttpClient? = if (apiRoot.toString().startsWith("https://", ignoreCase = true)) {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            // 跟随重定向:服务端/Cloudflare 若已放行 HTTP 则直接 200;
            // 若仍 301 跳 HTTPS,跟随后在 HTTPS 上握手失败,最终由上层报错。
            .followRedirects(true)
            .build()
    } else {
        null
    }
    private val httpApiRoot: HttpUrl? = httpClient?.let {
        apiRoot.newBuilder().scheme("http").build()
    }

    /** 是否已降级到明文 HTTP(供日志/诊断) */
    @Volatile
    var httpFallbackActive: Boolean = false
        private set

    suspend fun providers(): ProvidersResponse = get(listOf("providers"))

    // 首页启动聚合:providers + 当前 provider 分类一次返回(老盒子省一次 RTT)。
    suspend fun bootstrap(provider: String): ProviderBootstrapResponse =
        get(listOf("providers", provider, "bootstrap"))

    // 凭证接口需要 X-App-Token(与服务端 MEDIA_SERVER_APP_API_TOKEN 一致):
    // 凭证是共享账号会话 cookie,服务端只向持令牌的客户端下发。
    // allowHttpFallback=false:SESSDATA/令牌绝不走明文 HTTP 降级——TLS 握手
    // 失败时该接口直接报网络错误,App 降级为无凭证模式(免费清晰度可用)。
    suspend fun credentials(): CredentialsResponse =
        get(listOf("providers", "credentials"), headers = appTokenHeaders(), allowHttpFallback = false)

    suspend fun categories(provider: String): CategoriesResponse =
        get(listOf("providers", provider, "categories"))

    /**
     * B 站**全站**实时搜索(GET /providers/bilibili/search)。
     *
     * 与目录搜索(/search 只查已审核 catalog)不同:这里走服务端的 B 站官方
     * 搜索通道，能搜到全站视频。要求 X-App-Token(与 youtube 实时端点同一令牌)。
     */
    suspend fun bilibiliSearch(query: String, page: Int = 1): SearchResponse =
        get(
            listOf("providers", "bilibili", "search"),
            query = mapOf(
                "q" to query,
                "page" to page.toString(),
            ),
            // 与 youtube 实时端点同一鉴权:全站搜索也是真实上游调用。
            headers = appTokenHeaders(),
            // 带 X-App-Token:禁止明文 HTTP 降级(与 credentials 同口径),TLS 失败直接报错。
            allowHttpFallback = false,
        )

    suspend fun categoryVideos(
        provider: String,
        categoryId: String,
        page: Int = 1,
        pageSize: Int = 18,
    ): VideosResponse = get(
        pathSegments = listOf("providers", provider, "categories", categoryId, "videos"),
        query = mapOf(
            "page" to page.toString(),
            "pageSize" to pageSize.toString(),
        ),
        // YouTube 分类由服务端实时 ytsearch 提供,与 youtube/search 同一鉴权。
        headers = if (provider == "youtube") appTokenHeaders() else emptyMap(),
        // youtube 分类带 Token,禁止明文降级;目录型 provider 无敏感头可保留降级。
        allowHttpFallback = provider != "youtube",
    )

    /** 某视频所在合集的“已审核剧集”播放队列;不在合集时 collection 为 null。与新版同端点。 */
    suspend fun videoCollection(provider: String, videoId: String): VideoCollectionResponse = get(
        pathSegments = listOf("providers", provider, "videos", videoId, "collection"),
    )

    suspend fun appUpdate(currentVersionCode: Int): AppUpdateInfo? {
        val body = getOptionalBody(
            pathSegments = listOf("app", "update"),
            query = mapOf(
                "versionCode" to currentVersionCode.toString(),
                "variant" to BuildConfig.APP_VARIANT,
            ),
        ) ?: return null
        return withContext(Dispatchers.Default) {
            json.decodeFromString<AppUpdateInfo>(body)
        }
    }

    fun resolveApiUrl(pathSegments: List<String>): String {
        // 已降级到明文 HTTP 时,播放/缩略图等派生 URL 也用 HTTP,保持一致。
        val root = if (httpFallbackActive) httpApiRoot ?: apiRoot else apiRoot
        val builder = root.newBuilder()
        if (!baseUrlIncludesApiPrefix) {
            builder.addPathSegment("api")
        }
        pathSegments.forEach(builder::addPathSegment)
        return builder.build().toString()
    }

    /**
     * Cloudflare 优选 IP 候选池(GET /preferred-ips)。
     *
     * 服务端在墙外拉公共优选源后下发;客户端拿到再自己测速排序(见
     * [com.example.mediacenter.net.PreferredIpStore])。纯加速辅助数据，
     * 失败返回空(调用方退回内置池 → 系统 DNS)。
     */
    suspend fun preferredIps(): List<String> = try {
        get<PreferredIpsResponse>(listOf("preferred-ips")).items
    } catch (error: kotlinx.coroutines.CancellationException) {
        throw error
    } catch (error: Exception) {
        AppLog.w("PrefIp", "fetch preferred ips failed: " + error.message)
        emptyList()
    }

    /**
     * 目录关键词搜索(GET /search?q=&provider=&page=&pageSize=):服务端在已审核目录内按
     * 关键词过滤,不在客户端拉多页做二次过滤;非 youtube/bilibili 实时通道的 provider
     * 的关键词搜索走这里。
     */
    suspend fun search(query: String, provider: String, page: Int = 1, pageSize: Int = 18): SearchResponse =
        get(
            listOf("search"),
            query = mapOf(
                "q" to query,
                "provider" to provider,
                "page" to page.toString(),
                "pageSize" to pageSize.toString(),
            ),
        )

    /** 服务端版本(GET /health 的 version 字段):排障时用户可直接报出线上构建版本。 */
    suspend fun serverVersion(): String? = try {
        get<ServerHealth>(listOf("health")).version
    } catch (error: kotlinx.coroutines.CancellationException) {
        throw error
    } catch (error: Exception) {
        AppLog.w("Api", "server version failed: ${error.message}")
        null
    }

    /**
     * 崩溃上报(POST /crash/report):body 为 CrashReporter 落盘的 JSON 原文,字段与服务端
     * crash_report.go 的 CrashReport 一致。2xx 返回 true;网络失败/非 2xx 返回 false,
     * 由调用方保留文件下次启动再试。
     */
    suspend fun reportCrash(jsonBody: String): Boolean {
        val request = buildRequest(apiRoot, listOf("crash", "report"), emptyMap(), emptyMap())
            .newBuilder()
            .post(RequestBody.create(MediaType.parse("application/json; charset=utf-8"), jsonBody))
            .build()
        val call = withContext(Dispatchers.IO) { effectiveClient.newCall(request) }
        return suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, error: IOException) {
                    if (continuation.isActive) continuation.resume(false)
                }

                override fun onResponse(call: Call, response: Response) {
                    val ok = response.use { it.isSuccessful }
                    if (continuation.isActive) continuation.resume(ok)
                }
            })
        }
    }
    private suspend inline fun <reified T> get(
        pathSegments: List<String>,
        query: Map<String, String> = emptyMap(),
        headers: Map<String, String> = emptyMap(),
        allowHttpFallback: Boolean = true,
    ): T {
        val label = "/" + pathSegments.joinToString("/")
        val startedAt = System.currentTimeMillis()

        var attempt = 0
        var lastError: Throwable? = null
        AppLog.d("Api", "GET $label query=${query.keys}")
        while (true) {
            try {
                val body = execute(buildRequest(apiRoot, pathSegments, query, headers))
                val result = withContext(Dispatchers.Default) {
                    json.decodeFromString<T>(body)
                }
                AppLog.i(
                    "Api",
                    "GET $label ok in ${System.currentTimeMillis() - startedAt}ms" +
                        if (attempt > 0) " (after $attempt retr${if (attempt == 1) "y" else "ies"})" else "",
                )
                return result
            } catch (error: IOException) {
                lastError = error
                if (attempt >= MAX_RETRIES) break
                AppLog.w("Api", "GET $label IO error (${classifyNetworkError(error)}), retry ${attempt + 1}/$MAX_RETRIES: ${error.message}")
                kotlinx.coroutines.delay(RETRY_BACKOFF_MS[attempt])
                attempt++
            } catch (error: ApiException) {
                if (!error.isTransient || attempt >= MAX_RETRIES) {
                    AppLog.w("Api", "GET $label http ${error.statusCode} code=${error.errorCode}")
                    throw error
                }
                lastError = error
                AppLog.w("Api", "GET $label transient ${error.statusCode}, retry ${attempt + 1}/$MAX_RETRIES")
                kotlinx.coroutines.delay(RETRY_BACKOFF_MS[attempt])
                attempt++
            }
        }
        // HTTPS 重试耗尽:若是 TLS 握手失败(老设备与 Cloudflare TLS 配置不兼容),
        // 降级到明文 HTTP 再试一次(服务端需放行 HTTP,见 MediaApi 类注释)。
        // 携带敏感头(X-App-Token/凭证)的调用可用 allowHttpFallback=false 退出此路径。
        if (classifyNetworkError(lastError) == NetworkErrorCategory.TLS_HANDSHAKE && allowHttpFallback) {
            val httpRoot = httpApiRoot
            if (httpRoot != null) {
                val httpRequest = buildRequest(httpRoot, pathSegments, query, headers)
                AppLog.w("Api", "GET $label HTTPS TLS failed, falling back to plain HTTP")
                httpFallbackActive = true
                try {
                    val body = execute(httpRequest, useHttp = true)
                    val result = withContext(Dispatchers.Default) {
                        json.decodeFromString<T>(body)
                    }
                    AppLog.w("Api", "GET $label ok via HTTP fallback in ${System.currentTimeMillis() - startedAt}ms")
                    return result
                } catch (httpError: Throwable) {
                    AppLog.w("Api", "GET $label HTTP fallback also failed: ${httpError.message}", httpError)
                    lastError = httpError
                }
            }
        }
        val category = classifyNetworkError(lastError)
        AppLog.w("Api", "GET $label failed after ${attempt} retries in ${System.currentTimeMillis() - startedAt}ms ($category)", lastError)
        throw IOException(friendlyNetworkMessage(lastError), lastError)
    }

    private fun buildRequest(
        root: HttpUrl,
        pathSegments: List<String>,
        query: Map<String, String>,
        headers: Map<String, String>,
    ): Request {
        val builder = root.newBuilder()
        if (!baseUrlIncludesApiPrefix) {
            builder.addPathSegment("api")
        }
        pathSegments.forEach(builder::addPathSegment)
        query.forEach { (key, value) -> builder.addQueryParameter(key, value) }
        val requestBuilder = Request.Builder().url(builder.build()).get()
        headers.forEach { (key, value) -> requestBuilder.header(key, value) }
        return requestBuilder.build()
    }

    private fun appTokenHeaders(): Map<String, String> =
        if (BuildConfig.APP_API_TOKEN.isNotEmpty()) {
            mapOf("X-App-Token" to BuildConfig.APP_API_TOKEN)
        } else {
            emptyMap()
        }

    private suspend fun execute(request: Request, useHttp: Boolean = false): String {
        // 首次访问客户端会等待后台 TLS 初始化(AppHttpClient.awaitInit),放到 IO 线程,
        // 不阻塞调用方所在的主线程;请求本身仍是异步 enqueue。
        val call = withContext(Dispatchers.IO) {
            (if (useHttp) httpClient ?: effectiveClient else effectiveClient).newCall(request)
        }
        return suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, error: IOException) {
                    if (continuation.isActive) {
                        continuation.resumeWithException(error)
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        response.use {
                            val body = it.body()?.string() ?: throw IOException("响应体为空")
                            if (!it.isSuccessful) {
                                throw apiException(it.code(), body)
                            }
                            if (continuation.isActive) {
                                continuation.resume(body)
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
    }

    private suspend fun getOptionalBody(
        pathSegments: List<String>,
        query: Map<String, String> = emptyMap(),
    ): String? {
        val request = buildRequest(apiRoot, pathSegments, query, emptyMap())
        return try {
            requestBody(request, useHttp = false)
        } catch (error: IOException) {
            // HTTPS 握手失败时降级 HTTP 重试一次(见 MediaApi 类注释)。
            if (classifyNetworkError(error) == NetworkErrorCategory.TLS_HANDSHAKE) {
                val httpRoot = httpApiRoot
                if (httpRoot != null) {
                    val httpRequest = buildRequest(httpRoot, pathSegments, query, emptyMap())
                    AppLog.w("Api", "GET optional ${pathSegments.joinToString("/")} HTTPS TLS failed, falling back to plain HTTP")
                    httpFallbackActive = true
                    return requestBody(httpRequest, useHttp = true)
                }
            }
            throw error
        }
    }

    private suspend fun requestBody(request: Request, useHttp: Boolean): String? {
        // 同 execute():客户端首次构建可能等待 TLS 初始化,放在 IO 线程。
        val call = withContext(Dispatchers.IO) {
            (if (useHttp) httpClient ?: effectiveClient else effectiveClient).newCall(request)
        }
        return suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, error: IOException) {
                    if (continuation.isActive) continuation.resumeWithException(error)
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        response.use {
                            if (it.code() == 204) {
                                if (continuation.isActive) continuation.resume(null)
                                return
                            }
                            val body = it.body()?.string() ?: throw IOException("响应体为空")
                            if (!it.isSuccessful) {
                                throw apiException(it.code(), body)
                            }
                            if (continuation.isActive) continuation.resume(body)
                        }
                    } catch (error: Throwable) {
                        if (continuation.isActive) continuation.resumeWithException(error)
                    }
                }
            })
        }
    }

    private fun apiException(statusCode: Int, body: String): ApiException {
        val apiError = runCatching {
            json.decodeFromString<ApiErrorEnvelope>(body).error
        }.getOrNull()
        return ApiException(
            statusCode = statusCode,
            errorCode = apiError?.code,
            errorMessage = apiError?.message ?: statusCode.toFriendlyHttpMessage(),
        )
    }

    private companion object {
        const val MAX_RETRIES = 2
        val RETRY_BACKOFF_MS = longArrayOf(500L, 1500L)
    }
}

/**
 * 对网络层 [IOException] 做分类,便于诊断"网络错误"的真实原因。
 *
 * 电视盒子最常见的失败是 TLS 握手失败(设备时钟漂移导致证书校验不过,
 * 或老 Android 4.4 的 TLS 栈与服务端不兼容),其次是连接超时、DNS 失败。
 * 此前这些原因全部被笼统报成"网络连接失败",无法区分。这里按异常类型
 * 归类,既用于日志(便于远程诊断),也驱动 [friendlyNetworkMessage] 给出
 * 更有针对性的用户提示。
 *
 * **根因优先**:SSL 层异常(SSLHandshakeException 等)只是外壳,真正的根因
 * 在 cause 链深处(如 Android 4.4 直接抛出的 `CertificateNotYetValidException`,
 * 或 `No cipher suites in common`)。因此先遍历整条 cause 链做精确分类,
 * 再落到通用的 SSL / 超时 / DNS 分类,避免把"证书时间不对"误报成泛化的
 * "检查系统时间"猜测。
 */
internal enum class NetworkErrorCategory {
    TLS_CERT_TIME,
    TLS_CIPHER_MISMATCH,
    TLS_CHAIN_UNTRUSTED,
    TLS_HANDSHAKE,
    CONNECT_TIMEOUT,
    DNS_FAILURE,
    CONNECTION_REFUSED,
    GENERIC_NETWORK,
}

internal fun classifyNetworkError(error: Throwable?): NetworkErrorCategory {
    // 展开整条 cause 链,按"根因优先"逐项匹配。
    val chain = generateSequence(error) { it.cause }.toList()
    fun anyMessage(marker: String): Boolean =
        chain.any { it.message?.contains(marker, ignoreCase = true) == true }

    // 1) 证书时间类:设备时钟漂移导致证书"尚未生效 / 已过期"。
    if (chain.any { it is CertificateNotYetValidException || it is CertificateExpiredException }) {
        return NetworkErrorCategory.TLS_CERT_TIME
    }
    if (anyMessage("not yet valid") || anyMessage("NotBefore") ||
        anyMessage("NotAfter") || anyMessage("expired")
    ) {
        return NetworkErrorCategory.TLS_CERT_TIME
    }
    // 2) 密码套件不匹配:老设备(如 Android 4.4)与服务端没有共同套件。
    if (anyMessage("no cipher suites") || anyMessage("no cipher") ||
        anyMessage("cipher suites in common")
    ) {
        return NetworkErrorCategory.TLS_CIPHER_MISMATCH
    }
    // 3) 证书链不受信任:签名 / 锚点校验不过(区别于纯时间问题)。
    if (anyMessage("unable to find valid certification path") ||
        anyMessage("not trusted") || anyMessage("untrusted") ||
        anyMessage("certificate_unknown")
    ) {
        return NetworkErrorCategory.TLS_CHAIN_UNTRUSTED
    }
    // 4) 其余 SSL / TLS 握手失败(保留原兜底,但不再是"猜测时间"的唯一出口)。
    if (chain.any { it is SSLException }) {
        return NetworkErrorCategory.TLS_HANDSHAKE
    }
    var cause: Throwable? = error
    while (cause != null) {
        when (cause) {
            is SocketTimeoutException -> return NetworkErrorCategory.CONNECT_TIMEOUT
            is UnknownHostException -> return NetworkErrorCategory.DNS_FAILURE
            is ConnectException -> return NetworkErrorCategory.CONNECTION_REFUSED
        }
        // 异常信息兜底:部分实现把根因塞进 message 而非异常类型。
        val msg = cause.message.orEmpty()
        when {
            msg.contains("SSL", ignoreCase = true) ||
                msg.contains("TLS", ignoreCase = true) ||
                msg.contains("handshake", ignoreCase = true) ||
                msg.contains("CertificateException", ignoreCase = true) ||
                msg.contains("Chain validation", ignoreCase = true) ->
                return NetworkErrorCategory.TLS_HANDSHAKE
            msg.contains("timed out", ignoreCase = true) ||
                msg.contains("timeout", ignoreCase = true) ->
                return NetworkErrorCategory.CONNECT_TIMEOUT
            msg.contains("Unable to resolve host", ignoreCase = true) ||
                msg.contains("UnknownHost", ignoreCase = true) ||
                msg.contains("getaddrinfo", ignoreCase = true) ->
                return NetworkErrorCategory.DNS_FAILURE
            msg.contains("refused", ignoreCase = true) ||
                msg.contains("Connection refused", ignoreCase = true) ->
                return NetworkErrorCategory.CONNECTION_REFUSED
        }
        cause = cause.cause
    }
    return NetworkErrorCategory.GENERIC_NETWORK
}

/**
 * 将分类后的网络错误翻译成面向用户的提示。
 *
 * 分类是**确定性的**:证书时间类只在 cause 链里出现"未生效 / 已过期"信号时
 * 才提示时间;证书不受信任 / 密码套件不匹配分别给出各自的确定结论,不再把
 * 所有 TLS 失败一律归咎于系统时间。
 */
internal fun friendlyNetworkMessage(error: Throwable?): String = when (classifyNetworkError(error)) {
    NetworkErrorCategory.TLS_CERT_TIME ->
        "安全连接失败：服务器证书在本设备当前时间无效，确定是设备系统时间不准确。请在系统设置中校准时间后重试"
    NetworkErrorCategory.TLS_CIPHER_MISMATCH ->
        "安全连接失败：设备系统版本过旧，无法与服务器建立安全连接"
    NetworkErrorCategory.TLS_CHAIN_UNTRUSTED ->
        "安全连接失败：服务器证书不受本设备信任，请检查网络环境（代理/劫持）后重试"
    NetworkErrorCategory.TLS_HANDSHAKE ->
        "安全连接失败，请检查网络后重试"
    NetworkErrorCategory.CONNECT_TIMEOUT ->
        "连接超时，请检查网络后重试"
    NetworkErrorCategory.DNS_FAILURE ->
        "无法解析服务器地址，请检查网络/DNS 后重试"
    NetworkErrorCategory.CONNECTION_REFUSED ->
        "服务器拒绝连接，请稍后重试"
    NetworkErrorCategory.GENERIC_NETWORK ->
        "网络连接失败，请检查网络后重试"
}

class ApiException(
    val statusCode: Int,
    val errorCode: String?,
    errorMessage: String,
) : Exception(errorMessage) {
    val isTransient: Boolean
        get() = statusCode.isTransientHttpStatusCode()
}

internal val Throwable.isNoPlayableStream: Boolean
    get() = this is ApiException && errorCode == "NO_PLAYABLE_STREAM"

// /health 响应只取 version 字段(其余缓存/熔断统计由服务端运维查看,客户端不消费)。
@Serializable
private data class ServerHealth(
    val version: String? = null,
)

@Serializable
private data class ApiErrorEnvelope(
    val error: ApiErrorBody? = null,
)

@Serializable
private data class ApiErrorBody(
    val code: String? = null,
    val message: String? = null,
)
