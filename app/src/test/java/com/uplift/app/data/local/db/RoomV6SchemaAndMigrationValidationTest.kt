package com.uplift.app.data.local.db

import androidx.sqlite.db.SupportSQLiteDatabase
import io.mockk.every
import io.mockk.mockk
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * JVM-side validation of exported Room v5/v6 schemas and [UpliftDatabase.MIGRATION_5_6] SQL.
 * Ensures zero unintended v5 table changes, strict separation of sender cache from `local_alarms`,
 * zero recipient-private/device-private columns, and exact DDL parity with `6.json`.
 */
class RoomV6SchemaAndMigrationValidationTest {

    private val json = Json { ignoreUnknownKeys = true }

    private fun readSchema(version: Int): JsonObject {
        val candidates = listOf(
            File("schemas/com.uplift.app.data.local.db.UpliftDatabase/$version.json"),
            File("app/schemas/com.uplift.app.data.local.db.UpliftDatabase/$version.json"),
        )
        val file = candidates.firstOrNull { it.isFile }
            ?: error("Could not locate Room schema $version.json from ${File(".").absolutePath}")
        return json.parseToJsonElement(file.readText()).jsonObject["database"]!!.jsonObject
    }

    private fun entitiesByName(dbObj: JsonObject): Map<String, JsonObject> =
        dbObj["entities"]!!.jsonArray.associate { elem ->
            val obj = elem.jsonObject
            obj["tableName"]!!.jsonPrimitive.content to obj
        }

    private fun normalizeSql(sql: String): String =
        sql.trim()
            .replace(Regex("\\s+"), " ")
            .replace(Regex("\\(\\s+"), "(")
            .replace(Regex("\\s+\\)"), ")")

    @Test
    fun schemaV6_preservesAllV5TablesAndMatchesMigration5To6SqlVerbatim() {
        val v5 = readSchema(5)
        val v6 = readSchema(6)

        assertEquals(5, v5["version"]!!.jsonPrimitive.int)
        assertEquals(6, v6["version"]!!.jsonPrimitive.int)

        val v5Entities = entitiesByName(v5)
        val v6Entities = entitiesByName(v6)
        assertEquals(9, v5Entities.size)
        assertEquals(11, v6Entities.size)

        // Every single v5 table (including local_alarms) must be completely unchanged in v6.
        for ((tableName, v5Def) in v5Entities) {
            assertEquals("Existing v5 table changed in v6: $tableName", v5Def, v6Entities[tableName])
        }

        val refreshDef = v6Entities.getValue("sender_refresh_state")
        val refreshPk = refreshDef["primaryKey"]!!.jsonObject["columnNames"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertEquals(listOf("owner_user_id"), refreshPk)
        val refreshFields = refreshDef["fields"]!!.jsonArray.associate {
            val f = it.jsonObject
            f["columnName"]!!.jsonPrimitive.content to f
        }
        assertEquals("0", refreshFields.getValue("generation_epoch")["defaultValue"]?.jsonPrimitive?.content)
        assertEquals("0", refreshFields.getValue("requested_generation")["defaultValue"]?.jsonPrimitive?.content)
        assertEquals("0", refreshFields.getValue("completed_generation")["defaultValue"]?.jsonPrimitive?.content)

        val sentDef = v6Entities.getValue("cached_sent_remote_alarms")
        val sentPk = sentDef["primaryKey"]!!.jsonObject["columnNames"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertEquals(listOf("owner_user_id", "alarm_id"), sentPk)
        val sentCols = sentDef["fields"]!!.jsonArray.map { it.jsonObject["columnName"]!!.jsonPrimitive.content }.toSet()
        assertEquals(25, sentCols.size)

        // Privacy contract: zero recipient-private or device-private columns.
        val forbiddenCols = setOf(
            "cancel_reason",
            "failure_reason",
            "unconfirmed_reason",
            "expiry_outcome",
            "migration_state",
            "cancelled_by_user_id",
            "device_id",
            "scheduled_device_id",
            "target_device_id",
            "fcm_token",
            "idempotency_key",
        )
        for (forbidden in forbiddenCols) {
            assertFalse("Forbidden column present in cached_sent_remote_alarms: $forbidden", forbidden in sentCols)
        }

        // Record SQL emitted by MIGRATION_5_6 and compare verbatim (whitespace-normalized) to 6.json.
        val emitted = mutableListOf<String>()
        val db = mockk<SupportSQLiteDatabase> {
            every { execSQL(any<String>()) } answers {
                emitted += normalizeSql(firstArg())
            }
        }
        UpliftDatabase.MIGRATION_5_6.migrate(db)

        val expectedStatements = mutableListOf<String>()
        for (tableName in listOf("sender_refresh_state", "cached_sent_remote_alarms")) {
            val tableObj = v6Entities.getValue(tableName)
            val createSql = tableObj["createSql"]!!.jsonPrimitive.content
                .replace("\${TABLE_NAME}", tableName)
            expectedStatements += normalizeSql(createSql)
            val indices = tableObj["indices"] as? JsonArray
            indices?.forEach { idxElem ->
                val idxObj = idxElem.jsonObject
                val idxSql = idxObj["createSql"]!!.jsonPrimitive.content
                    .replace("\${TABLE_NAME}", tableName)
                expectedStatements += normalizeSql(idxSql)
                assertFalse("Sender cache indices should be non-unique", idxObj["unique"]!!.jsonPrimitive.boolean)
            }
        }

        assertEquals(expectedStatements, emitted)
        assertTrue(UpliftDatabase.MIGRATION_5_6.startVersion == 5 && UpliftDatabase.MIGRATION_5_6.endVersion == 6)
    }
}
