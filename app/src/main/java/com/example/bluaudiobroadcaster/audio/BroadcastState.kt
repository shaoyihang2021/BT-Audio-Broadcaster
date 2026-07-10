package com.example.bluaudiobroadcaster.audio

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 广播运行时状态单例。
 *
 * 服务（[AudioRouteService]）写入，UI（[com.example.bluaudiobroadcaster.MainActivity]）订阅，
 * 避免绑定服务的额外开销。
 */
object BroadcastState {
    private val _playing = MutableStateFlow(false)
    val playing: StateFlow<Boolean> = _playing.asStateFlow()

    private val _capturing = MutableStateFlow(false)
    val capturing: StateFlow<Boolean> = _capturing.asStateFlow()

    private val _activeCount = MutableStateFlow(0)
    val activeCount: StateFlow<Int> = _activeCount.asStateFlow()

    private val _legacyMode = MutableStateFlow(false)
    val legacyMode: StateFlow<Boolean> = _legacyMode.asStateFlow()

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    fun setPlaying(v: Boolean) { _playing.value = v }
    fun setCapturing(v: Boolean) { _capturing.value = v }
    fun setActiveCount(v: Int) { _activeCount.value = v }
    fun setLegacyMode(v: Boolean) { _legacyMode.value = v }
    fun postMessage(msg: String?) { _message.value = msg }
}
