package com.mokuro.reader.ui.sync

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.mokuro.reader.databinding.ItemAnchorBinding
import com.mokuro.reader.model.SyncAnchor

class AnchorAdapter(
    private val onDelete: (Int) -> Unit  // passes list index
) : ListAdapter<SyncAnchor, AnchorAdapter.VH>(DIFF) {

    inner class VH(val binding: ItemAnchorBinding) : RecyclerView.ViewHolder(binding.root) {
        fun bind(anchor: SyncAnchor, index: Int) {
            binding.tvJpPage.text = "JP ${anchor.jp + 1}"
            binding.tvEnPage.text = "EN ${anchor.en + 1}"
            binding.btnDelete.setOnClickListener { onDelete(index) }
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
        VH(ItemAnchorBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: VH, position: Int) =
        holder.bind(getItem(position), position)

    companion object {
        val DIFF = object : DiffUtil.ItemCallback<SyncAnchor>() {
            override fun areItemsTheSame(a: SyncAnchor, b: SyncAnchor) = a == b
            override fun areContentsTheSame(a: SyncAnchor, b: SyncAnchor) = a == b
        }
    }
}
