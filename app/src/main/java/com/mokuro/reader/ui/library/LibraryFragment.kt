package com.mokuro.reader.ui.library

import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.navigation.fragment.findNavController
import androidx.recyclerview.widget.LinearLayoutManager
import com.mokuro.reader.MokuroApp
import com.mokuro.reader.R
import com.mokuro.reader.databinding.FragmentLibraryBinding
import com.mokuro.reader.util.BugLogger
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
    private var pendingEnParentUri: Uri? = null

    // Open the SAF picker with a hint pointing to internal storage root.
    private fun internalStorageHint(): Uri? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                DocumentsContract.buildDocumentUri(
                    "com.android.externalstorage.documents", "primary:"
                )
            } catch (_: Exception) { null }
        } else null

    private val jpFolderPicker = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            requireContext().contentResolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
            pendingJpUri = uri
            binding.tvJpFolder.text = uri.lastPathSegment ?: "JP folder selected"
            binding.btnJpFolder.text = "✓ JP folder"
            updateImportButton()
        }
    }

    private val enFolderPicker = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            requireContext().contentResolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
            pendingEnParentUri = uri
            val label = uri.lastPathSegment?.substringAfterLast(':')
                ?: uri.lastPathSegment ?: "EN folder selected"
            binding.tvEnFolder.text = label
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

        binding.btnJpFolder.setOnClickListener    { jpFolderPicker.launch(internalStorageHint()) }
        binding.btnEnFolder.setOnClickListener    { enFolderPicker.launch(internalStorageHint()) }
        binding.btnImport.setOnClickListener      { doImport() }
        binding.btnLoadJmdict.setOnClickListener  {
            jmdictPicker.launch(arrayOf("application/json", "*/*"))
        }
        binding.btnShareLogs.setOnClickListener   { shareLogs() }

        vm.volumes.observe(viewLifecycleOwner) { items ->
            adapter.submitList(items)
            binding.tvEmpty.visibility   = if (items.isEmpty()) View.VISIBLE else View.GONE
            binding.rvVolumes.visibility = if (items.isEmpty()) View.GONE   else View.VISIBLE
            binding.tvLibCount.text = if (items.isNotEmpty())
                "${items.size} vol${if (items.size != 1) "s" else ""}" else ""
        }

        vm.isLoading.observe(viewLifecycleOwner) { loading ->
            binding.progressImport.visibility = if (loading) View.VISIBLE else View.GONE
            binding.btnImport.isEnabled = !loading && pendingJpUri != null
        }

        vm.errorMessage.observe(viewLifecycleOwner) { msg ->
            if (msg != null) Toast.makeText(requireContext(), "Error: $msg", Toast.LENGTH_LONG).show()
        }

        vm.toastMessage.observe(viewLifecycleOwner) { msg ->
            if (msg != null) {
                Toast.makeText(requireContext(), msg, Toast.LENGTH_SHORT).show()
                vm.toastMessage.value = null
            }
        }

        // Observe the app-level LiveData so the label updates as soon as the
        // background JMdict load (started in MokuroApp.onCreate) finishes.
        val app = requireContext().applicationContext as MokuroApp
        app.dictEntryCount.observe(viewLifecycleOwner) { count ->
            if (count > 0 && _binding != null) {
                binding.tvJmdictStatus.text = "JMdict · ${"%,d".format(count)} entries"
            }
        }

        updateJmdictStatus()
        updateShareLogsButton()
    }

    override fun onResume() {
        super.onResume()
        updateJmdictStatus()
        updateShareLogsButton()
    }

    private fun updateJmdictStatus() {
        if (_binding == null) return
        val count = Dictionary.entryCount()
        binding.tvJmdictStatus.text = if (count > 20)
            "JMdict · ${"%,d".format(count)} entries"
        else
            "Mini dict (${count} words)"
    }

    private fun updateShareLogsButton() {
        if (_binding == null) return
        val hasLogs = BugLogger.hasLog(requireContext())
        binding.btnShareLogs.visibility = if (hasLogs) View.VISIBLE else View.GONE
    }

    // ── Import ────────────────────────────────────────────────────────────────

    private fun updateImportButton() {
        binding.btnImport.isEnabled = pendingJpUri != null && vm.isLoading.value != true
    }

    private fun doImport() {
        val jpUri = pendingJpUri ?: return
        vm.importJpFolder(jpUri, pendingEnParentUri)
        pendingJpUri = null
        pendingEnParentUri = null
        binding.btnJpFolder.text = "Select JP folder"
        binding.tvJpFolder.text = ""
        binding.btnEnFolder.text = "Select EN folder"
        binding.tvEnFolder.text = ""
        binding.btnImport.isEnabled = false
    }

    // ── Pair picker (multi-select) ────────────────────────────────────────────

    private fun showPairPicker(jpId: String) {
        val allItems = vm.volumes.value ?: return
        val currentItem = allItems.find { it.id == jpId } ?: return
        val candidates = allItems.filter { it.id != jpId && it.isEnglish }

        if (candidates.isEmpty()) {
            Toast.makeText(requireContext(), "Import EN chapter folder(s) first", Toast.LENGTH_SHORT).show()
            return
        }

        val names   = candidates.map { "${it.title} ${it.volume}".trim() }.toTypedArray()
        val checked = BooleanArray(candidates.size) { i -> candidates[i].id in currentItem.pairedEnIds }

        AlertDialog.Builder(requireContext())
            .setTitle("Select EN chapters to pair")
            .setMultiChoiceItems(names, checked) { _, i, isChecked -> checked[i] = isChecked }
            .setPositiveButton("Pair") { _, _ ->
                val selected = candidates.filterIndexed { i, _ -> checked[i] }.map { it.id }
                vm.pairEn(jpId, selected)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ── Bug log sharing ───────────────────────────────────────────────────────

    private fun shareLogs() {
        val ctx = requireContext()
        if (!BugLogger.hasLog(ctx)) {
            Toast.makeText(ctx, "No crash logs", Toast.LENGTH_SHORT).show()
            return
        }
        val uri = BugLogger.getShareUri(ctx)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "moku crash log")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(intent, "Share crash log"))
    }

    // ── JMdict ────────────────────────────────────────────────────────────────

    private fun loadJmdict(uri: Uri) {
        binding.tvJmdictStatus.text = "Copying JMdict…"
        CoroutineScope(Dispatchers.Main).launch {
            val count = withContext(Dispatchers.IO) {
                try {
                    // Stream-copy to private storage first (avoids double RAM usage)
                    Dictionary.copyFromUri(requireContext(), uri)
                    // Parse from the saved file
                    Dictionary.loadFromFile(requireContext())
                } catch (_: Exception) { 0 }
            }
            if (_binding != null) {
                if (count > 0) {
                    binding.tvJmdictStatus.text = "JMdict · ${"%,d".format(count)} entries"
                    // Notify other observers (e.g. if library is recreated)
                    (requireContext().applicationContext as MokuroApp)
                        .dictEntryCount.postValue(count)
                } else {
                    binding.tvJmdictStatus.text = "JMdict load failed"
                }
            }
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
