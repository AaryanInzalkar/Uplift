package com.uplift.app.data.local.db

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.uplift.app.data.local.db.dao.CachedCircleDao
import com.uplift.app.data.local.db.dao.CachedProfileDao
import com.uplift.app.data.local.db.dao.LocalAlarmDao
import com.uplift.app.data.local.db.entity.AlarmInstanceEntity
import com.uplift.app.data.local.db.entity.CachedCircleActivityEntity
import com.uplift.app.data.local.db.entity.CachedCircleEntity
import com.uplift.app.data.local.db.entity.CachedCircleMemberEntity
import com.uplift.app.data.local.db.entity.CachedProfileEntity
import com.uplift.app.data.local.db.entity.LocalAlarmEntity

/**
 * Primary local Room database for Uplift.
 * - v1: Stage 1 bootstrap [AppMetadataEntity]
 * - v2: Stage 3 [CachedProfileEntity]
 * - v3: Stage 4 [CachedCircleEntity], [CachedCircleMemberEntity], [CachedCircleActivityEntity]
 * - v4: Stage 5 [LocalAlarmEntity], [AlarmInstanceEntity]
 */
@Database(
    entities = [
        AppMetadataEntity::class,
        CachedProfileEntity::class,
        CachedCircleEntity::class,
        CachedCircleMemberEntity::class,
        CachedCircleActivityEntity::class,
        LocalAlarmEntity::class,
        AlarmInstanceEntity::class,
    ],
    version = 4,
    exportSchema = true,
)
abstract class UpliftDatabase : RoomDatabase() {

    abstract fun appMetadataDao(): AppMetadataDao
    abstract fun cachedProfileDao(): CachedProfileDao
    abstract fun cachedCircleDao(): CachedCircleDao
    abstract fun localAlarmDao(): LocalAlarmDao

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

        val MIGRATION_3_4: Migration = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `local_alarms` (
                        `id` TEXT NOT NULL,
                        `owner_user_id` TEXT NOT NULL,
                        `alarm_request_code` INTEGER NOT NULL,
                        `alarm_type` TEXT NOT NULL,
                        `circle_id` TEXT,
                        `sender_display_name` TEXT,
                        `label` TEXT,
                        `hour` INTEGER NOT NULL,
                        `minute` INTEGER NOT NULL,
                        `scheduled_date_iso` TEXT,
                        `repeat_days_mask` INTEGER NOT NULL,
                        `timezone_id` TEXT NOT NULL,
                        `next_trigger_at_epoch_ms` INTEGER,
                        `enabled` INTEGER NOT NULL,
                        `confirmation_method` TEXT NOT NULL,
                        `snooze_enabled` INTEGER NOT NULL,
                        `snooze_duration_minutes` INTEGER NOT NULL,
                        `max_snooze_count` INTEGER NOT NULL,
                        `follow_up_enabled` INTEGER NOT NULL,
                        `follow_up_delay_minutes` INTEGER,
                        `vibrate_enabled` INTEGER NOT NULL,
                        `scheduling_precision` TEXT NOT NULL,
                        `status` TEXT NOT NULL,
                        `sync_status` TEXT NOT NULL,
                        `created_at_epoch_ms` INTEGER NOT NULL,
                        `updated_at_epoch_ms` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_local_alarms_owner_user_id_enabled_next_trigger_at_epoch_ms` ON `local_alarms` (`owner_user_id`, `enabled`, `next_trigger_at_epoch_ms`)",
                )
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS `index_local_alarms_alarm_request_code` ON `local_alarms` (`alarm_request_code`)",
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `alarm_instances` (
                        `id` TEXT NOT NULL,
                        `alarm_id` TEXT NOT NULL,
                        `owner_user_id` TEXT NOT NULL,
                        `instance_kind` TEXT NOT NULL,
                        `scheduled_for_epoch_ms` INTEGER NOT NULL,
                        `state` TEXT NOT NULL,
                        `delivery_mode` TEXT,
                        `resolution_reason` TEXT,
                        `snooze_count` INTEGER NOT NULL,
                        `snooze_until_epoch_ms` INTEGER,
                        `follow_up_at_epoch_ms` INTEGER,
                        `triggered_at_epoch_ms` INTEGER,
                        `auto_silence_at_epoch_ms` INTEGER,
                        `stopped_at_epoch_ms` INTEGER,
                        `confirmed_at_epoch_ms` INTEGER,
                        `confirmation_deadline_epoch_ms` INTEGER,
                        `created_at_epoch_ms` INTEGER NOT NULL,
                        PRIMARY KEY(`id`),
                        FOREIGN KEY(`alarm_id`) REFERENCES `local_alarms`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_alarm_instances_alarm_id_created_at_epoch_ms` ON `alarm_instances` (`alarm_id`, `created_at_epoch_ms`)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_alarm_instances_owner_user_id_state` ON `alarm_instances` (`owner_user_id`, `state`)",
                )
            }
        }
    }
}
