package com.uplift.app.data.local.db

import androidx.room.testing.MigrationTestHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class UpliftDatabaseMigrationTest {

    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        UpliftDatabase::class.java,
    )

    @Test
    fun migrate1To2_preservesMetadataAndCreatesCachedProfilesTable() {
        helper.createDatabase(TEST_DB, 1).apply {
            execSQL(
                "INSERT INTO app_metadata (`key`, `value`) VALUES ('schema_check', 'ok')",
            )
            close()
        }

        val migrated = helper.runMigrationsAndValidate(
            TEST_DB,
            2,
            true,
            UpliftDatabase.MIGRATION_1_2,
        )

        migrated.query("SELECT `value` FROM app_metadata WHERE `key` = 'schema_check'").use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals("ok", cursor.getString(0))
        }

        migrated.execSQL(
            """
            INSERT INTO cached_profiles
                (id, username, display_name, bio, avatar_path, onboarding_completed_at, updated_at_epoch_ms)
            VALUES
                ('u-1', 'alice', 'Alice', 'Hello', NULL, NULL, 123456)
            """.trimIndent(),
        )
        migrated.query("SELECT username FROM cached_profiles WHERE id = 'u-1'").use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals("alice", cursor.getString(0))
        }
        migrated.close()
    }

    @Test
    fun migrate1To3_preservesProfilesAndCreatesCircleCacheTables() {
        helper.createDatabase(TEST_DB_V3, 1).apply {
            execSQL(
                "INSERT INTO app_metadata (`key`, `value`) VALUES ('schema_check', 'ok')",
            )
            close()
        }

        val v2 = helper.runMigrationsAndValidate(
            TEST_DB_V3,
            2,
            true,
            UpliftDatabase.MIGRATION_1_2,
        )
        v2.execSQL(
            """
            INSERT INTO cached_profiles
                (id, username, display_name, bio, avatar_path, onboarding_completed_at, updated_at_epoch_ms)
            VALUES
                ('u-1', 'alice', 'Alice', 'Hello', NULL, NULL, 123456)
            """.trimIndent(),
        )
        v2.close()

        val v3 = helper.runMigrationsAndValidate(
            TEST_DB_V3,
            3,
            true,
            UpliftDatabase.MIGRATION_2_3,
        )

        v3.query("SELECT username FROM cached_profiles WHERE id = 'u-1'").use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals("alice", cursor.getString(0))
        }

        v3.execSQL(
            """
            INSERT INTO cached_circles
                (id, name, description, image_path, owner_user_id, my_role, member_count, preview_members_json, latest_activity_type, latest_activity_at, created_at, updated_at, synced_at_epoch_ms)
            VALUES
                ('c-1', 'Study Squad', 'Daily', NULL, 'u-1', 'owner', 1, '[]', 'circle_created', '2026-12-23T00:00:00Z', '2026-12-23T00:00:00Z', '2026-12-23T00:00:00Z', 123456)
            """.trimIndent(),
        )
        v3.execSQL(
            """
            INSERT INTO cached_circle_members
                (circle_id, user_id, role, joined_at, username, display_name, bio, avatar_path, synced_at_epoch_ms)
            VALUES
                ('c-1', 'u-1', 'owner', '2026-12-23T00:00:00Z', 'alice', 'Alice', NULL, NULL, 123456)
            """.trimIndent(),
        )
        v3.execSQL(
            """
            INSERT INTO cached_circle_activities
                (id, circle_id, actor_user_id, target_user_id, event_type, summary_json, created_at)
            VALUES
                ('a-1', 'c-1', 'u-1', NULL, 'circle_created', '{}', '2026-12-23T00:00:00Z')
            """.trimIndent(),
        )

        v3.query("SELECT name FROM cached_circles WHERE id = 'c-1'").use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals("Study Squad", cursor.getString(0))
        }
        v3.query("SELECT COUNT(*) FROM cached_circle_members WHERE circle_id = 'c-1'").use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals(1, cursor.getInt(0))
        }
        v3.query("SELECT COUNT(*) FROM cached_circle_activities WHERE circle_id = 'c-1'").use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals(1, cursor.getInt(0))
        }
        v3.close()
    }

    @Test
    fun migrate1To4_preservesCirclesAndCreatesLocalAlarmTablesWithCascade() {
        helper.createDatabase(TEST_DB_V4, 1).apply {
            execSQL("INSERT INTO app_metadata (`key`, `value`) VALUES ('schema_check', 'ok')")
            close()
        }

        val v2 = helper.runMigrationsAndValidate(TEST_DB_V4, 2, true, UpliftDatabase.MIGRATION_1_2)
        v2.execSQL(
            """
            INSERT INTO cached_profiles
                (id, username, display_name, bio, avatar_path, onboarding_completed_at, updated_at_epoch_ms)
            VALUES ('u-1', 'alice', 'Alice', NULL, NULL, NULL, 123456)
            """.trimIndent(),
        )
        v2.close()

        val v3 = helper.runMigrationsAndValidate(TEST_DB_V4, 3, true, UpliftDatabase.MIGRATION_2_3)
        v3.close()

        val v4 = helper.runMigrationsAndValidate(TEST_DB_V4, 4, true, UpliftDatabase.MIGRATION_3_4)
        v4.execSQL("PRAGMA foreign_keys = ON")

        v4.query("SELECT username FROM cached_profiles WHERE id = 'u-1'").use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals("alice", cursor.getString(0))
        }

        v4.execSQL(
            """
            INSERT INTO local_alarms (
                id, owner_user_id, alarm_request_code, alarm_type, circle_id, sender_display_name,
                label, hour, minute, scheduled_date_iso, repeat_days_mask, timezone_id,
                next_trigger_at_epoch_ms, enabled, confirmation_method, snooze_enabled,
                snooze_duration_minutes, max_snooze_count, follow_up_enabled,
                follow_up_delay_minutes, vibrate_enabled, scheduling_precision, status,
                sync_status, created_at_epoch_ms, updated_at_epoch_ms
            ) VALUES (
                'al-1', 'u-1', 1, 'PERSONAL', NULL, NULL, 'Wake up', 7, 0, '2026-12-24', 0,
                'Asia/Kolkata', 1798075800000, 1, 'MATHS', 1, 10, 3, 1, 10, 1,
                'EXACT', 'SCHEDULED', 'LOCAL_ONLY', 123456, 123456
            )
            """.trimIndent(),
        )
        v4.execSQL(
            """
            INSERT INTO alarm_instances (
                id, alarm_id, owner_user_id, instance_kind, scheduled_for_epoch_ms, state,
                delivery_mode, resolution_reason, snooze_count, snooze_until_epoch_ms,
                follow_up_at_epoch_ms, triggered_at_epoch_ms, auto_silence_at_epoch_ms,
                stopped_at_epoch_ms, confirmed_at_epoch_ms, confirmation_deadline_epoch_ms,
                created_at_epoch_ms
            ) VALUES (
                'inst-1', 'al-1', 'u-1', 'PRIMARY', 1798075800000, 'RINGING',
                'FOREGROUND_SERVICE', NULL, 0, NULL, NULL, 1798075800000,
                1798076700000, NULL, NULL, NULL, 1798075800000
            )
            """.trimIndent(),
        )

        v4.execSQL("DELETE FROM local_alarms WHERE id = 'al-1'")
        v4.query("SELECT COUNT(*) FROM alarm_instances WHERE alarm_id = 'al-1'").use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals(0, cursor.getInt(0))
        }
        v4.close()
    }

    companion object {
        private const val TEST_DB = "uplift-migration-test.db"
        private const val TEST_DB_V3 = "uplift-migration-v3-test.db"
        private const val TEST_DB_V4 = "uplift-migration-v4-test.db"
    }
}
