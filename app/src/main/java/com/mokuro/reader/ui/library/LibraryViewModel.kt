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
     * Import a JP folder. If [enParentUri] is set, the app auto-discovers all
     * subdirectories inside it (sorted alphabetically) and merges their images
     * into a single EN volume that is auto-paired to the new JP volume.
     * If the parent has no subdirectories, it is treated as a single chapter.
     */
    fun importJpFolder(treeUri: Uri, enParentUri: Uri?) {
        val ctx = getApplication<MokuroApp>()
        viewModelScope.launch {
            isLoading.value = true
            errorMessage.value = null
            try {
                val jpEntry = withContext(Dispatchers.IO) {
                    importJpFolderInternal(ctx, treeUri)
                }
                val items = volumes.value?.toMutableList() ?: mutableListOf()
                items.add(jpEntry)

                if (enParentUri != null) {
                    val enEntry = withContext(Dispatchers.IO) {
                        importEnParentFolder(ctx, enParentUri)
                    }
                    items.add(enEntry)
                    // Auto-pair the new EN volume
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
     * Import an EN parent folder. Subdirectories (sorted alphabetically) are
     * treated as individual chapters; their images are merged in order into one
     * EN volume. If no subdirectories exist the parent itself is the chapter.
     */
    private suspend fun importEnParentFolder(ctx: android.content.Context, parentUri: Uri): VolumeListItem {
        val id = "en_${System.currentTimeMillis()}_${(Math.random() * 1e9).toLong()}"
        val allPages = mutableListOf<MangaPage>()
        var globalIdx = 0

        val parentTree = DocumentFile.fromTreeUri(ctx, parentUri)
            ?: throw Exception("Cannot open EN folder")

        // Collect chapter directories (subdirs) or fall back to the parent itself
        val children = parentTree.listFiles()
        val chapterDirs: List<DocumentFile> = children
            .filter { it.isDirectory }
            .sortedBy { it.name?.lowercase() }
            .ifEmpty { listOf(parentTree) }

        val chapterNames = mutableListOf<String>()

        for (dir in chapterDirs) {
            chapterNames.add(dir.name ?: "Chapter ${chapterNames.size + 1}")
            val imageFiles = dir.listFiles().filter { f ->
                val mime = f.type ?: ""
                mime.startsWith("image/") ||
                f.name?.matches(Regex(".*\\.(jpg|jpeg|png|webp|gif)", RegexOption.IGNORE_CASE)) == true
            }.sortedBy { it.name }

            for (file in imageFiles) {
                val storedPath = ImageStorage.saveImage(ctx, id, globalIdx++, file.uri)
                allPages.add(MangaPage(file.name, storedPath, 844, 1200, emptyList()))
            }
        }

        if (allPages.isEmpty()) throw Exception("No image files found in EN folder")

        val title = if (chapterNames.size == 1) chapterNames[0]
                    else "${chapterNames.first()} (+${chapterNames.size - 1} more)"
        val pagesJson = gson.toJson(allPages)
        db.volumeDao().insert(Volume(id, title, "(EN)", pagesJson, true))
        db.metaDao().insert(VolumeMeta(id))

        return VolumeListItem(
            id = id, title = title, volume = "(EN)",
            coverPath = allPages.firstOrNull()?.imgFilePath,
            pageCount = allPages.size, lastPage = 0,
            bookmarks = emptyList(), isEnglish = true,
            pairedEnIds = emptyList(), pairedEnTitles = emptyList(),
            syncAnchors = emptyList()
        )
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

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
