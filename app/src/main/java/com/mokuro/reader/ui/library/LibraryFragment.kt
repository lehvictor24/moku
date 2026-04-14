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
import androidx.core.view.GravityCompat
import androidx.drawerlayout.widget.DrawerLayout
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.navigation.fragment.findNavController
import androidx.recyclerview.widget.LinearLayoutManager
import com.mokuro.reader.MokuroApp
import com.mokuro.reader.R
import com.mokuro.reader.databinding.FragmentLibraryBinding
import com.mokuro.reader.util.AnkiManager
import com.mokuro.reader.util.BackupManager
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

    // JP source: exactly one of these is set when an import is ready
    private var pendingJpFolderUri: Uri? = null
    private var pendingJpZipUris: List<Uri> = emptyList()
    private var pendingJpMokuroUri: Uri? = null

    // EN source: folder (with auto-discovered subdirs/zips) OR a single zip
    private var pendingEnSourceUri: Uri? = null

    private fun internalStorageHint(): Uri? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                DocumentsContract.buildDocumentUri(
                    "com.android.externalstorage.documents", "primary:"
                )
            } catch (_: Exception) { null }
        } else null

    // JP folder picker — doubles as "Images folder" picker when a .mokuro is already selected
    private val jpFolderPicker = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            requireContext().contentResolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
            pendingJpFolderUri = uri
            if (pendingJpMokuroUri != null) {
                // .mokuro already chosen — this folder provides the images
                binding.tvJpFolder.text = uri.lastPathSegment?.substringAfterLast(':')
                    ?: "Images folder selected"
                binding.btnJpFolder.text = "✓ Images folder"
            } else {
                pendingJpZipUris = emptyList()
                binding.tvJpFolder.text = uri.lastPathSegment?.substringAfterLast(':')
                    ?: "JP folder selected"
                binding.btnJpFolder.text = "✓ JP folder"
                binding.btnJpZip.text = "JP ZIP"
            }
            updateImportButton()
        }
    }

    // .mokuro file picker — used when the .mokuro file lives outside the images folder
    private val jpMokuroPicker = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            requireContext().contentResolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
            pendingJpMokuroUri = uri
            pendingJpZipUris = emptyList()
            pendingJpFolderUri = null
            val filename = uri.lastPathSegment?.substringAfterLast('/') ?: ".mokuro"
            binding.tvJpFolder.text = "$filename · pick Images folder →"
            binding.btnJpMokuro.text = "✓ .mokuro"
            binding.btnJpFolder.text = "Images folder"
            binding.btnJpZip.text = "JP ZIP"
            updateImportButton()
        }
    }

    // JP zip/cbz multi-file picker — hold to select multiple files in the system picker
    private val jpZipPicker = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) {
            for (uri in uris) {
                requireContext().contentResolver.takePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
            pendingJpZipUris = uris
            pendingJpFolderUri = null
            pendingJpMokuroUri = null
            binding.tvJpFolder.text = if (uris.size == 1)
                uris[0].lastPathSegment?.substringAfterLast('/') ?: "1 ZIP"
            else "${uris.size} ZIPs selected"
            binding.btnJpZip.text = "✓ JP ZIP"
            binding.btnJpFolder.text = "JP folder"
            binding.btnJpMokuro.text = ".mokuro"
            updateImportButton()
        }
    }

    // EN parent folder picker (subdirs and zip files within are auto-detected as chapters)
    private val enFolderPicker = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            requireContext().contentResolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
            pendingEnSourceUri = uri
            binding.tvEnFolder.text = uri.lastPathSegment?.substringAfterLast(':')
                ?: "EN folder selected"
            binding.btnEnFolder.text = "✓ EN folder"
            binding.btnEnZip.text = "EN ZIP"
            updateImportButton()
        }
    }

    // EN single zip/cbz file picker
    private val enZipPicker = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            requireContext().contentResolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
            pendingEnSourceUri = uri
            binding.tvEnFolder.text = uri.lastPathSegment?.substringAfterLast(':')
                ?: "ZIP selected"
            binding.btnEnZip.text = "✓ EN ZIP"
            binding.btnEnFolder.text = "EN folder"
            updateImportButton()
        }
    }

    // Watch directory picker
    private val watchFolderPicker = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            requireContext().contentResolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
            vm.setWatchDirectory(uri)
        }
    }

    private val restorePicker = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) confirmRestore(uri)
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

        binding.btnMenu.setOnClickListener         { binding.drawerLayout.openDrawer(GravityCompat.START) }
        binding.btnJpMokuro.setOnClickListener    { jpMokuroPicker.launch(arrayOf("application/json", "application/octet-stream", "*/*")) }
        binding.btnJpFolder.setOnClickListener   { jpFolderPicker.launch(internalStorageHint()) }
        binding.btnJpZip.setOnClickListener      { jpZipPicker.launch(ZIP_MIME_TYPES) }
        binding.btnEnFolder.setOnClickListener   { enFolderPicker.launch(internalStorageHint()) }
        binding.btnEnZip.setOnClickListener      { enZipPicker.launch(ZIP_MIME_TYPES) }
        binding.btnImport.setOnClickListener     { doImport() }
        binding.btnLoadJmdict.setOnClickListener {
            jmdictPicker.launch(arrayOf("application/json", "*/*"))
        }
        binding.btnShareLogs.setOnClickListener   { shareLogs() }
        binding.btnExportAnki.setOnClickListener  { exportAnki() }
        binding.btnBackup.setOnClickListener      { vm.createBackup() }
        binding.btnRestore.setOnClickListener     {
            restorePicker.launch(arrayOf("application/json", "*/*"))
        }
        binding.btnSetWatch.setOnClickListener    { watchFolderPicker.launch(internalStorageHint()) }
        binding.btnSyncWatch.setOnClickListener   { vm.checkWatchDirectory() }

        vm.volumes.observe(viewLifecycleOwner) { items ->
            adapter.submitList(items)
            binding.tvEmpty.visibility   = if (items.isEmpty()) View.VISIBLE else View.GONE
            binding.rvVolumes.visibility = if (items.isEmpty()) View.GONE   else View.VISIBLE
            binding.tvLibCount.text = if (items.isNotEmpty())
                "${items.size} vol${if (items.size != 1) "s" else ""}" else ""
        }

        vm.isLoading.observe(viewLifecycleOwner) { loading ->
            binding.progressImport.visibility = if (loading) View.VISIBLE else View.GONE
            binding.btnImport.isEnabled = !loading && hasPendingImport()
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

        val app = requireContext().applicationContext as MokuroApp
        app.dictEntryCount.observe(viewLifecycleOwner) { count ->
            if (count > 0 && _binding != null) {
                binding.tvJmdictStatus.text = "JMdict · ${"%,d".format(count)} entries"
            }
        }

        updateJmdictStatus()
        updateShareLogsButton()
        updateAnkiStatus()

        vm.backupUri.observe(viewLifecycleOwner) { uri ->
            if (uri != null) {
                shareBackup(uri)
                vm.backupUri.value = null
            }
        }

        vm.watchDirLabel.observe(viewLifecycleOwner) { label ->
            if (_binding == null) return@observe
            if (label.isNotEmpty()) {
                binding.tvWatchDir.text = label
                binding.btnSyncWatch.visibility = View.VISIBLE
                binding.btnSetWatch.text = "Change folder"
            } else {
                binding.tvWatchDir.text = "Not set · new volumes auto-imported on launch"
                binding.btnSyncWatch.visibility = View.GONE
                binding.btnSetWatch.text = "Set folder"
            }
        }

        vm.multiSelectPrompt.observe(viewLifecycleOwner) { names ->
            if (names != null && _binding != null) showJpSourcePicker(names)
        }
    }

    override fun onResume() {
        super.onResume()
        updateJmdictStatus()
        updateShareLogsButton()
        updateAnkiStatus()
        updateBackupInfo()
    }

    private fun hasPendingJp() =
        pendingJpFolderUri != null || pendingJpZipUris.isNotEmpty() || pendingJpMokuroUri != null

    /** Returns true when there is enough source material to start an import (JP or EN-only). */
    private fun hasPendingImport() = hasPendingJp() || pendingEnSourceUri != null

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
        binding.btnShareLogs.visibility =
            if (BugLogger.hasLog(requireContext())) View.VISIBLE else View.GONE
    }

    private fun updateAnkiStatus() {
        if (_binding == null) return
        val count = AnkiManager.cardCount(requireContext())
        binding.tvAnkiCount.text = if (count > 0)
            "$count card${if (count != 1) "s" else ""} · tap words in reader to add"
        else
            "No Anki cards yet · tap words in reader to add"
        binding.btnExportAnki.isEnabled = count > 0
    }

    // ── Import ────────────────────────────────────────────────────────────────

    private fun updateImportButton() {
        binding.btnImport.isEnabled = hasPendingImport() && vm.isLoading.value != true
    }

    private fun doImport() {
        val enSource   = pendingEnSourceUri
        val mokuroUri  = pendingJpMokuroUri
        val jpFolder   = pendingJpFolderUri
        val jpZips     = pendingJpZipUris
        when {
            // .mokuro file + optional images folder
            mokuroUri != null   -> vm.importJpMokuro(mokuroUri, jpFolder, enSource)
            // Regular JP folder (auto-detects .mokuro inside)
            jpFolder != null    -> vm.importJpFolder(jpFolder, enSource)
            jpZips.size == 1    -> vm.importJpZip(jpZips[0], enSource)
            jpZips.size > 1     -> vm.importJpZips(jpZips, enSource)
            // EN-only — no JP source at all
            enSource != null    -> vm.importEnOnly(enSource)
            else -> return
        }
        resetImportState()
    }

    private fun resetImportState() {
        pendingJpFolderUri = null
        pendingJpZipUris   = emptyList()
        pendingJpMokuroUri = null
        pendingEnSourceUri = null
        binding.btnJpMokuro.text = ".mokuro"
        binding.btnJpFolder.text = "JP folder"
        binding.btnJpZip.text    = "JP ZIP"
        binding.btnEnFolder.text = "EN folder"
        binding.btnEnZip.text    = "EN ZIP"
        binding.tvJpFolder.text  = ""
        binding.tvEnFolder.text  = ""
        binding.btnImport.isEnabled = false
        binding.drawerLayout.closeDrawer(GravityCompat.START)
    }

    // ── Volume source picker (shown when folder has multiple volumes) ──────────

    private fun showJpSourcePicker(names: List<String>) {
        val checked = BooleanArray(names.size) { true }   // all ticked by default
        AlertDialog.Builder(requireContext())
            .setTitle("Select volumes to import (${names.size} found)")
            .setMultiChoiceItems(names.toTypedArray(), checked) { _, i, isChecked ->
                checked[i] = isChecked
            }
            .setPositiveButton("Import selected") { _, _ ->
                val indices = checked.indices.filter { checked[it] }
                vm.importSelectedSources(indices)
                resetImportState()
            }
            .setNegativeButton("Cancel") { _, _ ->
                vm.importSelectedSources(emptyList())   // clears pending state in VM
                resetImportState()
            }
            .setCancelable(false)
            .show()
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

    // ── Backup / Restore ──────────────────────────────────────────────────────

    private fun updateBackupInfo() {
        if (_binding == null) return
        val desc = BackupManager.backupSizeDescription(requireContext())
        binding.tvBackupInfo.text = if (desc.isNotEmpty()) "Last backup: $desc" else ""
    }

    private fun shareBackup(uri: android.net.Uri) {
        updateBackupInfo()
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "application/json"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "moku library backup")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(intent, "Save backup"))
    }

    private fun confirmRestore(uri: android.net.Uri) {
        AlertDialog.Builder(requireContext())
            .setTitle("Restore backup?")
            .setMessage("This will replace your entire library and Anki deck with the backup contents. Images need to be re-imported on a new device.")
            .setPositiveButton("Restore") { _, _ -> vm.restoreBackup(uri) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ── Anki export ───────────────────────────────────────────────────────────

    private fun exportAnki() {
        val ctx = requireContext()
        if (!AnkiManager.hasCards(ctx)) {
            Toast.makeText(ctx, "No cards to export", Toast.LENGTH_SHORT).show()
            return
        }
        val uri = AnkiManager.exportTsv(ctx)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "moku Anki deck")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(intent, "Export Anki deck"))
    }

    // ── JMdict ────────────────────────────────────────────────────────────────

    private fun loadJmdict(uri: Uri) {
        binding.tvJmdictStatus.text = "Copying JMdict…"
        CoroutineScope(Dispatchers.Main).launch {
            val count = withContext(Dispatchers.IO) {
                try {
                    Dictionary.copyFromUri(requireContext(), uri)
                    Dictionary.loadFromFile(requireContext())
                } catch (_: Exception) { 0 }
            }
            if (_binding != null) {
                if (count > 0) {
                    binding.tvJmdictStatus.text = "JMdict · ${"%,d".format(count)} entries"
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

    companion object {
        private val ZIP_MIME_TYPES = arrayOf(
            "application/zip",
            "application/x-cbz",
            "application/octet-stream",
            "*/*"
        )
    }
}
