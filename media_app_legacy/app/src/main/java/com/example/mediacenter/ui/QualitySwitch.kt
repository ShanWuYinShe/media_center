package com.example.mediacenter.ui

import com.example.mediacenter.data.PlaybackOption

/**
 * 清晰度切换的可复用判定(纯逻辑,便于单测)。
 *
 * YouTube 的解析接口一次返回全部档位、每档自带直链,切档不需要再请求一次;
 * B 站每档的 durl 要按 qn 单独请求 playurl,复用会拿到别的档位,故只放行 youtube。
 */
internal object QualitySwitch {
    /**
     * 复用已解析档位:provider 不支持、目标 qn 非法或档位缺直链时返回 null(调用方回退到重新解析)。
     * 按 qn 匹配而非 id:播放页切档传的是只带 qn 的占位 option(id 是合成的)。
     */
    fun reuseTarget(
        provider: String?,
        options: List<PlaybackOption>,
        targetQn: Int,
    ): PlaybackOption? {
        if (provider != "youtube" || targetQn <= 0) return null
        return options.firstOrNull { it.qn == targetQn && it.url.isNotBlank() }
    }
}
