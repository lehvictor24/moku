package com.mokuro.reader.ui.sync

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.navigation.fragment.findNavController
import androidx.recyclerview.widget.LinearLayoutManager
import com.mokuro.reader.databinding.FragmentSyncEditorBinding
import com.mokuro.reader.model.SyncAnchor
import com.mokuro.reader.util.SyncStatus
import com.google.gson.Gson

class SyncEditorFragment : Fragment() {

    private var _binding: FragmentSyncEditorBinding? = null
    private val binding get() = _binding!!
    private val vm: SyncEditorViewModel by viewModels()
    private val gson = Gson()

    private lateinit var anchorAdapter: AnchorAdapter

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentSyncEditorBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val volumeId  = requireArguments().getString("volumeId") ?: return
        val currentPg = requireArguments().getInt("currentPage", 0)
        val anchorsJson = requireArguments().getString("anchorsJson", "[]")
        val jpCount   = requireArguments().getInt("jpPageCount", 0)
        val enCount   = requireArguments().getInt("enPageCount", 0)

        val anchors = try {
            gson.fromJson(anchorsJson, Array<SyncAnchor>::class.java)?.toList() ?: emptyList()
        } catch (_: Exception) { emptyList() }

        vm.load(volumeId, currentPg, anchors, jpCount, enCount)

        anchorAdapter = AnchorAdapter { index -> vm.removeAnchor(index) }
        binding.rvAnchors.layoutManager = LinearLayoutManager(requireContext())
        binding.rvAnchors.adapter = anchorAdapter

        // Pre-fill inputs
        binding.etJpPage.setText((currentPg + 1).toString())
        val resolvedEn = vm.resolveCurrentPreview(currentPg + 1)
        binding.etEnPage.setText((resolvedEn.en + 1).toString())

        setupObservers()
        setupButtons()
    }

    private fun setupObservers() {
        vm.workingAnchors.observe(viewLifecycleOwner) { anchors ->
            anchorAdapter.submitList(anchors)
            binding.tvNoAnchors.visibility = if (anchors.isEmpty()) View.VISIBLE else View.GONE
        }

        vm.previewRows.observe(viewLifecycleOwner) { rows ->
            val sb = StringBuilder()
            for (row in rows) {
                val marker = if (row.isCurrent) "▶ " else "   "
                val statusLabel = when (row.syncResult.status) {
                    SyncStatus.ANCHORED     -> "[anchored]"
                    SyncStatus.INTERPOLATED -> "[interp]"
                    SyncStatus.UNSYNCED     -> "[unsynced]"
                }
                sb.appendLine("${marker}JP ${row.jpPage + 1}  ↔  EN ${row.enPage + 1}  $statusLabel")
            }
            binding.tvPreview.text = sb.toString().trimEnd()
        }

        vm.toastMessage.observe(viewLifecycleOwner) { msg ->
            if (msg != null) {
                Toast.makeText(requireContext(), msg, Toast.LENGTH_SHORT).show()
                vm.toastMessage.value = null
            }
        }
    }

    private fun setupButtons() {
        binding.btnBack.setOnClickListener { findNavController().popBackStack() }

        binding.btnSave.setOnClickListener {
            vm.save()
            findNavController().popBackStack()
        }

        binding.btnJpMinus.setOnClickListener { stepInput(binding.etJpPage, -1) }
        binding.btnJpPlus.setOnClickListener  { stepInput(binding.etJpPage,  1) }
        binding.btnEnMinus.setOnClickListener { stepInput(binding.etEnPage, -1) }
        binding.btnEnPlus.setOnClickListener  { stepInput(binding.etEnPage,  1) }

        binding.btnAddAnchor.setOnClickListener {
            val jp = binding.etJpPage.text.toString().toIntOrNull() ?: 1
            val en = binding.etEnPage.text.toString().toIntOrNull() ?: 1
            vm.addAnchor(jp, en)
        }
    }

    private fun stepInput(et: android.widget.EditText, delta: Int) {
        val cur = et.text.toString().toIntOrNull() ?: 1
        et.setText(maxOf(1, cur + delta).toString())
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
