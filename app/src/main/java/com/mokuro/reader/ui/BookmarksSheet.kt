package com.mokuro.reader.ui

import android.graphics.Bitmap
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.mokuro.reader.R
import com.mokuro.reader.databinding.BottomSheetBookmarksBinding
import com.mokuro.reader.model.Bookmark
import com.mokuro.reader.ui.reader.ReaderViewModel
import com.mokuro.reader.util.ImageStorage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class BookmarksSheet : BottomSheetDialogFragment() {

    private var _binding: BottomSheetBookmarksBinding? = null
    private val binding get() = _binding!!
    private lateinit var vm: ReaderViewModel

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = BottomSheetBookmarksBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val adapter = BookmarkAdapter(
            onJump = { page ->
                vm.goToPage(page)
                dismiss()
            },
            onDelete = { page -> vm.removeBookmark(page) }
        )
        binding.rvBookmarks.layoutManager = LinearLayoutManager(requireContext())
        binding.rvBookmarks.adapter = adapter

        binding.btnAddBookmark.setOnClickListener {
            vm.addBookmark(null)
            dismiss()
        }

        vm.bookmarks.observe(viewLifecycleOwner) { bms ->
            adapter.submitList(bms)
            binding.tvNoBm.visibility = if (bms.isEmpty()) View.VISIBLE else View.GONE
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    // ── Inner adapter ─────────────────────────────────────────────────────────

    inner class BookmarkAdapter(
        private val onJump: (Int) -> Unit,
        private val onDelete: (Int) -> Unit
    ) : RecyclerView.Adapter<BookmarkAdapter.VH>() {

        private var items: List<Bookmark> = emptyList()

        fun submitList(list: List<Bookmark>) {
            items = list
            notifyDataSetChanged()
        }

        inner class VH(view: View) : RecyclerView.ViewHolder(view) {
            val thumb: ImageView  = view.findViewById(R.id.img_bm_thumb)
            val tvPage: TextView  = view.findViewById(R.id.tv_bm_page)
            val tvDate: TextView  = view.findViewById(R.id.tv_bm_date)
            val btnDel: View      = view.findViewById(R.id.btn_bm_delete)
            private var job: Job? = null

            fun bind(bm: Bookmark) {
                tvPage.text = "Page ${bm.page + 1}"
                tvDate.text = bm.date
                thumb.setImageResource(android.R.drawable.ic_menu_report_image)
                job?.cancel()
                bm.thumbPath?.let { path ->
                    job = CoroutineScope(Dispatchers.Main).launch {
                        val bmp: Bitmap? = withContext(Dispatchers.IO) {
                            ImageStorage.loadThumbnail(path, 80)
                        }
                        thumb.setImageBitmap(bmp)
                    }
                }
                itemView.setOnClickListener { onJump(bm.page) }
                btnDel.setOnClickListener { onDelete(bm.page) }
            }
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            VH(LayoutInflater.from(parent.context).inflate(R.layout.item_bookmark, parent, false))

        override fun onBindViewHolder(holder: VH, position: Int) = holder.bind(items[position])
        override fun getItemCount() = items.size
    }

    companion object {
        fun newInstance(vm: ReaderViewModel): BookmarksSheet {
            val sheet = BookmarksSheet()
            sheet.vm = vm
            return sheet
        }
    }
}
