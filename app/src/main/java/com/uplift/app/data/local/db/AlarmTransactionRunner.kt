package com.uplift.app.data.local.db

import androidx.room.withTransaction
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Abstraction around Room's `withTransaction` so coupled alarm, occurrence-instance, and
 * outbox mutations execute atomically in production while remaining cleanly testable on the JVM.
 *
 * Contract: NEVER perform HTTP/network calls inside [block].
 */
interface AlarmTransactionRunner {
    suspend fun <T> runInTransaction(block: suspend () -> T): T
}

@Singleton
class RoomAlarmTransactionRunner @Inject constructor(
    private val database: UpliftDatabase,
) : AlarmTransactionRunner {
    override suspend fun <T> runInTransaction(block: suspend () -> T): T =
        database.withTransaction(block)
}
