package com.virtualcam.app

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.virtualcam.app.databinding.ItemTargetAppBinding

class AppAdapter(
    private var items: List<TargetAppItem>,
    private val onToggleSelected: (TargetAppItem, Boolean) -> Unit,
    private val onToggleKillCamera: (TargetAppItem, Boolean) -> Unit,
    private val onLaunchApp: (TargetAppItem) -> Unit
) : RecyclerView.Adapter<AppAdapter.ViewHolder>() {

    inner class ViewHolder(val binding: ItemTargetAppBinding) :
        RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemTargetAppBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val item = items[position]
        with(holder.binding) {
            tvAppName.text = item.label
            tvPackageName.text = item.packageName

            cbSelectApp.setOnCheckedChangeListener(null)
            cbSelectApp.isChecked = item.isSelected
            cbSelectApp.setOnCheckedChangeListener { _, isChecked ->
                item.isSelected = isChecked
                onToggleSelected(item, isChecked)
            }

            switchKillCamera.setOnCheckedChangeListener(null)
            switchKillCamera.isChecked = item.isCameraKilled
            switchKillCamera.text = if (item.isCameraKilled) "OBS On" else "Real Cam"
            switchKillCamera.setOnCheckedChangeListener { _, isChecked ->
                item.isCameraKilled = isChecked
                if (isChecked) item.isSelected = true
                switchKillCamera.text = if (isChecked) "OBS On" else "Real Cam"
                onToggleKillCamera(item, isChecked)
            }

            btnLaunchApp.setOnClickListener {
                onLaunchApp(item)
            }
        }
    }

    override fun getItemCount(): Int = items.size

    fun updateData(newItems: List<TargetAppItem>) {
        items = newItems
        notifyDataSetChanged()
    }
}
