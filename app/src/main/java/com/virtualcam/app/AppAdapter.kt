package com.virtualcam.app

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.virtualcam.app.databinding.ItemTargetAppBinding

class AppAdapter(
    private var items: List<TargetAppItem>,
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
            btnLaunchApp.setOnClickListener { onLaunchApp(item) }
        }
    }

    override fun getItemCount(): Int = items.size

    fun updateData(newItems: List<TargetAppItem>) {
        items = newItems
        notifyDataSetChanged()
    }
}
