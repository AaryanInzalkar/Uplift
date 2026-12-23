package com.uplift.app.data.local.db

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.uplift.app.data.local.db.dao.CachedProfileDao
import com.uplift.app.data.local.db.entity.CachedProfileEntity

/**
 * Primary local Room database for Uplift.
 * - v1: Stage 1 bootstrap [AppMetadataEntity]
 * - v2: Stage 3 [CachedProfileEntity]
 */
@Database(
    entities = [
        AppMetadataEntity::class,
        CachedProfileEntity::class,
    ],
    version = 2,
    exportSchema = true,
)
abstract class UpliftDatabase : RoomDatabase() {

    abstract fun appMetadataDao(): AppMetadataDao
    abstract fun cachedProfileDao(): CachedProfileDao

    companion object {
        const val DATABASE_NAME = "uplift.db"

        val MIGRATION_1_2: Migration = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `cached_profiles` (
                        `id` TEXT NOT NULL,
                        `username` TEXT NOT NULL,
                        `display_name` TEXT NOT NULL,
                        `bio` TEXT,
                        `avatar_path` TEXT,
                        `onboarding_completed_at` TEXT,
                        `updated_at_epoch_ms` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent(),
                )
            }
        }
    }
}
