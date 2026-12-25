package com.uplift.app.data.local.db

import android.database.sqlite.SQLiteConstraintException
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

    @Test
    fun migrate1To5_preservesStage5AlarmsAndAddsRemoteColumnsOutboxAndFcmDedup() {
        helper.createDatabase(TEST_DB_V5, 1).apply {
            execSQL("INSERT INTO app_metadata (`key`, `value`) VALUES ('schema_check', 'ok')")
            close()
        }
        helper.runMigrationsAndValidate(TEST_DB_V5, 2, true, UpliftDatabase.MIGRATION_1_2).close()
        helper.runMigrationsAndValidate(TEST_DB_V5, 3, true, UpliftDatabase.MIGRATION_2_3).close()

        val v4 = helper.runMigrationsAndValidate(TEST_DB_V5, 4, true, UpliftDatabase.MIGRATION_3_4)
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
                'al-p1', 'u-1', 1, 'PERSONAL', NULL, NULL, 'Morning', 7, 0, '2026-12-24', 0,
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
                'inst-p1', 'al-p1', 'u-1', 'PRIMARY', 1798075800000, 'RINGING',
                'FOREGROUND_SERVICE', NULL, 0, NULL, NULL, 1798075800000,
                1798076700000, NULL, NULL, NULL, 1798075800000
            )
            """.trimIndent(),
        )
        v4.close()

        val v5 = helper.runMigrationsAndValidate(TEST_DB_V5, 5, true, UpliftDatabase.MIGRATION_4_5)
        v5.execSQL("PRAGMA foreign_keys = ON")

        // Stage 5 personal alarm and instance preserved with exact defaults across all 11 local_alarms columns.
        v5.query(
            """
            SELECT requested_by_user_id, remote_state_version, server_status, migration_state,
                   scheduled_device_id, request_expires_at_epoch_ms, server_scheduled_at_epoch_ms,
                   primary_triggered_at_epoch_ms, requires_reconcile_before_ring,
                   last_reconciled_at_epoch_ms, cancel_reason
            FROM local_alarms WHERE id = 'al-p1'
            """.trimIndent(),
        ).use { c ->
            assertTrue(c.moveToFirst())
            assertTrue(c.isNull(0)) // requested_by_user_id
            assertEquals(0, c.getInt(1)) // remote_state_version
            assertTrue(c.isNull(2)) // server_status
            assertEquals("none", c.getString(3)) // migration_state NOT NULL DEFAULT 'none'
            assertTrue(c.isNull(4)) // scheduled_device_id
            assertTrue(c.isNull(5)) // request_expires_at_epoch_ms
            assertTrue(c.isNull(6)) // server_scheduled_at_epoch_ms
            assertTrue(c.isNull(7)) // primary_triggered_at_epoch_ms
            assertEquals(0, c.getInt(8)) // requires_reconcile_before_ring
            assertTrue(c.isNull(9)) // last_reconciled_at_epoch_ms
            assertTrue(c.isNull(10)) // cancel_reason
        }
        v5.query(
            "SELECT trigger_evidence, server_sync_state FROM alarm_instances WHERE id = 'inst-p1'",
        ).use { c ->
            assertTrue(c.moveToFirst())
            assertEquals("NONE", c.getString(0))
            assertEquals("LOCAL_ONLY", c.getString(1))
        }
        // Confirm alarm_instances does NOT have primary_triggered_at_epoch_ms (single canonical anchor on local_alarms).
        val instanceCols = mutableSetOf<String>()
        v5.query("PRAGMA table_info(`alarm_instances`)").use { c ->
            while (c.moveToNext()) {
                instanceCols += c.getString(1)
            }
        }
        assertTrue("alarm_instances must not contain primary_triggered_at_epoch_ms", "primary_triggered_at_epoch_ms" !in instanceCols)
        assertTrue("alarm_instances must contain server_sync_state", "server_sync_state" in instanceCols)
        assertTrue("alarm_instances must contain trigger_evidence", "trigger_evidence" in instanceCols)

        // remote_alarm_outbox UNIQUE(owner_user_id, dedup_key) and (alarm_id, status) index enforced.
        v5.execSQL(
            """
            INSERT INTO remote_alarm_outbox (
                id, owner_user_id, alarm_id, dedup_key, action_type, payload_json,
                next_attempt_at_epoch_ms, created_at_epoch_ms, updated_at_epoch_ms
            ) VALUES (
                'out-1', 'u-1', 'al-r1', 'al-r1:triggered', 'REPORT_TRIGGERED', '{}', 1000, 1000, 1000
            )
            """.trimIndent(),
        )
        val outboxDupThrew = try {
            v5.execSQL(
                """
                INSERT INTO remote_alarm_outbox (
                    id, owner_user_id, alarm_id, dedup_key, action_type, payload_json,
                    next_attempt_at_epoch_ms, created_at_epoch_ms, updated_at_epoch_ms
                ) VALUES (
                    'out-2', 'u-1', 'al-r1', 'al-r1:triggered', 'REPORT_TRIGGERED', '{}', 2000, 2000, 2000
                )
                """.trimIndent(),
            )
            false
        } catch (_: SQLiteConstraintException) {
            true
        }
        assertTrue("Expected UNIQUE constraint on remote_alarm_outbox", outboxDupThrew)

        val outboxIndices = mutableSetOf<String>()
        v5.query("PRAGMA index_list(`remote_alarm_outbox`)").use { c ->
            while (c.moveToNext()) outboxIndices += c.getString(1)
        }
        assertTrue("index_remote_alarm_outbox_alarm_id_status" in outboxIndices)

        // fcm_delivery_dedup PK(dedup_key), delivery_id, received_at_epoch_ms, expires_at_epoch_ms + expiry index enforced.
        v5.execSQL(
            """
            INSERT INTO fcm_delivery_dedup (
                dedup_key, delivery_id, owner_user_id, alarm_id, message_type, state_version,
                received_at_epoch_ms, expires_at_epoch_ms
            ) VALUES ('dk-1', 'del-1', 'u-1', 'al-r1', 'ALARM_SCHEDULE_REQUESTED', 1, 1000, 5000)
            """.trimIndent(),
        )
        val fcmDupThrew = try {
            v5.execSQL(
                """
                INSERT INTO fcm_delivery_dedup (
                    dedup_key, delivery_id, owner_user_id, alarm_id, message_type, state_version,
                    received_at_epoch_ms, expires_at_epoch_ms
                ) VALUES ('dk-1', 'del-2', 'u-1', 'al-r1', 'ALARM_SCHEDULE_REQUESTED', 1, 2000, 6000)
                """.trimIndent(),
            )
            false
        } catch (_: SQLiteConstraintException) {
            true
        }
        assertTrue("Expected PK constraint on fcm_delivery_dedup(dedup_key)", fcmDupThrew)

        val dedupIndices = mutableSetOf<String>()
        v5.query("PRAGMA index_list(`fcm_delivery_dedup`)").use { c ->
            while (c.moveToNext()) dedupIndices += c.getString(1)
        }
        assertTrue("index_fcm_delivery_dedup_expires_at_epoch_ms" in dedupIndices)

        // Expiry pruning query works cleanly on expires_at_epoch_ms.
        v5.execSQL(
            """
            INSERT INTO fcm_delivery_dedup (
                dedup_key, delivery_id, owner_user_id, alarm_id, message_type, state_version,
                received_at_epoch_ms, expires_at_epoch_ms
            ) VALUES ('dk-live', 'del-3', 'u-1', 'al-r1', 'ALARM_CANCEL_REQUESTED', 2, 1000, 20000)
            """.trimIndent(),
        )
        v5.execSQL("DELETE FROM fcm_delivery_dedup WHERE expires_at_epoch_ms <= 5000")
        v5.query("SELECT dedup_key, delivery_id FROM fcm_delivery_dedup").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals("dk-live", c.getString(0))
            assertEquals("del-3", c.getString(1))
            assertTrue(!c.moveToNext())
        }

        // Latest-occurrence-only snooze query check.
        v5.execSQL(
            """
            INSERT INTO local_alarms (
                id, owner_user_id, alarm_request_code, alarm_type, label, hour, minute,
                repeat_days_mask, timezone_id, enabled, confirmation_method, snooze_enabled,
                snooze_duration_minutes, max_snooze_count, follow_up_enabled, vibrate_enabled,
                scheduling_precision, status, sync_status, created_at_epoch_ms, updated_at_epoch_ms
            ) VALUES
                ('al-r-snoozed', 'u-1', 2, 'REMOTE', 'Snoozed', 7, 0, 0, 'UTC', 0, 'MATHS', 1, 10, 3, 0, 1, 'EXACT', 'SCHEDULED', 'SYNCED', 100, 100),
                ('al-r-ringing', 'u-1', 3, 'REMOTE', 'Ringing', 7, 5, 0, 'UTC', 0, 'MATHS', 1, 10, 3, 0, 1, 'EXACT', 'SCHEDULED', 'SYNCED', 100, 100)
            """.trimIndent(),
        )
        v5.execSQL(
            """
            INSERT INTO alarm_instances (
                id, alarm_id, owner_user_id, instance_kind, scheduled_for_epoch_ms, state,
                snooze_count, created_at_epoch_ms
            ) VALUES
                ('ir-1', 'al-r-snoozed', 'u-1', 'PRIMARY', 1000, 'SNOOZED', 1, 1000),
                ('ir-2', 'al-r-ringing', 'u-1', 'PRIMARY', 1000, 'SNOOZED', 1, 1000),
                ('ir-3', 'al-r-ringing', 'u-1', 'SNOOZE', 2000, 'RINGING', 1, 2000)
            """.trimIndent(),
        )
        v5.query(
            """
            SELECT la.id FROM local_alarms la
            WHERE la.owner_user_id = 'u-1'
              AND la.alarm_type = 'REMOTE'
              AND (
                  SELECT ai.state FROM alarm_instances ai
                  WHERE ai.alarm_id = la.id
                  ORDER BY ai.created_at_epoch_ms DESC
                  LIMIT 1
              ) = 'SNOOZED'
            """.trimIndent(),
        ).use { c ->
            assertTrue(c.moveToFirst())
            assertEquals("al-r-snoozed", c.getString(0))
            assertTrue(!c.moveToNext())
        }

        // Foreign key cascade still deletes alarm_instances on local_alarms delete.
        v5.execSQL("DELETE FROM local_alarms WHERE id = 'al-p1'")
        v5.query("SELECT COUNT(*) FROM alarm_instances WHERE alarm_id = 'al-p1'").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(0, c.getInt(0))
        }
        v5.close()
    }

    companion object {
        private const val TEST_DB = "uplift-migration-test.db"
        private const val TEST_DB_V3 = "uplift-migration-v3-test.db"
        private const val TEST_DB_V4 = "uplift-migration-v4-test.db"
        private const val TEST_DB_V5 = "uplift-migration-v5-test.db"
    }
}
