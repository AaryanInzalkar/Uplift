package com.uplift.app.data.local.db

import android.database.sqlite.SQLiteConstraintException
import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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

    @Test
    fun migrate1To6_preservesV5TablesAndCreatesSenderRefreshAndSentAlarmTables() {
        helper.createDatabase(TEST_DB_V6, 1).apply {
            execSQL("INSERT INTO app_metadata (`key`, `value`) VALUES ('schema_check', 'ok')")
            close()
        }
        helper.runMigrationsAndValidate(TEST_DB_V6, 2, true, UpliftDatabase.MIGRATION_1_2).close()
        helper.runMigrationsAndValidate(TEST_DB_V6, 3, true, UpliftDatabase.MIGRATION_2_3).close()
        helper.runMigrationsAndValidate(TEST_DB_V6, 4, true, UpliftDatabase.MIGRATION_3_4).close()

        val v5 = helper.runMigrationsAndValidate(TEST_DB_V6, 5, true, UpliftDatabase.MIGRATION_4_5)
        v5.execSQL(
            """
            INSERT INTO local_alarms (
                id, owner_user_id, alarm_request_code, alarm_type, label, hour, minute,
                repeat_days_mask, timezone_id, enabled, confirmation_method, snooze_enabled,
                snooze_duration_minutes, max_snooze_count, follow_up_enabled, vibrate_enabled,
                scheduling_precision, status, sync_status, created_at_epoch_ms, updated_at_epoch_ms
            ) VALUES (
                'al-keep-v6', 'u-1', 1, 'PERSONAL', 'Keep', 7, 0, 0, 'UTC', 1, 'MATHS', 1, 10, 3, 0, 1,
                'EXACT', 'SCHEDULED', 'LOCAL_ONLY', 100, 100
            )
            """.trimIndent(),
        )
        v5.close()

        val v6 = helper.runMigrationsAndValidate(TEST_DB_V6, 6, true, UpliftDatabase.MIGRATION_5_6)
        v6.query("SELECT label FROM local_alarms WHERE id = 'al-keep-v6'").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals("Keep", c.getString(0))
        }

        // sender_refresh_state defaults and PK enforcement.
        v6.execSQL(
            "INSERT INTO sender_refresh_state (owner_user_id, updated_at_epoch_ms) VALUES ('u-1', 500)",
        )
        v6.query(
            "SELECT generation_epoch, requested_generation, completed_generation FROM sender_refresh_state WHERE owner_user_id = 'u-1'",
        ).use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(0L, c.getLong(0))
            assertEquals(0L, c.getLong(1))
            assertEquals(0L, c.getLong(2))
        }
        val dupRefreshThrew = try {
            v6.execSQL(
                "INSERT INTO sender_refresh_state (owner_user_id, updated_at_epoch_ms) VALUES ('u-1', 600)",
            )
            false
        } catch (_: SQLiteConstraintException) {
            true
        }
        assertTrue("Expected PK constraint on sender_refresh_state", dupRefreshThrew)

        // cached_sent_remote_alarms composite PK & indices.
        v6.execSQL(
            """
            INSERT INTO cached_sent_remote_alarms (
                owner_user_id, alarm_id, recipient_user_id, circle_id, scheduled_at_iso,
                scheduled_at_epoch_ms, timezone_id, label, confirmation_method, status,
                state_version, follow_up_enabled, created_at_iso, created_at_epoch_ms,
                updated_at_iso, last_change_xid, synced_at_epoch_ms
            ) VALUES (
                'u-1', 'sr-1', 'u-2', NULL, '2026-12-28T07:00:00Z', 1798441200000, 'UTC',
                'Sent', 'maths', 'scheduled', 1, 0, '2026-12-27T01:00:00Z', 1798333200000,
                '2026-12-27T01:00:00Z', '100', 1798333200000
            )
            """.trimIndent(),
        )
        val dupSentThrew = try {
            v6.execSQL(
                """
                INSERT INTO cached_sent_remote_alarms (
                    owner_user_id, alarm_id, recipient_user_id, circle_id, scheduled_at_iso,
                    scheduled_at_epoch_ms, timezone_id, label, confirmation_method, status,
                    state_version, follow_up_enabled, created_at_iso, created_at_epoch_ms,
                    updated_at_iso, last_change_xid, synced_at_epoch_ms
                ) VALUES (
                    'u-1', 'sr-1', 'u-2', NULL, '2026-12-28T07:00:00Z', 1798441200000, 'UTC',
                    'Dup', 'maths', 'scheduled', 2, 0, '2026-12-27T01:00:00Z', 1798333200000,
                    '2026-12-27T01:00:00Z', '101', 1798333200000
                )
                """.trimIndent(),
            )
            false
        } catch (_: SQLiteConstraintException) {
            true
        }
        assertTrue("Expected composite PK constraint on cached_sent_remote_alarms", dupSentThrew)

        val sentIndices = mutableSetOf<String>()
        v6.query("PRAGMA index_list(`cached_sent_remote_alarms`)").use { c ->
            while (c.moveToNext()) sentIndices += c.getString(1)
        }
        assertTrue("index_cached_sent_remote_alarms_owner_user_id_created_at_epoch_ms_alarm_id" in sentIndices)
        assertTrue("index_cached_sent_remote_alarms_owner_user_id_status_scheduled_at_epoch_ms" in sentIndices)
        v6.close()
    }

    @Test
    fun migrate1To6_sequentialWithSeededDataPreservesAllTablesSchemaIndexesForeignKeysAndMatchesRoomEntities() = runTest {
        val targetContext = InstrumentationRegistry.getInstrumentation().targetContext
        targetContext.deleteDatabase(TEST_DB_V1_TO_V6_FULL)
        try {
            // v1: seed app_metadata
            helper.createDatabase(TEST_DB_V1_TO_V6_FULL, 1).apply {
                execSQL("INSERT INTO app_metadata (`key`, `value`) VALUES ('m1_check', 'persisted')")
                close()
            }

            // v1 -> v2: seed cached_profiles
            helper.runMigrationsAndValidate(
                TEST_DB_V1_TO_V6_FULL,
                2,
                true,
                UpliftDatabase.MIGRATION_1_2,
            ).apply {
                execSQL(
                    """
                    INSERT INTO cached_profiles
                        (id, username, display_name, bio, avatar_path, onboarding_completed_at, updated_at_epoch_ms)
                    VALUES
                        ('u-m1', 'm1user', 'M1 User', 'Bio', NULL, '2026-12-20T00:00:00Z', 1001)
                    """.trimIndent(),
                )
                close()
            }

            // v2 -> v3: seed circle tables
            helper.runMigrationsAndValidate(
                TEST_DB_V1_TO_V6_FULL,
                3,
                true,
                UpliftDatabase.MIGRATION_2_3,
            ).apply {
                execSQL(
                    """
                    INSERT INTO cached_circles
                        (id, name, description, image_path, owner_user_id, my_role, member_count, preview_members_json, latest_activity_type, latest_activity_at, created_at, updated_at, synced_at_epoch_ms)
                    VALUES
                        ('c-m1', 'M1 Circle', 'Desc', NULL, 'u-m1', 'owner', 1, '[]', 'circle_created', '2026-12-21T00:00:00Z', '2026-12-21T00:00:00Z', '2026-12-21T00:00:00Z', 2002)
                    """.trimIndent(),
                )
                execSQL(
                    """
                    INSERT INTO cached_circle_members
                        (circle_id, user_id, role, joined_at, username, display_name, bio, avatar_path, synced_at_epoch_ms)
                    VALUES
                        ('c-m1', 'u-m1', 'owner', '2026-12-21T00:00:00Z', 'm1user', 'M1 User', NULL, NULL, 2002)
                    """.trimIndent(),
                )
                execSQL(
                    """
                    INSERT INTO cached_circle_activities
                        (id, circle_id, actor_user_id, target_user_id, event_type, summary_json, created_at)
                    VALUES
                        ('act-m1', 'c-m1', 'u-m1', NULL, 'circle_created', '{}', '2026-12-21T00:00:00Z')
                    """.trimIndent(),
                )
                close()
            }

            // v3 -> v4: seed personal local_alarm + alarm_instance
            helper.runMigrationsAndValidate(
                TEST_DB_V1_TO_V6_FULL,
                4,
                true,
                UpliftDatabase.MIGRATION_3_4,
            ).apply {
                execSQL(
                    """
                    INSERT INTO local_alarms (
                        id, owner_user_id, alarm_request_code, alarm_type, circle_id, sender_display_name,
                        label, hour, minute, scheduled_date_iso, repeat_days_mask, timezone_id,
                        next_trigger_at_epoch_ms, enabled, confirmation_method, snooze_enabled,
                        snooze_duration_minutes, max_snooze_count, follow_up_enabled,
                        follow_up_delay_minutes, vibrate_enabled, scheduling_precision, status,
                        sync_status, created_at_epoch_ms, updated_at_epoch_ms
                    ) VALUES (
                        'al-m1', 'u-m1', 101, 'PERSONAL', NULL, NULL, 'M1 Personal', 6, 30, '2026-12-28', 0,
                        'UTC', 1798439400000, 1, 'MATHS', 1, 10, 3, 0, NULL, 1,
                        'EXACT', 'SCHEDULED', 'LOCAL_ONLY', 3003, 3003
                    )
                    """.trimIndent(),
                )
                execSQL(
                    """
                    INSERT INTO alarm_instances (
                        id, alarm_id, owner_user_id, instance_kind, scheduled_for_epoch_ms, state,
                        delivery_mode, resolution_reason, snooze_count, snooze_until_epoch_ms,
                        follow_up_at_epoch_ms, triggered_at_epoch_ms, auto_silence_at_epoch_ms,
                        stopped_at_epoch_ms, confirmed_at_epoch_ms, confirmation_deadline_epoch_ms,
                        created_at_epoch_ms
                    ) VALUES (
                        'inst-m1', 'al-m1', 'u-m1', 'PRIMARY', 1798439400000, 'RINGING',
                        'FOREGROUND_SERVICE', NULL, 0, NULL, NULL, 1798439400000,
                        1798440300000, NULL, NULL, NULL, 1798439400000
                    )
                    """.trimIndent(),
                )
                close()
            }

            // v4 -> v5: seed remote_alarm_outbox + fcm_delivery_dedup
            helper.runMigrationsAndValidate(
                TEST_DB_V1_TO_V6_FULL,
                5,
                true,
                UpliftDatabase.MIGRATION_4_5,
            ).apply {
                execSQL(
                    """
                    INSERT INTO remote_alarm_outbox (
                        id, owner_user_id, alarm_id, dedup_key, action_type, payload_json,
                        next_attempt_at_epoch_ms, created_at_epoch_ms, updated_at_epoch_ms
                    ) VALUES (
                        'ob-m1', 'u-m1', 'al-r-m1', 'm1:dedup', 'REPORT_TRIGGERED', '{"k":"v"}', 4004, 4004, 4004
                    )
                    """.trimIndent(),
                )
                execSQL(
                    """
                    INSERT INTO fcm_delivery_dedup (
                        dedup_key, delivery_id, owner_user_id, alarm_id, message_type, state_version,
                        received_at_epoch_ms, expires_at_epoch_ms
                    ) VALUES (
                        'fcm-m1', 'del-m1', 'u-m1', 'al-r-m1', 'REMOTE_ALARM_SCHEDULED', 1, 5005, 9009
                    )
                    """.trimIndent(),
                )
                close()
            }

            // v5 -> v6: validate schema, tables, columns, indexes, FK constraints, and surviving rows
            val v6 = helper.runMigrationsAndValidate(
                TEST_DB_V1_TO_V6_FULL,
                6,
                true,
                UpliftDatabase.MIGRATION_5_6,
            )
            v6.execSQL("PRAGMA foreign_keys = ON")

            val actualTables = mutableSetOf<String>()
            v6.query("SELECT name FROM sqlite_master WHERE type = 'table'").use { c ->
                while (c.moveToNext()) actualTables += c.getString(0)
            }
            val expectedTables = setOf(
                "app_metadata",
                "cached_profiles",
                "cached_circles",
                "cached_circle_members",
                "cached_circle_activities",
                "local_alarms",
                "alarm_instances",
                "remote_alarm_outbox",
                "fcm_delivery_dedup",
                "sender_refresh_state",
                "cached_sent_remote_alarms",
            )
            assertTrue("Missing tables: ${expectedTables - actualTables}", actualTables.containsAll(expectedTables))

            // Verify exact schema of sender_refresh_state (9 columns, defaults, PK)
            data class ColSpec(val type: String, val notNull: Int, val defaultValue: String?, val pk: Int)
            val refreshCols = linkedMapOf<String, ColSpec>()
            v6.query("PRAGMA table_info('sender_refresh_state')").use { c ->
                while (c.moveToNext()) {
                    refreshCols[c.getString(1)] = ColSpec(
                        type = c.getString(2),
                        notNull = c.getInt(3),
                        defaultValue = if (c.isNull(4)) null else c.getString(4),
                        pk = c.getInt(5),
                    )
                }
            }
            val expectedRefreshCols = linkedMapOf(
                "owner_user_id" to ColSpec("TEXT", 1, null, 1),
                "generation_epoch" to ColSpec("INTEGER", 1, "0", 0),
                "requested_generation" to ColSpec("INTEGER", 1, "0", 0),
                "completed_generation" to ColSpec("INTEGER", 1, "0", 0),
                "last_base_xmin" to ColSpec("TEXT", 0, null, 0),
                "last_p1_end_xmax" to ColSpec("TEXT", 0, null, 0),
                "last_window_upper_xid" to ColSpec("TEXT", 0, null, 0),
                "last_completed_at_epoch_ms" to ColSpec("INTEGER", 0, null, 0),
                "updated_at_epoch_ms" to ColSpec("INTEGER", 1, null, 0),
            )
            assertEquals(expectedRefreshCols, refreshCols)

            // Verify exact schema of cached_sent_remote_alarms (25 columns, composite PK)
            val sentCols = linkedMapOf<String, ColSpec>()
            v6.query("PRAGMA table_info('cached_sent_remote_alarms')").use { c ->
                while (c.moveToNext()) {
                    sentCols[c.getString(1)] = ColSpec(
                        type = c.getString(2),
                        notNull = c.getInt(3),
                        defaultValue = if (c.isNull(4)) null else c.getString(4),
                        pk = c.getInt(5),
                    )
                }
            }
            val expectedSentCols = linkedMapOf(
                "owner_user_id" to ColSpec("TEXT", 1, null, 1),
                "alarm_id" to ColSpec("TEXT", 1, null, 2),
                "recipient_user_id" to ColSpec("TEXT", 1, null, 0),
                "circle_id" to ColSpec("TEXT", 0, null, 0),
                "scheduled_at_iso" to ColSpec("TEXT", 1, null, 0),
                "scheduled_at_epoch_ms" to ColSpec("INTEGER", 1, null, 0),
                "timezone_id" to ColSpec("TEXT", 1, null, 0),
                "label" to ColSpec("TEXT", 0, null, 0),
                "confirmation_method" to ColSpec("TEXT", 1, null, 0),
                "status" to ColSpec("TEXT", 1, null, 0),
                "state_version" to ColSpec("INTEGER", 1, null, 0),
                "request_expires_at_iso" to ColSpec("TEXT", 0, null, 0),
                "device_scheduled_at_iso" to ColSpec("TEXT", 0, null, 0),
                "follow_up_enabled" to ColSpec("INTEGER", 1, null, 0),
                "follow_up_delay_minutes" to ColSpec("INTEGER", 0, null, 0),
                "triggered_at_iso" to ColSpec("TEXT", 0, null, 0),
                "stopped_at_iso" to ColSpec("TEXT", 0, null, 0),
                "confirmed_at_iso" to ColSpec("TEXT", 0, null, 0),
                "cancellation_requested_at_iso" to ColSpec("TEXT", 0, null, 0),
                "cancelled_at_iso" to ColSpec("TEXT", 0, null, 0),
                "created_at_iso" to ColSpec("TEXT", 1, null, 0),
                "created_at_epoch_ms" to ColSpec("INTEGER", 1, null, 0),
                "updated_at_iso" to ColSpec("TEXT", 1, null, 0),
                "last_change_xid" to ColSpec("TEXT", 1, null, 0),
                "synced_at_epoch_ms" to ColSpec("INTEGER", 1, null, 0),
            )
            assertEquals(expectedSentCols, sentCols)

            // Verify cached_sent_remote_alarms indices
            val sentIndices = mutableSetOf<String>()
            v6.query("PRAGMA index_list('cached_sent_remote_alarms')").use { c ->
                while (c.moveToNext()) sentIndices += c.getString(1)
            }
            assertTrue("index_cached_sent_remote_alarms_owner_user_id_created_at_epoch_ms_alarm_id" in sentIndices)
            assertTrue("index_cached_sent_remote_alarms_owner_user_id_status_scheduled_at_epoch_ms" in sentIndices)

            // Verify foreign key on alarm_instances -> local_alarms(id) ON DELETE CASCADE
            var foundCascadeFk = false
            v6.query("PRAGMA foreign_key_list('alarm_instances')").use { c ->
                while (c.moveToNext()) {
                    if (
                        c.getString(2) == "local_alarms" &&
                        c.getString(3) == "alarm_id" &&
                        c.getString(4) == "id" &&
                        c.getString(6) == "CASCADE"
                    ) {
                        foundCascadeFk = true
                    }
                }
            }
            assertTrue("Expected FK alarm_instances.alarm_id -> local_alarms.id ON DELETE CASCADE", foundCascadeFk)
            v6.close()

            // Reopen the migrated v6 database with real Room runtime validation against compiled @Entity definitions.
            val roomDb = Room.databaseBuilder(targetContext, UpliftDatabase::class.java, TEST_DB_V1_TO_V6_FULL)
                .addMigrations(
                    UpliftDatabase.MIGRATION_1_2,
                    UpliftDatabase.MIGRATION_2_3,
                    UpliftDatabase.MIGRATION_3_4,
                    UpliftDatabase.MIGRATION_4_5,
                    UpliftDatabase.MIGRATION_5_6,
                )
                .allowMainThreadQueries()
                .build()
            try {
                // Triggers RoomOpenHelper identity hash & full table validation and reads all v1-v5 seeded data via DAOs.
                assertEquals("persisted", roomDb.appMetadataDao().getValue("m1_check"))
                assertEquals("m1user", roomDb.cachedProfileDao().getById("u-m1")?.username)
                assertEquals("M1 Circle", roomDb.cachedCircleDao().getCircleById("c-m1")?.name)
                assertEquals(1, roomDb.cachedCircleDao().countAllMembers())
                assertEquals(1, roomDb.cachedCircleDao().countAllActivities())

                val alarm = roomDb.localAlarmDao().getAlarm("al-m1")
                assertEquals("M1 Personal", alarm?.label)
                assertEquals("none", alarm?.migrationState)
                assertEquals(0L, alarm?.remoteStateVersion)
                assertEquals(false, alarm?.requiresReconcileBeforeRing)

                val instance = roomDb.localAlarmDao().getInstance("inst-m1")
                assertEquals("NONE", instance?.triggerEvidence)
                assertEquals("LOCAL_ONLY", instance?.serverSyncState)

                val outbox = roomDb.remoteAlarmOutboxDao().getByDedupKey("u-m1", "m1:dedup")
                assertEquals("REPORT_TRIGGERED", outbox?.actionType)
                assertEquals("PENDING", outbox?.status)

                assertTrue(roomDb.fcmDeliveryDedupDao().exists("fcm-m1"))
                assertEquals(0, roomDb.senderRemoteAlarmDao().countAllRefreshStates())
                assertEquals(0, roomDb.senderRemoteAlarmDao().countAllSentAlarms())

                // Verify FK ON DELETE CASCADE works at v6 under Room.
                roomDb.localAlarmDao().deleteAlarmById("al-m1")
                assertNull(roomDb.localAlarmDao().getAlarm("al-m1"))
                assertEquals(0, roomDb.localAlarmDao().countAllInstances())
            } finally {
                roomDb.close()
            }
        } finally {
            targetContext.deleteDatabase(TEST_DB_V1_TO_V6_FULL)
        }
    }

    @Test
    fun migrate1To6_directSingleCallChainExecutesAllMigrationsAndMatchesSchema() = runTest {
        val targetContext = InstrumentationRegistry.getInstrumentation().targetContext
        targetContext.deleteDatabase(TEST_DB_V1_TO_V6_DIRECT)
        try {
            helper.createDatabase(TEST_DB_V1_TO_V6_DIRECT, 1).apply {
                execSQL("INSERT INTO app_metadata (`key`, `value`) VALUES ('direct_chain', 'ok')")
                close()
            }

            val v6 = helper.runMigrationsAndValidate(
                TEST_DB_V1_TO_V6_DIRECT,
                6,
                true,
                UpliftDatabase.MIGRATION_1_2,
                UpliftDatabase.MIGRATION_2_3,
                UpliftDatabase.MIGRATION_3_4,
                UpliftDatabase.MIGRATION_4_5,
                UpliftDatabase.MIGRATION_5_6,
            )
            v6.query("SELECT `value` FROM app_metadata WHERE `key` = 'direct_chain'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("ok", c.getString(0))
            }
            v6.execSQL("INSERT INTO sender_refresh_state (owner_user_id, updated_at_epoch_ms) VALUES ('u-dir', 123)")
            v6.execSQL(
                """
                INSERT INTO cached_sent_remote_alarms (
                    owner_user_id, alarm_id, recipient_user_id, circle_id, scheduled_at_iso,
                    scheduled_at_epoch_ms, timezone_id, label, confirmation_method, status,
                    state_version, follow_up_enabled, created_at_iso, created_at_epoch_ms,
                    updated_at_iso, last_change_xid, synced_at_epoch_ms
                ) VALUES (
                    'u-dir', 'sr-dir', 'u-rec', NULL, '2026-12-28T07:00:00Z', 1798441200000, 'UTC',
                    'Direct', 'maths', 'scheduled', 1, 0, '2026-12-27T01:00:00Z', 1798333200000,
                    '2026-12-27T01:00:00Z', '42', 1798333200000
                )
                """.trimIndent(),
            )
            v6.close()

            val roomDb = Room.databaseBuilder(targetContext, UpliftDatabase::class.java, TEST_DB_V1_TO_V6_DIRECT)
                .addMigrations(
                    UpliftDatabase.MIGRATION_1_2,
                    UpliftDatabase.MIGRATION_2_3,
                    UpliftDatabase.MIGRATION_3_4,
                    UpliftDatabase.MIGRATION_4_5,
                    UpliftDatabase.MIGRATION_5_6,
                )
                .allowMainThreadQueries()
                .build()
            try {
                assertEquals("ok", roomDb.appMetadataDao().getValue("direct_chain"))
                assertEquals(1, roomDb.senderRemoteAlarmDao().countAllRefreshStates())
                assertEquals(1, roomDb.senderRemoteAlarmDao().countAllSentAlarms())
                assertEquals("Direct", roomDb.senderRemoteAlarmDao().getSentAlarm("u-dir", "sr-dir")?.label)
            } finally {
                roomDb.close()
            }
        } finally {
            targetContext.deleteDatabase(TEST_DB_V1_TO_V6_DIRECT)
        }
    }

    companion object {
        private const val TEST_DB = "uplift-migration-test.db"
        private const val TEST_DB_V3 = "uplift-migration-v3-test.db"
        private const val TEST_DB_V4 = "uplift-migration-v4-test.db"
        private const val TEST_DB_V5 = "uplift-migration-v5-test.db"
        private const val TEST_DB_V6 = "uplift-migration-v6-test.db"
        private const val TEST_DB_V1_TO_V6_FULL = "uplift-migration-v1-to-v6-full-test.db"
        private const val TEST_DB_V1_TO_V6_DIRECT = "uplift-migration-v1-to-v6-direct-test.db"
    }
}
