package com.mokuro.reader.util

import com.google.gson.JsonParser
import com.mokuro.reader.model.MangaPage
import com.mokuro.reader.model.TextBlock

data class ParsedVolume(
    val title: String,
    val volume: String,
    val pages: List<MangaPage>
)

object MokuroParser {
    fun parse(json: String): ParsedVolume {
        val root = JsonParser.parseString(json).asJsonObject
        val title = root.get("title")?.asString
            ?: root.get("volume_uuid")?.asString
            ?: "Untitled"
        val volume = root.get("volume")?.asString ?: ""
        val defaultW = root.get("img_width")?.asInt ?: 844
        val defaultH = root.get("img_height")?.asInt ?: 1200
        val pagesArr = root.getAsJsonArray("pages") ?: return ParsedVolume(title, volume, emptyList())

        val pages = pagesArr.map { pageEl ->
            val p = pageEl.asJsonObject
            val imgPath = p.get("img_path")?.asString ?: p.get("img")?.asString
            val w = p.get("img_width")?.asInt ?: defaultW
            val h = p.get("img_height")?.asInt ?: defaultH
            val blocksArr = p.getAsJsonArray("blocks")
            val blocks = blocksArr?.map { blockEl ->
                val b = blockEl.asJsonObject
                val boxArr = b.getAsJsonArray("box")
                val box = boxArr?.map { it.asInt } ?: listOf(0, 0, 0, 0)
                val vertical = b.get("vertical")?.asBoolean ?: true
                val linesArr = b.getAsJsonArray("lines")
                val lines = linesArr?.map { it.asString } ?: emptyList()
                TextBlock(box, vertical, lines)
            } ?: emptyList()
            MangaPage(imgPath, null, w, h, blocks)
        }
        return ParsedVolume(title, volume, pages)
    }
}
