package com.example.bluaudiobroadcaster.ui

import android.annotation.SuppressLint
import android.content.res.ColorStateList
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.example.bluaudiobroadcaster.R
import com.example.bluaudiobroadcaster.databinding.ItemDeviceBinding
import com.example.bluaudiobroadcaster.model.ConnectionState
import com.example.bluaudiobroadcaster.model.DeviceCategory
import com.example.bluaudiobroadcaster.model.DeviceItem

/**
 * 设备列表适配器：
 *  - 多选（[DeviceItem.selected]）
 *  - 每项独立音量/延时滑块
 *  - 连接/断开按钮
 *
 * 通过 [DeviceActionListener] 把用户操作回调给 Activity/Controller。
 */
class DeviceListAdapter(
    private val listener: DeviceActionListener,
) : ListAdapter<DeviceItem, DeviceListAdapter.DeviceVH>(DIFF) {

    interface DeviceActionListener {
        fun onSelectionToggled(item: DeviceItem, selected: Boolean)
        fun onConnectClicked(item: DeviceItem)
        fun onVolumeChanged(item: DeviceItem, volume: Float)
        fun onDelayChanged(item: DeviceItem, delayMs: Int)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): DeviceVH {
        val binding = ItemDeviceBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return DeviceVH(binding)
    }

    override fun onBindViewHolder(holder: DeviceVH, position: Int) {
        holder.bind(getItem(position))
    }

    inner class DeviceVH(private val binding: ItemDeviceBinding) :
        RecyclerView.ViewHolder(binding.root) {

        @SuppressLint("ClickableViewAccessibility")
        fun bind(item: DeviceItem) {
            val ctx = binding.root.context

            binding.tvName.text = item.name
            binding.tvAddress.text = item.address

            // 分类 chip
            val (catText, catBgColor, catTextColor) = when (item.category) {
                DeviceCategory.A2DP_SINK -> Triple(
                    ctx.getString(R.string.category_a2dp),
                    R.color.chip_a2dp,
                    R.color.chip_text_a2dp
                )
                DeviceCategory.HEADSET -> Triple(
                    ctx.getString(R.string.category_headset),
                    R.color.chip_headset,
                    R.color.chip_text_headset
                )
                DeviceCategory.OTHER -> Triple(
                    ctx.getString(R.string.category_other),
                    R.color.chip_other,
                    R.color.chip_text_other
                )
            }
            binding.chipCategory.text = catText
            binding.chipCategory.chipBackgroundColor = ColorStateList.valueOf(
                ContextCompat.getColor(ctx, catBgColor)
            )
            binding.chipCategory.setTextColor(ContextCompat.getColor(ctx, catTextColor))

            // 状态
            val (stateText, stateColor) = when (item.state) {
                ConnectionState.CONNECTED -> ctx.getString(R.string.state_connected) to R.color.status_connected
                ConnectionState.CONNECTING -> ctx.getString(R.string.state_connecting) to R.color.status_connecting
                ConnectionState.DISCONNECTED -> ctx.getString(R.string.state_disconnected) to R.color.status_disconnected
            }
            binding.tvState.text = stateText
            binding.stateDot.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(ctx, stateColor)
            )
            binding.btnConnect.text = if (item.state == ConnectionState.CONNECTED)
                ctx.getString(R.string.state_disconnected) else ctx.getString(R.string.state_connected)

            // 选择
            binding.cbSelected.setOnCheckedChangeListener(null)
            binding.cbSelected.isChecked = item.selected
            binding.root.strokeWidth = if (item.selected) 2 else 0
            binding.cbSelected.setOnCheckedChangeListener { _, isChecked ->
                listener.onSelectionToggled(item, isChecked)
            }

            // 音量
            binding.seekVolume.progress = (item.volumeGain * 100).toInt()
            binding.tvVolumeValue.text = "${(item.volumeGain * 100).toInt()}%"
            binding.seekVolume.setOnSeekBarChangeListener(
                simpleSeekListener { progress, fromUser ->
                    if (fromUser) {
                        binding.tvVolumeValue.text = "$progress%"
                        listener.onVolumeChanged(item, progress / 100f)
                    }
                }
            )

            // 延时（最大 1000ms）
            binding.seekDelay.progress = item.delayMs.coerceAtMost(1000)
            binding.tvDelayValue.text = "${item.delayMs}ms"
            binding.seekDelay.setOnSeekBarChangeListener(
                simpleSeekListener { progress, fromUser ->
                    if (fromUser) {
                        binding.tvDelayValue.text = "${progress}ms"
                        listener.onDelayChanged(item, progress)
                    }
                }
            )

            // 连接按钮
            binding.btnConnect.setOnClickListener { listener.onConnectClicked(item) }
        }

        private fun simpleSeekListener(onChange: (Int, Boolean) -> Unit) =
            object : android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                    onChange(progress, fromUser)
                }
                override fun onStartTrackingTouch(seekBar: android.widget.SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: android.widget.SeekBar?) {}
            }
    }

    companion object {
        val DIFF = object : DiffUtil.ItemCallback<DeviceItem>() {
            override fun areItemsTheSame(oldItem: DeviceItem, newItem: DeviceItem): Boolean =
                oldItem.address == newItem.address

            override fun areContentsTheSame(oldItem: DeviceItem, newItem: DeviceItem): Boolean =
                oldItem == newItem
        }
    }
}
