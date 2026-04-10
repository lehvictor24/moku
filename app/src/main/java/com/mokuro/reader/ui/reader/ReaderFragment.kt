package com.mokuro.reader.ui.reader

import android.graphics.Bitmap
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.method.LinkMovementMethod
import android.text.style.ClickableSpan
import android.text.style.ForegroundColorSpan
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.view.doOnLayout
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.navigation.fragment.findNavController
import com.google.gson.Gson
import com.mokuro.reader.R
import com.mokuro.reader.databinding.FragmentReaderBinding
import com.mokuro.reader.model.TextBlock
import com.mokuro.reader.ui.BookmarksSheet
import com.mokuro.reader.ui.DictSheet
import com.mokuro.reader.util.ImageStorage
import com.mokuro.reader.util.SyncStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

class ReaderFragment : Fragment() {

    private var _binding: FragmentReaderBinding? = null
    private val binding get() = _binding!!
    private val vm: ReaderViewModel by viewModels()
    private val gson = Gson()

    // Touch tracking
    private var touchStartX = 0f
    private var touchStartY = 0f
    private val SWIPE_THRESHOLD = 60f
    private val TAP_THRESHOLD   = 14f

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentReaderBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val volumeId = requireArguments().getString("volumeId") ?: return
        vm.loadVolume(volumeId)

        // Position EN pane off-screen below page_area until height is known
        binding.pageArea.doOnLayout {
            val h = it.height.toFloat()
            binding.paneEn.translationY = h
        }

        setupObservers()
        setupTouchHandler()
        setupButtons()
    }

    // ── Observers ─────────────────────────────────────────────────────────────

    private fun setupObservers() {
        vm.title.observe(viewLifecycleOwner) { binding.tvReaderTitle.text = it }

        vm.currentPage.observe(viewLifecycleOwner) { page ->
            renderJpPage(page)
            updatePageNum(page)
            updateNavButtons(page)
            updateBmButton()
            if (vm.currentLang.value == Lang.EN) renderEnPage()
        }

        vm.currentLang.observe(viewLifecycleOwner) { lang ->
            animateLangSwitch(lang)
            binding.btnLang.text = if (lang == Lang.JP) "↕ EN" else "↕ JP"
            if (lang == Lang.EN) renderEnPage()
        }

        vm.ocrEnabled.observe(viewLifecycleOwner) { enabled ->
            binding.ocrOverlay.ocrEnabled = enabled
            binding.btnOcr.text = if (enabled) "文 ON" else "文 OFF"
        }

        vm.rtlMode.observe(viewLifecycleOwner) { rtl ->
            binding.btnDir.text = if (rtl) "RTL" else "LTR"
            updateNavButtons(vm.currentPage.value ?: 0)
        }

        vm.hasEnVolume.observe(viewLifecycleOwner) { has ->
            binding.btnLang.visibility   = if (has) View.VISIBLE else View.GONE
            binding.syncStrip.visibility = if (has) View.VISIBLE else View.GONE
            if (has) {
                binding.swipeHint.visibility = View.VISIBLE
                binding.swipeHint.animate()
                    .setStartDelay(2600).alpha(0f)
                    .withEndAction { binding.swipeHint.visibility = View.GONE }
                    .start()
            }
        }

        vm.syncResult.observe(viewLifecycleOwner) { result ->
            if (result == null) return@observe
            val jp = (vm.currentPage.value ?: 0) + 1
            val en = result.en + 1
            val statusStr = result.status.name.lowercase()
            binding.tvSyncLabel.text = "JP p.$jp ↔ EN p.$en · $statusStr"
            val dotColor = when (result.status) {
                SyncStatus.ANCHORED     -> ContextCompat.getColor(requireContext(), R.color.accent3)
                SyncStatus.INTERPOLATED -> ContextCompat.getColor(requireContext(), R.color.accent4)
                SyncStatus.UNSYNCED     -> ContextCompat.getColor(requireContext(), R.color.text_dim)
            }
            binding.syncDot.setBackgroundColor(dotColor)
        }

        vm.bookmarks.observe(viewLifecycleOwner) { updateBmButton() }

        vm.toastMessage.observe(viewLifecycleOwner) { msg ->
            if (msg != null) {
                Toast.makeText(requireContext(), msg, Toast.LENGTH_SHORT).show()
                vm.toastMessage.value = null
            }
        }
    }

    // ── Language animation (two-pane translateY) ──────────────────────────────

    private fun animateLangSwitch(lang: Lang, animate: Boolean = true) {
        val h = binding.pageArea.height.toFloat()
        val jpTo = if (lang == Lang.JP) 0f else -h
        val enTo = if (lang == Lang.JP) h  else 0f
        if (animate && h > 0) {
            binding.paneJp.animate().translationY(jpTo).setDuration(280).start()
            binding.paneEn.animate().translationY(enTo).setDuration(280).start()
        } else {
            binding.paneJp.translationY = jpTo
            binding.paneEn.translationY = enTo
        }
    }

    // ── Page rendering ────────────────────────────────────────────────────────

    private fun renderJpPage(page: Int) {
        val mangaPage = vm.getJpPage(page) ?: return
        binding.ocrOverlay.clearBlocks()
        binding.imgJp.setImageBitmap(null)

        CoroutineScope(Dispatchers.Main).launch {
            val bmp: Bitmap? = withContext(Dispatchers.IO) {
                mangaPage.imgFilePath?.let { ImageStorage.loadBitmap(it) }
            }
            if (_binding == null) return@launch
            binding.imgJp.setImageBitmap(bmp)
            binding.ocrOverlay.post {
                binding.ocrOverlay.setBlocks(mangaPage.blocks, mangaPage.width, mangaPage.height)
            }
        }
    }

    private fun renderEnPage() {
        val enPage = vm.getEnPage()
        if (enPage == null) {
            binding.tvEnPlaceholder.visibility = View.VISIBLE
            binding.imgEn.setImageBitmap(null)
            return
        }
        binding.tvEnPlaceholder.visibility = View.GONE
        CoroutineScope(Dispatchers.Main).launch {
            val bmp: Bitmap? = withContext(Dispatchers.IO) {
                enPage.imgFilePath?.let { ImageStorage.loadBitmap(it) }
            }
            if (_binding == null) return@launch
            binding.imgEn.setImageBitmap(bmp)
            val enIdx   = vm.currentEnPage
            val enTotal = vm.enPages.value?.size ?: 0
            binding.tvEnPageNum.text = "EN p.${enIdx + 1} / $enTotal"
        }
    }

    // ── Touch handling ────────────────────────────────────────────────────────

    private fun setupTouchHandler() {
        binding.pageArea.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    touchStartX = event.x
                    touchStartY = event.y
                    true
                }
                MotionEvent.ACTION_UP -> {
                    val dx = event.x - touchStartX
                    val dy = event.y - touchStartY
                    when {
                        abs(dx) < TAP_THRESHOLD && abs(dy) < TAP_THRESHOLD -> {
                            // Tap: check OCR block hit first
                            val tapped = binding.ocrOverlay.tapAt(event.x, event.y)
                            if (tapped) {
                                val block = binding.ocrOverlay.hitTest(event.x, event.y)
                                    ?: return@setOnTouchListener true
                                showDictSheet(block)
                            } else {
                                binding.ocrOverlay.hideAllRevealed()
                            }
                        }
                        abs(dy) > abs(dx) && abs(dy) > SWIPE_THRESHOLD && vm.hasEnVolume.value == true -> {
                            vm.setLang(if (dy < 0) Lang.EN else Lang.JP)
                        }
                        abs(dx) > SWIPE_THRESHOLD -> {
                            if (dx > 0) vm.prevPage() else vm.nextPage()
                        }
                    }
                    true
                }
                else -> true
            }
        }
    }

    // ── Buttons ───────────────────────────────────────────────────────────────

    private fun setupButtons() {
        binding.btnBack.setOnClickListener { findNavController().popBackStack() }
        binding.btnOcr.setOnClickListener  { vm.toggleOcr() }
        binding.btnDir.setOnClickListener  { vm.toggleRtl() }
        binding.btnLang.setOnClickListener { vm.toggleLang() }
        binding.btnPrev.setOnClickListener { vm.prevPage() }
        binding.btnNext.setOnClickListener { vm.nextPage() }

        binding.btnBookmark.setOnClickListener { vm.addBookmark(null) }
        binding.btnBookmarkPanel.setOnClickListener { showBookmarksSheet() }

        binding.btnSyncEdit.setOnClickListener {
            val volumeId = requireArguments().getString("volumeId") ?: return@setOnClickListener
            val jpCount  = vm.jpPages.value?.size ?: 0
            val enCount  = vm.enPages.value?.size ?: 0
            val anchorsJson = gson.toJson(vm.getCurrentAnchors())
            val bundle = Bundle().apply {
                putString("volumeId", volumeId)
                putInt("currentPage", vm.currentPage.value ?: 0)
                putString("anchorsJson", anchorsJson)
                putInt("jpPageCount", jpCount)
                putInt("enPageCount", enCount)
            }
            findNavController().navigate(R.id.action_reader_to_sync, bundle)
        }
    }

    // ── UI helpers ────────────────────────────────────────────────────────────

    private fun updatePageNum(page: Int) {
        val total = vm.jpPages.value?.size ?: 0
        binding.tvPageNum.text = "${page + 1} / $total"
    }

    private fun updateNavButtons(page: Int) {
        val total = vm.jpPages.value?.size ?: 1
        val rtl   = vm.rtlMode.value ?: true
        val atStart = if (rtl) page >= total - 1 else page <= 0
        val atEnd   = if (rtl) page <= 0          else page >= total - 1
        binding.btnPrev.isEnabled = !atStart
        binding.btnNext.isEnabled = !atEnd
        binding.btnPrev.text = if (rtl) "次 →" else "← 前"
        binding.btnNext.text = if (rtl) "← 前" else "次 →"
    }

    private fun updateBmButton() {
        binding.btnBookmark.alpha = if (vm.isCurrentPageBookmarked()) 1f else 0.4f
    }

    private fun showBookmarksSheet() {
        BookmarksSheet.newInstance(vm).show(childFragmentManager, "bookmarks")
    }

    private fun showDictSheet(block: TextBlock) {
        DictSheet.newInstance(block.text).show(childFragmentManager, "dict")
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
