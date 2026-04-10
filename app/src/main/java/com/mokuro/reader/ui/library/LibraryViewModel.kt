package com.mokuro.reader.ui.library

import android.app.Application
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.viewModelScope
import com.google.gson.Gson
import com.mokuro.reader.MokuroApp
import com.mokuro.reader.data.Volume
import com.mokuro.reader.data.VolumeMeta
import com.mokuro.reader.model.MangaPage
import com.mokuro.reader.model.SyncAnchor
import com.mokuro.reader.model.TextBlock
import com.mokuro.reader.model.VolumeListItem
import com.mokuro.reader.model.Bookmark
import com.mokuro.reader.util.ImageStorage
import com.mokuro.reader.util.MokuroParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.InputStream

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
                val pairedEnId = meta?.pairedEnId
                val pairedEnTitle = pairedEnId?.let { eid ->
                    vols.find { it.id == eid }?.title
                }
                VolumeListItem(
                    id = v.id,
                    title = v.title,
                    volume = v.volume,
                    coverPath = pages.firstOrNull()?.imgFilePath,
                    pageCount = pages.size,
                    lastPage = meta?.lastPage ?: 0,
                    bookmarks = bookmarks,
                    pairedEnId = pairedEnId,
                    pairedEnTitle = pairedEnTitle,
                    syncAnchors = anchors
                )
            }
            volumes.value = items
        }
    }

    fun importJpFolder(treeUri: Uri, enTreeUri: Uri?) {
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

                if (enTreeUri != null) {
                    val enEntry = withContext(Dispatchers.IO) {
                        importEnFolderInternal(ctx, enTreeUri)
                    }
                    items.add(enEntry)
                    // Auto-pair
                    val meta = db.metaDao().getById(jpEntry.id)!!
                    db.metaDao().insert(meta.copy(pairedEnId = enEntry.id))
                    val updatedJp = jpEntry.copy(pairedEnId = enEntry.id, pairedEnTitle = enEntry.title)
                    items[items.indexOfFirst { it.id == jpEntry.id }] = updatedJp
                    toastMessage.value = "JP + EN imported and paired"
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

    fun importEnFolder(treeUri: Uri) {
        val ctx = getApplication<MokuroApp>()
        viewModelScope.launch {
            isLoading.value = true
            try {
                val enEntry = withContext(Dispatchers.IO) {
                    importEnFolderInternal(ctx, treeUri)
                }
                val items = (volumes.value?.toMutableList() ?: mutableListOf()).also { it.add(enEntry) }
                volumes.value = items
                toastMessage.value = "EN volume added"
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

    fun pairEn(jpId: String, enId: String) {
        viewModelScope.launch {
            val meta = db.metaDao().getById(jpId) ?: VolumeMeta(jpId)
            db.metaDao().insert(meta.copy(pairedEnId = enId, syncAnchorsJson = "[]"))
            val vols = volumes.value?.toMutableList() ?: return@launch
            val enTitle = vols.find { it.id == enId }?.title
            val idx = vols.indexOfFirst { it.id == jpId }
            if (idx >= 0) vols[idx] = vols[idx].copy(pairedEnId = enId, pairedEnTitle = enTitle, syncAnchors = emptyList())
            volumes.value = vols
            toastMessage.value = "EN volume paired"
        }
    }

    fun unpairEn(jpId: String) {
        viewModelScope.launch {
            val meta = db.metaDao().getById(jpId) ?: return@launch
            db.metaDao().insert(meta.copy(pairedEnId = null, syncAnchorsJson = "[]"))
            val vols = volumes.value?.toMutableList() ?: return@launch
            val idx = vols.indexOfFirst { it.id == jpId }
            if (idx >= 0) vols[idx] = vols[idx].copy(pairedEnId = null, pairedEnTitle = null, syncAnchors = emptyList())
            volumes.value = vols
            toastMessage.value = "EN volume unpaired"
        }
    }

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
            bookmarks = emptyList(), pairedEnId = null, pairedEnTitle = null,
            syncAnchors = emptyList()
        )
    }

    private suspend fun importEnFolderInternal(ctx: android.content.Context, treeUri: Uri): VolumeListItem {
        val tree = DocumentFile.fromTreeUri(ctx, treeUri)
            ?: throw Exception("Cannot open EN folder")
        val folderName = tree.name ?: "EN Volume"
        val imageFiles = tree.listFiles().filter { f ->
            val mime = f.type ?: ""
            mime.startsWith("image/") || f.name?.matches(Regex(".*\\.(jpg|jpeg|png|webp|gif)", RegexOption.IGNORE_CASE)) == true
        }.sortedBy { it.name }

        if (imageFiles.isEmpty()) throw Exception("No image files found in EN folder")

        val id = "en_${System.currentTimeMillis()}_${(Math.random() * 1e9).toLong()}"
        val pages = imageFiles.mapIndexed { i, file ->
            val storedPath = ImageStorage.saveImage(ctx, id, i, file.uri)
            MangaPage(file.name, storedPath, 844, 1200, emptyList())
        }

        val pagesJson = gson.toJson(pages)
        db.volumeDao().insert(Volume(id, folderName, "(EN)", pagesJson, true))
        db.metaDao().insert(VolumeMeta(id))

        return VolumeListItem(
            id = id, title = folderName, volume = "(EN)",
            coverPath = pages.firstOrNull()?.imgFilePath,
            pageCount = pages.size, lastPage = 0,
            bookmarks = emptyList(), pairedEnId = null, pairedEnTitle = null,
            syncAnchors = emptyList()
        )
    }

    // ── JSON helpers ──────────────────────────────────────────────────────────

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
