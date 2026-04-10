package com.mokuro.reader.data

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "meta")
data class VolumeMeta(
    @PrimaryKey val id: String,
    val lastPage: Int = 0,
    val bookmarksJson: String = "[]",
    val pairedEnId: String? = null,
    val syncAnchorsJson: String = "[]"
)
