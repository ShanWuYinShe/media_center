package com.example.mediacenter.update

import android.content.Context
import androidx.core.net.toUri
import com.example.mediacenter.BuildConfig
import com.example.mediacenter.data.AppUpdateInfo
import com.example.mediacenter.data.MediaApi
import com.example.mediacenter.data.await
import com.example.mediacenter.log.AppLog
import com.example.mediacenter.net.AppHttpClient
import java.io.File
import java.io.FileOutputStream
import java.net.URI
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import android.content.Intent
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * App 内更新:检查(查版本)→ 用户确认 → 下载(带进度)→ 校验 SHA256 → 启动系统安装器。
 * 下载前不弹窗确认;版本检查与下载分离,由调用方(UI)控制流程。
 *
 * 并发安全:同一版本的下载由 [downloadMutex] 串行化——重复触发不会并发写同一个
 * 文件;下载使用可取消的 OkHttp 调用,协程取消时中断请求并清理半成品文件。
 */
class AppUpdateManager(
    private val context: Context,
    private val api: MediaApi,
    private val client: OkHttpClient = AppHttpClient.shared,
    // PackageInstaller 需要用户确认时的确认 Intent 回调:**必须由前台 Activity 启动**
    // (Android 9+ 的后台 Activity 启动限制会静默拦截 receiver 里的 startActivity,
    // 模拟器实测确认框不出现)。
    private val onPendingUserAction: (Intent) -> Unit = {},
    // 安装最终失败原因回调(session 被系统拒绝且兼容回退也发不出去时):
    // 由 AppUpdateHolder 弹「安装失败」+ 重试,而不是无反馈地停在旧版本。
    private val onInstallFailed: (String) -> Unit = {},
) {
    // APK 安装逻辑(三种安装方式 + 权限引导)拆到独立类,本类只做版本检查/下载/校验。
    private val installer = ApkInstaller(
        context,
        onPendingUserAction = onPendingUserAction,
        onInstallFailed = onInstallFailed,
    )

    private companion object {
        // 进程级共享:首页与设置页各自构造 AppUpdateManager 实例,实例级 Mutex 不互斥——
        // 两个入口并发下载同一版本会对同一目标文件并发截断互写,文件损坏后双双 sha256 失败。
        val downloadMutex = Mutex()
    }

    /** 委托:启动系统安装器(见 [ApkInstaller])。 */
    suspend fun launchInstaller(apk: File): InstallLaunchResult = installer.launchInstaller(apk)

    /** 委托:引导用户开启"安装未知应用"权限(见 [ApkInstaller])。 */
    fun launchInstallPermissionSettings() = installer.launchInstallPermissionSettings()

    /** 委托:是否已允许安装未知应用(见 [ApkInstaller])。 */
    fun canInstallPackages(): Boolean = installer.canInstallPackages()

    /** 第一步:检查是否有新版本,只发网络请求,不下载。 */
    suspend fun check(): UpdateCheckResult {
        val update = try {
            api.appUpdate(BuildConfig.VERSION_CODE)
        } catch (error: CancellationException) {
            // 协程取消不当普通失败处理(取消页面上层已感知)
            throw error
        } catch (error: Throwable) {
            AppLog.w("Update", "check failed: ${error.message}", error)
            return UpdateCheckResult.Failed("检查更新失败，请稍后重试")
        }
        return if (update == null || update.versionCode <= BuildConfig.VERSION_CODE) {
            UpdateCheckResult.NoUpdate
        } else {
            AppLog.i("Update", "new version ${update.versionName} (${update.versionCode}) found")
            UpdateCheckResult.UpdateAvailable(update)
        }
    }

    /** 第二步:下载并校验更新包,onProgress 回调 0f..1f 进度。 */
    suspend fun download(
        update: AppUpdateInfo,
        onProgress: (Float) -> Unit = {},
    ): UpdateDownloadResult = downloadMutex.withLock {
        withContext(Dispatchers.IO) {
            try {
                val apk = downloadAndVerify(update, onProgress)
                UpdateDownloadResult.Ready(update, apk)
            } catch (error: CancellationException) {
                // 协程取消(离开下载流程):删除半成品,向上传播取消,不当作失败弹窗
                cleanupPartialDownload(update)
                throw error
            } catch (error: Throwable) {
                AppLog.w("Update", "download failed: ${error.message}", error)
                UpdateDownloadResult.Failed("下载更新失败，请稍后重试")
            }
        }
    }

    private fun cleanupPartialDownload(update: AppUpdateInfo) {
        val target = apkTargetFile(update)
        if (target.isFile) target.delete()
        // .part 临时文件同样清理(协程取消路径)
        File(target.parentFile, "${target.name}.part").delete()
    }

    /** apkUrl 必须是 https 且 host 与 API 基址一致;不满足视为投毒,拒绝下载(fail-closed)。 */
    private fun validateApkUrlHost(update: AppUpdateInfo) {
        val expectedHost = runCatching { api.baseUrl.toUri().host }.getOrNull()
        try {
            validateApkUrlHost(update.apkUrl, expectedHost)
        } catch (e: IllegalStateException) {
            AppLog.w("Update", "refusing apk download: ${e.message}")
            throw e
        }
    }

    private fun apkTargetFile(update: AppUpdateInfo): File =
        File(File(context.cacheDir, "app-updates"), "media-center-${update.versionCode}.apk")

    // 下载专用 client:禁用重定向——同源 host 校验只看 manifest.apkUrl,若跟随
    // 302 到外域即被绕过(本服务不依赖重定向下发 APK)。派生共享连接池。
    private val downloadClient = client.newBuilder()
        // APK 下载是几十 MB 的长连接:共享客户端的默认 10s 读超时在弱网/CDN
        // 抖动时会误杀正常下载。放宽到 60s(仅此客户端,不影响目录接口)。
        .connectTimeout(20, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(60, java.util.concurrent.TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    private suspend fun downloadAndVerify(update: AppUpdateInfo, onProgress: (Float) -> Unit): File {
        // 同源校验:manifest.apkUrl 的 host 必须与 API 基址一致。服务端即使被
        // Host 头投毒(未配置 MEDIA_SERVER_PUBLIC_URL 时),客户端也拒绝下载
        // 指向其他域名的 APK,切断供应链投毒链。
        validateApkUrlHost(update)

        val target = apkTargetFile(update)
        // 下载目录按需创建:此前从未 mkdirs,首次应用内更新 FileOutputStream 必抛
        // FileNotFoundException,更新功能完全不可用。
        target.parentFile?.mkdirs()
        // sizeBytes<=0(手写/旧版 manifest)时跳过尺寸比对,完整性只由 sha256 判定
        if (target.isFile &&
            update.sizeBytes > 0 &&
            target.length() == update.sizeBytes &&
            target.sha256().equals(update.sha256, ignoreCase = true)
        ) {
            onProgress(1f)
            return target
        }

        val request = Request.Builder()
            .url(update.apkUrl)
            .get()
            .build()
        // 写 .part 临时文件,校验通过后原子改名——进程被杀不会留下名字可信的
        // 半成品 APK 占空间或被误认(sha256 仍是最终防线)。
        val part = File(target.parentFile, "${target.name}.part")
        try {
            val response = downloadClient.newCall(request).await()
            response.use {
                if (!it.isSuccessful) {
                    throw IllegalStateException("download returned ${it.code}")
                }
                val body = it.body
                val totalBytes = body.contentLength()
                var copied = 0L
                var lastReportMs = 0L
                if (part.isFile) part.delete()
                FileOutputStream(part).use { out ->
                    body.byteStream().use { input ->
                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                        while (true) {
                            // 响应到达后的取消不会再经过 Call.await,这里主动
                            // 检查取消,避免退出页面后继续把整包下载完。
                            currentCoroutineContext().ensureActive()
                            val read = input.read(buffer)
                            if (read <= 0) break
                            out.write(buffer, 0, read)
                            copied += read
                            val nowMs = System.currentTimeMillis()
                            if (totalBytes > 0 && nowMs - lastReportMs >= PROGRESS_THROTTLE_MS) {
                                lastReportMs = nowMs
                                onProgress((copied.toFloat() / totalBytes).coerceIn(0f, 1f))
                            }
                        }
                    }
                }
                if (totalBytes > 0) onProgress(1f)
            }
            // 尺寸 + SHA256 双校验;失败删除半成品。sizeBytes<=0 时跳过
            // 尺寸比对,完整性只由 sha256 判定。
            if (update.sizeBytes > 0 && part.length() != update.sizeBytes) {
                throw IllegalStateException("apk size mismatch")
            }
            if (!part.sha256().equals(update.sha256, ignoreCase = true)) {
                throw IllegalStateException("apk checksum mismatch")
            }
            if (!part.renameTo(target)) {
                throw IllegalStateException("apk rename failed")
            }
            return target
        } catch (error: Throwable) {
            runCatching { if (part.isFile) part.delete() }
            // 网络中断/校验失败留下的 target(历史缓存或半成品)一并清理。
            runCatching { if (target.isFile) target.delete() }
            throw error
        }
    }

    private fun File.sha256(): String {
        val digest = MessageDigest.getInstance("SHA-256")
        inputStream().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}

/**
 * APK 下载同源校验(纯函数,便于单测):apkUrl 必须是 https 且 host 与参照 host 一致。
 * host 解析为 null(畸形 URL/无 host)同样拒绝——原实现 `apkHost != null && 不一致`
 * 在 null 时放行是 fail-open,改为 fail-closed;基址 host 未知也拒绝。
 */
internal fun validateApkUrlHost(apkUrl: String, expectedHost: String?) {
    if (expectedHost.isNullOrEmpty()) {
        throw IllegalStateException("api base url host unknown")
    }
    val uri = runCatching { URI(apkUrl) }.getOrNull()
        ?: throw IllegalStateException("apk url invalid")
    if (!uri.scheme.equals("https", ignoreCase = true)) {
        throw IllegalStateException("apk url scheme is not https")
    }
    val apkHost = uri.host
    if (apkHost == null || !apkHost.equals(expectedHost, ignoreCase = true)) {
        throw IllegalStateException("apk url host mismatch")
    }
}

sealed class UpdateCheckResult {
    object NoUpdate : UpdateCheckResult()
    data class UpdateAvailable(val update: AppUpdateInfo) : UpdateCheckResult()
    data class Failed(val message: String) : UpdateCheckResult()
}

private const val PROGRESS_THROTTLE_MS = 100L

sealed class UpdateDownloadResult {
    data class Ready(val update: AppUpdateInfo, val apk: File) : UpdateDownloadResult()
    data class Failed(val message: String) : UpdateDownloadResult()
}

sealed class InstallLaunchResult {
    object Started : InstallLaunchResult()
    /** 需要用户先去系统设置开启"安装未知应用"权限,用 launchInstallPermissionSettings 引导。 */
    object NeedsPermission : InstallLaunchResult()
    data class Failed(val message: String) : InstallLaunchResult()
}
