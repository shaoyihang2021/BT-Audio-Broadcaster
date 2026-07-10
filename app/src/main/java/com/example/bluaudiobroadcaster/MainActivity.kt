package com.example.bluaudiobroadcaster

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.example.bluaudiobroadcaster.audio.AudioRouteService
import com.example.bluaudiobroadcaster.audio.BroadcastState
import com.example.bluaudiobroadcaster.bluetooth.BluetoothController
import com.example.bluaudiobroadcaster.databinding.ActivityMainBinding
import com.example.bluaudiobroadcaster.model.DeviceItem
import com.example.bluaudiobroadcaster.ui.DeviceListAdapter
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var bluetooth: BluetoothController
    private lateinit var adapter: DeviceListAdapter

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            AudioRouteService.startWithProjection(this, result.resultCode, result.data!!)
        } else {
            Toast.makeText(this, R.string.prompt_capture_permission, Toast.LENGTH_LONG).show()
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ -> /* UI 自适应 */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        bluetooth = try {
            (application as App).bluetoothController
        } catch (e: Throwable) {
            Toast.makeText(this, "初始化失败: ${e.message}", Toast.LENGTH_LONG).show()
            finish()
            return
        }

        adapter = DeviceListAdapter(object : DeviceListAdapter.DeviceActionListener {
            override fun onSelectionToggled(item: DeviceItem, selected: Boolean) {
                bluetooth.toggleSelection(item.address, selected)
                refreshButtonStates()
            }

            override fun onConnectClicked(item: DeviceItem) {
                bluetooth.toggleConnect(item.address)
            }

            override fun onVolumeChanged(item: DeviceItem, volume: Float) {
                bluetooth.updateVolume(item.address, volume)
            }

            override fun onDelayChanged(item: DeviceItem, delayMs: Int) {
                bluetooth.updateDelay(item.address, delayMs)
            }
        })
        binding.rvDevices.layoutManager = LinearLayoutManager(this)
        binding.rvDevices.adapter = adapter

        binding.btnScan.setOnClickListener {
            if (!ensureBluetoothEnabled()) return@setOnClickListener
            if (bluetooth.startDiscovery()) {
                Toast.makeText(this, "正在扫描…", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "扫描启动失败，请检查权限", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnPlayPause.setOnClickListener { onPlayPauseClicked() }
        binding.btnStop.setOnClickListener {
            AudioRouteService.sendAction(this, AudioRouteService.ACTION_STOP)
        }

        observe()
        requestRuntimePermissionsIfNeeded()
    }

    override fun onResume() {
        super.onResume()
        bluetooth.refresh()
        ensureBluetoothEnabled()
    }

    // ---------------------------------------------------------------- observation

    private fun observe() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { bluetooth.devices.collectLatest { list ->
                    adapter.submitList(list)
                    binding.tvEmpty.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
                    refreshButtonStates()
                } }
                launch { bluetooth.bluetoothEnabled.collectLatest { enabled ->
                    if (!enabled) {
                        Toast.makeText(this@MainActivity, R.string.prompt_enable_bluetooth, Toast.LENGTH_SHORT).show()
                    }
                } }
                launch { BroadcastState.playing.collectLatest { playing ->
                    binding.btnPlayPause.text = getString(if (playing) R.string.action_pause else R.string.action_play)
                    binding.btnPlayPause.setIconResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play)
                    binding.btnStop.isEnabled = BroadcastState.capturing.value
                    updateMasterStatusDot()
                } }
                launch { BroadcastState.capturing.collectLatest { capturing ->
                    binding.btnStop.isEnabled = capturing
                    binding.btnPlayPause.isEnabled = true
                    updateMasterStatusDot()
                } }
                launch { BroadcastState.activeCount.collectLatest { count ->
                    binding.tvActiveCount.text = "已激活 $count 个设备"
                    updateMasterStatusDot()
                } }
                launch { BroadcastState.legacyMode.collectLatest { legacy ->
                    binding.tvLegacyTip.visibility = if (legacy) View.VISIBLE else View.GONE
                } }
                launch { BroadcastState.message.collectLatest { msg ->
                    if (!msg.isNullOrEmpty()) {
                        Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                        BroadcastState.postMessage(null)
                    }
                } }
            }
        }
    }

    private fun updateMasterStatusDot() {
        val playing = BroadcastState.playing.value
        val capturing = BroadcastState.capturing.value
        val color = when {
            playing -> R.color.status_connected
            capturing -> R.color.status_connecting
            else -> R.color.status_disconnected
        }
        binding.masterStateDot.backgroundTintList =
            android.content.res.ColorStateList.valueOf(
                ContextCompat.getColor(this, color)
            )
        binding.tvBroadcastStatus.text = when {
            playing -> getString(R.string.broadcast_active)
            capturing -> getString(R.string.broadcast_idle)
            else -> getString(R.string.broadcast_idle)
        }
    }

    private fun refreshButtonStates() {
        val hasSelected = bluetooth.devices.value.any { it.selected }
        if (!BroadcastState.capturing.value) {
            binding.btnPlayPause.isEnabled = hasSelected
        }
    }

    // ---------------------------------------------------------------- play/pause flow

    private fun onPlayPauseClicked() {
        if (BroadcastState.capturing.value) {
            // 已在广播，切换播放/暂停
            val action = if (BroadcastState.playing.value)
                AudioRouteService.ACTION_PAUSE else AudioRouteService.ACTION_PLAY
            AudioRouteService.sendAction(this, action)
            return
        }

        val selected = bluetooth.devices.value.filter { it.selected }
        if (selected.isEmpty()) {
            Toast.makeText(this, R.string.prompt_no_devices, Toast.LENGTH_LONG).show()
            return
        }
        if (selected.any { it.state != com.example.bluaudiobroadcaster.model.ConnectionState.CONNECTED }) {
            MaterialAlertDialogBuilder(this)
                .setTitle("提示")
                .setMessage("所选设备中存在未连接项，未连接设备将被忽略。继续？")
                .setNegativeButton("取消", null)
                .setPositiveButton("继续") { _, _ -> requestMediaProjection() }
                .show()
            return
        }
        requestMediaProjection()
    }

    private fun requestMediaProjection() {
        // 录音权限（旧版本回退需要）
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED
            ) {
                permissionLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
                return
            }
        }
        val mgr = getSystemService(MediaProjectionManager::class.java)
        if (mgr == null) {
            Toast.makeText(this, R.string.toast_legacy_mode, Toast.LENGTH_LONG).show()
            return
        }
        projectionLauncher.launch(mgr.createScreenCaptureIntent())
    }

    // ---------------------------------------------------------------- bluetooth enable & permissions

    private fun ensureBluetoothEnabled(): Boolean {
        if (!bluetooth.isBluetoothSupported()) {
            Toast.makeText(this, "设备不支持蓝牙", Toast.LENGTH_SHORT).show()
            return false
        }
        if (!bluetooth.isEnabled()) {
            val enableIntent = Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT)
                        == PackageManager.PERMISSION_GRANTED) {
                        startActivity(enableIntent)
                    } else {
                        permissionLauncher.launch(arrayOf(Manifest.permission.BLUETOOTH_CONNECT))
                        Toast.makeText(this, "请先授予蓝牙连接权限", Toast.LENGTH_SHORT).show()
                        return false
                    }
                } else {
                    startActivity(enableIntent)
                }
            } catch (_: Throwable) {
                try {
                    startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
                } catch (_: Throwable) {}
            }
            return false
        }
        return true
    }

    private fun requestRuntimePermissionsIfNeeded() {
        val needed = mutableListOf<String>()

        // 蓝牙扫描/连接权限（API 31+）
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            needed += arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.BLUETOOTH_ADVERTISE,
            )
        }
        // 旧版本需要位置权限才能扫描
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            needed += arrayOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION,
            )
        }
        // 通知权限（API 33+）
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            needed += Manifest.permission.POST_NOTIFICATIONS
        }
        // 录音权限（旧版本回退方案）
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            needed += Manifest.permission.RECORD_AUDIO
        }

        val toRequest = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (toRequest.isNotEmpty()) {
            permissionLauncher.launch(toRequest.toTypedArray())
        }
    }
}

// 延迟引用，避免循环依赖：BluetoothController 扩展方法封装在 controller 类中
private fun BluetoothController.toggleSelection(address: String, selected: Boolean) {
    val list = devices.value.toMutableList()
    val idx = list.indexOfFirst { it.address == address }
    if (idx < 0) return
    list[idx] = list[idx].copySelected(selected)
    updateDevices(list)
}

private fun BluetoothController.toggleConnect(address: String) {
    val list = devices.value
    val item = list.firstOrNull { it.address == address } ?: return
    when (item.state) {
        com.example.bluaudiobroadcaster.model.ConnectionState.CONNECTED -> disconnectA2dp(item)
        else -> connectA2dp(item)
    }
}

private fun BluetoothController.updateVolume(address: String, volume: Float) {
    val list = devices.value.toMutableList()
    val idx = list.indexOfFirst { it.address == address }
    if (idx < 0) return
    list[idx] = list[idx].copyVolume(volume)
    updateDevices(list)
}

private fun BluetoothController.updateDelay(address: String, delayMs: Int) {
    val list = devices.value.toMutableList()
    val idx = list.indexOfFirst { it.address == address }
    if (idx < 0) return
    list[idx] = list[idx].copyDelay(delayMs)
    updateDevices(list)
}
