package com.uplift.app.platform.alarm.remote

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.await
import androidx.work.workDataOf
import com.google.common.util.concurrent.ListenableFuture
import com.uplift.app.data.remote.api.RemoteApiValidators
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * WorkManager scheduling abstraction for durable sender-side remote-alarm refreshes.
 */
interface SenderAlarmRefreshScheduler {
    /**
     * Enqueues a connected refresh pass for [ownerUserId] using best-effort coalescing.
     *
     * Callers MUST durably advance `sender_refresh_state.requested_generation` in Room
     * BEFORE invoking this method. Because the Room generation ledger is the correctness
     * source of truth, coalescing is strictly a best-effort queue-noise optimization and
     * does NOT claim a hard queue-depth bound.
     */
    suspend fun enqueuePendingRefresh(ownerUserId: String)
}

/**
 * Best-effort WorkManager cancellation hook invoked during `AccountTransitionBarrier`
 * cleanup (`CANCEL_LOCAL_ALARMS`, strictly outside `withExclusiveCleanupLock` and before
 * `CLEAR_ROOM_DB`).
 */
interface AccountWorkCleanupHook {
    suspend fun cancelSenderRefreshWorkBestEffort(lastActiveUserId: String?)
}

internal interface SenderRefreshWorkManagerClient {
    suspend fun getUniqueWorkStates(uniqueWorkName: String): List<WorkInfo.State>
    suspend fun enqueueUniqueWork(
        uniqueWorkName: String,
        policy: ExistingWorkPolicy,
        request: OneTimeWorkRequest,
    )
    suspend fun cancelAllWorkByTag(tag: String)
}

internal class AndroidSenderRefreshWorkManagerClient(
    context: Context,
) : SenderRefreshWorkManagerClient {
    private val appContext = context.applicationContext

    override suspend fun getUniqueWorkStates(uniqueWorkName: String): List<WorkInfo.State> =
        WorkManager.getInstance(appContext)
            .getWorkInfosForUniqueWork(uniqueWorkName)
            .awaitCancellable()
            .map { it.state }

    override suspend fun enqueueUniqueWork(
        uniqueWorkName: String,
        policy: ExistingWorkPolicy,
        request: OneTimeWorkRequest,
    ) {
        WorkManager.getInstance(appContext)
            .enqueueUniqueWork(uniqueWorkName, policy, request)
            .await()
    }

    override suspend fun cancelAllWorkByTag(tag: String) {
        WorkManager.getInstance(appContext)
            .cancelAllWorkByTag(tag)
            .await()
    }
}

private suspend fun <T> ListenableFuture<T>.awaitCancellable(): T {
    if (isDone) {
        return try {
            get()
        } catch (e: java.util.concurrent.ExecutionException) {
            throw e.cause ?: e
        }
    }
    return suspendCancellableCoroutine { continuation ->
        addListener(
            Runnable {
                if (!continuation.isActive) return@Runnable
                try {
                    continuation.resume(get())
                } catch (e: java.util.concurrent.ExecutionException) {
                    continuation.resumeWithException(e.cause ?: e)
                } catch (ce: CancellationException) {
                    continuation.cancel(ce)
                } catch (t: Throwable) {
                    continuation.resumeWithException(t)
                }
            },
            DIRECT_EXECUTOR,
        )
        continuation.invokeOnCancellation {
            cancel(false)
        }
    }
}

private val DIRECT_EXECUTOR = Executor { command -> command.run() }

/**
 * WorkManager-backed [SenderAlarmRefreshScheduler] and [AccountWorkCleanupHook].
 *
 * Correctness & coalescing invariants:
 * - Every work request is tagged with BOTH [TAG_SENDER_ALARM_REFRESH] and `account:<owner>`.
 * - Uses per-account [Mutex] + best-effort inspection of `getUniqueWorkStates`:
 *   if an `ENQUEUED` or `BLOCKED` work item already exists in the unique chain, skips
 *   enqueuing because callers have already committed `requested_generation` in Room.
 *   This is explicitly BEST-EFFORT coalescing (not a hard queue-depth bound): across
 *   processes or if the query fails, falls back safely to `APPEND_OR_REPLACE`.
 * - Uses [ExistingWorkPolicy.APPEND_OR_REPLACE] so a new generation arriving while a
 *   worker is `RUNNING` always gets a follow-up pass, and cancelled/failed chains recover cleanly.
 * - Uses suspending WorkManager completion (`Operation.await()`), never blocking `.get()`.
 * - Cleanup cancellation is bounded by [cleanupTimeoutMs] and never throws non-cancellation
 *   errors so `AccountTransitionBarrier` cannot get stuck during logout/account switch.
 */
@Singleton
class WorkManagerSenderAlarmRefreshScheduler internal constructor(
    private val workManagerClient: SenderRefreshWorkManagerClient,
    private val cleanupTimeoutMs: Long = DEFAULT_CLEANUP_TIMEOUT_MS,
) : SenderAlarmRefreshScheduler, AccountWorkCleanupHook {

    @Inject
    constructor(
        @ApplicationContext context: Context,
    ) : this(
        workManagerClient = AndroidSenderRefreshWorkManagerClient(context.applicationContext),
        cleanupTimeoutMs = DEFAULT_CLEANUP_TIMEOUT_MS,
    )

    private val perAccountEnqueueLocks = ConcurrentHashMap<String, Mutex>()

    private val connectedConstraints: Constraints = Constraints.Builder()
        .setRequiredNetworkType(NetworkType.CONNECTED)
        .build()

    override suspend fun enqueuePendingRefresh(ownerUserId: String) {
        if (!RemoteApiValidators.isValidUuid(ownerUserId)) return
        val owner = ownerUserId.trim().lowercase()
        val mutex = perAccountEnqueueLocks.computeIfAbsent(owner) { Mutex() }

        mutex.withLock {
            val uniqueName = uniqueWorkName(owner)
            val existingStates = try {
                workManagerClient.getUniqueWorkStates(uniqueName)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                // Best-effort coalescing: fall back to APPEND_OR_REPLACE if state lookup fails.
                emptyList()
            }

            if (existingStates.any { it == WorkInfo.State.ENQUEUED || it == WorkInfo.State.BLOCKED }) {
                return@withLock
            }

            val request = OneTimeWorkRequestBuilder<SenderAlarmRefreshWorker>()
                .setConstraints(connectedConstraints)
                .setBackoffCriteria(
                    BackoffPolicy.EXPONENTIAL,
                    DEFAULT_BACKOFF_DELAY_SECONDS,
                    TimeUnit.SECONDS,
                )
                .setInputData(workDataOf(INPUT_OWNER_USER_ID to owner))
                .addTag(TAG_SENDER_ALARM_REFRESH)
                .addTag(accountTag(owner))
                .build()

            workManagerClient.enqueueUniqueWork(
                uniqueWorkName = uniqueName,
                policy = ExistingWorkPolicy.APPEND_OR_REPLACE,
                request = request,
            )
        }
    }

    override suspend fun cancelSenderRefreshWorkBestEffort(lastActiveUserId: String?) {
        val tagsToCancel = buildList {
            add(TAG_SENDER_ALARM_REFRESH)
            val normalizedUser = lastActiveUserId?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            if (normalizedUser != null) {
                add(accountTag(normalizedUser))
            }
        }
        withTimeoutOrNull(cleanupTimeoutMs) {
            for (tag in tagsToCancel) {
                try {
                    workManagerClient.cancelAllWorkByTag(tag)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    // Best-effort only: never block or fail AccountTransitionBarrier cleanup.
                }
            }
        }
    }

    companion object {
        const val UNIQUE_WORK_PREFIX = "uplift_sender_alarm_refresh_"
        const val TAG_SENDER_ALARM_REFRESH = "sender_alarm_refresh"
        const val ACCOUNT_TAG_PREFIX = "account:"
        const val INPUT_OWNER_USER_ID = "owner_user_id"
        const val DEFAULT_BACKOFF_DELAY_SECONDS = 30L
        const val DEFAULT_CLEANUP_TIMEOUT_MS = 1_000L

        fun uniqueWorkName(ownerUserId: String): String =
            "$UNIQUE_WORK_PREFIX${ownerUserId.trim().lowercase()}"

        fun accountTag(ownerUserId: String): String =
            "$ACCOUNT_TAG_PREFIX${ownerUserId.trim().lowercase()}"
    }
}
