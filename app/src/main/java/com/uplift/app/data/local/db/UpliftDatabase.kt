package com.uplift.app.data.local.db

import androidx.room.Database
import androidx.room.RoomDatabase

/**
 * Primary local Room database for Uplift.
 * Stage 1 contains only the bootstrap [AppMetadataEntity].
 */
@Database(
    entities = [AppMetadataEntity::class],
    version = 1,
    exportSchema = true,
)
abstract class UpliftDatabase : RoomDatabase() {

    abstract fun appMetadataDao(): AppMetadataDao

    companion object {
        const val DATABASE_NAME = "uplift.db"
    }
}
