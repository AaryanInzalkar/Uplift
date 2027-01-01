package com.uplift.app.data.local.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.uplift.app.data.local.db.entity.FcmDeliveryDedupEntity

@Dao
interface FcmDeliveryDedupDao {

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(entity: FcmDeliveryDedupEntity): Long

    @Query("SELECT * FROM fcm_delivery_dedup WHERE dedup_key = :dedupKey LIMIT 1")
    suspend fun getByDedupKey(dedupKey: String): FcmDeliveryDedupEntity?

    @Query("SELECT EXISTS(SELECT 1 FROM fcm_delivery_dedup WHERE dedup_key = :dedupKey)")
    suspend fun exists(dedupKey: String): Boolean

    @Query("DELETE FROM fcm_delivery_dedup WHERE dedup_key = :dedupKey AND expires_at_epoch_ms <= :nowEpochMs")
    suspend fun deleteExpiredByDedupKey(dedupKey: String, nowEpochMs: Long): Int

    @Query("DELETE FROM fcm_delivery_dedup WHERE expires_at_epoch_ms <= :nowEpochMs")
    suspend fun pruneExpired(nowEpochMs: Long): Int

    @Query("SELECT COUNT(*) FROM fcm_delivery_dedup")
    suspend fun countAll(): Int
}
