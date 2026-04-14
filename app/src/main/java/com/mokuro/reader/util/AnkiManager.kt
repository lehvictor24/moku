package com.mokuro.reader.util

import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.mokuro.reader.model.DictEntry
import java.io.File

/**
 * Manages a local Anki flash-card deck.
 *
 * Cards are stored in [CARDS_FILE] as a JSON array.
 * Call [exportTsv] to produce a tab-separated file importable into Anki desktop
 * or AnkiDroid (File → Import).
 *
 * Export format (3-column TSV):
 *   Col 1 – Front: Japanese word
 *   Col 2 – Back : 【reading】 + meanings (HTML)
 *   Col 3 – Tags : "moku"
 */
object AnkiManager {

    private const val CARDS_FILE = "anki_cards.json"
    private const val EXPORT_FILE = "moku_anki_export.txt"
    private const val AUTHORITY   = "com.mokuro.reader.fileprovider"

    private val gson = Gson()

    data class Card(
        val word: String,
        val reading: String,
        val meanings: String,   // HTML-safe, ready for Anki back field
        val addedAt: Long = System.currentTimeMillis()
    )

    // ── Public API ────────────────────────────────────────────────────────────

    /**
     * Add a dictionary entry as a card. Returns true if it was newly added,
     * false if the word was already in the deck.
     */
    fun addCard(context: Context, entry: DictEntry): Boolean {
        val cards = load(context).toMutableList()
        if (cards.any { it.word == entry.word }) return false
        val back = buildBack(entry)
        cards.add(Card(entry.word, entry.reading, back))
        save(context, cards)
        return true
    }

    /** Remove a card by word. No-op if not present. */
    fun removeCard(context: Context, word: String) {
        val cards = load(context).toMutableList()
        if (cards.removeAll { it.word == word }) save(context, cards)
    }

    fun hasCard(context: Context, word: String): Boolean =
        load(context).any { it.word == word }

    fun cardCount(context: Context): Int = load(context).size

    fun hasCards(context: Context): Boolean = cardCount(context) > 0

    fun getCards(context: Context): List<Card> = load(context)

    /** Replace the entire deck with the given list (used by BackupManager). */
    fun restoreCards(context: Context, cards: List<Card>) = save(context, cards)

    /**
     * Export all cards to a tab-separated text file and return a
     * content:// URI (via FileProvider) that can be shared via Intent.
     */
    fun exportTsv(context: Context): Uri {
        val cards = load(context)
        val file = File(context.filesDir, EXPORT_FILE)
        file.bufferedWriter().use { w ->
            w.appendLine("#separator:Tab")
            w.appendLine("#html:true")
            w.appendLine("#tags column:3")
            for (card in cards) {
                // Escape tabs inside fields (shouldn't occur, but defensive)
                val front = card.word.replace("\t", " ")
                val back  = "【${card.reading}】<br>${card.meanings}".replace("\t", " ")
                w.appendLine("$front\t$back\tmoku")
            }
        }
        return FileProvider.getUriForFile(context.applicationContext, AUTHORITY, file)
    }

    fun clear(context: Context) { cardsFile(context).delete() }

    // ── Private helpers ───────────────────────────────────────────────────────

    private fun cardsFile(context: Context) = File(context.filesDir, CARDS_FILE)

    private fun load(context: Context): List<Card> {
        val file = cardsFile(context)
        if (!file.exists()) return emptyList()
        return try {
            gson.fromJson(file.readText(), object : TypeToken<List<Card>>() {}.type)
                ?: emptyList()
        } catch (_: Exception) { emptyList() }
    }

    private fun save(context: Context, cards: List<Card>) {
        cardsFile(context).writeText(gson.toJson(cards))
    }

    /**
     * Build the HTML back field: meanings grouped by part-of-speech,
     * up to 3 sense groups × 4 glosses each.
     */
    private fun buildBack(entry: DictEntry): String =
        entry.meanings.take(3).joinToString("<br>") { m ->
            "<i>${m.pos}</i>  ${m.en.take(4).joinToString("; ")}"
        }
}
