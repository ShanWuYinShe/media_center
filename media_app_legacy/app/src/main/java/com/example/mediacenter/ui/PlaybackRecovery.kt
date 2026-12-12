package com.example.mediacenter.ui

import com.example.mediacenter.data.PlaybackOption

/**
 * 播放失败恢复时的选档(纯逻辑,便于单测)。与新版 media_app 的行为对齐:
 * 先按当前清晰度自动重载一次;仍失败则逐次降一档(弱网/高码率最常见的恢复手段),
 * 已到最低档时留在最低档,不再上跳——否则弱网下会在高低档之间反复失败。
 */
internal object PlaybackRecovery {
    /**
     * @param options 本次重新解析拿到的档位(降序或乱序都可,按 qn 比较)
     * @param failedId 失败流 id
     * @param failedQn 失败流 qn(未知为 0)
     * @param attempt 第几次恢复(1 起)
     */
    fun candidate(
        options: List<PlaybackOption>,
        failedId: String,
        failedQn: Int,
        attempt: Int,
    ): PlaybackOption? {
        if (options.isEmpty()) return null
        if (attempt <= 1) {
            options.firstOrNull { it.id == failedId }?.let { return it }
            // 同档已消失:取不高于失败档的最高档,避免弱网下越恢复越高。
            if (failedQn > 0) {
                options.filter { it.qn in 1..failedQn }.maxByOrNull { it.qn }?.let { return it }
            }
            return options.first()
        }
        if (failedQn > 0) {
            options.filter { it.qn in 1 until failedQn }.maxByOrNull { it.qn }?.let { return it }
        }
        // 已是可用最低档:留在最低档,避免上跳。
        return options.filter { it.qn > 0 }.minByOrNull { it.qn } ?: options.first()
    }
}
