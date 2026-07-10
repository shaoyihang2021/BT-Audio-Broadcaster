package com.example.bluaudiobroadcaster.audio

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.lifecycle.LifecycleService
import com.example.bluaudiobroadcaster.App
import com.example.bluaudiobroadcaster.MainActivity
import com.example.bluaudiobroadcaster.R
import com.example.bluaudiobroadcaster.bluetooth.BluetoothController
import com.example.bluaudiobroadcaster.model.ConnectionState
import com.example.bluaudiobroadcaster.model.DeviceCategory
import com.example.bluaudiobroadcaster.model.DeviceItem
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 音频路由前台服务。
 *
 * 工作流程：
 *  1. 由 [MainActivity] 拿到 MediaProjection 授权码后通过 [startWithProjection] 启动
 *  2. 创建 [AudioRecord] 抓取系统回放音频（API 29+），低版本回退到麦克风
 *  3. 对每个被选中且已连接的蓝牙 A2DP 设备创建 [DeviceTrack]，通过 [AudioTrack.setPreferredDevice] 路由
 *  4. 单线程读取 PCM 并分发到所有 DeviceTrack
 *
 * 控制：通过 [ACTION_PLAY]/[ACTION_PAUSE]/[ACTION_STOP] 通知栏与主界面联动。
 */
class AudioRouteService : LifecycleService() {

    private val tag = "AudioRouteService"

    private lateinit var bluetooth: BluetoothController
    private lateinit var audioManager: AudioManager

    private var projection: MediaProjection? = null
    private var captureThread: Thread? = null
    @Volatile private var capturing = false

    private val tracks = mutableListOf<DeviceTrack>()

    private val _playing = MutableStateFlow(false)
    val playing: StateFlow<Boolean> = _playing.asStateFlow()

    private val _activeDeviceCount = MutableStateFlow(0)
    val activeDeviceCount: StateFlow<Int> = _activeDeviceCount.asStateFlow()

    private val _legacyMode = MutableStateFlow(false)
    val legacyMode: StateFlow<Boolean> = _legacyMode.asStateFlow()

    /** PCM 抓取参数：44.1kHz 立体声 16bit，A2DP 通用兼容。 */
    private val sampleRate = 44100
    private val channelCount = 2
    private val pcmEncoding = AudioFormat.ENCODING_PCM_16BIT

    // ---------------------------------------------------------------- lifecycle

    override fun onCreate() {
        super.onCreate()
        bluetooth = (application as App).bluetoothController
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
    }

    override fun onBind(intent: Intent): IBinder? {
        super.onBind(intent)
        return null
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_START_WITH_PROJECTION -> {
                val code = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                val data = intent.getParcelableExtra<Intent>(EXTRA_RESULT_DATA)
                if (code != 0 && data != null) startCapture(code, data)
            }
            ACTION_PLAY -> resumePlayback()
            ACTION_PAUSE -> pausePlayback()
            ACTION_STOP -> stopCapture()
            ACTION_REFRESH_DEVICES -> rebuildTracks()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        stopCapture()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- capture

    private fun startCapture(resultCode: Int, data: Intent) {
        if (capturing) return
        val useProjection = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
        startForegroundCompat(if (useProjection) FOREGROUND_TYPE_MEDIA_PROJECTION else FOREGROUND_TYPE_MIC)
        if (useProjection) {
            val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            projection = mgr.getMediaProjection(resultCode, data)
            projection?.registerCallback(projCallback, null)
        }
        _legacyMode.value = !useProjection
        BroadcastState.setLegacyMode(!useProjection)
        BroadcastState.setCapturing(true)
        if (!useProjection) BroadcastState.postMessage(getString(R.string.toast_legacy_mode))
        startCaptureLoop(useProjection)
        _playing.value = true
        BroadcastState.setPlaying(true)
        updateNotification()
    }

    private val projCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            Log.w(tag, "MediaProjection stopped")
            stopCapture()
        }
    }

    private fun startCaptureLoop(useProjection: Boolean) {
        capturing = true
        rebuildTracks()

        captureThread = Thread({ captureLoop(useProjection) }, "audio-capture").apply {
            isDaemon = true
            start()
        }
    }

    private fun captureLoop(useProjection: Boolean) {
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            if (channelCount == 2) AudioFormat.CHANNEL_IN_STEREO else AudioFormat.CHANNEL_IN_MONO,
            pcmEncoding,
        )
        val bufSize = (minBuf.coerceAtLeast(frameBytes() * 64) * 2).coerceAtMost(sampleRate * frameBytes() * 2)

        val record = try {
            buildAudioRecord(bufSize, useProjection)
        } catch (e: Throwable) {
            Log.e(tag, "AudioRecord init failed: ${e.message}")
            // 回退到麦克风
            try { buildAudioRecord(bufSize, false) } catch (e2: Throwable) {
                Log.e(tag, "mic fallback failed: ${e2.message}")
                _legacyMode.value = true
                capturing = false
                return
            }
        }

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            Log.e(tag, "AudioRecord not initialized")
            record.release()
            capturing = false
            return
        }

        record.startRecording()
        val buffer = ByteArray(bufSize)
        while (capturing) {
            val read = try {
                record.read(buffer, 0, buffer.size)
            } catch (e: Throwable) {
                Log.w(tag, "read err: ${e.message}")
                -1
            }
            if (read <= 0) continue
            synchronized(tracks) {
                tracks.forEach { it.writePcm(buffer, 0, read) }
            }
        }
        try { record.stop() } catch (_: Throwable) {}
        record.release()
    }

    private fun buildAudioRecord(bufSize: Int, useProjection: Boolean): AudioRecord {
        val fmt = AudioFormat.Builder()
            .setSampleRate(sampleRate)
            .setChannelMask(
                if (channelCount == 2) AudioFormat.CHANNEL_IN_STEREO else AudioFormat.CHANNEL_IN_MONO
            )
            .setEncoding(pcmEncoding)
            .build()

        val builder = AudioRecord.Builder()
            .setAudioFormat(fmt)
            .setBufferSizeInBytes(bufSize)

        if (useProjection && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val config = AudioPlaybackCaptureConfiguration.Builder(projection!!)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
            builder.setAudioPlaybackCaptureConfig(config)
        } else {
            @Suppress("DEPRECATION")
            builder.setAudioSource(MediaRecorder.AudioSource.MIC)
        }
        return builder.build()
    }

    private fun frameBytes(): Int = channelCount * 2

    // ---------------------------------------------------------------- track management

    /**
     * 重建 DeviceTrack 列表。当前选中的已连接设备 → 各建一个 AudioTrack 路由到对应蓝牙输出。
     */
    private fun rebuildTracks() {
        synchronized(tracks) {
            tracks.forEach { it.stop() }
            tracks.clear()
        }

        val selected = bluetooth.devices.value
            .filter { it.selected && it.state == ConnectionState.CONNECTED }
            .filter { it.category == DeviceCategory.A2DP_SINK || it.category == DeviceCategory.HEADSET }

        val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val btOutputs = outputs.filter {
            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
        }
        Log.i(tag, "bluetooth output devices: ${btOutputs.size} -> ${btOutputs.joinToString { it.productName.toString() }}")

        var matched = 0
        selected.forEach { item ->
            // 通过设备名称匹配 AudioDeviceInfo（A2DP HAL 不暴露 MAC）
            val info = matchBluetoothOutput(item, btOutputs)
            val track = DeviceTrack(item, sampleRate, channelCount, pcmEncoding).apply {
                targetDevice = info
            }
            try {
                track.start()
                synchronized(tracks) { tracks.add(track) }
                if (info != null) matched++ else Log.w(tag, "no AudioDeviceInfo for ${item.name}")
            } catch (e: Throwable) {
                Log.e(tag, "track start failed for ${item.name}: ${e.message}")
            }
        }
        _activeDeviceCount.value = matched.coerceAtLeast(if (tracks.isNotEmpty()) tracks.size else 0)
        BroadcastState.setActiveCount(_activeDeviceCount.value)
        updateNotification()
    }

    private fun matchBluetoothOutput(item: DeviceItem, list: List<AudioDeviceInfo>): AudioDeviceInfo? {
        if (list.isEmpty()) return null
        // 1) 完全匹配名称
        list.firstOrNull { it.productName.toString() == item.name }?.let { return it }
        // 2) 名称包含
        list.firstOrNull { item.name.contains(it.productName, ignoreCase = true) }?.let { return it }
        list.firstOrNull { it.productName.contains(item.name, ignoreCase = true) }?.let { return it }
        // 3) 仅一个蓝牙输出设备时直接使用（系统通常只有一条 A2DP 输出）
        if (list.size == 1) return list.first()
        // 4) 找不到精确匹配：返回首个 A2DP，确保尽量有声音
        return list.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }
    }

    // ---------------------------------------------------------------- control

    private fun resumePlayback() {
        synchronized(tracks) {
            tracks.forEach {
                try { it.start() } catch (_: Throwable) {}
            }
        }
        _playing.value = true
        BroadcastState.setPlaying(true)
        updateNotification()
    }

    private fun pausePlayback() {
        // 暂停 = 暂停写入但不释放，便于快速恢复
        _playing.value = false
        BroadcastState.setPlaying(false)
        updateNotification()
    }

    private fun stopCapture() {
        capturing = false
        try { projection?.stop() } catch (_: Throwable) {}
        projection?.unregisterCallback(projCallback)
        projection = null
        captureThread?.join(500)
        synchronized(tracks) {
            tracks.forEach { it.stop() }
            tracks.clear()
        }
        _playing.value = false
        _activeDeviceCount.value = 0
        BroadcastState.setPlaying(false)
        BroadcastState.setCapturing(false)
        BroadcastState.setActiveCount(0)
        stopForegroundCompat()
    }

    // ---------------------------------------------------------------- notification

    private fun startForegroundCompat(type: Int) {
        val n = buildNotification(_playing.value, _activeDeviceCount.value)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, n, type)
        } else {
            startForeground(NOTIFICATION_ID, n)
        }
    }

    private fun stopForegroundCompat() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION") stopForeground(true)
            }
        } catch (_: Throwable) {}
        stopSelf()
    }

    private fun buildNotification(playing: Boolean, count: Int): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val openPi = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        fun actionPi(action: String, requestCode: Int): PendingIntent {
            val i = Intent(this, AudioRouteService::class.java).apply { this.action = action }
            return PendingIntent.getService(
                this, requestCode, i,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
        }

        val builder = NotificationCompat.Builder(this, App.CHANNEL_BROADCAST)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(
                if (playing) getString(R.string.notif_text_active, count)
                else getString(R.string.notif_text_idle)
            )
            .setSmallIcon(R.drawable.ic_bluetooth)
            .setContentIntent(openPi)
            .setOngoing(true)
            .setOnlyAlertOnce(true)

        if (playing) {
            builder.addAction(R.drawable.ic_pause, getString(R.string.action_pause), actionPi(ACTION_PAUSE, 1))
        } else {
            builder.addAction(R.drawable.ic_play, getString(R.string.action_play), actionPi(ACTION_PLAY, 2))
        }
        builder.addAction(R.drawable.ic_pause, getString(R.string.action_stop), actionPi(ACTION_STOP, 3))
        return builder.build()
    }

    private fun updateNotification() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        try {
            nm.notify(NOTIFICATION_ID, buildNotification(_playing.value, _activeDeviceCount.value))
        } catch (_: Throwable) {}
    }

    companion object {
        const val NOTIFICATION_ID = 0xBEEF
        const val ACTION_START_WITH_PROJECTION = "com.example.bluaudiobroadcaster.START_PROJ"
        const val ACTION_PLAY = "com.example.bluaudiobroadcaster.PLAY"
        const val ACTION_PAUSE = "com.example.bluaudiobroadcaster.PAUSE"
        const val ACTION_STOP = "com.example.bluaudiobroadcaster.STOP"
        const val ACTION_REFRESH_DEVICES = "com.example.bluaudiobroadcaster.REFRESH"

        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"

        private val FOREGROUND_TYPE_MEDIA_PROJECTION: Int =
            if (Build.VERSION.SDK_INT >= 29) android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0
        private val FOREGROUND_TYPE_MIC: Int =
            if (Build.VERSION.SDK_INT >= 30) android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0

        fun startWithProjection(ctx: Context, resultCode: Int, data: Intent) {
            val i = Intent(ctx, AudioRouteService::class.java).apply {
                action = ACTION_START_WITH_PROJECTION
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, data)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(i)
            else ctx.startService(i)
        }

        fun sendAction(ctx: Context, action: String) {
            val i = Intent(ctx, AudioRouteService::class.java).apply { this.action = action }
            ctx.startService(i)
        }
    }
}
