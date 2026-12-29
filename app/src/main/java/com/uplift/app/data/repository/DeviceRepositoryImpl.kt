package com.uplift.app.data.repository

import com.uplift.app.core.network.SupabaseClientProvider
import com.uplift.app.core.notifications.DeviceEnvironmentProvider
import com.uplift.app.core.notifications.FcmTokenProvider
import com.uplift.app.core.security.AccountTransitionBarrier
import com.uplift.app.core.security.DeviceIdentityStore
import com.uplift.app.core.security.StoredDeviceIdentity
import com.uplift.app.data.remote.api.DeviceRegistrationApi
import com.uplift.app.data.remote.dto.ReEnrollDeviceRequestDto
import com.uplift.app.data.remote.dto.RegisterDeviceRequestDto
import com.uplift.app.data.remote.dto.RequestReEnrollmentAuthRequestDto
import com.uplift.app.data.remote.dto.RevokeDeviceRequestDto
import com.uplift.app.domain.model.AppError
import com.uplift.app.domain.model.AppResult
import com.uplift.app.domain.repository.AuthRepository
import com.uplift.app.domain.repository.DeviceReEnrollmentAuth
import com.uplift.app.domain.repository.DeviceRegistrationReason
import com.uplift.app.domain.repository.DeviceRepository
import com.uplift.app.platform.alarm.AlarmPermissionChecker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Clock
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Named
import javax.inject.Singleton

/**
 * Manages authenticated Android device registration against `register-device` using
 * owner-isolated [DeviceIdentityStore] metadata.
 *
 * Security & correctness invariants:
 * - Never persists raw FCM tokens or token hashes in [DeviceIdentityStore].
 * - Serializes registration/invalidation on [registrationMutex] and runs network+commit
 *   on [applicationScope] so ViewModel/navigation cancellation never leaves partial state.
 * - Uses [sessionEpoch] + post-network account/barrier checks to discard stale responses
 *   if logout or an account switch occurred while a registration request was in flight.
 * - Persists the server's authoritative `(device_id, is_primary_alarm_device)` honestly,
 *   including non-primary results returned during token rotation.
 */
@Singleton
class DeviceRepositoryImpl @Inject constructor(
    private val clientProvider: SupabaseClientProvider,
    private val authRepository: AuthRepository,
    private val accountTransitionBarrier: AccountTransitionBarrier,
    private val deviceRegistrationApi: DeviceRegistrationApi,
    private val deviceIdentityStore: DeviceIdentityStore,
    private val fcmTokenProvider: FcmTokenProvider,
    private val alarmPermissionChecker: AlarmPermissionChecker,
    private val deviceEnvironmentProvider: DeviceEnvironmentProvider,
    private val clock: Clock,
    @Named("applicationScope") private val applicationScope: CoroutineScope,
) : DeviceRepository {

    private val registrationMutex = Mutex()
    private val sessionEpoch = AtomicLong(0L)

    @Volatile
    private var coldStartCompletedForUser: String? = null

    override suspend fun registerCurrentDevice(): AppResult<String> =
        when (val result = ensureDeviceRegistered(DeviceRegistrationReason.COLD_START)) {
            is AppResult.Success -> AppResult.Success(result.data.deviceId)
            is AppResult.Failure -> result
        }

    override suspend fun ensureDeviceRegistered(
        reason: DeviceRegistrationReason,
    ): AppResult<StoredDeviceIdentity> =
        applicationScope.async {
            registerInternal(reason = reason, overrideFcmToken = null)
        }.await()

    override suspend fun onFcmTokenRotated(newToken: String): AppResult<StoredDeviceIdentity> =
        applicationScope.async {
            val trimmed = newToken.trim()
            if (trimmed.isEmpty()) {
                return@async AppResult.Failure(AppError.Validation("Invalid push registration token."))
            }
            registerInternal(
                reason = DeviceRegistrationReason.TOKEN_ROTATED,
                overrideFcmToken = trimmed,
            )
        }.await()

    override suspend fun requestDeviceReEnrollmentAuth(
        revokedDeviceId: String,
        overrideFcmToken: String?,
    ): AppResult<DeviceReEnrollmentAuth> =
        applicationScope.async {
            if (!clientProvider.isConfigured) {
                return@async AppResult.Failure(AppError.NotConfigured)
            }
            if (accountTransitionBarrier.isCleanupPending()) {
                return@async AppResult.Failure(AppError.Unauthorized)
            }
            val userId = authRepository.currentUserIdOrNull()?.trim()?.takeIf { it.isNotEmpty() }
                ?: return@async AppResult.Failure(AppError.Unauthorized)
            val initialLastActive = accountTransitionBarrier.lastActiveUserId()?.trim()
            if (initialLastActive != null && initialLastActive != userId) {
                return@async AppResult.Failure(AppError.Unauthorized)
            }
            val normalizedDeviceId = revokedDeviceId.trim().lowercase()
            if (normalizedDeviceId.isEmpty()) {
                return@async AppResult.Failure(AppError.Validation("The device ID is invalid."))
            }
            val expectedEpoch = sessionEpoch.get()
            val expectedGeneration = accountTransitionBarrier.currentTransitionGeneration()

            registrationMutex.withLock {
                val preLastActive = accountTransitionBarrier.lastActiveUserId()?.trim()
                if (accountTransitionBarrier.isCleanupPending() ||
                    sessionEpoch.get() != expectedEpoch ||
                    accountTransitionBarrier.currentTransitionGeneration() != expectedGeneration ||
                    authRepository.currentUserIdOrNull()?.trim() != userId ||
                    (preLastActive != null && preLastActive != userId)
                ) {
                    return@withLock AppResult.Failure(AppError.Unauthorized)
                }

                val targetToken = try {
                    (overrideFcmToken ?: fcmTokenProvider.getToken()).trim()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    return@withLock AppResult.Failure(AppError.Unknown("Unable to retrieve push registration token."))
                }
                if (targetToken.isEmpty()) {
                    return@withLock AppResult.Failure(AppError.Validation("Invalid push registration token."))
                }

                val apiResult = deviceRegistrationApi.requestReEnrollmentAuth(
                    RequestReEnrollmentAuthRequestDto(
                        deviceId = normalizedDeviceId,
                        targetFcmToken = targetToken,
                    ),
                )
                val dto = when (apiResult) {
                    is AppResult.Success -> apiResult.data
                    is AppResult.Failure -> return@withLock apiResult
                }

                // Re-check account/transition fence before returning the short-lived grant.
                val stillClean = accountTransitionBarrier.withCleanAccountFence(
                    expectedUserId = userId,
                    expectedGeneration = expectedGeneration,
                ) {
                    sessionEpoch.get() == expectedEpoch &&
                        authRepository.currentUserIdOrNull()?.trim() == userId
                }
                if (stillClean != true) {
                    return@withLock AppResult.Failure(AppError.Unauthorized)
                }
                AppResult.Success(
                    DeviceReEnrollmentAuth(
                        deviceId = dto.deviceId,
                        reEnrollmentToken = dto.reEnrollmentToken,
                        expiresAt = dto.expiresAt,
                    ),
                )
            }
        }.await()

    override suspend fun reEnrollRevokedDevice(
        revokedDeviceId: String,
        reEnrollmentToken: String,
        overrideFcmToken: String?,
    ): AppResult<StoredDeviceIdentity> =
        applicationScope.async {
            if (!clientProvider.isConfigured) {
                return@async AppResult.Failure(AppError.NotConfigured)
            }
            if (accountTransitionBarrier.isCleanupPending()) {
                return@async AppResult.Failure(AppError.Unauthorized)
            }
            val userId = authRepository.currentUserIdOrNull()?.trim()?.takeIf { it.isNotEmpty() }
                ?: return@async AppResult.Failure(AppError.Unauthorized)
            val initialLastActive = accountTransitionBarrier.lastActiveUserId()?.trim()
            if (initialLastActive != null && initialLastActive != userId) {
                return@async AppResult.Failure(AppError.Unauthorized)
            }
            val normalizedDeviceId = revokedDeviceId.trim().lowercase()
            val normalizedGrant = reEnrollmentToken.trim().lowercase()
            if (normalizedDeviceId.isEmpty()) {
                return@async AppResult.Failure(AppError.Validation("The device ID is invalid."))
            }
            if (normalizedGrant.isEmpty()) {
                return@async AppResult.Failure(AppError.ReEnrollmentAuthInvalid)
            }
            val expectedEpoch = sessionEpoch.get()
            val expectedGeneration = accountTransitionBarrier.currentTransitionGeneration()

            registrationMutex.withLock {
                val preLastActive = accountTransitionBarrier.lastActiveUserId()?.trim()
                if (accountTransitionBarrier.isCleanupPending() ||
                    sessionEpoch.get() != expectedEpoch ||
                    accountTransitionBarrier.currentTransitionGeneration() != expectedGeneration ||
                    authRepository.currentUserIdOrNull()?.trim() != userId ||
                    (preLastActive != null && preLastActive != userId)
                ) {
                    return@withLock AppResult.Failure(AppError.Unauthorized)
                }

                val env = deviceEnvironmentProvider.current()
                val notificationsEnabled = alarmPermissionChecker.areNotificationsEnabled()
                val exactAlarmAvailable = alarmPermissionChecker.canScheduleExactAlarms()
                val token = try {
                    (overrideFcmToken ?: fcmTokenProvider.getToken()).trim()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    return@withLock AppResult.Failure(AppError.Unknown("Unable to retrieve push registration token."))
                }
                if (token.isEmpty()) {
                    return@withLock AppResult.Failure(AppError.Validation("Invalid push registration token."))
                }

                val apiResult = deviceRegistrationApi.reEnrollDevice(
                    ReEnrollDeviceRequestDto(
                        deviceId = normalizedDeviceId,
                        reEnrollmentToken = normalizedGrant,
                        platform = "android",
                        fcmToken = token,
                        deviceName = env.deviceName.ifBlank { null },
                        appVersion = env.appVersion.ifBlank { null },
                        osVersion = env.osVersion.ifBlank { null },
                        isPrimaryAlarmDevice = null,
                        notificationsEnabled = notificationsEnabled,
                        exactAlarmAvailable = exactAlarmAvailable,
                    ),
                )
                val dto = when (apiResult) {
                    is AppResult.Success -> apiResult.data
                    is AppResult.Failure -> return@withLock apiResult
                }

                val identity = StoredDeviceIdentity(
                    deviceId = dto.deviceId,
                    ownerUserId = userId,
                    isPrimaryAlarmDevice = dto.isPrimaryAlarmDevice,
                    lastSyncedNotificationsEnabled = notificationsEnabled,
                    lastSyncedExactAlarmAvailable = exactAlarmAvailable,
                    lastSyncedAppVersion = env.appVersion,
                    lastSyncedOsVersion = env.osVersion,
                    lastRegisteredAtEpochMs = clock.millis(),
                )

                val persisted = accountTransitionBarrier.withCleanAccountFence(
                    expectedUserId = userId,
                    expectedGeneration = expectedGeneration,
                ) {
                    if (sessionEpoch.get() != expectedEpoch ||
                        authRepository.currentUserIdOrNull()?.trim() != userId
                    ) {
                        return@withCleanAccountFence null
                    }
                    if (deviceIdentityStore.saveIdentity(identity)) {
                        coldStartCompletedForUser = userId
                        true
                    } else {
                        false
                    }
                }

                when (persisted) {
                    null -> AppResult.Failure(AppError.Unauthorized)
                    false -> AppResult.Failure(
                        AppError.Unknown("Unable to save device registration state."),
                    )
                    true -> AppResult.Success(identity)
                }
            }
        }.await()

    override suspend fun handleDeviceRevokedOrInvalid(
        ownerUserId: String,
        rejectedDeviceId: String,
    ) {
        val normalizedOwner = ownerUserId.trim()
        val normalizedDevice = rejectedDeviceId.trim()
        if (normalizedOwner.isEmpty() || normalizedDevice.isEmpty()) return

        registrationMutex.withLock {
            val current = deviceIdentityStore.getForUser(normalizedOwner) ?: return
            if (current.deviceId.equals(normalizedDevice, ignoreCase = true)) {
                deviceIdentityStore.clear()
                if (coldStartCompletedForUser == normalizedOwner) {
                    coldStartCompletedForUser = null
                }
            }
        }
    }

    override fun currentDeviceIdentityForUser(ownerUserId: String): StoredDeviceIdentity? =
        deviceIdentityStore.getForUser(ownerUserId)

    override suspend fun revokeCurrentDeviceBestEffort() {
        sessionEpoch.incrementAndGet()
        coldStartCompletedForUser = null

        val ownerId = authRepository.currentUserIdOrNull()?.trim()?.takeIf { it.isNotEmpty() }
            ?: accountTransitionBarrier.lastActiveUserId()?.trim()?.takeIf { it.isNotEmpty() }
        val storedDeviceId = ownerId?.let(deviceIdentityStore::getForUser)?.deviceId
        val token = try {
            fcmTokenProvider.getToken().trim().takeIf { it.isNotEmpty() }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }

        if (storedDeviceId == null && token == null) {
            return
        }

        try {
            deviceRegistrationApi.revokeDevice(
                RevokeDeviceRequestDto(
                    action = "revoke",
                    deviceId = storedDeviceId,
                    fcmToken = token,
                ),
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            // Best-effort only: network/server failure must never block local logout cleanup.
        }
    }

    private suspend fun registerInternal(
        reason: DeviceRegistrationReason,
        overrideFcmToken: String?,
    ): AppResult<StoredDeviceIdentity> {
        if (!clientProvider.isConfigured) {
            return AppResult.Failure(AppError.NotConfigured)
        }
        if (accountTransitionBarrier.isCleanupPending()) {
            return AppResult.Failure(AppError.Unauthorized)
        }
        val userId = authRepository.currentUserIdOrNull()?.trim()?.takeIf { it.isNotEmpty() }
            ?: return AppResult.Failure(AppError.Unauthorized)
        val initialLastActive = accountTransitionBarrier.lastActiveUserId()?.trim()
        if (initialLastActive != null && initialLastActive != userId) {
            return AppResult.Failure(AppError.Unauthorized)
        }
        val expectedEpoch = sessionEpoch.get()
        val expectedGeneration = accountTransitionBarrier.currentTransitionGeneration()

        return registrationMutex.withLock {
            if (accountTransitionBarrier.isCleanupPending()) {
                return@withLock AppResult.Failure(AppError.Unauthorized)
            }
            val preLastActive = accountTransitionBarrier.lastActiveUserId()?.trim()
            if (sessionEpoch.get() != expectedEpoch ||
                accountTransitionBarrier.currentTransitionGeneration() != expectedGeneration ||
                authRepository.currentUserIdOrNull()?.trim() != userId ||
                (preLastActive != null && preLastActive != userId)
            ) {
                return@withLock AppResult.Failure(AppError.Unauthorized)
            }

            val env = deviceEnvironmentProvider.current()
            val notificationsEnabled = alarmPermissionChecker.areNotificationsEnabled()
            val exactAlarmAvailable = alarmPermissionChecker.canScheduleExactAlarms()
            val existing = deviceIdentityStore.getForUser(userId)

            val snapshotMatches = existing != null &&
                existing.lastSyncedNotificationsEnabled == notificationsEnabled &&
                existing.lastSyncedExactAlarmAvailable == exactAlarmAvailable &&
                existing.lastSyncedAppVersion == env.appVersion &&
                existing.lastSyncedOsVersion == env.osVersion

            val shouldSkip = when (reason) {
                DeviceRegistrationReason.ON_START -> snapshotMatches
                DeviceRegistrationReason.COLD_START,
                DeviceRegistrationReason.POST_AUTH,
                DeviceRegistrationReason.CAPABILITY_CHANGED,
                -> snapshotMatches && coldStartCompletedForUser == userId
                DeviceRegistrationReason.TOKEN_ROTATED,
                DeviceRegistrationReason.RECOVERY_AFTER_REVOKED,
                -> false
            }
            if (shouldSkip && existing != null) {
                return@withLock AppResult.Success(existing)
            }

            val token = try {
                overrideFcmToken ?: fcmTokenProvider.getToken().trim()
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                return@withLock AppResult.Failure(AppError.Unknown("Unable to retrieve push registration token."))
            }

            if (token.isEmpty()) {
                return@withLock AppResult.Failure(AppError.Validation("Invalid push registration token."))
            }

            val apiResult = deviceRegistrationApi.registerDevice(
                RegisterDeviceRequestDto(
                    action = "register",
                    platform = "android",
                    fcmToken = token,
                    deviceName = env.deviceName.ifBlank { null },
                    appVersion = env.appVersion.ifBlank { null },
                    osVersion = env.osVersion.ifBlank { null },
                    isPrimaryAlarmDevice = null,
                    notificationsEnabled = notificationsEnabled,
                    exactAlarmAvailable = exactAlarmAvailable,
                ),
            )

            val dto = when (apiResult) {
                is AppResult.Success -> apiResult.data
                is AppResult.Failure -> return@withLock apiResult
            }

            val identity = StoredDeviceIdentity(
                deviceId = dto.deviceId,
                ownerUserId = userId,
                isPrimaryAlarmDevice = dto.isPrimaryAlarmDevice,
                lastSyncedNotificationsEnabled = notificationsEnabled,
                lastSyncedExactAlarmAvailable = exactAlarmAvailable,
                lastSyncedAppVersion = env.appVersion,
                lastSyncedOsVersion = env.osVersion,
                lastRegisteredAtEpochMs = clock.millis(),
            )

            // Atomic post-network fence + persistence: serialized with AccountTransitionBarrier
            // cleanup stages (lock order: registrationMutex -> cleanupPersistenceLock).
            // Never writes stale account data after cleanup completes and never clears a newer account.
            val persisted = accountTransitionBarrier.withCleanAccountFence(
                expectedUserId = userId,
                expectedGeneration = expectedGeneration,
            ) {
                if (sessionEpoch.get() != expectedEpoch ||
                    authRepository.currentUserIdOrNull()?.trim() != userId
                ) {
                    return@withCleanAccountFence null
                }
                if (deviceIdentityStore.saveIdentity(identity)) {
                    coldStartCompletedForUser = userId
                    true
                } else {
                    false
                }
            }

            when (persisted) {
                null -> AppResult.Failure(AppError.Unauthorized)
                false -> AppResult.Failure(
                    AppError.Unknown("Unable to save device registration state."),
                )
                true -> AppResult.Success(identity)
            }
        }
    }
}
