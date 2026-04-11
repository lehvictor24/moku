package com.mokuro.reader.util

import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import com.google.gson.Gson
import com.google.gson.JsonParser
import com.mokuro.reader.data.AppDatabase
import com.mokuro.reader.data.Volume
import com.mokuro.reader.data.VolumeMeta
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Backup / restore for the moku library.
 *
 * **What is backed up (JSON):**
 *  - All [Volume] DB records (title, volume name, page structure + OCR data)
 *  - All [VolumeMeta] DB records (reading progress, bookmarks, sync anchors, EN pairings)
 *  - All Anki flashcards
 *
 * **What is NOT backed up:**
 *  - Actual image files (too large; re-import from original source if needed)
 *  - JMdict cache (reload from the original JSON file)
 *
 * **Restore behaviour:**
 *  - Replaces the entire DB and Anki deck with backup contents.
 *  - Image covers will appear as placeholders until volumes are re-imported
 *    on a fresh device; on the same device existing images continue to work.
 *
 * Backup file format version 1:
 * ```json
 * {
 *   "version": 1,
 *   "exportedAt": "2026-04-11T12:00:00Z",
 *   "volumes": [ …Volume… ],
 *   "meta":    [ …VolumeMeta… ],
 *   "ankiCards": [ …AnkiManager.Card… ]
 * }
 * ```
 */
object BackupManager {

    private const val BACKUP_FILE = "moku_backup.json"
    private const val AUTHORITY   = "com.mokuro.reader.fileprovider"
    private const val CURRENT_VERSION = 1

    private val gson = Gson()
    private val dateFmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)

    // ── Backup ────────────────────────────────────────────────────────────────

    /**
     * Write a backup JSON file and return a shareable content:// URI.
     * Must be called from a background thread.
     */
    suspend fun createBackup(context: Context, db: AppDatabase): Uri {
        val volumes    = db.volumeDao().getAll()
        val meta       = db.metaDao().getAll()
        val ankiCards  = AnkiManager.getCards(context)

        val payload = mapOf(
            "version"    to CURRENT_VERSION,
            "exportedAt" to dateFmt.format(Date()),
            "volumes"    to volumes,
            "meta"       to meta,
            "ankiCards"  to ankiCards
        )

        val file = backupFile(context)
        file.writeText(gson.toJson(payload))

        return FileProvider.getUriForFile(context.applicationContext, AUTHORITY, file)
    }

    // ── Restore ───────────────────────────────────────────────────────────────

    /**
     * Restore from a backup JSON URI. Replaces the entire DB and Anki deck.
     * Must be called from a background thread.
     *
     * @throws Exception if the file can't be read or the version is unsupported.
     */
    suspend fun restoreBackup(context: Context, db: AppDatabase, uri: Uri) {
        val jsonText = context.contentResolver.openInputStream(uri)
            ?.bufferedReader()?.readText()
            ?: throw Exception("Cannot read backup file")

        val root = JsonParser.parseString(jsonText).asJsonObject
        val version = root.get("version")?.asInt ?: 0
        if (version < 1 || version > CURRENT_VERSION) {
            throw Exception("Unsupported backup version: $version")
        }

        val volumes = gson.fromJson(
            root.getAsJsonArray("volumes"), Array<Volume>::class.java
        )?.toList() ?: emptyList()

        val meta = gson.fromJson(
            root.getAsJsonArray("meta"), Array<VolumeMeta>::class.java
        )?.toList() ?: emptyList()

        val ankiCards = gson.fromJson(
            root.getAsJsonArray("ankiCards"), Array<AnkiManager.Card>::class.java
        )?.toList() ?: emptyList()

        // Replace DB
        db.volumeDao().deleteAll()
        db.metaDao().deleteAll()
        for (v in volumes) db.volumeDao().insert(v)
        for (m in meta)    db.metaDao().insert(m)

        // Replace Anki deck
        AnkiManager.restoreCards(context, ankiCards)
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private fun backupFile(context: Context) = File(context.filesDir, BACKUP_FILE)

    fun backupSizeDescription(context: Context): String {
        val f = backupFile(context)
        if (!f.exists()) return ""
        val kb = f.length() / 1024
        return if (kb < 1024) "${kb} KB" else "${"%.1f".format(kb / 1024f)} MB"
    }
}
