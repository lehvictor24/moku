package com.mokuro.reader.ui.sync

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.viewModelScope
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.mokuro.reader.MokuroApp
import com.mokuro.reader.data.VolumeMeta
import com.mokuro.reader.model.MangaPage
import com.mokuro.reader.model.SyncAnchor
import com.mokuro.reader.util.SyncResolver
import com.mokuro.reader.util.SyncResult
import kotlinx.coroutines.launch

data class PreviewRow(
    val jpPage: Int,
    val enPage: Int,
    val syncResult: SyncResult,
    val isCurrent: Boolean
)

class SyncEditorViewModel(app: Application) : AndroidViewModel(app) {

    private val db = (app as MokuroApp).database
    private val gson = Gson()

    val workingAnchors = MutableLiveData<List<SyncAnchor>>(emptyList())
    val previewRows = MutableLiveData<List<PreviewRow>>(emptyList())
    val toastMessage = MutableLiveData<String?>(null)

    /** Absolute path to the image for the currently-entered JP page (null = not loaded yet). */
    val jpPreviewPath = MutableLiveData<String?>(null)
    /** Absolute path to the image for the currently-entered EN page (null = not loaded yet). */
    val enPreviewPath = MutableLiveData<String?>(null)

    private var volumeId: String = ""
    private var jpPageCount: Int = 0
    private var enPageCount: Int = 0
    var currentJpPage: Int = 0
        private set

    private var jpPagePaths: List<String?> = emptyList()
    private var enPagePaths: List<String?> = emptyList()

    fun load(volumeId: String, currentPage: Int, anchors: List<SyncAnchor>,
             jpPageCount: Int, enPageCount: Int) {
        this.volumeId = volumeId
        this.currentJpPage = currentPage
        this.jpPageCount = jpPageCount
        this.enPageCount = enPageCount
        workingAnchors.value = anchors.toMutableList()
        updatePreview()
        loadPagePaths()
    }

    private fun loadPagePaths() {
        viewModelScope.launch {
            val pageType = object : TypeToken<List<MangaPage>>() {}.type

            val jpVol = db.volumeDao().getById(volumeId)
            jpPagePaths = if (jpVol != null) {
                val pages: List<MangaPage> = gson.fromJson(jpVol.pagesJson, pageType)
                pages.map { it.imgFilePath }
            } else emptyList()

            val meta = db.metaDao().getById(volumeId)
            val enIds = parsePairedEnIds(meta?.pairedEnId)
            if (enIds.isNotEmpty()) {
                val combined = mutableListOf<String?>()
                for (enId in enIds) {
                    val enVol = db.volumeDao().getById(enId)
                    if (enVol != null) {
                        val pages: List<MangaPage> = gson.fromJson(enVol.pagesJson, pageType)
                        combined.addAll(pages.map { it.imgFilePath })
                    }
                }
                enPagePaths = combined
            }

            // Trigger initial preview using current page inputs
            updateThumbPreview(currentJpPage + 1,
                SyncResolver.resolve(currentJpPage, workingAnchors.value ?: emptyList()).en + 1)
        }
    }

    /** Call whenever the JP/EN page inputs change to refresh the image preview. */
    fun updateThumbPreview(jpOneBased: Int, enOneBased: Int) {
        jpPreviewPath.value = jpPagePaths.getOrNull(jpOneBased - 1)
        enPreviewPath.value = enPagePaths.getOrNull(enOneBased - 1)
    }

    fun addAnchor(jpPage: Int, enPage: Int) {
        val jp = jpPage - 1  // convert to 0-based
        val en = enPage - 1
        val list = workingAnchors.value?.toMutableList() ?: mutableListOf()
        if (list.any { it.jp == jp }) {
            toastMessage.value = "JP page already has an anchor"
            return
        }
        list.add(SyncAnchor(jp, en))
        list.sortBy { it.jp }
        workingAnchors.value = list
        updatePreview()
    }

    fun removeAnchor(index: Int) {
        val list = workingAnchors.value?.toMutableList() ?: return
        if (index in list.indices) {
            list.removeAt(index)
            workingAnchors.value = list
            updatePreview()
        }
    }

    fun save() {
        viewModelScope.launch {
            val anchors = workingAnchors.value ?: emptyList()
            val meta = db.metaDao().getById(volumeId) ?: VolumeMeta(volumeId)
            db.metaDao().insert(meta.copy(syncAnchorsJson = gson.toJson(anchors)))
            toastMessage.value = "Sync saved"
        }
    }

    fun resolveCurrentPreview(jpOneBased: Int): SyncResult {
        val anchors = workingAnchors.value ?: emptyList()
        return SyncResolver.resolve(jpOneBased - 1, anchors)
    }

    private fun parsePairedEnIds(raw: String?): List<String> {
        raw ?: return emptyList()
        return if (raw.startsWith("[")) {
            try { gson.fromJson(raw, object : TypeToken<List<String>>() {}.type) }
            catch (_: Exception) { emptyList() }
        } else listOf(raw)
    }

    private fun updatePreview() {
        val anchors = workingAnchors.value ?: emptyList()
        val cur = currentJpPage
        val rows = (-2..2).mapNotNull { delta ->
            val jp = cur + delta
            if (jp < 0 || jp >= jpPageCount) null
            else {
                val result = SyncResolver.resolve(jp, anchors)
                val safEn = result.en.coerceAtMost((enPageCount - 1).coerceAtLeast(0))
                PreviewRow(jp, safEn, result, jp == cur)
            }
        }
        previewRows.value = rows
    }
}
