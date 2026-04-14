package com.mokuro.reader.ui.library

import android.app.Application
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.viewModelScope
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.mokuro.reader.MokuroApp
import com.mokuro.reader.data.Volume
import com.mokuro.reader.data.VolumeMeta
import com.mokuro.reader.model.Bookmark
import com.mokuro.reader.model.MangaPage
import com.mokuro.reader.model.SyncAnchor
import com.mokuro.reader.model.VolumeListItem
import com.mokuro.reader.util.BackupManager
import com.mokuro.reader.util.ImageStorage
import com.mokuro.reader.util.MokuroParser
import com.mokuro.reader.util.NameParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.zip.ZipInputStream

class LibraryViewModel(app: Application) : AndroidViewModel(app) {

    private val db = (app as MokuroApp).database
    private val gson = Gson()

    val volumes = MutableLiveData<List<VolumeListItem>>(emptyList())
    val isLoading = MutableLiveData(false)
    val errorMessage = MutableLiveData<String?>(null)
    val toastMessage = MutableLiveData<String?>(null)
    val watchDirLabel = MutableLiveData("")

    private val prefs = app.getSharedPreferences("moku_prefs", android.content.Context.MODE_PRIVATE)

    init {
        loadLibrary()
        restoreWatchDirLabel()
        checkWatchDirectory(showProgress = false)
    }

    fun loadLibrary() {
        viewModelScope.launch {
            val vols = db.volumeDao().getAll()
            val metas = db.metaDao().getAll().associateBy { it.id }
            val items = vols.map { v ->
                val meta = metas[v.id]
                val pages = deserializePages(v.pagesJson)
                val anchors = deserializeAnchors(meta?.syncAnchorsJson ?: "[]")
                val bookmarks = deserializeBookmarks(meta?.bookmarksJson ?: "[]")
                val pairedEnIds = parsePairedEnIds(meta?.pairedEnId)
                val pairedEnTitles = pairedEnIds.mapNotNull { eid -> vols.find { it.id == eid }?.title }
                VolumeListItem(
                    id = v.id,
                    title = v.title,
                    volume = v.volume,
                    coverPath = pages.firstOrNull()?.imgFilePath,
                    pageCount = pages.size,
                    lastPage = meta?.lastPage ?: 0,
                    bookmarks = bookmarks,
                    isEnglish = v.isEnglish,
                    pairedEnIds = pairedEnIds,
                    pairedEnTitles = pairedEnTitles,
                    syncAnchors = anchors
                )
            }
            volumes.value = items
        }
    }

    // ── Watch directory ───────────────────────────────────────────────────────

    /**
     * Persist [treeUri] as the watch directory and immediately run an initial scan.
     * On every subsequent app start, [checkWatchDirectory] is called automatically
     * from [init] to auto-import any new content placed in the folder.
     */
    fun setWatchDirectory(treeUri: Uri) {
        val ctx = getApplication<MokuroApp>()
        prefs.edit().putString("watch_dir_uri", treeUri.toString()).apply()
        watchDirLabel.value = DocumentFile.fromTreeUri(ctx, treeUri)?.name
            ?: treeUri.lastPathSegment?.substringAfterLast(':')
            ?: "Watch folder"
        checkWatchDirectory()
    }

    fun clearWatchDirectory() {
        prefs.edit().remove("watch_dir_uri").remove("watch_dir_seen").apply()
        watchDirLabel.value = ""
        toastMessage.value = "Watch folder cleared"
    }

    /**
     * Scan the watch directory for new JP volumes and import them.
     * Already-imported content (tracked by child name in SharedPreferences) is skipped.
     * [showProgress] controls whether [isLoading] is toggled and a "no new volumes" toast
     * is shown — pass false for the silent startup check.
     */
    fun checkWatchDirectory(showProgress: Boolean = true) {
        val uriStr = prefs.getString("watch_dir_uri", null) ?: return
        val treeUri = Uri.parse(uriStr)
        val ctx = getApplication<MokuroApp>()
        viewModelScope.launch {
            if (showProgress) isLoading.value = true
            try {
                val imported = withContext(Dispatchers.IO) {
                    watchScanInternal(ctx, treeUri)
                }
                if (imported > 0) {
                    loadLibrary()
                    toastMessage.value = "$imported new vol${if (imported != 1) "s" else ""} found in watch folder"
                } else if (showProgress) {
                    toastMessage.value = "No new volumes found"
                }
            } catch (e: Exception) {
                if (showProgress) errorMessage.value = "Watch scan failed: ${e.message}"
            } finally {
                if (showProgress) isLoading.value = false
            }
        }
    }

    private fun restoreWatchDirLabel() {
        val uriStr = prefs.getString("watch_dir_uri", null) ?: return
        val uri = Uri.parse(uriStr)
        val ctx = getApplication<MokuroApp>()
        watchDirLabel.value = DocumentFile.fromTreeUri(ctx, uri)?.name
            ?: uri.lastPathSegment?.substringAfterLast(':')
            ?: "Watch folder"
    }

    /**
     * Scan the watch tree for new JP volumes. Tracks processed child names in
     * SharedPreferences under "watch_dir_seen" to avoid re-importing on the next launch.
     * Returns the number of newly imported volumes.
     */
    private suspend fun watchScanInternal(ctx: android.content.Context, treeUri: Uri): Int {
        val tree = DocumentFile.fromTreeUri(ctx, treeUri) ?: return 0
        val children = tree.listFiles()

        val seenJson = prefs.getString("watch_dir_seen", "[]")
        val seen: MutableSet<String> = try {
            gson.fromJson(seenJson, Array<String>::class.java).toHashSet()
        } catch (_: Exception) { mutableSetOf() }

        val jpSources = mutableListOf<JpSource>()
        val newNames = mutableSetOf<String>()

        // Root-level .mokuro files whose name hasn't been processed yet
        val rootMokuro = children
            .filter { it.isMokuroFile() && (it.name ?: "") !in seen }
            .sortedBy { it.name }
        for (m in rootMokuro) {
            jpSources.add(JpSource.Folder(m, children))
            newNames.add(m.name ?: "")
        }

        // Subdirs and zips not yet seen
        for (child in children.sortedBy { it.name }) {
            val name = child.name ?: continue
            if (name in seen) continue
            when {
                child.isDirectory -> {
                    val sub = child.listFiles()
                    val mokuro = sub.firstOrNull { it.isMokuroFile() }
                    if (mokuro != null) {
                        jpSources.add(JpSource.Folder(mokuro, sub, name))
                        newNames.add(name)
                    }
                    // EN-only dirs skipped in watch mode; user can pair manually
                }
                child.isZipFile() -> {
                    if (classifyZip(ctx, child.uri) == ZipClass.JP) {
                        jpSources.add(JpSource.Zip(child))
                        newNames.add(name)
                    }
                }
            }
        }

        if (jpSources.isEmpty()) return 0

        var imported = 0
        for (src in jpSources) {
            try {
                when (src) {
                    is JpSource.Folder -> importSingleJpVolume(ctx, src.mokuro, src.siblings)
                    is JpSource.Zip    -> importJpZipInternal(ctx, src.file.uri)
                }
                imported++
            } catch (_: Exception) { /* skip failed entry, continue with others */ }
        }

        if (newNames.isNotEmpty()) {
            seen.addAll(newNames)
            prefs.edit().putString("watch_dir_seen", gson.toJson(seen.toList())).apply()
        }
        return imported
    }

    /**
     * Scan a single directory and auto-detect JP and EN volumes inside it.
     *
     * Detection rules (applied to each direct child, sorted by name):
     *  • Subfolder that contains a .mokuro → one JP volume
     *  • Subfolder that has images but no .mokuro → one EN chapter
     *  • Zip/cbz that contains a .mokuro entry → one JP volume
     *  • Zip/cbz with only images → one EN chapter
     *  • Root-level .mokuro file(s) → JP volume(s) at the root
     *
     * All detected EN chapters are merged into a single EN volume (same
     * behaviour as "EN folder" import).  Auto-pairing is applied when
     * exactly one JP volume was found.
     */
    fun scanAndImport(treeUri: Uri) {
        val ctx = getApplication<MokuroApp>()
        viewModelScope.launch {
            isLoading.value = true
            errorMessage.value = null
            try {
                val (jpEntries, enEntry) = withContext(Dispatchers.IO) {
                    scanDirectoryInternal(ctx, treeUri)
                }

                if (jpEntries.isEmpty() && enEntry == null) {
                    errorMessage.value = "No JP or EN content found in folder"
                    return@launch
                }

                val items = volumes.value?.toMutableList() ?: mutableListOf()
                items.addAll(jpEntries)

                var pairedMsg = ""
                if (enEntry != null) {
                    items.add(enEntry)
                    if (jpEntries.size == 1) {
                        val meta = db.metaDao().getById(jpEntries[0].id)!!
                        val enIds = listOf(enEntry.id)
                        db.metaDao().insert(meta.copy(pairedEnId = gson.toJson(enIds)))
                        val updatedJp = jpEntries[0].copy(
                            pairedEnIds = enIds,
                            pairedEnTitles = listOf(enEntry.title)
                        )
                        items[items.indexOfFirst { it.id == jpEntries[0].id }] = updatedJp
                        pairedMsg = " · auto-paired"
                    }
                }

                volumes.value = items

                toastMessage.value = buildString {
                    if (jpEntries.isNotEmpty()) {
                        append("${jpEntries.size} JP vol${if (jpEntries.size != 1) "s" else ""}")
                    }
                    if (enEntry != null) {
                        if (isNotEmpty()) append(" + ")
                        append("1 EN vol (${enEntry.pageCount} pages)")
                    }
                    append(pairedMsg)
                }
            } catch (e: Exception) {
                errorMessage.value = e.message ?: "Scan failed"
            } finally {
                isLoading.value = false
            }
        }
    }

    // ── Scan internals ────────────────────────────────────────────────────────

    private sealed class JpSource {
        abstract val displayName: String
        /**
         * [sourceName] is the folder or .mokuro filename (without extension) used for display.
         * For subdirectory volumes the *directory* name gives a better label than the mokuro
         * filename, so callers pass the directory name where available.
         */
        data class Folder(
            val mokuro: DocumentFile,
            val siblings: Array<DocumentFile>,
            val sourceName: String = mokuro.name?.substringBeforeLast('.') ?: "Volume"
        ) : JpSource() {
            override val displayName get() = NameParser.prettify(sourceName)
        }
        data class Zip(val file: DocumentFile) : JpSource() {
            override val displayName get() =
                NameParser.prettify(file.name?.substringBeforeLast('.') ?: "Archive")
        }
    }

    private suspend fun scanDirectoryInternal(
        ctx: android.content.Context,
        treeUri: Uri
    ): Pair<List<VolumeListItem>, VolumeListItem?> {
        val tree = DocumentFile.fromTreeUri(ctx, treeUri)
            ?: throw Exception("Cannot open folder")
        val children = tree.listFiles()

        val jpSources = mutableListOf<JpSource>()
        val enSources = mutableListOf<DocumentFile>()

        // Root-level .mokuro → JP volumes at root
        val rootMokuro = children.filter { it.isMokuroFile() }.sortedBy { it.name }
        for (m in rootMokuro) jpSources.add(JpSource.Folder(m, children))

        // Classify subdirs and zips
        for (child in children.sortedBy { it.name }) {
            when {
                child.isDirectory -> {
                    val sub = child.listFiles()
                    val mokuro = sub.firstOrNull { it.isMokuroFile() }
                    when {
                        mokuro != null               ->
                            jpSources.add(JpSource.Folder(mokuro, sub, child.name ?: "Volume"))
                        sub.any { it.isImageFile() } -> enSources.add(child)
                    }
                }
                child.isZipFile() -> when (classifyZip(ctx, child.uri)) {
                    ZipClass.JP -> jpSources.add(JpSource.Zip(child))
                    ZipClass.EN -> enSources.add(child)
                    null        -> Unit
                }
            }
        }

        // Import JP volumes
        val jpEntries = jpSources.map { src ->
            when (src) {
                is JpSource.Folder -> importSingleJpVolume(ctx, src.mokuro, src.siblings)
                is JpSource.Zip    -> importJpZipInternal(ctx, src.file.uri)
            }
        }

        // Import EN volume (merge all EN sources)
        val enEntry: VolumeListItem? = if (enSources.isNotEmpty()) {
            val enId = "en_${System.currentTimeMillis()}_${(Math.random() * 1e9).toLong()}"
            val allPages = mutableListOf<MangaPage>()
            var idx = 0
            val names = mutableListOf<String>()
            for (src in enSources) {
                names.add(src.name ?: "Chapter ${names.size + 1}")
                if (src.isDirectory) {
                    src.listFiles().filter { it.isImageFile() }.sortedBy { it.name }.forEach { f ->
                        val path = ImageStorage.saveImage(ctx, enId, idx++, f.uri)
                        allPages.add(MangaPage(f.name, path, 844, 1200, emptyList()))
                    }
                } else {
                    idx = readImagesFromZip(ctx, enId, src.uri, allPages, idx)
                }
            }
            if (allPages.isNotEmpty()) {
                val title = if (names.size == 1) NameParser.prettify(names[0])
                            else "${NameParser.parse(names.first()).title} (+${names.size - 1} more)"
                saveEnVolume(ctx, enId, title, allPages)
            } else null
        } else null

        return jpEntries to enEntry
    }

    private enum class ZipClass { JP, EN }

    /**
     * Peek inside a zip and classify it as JP (has .mokuro), EN (images only),
     * or unrecognised (null). Reads only entry names — no image bytes decoded.
     */
    private fun classifyZip(ctx: android.content.Context, uri: Uri): ZipClass? {
        var hasMokuro = false
        var hasImages = false
        try {
            ctx.contentResolver.openInputStream(uri)?.buffered()?.use { input ->
                ZipInputStream(input).use { zis ->
                    var entry = zis.nextEntry
                    while (entry != null) {
                        if (!entry.isDirectory) {
                            val name = entry.name.replace('\\', '/').substringAfterLast('/')
                            when {
                                name.endsWith(".mokuro", ignoreCase = true) ||
                                (name.endsWith(".json", ignoreCase = true) &&
                                 !name.contains("jmdict", ignoreCase = true)) -> hasMokuro = true
                                name.isImageName() -> hasImages = true
                            }
                            if (hasMokuro) break   // JP confirmed, no need to scan further
                        }
                        entry = zis.nextEntry
                    }
                }
            }
        } catch (_: Exception) { return null }
        return when {
            hasMokuro -> ZipClass.JP
            hasImages -> ZipClass.EN
            else      -> null
        }
    }

    /**
     * Import a JP folder. Scans first to detect all volumes:
     *  • Single volume found → imports directly without a dialog.
     *  • Multiple volumes found → posts names to [multiSelectPrompt]; the Fragment shows a
     *    multi-choice dialog and calls [importSelectedSources] with the chosen indices.
     */
    fun importJpFolder(treeUri: Uri, enSource: Uri?) {
        val ctx = getApplication<MokuroApp>()
        viewModelScope.launch {
            isLoading.value = true
            errorMessage.value = null
            val sources = try {
                withContext(Dispatchers.IO) { detectJpSources(ctx, treeUri) }
            } catch (e: Exception) {
                errorMessage.value = e.message ?: "Scan failed"
                isLoading.value = false
                return@launch
            }
            when {
                sources.isEmpty() -> {
                    errorMessage.value = "No .mokuro file found in folder or its sub-folders"
                    isLoading.value = false
                }
                sources.size == 1 -> {
                    isLoading.value = false
                    performImport(enSource) { c -> listOf(importFromSource(c, sources[0])) }
                }
                else -> {
                    // Sort by parsed series title then volume number so same-series
                    // volumes appear together in the dialog
                    val sorted = sources.sortedBy { NameParser.sortKey(it.displayName) }
                    _pendingMultiSelectSources = sorted
                    _pendingEnSource = enSource
                    multiSelectPrompt.value = sorted.map { it.displayName }
                    isLoading.value = false
                }
            }
        }
    }

    /** Called after the user confirms their selection in the multi-volume dialog. */
    fun importSelectedSources(indices: List<Int>) {
        val selected = indices.map { _pendingMultiSelectSources[it] }
        val enSource = _pendingEnSource
        _pendingMultiSelectSources = emptyList()
        _pendingEnSource = null
        multiSelectPrompt.value = null
        if (selected.isEmpty()) return
        performImport(enSource) { ctx -> selected.map { importFromSource(ctx, it) } }
    }

    /**
     * Import a JP zip/cbz archive containing a .mokuro file and images.
     * [enSource] may be a parent folder, a single zip/cbz, or null.
     */
    fun importJpZip(zipUri: Uri, enSource: Uri?) {
        performImport(enSource) { ctx -> listOf(importJpZipInternal(ctx, zipUri)) }
    }

    /** Import multiple JP zip/cbz archives at once (user picked several files). */
    fun importJpZips(zipUris: List<Uri>, enSource: Uri?) {
        performImport(enSource) { ctx -> zipUris.map { importJpZipInternal(ctx, it) } }
    }

    /**
     * Import a JP volume from a standalone .mokuro file whose images may live in a separate folder.
     * [imagesFolderUri] is the tree URI of the images folder, or null if the images are expected
     * to be in the same directory as the .mokuro (in which case the import proceeds with an empty
     * sibling list and all pages will have no stored path).
     */
    fun importJpMokuro(mokuroUri: Uri, imagesFolderUri: Uri?, enSource: Uri?) {
        performImport(enSource) { ctx ->
            listOf(importJpMokuroInternal(ctx, mokuroUri, imagesFolderUri))
        }
    }

    private suspend fun importJpMokuroInternal(
        ctx: android.content.Context,
        mokuroUri: Uri,
        imagesFolderUri: Uri?
    ): VolumeListItem {
        val mokuroFile = DocumentFile.fromSingleUri(ctx, mokuroUri)
            ?: throw Exception("Cannot open .mokuro file")
        val siblingFiles: Array<DocumentFile> = if (imagesFolderUri != null) {
            DocumentFile.fromTreeUri(ctx, imagesFolderUri)?.listFiles() ?: emptyArray()
        } else {
            emptyArray()
        }
        return importSingleJpVolume(ctx, mokuroFile, siblingFiles)
    }

    /**
     * Import an EN volume without any JP source.
     * [enSourceUri] may be a parent folder (subdirs/zips are auto-detected as chapters)
     * or a single zip/cbz archive.
     */
    fun importEnOnly(enSourceUri: Uri) {
        val ctx = getApplication<MokuroApp>()
        viewModelScope.launch {
            isLoading.value = true
            errorMessage.value = null
            try {
                val enEntry = withContext(Dispatchers.IO) {
                    if (isZipUri(ctx, enSourceUri)) importEnSingleZip(ctx, enSourceUri)
                    else importEnParentFolder(ctx, enSourceUri)
                }
                val items = volumes.value?.toMutableList() ?: mutableListOf()
                items.add(enEntry)
                volumes.value = items
                toastMessage.value = "EN volume imported (${enEntry.pageCount} pages)"
            } catch (e: Exception) {
                errorMessage.value = e.message ?: "Import failed"
            } finally {
                isLoading.value = false
            }
        }
    }

    private suspend fun importFromSource(ctx: android.content.Context, source: JpSource): VolumeListItem =
        when (source) {
            is JpSource.Folder -> importSingleJpVolume(ctx, source.mokuro, source.siblings)
            is JpSource.Zip    -> importJpZipInternal(ctx, source.file.uri)
        }

    /** Scan [treeUri] and return all detected JP sources without importing anything. */
    private fun detectJpSources(ctx: android.content.Context, treeUri: Uri): List<JpSource> {
        val tree = DocumentFile.fromTreeUri(ctx, treeUri)
            ?: throw Exception("Cannot open folder")
        val children = tree.listFiles()
        val sources = mutableListOf<JpSource>()

        // Root-level .mokuro files (images may be siblings or in a named subdir)
        children.filter { it.isMokuroFile() }.sortedBy { it.name }
            .forEach { m -> sources.add(JpSource.Folder(m, children)) }

        // Subdirs that each contain a .mokuro — use dir name for a better display label
        children.filter { it.isDirectory }.sortedBy { it.name }.forEach { subdir ->
            val sub = subdir.listFiles()
            val mokuro = sub.firstOrNull { it.isMokuroFile() }
            if (mokuro != null) sources.add(JpSource.Folder(mokuro, sub, subdir.name ?: "Volume"))
        }

        // Zip/CBZ files classified as JP (reads only entry names, no image decoding)
        children.filter { it.isZipFile() }.sortedBy { it.name }.forEach { zip ->
            if (classifyZip(ctx, zip.uri) == ZipClass.JP) sources.add(JpSource.Zip(zip))
        }

        return sources
    }

    /**
     * Core import coroutine.  [buildJp] returns one or more JP volumes.
     * EN pairing is only applied when exactly one JP volume was imported.
     */
    private fun performImport(
        enSource: Uri?,
        buildJp: suspend (android.content.Context) -> List<VolumeListItem>
    ) {
        val ctx = getApplication<MokuroApp>()
        viewModelScope.launch {
            isLoading.value = true
            errorMessage.value = null
            try {
                val jpEntries = withContext(Dispatchers.IO) { buildJp(ctx) }
                val items = volumes.value?.toMutableList() ?: mutableListOf()
                items.addAll(jpEntries)

                if (jpEntries.size == 1 && enSource != null) {
                    // Single volume → optionally pair EN
                    val jpEntry = jpEntries[0]
                    val enEntry = withContext(Dispatchers.IO) {
                        if (isZipUri(ctx, enSource)) importEnSingleZip(ctx, enSource)
                        else importEnParentFolder(ctx, enSource)
                    }
                    items.add(enEntry)
                    val meta = db.metaDao().getById(jpEntry.id)!!
                    val enIds = listOf(enEntry.id)
                    db.metaDao().insert(meta.copy(pairedEnId = gson.toJson(enIds)))
                    val updatedJp = jpEntry.copy(
                        pairedEnIds = enIds,
                        pairedEnTitles = listOf(enEntry.title)
                    )
                    items[items.indexOfFirst { it.id == jpEntry.id }] = updatedJp
                    toastMessage.value = "Imported and paired (${enEntry.pageCount} pages)"
                } else if (jpEntries.size > 1) {
                    toastMessage.value = "${jpEntries.size} volumes imported"
                } else {
                    toastMessage.value = "Volume added"
                }
                volumes.value = items
            } catch (e: Exception) {
                errorMessage.value = e.message ?: "Import failed"
            } finally {
                isLoading.value = false
            }
        }
    }

    fun deleteVolume(id: String) {
        val ctx = getApplication<MokuroApp>()
        viewModelScope.launch {
            db.volumeDao().deleteById(id)
            db.metaDao().deleteById(id)
            withContext(Dispatchers.IO) { ImageStorage.deleteVolume(ctx, id) }
            volumes.value = volumes.value?.filter { it.id != id }
            toastMessage.value = "Volume removed"
        }
    }

    /** Set the full list of EN volumes paired to a JP volume. Pass empty list to unpair all. */
    fun pairEn(jpId: String, enIds: List<String>) {
        viewModelScope.launch {
            val meta = db.metaDao().getById(jpId) ?: VolumeMeta(jpId)
            val idsJson = if (enIds.isEmpty()) null else gson.toJson(enIds)
            db.metaDao().insert(meta.copy(pairedEnId = idsJson, syncAnchorsJson = "[]"))
            val vols = volumes.value?.toMutableList() ?: return@launch
            val enTitles = enIds.mapNotNull { eid -> vols.find { it.id == eid }?.title }
            val idx = vols.indexOfFirst { it.id == jpId }
            if (idx >= 0) vols[idx] = vols[idx].copy(
                pairedEnIds = enIds,
                pairedEnTitles = enTitles,
                syncAnchors = emptyList()
            )
            volumes.value = vols
            toastMessage.value = if (enIds.isEmpty()) "EN unpaired"
                                  else "${enIds.size} EN vol${if (enIds.size != 1) "s" else ""} paired"
        }
    }

    fun unpairEn(jpId: String) = pairEn(jpId, emptyList())

    // ── Backup / Restore ──────────────────────────────────────────────────────

    /** Creates a backup and posts a shareable URI to [toastMessage] is NOT used here;
     *  instead the URI is returned via [backupUri] LiveData. */
    val backupUri = MutableLiveData<android.net.Uri?>(null)

    /**
     * Posted when a JP folder contains multiple volumes so the user can choose which to import.
     * Each string is the display name of one detected volume. The Fragment observes this to show
     * a multi-choice dialog, then calls [importSelectedSources] with the chosen indices.
     */
    val multiSelectPrompt = MutableLiveData<List<String>?>(null)
    private var _pendingMultiSelectSources: List<JpSource> = emptyList()
    private var _pendingEnSource: Uri? = null

    fun createBackup() {
        val ctx = getApplication<MokuroApp>()
        viewModelScope.launch {
            isLoading.value = true
            try {
                val uri = withContext(Dispatchers.IO) { BackupManager.createBackup(ctx, db) }
                backupUri.value = uri
            } catch (e: Exception) {
                errorMessage.value = "Backup failed: ${e.message}"
            } finally {
                isLoading.value = false
            }
        }
    }

    fun restoreBackup(uri: android.net.Uri) {
        val ctx = getApplication<MokuroApp>()
        viewModelScope.launch {
            isLoading.value = true
            errorMessage.value = null
            try {
                withContext(Dispatchers.IO) { BackupManager.restoreBackup(ctx, db, uri) }
                loadLibrary()   // refresh UI from restored DB
                toastMessage.value = "Backup restored"
            } catch (e: Exception) {
                errorMessage.value = "Restore failed: ${e.message}"
            } finally {
                isLoading.value = false
            }
        }
    }

    // ── JP folder smart import ────────────────────────────────────────────────

    /** Import all detected JP volumes from [treeUri] without a selection dialog. */
    private suspend fun importJpFolderSmart(
        ctx: android.content.Context,
        treeUri: Uri
    ): List<VolumeListItem> {
        val sources = detectJpSources(ctx, treeUri)
        if (sources.isEmpty()) throw Exception("No .mokuro file found in folder or its sub-folders")
        return sources.map { importFromSource(ctx, it) }
    }

    /**
     * Import one JP volume from a .mokuro file.
     *
     * [siblingFiles] are the other files in the same directory as the .mokuro.
     * If the .mokuro's first page imgPath contains a sub-folder prefix (e.g.
     * `Vol1/001.jpg`), that sub-folder is searched among [siblingFiles] so the
     * function handles the "mokuro stored one level above the images" layout.
     */
    private suspend fun importSingleJpVolume(
        ctx: android.content.Context,
        mokuroFile: DocumentFile,
        siblingFiles: Array<DocumentFile>
    ): VolumeListItem {
        val jsonText = ctx.contentResolver.openInputStream(mokuroFile.uri)
            ?.bufferedReader()?.readText()
            ?: throw Exception("Cannot read ${mokuroFile.name}")

        val parsed = MokuroParser.parse(jsonText)

        // Determine where images live: same dir as .mokuro, or in a named subdir
        val firstImgPath = parsed.pages.firstOrNull()?.imgPath?.replace('\\', '/')
        val imgSubdirName = firstImgPath
            ?.takeIf { '/' in it }
            ?.substringBefore('/')

        val imageFiles: List<DocumentFile> = if (imgSubdirName != null) {
            // .mokuro sits outside the images — find the matching subdir
            val imgDir = siblingFiles.firstOrNull {
                it.isDirectory && it.name?.equals(imgSubdirName, ignoreCase = true) == true
            }
            (imgDir?.listFiles() ?: siblingFiles)
                .filter { it.isImageFile() }
                .sortedBy { it.name }
        } else {
            siblingFiles.filter { it.isImageFile() }.sortedBy { it.name }
        }

        val imageMap = imageFiles.associateBy { it.name?.lowercase() ?: "" }
        val id = "${System.currentTimeMillis()}_${(Math.random() * 1e9).toLong()}"

        val pages = parsed.pages.mapIndexed { i, page ->
            val base = page.imgPath?.replace('\\', '/')?.substringAfterLast('/') ?: ""
            val file = imageMap[base.lowercase()] ?: imageFiles.getOrNull(i)
            val storedPath = file?.let { ImageStorage.saveImage(ctx, id, i, it.uri) }
            page.copy(imgFilePath = storedPath)
        }

        // Fall back to parsing the mokuro/folder filename if metadata is empty
        val nameHint = if (parsed.title.isBlank() || parsed.volume.isBlank()) {
            NameParser.parse(mokuroFile.name?.substringBeforeLast('.') ?: "")
        } else null
        val finalTitle  = parsed.title.ifBlank  { nameHint?.title   ?: "Unknown" }
        val finalVolume = parsed.volume.ifBlank { nameHint?.volume  ?: nameHint?.chapter ?: "" }

        val pagesJson = gson.toJson(pages)
        db.volumeDao().insert(Volume(id, finalTitle, finalVolume, pagesJson, false))
        db.metaDao().insert(VolumeMeta(id))

        return VolumeListItem(
            id = id, title = finalTitle, volume = finalVolume,
            coverPath = pages.firstOrNull()?.imgFilePath,
            pageCount = pages.size, lastPage = 0,
            bookmarks = emptyList(), isEnglish = false,
            pairedEnIds = emptyList(), pairedEnTitles = emptyList(),
            syncAnchors = emptyList()
        )
    }

    // ── JP zip import ─────────────────────────────────────────────────────────

    /**
     * Import a JP zip/cbz archive. Must contain a .mokuro JSON file and image files.
     * Images are matched to mokuro page entries by filename, then by position as fallback.
     * Entries are processed one-at-a-time to avoid OOM.
     */
    private suspend fun importJpZipInternal(ctx: android.content.Context, zipUri: Uri): VolumeListItem {
        val id = "${System.currentTimeMillis()}_${(Math.random() * 1e9).toLong()}"

        var mokuroJson: String? = null
        val nameToPath = mutableMapOf<String, String>()   // lowercase name → stored path
        val orderedPaths = mutableListOf<String>()         // zip order, for positional fallback
        var imageCounter = 0

        ctx.contentResolver.openInputStream(zipUri)?.buffered()?.use { input ->
            ZipInputStream(input).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    if (!entry.isDirectory) {
                        val name = entry.name.replace('\\', '/').substringAfterLast('/')
                        when {
                            name.endsWith(".mokuro", ignoreCase = true) ||
                            (name.endsWith(".json", ignoreCase = true) &&
                             !name.contains("jmdict", ignoreCase = true)) -> {
                                mokuroJson = zis.readBytes().decodeToString()
                            }
                            name.isImageName() -> {
                                val bytes = zis.readBytes()
                                val path = ImageStorage.saveImageBytes(ctx, id, imageCounter++, bytes)
                                if (path != null) {
                                    nameToPath[name.lowercase()] = path
                                    orderedPaths.add(path)
                                }
                            }
                        }
                    }
                    entry = zis.nextEntry
                }
            }
        } ?: throw Exception("Cannot open ZIP file")

        if (orderedPaths.isEmpty()) throw Exception("No image files found in ZIP")
        val json = mokuroJson ?: throw Exception("No .mokuro file found in ZIP")
        val parsed = MokuroParser.parse(json)

        val pages = parsed.pages.mapIndexed { i, page ->
            val base = page.imgPath?.replace('\\', '/')?.substringAfterLast('/')?.lowercase() ?: ""
            val storedPath = nameToPath[base] ?: orderedPaths.getOrNull(i)
            page.copy(imgFilePath = storedPath)
        }

        // Fall back to parsing the zip filename if mokuro metadata is empty
        val zipName = DocumentFile.fromSingleUri(getApplication(), zipUri)
            ?.name?.substringBeforeLast('.') ?: ""
        val nameHint = if (zipName.isNotBlank()) NameParser.parse(zipName) else null
        val finalTitle  = parsed.title.ifBlank  { nameHint?.title   ?: "Unknown" }
        val finalVolume = parsed.volume.ifBlank { nameHint?.volume  ?: nameHint?.chapter ?: "" }

        val pagesJson = gson.toJson(pages)
        db.volumeDao().insert(Volume(id, finalTitle, finalVolume, pagesJson, false))
        db.metaDao().insert(VolumeMeta(id))

        return VolumeListItem(
            id = id, title = finalTitle, volume = finalVolume,
            coverPath = pages.firstOrNull()?.imgFilePath,
            pageCount = pages.size, lastPage = 0,
            bookmarks = emptyList(), isEnglish = false,
            pairedEnIds = emptyList(), pairedEnTitles = emptyList(),
            syncAnchors = emptyList()
        )
    }

    // ── EN import ─────────────────────────────────────────────────────────────

    /**
     * Import an EN parent folder. Subdirectories and zip/cbz files (sorted alphabetically)
     * are each treated as one chapter; their images are merged in order into a single EN volume.
     * If neither subdirs nor zips exist the parent's images are used directly.
     */
    private suspend fun importEnParentFolder(ctx: android.content.Context, parentUri: Uri): VolumeListItem {
        val id = "en_${System.currentTimeMillis()}_${(Math.random() * 1e9).toLong()}"
        val allPages = mutableListOf<MangaPage>()
        var globalIdx = 0

        val parentTree = DocumentFile.fromTreeUri(ctx, parentUri)
            ?: throw Exception("Cannot open EN folder")

        val children = parentTree.listFiles()
        val chapterSources: List<DocumentFile> =
            (children.filter { it.isDirectory } + children.filter { it.isZipFile() })
                .sortedBy { it.name?.lowercase() }
                .ifEmpty { listOf(parentTree) }

        val chapterNames = mutableListOf<String>()

        for (source in chapterSources) {
            chapterNames.add(source.name ?: "Chapter ${chapterNames.size + 1}")
            if (source.isDirectory) {
                source.listFiles()
                    .filter { it.isImageFile() }
                    .sortedBy { it.name }
                    .forEach { file ->
                        val path = ImageStorage.saveImage(ctx, id, globalIdx++, file.uri)
                        allPages.add(MangaPage(file.name, path, 844, 1200, emptyList()))
                    }
            } else {
                globalIdx = readImagesFromZip(ctx, id, source.uri, allPages, globalIdx)
            }
        }

        if (allPages.isEmpty()) throw Exception("No image files found in EN folder")

        val title = if (chapterNames.size == 1)
            NameParser.prettify(chapterNames[0])
        else
            "${NameParser.parse(chapterNames.first()).title} (+${chapterNames.size - 1} more)"
        return saveEnVolume(ctx, id, title, allPages)
    }

    /** Import a single EN zip/cbz archive as one chapter. */
    private suspend fun importEnSingleZip(ctx: android.content.Context, zipUri: Uri): VolumeListItem {
        val id = "en_${System.currentTimeMillis()}_${(Math.random() * 1e9).toLong()}"
        val allPages = mutableListOf<MangaPage>()
        readImagesFromZip(ctx, id, zipUri, allPages, 0)
        if (allPages.isEmpty()) throw Exception("No image files found in ZIP")
        val rawName = DocumentFile.fromSingleUri(ctx, zipUri)?.name
            ?.substringBeforeLast('.') ?: "EN Chapter"
        return saveEnVolume(ctx, id, NameParser.prettify(rawName), allPages)
    }

    /** Stream images from a zip URI into [pages]; returns the updated global index. */
    private fun readImagesFromZip(
        ctx: android.content.Context,
        volumeId: String,
        zipUri: Uri,
        pages: MutableList<MangaPage>,
        startIdx: Int
    ): Int {
        var idx = startIdx
        val entries = mutableListOf<Pair<String, ByteArray>>()
        ctx.contentResolver.openInputStream(zipUri)?.buffered()?.use { input ->
            ZipInputStream(input).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    if (!entry.isDirectory) {
                        val name = entry.name.replace('\\', '/').substringAfterLast('/')
                        if (name.isImageName()) entries.add(name to zis.readBytes())
                    }
                    entry = zis.nextEntry
                }
            }
        }
        for ((name, bytes) in entries.sortedBy { it.first.lowercase() }) {
            val path = ImageStorage.saveImageBytes(ctx, volumeId, idx++, bytes)
            pages.add(MangaPage(name, path, 844, 1200, emptyList()))
        }
        return idx
    }

    private suspend fun saveEnVolume(
        ctx: android.content.Context,
        id: String,
        title: String,
        pages: List<MangaPage>
    ): VolumeListItem {
        val pagesJson = gson.toJson(pages)
        db.volumeDao().insert(Volume(id, title, "(EN)", pagesJson, true))
        db.metaDao().insert(VolumeMeta(id))
        return VolumeListItem(
            id = id, title = title, volume = "(EN)",
            coverPath = pages.firstOrNull()?.imgFilePath,
            pageCount = pages.size, lastPage = 0,
            bookmarks = emptyList(), isEnglish = true,
            pairedEnIds = emptyList(), pairedEnTitles = emptyList(),
            syncAnchors = emptyList()
        )
    }

    // ── DocumentFile / String extension helpers ───────────────────────────────

    private fun DocumentFile.isMokuroFile(): Boolean {
        val n = name ?: return false
        return n.endsWith(".mokuro", ignoreCase = true) ||
               (n.endsWith(".json", ignoreCase = true) && !n.contains("jmdict", ignoreCase = true))
    }

    private fun DocumentFile.isImageFile(): Boolean {
        val mime = type ?: ""
        if (mime.startsWith("image/")) return true
        return name?.isImageName() == true
    }

    private fun DocumentFile.isZipFile(): Boolean {
        val mime = type ?: ""
        if (mime.contains("zip") || mime.contains("cbz")) return true
        val n = name ?: return false
        return n.endsWith(".zip", ignoreCase = true) || n.endsWith(".cbz", ignoreCase = true)
    }

    private fun String.isImageName() =
        matches(Regex(".*\\.(jpg|jpeg|png|webp|gif)", RegexOption.IGNORE_CASE))

    /** Returns true if the URI points to a zip or cbz file (by MIME type or extension). */
    private fun isZipUri(ctx: android.content.Context, uri: Uri): Boolean {
        val mime = ctx.contentResolver.getType(uri)
        if (mime != null && (mime.contains("zip") || mime.contains("cbz"))) return true
        val name = DocumentFile.fromSingleUri(ctx, uri)?.name ?: uri.lastPathSegment ?: return false
        return name.endsWith(".zip", ignoreCase = true) || name.endsWith(".cbz", ignoreCase = true)
    }

    // ── DB deserialization helpers ────────────────────────────────────────────

    /**
     * Parse `pairedEnId` column which stores either:
     *  - null → no EN paired
     *  - a plain ID string (legacy) → treat as single-element list
     *  - a JSON array string → list of IDs
     */
    fun parsePairedEnIds(raw: String?): List<String> {
        raw ?: return emptyList()
        return if (raw.startsWith("[")) {
            try { gson.fromJson(raw, object : TypeToken<List<String>>() {}.type) }
            catch (_: Exception) { emptyList() }
        } else {
            listOf(raw)
        }
    }

    private fun deserializePages(json: String): List<MangaPage> =
        try { gson.fromJson(json, Array<MangaPage>::class.java)?.toList() ?: emptyList() }
        catch (_: Exception) { emptyList() }

    private fun deserializeAnchors(json: String): List<SyncAnchor> =
        try { gson.fromJson(json, Array<SyncAnchor>::class.java)?.toList() ?: emptyList() }
        catch (_: Exception) { emptyList() }

    private fun deserializeBookmarks(json: String): List<Bookmark> =
        try { gson.fromJson(json, Array<Bookmark>::class.java)?.toList() ?: emptyList() }
        catch (_: Exception) { emptyList() }
}
