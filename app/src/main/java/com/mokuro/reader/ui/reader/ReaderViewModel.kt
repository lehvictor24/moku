package com.mokuro.reader.ui.reader

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.viewModelScope
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.mokuro.reader.MokuroApp
import com.mokuro.reader.data.VolumeMeta
import com.mokuro.reader.model.Bookmark
import com.mokuro.reader.model.MangaPage
import com.mokuro.reader.model.SyncAnchor
import com.mokuro.reader.util.SyncResolver
import com.mokuro.reader.util.SyncResult
import com.mokuro.reader.util.SyncStatus
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class Lang { JP, EN }

class ReaderViewModel(app: Application) : AndroidViewModel(app) {

    private val db = (app as MokuroApp).database
    private val gson = Gson()

    // Volume state
    val title       = MutableLiveData("")
    val jpPages     = MutableLiveData<List<MangaPage>>(emptyList())
    val enPages     = MutableLiveData<List<MangaPage>>(emptyList())
    val hasEnVolume = MutableLiveData(false)

    // Reader state
    val currentPage = MutableLiveData(0)
    val currentLang = MutableLiveData(Lang.JP)
    val rtlMode     = MutableLiveData(true)
    val ocrEnabled  = MutableLiveData(true)
    val syncResult  = MutableLiveData<SyncResult>()
    val bookmarks   = MutableLiveData<List<Bookmark>>(emptyList())

    val toastMessage = MutableLiveData<String?>(null)

    private var volumeId: String = ""
    private var meta: VolumeMeta? = null
    private var anchors: List<SyncAnchor> = emptyList()

    fun loadVolume(id: String) {
        volumeId = id
        viewModelScope.launch {
            val volData = db.volumeDao().getById(id) ?: return@launch
            val metaData = db.metaDao().getById(id) ?: VolumeMeta(id)
            meta = metaData

            val pages = deserializePages(volData.pagesJson)
            anchors = deserializeAnchors(metaData.syncAnchorsJson)
            val bms = deserializeBookmarks(metaData.bookmarksJson)

            jpPages.value = pages
            bookmarks.value = bms
            title.value = volData.title + if (volData.volume.isNotEmpty()) " · ${volData.volume}" else ""

            val startPage = (metaData.lastPage).coerceIn(0, (pages.size - 1).coerceAtLeast(0))
            currentPage.value = startPage
            currentLang.value = Lang.JP

            // Load EN pages from all paired EN volumes (concatenated in order)
            val enIds = parsePairedEnIds(metaData.pairedEnId)
            if (enIds.isNotEmpty()) {
                val allEnPages = mutableListOf<MangaPage>()
                for (enId in enIds) {
                    val enVol = db.volumeDao().getById(enId)
                    if (enVol != null) allEnPages.addAll(deserializePages(enVol.pagesJson))
                }
                if (allEnPages.isNotEmpty()) {
                    enPages.value = allEnPages
                    hasEnVolume.value = true
                }
            }
            updateSync()
        }
    }

    // ── Navigation ────────────────────────────────────────────────────────────

    fun nextPage() {
        val pages = jpPages.value ?: return
        val cur = currentPage.value ?: 0
        val next = if (rtlMode.value == true) (cur - 1).coerceAtLeast(0)
                   else (cur + 1).coerceAtMost(pages.size - 1)
        if (next != cur) { currentPage.value = next; saveProgress(); updateSync() }
    }

    fun prevPage() {
        val pages = jpPages.value ?: return
        val cur = currentPage.value ?: 0
        val prev = if (rtlMode.value == true) (cur + 1).coerceAtMost(pages.size - 1)
                   else (cur - 1).coerceAtLeast(0)
        if (prev != cur) { currentPage.value = prev; saveProgress(); updateSync() }
    }

    fun goToPage(page: Int) {
        val pages = jpPages.value ?: return
        currentPage.value = page.coerceIn(0, (pages.size - 1).coerceAtLeast(0))
        saveProgress()
        updateSync()
    }

    // ── Language ──────────────────────────────────────────────────────────────

    fun setLang(lang: Lang) { currentLang.value = lang }
    fun toggleLang() { currentLang.value = if (currentLang.value == Lang.JP) Lang.EN else Lang.JP }
    fun toggleRtl() { rtlMode.value = !(rtlMode.value ?: true) }
    fun toggleOcr() { ocrEnabled.value = !(ocrEnabled.value ?: true) }

    // ── Sync ──────────────────────────────────────────────────────────────────

    private fun updateSync() {
        val jp = currentPage.value ?: 0
        syncResult.value = SyncResolver.resolve(jp, anchors)
    }

    val currentEnPage: Int get() {
        val result = SyncResolver.resolve(currentPage.value ?: 0, anchors)
        return result.en.coerceAtMost((enPages.value?.size ?: 1) - 1).coerceAtLeast(0)
    }

    fun updateAnchors(newAnchors: List<SyncAnchor>) {
        anchors = newAnchors
        updateSync()
        viewModelScope.launch {
            val m = meta ?: VolumeMeta(volumeId)
            val updated = m.copy(syncAnchorsJson = gson.toJson(newAnchors))
            db.metaDao().insert(updated)
            meta = updated
        }
    }

    // ── Bookmarks ─────────────────────────────────────────────────────────────

    fun addBookmark(thumbPath: String?) {
        val page = currentPage.value ?: return
        val bms = bookmarks.value?.toMutableList() ?: return
        if (bms.any { it.page == page }) { toastMessage.value = "Already bookmarked"; return }
        val date = SimpleDateFormat("yyyy/MM/dd", Locale.getDefault()).format(Date())
        bms.add(Bookmark(page, date, thumbPath))
        bms.sortBy { it.page }
        bookmarks.value = bms
        saveBookmarks(bms)
        toastMessage.value = "Bookmark added"
    }

    fun removeBookmark(page: Int) {
        val bms = bookmarks.value?.filter { it.page != page } ?: return
        bookmarks.value = bms
        saveBookmarks(bms)
    }

    fun isCurrentPageBookmarked(): Boolean =
        bookmarks.value?.any { it.page == currentPage.value } == true

    private fun saveBookmarks(bms: List<Bookmark>) {
        viewModelScope.launch {
            val m = meta ?: VolumeMeta(volumeId)
            val updated = m.copy(bookmarksJson = gson.toJson(bms))
            db.metaDao().insert(updated)
            meta = updated
        }
    }

    // ── Progress ──────────────────────────────────────────────────────────────

    private fun saveProgress() {
        val page = currentPage.value ?: return
        viewModelScope.launch {
            val m = meta ?: VolumeMeta(volumeId)
            val updated = m.copy(lastPage = page)
            db.metaDao().insert(updated)
            meta = updated
        }
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    fun getJpPage(index: Int = currentPage.value ?: 0): MangaPage? =
        jpPages.value?.getOrNull(index)

    fun getEnPage(): MangaPage? =
        enPages.value?.getOrNull(currentEnPage)

    fun getCurrentAnchors(): List<SyncAnchor> = anchors

    private fun parsePairedEnIds(raw: String?): List<String> {
        raw ?: return emptyList()
        return if (raw.startsWith("[")) {
            try { gson.fromJson(raw, object : TypeToken<List<String>>() {}.type) }
            catch (_: Exception) { emptyList() }
        } else listOf(raw)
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
