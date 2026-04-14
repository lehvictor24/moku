package com.mokuro.reader.ui

import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.method.LinkMovementMethod
import android.text.style.ClickableSpan
import android.text.style.ForegroundColorSpan
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.mokuro.reader.R
import com.mokuro.reader.databinding.BottomSheetDictBinding
import com.mokuro.reader.model.DictEntry
import com.mokuro.reader.util.AnkiManager
import com.mokuro.reader.util.Dictionary

class DictSheet : BottomSheetDialogFragment() {

    private var _binding: BottomSheetDictBinding? = null
    private val binding get() = _binding!!
    private var blockText: String = ""
    private var currentEntry: DictEntry? = null

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = BottomSheetDictBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        blockText = arguments?.getString(ARG_TEXT) ?: ""
        renderClickableText(blockText)

        binding.btnAddAnki.setOnClickListener { toggleAnki() }
    }

    private fun renderClickableText(text: String) {
        val accentColor = ContextCompat.getColor(requireContext(), R.color.accent)
        val tokens = Dictionary.tokenize(text)
        val spannable = SpannableStringBuilder()

        for ((word, hasEntry) in tokens) {
            val start = spannable.length
            spannable.append(word)
            val end = spannable.length
            if (hasEntry) {
                spannable.setSpan(
                    object : ClickableSpan() {
                        override fun onClick(widget: View) {
                            Dictionary.lookup(word)?.let { showEntry(it) }
                        }
                        override fun updateDrawState(ds: android.text.TextPaint) {
                            ds.color = accentColor
                            ds.isUnderlineText = false
                        }
                    },
                    start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                spannable.setSpan(ForegroundColorSpan(accentColor), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }

        binding.tvBlockText.text = spannable
        binding.tvBlockText.movementMethod = LinkMovementMethod.getInstance()
    }

    private fun showEntry(entry: DictEntry) {
        currentEntry = entry
        binding.dictCard.visibility = View.VISIBLE
        binding.tvDictWord.text    = entry.word
        binding.tvDictReading.text = "【${entry.reading}】"
        binding.tvCommon.visibility = if (entry.common) View.VISIBLE else View.GONE

        val freqPct = (entry.freq / 5000f * 100f).coerceIn(0f, 100f)
        binding.progressFreq.progress = freqPct.toInt()
        binding.tvFreq.text = "freq ${entry.freq}"

        val meaningsText = entry.meanings.take(3).joinToString("\n") { m ->
            "[${m.pos}]  ${m.en.take(4).joinToString("; ")}"
        }
        binding.tvMeanings.text = meaningsText

        updateAnkiButton(entry.word)
    }

    private fun updateAnkiButton(word: String) {
        val inDeck = AnkiManager.hasCard(requireContext(), word)
        binding.btnAddAnki.text = if (inDeck) "✓ In Anki deck" else "+ Add to Anki"
    }

    private fun toggleAnki() {
        val entry = currentEntry ?: return
        val ctx = requireContext()
        if (AnkiManager.hasCard(ctx, entry.word)) {
            AnkiManager.removeCard(ctx, entry.word)
            binding.btnAddAnki.text = "+ Add to Anki"
            Toast.makeText(ctx, "Removed from Anki deck", Toast.LENGTH_SHORT).show()
        } else {
            AnkiManager.addCard(ctx, entry)
            binding.btnAddAnki.text = "✓ In Anki deck"
            Toast.makeText(ctx, "Added to Anki deck", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    companion object {
        private const val ARG_TEXT = "block_text"

        fun newInstance(text: String): DictSheet {
            val sheet = DictSheet()
            sheet.arguments = Bundle().apply { putString(ARG_TEXT, text) }
            return sheet
        }
    }
}
