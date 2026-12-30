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
 * WorkManager scheduling abstraction for account-scoped recipient remote-alarm reconciliation,
 * outbox flushing, delayed confirmation-window expiry checks, and bounded logout cancellation.
 *
 * Durability & lock-ordering contract:
 * - Every `enqueue*ForUser` operation awaits WorkManager `Operation` completion (`Operation.await()`),
 *   never returning before WorkManager has durably accepted the request.
 * - Callers MUST NEVER invoke `enqueue*ForUser` while holding `RemoteAlarmStateLockManager`
 *   alarm locks (`withAlarmLock`), exclusive cleanup locks (`withExclusiveCleanupLock`), or
 *   `AccountTransitionBarrier.cleanupPersistenceLock`.
 * - Only normalized lowercase UUID `owner_user_id` (plus non-sensitive `trigger_reason` / `alarm_id`)
 *   is ever written to WorkManager input data — NEVER FCM tokens, JWTs, or secrets.
 */
interface RemoteAlarmSyncScheduler {
    suspend fun enqueueReconcileAndFlushForUser(
        ownerUserId: String,
        triggerReason: String,
    )

    suspend fun enqueueOutboxFlushForUser(
        ownerUserId: String,
        delayMs: Long = 0L,
    )

    suspend fun enqueueConfirmationWindowCheckForUser(
        ownerUserId: String,
        alarmId: String,
        deadlineEpochMs: Long,
        nowEpochMs: Long,
    )

    /**
     * Best-effort bounded cancellation of recipient sync/outbox/confirmation-window WorkManager
     * work during `AccountCleanupStage.CANCEL_LOCAL_ALARMS` (strictly outside
     * `withExclusiveCleanupLock` and before `CLEAR_ROOM_DB`).
     *
     * Cancellation scope rules (fail-closed against cross-account cancellation):
     * - Valid UUID: cancels ONLY `account:<normalized-owner>`.
     * - Explicit `null`: clears recipient component tags ONLY for full unattributed dirty-device
     *   recovery / logout where `CLEAR_ENCRYPTED_AUTH` clears all sessions on the device.
     * - Blank or malformed non-null string: fails closed with ZERO global tag cancellations so
     *   another account's queued work can never be cancelled by corrupted input.
     */
    suspend fun cancelRecipientSyncWorkBestEffort(lastActiveUserId: String?)
}

internal interface RecipientWorkManagerClient {
    suspend fun getUniqueWorkStates(uniqueWorkName: String): List<WorkInfo.State>
    suspend fun enqueueUniqueWork(
        uniqueWorkName: String,
        policy: ExistingWorkPolicy,
        request: OneTimeWorkRequest,
    )
    suspend fun cancelAllWorkByTag(tag: String)
}

internal class AndroidRecipientWorkManagerClient(
    context: Context,
) : RecipientWorkManagerClient {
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
            RECIPIENT_DIRECT_EXECUTOR,
        )
        continuation.invokeOnCancellation {
            cancel(false)
        }
    }
}

private val RECIPIENT_DIRECT_EXECUTOR = Executor { command -> command.run() }

@Singleton
class WorkManagerRemoteAlarmSyncScheduler internal constructor(
    private val workManagerClient: RecipientWorkManagerClient,
    private val cleanupTimeoutMs: Long = DEFAULT_CLEANUP_TIMEOUT_MS,
) : RemoteAlarmSyncScheduler {

    @Inject
    constructor(
        @ApplicationContext context: Context,
    ) : this(
        workManagerClient = AndroidRecipientWorkManagerClient(context.applicationContext),
        cleanupTimeoutMs = DEFAULT_CLEANUP_TIMEOUT_MS,
    )

    private val syncAccountLocks = ConcurrentHashMap<String, Mutex>()
    private val outboxAccountLocks = ConcurrentHashMap<String, Mutex>()
    private val confirmWindowLocks = ConcurrentHashMap<String, Mutex>()

    private val connectedConstraints = Constraints.Builder()
        .setRequiredNetworkType(NetworkType.CONNECTED)
        .build()

    override suspend fun enqueueReconcileAndFlushForUser(
        ownerUserId: String,
        triggerReason: String,
    ) {
        if (!RemoteApiValidators.isValidUuid(ownerUserId)) return
        val owner = ownerUserId.trim().lowercase()
        val mutex = syncAccountLocks.computeIfAbsent(owner) { Mutex() }

        mutex.withLock {
            val uniqueName = syncWorkName(owner)
            val existingStates = queryStatesSafely(uniqueName)
            if (existingStates.any { it == WorkInfo.State.ENQUEUED || it == WorkInfo.State.BLOCKED }) {
                return@withLock
            }

            val request = OneTimeWorkRequestBuilder<RemoteAlarmSyncWorker>()
                .setConstraints(connectedConstraints)
                .setBackoffCriteria(
                    BackoffPolicy.EXPONENTIAL,
                    DEFAULT_BACKOFF_DELAY_SECONDS,
                    TimeUnit.SECONDS,
                )
                .setInputData(
                    workDataOf(
                        INPUT_OWNER_USER_ID to owner,
                        INPUT_TRIGGER_REASON to triggerReason,
                    ),
                )
                .addTag(TAG_REMOTE_ALARM_SYNC)
                .addTag(WorkManagerSenderAlarmRefreshScheduler.accountTag(owner))
                .build()

            workManagerClient.enqueueUniqueWork(
                uniqueWorkName = uniqueName,
                policy = ExistingWorkPolicy.APPEND_OR_REPLACE,
                request = request,
            )
        }
    }

    override suspend fun enqueueOutboxFlushForUser(
        ownerUserId: String,
        delayMs: Long,
    ) {
        if (!RemoteApiValidators.isValidUuid(ownerUserId)) return
        val owner = ownerUserId.trim().lowercase()
        val normalizedDelayMs = delayMs.coerceAtLeast(0L)
        val mutex = outboxAccountLocks.computeIfAbsent(owner) { Mutex() }

        mutex.withLock {
            val uniqueName = outboxWorkName(owner)
            val existingStates = queryStatesForOutboxSafely(uniqueName)
            val hasRunning = existingStates.any { it == WorkInfo.State.RUNNING }
            val hasPendingSuccessor = existingStates.any {
                it == WorkInfo.State.ENQUEUED || it == WorkInfo.State.BLOCKED
            }

            val policy = when {
                hasRunning -> {
                    // NEVER use REPLACE while a worker is RUNNING: doing so cancels the
                    // currently executing RemoteAlarmOutboxWorker and drops follow-up work.
                    if (hasPendingSuccessor) {
                        return@withLock
                    }
                    ExistingWorkPolicy.APPEND_OR_REPLACE
                }
                normalizedDelayMs == 0L -> {
                    // No worker observed as RUNNING: use REPLACE to accelerate delayed ENQUEUED work.
                    // Note (TOCTOU): WorkManager's background executor can transition an ENQUEUED
                    // worker to RUNNING between getUniqueWorkStates() and enqueueUniqueWork(REPLACE)
                    // because WorkManager has no atomic "REPLACE only if ENQUEUED" policy;
                    // outboxAccountLocks serializes in-process callers only. If an external caller
                    // hits that micro-window, the replacement worker immediately reclaims IN_FLIGHT
                    // rows and preserves durable PENDING_SYNC follow-up reconciliation (zero data loss).
                    ExistingWorkPolicy.REPLACE
                }
                else -> {
                    if (hasPendingSuccessor) {
                        return@withLock
                    }
                    ExistingWorkPolicy.APPEND_OR_REPLACE
                }
            }

            val request = OneTimeWorkRequestBuilder<RemoteAlarmOutboxWorker>()
                .setConstraints(connectedConstraints)
                .setInitialDelay(normalizedDelayMs, TimeUnit.MILLISECONDS)
                .setBackoffCriteria(
                    BackoffPolicy.EXPONENTIAL,
                    DEFAULT_BACKOFF_DELAY_SECONDS,
                    TimeUnit.SECONDS,
                )
                .setInputData(workDataOf(INPUT_OWNER_USER_ID to owner))
                .addTag(TAG_REMOTE_ALARM_OUTBOX)
                .addTag(WorkManagerSenderAlarmRefreshScheduler.accountTag(owner))
                .build()

            workManagerClient.enqueueUniqueWork(
                uniqueWorkName = uniqueName,
                policy = policy,
                request = request,
            )
        }
    }

    override suspend fun enqueueConfirmationWindowCheckForUser(
        ownerUserId: String,
        alarmId: String,
        deadlineEpochMs: Long,
        nowEpochMs: Long,
    ) {
        if (!RemoteApiValidators.isValidUuid(ownerUserId) || !RemoteApiValidators.isValidUuid(alarmId)) {
            return
        }
        val owner = ownerUserId.trim().lowercase()
        val normalizedAlarmId = alarmId.trim().lowercase()
        val delayMs = ((deadlineEpochMs - nowEpochMs) + CONFIRM_WINDOW_SAFETY_BUFFER_MS)
            .coerceAtLeast(CONFIRM_WINDOW_SAFETY_BUFFER_MS)
        val mutex = confirmWindowLocks.computeIfAbsent("$owner:$normalizedAlarmId") { Mutex() }

        mutex.withLock {
            val uniqueName = confirmationWindowWorkName(owner, normalizedAlarmId)
            val existingStates = queryStatesForOutboxSafely(uniqueName)
            val hasRunning = existingStates.any { it == WorkInfo.State.RUNNING }
            val hasPendingSuccessor = existingStates.any {
                it == WorkInfo.State.ENQUEUED || it == WorkInfo.State.BLOCKED
            }
            val policy = if (hasRunning) {
                if (hasPendingSuccessor) {
                    return@withLock
                }
                ExistingWorkPolicy.APPEND_OR_REPLACE
            } else {
                ExistingWorkPolicy.REPLACE
            }

            val request = OneTimeWorkRequestBuilder<RemoteAlarmSyncWorker>()
                .setConstraints(connectedConstraints)
                .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
                .setBackoffCriteria(
                    BackoffPolicy.EXPONENTIAL,
                    DEFAULT_BACKOFF_DELAY_SECONDS,
                    TimeUnit.SECONDS,
                )
                .setInputData(
                    workDataOf(
                        INPUT_OWNER_USER_ID to owner,
                        INPUT_TRIGGER_REASON to REASON_CONFIRMATION_WINDOW_EXPIRED,
                        INPUT_ALARM_ID to normalizedAlarmId,
                    ),
                )
                .addTag(TAG_REMOTE_CONFIRM_WINDOW)
                .addTag(WorkManagerSenderAlarmRefreshScheduler.accountTag(owner))
                .build()

            workManagerClient.enqueueUniqueWork(
                uniqueWorkName = uniqueName,
                policy = policy,
                request = request,
            )
        }
    }

    override suspend fun cancelRecipientSyncWorkBestEffort(lastActiveUserId: String?) {
        val tagsToCancel = when {
            lastActiveUserId == null -> {
                // Explicit null owner only occurs during full unattributed dirty-device recovery
                // or logout where CLEAR_ENCRYPTED_AUTH wipes all sessions on the device.
                listOf(
                    TAG_REMOTE_ALARM_SYNC,
                    TAG_REMOTE_ALARM_OUTBOX,
                    TAG_REMOTE_CONFIRM_WINDOW,
                )
            }
            RemoteApiValidators.isValidUuid(lastActiveUserId) -> {
                // Valid UUID: cancel ONLY this account's tagged work so another account's work is never affected.
                listOf(WorkManagerSenderAlarmRefreshScheduler.accountTag(lastActiveUserId.trim().lowercase()))
            }
            else -> {
                // Non-null blank or malformed owner ID: fail closed without issuing a global
                // component-tag cancellation that could cancel another account's queued work.
                return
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

    private suspend fun queryStatesSafely(uniqueName: String): List<WorkInfo.State> =
        try {
            workManagerClient.getUniqueWorkStates(uniqueName)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            // Best-effort coalescing: fall back to APPEND_OR_REPLACE if state query fails.
            emptyList()
        }

    private suspend fun queryStatesForOutboxSafely(uniqueName: String): List<WorkInfo.State> =
        try {
            workManagerClient.getUniqueWorkStates(uniqueName)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            // Conservative fallback: assume RUNNING so we choose APPEND_OR_REPLACE and never self-cancel.
            listOf(WorkInfo.State.RUNNING)
        }

    companion object {
        const val UNIQUE_SYNC_WORK_PREFIX = "uplift_remote_alarm_sync_"
        const val UNIQUE_OUTBOX_WORK_PREFIX = "uplift_remote_alarm_outbox_"
        const val CONFIRM_WINDOW_WORK_PREFIX = "uplift_remote_confirm_window_"

        const val TAG_REMOTE_ALARM_SYNC = "remote_alarm_sync"
        const val TAG_REMOTE_ALARM_OUTBOX = "remote_alarm_outbox"
        const val TAG_REMOTE_CONFIRM_WINDOW = "remote_confirm_window"

        const val INPUT_OWNER_USER_ID = "owner_user_id"
        const val INPUT_TRIGGER_REASON = "trigger_reason"
        const val INPUT_ALARM_ID = "alarm_id"

        const val REASON_CONFIRMATION_WINDOW_EXPIRED = "confirmation_window_expired"
        const val REASON_OUTBOX_FOLLOWUP_RECONCILE = "outbox_followup_reconcile"

        const val CONFIRM_WINDOW_SAFETY_BUFFER_MS = 2_000L
        const val DEFAULT_BACKOFF_DELAY_SECONDS = 30L
        const val DEFAULT_CLEANUP_TIMEOUT_MS = 1_000L

        fun syncWorkName(ownerUserId: String): String =
            "$UNIQUE_SYNC_WORK_PREFIX${ownerUserId.trim().lowercase()}"

        fun outboxWorkName(ownerUserId: String): String =
            "$UNIQUE_OUTBOX_WORK_PREFIX${ownerUserId.trim().lowercase()}"

        fun confirmationWindowWorkName(ownerUserId: String, alarmId: String): String =
            "$CONFIRM_WINDOW_WORK_PREFIX${ownerUserId.trim().lowercase()}_${alarmId.trim().lowercase()}"
    }
}
