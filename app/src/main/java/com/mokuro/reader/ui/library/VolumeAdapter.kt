package com.mokuro.reader.ui.library

import android.graphics.Bitmap
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.mokuro.reader.databinding.ItemVolumeBinding
import com.mokuro.reader.model.VolumeListItem
import com.mokuro.reader.util.ImageStorage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class VolumeAdapter(
    private val onOpen: (String) -> Unit,
    private val onDelete: (String) -> Unit,
    private val onPairEn: (String) -> Unit,
    private val onUnpairEn: (String) -> Unit
) : ListAdapter<VolumeListItem, VolumeAdapter.VH>(DIFF) {

    inner class VH(val binding: ItemVolumeBinding) : RecyclerView.ViewHolder(binding.root) {
        private var thumbJob: Job? = null

        fun bind(item: VolumeListItem) {
            binding.tvTitle.text = item.title
            binding.tvVolume.text = item.volume
            binding.tvVolume.visibility = if (item.volume.isNotEmpty()) android.view.View.VISIBLE else android.view.View.GONE

            val progress = if (item.pageCount > 0)
                (item.lastPage.toFloat() / item.pageCount * 100).toInt() else 0
            binding.progressBar.progress = progress
            binding.tvPageNum.text = "p.${item.lastPage + 1} / ${item.pageCount}"

            binding.tvBmBadge.visibility = if (item.bookmarks.isNotEmpty()) android.view.View.VISIBLE else android.view.View.GONE
            binding.tvBmBadge.text = "🔖 ${item.bookmarks.size}"

            binding.tvEnBadge.visibility = if (item.pairedEnIds.isNotEmpty()) android.view.View.VISIBLE else android.view.View.GONE

            if (item.pairedEnIds.isNotEmpty()) {
                val info = if (item.pairedEnIds.size == 1)
                    "EN → ${item.pairedEnTitles.firstOrNull() ?: "?"}"
                else
                    "EN → ${item.pairedEnIds.size} chapters"
                binding.tvPairedEn.text = info
                binding.tvPairedEn.visibility = android.view.View.VISIBLE
                binding.btnPairEn.text = "Edit EN"
                binding.btnUnpairEn.visibility = android.view.View.VISIBLE
            } else {
                binding.tvPairedEn.visibility = android.view.View.GONE
                binding.btnPairEn.text = "+ Pair EN"
                binding.btnUnpairEn.visibility = android.view.View.GONE
            }

            // Cover image
            binding.imgCover.setImageResource(android.R.drawable.ic_menu_gallery)
            thumbJob?.cancel()
            val path = item.coverPath
            if (path != null) {
                thumbJob = CoroutineScope(Dispatchers.Main).launch {
                    val bmp: Bitmap? = withContext(Dispatchers.IO) {
                        ImageStorage.loadThumbnail(path, 160)
                    }
                    binding.imgCover.setImageBitmap(bmp)
                }
            }

            binding.root.setOnClickListener { onOpen(item.id) }
            binding.btnDelete.setOnClickListener { onDelete(item.id) }
            binding.btnPairEn.setOnClickListener { onPairEn(item.id) }
            binding.btnUnpairEn.setOnClickListener { onUnpairEn(item.id) }
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
        VH(ItemVolumeBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: VH, position: Int) =
        holder.bind(getItem(position))

    companion object {
        val DIFF = object : DiffUtil.ItemCallback<VolumeListItem>() {
            override fun areItemsTheSame(a: VolumeListItem, b: VolumeListItem) = a.id == b.id
            override fun areContentsTheSame(a: VolumeListItem, b: VolumeListItem) = a == b
        }
    }
}
