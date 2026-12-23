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

    companion object {
        private const val TEST_DB = "uplift-migration-test.db"
    }
}
