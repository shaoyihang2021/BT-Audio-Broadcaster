package com.example.bluaudiobroadcaster

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import com.example.bluaudiobroadcaster.bluetooth.BluetoothController
import com.example.bluaudiobroadcaster.bluetooth.BluetoothControllerProvider

/**
 * 应用入口，持有 [BluetoothController] 单例并初始化通知渠道。
 */
class App : Application(), BluetoothControllerProvider {

    override val bluetoothController: BluetoothController by lazy {
        BluetoothController(this)
    }

    override fun onCreate() {
        super.onCreate()
        createChannels()
        try {
            bluetoothController.refresh()
        } catch (_: Throwable) {}
    }

    private fun createChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_BROADCAST,
                getString(R.string.channel_broadcast),
                NotificationManager.IMPORTANCE_LOW
            ).apply { description = getString(R.string.channel_broadcast_desc) }
        )
    }

    companion object {
        const val CHANNEL_BROADCAST = "broadcast_service"
    }
}
