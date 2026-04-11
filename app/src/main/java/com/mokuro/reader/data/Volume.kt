package com.mokuro.reader.data

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "volumes")
data class Volume(
    @PrimaryKey val id: String,
    val title: String,
    val volume: String,
    val pagesJson: String,   // JSON-serialised List<MangaPage>
    val isEnglish: Boolean = false
)
