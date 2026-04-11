package com.mokuro.reader.util

import android.content.Context
import android.net.Uri
import com.google.gson.JsonParser
import com.mokuro.reader.model.DictEntry
import com.mokuro.reader.model.Meaning
import java.io.File

object Dictionary {
    private val miniDict: Map<String, DictEntry> = buildMiniDict()

    // Starts loaded with the mini-dict; replaced when a real JMdict is loaded.
    @Volatile private var index: Map<String, DictEntry> = miniDict

    private const val CACHE_FILE = "jmdict_cache.json"

    fun lookup(word: String): DictEntry? = index[word]
    fun entryCount(): Int = index.size

    /**
     * Stream-copy a content URI straight to the private cache file.
     * This avoids holding the full JSON text in memory twice (once for save,
     * once for parse). Call this before [loadFromFile].
     */
    fun copyFromUri(context: Context, uri: Uri): Boolean {
        return try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                File(context.filesDir, CACHE_FILE).outputStream().use { output ->
                    input.copyTo(output)
                }
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Load the JMdict from the private cache file written by [copyFromUri].
     * Returns the number of entries loaded (0 on failure).
     */
    fun loadFromFile(context: Context): Int {
        return try {
            val file = File(context.filesDir, CACHE_FILE)
            if (!file.exists()) return 0
            loadJmdict(file.readText())
        } catch (_: Exception) {
            0
        }
    }

    fun hasCachedFile(context: Context): Boolean =
        File(context.filesDir, CACHE_FILE).exists()

    /** Greedy longest-match tokenizer. Returns list of (text, hasEntry). */
    fun tokenize(text: String): List<Pair<String, Boolean>> {
        val snap = index          // snapshot to avoid races
        val keys = snap.keys.sortedByDescending { it.length }
        val out = mutableListOf<Pair<String, Boolean>>()
        var i = 0
        while (i < text.length) {
            var hit = false
            for (k in keys) {
                if (text.startsWith(k, i)) {
                    out.add(k to true)
                    i += k.length
                    hit = true
                    break
                }
            }
            if (!hit) {
                out.add(text[i].toString() to false)
                i++
            }
        }
        return out
    }

    /** Load and index a JMdict JSON string (jmdict-eng format). */
    fun loadJmdict(jsonString: String): Int {
        return try {
            val root = JsonParser.parseString(jsonString).asJsonObject
            val wordsArr = root.getAsJsonArray("words")
                ?: root.getAsJsonArray("entries")
                ?: return 0
            val idx = mutableMapOf<String, DictEntry>()
            for (wordEl in wordsArr) {
                val w = wordEl.asJsonObject
                val kanjiArr = w.getAsJsonArray("kanji") ?: continue
                val kanaArr  = w.getAsJsonArray("kana")  ?: continue
                val senseArr = w.getAsJsonArray("sense") ?: continue

                val kanjiList = kanjiArr.map { it.asJsonObject.get("text")?.asString ?: "" }.filter { it.isNotEmpty() }
                val kanaList  = kanaArr.map  { it.asJsonObject.get("text")?.asString ?: "" }.filter { it.isNotEmpty() }
                val reading   = kanaList.firstOrNull() ?: ""
                val headword  = kanjiList.firstOrNull() ?: reading

                val meanings = senseArr.mapNotNull { senseEl ->
                    val s = senseEl.asJsonObject
                    val posArr   = s.getAsJsonArray("partOfSpeech")
                    val glossArr = s.getAsJsonArray("gloss") ?: return@mapNotNull null
                    val pos      = posArr?.take(2)?.joinToString(", ") { it.asString } ?: "—"
                    val glosses  = glossArr.mapNotNull { g ->
                        val go = g.asJsonObject
                        val lang = go.get("lang")?.asString
                        if (lang == null || lang == "eng") go.get("text")?.asString else null
                    }
                    if (glosses.isEmpty()) null else Meaning(pos, glosses)
                }
                if (meanings.isEmpty()) continue

                val kanjiTags = kanjiArr.firstOrNull()?.asJsonObject
                    ?.getAsJsonArray("tags")?.map { it.asString } ?: emptyList()
                val isCommon = kanjiTags.any { it in setOf("ichi1", "news1", "spec1", "gai1") }
                val entry = DictEntry(headword, reading, meanings, isCommon, if (isCommon) 3500 else 500)
                for (form in kanjiList + kanaList) {
                    if (form.isNotEmpty() && !idx.containsKey(form)) idx[form] = entry
                }
            }
            index = idx
            idx.size
        } catch (_: Exception) {
            0
        }
    }

    private fun buildMiniDict(): Map<String, DictEntry> = listOf(
        DictEntry("魔法",  "まほう",    listOf(Meaning("Noun",     listOf("magic", "sorcery"))),    true,  1240),
        DictEntry("少女",  "しょうじょ", listOf(Meaning("Noun",     listOf("girl", "young lady"))),  true,  2100),
        DictEntry("戦う",  "たたかう",   listOf(Meaning("Verb(u)",  listOf("to fight"))),             false, 890),
        DictEntry("今日",  "きょう",    listOf(Meaning("Noun",     listOf("today"))),               true,  4500),
        DictEntry("夢",   "ゆめ",     listOf(Meaning("Noun",     listOf("dream"))),               true,  2900),
        DictEntry("世界",  "せかい",    listOf(Meaning("Noun",     listOf("world"))),               true,  5100),
        DictEntry("希望",  "きぼう",    listOf(Meaning("Noun",     listOf("hope"))),                true,  1900),
        DictEntry("力",   "ちから",    listOf(Meaning("Noun",     listOf("strength", "power"))),   true,  4100),
        DictEntry("笑顔",  "えがお",    listOf(Meaning("Noun",     listOf("smile"))),               false, 780),
        DictEntry("信じる", "しんじる",  listOf(Meaning("Verb(ru)", listOf("to believe"))),           true,  1800),
        DictEntry("輝く",  "かがやく",  listOf(Meaning("Verb(u)",  listOf("to shine"))),             false, 540),
        DictEntry("星",   "ほし",     listOf(Meaning("Noun",     listOf("star"))),                true,  2200),
        DictEntry("諦める", "あきらめる", listOf(Meaning("Verb(ru)", listOf("to give up"))),           false, 620),
        DictEntry("待つ",  "まつ",     listOf(Meaning("Verb(u)",  listOf("to wait"))),              true,  3200),
        DictEntry("私",   "わたし",    listOf(Meaning("Pronoun",  listOf("I", "me"))),              true,  5000),
        DictEntry("君",   "きみ",     listOf(Meaning("Pronoun",  listOf("you"))),                 true,  3800),
        DictEntry("好き",  "すき",     listOf(Meaning("Adj(na)",  listOf("liked"))),               true,  4200),
        DictEntry("嘘",   "うそ",     listOf(Meaning("Noun",     listOf("lie"))),                 true,  2600),
        DictEntry("代償",  "だいしょう", listOf(Meaning("Noun",     listOf("price", "compensation"))), false, 420),
        DictEntry("笑う",  "わらう",    listOf(Meaning("Verb(u)",  listOf("to laugh"))),             true,  2800)
    ).associateBy { it.word }
}
