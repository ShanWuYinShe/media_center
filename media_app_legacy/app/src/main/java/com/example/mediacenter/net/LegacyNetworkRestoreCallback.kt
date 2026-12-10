package com.example.mediacenter.net

import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import androidx.annotation.RequiresApi

/**
 * 网络恢复回调句柄(本工程接口,不引用任何高版本类型)。
 *
 * API 24+ 才有 ConnectivityManager.registerDefaultNetworkCallback/NetworkCallback;
 * 把实现收进独立类文件后,MainActivity 只持本接口引用,低版本设备不会触达高版本
 * 类的加载与验证(此前字段类型直接写 ConnectivityManager.NetworkCallback,真 API 19
 * 上有类验证风险)。≥24 才实例化本类,19~23 继续走 CONNECTIVITY_ACTION 广播兜底。
 */
internal interface NetworkRestoreHandle {
    fun unregister()
}

@RequiresApi(Build.VERSION_CODES.N)
internal class LegacyNetworkRestoreHandle(
    private val connectivityManager: ConnectivityManager,
    private val onAvailable: () -> Unit,
) : ConnectivityManager.NetworkCallback(), NetworkRestoreHandle {

    override fun onAvailable(network: Network) {
        onAvailable()
    }

    override fun unregister() {
        runCatching { connectivityManager.unregisterNetworkCallback(this) }
    }

    companion object {
        @RequiresApi(Build.VERSION_CODES.N)
        fun register(
            connectivityManager: ConnectivityManager,
            onAvailable: () -> Unit,
        ): NetworkRestoreHandle {
            val handle = LegacyNetworkRestoreHandle(connectivityManager, onAvailable)
            connectivityManager.registerDefaultNetworkCallback(handle)
            return handle
        }
    }
}
