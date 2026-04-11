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

    init {
        loadLibrary()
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

    /**
     * Import JP from a folder. Automatically detects:
     *  - Single volume: the folder itself contains a .mokuro file
     *  - Batch: the folder contains sub-folders (or .mokuro files whose imgPath
     *    references a sub-folder), each representing one volume
     *
     * [enSource] is only used when exactly one JP volume is found.
     */
    fun importJpFolder(treeUri: Uri, enSource: Uri?) {
        performImport(enSource) { ctx -> importJpFolderSmart(ctx, treeUri) }
    }

    /**
     * Import a JP zip/cbz archive containing a .mokuro file and images.
     * [enSource] may be a parent folder, a single zip/cbz, or null.
     */
    fun importJpZip(zipUri: Uri, enSource: Uri?) {
        performImport(enSource) { ctx -> listOf(importJpZipInternal(ctx, zipUri)) }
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

    /**
     * Auto-detect the folder structure and import accordingly:
     *
     *  • Folder has a .mokuro at its own root → single volume (images in same folder
     *    or in a subfolder whose name matches the imgPath prefix)
     *  • Folder has .mokuro files at root level but no image-subdir match → each
     *    .mokuro is imported as a separate volume using sibling images
     *  • Folder has subdirectories each containing a .mokuro → batch import, one
     *    volume per subdir (sorted by name)
     *  • Mix of root-level .mokuro files AND subdirs-with-.mokuro → import both
     */
    private suspend fun importJpFolderSmart(
        ctx: android.content.Context,
        treeUri: Uri
    ): List<VolumeListItem> {
        val tree = DocumentFile.fromTreeUri(ctx, treeUri)
            ?: throw Exception("Cannot open folder")
        val children = tree.listFiles()

        // Collect .mokuro files directly in this folder
        val rootMokuroFiles = children
            .filter { it.isMokuroFile() }
            .sortedBy { it.name }

        // Collect subdirs that themselves contain a .mokuro
        val volumeSubdirs = children
            .filter { it.isDirectory && it.listFiles().any { f -> f.isMokuroFile() } }
            .sortedBy { it.name }

        if (rootMokuroFiles.isEmpty() && volumeSubdirs.isEmpty())
            throw Exception("No .mokuro file found in folder or its sub-folders")

        val results = mutableListOf<VolumeListItem>()

        // Root-level .mokuro files: images may be alongside or in a named subdir
        for (mokuro in rootMokuroFiles) {
            results.add(importSingleJpVolume(ctx, mokuro, children))
        }

        // Sub-folder volumes
        for (subdir in volumeSubdirs) {
            val subFiles = subdir.listFiles()
            val mokuro = subFiles.first { it.isMokuroFile() }
            results.add(importSingleJpVolume(ctx, mokuro, subFiles))
        }

        return results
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

        val pagesJson = gson.toJson(pages)
        db.volumeDao().insert(Volume(id, parsed.title, parsed.volume, pagesJson, false))
        db.metaDao().insert(VolumeMeta(id))

        return VolumeListItem(
            id = id, title = parsed.title, volume = parsed.volume,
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

        val pagesJson = gson.toJson(pages)
        db.volumeDao().insert(Volume(id, parsed.title, parsed.volume, pagesJson, false))
        db.metaDao().insert(VolumeMeta(id))

        return VolumeListItem(
            id = id, title = parsed.title, volume = parsed.volume,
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

        val title = if (chapterNames.size == 1) chapterNames[0]
                    else "${chapterNames.first()} (+${chapterNames.size - 1} more)"
        return saveEnVolume(ctx, id, title, allPages)
    }

    /** Import a single EN zip/cbz archive as one chapter. */
    private suspend fun importEnSingleZip(ctx: android.content.Context, zipUri: Uri): VolumeListItem {
        val id = "en_${System.currentTimeMillis()}_${(Math.random() * 1e9).toLong()}"
        val allPages = mutableListOf<MangaPage>()
        readImagesFromZip(ctx, id, zipUri, allPages, 0)
        if (allPages.isEmpty()) throw Exception("No image files found in ZIP")
        val title = DocumentFile.fromSingleUri(ctx, zipUri)?.name
            ?.substringBeforeLast('.') ?: "EN Chapter"
        return saveEnVolume(ctx, id, title, allPages)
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
