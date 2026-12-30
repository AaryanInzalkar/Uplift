package com.uplift.app.core.notifications

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.await
import androidx.work.workDataOf
import com.google.common.util.concurrent.ListenableFuture
import com.uplift.app.core.security.AccountTransitionBarrier
import com.uplift.app.core.security.DeviceIdentityStore
import com.uplift.app.data.remote.api.RemoteApiValidators
import com.uplift.app.domain.model.AppError
import com.uplift.app.domain.model.AppResult
import com.uplift.app.domain.repository.AuthRepository
import com.uplift.app.domain.repository.DeviceRepository
import com.uplift.app.platform.alarm.remote.WorkManagerSenderAlarmRefreshScheduler
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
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
 * WorkManager scheduling abstraction for durable, bounded FCM token rotation sync.
 */
interface DeviceTokenRotationScheduler {
    /**
     * Enqueues a connected token-rotation sync for [ownerUserId] using best-effort coalescing.
     *
     * Callers MUST durably mark pending push rotation in [DeviceIdentityStore] BEFORE calling
     * this method. No raw FCM token or token hash is ever passed to WorkManager input data.
     */
    suspend fun enqueuePendingRotation(ownerUserId: String)

    /**
     * Best-effort bounded cancellation of pending token-rotation work during account cleanup.
     */
    suspend fun cancelTokenRotationWorkBestEffort(lastActiveUserId: String?)
}

internal interface TokenRotationWorkManagerClient {
    suspend fun getUniqueWorkStates(uniqueWorkName: String): List<WorkInfo.State>
    suspend fun enqueueUniqueWork(
        uniqueWorkName: String,
        policy: ExistingWorkPolicy,
        request: OneTimeWorkRequest,
    )
    suspend fun cancelAllWorkByTag(tag: String)
}

internal class AndroidTokenRotationWorkManagerClient(
    context: Context,
) : TokenRotationWorkManagerClient {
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
    return suspendCancellableCoroutine { cont ->
        addListener(
            {
                try {
                    cont.resume(get())
                } catch (e: CancellationException) {
                    cont.cancel(e)
                } catch (e: java.util.concurrent.ExecutionException) {
                    cont.resumeWithException(e.cause ?: e)
                } catch (t: Throwable) {
                    cont.resumeWithException(t)
                }
            },
            Executor { runnable -> runnable.run() },
        )
        cont.invokeOnCancellation { cancel(false) }
    }
}

@Singleton
class WorkManagerDeviceTokenRotationScheduler internal constructor(
    private val workManagerClient: TokenRotationWorkManagerClient,
    private val cleanupTimeoutMs: Long = DEFAULT_CLEANUP_TIMEOUT_MS,
) : DeviceTokenRotationScheduler {

    @Inject
    constructor(@ApplicationContext context: Context) : this(
        workManagerClient = AndroidTokenRotationWorkManagerClient(context),
        cleanupTimeoutMs = DEFAULT_CLEANUP_TIMEOUT_MS,
    )

    private val accountMutexes = ConcurrentHashMap<String, Mutex>()

    override suspend fun enqueuePendingRotation(ownerUserId: String) {
        if (!RemoteApiValidators.isValidUuid(ownerUserId)) {
            return
        }
        val normalizedOwner = ownerUserId.trim().lowercase()
        val mutex = accountMutexes.computeIfAbsent(normalizedOwner) { Mutex() }
        mutex.withLock {
            val uniqueName = uniqueWorkName(normalizedOwner)
            val existingStates = workManagerClient.getUniqueWorkStates(uniqueName)
            val hasPending = existingStates.any { state ->
                state == WorkInfo.State.ENQUEUED || state == WorkInfo.State.BLOCKED
            }
            if (hasPending) {
                return@withLock
            }

            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val request = OneTimeWorkRequestBuilder<DeviceTokenRotationWorker>()
                .setConstraints(constraints)
                .setBackoffCriteria(
                    BackoffPolicy.EXPONENTIAL,
                    DEFAULT_BACKOFF_DELAY_SECONDS,
                    TimeUnit.SECONDS,
                )
                .setInputData(workDataOf(INPUT_OWNER_USER_ID to normalizedOwner))
                .addTag(TAG_DEVICE_TOKEN_ROTATION)
                .addTag(WorkManagerSenderAlarmRefreshScheduler.accountTag(normalizedOwner))
                .build()

            workManagerClient.enqueueUniqueWork(
                uniqueWorkName = uniqueName,
                policy = ExistingWorkPolicy.APPEND_OR_REPLACE,
                request = request,
            )
        }
    }

    override suspend fun cancelTokenRotationWorkBestEffort(lastActiveUserId: String?) {
        val tagsToCancel = buildList {
            add(TAG_DEVICE_TOKEN_ROTATION)
            val normalizedUser = lastActiveUserId?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            if (normalizedUser != null) {
                add(WorkManagerSenderAlarmRefreshScheduler.accountTag(normalizedUser))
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
        const val UNIQUE_WORK_PREFIX = "uplift_device_token_rotation_"
        const val TAG_DEVICE_TOKEN_ROTATION = "device_token_rotation"
        const val INPUT_OWNER_USER_ID = "owner_user_id"
        const val DEFAULT_BACKOFF_DELAY_SECONDS = 30L
        const val DEFAULT_CLEANUP_TIMEOUT_MS = 1_000L
        const val MAX_RETRY_ATTEMPTS = 5

        fun uniqueWorkName(ownerUserId: String): String =
            "$UNIQUE_WORK_PREFIX${ownerUserId.trim().lowercase()}"
    }
}

/**
 * Pure JVM-testable executor for [DeviceTokenRotationWorker].
 *
 * Security & retry invariants:
 * - Fails closed (`Result.success()`) with zero repository calls if cleanup is pending,
 *   the input owner UUID is missing/invalid, either authenticated user or active barrier
 *   owner does not match, or the device is revoked.
 * - Idempotent no-op when no pending rotation flag exists for the active account.
 * - Retries only transient failures with a bounded attempt cap; stops immediately on
 *   auth, session-binding, revoked, or permanent validation errors.
 * - Never swallows `CancellationException`.
 */
internal class DeviceTokenRotationWorkerExecutor(
    private val deviceRepository: DeviceRepository,
    private val deviceIdentityStore: DeviceIdentityStore,
    private val accountTransitionBarrier: AccountTransitionBarrier,
    private val authRepository: AuthRepository,
    private val maxRetryAttempts: Int = WorkManagerDeviceTokenRotationScheduler.MAX_RETRY_ATTEMPTS,
) {
    suspend fun execute(
        rawOwnerUserId: String?,
        runAttemptCount: Int,
    ): ListenableWorker.Result {
        if (accountTransitionBarrier.isCleanupPending()) {
            return ListenableWorker.Result.success()
        }
        if (!RemoteApiValidators.isValidUuid(rawOwnerUserId)) {
            return ListenableWorker.Result.success()
        }
        val owner = rawOwnerUserId!!.trim().lowercase()
        val authUser = authRepository.currentUserIdOrNull()?.trim()
        val activeUser = accountTransitionBarrier.lastActiveUserId()?.trim()
        if (
            authUser == null || !authUser.equals(owner, ignoreCase = true) ||
            activeUser == null || !activeUser.equals(owner, ignoreCase = true)
        ) {
            return ListenableWorker.Result.success()
        }
        if (deviceIdentityStore.getRevokedStateForUser(owner) != null) {
            return ListenableWorker.Result.success()
        }
        if (!deviceIdentityStore.hasPendingPushRotationForUser(owner)) {
            return ListenableWorker.Result.success()
        }
        if (runAttemptCount >= maxRetryAttempts) {
            return ListenableWorker.Result.failure()
        }

        return when (val result = deviceRepository.syncPendingTokenRotation(expectedOwnerUserId = owner)) {
            is AppResult.Success -> ListenableWorker.Result.success()
            is AppResult.Failure -> when (result.error) {
                AppError.NetworkUnavailable,
                AppError.Timeout,
                AppError.RateLimited,
                is AppError.Unknown,
                -> if (runAttemptCount + 1 < maxRetryAttempts) {
                    ListenableWorker.Result.retry()
                } else {
                    ListenableWorker.Result.failure()
                }
                else -> ListenableWorker.Result.success()
            }
        }
    }
}

/**
 * Connected WorkManager worker executing durable FCM token rotation using a fresh token
 * obtained from `FcmTokenProvider` inside [DeviceRepository.syncPendingTokenRotation].
 */
@HiltWorker
class DeviceTokenRotationWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted workerParams: WorkerParameters,
    private val deviceRepository: DeviceRepository,
    private val deviceIdentityStore: DeviceIdentityStore,
    private val accountTransitionBarrier: AccountTransitionBarrier,
    private val authRepository: AuthRepository,
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result =
        DeviceTokenRotationWorkerExecutor(
            deviceRepository = deviceRepository,
            deviceIdentityStore = deviceIdentityStore,
            accountTransitionBarrier = accountTransitionBarrier,
            authRepository = authRepository,
        ).execute(
            rawOwnerUserId = inputData.getString(WorkManagerDeviceTokenRotationScheduler.INPUT_OWNER_USER_ID),
            runAttemptCount = runAttemptCount,
        )
}
