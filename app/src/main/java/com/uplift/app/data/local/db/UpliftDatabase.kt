package com.uplift.app.data.local.db

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.uplift.app.data.local.db.dao.CachedCircleDao
import com.uplift.app.data.local.db.dao.CachedProfileDao
import com.uplift.app.data.local.db.entity.CachedCircleActivityEntity
import com.uplift.app.data.local.db.entity.CachedCircleEntity
import com.uplift.app.data.local.db.entity.CachedCircleMemberEntity
import com.uplift.app.data.local.db.entity.CachedProfileEntity

/**
 * Primary local Room database for Uplift.
 * - v1: Stage 1 bootstrap [AppMetadataEntity]
 * - v2: Stage 3 [CachedProfileEntity]
 * - v3: Stage 4 [CachedCircleEntity], [CachedCircleMemberEntity], [CachedCircleActivityEntity]
 */
@Database(
    entities = [
        AppMetadataEntity::class,
        CachedProfileEntity::class,
        CachedCircleEntity::class,
        CachedCircleMemberEntity::class,
        CachedCircleActivityEntity::class,
    ],
    version = 3,
    exportSchema = true,
)
abstract class UpliftDatabase : RoomDatabase() {

    abstract fun appMetadataDao(): AppMetadataDao
    abstract fun cachedProfileDao(): CachedProfileDao
    abstract fun cachedCircleDao(): CachedCircleDao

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

        val MIGRATION_2_3: Migration = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `cached_circles` (
                        `id` TEXT NOT NULL,
                        `name` TEXT NOT NULL,
                        `description` TEXT,
                        `image_path` TEXT,
                        `owner_user_id` TEXT NOT NULL,
                        `my_role` TEXT NOT NULL,
                        `member_count` INTEGER NOT NULL,
                        `preview_members_json` TEXT NOT NULL,
                        `latest_activity_type` TEXT,
                        `latest_activity_at` TEXT,
                        `created_at` TEXT NOT NULL,
                        `updated_at` TEXT NOT NULL,
                        `synced_at_epoch_ms` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `cached_circle_members` (
                        `circle_id` TEXT NOT NULL,
                        `user_id` TEXT NOT NULL,
                        `role` TEXT NOT NULL,
                        `joined_at` TEXT NOT NULL,
                        `username` TEXT NOT NULL,
                        `display_name` TEXT NOT NULL,
                        `bio` TEXT,
                        `avatar_path` TEXT,
                        `synced_at_epoch_ms` INTEGER NOT NULL,
                        PRIMARY KEY(`circle_id`, `user_id`)
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_cached_circle_members_circle_id` ON `cached_circle_members` (`circle_id`)",
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `cached_circle_activities` (
                        `id` TEXT NOT NULL,
                        `circle_id` TEXT NOT NULL,
                        `actor_user_id` TEXT,
                        `target_user_id` TEXT,
                        `event_type` TEXT NOT NULL,
                        `summary_json` TEXT NOT NULL,
                        `created_at` TEXT NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_cached_circle_activities_circle_id_created_at_id` ON `cached_circle_activities` (`circle_id`, `created_at`, `id`)",
                )
            }
        }
    }
}
