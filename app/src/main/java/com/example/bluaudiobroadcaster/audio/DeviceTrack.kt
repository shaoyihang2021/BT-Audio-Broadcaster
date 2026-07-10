package com.example.bluaudiobroadcaster.audio

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.util.Log
import com.example.bluaudiobroadcaster.model.DeviceItem
import java.util.concurrent.LinkedBlockingDeque

/**
 * 单个蓝牙输出设备的播放通道。
 *
 *  - 通过 [AudioTrack.setPreferredDevice] 路由到指定的蓝牙 A2DP 输出
 *  - 通过有界队列实现每设备独立延时（[delayMs]）
 *  - 通过 [AudioTrack.setVolume] 实现每设备独立音量
 *
 * 线程模型：所有写入由 [AudioRouteService] 的捕获线程串行驱动，避免每设备一条线程带来的抖动。
 */
class DeviceTrack(
    val device: DeviceItem,
    private val sampleRate: Int,
    private val channelCount: Int,
    private val pcmEncoding: Int,
) {

    private val tag = "DeviceTrack"

    /** PCM 16-bit 一帧的字节数。 */
    private val frameBytes: Int = channelCount * (if (pcmEncoding == AudioFormat.ENCODING_PCM_16BIT) 2 else 4)

    /** 延时缓冲（按字节存储 PCM 数据）。容量上限：2 秒音频。 */
    private val maxDelayBytes: Int = sampleRate * frameBytes * 2
    private val delayBuffer = LinkedBlockingDeque<ByteArray>(8192)

    private var track: AudioTrack? = null
    @Volatile private var running = false
    @Volatile private var volumeGain: Float = device.volumeGain
    @Volatile private var delayMs: Int = device.delayMs

    /** 路由目标（按蓝牙 MAC 匹配 AudioManager 输出设备列表）。 */
    @Volatile var targetDevice: AudioDeviceInfo? = null

    @SuppressLint("MissingPermission")
    fun start() {
        if (running) return
        val fmt = AudioFormat.Builder()
            .setSampleRate(sampleRate)
            .setChannelMask(
                if (channelCount == 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
            )
            .setEncoding(pcmEncoding)
            .build()

        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()

        val minBuf = AudioTrack.getMinBufferSize(sampleRate, fmt.channelMask, pcmEncoding)
        val bufferSize = (minBuf.coerceAtLeast(frameBytes * 64) * 2).coerceAtMost(sampleRate * frameBytes)

        val builder = AudioTrack.Builder()
            .setAudioAttributes(attrs)
            .setAudioFormat(fmt)
            .setBufferSizeInBytes(bufferSize)
            .setTransferMode(AudioTrack.MODE_STREAM)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
        }
        val t = builder.build()

        // 关键：路由到指定蓝牙输出
        targetDevice?.let { t.setPreferredDevice(it) }
        try { t.setVolume(volumeGain) } catch (_: Throwable) {}

        t.play()
        track = t
        running = true
    }

    fun stop() {
        running = false
        try { track?.pause() } catch (_: Throwable) {}
        try { track?.flush() } catch (_: Throwable) {}
        try { track?.release() } catch (_: Throwable) {}
        track = null
        delayBuffer.clear()
    }

    fun setVolume(v: Float) {
        volumeGain = v.coerceIn(0f, 1f)
        try { track?.setVolume(volumeGain) } catch (_: Throwable) {}
    }

    fun setDelay(d: Int) {
        delayMs = d.coerceIn(0, 2000)
    }

    /**
     * 写入一帧 PCM。若启用了延时，则先入队等待；当队头字节满足延时后出队并写入 AudioTrack。
     */
    fun writePcm(bytes: ByteArray, offset: Int, length: Int) {
        if (!running) return
        val t = track ?: return
        val delayBytes = (sampleRate * frameBytes * delayMs / 1000)

        if (delayBytes <= 0) {
            try { t.write(bytes, offset, length, AudioTrack.WRITE_BLOCKING) } catch (e: Throwable) {
                Log.w(tag, "write failed: ${e.message}")
            }
            return
        }

        // 入队（按长度切片）
        val chunk = bytes.copyOfRange(offset, offset + length)
        if (!delayBuffer.offer(chunk)) {
            // 队列满，丢弃最旧数据避免无限增长
            delayBuffer.poll()
            delayBuffer.offer(chunk)
        }

        // 计算当前队列字节数，只输出超过延时部分
        var queued = 0
        for (c in delayBuffer) queued += c.size
        if (queued < delayBytes) return

        // 出队并写入
        while (running) {
            val pending = queued - delayBytes
            if (pending <= 0) break
            val head = delayBuffer.peek() ?: break
            if (head.size <= pending) {
                delayBuffer.poll()
                try { t.write(head, 0, head.size, AudioTrack.WRITE_BLOCKING) } catch (_: Throwable) { return }
                queued -= head.size
            } else {
                // 部分写入
                val part = head.copyOfRange(0, pending)
                val remain = head.copyOfRange(pending, head.size)
                delayBuffer.poll()
                delayBuffer.offerFirst(remain)
                try { t.write(part, 0, part.size, AudioTrack.WRITE_BLOCKING) } catch (_: Throwable) { return }
                queued -= pending
            }
        }
    }

    /** 是否实际可用（AudioTrack 创建成功）。 */
    fun isReady(): Boolean = running && track?.playState == AudioTrack.PLAYSTATE_PLAYING
}
