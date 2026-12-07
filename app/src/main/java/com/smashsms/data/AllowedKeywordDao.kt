package com.smashsms.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface AllowedKeywordDao {
    @Insert
    suspend fun insert(keyword: AllowedKeyword): Long

    @Query("SELECT * FROM allowed_keywords ORDER BY createdAt DESC, id DESC")
    fun observeAll(): Flow<List<AllowedKeyword>>

    @Query("SELECT * FROM allowed_keywords WHERE enabled = 1 ORDER BY createdAt DESC, id DESC")
    suspend fun getEnabled(): List<AllowedKeyword>

    @Query("UPDATE allowed_keywords SET enabled = :enabled WHERE id = :id")
    suspend fun setEnabled(id: Long, enabled: Boolean)

    @Query("DELETE FROM allowed_keywords WHERE id = :id")
    suspend fun deleteById(id: Long)
}
