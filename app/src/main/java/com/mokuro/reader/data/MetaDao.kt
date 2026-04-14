package com.mokuro.reader.data

import androidx.room.*

@Dao
interface MetaDao {
    @Query("SELECT * FROM meta")
    suspend fun getAll(): List<VolumeMeta>

    @Query("SELECT * FROM meta WHERE id = :id")
    suspend fun getById(id: String): VolumeMeta?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(meta: VolumeMeta)

    @Query("DELETE FROM meta WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("DELETE FROM meta")
    suspend fun deleteAll()
}
