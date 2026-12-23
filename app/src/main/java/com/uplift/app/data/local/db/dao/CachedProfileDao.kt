package com.uplift.app.data.local.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.uplift.app.data.local.db.entity.CachedProfileEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface CachedProfileDao {

    @Query("SELECT * FROM cached_profiles WHERE id = :userId LIMIT 1")
    fun observeById(userId: String): Flow<CachedProfileEntity?>

    @Query("SELECT * FROM cached_profiles WHERE id = :userId LIMIT 1")
    suspend fun getById(userId: String): CachedProfileEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(profile: CachedProfileEntity)

    @Query("DELETE FROM cached_profiles")
    suspend fun deleteAll()

    @Query("SELECT COUNT(*) FROM cached_profiles")
    suspend fun countAll(): Int
}
