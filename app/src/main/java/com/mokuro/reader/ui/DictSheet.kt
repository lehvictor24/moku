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
import androidx.core.content.ContextCompat
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.mokuro.reader.R
import com.mokuro.reader.databinding.BottomSheetDictBinding
import com.mokuro.reader.model.DictEntry
import com.mokuro.reader.util.Dictionary
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.URL
import java.net.URLEncoder

class DictSheet : BottomSheetDialogFragment() {

    private var _binding: BottomSheetDictBinding? = null
    private val binding get() = _binding!!
    private var blockText: String = ""

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = BottomSheetDictBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        blockText = arguments?.getString(ARG_TEXT) ?: ""
        renderClickableText(blockText)
    }

    // Render tokenized text with clickable spans for dictionary words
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

        // Auto-translate context sentence
        binding.tvTranslation.text = "translating…"
        binding.tvTranslation.visibility = View.VISIBLE
        CoroutineScope(Dispatchers.Main).launch {
            val result = withContext(Dispatchers.IO) { translateMyMemory(blockText) }
            if (_binding != null) {
                binding.tvTranslation.text = result ?: "translation unavailable"
            }
        }
    }

    private fun translateMyMemory(text: String): String? {
        return try {
            val encoded = URLEncoder.encode(text.take(500), "UTF-8")
            val url = URL("https://api.mymemory.translated.net/get?q=$encoded&langpair=ja|en")
            val json = url.openConnection().apply {
                connectTimeout = 5000
                readTimeout = 8000
            }.getInputStream().bufferedReader().readText()
            val t = JSONObject(json).getJSONObject("responseData").getString("translatedText")
            if (t.isNotBlank() && !t.lowercase().contains("mymemory")) t else null
        } catch (_: Exception) { null }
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
