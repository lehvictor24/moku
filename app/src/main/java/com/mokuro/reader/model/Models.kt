package com.mokuro.reader.model

// ── OCR / page structure ──────────────────────────────────────────────────────

data class TextBlock(
    val box: List<Int>,       // [x1, y1, x2, y2] in original image coordinates
    val vertical: Boolean,
    val lines: List<String>
) {
    val text: String get() = lines.joinToString("")
}

data class MangaPage(
    val imgPath: String?,     // original filename from .mokuro
    val imgFilePath: String?, // absolute path after copying to app storage
    val width: Int,
    val height: Int,
    val blocks: List<TextBlock>
)

// ── Sync / bookmark ───────────────────────────────────────────────────────────

data class SyncAnchor(val jp: Int, val en: Int)

data class Bookmark(
    val page: Int,
    val date: String,
    val thumbPath: String?
)

// ── Dictionary ────────────────────────────────────────────────────────────────

data class Meaning(val pos: String, val en: List<String>)

data class DictEntry(
    val word: String,
    val reading: String,
    val meanings: List<Meaning>,
    val common: Boolean,
    val freq: Int
)

// ── Combined view model for library list items ────────────────────────────────

data class VolumeListItem(
    val id: String,
    val title: String,
    val volume: String,
    val coverPath: String?,
    val pageCount: Int,
    val lastPage: Int,
    val bookmarks: List<Bookmark>,
    val isEnglish: Boolean,
    val pairedEnIds: List<String>,
    val pairedEnTitles: List<String>,
    val syncAnchors: List<SyncAnchor>
)
