package com.mokuro.reader.ui.library

import android.app.AlertDialog
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.navigation.fragment.findNavController
import androidx.recyclerview.widget.LinearLayoutManager
import com.mokuro.reader.R
import com.mokuro.reader.databinding.FragmentLibraryBinding
import com.mokuro.reader.util.Dictionary
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class LibraryFragment : Fragment() {

    private var _binding: FragmentLibraryBinding? = null
    private val binding get() = _binding!!
    private val vm: LibraryViewModel by viewModels()

    private var pendingJpUri: Uri? = null
    private var pendingEnUri: Uri? = null

    private val jpFolderPicker = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            pendingJpUri = uri
            requireContext().contentResolver.takePersistableUriPermission(
                uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
            binding.tvJpFolder.text = uri.lastPathSegment ?: "JP folder selected"
            binding.btnJpFolder.text = "✓ JP folder"
            updateImportButton()
        }
    }

    private val enFolderPicker = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            pendingEnUri = uri
            requireContext().contentResolver.takePersistableUriPermission(
                uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
            binding.tvEnFolder.text = uri.lastPathSegment ?: "EN folder selected"
            binding.btnEnFolder.text = "✓ EN folder"
        }
    }

    private val jmdictPicker = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) loadJmdict(uri)
    }

    private lateinit var adapter: VolumeAdapter

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentLibraryBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        adapter = VolumeAdapter(
            onOpen = { id ->
                val bundle = Bundle().apply { putString("volumeId", id) }
                findNavController().navigate(R.id.action_library_to_reader, bundle)
            },
            onDelete = { id ->
                AlertDialog.Builder(requireContext())
                    .setTitle("Remove volume?")
                    .setMessage("This will delete all stored images and progress.")
                    .setPositiveButton("Remove") { _, _ -> vm.deleteVolume(id) }
                    .setNegativeButton("Cancel", null)
                    .show()
            },
            onPairEn = { jpId -> showPairPicker(jpId) },
            onUnpairEn = { jpId -> vm.unpairEn(jpId) }
        )

        binding.rvVolumes.layoutManager = LinearLayoutManager(requireContext())
        binding.rvVolumes.adapter = adapter

        binding.btnJpFolder.setOnClickListener { jpFolderPicker.launch(null) }
        binding.btnEnFolder.setOnClickListener { enFolderPicker.launch(null) }
        binding.btnImport.setOnClickListener { doImport() }
        binding.btnLoadJmdict.setOnClickListener {
            jmdictPicker.launch(arrayOf("application/json", "*/*"))
        }

        vm.volumes.observe(viewLifecycleOwner) { items ->
            adapter.submitList(items)
            binding.tvEmpty.visibility    = if (items.isEmpty()) View.VISIBLE else View.GONE
            binding.rvVolumes.visibility  = if (items.isEmpty()) View.GONE   else View.VISIBLE
            binding.tvLibCount.text = if (items.isNotEmpty()) "${items.size} vol${if (items.size != 1) "s" else ""}" else ""
        }

        vm.isLoading.observe(viewLifecycleOwner) { loading ->
            binding.progressImport.visibility = if (loading) View.VISIBLE else View.GONE
            binding.btnImport.isEnabled = !loading && pendingJpUri != null
        }

        vm.errorMessage.observe(viewLifecycleOwner) { msg ->
            if (msg != null) {
                Toast.makeText(requireContext(), "Error: $msg", Toast.LENGTH_LONG).show()
            }
        }

        vm.toastMessage.observe(viewLifecycleOwner) { msg ->
            if (msg != null) {
                Toast.makeText(requireContext(), msg, Toast.LENGTH_SHORT).show()
                vm.toastMessage.value = null
            }
        }
    }

    private fun updateImportButton() {
        binding.btnImport.isEnabled = pendingJpUri != null && vm.isLoading.value != true
    }

    private fun doImport() {
        val jpUri = pendingJpUri ?: return
        vm.importJpFolder(jpUri, pendingEnUri)
        resetImportUI()
    }

    private fun resetImportUI() {
        pendingJpUri = null
        pendingEnUri = null
        binding.btnJpFolder.text = "Select JP folder"
        binding.tvJpFolder.text = ""
        binding.btnEnFolder.text = "Select EN folder (optional)"
        binding.tvEnFolder.text = ""
        binding.btnImport.isEnabled = false
    }

    private fun showPairPicker(jpId: String) {
        val candidates = vm.volumes.value?.filter { it.id != jpId } ?: return
        if (candidates.isEmpty()) {
            Toast.makeText(requireContext(), "Import the EN volume first", Toast.LENGTH_SHORT).show()
            return
        }
        if (candidates.size == 1) {
            vm.pairEn(jpId, candidates[0].id)
            return
        }
        val names = candidates.map { "${it.title} ${it.volume}".trim() }.toTypedArray()
        AlertDialog.Builder(requireContext())
            .setTitle("Select EN volume to pair")
            .setItems(names) { _, i -> vm.pairEn(jpId, candidates[i].id) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun loadJmdict(uri: Uri) {
        binding.tvJmdictStatus.text = "Loading JMdict…"
        CoroutineScope(Dispatchers.Main).launch {
            val count = withContext(Dispatchers.IO) {
                try {
                    val text = requireContext().contentResolver.openInputStream(uri)
                        ?.bufferedReader()?.readText() ?: return@withContext 0
                    Dictionary.loadJmdict(text)
                } catch (_: Exception) { 0 }
            }
            binding.tvJmdictStatus.text = if (count > 0)
                "JMdict loaded · ${"%,d".format(count)} entries"
            else "JMdict load failed"
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
