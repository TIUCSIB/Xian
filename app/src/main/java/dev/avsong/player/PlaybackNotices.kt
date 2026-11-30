package dev.avsong.player

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * 播放服务发起的用户提示(自动跳过/网络等待)。Service 与 UI 同进程,
 * 用进程内 SharedFlow 转发给 MainViewModel,再并入全局 ThemedNoticeHost。
 * 用 extraBufferCapacity 而非 suspend emit:提示不能阻塞播放线程,UI 不在也能安全丢弃。
 */
object PlaybackNotices {
    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    fun emit(message: String) {
        _messages.tryEmit(message)
    }
}
