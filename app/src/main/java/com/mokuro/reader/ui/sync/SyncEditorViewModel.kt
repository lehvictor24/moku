package com.mokuro.reader.ui.sync

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.viewModelScope
import com.google.gson.Gson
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

    private var volumeId: String = ""
    private var jpPageCount: Int = 0
    private var enPageCount: Int = 0
    var currentJpPage: Int = 0
        private set

    fun load(volumeId: String, currentPage: Int, anchors: List<SyncAnchor>,
             jpPageCount: Int, enPageCount: Int) {
        this.volumeId = volumeId
        this.currentJpPage = currentPage
        this.jpPageCount = jpPageCount
        this.enPageCount = enPageCount
        workingAnchors.value = anchors.toMutableList()
        updatePreview()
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
