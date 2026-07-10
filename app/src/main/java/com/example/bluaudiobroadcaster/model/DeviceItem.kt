package com.example.bluaudiobroadcaster.model

/**
 * 设备分类，用于在 UI 上分组与图标徽章。
 */
enum class DeviceCategory {
    A2DP_SINK,    // A2DP 音频输出（音箱/立体声耳机）
    HEADSET,      // HFP/HSP 通讯耳机
    OTHER;        // 其他类型

    fun displayName(): String = when (this) {
        A2DP_SINK -> "A2DP"
        HEADSET -> "耳机"
        OTHER -> "其他"
    }
}

/**
 * 设备连接状态。
 */
enum class ConnectionState {
    DISCONNECTED, CONNECTING, CONNECTED
}

/**
 * 表示一个蓝牙设备的运行时数据。
 *
 * @param address     蓝牙 MAC 地址（唯一标识）
 * @param name        设备名称
 * @param category    设备分类
 * @param state       连接状态
 * @param selected    是否被选中加入广播
 * @param volumeGain  音量增益 0.0 ~ 1.0
 * @param delayMs     播放延时，毫秒
 * @param supported   是否支持多路路由（旧版本回退时仅支持单设备）
 */
data class DeviceItem(
    val address: String,
    val name: String,
    val category: DeviceCategory = DeviceCategory.OTHER,
    val state: ConnectionState = ConnectionState.DISCONNECTED,
    val selected: Boolean = false,
    val volumeGain: Float = 1.0f,
    val delayMs: Int = 0,
    val supported: Boolean = true,
) {
    fun copyState(state: ConnectionState): DeviceItem = copy(state = state)
    fun copySelected(selected: Boolean): DeviceItem = copy(selected = selected)
    fun copyVolume(v: Float): DeviceItem = copy(volumeGain = v.coerceIn(0f, 1f))
    fun copyDelay(d: Int): DeviceItem = copy(delayMs = d.coerceIn(0, 2000))
}
