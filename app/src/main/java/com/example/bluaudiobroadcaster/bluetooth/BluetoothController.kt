package com.example.bluaudiobroadcaster.bluetooth

import android.annotation.SuppressLint
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import com.example.bluaudiobroadcaster.model.ConnectionState
import com.example.bluaudiobroadcaster.model.DeviceCategory
import com.example.bluaudiobroadcaster.model.DeviceItem
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * 蓝牙状态广播接收器。监听适配器开关、A2DP 连接状态、Headset 连接状态、设备发现结果。
 * 注册到 manifest 后由系统触发，收到事件后转发到 BluetoothController 的状态流。
 */
class BluetoothStateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        val ctx = context ?: return
        val ctl = (ctx.applicationContext as? BluetoothControllerProvider)?.bluetoothController ?: return
        when (intent?.action) {
            BluetoothAdapter.ACTION_STATE_CHANGED,
            BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED,
            BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED,
            BluetoothDevice.ACTION_FOUND,
            BluetoothDevice.ACTION_BOND_STATE_CHANGED -> ctl.onSystemBroadcast(intent)
        }
    }
}

interface BluetoothControllerProvider {
    val bluetoothController: BluetoothController
}

/**
 * 蓝牙中央管理器：
 *  - 持有 [BluetoothAdapter]、A2DP/Headset Profile 代理
 *  - 提供设备发现（兼容老版本扫描）
 *  - 提供配对设备、连接设备列表
 *  - 设备分类（A2DP sink / Headset / Other）
 *  - 通过反射调用 BluetoothA2dp.connect / disconnect（系统 API 受限，做兼容回退）
 *
 * 状态以 StateFlow 暴露，UI 直接订阅。
 */
class BluetoothController(private val context: Context) {

    private val appContext = context.applicationContext

    private val systemBtManager: BluetoothManager? =
        appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val adapter: BluetoothAdapter? = systemBtManager?.adapter

    private var a2dp: BluetoothA2dp? = null
    private var headset: BluetoothHeadset? = null

    private val _devices = MutableStateFlow<List<DeviceItem>>(emptyList())
    val devices: StateFlow<List<DeviceItem>> = _devices.asStateFlow()

    private val _bluetoothEnabled = MutableStateFlow(adapter?.isEnabled == true)
    val bluetoothEnabled: StateFlow<Boolean> = _bluetoothEnabled.asStateFlow()

    private val _discovering = MutableStateFlow(false)
    val discovering: StateFlow<Boolean> = _discovering.asStateFlow()

    init {
        attachProfiles()
    }

    // ---------------------------------------------------------------- profile attach

    private fun attachProfiles() {
        val a = adapter ?: return
        try {
            a.getProfileProxy(appContext, object : BluetoothProfile.ServiceListener {
                override fun onServiceConnected(profile: Int, proxy: BluetoothProfile?) {
                    when (profile) {
                        BluetoothProfile.A2DP -> {
                            a2dp = proxy as? BluetoothA2dp
                            refresh()
                        }
                        BluetoothProfile.HEADSET -> {
                            headset = proxy as? BluetoothHeadset
                            refresh()
                        }
                    }
                }

                override fun onServiceDisconnected(profile: Int) {
                    if (profile == BluetoothProfile.A2DP) a2dp = null
                    if (profile == BluetoothProfile.HEADSET) headset = null
                    refresh()
                }
            }, BluetoothProfile.A2DP)

            a.getProfileProxy(appContext, object : BluetoothProfile.ServiceListener {
                override fun onServiceConnected(profile: Int, proxy: BluetoothProfile?) {
                    headset = proxy as? BluetoothHeadset
                    refresh()
                }

                override fun onServiceDisconnected(profile: Int) {
                    headset = null
                    refresh()
                }
            }, BluetoothProfile.HEADSET)
        } catch (t: Throwable) {
            // 部分旧设备缺少 profile 支持时静默忽略
        }
    }

    // ---------------------------------------------------------------- public API

    fun isBluetoothSupported(): Boolean = adapter != null

    fun isEnabled(): Boolean = try {
        adapter?.isEnabled == true
    } catch (_: SecurityException) {
        false
    }

    /** 请求启用蓝牙。返回是否需要系统弹窗（false 表示已开启或不可用）。 */
    fun requestEnable(): Boolean {
        val a = adapter ?: return false
        if (a.isEnabled) return false
        // 由调用方通过 ACTION_REQUEST_ENABLE intent 处理
        return true
    }

    @SuppressLint("MissingPermission")
    fun startDiscovery(): Boolean {
        val a = adapter ?: return false
        if (!a.isEnabled) return false
        // 取消配对后再开始扫描更稳
        if (a.isDiscovering) a.cancelDiscovery()
        val ok = try { a.startDiscovery() } catch (_: Throwable) { false }
        _discovering.value = ok
        return ok
    }

    @SuppressLint("MissingPermission")
    fun cancelDiscovery() {
        try {
            adapter?.cancelDiscovery()
        } catch (_: Throwable) {}
        _discovering.value = false
    }

    /**
     * 触发蓝牙 A2DP 连接（仅对已配对设备有效）。系统 API 不开放，使用反射调用 connect()。
     */
    @SuppressLint("MissingPermission")
    fun connectA2dp(device: DeviceItem): Boolean {
        val proxy = a2dp ?: return false
        val bd = adapter?.getRemoteDevice(device.address) ?: return false
        // 反射调用 connect（API 隐藏，部分 ROM 限制）
        return try {
            val m = BluetoothA2dp::class.java.getMethod("connect", BluetoothDevice::class.java)
            m.isAccessible = true
            m.invoke(proxy, bd) as? Boolean ?: true
        } catch (_: Throwable) {
            // 回退：部分系统需通过 setPriority / connectionPolicy 间接触发
            trySetPriorityHigh(proxy, bd)
        }
    }

    @SuppressLint("MissingPermission")
    fun disconnectA2dp(device: DeviceItem): Boolean {
        val proxy = a2dp ?: return false
        val bd = adapter?.getRemoteDevice(device.address) ?: return false
        return try {
            val m = BluetoothA2dp::class.java.getMethod("disconnect", BluetoothDevice::class.java)
            m.isAccessible = true
            m.invoke(proxy, bd) as? Boolean ?: true
        } catch (_: Throwable) {
            trySetPriorityOff(proxy, bd)
        }
    }

    /**
     * 刷新设备列表：合并已配对 + A2DP 连接 + Headset 连接 + 当前内存中已选择项的设置。
     */
    @SuppressLint("MissingPermission")
    fun refresh() {
        val a = adapter ?: return
        val enabled = try { a.isEnabled } catch (_: SecurityException) { false }
        _bluetoothEnabled.value = enabled
        if (!enabled) {
            _discovering.value = false
            return
        }

        val merged = LinkedHashMap<String, DeviceItem>()

        // 已配对设备
        try {
            a.bondedDevices.forEach { bd -> merged.putOrMerge(toItem(bd)) }
        } catch (_: Throwable) {}

        // A2DP 已连接 —— 优先级最高，直接标为 A2DP_SINK
        try {
            a2dp?.connectedDevices?.forEach { bd ->
                merged.mergeConnected(bd, DeviceCategory.A2DP_SINK, ConnectionState.CONNECTED)
            }
        } catch (_: Throwable) {}

        // Headset 已连接 —— 不覆盖已有 A2DP_SINK 分类
        // （很多耳机同时连 A2DP + HFP，A2DP 才是音频输出）
        try {
            headset?.connectedDevices?.forEach { bd ->
                val existing = merged[bd.address]
                if (existing != null && existing.category == DeviceCategory.A2DP_SINK) {
                    // 已分类为 A2DP，只更新连接状态
                    merged.mergeConnected(bd, DeviceCategory.A2DP_SINK, ConnectionState.CONNECTED)
                } else {
                    // 未分类或非 A2DP，按 BluetoothClass 判断
                    val cat = try {
                        classify(bd.bluetoothClass)
                    } catch (_: Throwable) { DeviceCategory.HEADSET }
                    merged.mergeConnected(bd, cat, ConnectionState.CONNECTED)
                }
            }
        } catch (_: Throwable) {}

        // 保留现有选择/音量/延时（按 MAC 比对）
        val previous = _devices.value.associateBy { it.address }
        _devices.value = merged.values.map { d ->
            previous[d.address]?.let { prev ->
                d.copy(
                    selected = prev.selected,
                    volumeGain = prev.volumeGain,
                    delayMs = prev.delayMs,
                )
            } ?: d
        }
    }

    fun onSystemBroadcast(intent: Intent) {
        when (intent.action) {
            BluetoothAdapter.ACTION_STATE_CHANGED -> {
                val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                _bluetoothEnabled.value = state == BluetoothAdapter.STATE_ON
                if (state == BluetoothAdapter.STATE_ON) {
                    try { attachProfiles() } catch (_: Throwable) {}
                }
                try { refresh() } catch (_: Throwable) {}
            }
            BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED,
            BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED,
            BluetoothDevice.ACTION_BOND_STATE_CHANGED -> try { refresh() } catch (_: Throwable) {}
            BluetoothDevice.ACTION_FOUND -> {
                val bd = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
                if (bd != null) {
                    try {
                        _devices.update { list ->
                            val item = toItem(bd).copyState(ConnectionState.DISCONNECTED)
                            val map = list.associateBy { it.address }.toMutableMap()
                            if (!map.containsKey(item.address)) map[item.address] = item
                            map.values.toList()
                        }
                    } catch (_: Throwable) {}
                }
            }
        }
    }

    /**
     * 由 UI 直接更新设备列表（用于选择、音量、延时等状态变更）。
     * 保留 service 运行时由 controller 持有最新状态，便于 [com.example.bluaudiobroadcaster.audio.AudioRouteService.rebuildTracks] 取用。
     */
    fun updateDevices(list: List<DeviceItem>) {
        _devices.value = list
    }

    // ---------------------------------------------------------------- helpers

    private fun LinkedHashMap<String, DeviceItem>.putOrMerge(item: DeviceItem) {
        val existing = get(item.address)
        if (existing == null) {
            put(item.address, item)
        } else {
            // 已存在则只更新状态/分类信息
            put(item.address, existing.copy(category = item.category, state = item.state))
        }
    }

    private fun LinkedHashMap<String, DeviceItem>.mergeConnected(
        bd: BluetoothDevice,
        category: DeviceCategory,
        state: ConnectionState,
    ) {
        val existing = get(bd.address)
        val updated = (existing ?: toItem(bd)).copy(category = category, state = state)
        put(bd.address, updated)
    }

    @SuppressLint("MissingPermission")
    private fun toItem(bd: BluetoothDevice): DeviceItem {
        val cls = try { bd.bluetoothClass } catch (_: Throwable) { null }
        val category = classify(cls)
        val state = connectionState(bd)
        val name = try { if (bd.name != null) bd.name else "未知设备" } catch (_: Throwable) { "未知设备" }
        return DeviceItem(
            address = bd.address,
            name = name,
            category = category,
            state = state,
        )
    }

    private fun classify(cls: BluetoothClass?): DeviceCategory {
        if (cls == null) return DeviceCategory.OTHER
        // 优先检查是否具有音频服务（A2DP 的核心标志）
        val hasAudioService = try {
            cls.hasService(BluetoothClass.Service.AUDIO)
        } catch (_: Throwable) { false }
        val hasRenderService = try {
            cls.hasService(BluetoothClass.Service.RENDER)
        } catch (_: Throwable) { false }

        return when (cls.majorDeviceClass) {
            BluetoothClass.Device.Major.AUDIO_VIDEO -> {
                // 音视频大类：大部分是音频输出设备
                when (cls.deviceClass) {
                    BluetoothClass.Device.AUDIO_VIDEO_HEADPHONES,
                    BluetoothClass.Device.AUDIO_VIDEO_WEARABLE_HEADSET,
                    BluetoothClass.Device.AUDIO_VIDEO_LOUDSPEAKER,
                    BluetoothClass.Device.AUDIO_VIDEO_CAR_AUDIO,
                    BluetoothClass.Device.AUDIO_VIDEO_HIFI_AUDIO -> DeviceCategory.A2DP_SINK
                    // 耳机类但不确定具体子类，有音频服务则视为 A2DP
                    else -> if (hasAudioService || hasRenderService) DeviceCategory.A2DP_SINK else DeviceCategory.HEADSET
                }
            }
            BluetoothClass.Device.Major.WEARABLE -> {
                // 可穿戴设备（智能手表等），有音频服务可能是耳机
                if (hasAudioService) DeviceCategory.A2DP_SINK else DeviceCategory.HEADSET
            }
            BluetoothClass.Device.Major.PHONE -> DeviceCategory.OTHER
            BluetoothClass.Device.Major.COMPUTER -> DeviceCategory.OTHER
            else -> {
                // 其他大类：有音频+渲染服务才视为 A2DP
                if (hasAudioService && hasRenderService) DeviceCategory.A2DP_SINK
                else if (hasAudioService) DeviceCategory.HEADSET
                else DeviceCategory.OTHER
            }
        }
    }

    private fun isA2dpSink(cls: BluetoothClass?): Boolean {
        if (cls == null) return false
        return try {
            val hasAudio = cls.hasService(BluetoothClass.Service.AUDIO)
            val hasRender = cls.hasService(BluetoothClass.Service.RENDER)
            // 放宽判断：有音频服务且有渲染服务，或者属于已知 A2DP 设备类型
            (hasAudio && hasRender) ||
                    cls.deviceClass == BluetoothClass.Device.AUDIO_VIDEO_HEADPHONES ||
                    cls.deviceClass == BluetoothClass.Device.AUDIO_VIDEO_WEARABLE_HEADSET ||
                    cls.deviceClass == BluetoothClass.Device.AUDIO_VIDEO_LOUDSPEAKER ||
                    cls.deviceClass == BluetoothClass.Device.AUDIO_VIDEO_CAR_AUDIO ||
                    cls.deviceClass == BluetoothClass.Device.AUDIO_VIDEO_HIFI_AUDIO
        } catch (_: Throwable) { false }
    }

    @SuppressLint("MissingPermission")
    private fun connectionState(bd: BluetoothDevice): ConnectionState {
        // 优先检查 A2DP
        try {
            a2dp?.let { proxy ->
                val s = proxy.getConnectionState(bd)
                if (s == BluetoothProfile.STATE_CONNECTED) return ConnectionState.CONNECTED
                if (s == BluetoothProfile.STATE_CONNECTING) return ConnectionState.CONNECTING
            }
        } catch (_: Throwable) {}
        // 再检查 Headset
        try {
            headset?.let { proxy ->
                val s = proxy.getConnectionState(bd)
                if (s == BluetoothProfile.STATE_CONNECTED) return ConnectionState.CONNECTED
                if (s == BluetoothProfile.STATE_CONNECTING) return ConnectionState.CONNECTING
            }
        } catch (_: Throwable) {}
        return ConnectionState.DISCONNECTED
    }

    private fun trySetPriorityHigh(proxy: BluetoothA2dp, bd: BluetoothDevice): Boolean {
        return try {
            // setPriority (旧 API) 或 setConnectionPolicy (API 33+)
            if (Build.VERSION.SDK_INT >= 33) {
                val m = BluetoothA2dp::class.java.getMethod(
                    "setConnectionPolicy", BluetoothDevice::class.java, Int::class.javaPrimitiveType
                )
                m.invoke(proxy, bd, 100) as? Boolean ?: false
            } else {
                val m = BluetoothA2dp::class.java.getMethod(
                    "setPriority", BluetoothDevice::class.java, Int::class.javaPrimitiveType
                )
                m.invoke(proxy, bd, 100) as? Boolean ?: false
            }
        } catch (_: Throwable) { false }
    }

    private fun trySetPriorityOff(proxy: BluetoothA2dp, bd: BluetoothDevice): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= 33) {
                val m = BluetoothA2dp::class.java.getMethod(
                    "setConnectionPolicy", BluetoothDevice::class.java, Int::class.javaPrimitiveType
                )
                m.invoke(proxy, bd, 0) as? Boolean ?: false
            } else {
                val m = BluetoothA2dp::class.java.getMethod(
                    "setPriority", BluetoothDevice::class.java, Int::class.javaPrimitiveType
                )
                m.invoke(proxy, bd, 0) as? Boolean ?: false
            }
        } catch (_: Throwable) { false }
    }

    fun destroy() {
        try { a2dp?.let { adapter?.closeProfileProxy(BluetoothProfile.A2DP, it) } } catch (_: Throwable) {}
        try { headset?.let { adapter?.closeProfileProxy(BluetoothProfile.HEADSET, it) } } catch (_: Throwable) {}
    }
}
