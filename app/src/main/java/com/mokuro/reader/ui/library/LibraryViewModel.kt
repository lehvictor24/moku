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
     * Import a JP folder. [enSource] may be a parent folder (subdirs/zips auto-discovered),
     * a single zip/cbz, or null.
     */
    fun importJpFolder(treeUri: Uri, enSource: Uri?) {
        performImport(enSource) { ctx -> importJpFolderInternal(ctx, treeUri) }
    }

    /**
     * Import a JP zip/cbz archive containing a .mokuro file and images. [enSource] may be
     * a parent folder, a single zip/cbz, or null.
     */
    fun importJpZip(zipUri: Uri, enSource: Uri?) {
        performImport(enSource) { ctx -> importJpZipInternal(ctx, zipUri) }
    }

    private fun performImport(enSource: Uri?, buildJp: suspend (android.content.Context) -> VolumeListItem) {
        val ctx = getApplication<MokuroApp>()
        viewModelScope.launch {
            isLoading.value = true
            errorMessage.value = null
            try {
                val jpEntry = withContext(Dispatchers.IO) { buildJp(ctx) }
                val items = volumes.value?.toMutableList() ?: mutableListOf()
                items.add(jpEntry)

                if (enSource != null) {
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

    // ── Internal import helpers ───────────────────────────────────────────────

    private suspend fun importJpFolderInternal(ctx: android.content.Context, treeUri: Uri): VolumeListItem {
        val tree = DocumentFile.fromTreeUri(ctx, treeUri)
            ?: throw Exception("Cannot open folder")
        val files = tree.listFiles()

        val mokuroFile = files.firstOrNull {
            it.name?.endsWith(".mokuro") == true ||
            (it.name?.endsWith(".json") == true && it.name?.contains("jmdict", ignoreCase = true) == false)
        } ?: throw Exception("No .mokuro file found in folder")

        val jsonText = ctx.contentResolver.openInputStream(mokuroFile.uri)?.bufferedReader()?.readText()
            ?: throw Exception("Cannot read .mokuro file")

        val parsed = MokuroParser.parse(jsonText)

        val imageFiles = files.filter { f ->
            val mime = f.type ?: ""
            mime.startsWith("image/") || f.name?.matches(Regex(".*\\.(jpg|jpeg|png|webp|gif)", RegexOption.IGNORE_CASE)) == true
        }.sortedBy { it.name }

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

    /**
     * Import a JP zip/cbz archive. The archive must contain a .mokuro JSON file and
     * image files. Images are matched to mokuro page entries by filename, then by
     * position as a fallback.
     */
    private suspend fun importJpZipInternal(ctx: android.content.Context, zipUri: Uri): VolumeListItem {
        val id = "${System.currentTimeMillis()}_${(Math.random() * 1e9).toLong()}"

        var mokuroJson: String? = null
        // Map lowercase filename → stored path (streamed one-at-a-time to avoid OOM)
        val nameToPath = mutableMapOf<String, String>()
        val orderedPaths = mutableListOf<String>() // in zip order for positional fallback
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
                            name.matches(Regex(".*\\.(jpg|jpeg|png|webp|gif)", RegexOption.IGNORE_CASE)) -> {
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

    /**
     * Import an EN parent folder. Subdirectories and zip/cbz files (sorted alphabetically)
     * are each treated as one chapter; their images are merged in order into a single EN volume.
     * If neither subdirs nor zips exist, the parent's images are used directly.
     */
    private suspend fun importEnParentFolder(ctx: android.content.Context, parentUri: Uri): VolumeListItem {
        val id = "en_${System.currentTimeMillis()}_${(Math.random() * 1e9).toLong()}"
        val allPages = mutableListOf<MangaPage>()
        var globalIdx = 0

        val parentTree = DocumentFile.fromTreeUri(ctx, parentUri)
            ?: throw Exception("Cannot open EN folder")

        val children = parentTree.listFiles()
        val chapterDirs = children.filter { it.isDirectory }
        val chapterZips = children.filter { it.isZipFile() }

        // Mix dirs and zips sorted by name; fall back to the parent itself if empty
        val chapterSources: List<DocumentFile> = (chapterDirs + chapterZips)
            .sortedBy { it.name?.lowercase() }
            .ifEmpty { listOf(parentTree) }

        val chapterNames = mutableListOf<String>()

        for (source in chapterSources) {
            chapterNames.add(source.name ?: "Chapter ${chapterNames.size + 1}")
            if (source.isDirectory) {
                val imageFiles = source.listFiles().filter { f ->
                    val mime = f.type ?: ""
                    mime.startsWith("image/") ||
                    f.name?.matches(Regex(".*\\.(jpg|jpeg|png|webp|gif)", RegexOption.IGNORE_CASE)) == true
                }.sortedBy { it.name }
                for (file in imageFiles) {
                    val storedPath = ImageStorage.saveImage(ctx, id, globalIdx++, file.uri)
                    allPages.add(MangaPage(file.name, storedPath, 844, 1200, emptyList()))
                }
            } else {
                // zip/cbz chapter
                globalIdx = readImagesFromZip(ctx, id, source.uri, allPages, globalIdx)
            }
        }

        if (allPages.isEmpty()) throw Exception("No image files found in EN folder")

        val title = if (chapterNames.size == 1) chapterNames[0]
                    else "${chapterNames.first()} (+${chapterNames.size - 1} more)"
        return saveEnVolume(ctx, id, title, allPages)
    }

    /**
     * Import a single EN zip/cbz archive as one chapter (all images merged).
     */
    private suspend fun importEnSingleZip(ctx: android.content.Context, zipUri: Uri): VolumeListItem {
        val id = "en_${System.currentTimeMillis()}_${(Math.random() * 1e9).toLong()}"
        val allPages = mutableListOf<MangaPage>()
        readImagesFromZip(ctx, id, zipUri, allPages, 0)
        if (allPages.isEmpty()) throw Exception("No image files found in ZIP")
        val title = DocumentFile.fromSingleUri(ctx, zipUri)?.name
            ?.substringBeforeLast('.') ?: "EN Chapter"
        return saveEnVolume(ctx, id, title, allPages)
    }

    /** Stream images from a zip URI into [pages], returns the updated global index. */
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
                        if (name.matches(Regex(".*\\.(jpg|jpeg|png|webp|gif)", RegexOption.IGNORE_CASE))) {
                            entries.add(name to zis.readBytes())
                        }
                    }
                    entry = zis.nextEntry
                }
            }
        }
        for ((name, bytes) in entries.sortedBy { it.first.lowercase() }) {
            val storedPath = ImageStorage.saveImageBytes(ctx, volumeId, idx++, bytes)
            pages.add(MangaPage(name, storedPath, 844, 1200, emptyList()))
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

    // ── Helpers ───────────────────────────────────────────────────────────────

    /** Returns true if the URI points to a zip or cbz file (by MIME type or extension). */
    private fun isZipUri(ctx: android.content.Context, uri: Uri): Boolean {
        val mime = ctx.contentResolver.getType(uri)
        if (mime != null && (mime.contains("zip") || mime.contains("cbz"))) return true
        val name = DocumentFile.fromSingleUri(ctx, uri)?.name ?: uri.lastPathSegment ?: return false
        return name.endsWith(".zip", ignoreCase = true) || name.endsWith(".cbz", ignoreCase = true)
    }

    private fun DocumentFile.isZipFile(): Boolean {
        val mime = type
        if (mime != null && (mime.contains("zip") || mime.contains("cbz"))) return true
        val n = name ?: return false
        return n.endsWith(".zip", ignoreCase = true) || n.endsWith(".cbz", ignoreCase = true)
    }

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
