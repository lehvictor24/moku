package com.mokuro.reader.data

import androidx.room.*

@Dao
interface VolumeDao {
    @Query("SELECT * FROM volumes ORDER BY title ASC")
    suspend fun getAll(): List<Volume>

    @Query("SELECT * FROM volumes WHERE id = :id")
    suspend fun getById(id: String): Volume?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(volume: Volume)

    @Query("DELETE FROM volumes WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("DELETE FROM volumes")
    suspend fun deleteAll()
}
