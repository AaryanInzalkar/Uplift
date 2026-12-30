package com.uplift.app.data.repository

import com.uplift.app.core.network.SupabaseClientProvider
import com.uplift.app.core.notifications.DeviceEnvironment
import com.uplift.app.core.notifications.DeviceEnvironmentProvider
import com.uplift.app.core.notifications.FcmTokenProvider
import com.uplift.app.core.security.AccountTransitionBarrier
import com.uplift.app.core.security.DeviceIdentityStore
import com.uplift.app.core.security.StoredDeviceIdentity
import com.uplift.app.data.remote.api.DeviceRegistrationApi
import com.uplift.app.data.remote.dto.LogoutRevokeDeviceRequestDto
import com.uplift.app.data.remote.dto.ReEnrollDeviceRequestDto
import com.uplift.app.data.remote.dto.RegisterDeviceRequestDto
import com.uplift.app.data.remote.dto.RequestReEnrollmentAuthRequestDto
import com.uplift.app.data.remote.dto.RotateDeviceTokenRequestDto
import com.uplift.app.domain.model.AppError
import com.uplift.app.domain.model.AppResult
import com.uplift.app.domain.repository.AuthRepository
import com.uplift.app.domain.repository.DeviceReEnrollmentAuth
import com.uplift.app.domain.repository.DeviceRegistrationReason
import com.uplift.app.domain.repository.DeviceRepository
import com.uplift.app.domain.repository.DeviceSessionStatus
import com.uplift.app.platform.alarm.AlarmPermissionChecker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Clock
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Named
import javax.inject.Singleton

/**
 * Manages authenticated Android device registration, in-place FCM token rotation,
 * single-attempt session binding recovery, logout revocation, and revoked-device state
 * against `register-device` using owner-isolated [DeviceIdentityStore] metadata.
 *
 * Security & correctness invariants:
 * - Never persists raw FCM tokens or token hashes in [DeviceIdentityStore].
 * - Serializes registration/rotation/invalidation on [registrationMutex] and runs network+commit
 *   on [applicationScope] so ViewModel/navigation cancellation never leaves partial state.
 * - Uses [sessionEpoch] + post-network account/barrier checks to discard stale responses
 *   if logout or an account switch occurred while a request was in flight.
 * - Rotates an existing registered device in place via `action = "rotate_token"` and only
 *   falls back to `action = "register"` when no active device identity exists.
 * - Fails closed on `DEVICE_REVOKED_OR_INVALID`, preserving the revoked device ID and never
 *   re-registering with a tainted session.
 * - Limits `DEVICE_SESSION_BINDING_REQUIRED` recovery to at most one binding attempt per
 *   `(ownerUserId, deviceId, sessionEpoch, transitionGeneration)`.
 * - Persists the server's authoritative `(device_id, is_primary_alarm_device)` honestly.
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

    private data class SessionBindingAttemptKey(
        val ownerUserId: String,
        val deviceId: String,
        val sessionEpoch: Long,
        val transitionGeneration: Long,
    )

    private val registrationMutex = Mutex()
    private val sessionEpoch = AtomicLong(0L)
    private val _deviceSessionStatus = MutableStateFlow<DeviceSessionStatus>(DeviceSessionStatus.Unregistered)

    override val deviceSessionStatus: StateFlow<DeviceSessionStatus> = _deviceSessionStatus.asStateFlow()

    @Volatile
    private var coldStartCompletedForUser: String? = null

    @Volatile
    private var lastSessionBindingAttemptKey: SessionBindingAttemptKey? = null

    init {
        hydrateInitialSessionStatus()
    }

    private fun hydrateInitialSessionStatus() {
        if (accountTransitionBarrier.isCleanupPending()) return
        val userId = authRepository.currentUserIdOrNull()?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val lastActive = accountTransitionBarrier.lastActiveUserId()?.trim()
        if (lastActive != null && !lastActive.equals(userId, ignoreCase = true)) return
        val revoked = deviceIdentityStore.getRevokedStateForUser(userId)
        if (revoked != null) {
            _deviceSessionStatus.value = DeviceSessionStatus.RevokedReauthRequired(
                ownerUserId = userId,
                revokedDeviceId = revoked.revokedDeviceId,
            )
            return
        }
        val active = deviceIdentityStore.getForUser(userId)
        if (active != null) {
            _deviceSessionStatus.value = DeviceSessionStatus.Active(
                ownerUserId = userId,
                deviceId = active.deviceId,
                isPrimaryAlarmDevice = active.isPrimaryAlarmDevice,
            )
        }
    }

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
            rotateOrRegisterInternal(overrideFcmToken = trimmed, expectedOwnerUserId = null)
        }.await()

    override suspend fun syncPendingTokenRotation(
        expectedOwnerUserId: String,
    ): AppResult<StoredDeviceIdentity> =
        applicationScope.async {
            val normalizedExpectedOwner = expectedOwnerUserId.trim()
            if (normalizedExpectedOwner.isEmpty()) {
                return@async AppResult.Failure(AppError.Unauthorized)
            }
            rotateOrRegisterInternal(
                overrideFcmToken = null,
                expectedOwnerUserId = normalizedExpectedOwner,
            )
        }.await()

    override suspend fun attemptSingleSessionBinding(
        ownerUserId: String,
        deviceId: String,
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
            val normalizedOwner = ownerUserId.trim()
            val normalizedDeviceId = deviceId.trim().lowercase()
            if (normalizedOwner.isEmpty() || !normalizedOwner.equals(userId, ignoreCase = true)) {
                return@async AppResult.Failure(AppError.Unauthorized)
            }
            if (normalizedDeviceId.isEmpty()) {
                return@async AppResult.Failure(AppError.Validation("The device ID is invalid."))
            }
            val initialLastActive = accountTransitionBarrier.lastActiveUserId()?.trim()
            if (initialLastActive != null && !initialLastActive.equals(userId, ignoreCase = true)) {
                return@async AppResult.Failure(AppError.Unauthorized)
            }
            val expectedEpoch = sessionEpoch.get()
            val expectedGeneration = accountTransitionBarrier.currentTransitionGeneration()

            registrationMutex.withLock {
                if (!isPreNetworkFenceValid(userId, expectedEpoch, expectedGeneration)) {
                    return@withLock AppResult.Failure(AppError.Unauthorized)
                }

                val revokedState = deviceIdentityStore.getRevokedStateForUser(userId)
                if (revokedState != null) {
                    updateSessionStatusUnderFence(
                        userId = userId,
                        expectedEpoch = expectedEpoch,
                        expectedGeneration = expectedGeneration,
                        status = DeviceSessionStatus.RevokedReauthRequired(
                            ownerUserId = userId,
                            revokedDeviceId = revokedState.revokedDeviceId,
                        ),
                    )
                    return@withLock AppResult.Failure(AppError.DeviceRevokedOrInvalid)
                }

                val attemptKey = SessionBindingAttemptKey(
                    ownerUserId = userId.lowercase(),
                    deviceId = normalizedDeviceId,
                    sessionEpoch = expectedEpoch,
                    transitionGeneration = expectedGeneration,
                )
                val statusUpdated = updateSessionStatusUnderFence(
                    userId = userId,
                    expectedEpoch = expectedEpoch,
                    expectedGeneration = expectedGeneration,
                    status = DeviceSessionStatus.SessionBindingRequired(
                        ownerUserId = userId,
                        deviceId = normalizedDeviceId,
                    ),
                )
                if (!statusUpdated) {
                    return@withLock AppResult.Failure(AppError.Unauthorized)
                }
                if (lastSessionBindingAttemptKey == attemptKey) {
                    return@withLock AppResult.Failure(AppError.DeviceSessionBindingRequired)
                }

                // Do NOT latch lastSessionBindingAttemptKey on transient token-fetch failures.
                val token = fetchTokenOrError(overrideFcmToken = null)
                    ?: return@withLock AppResult.Failure(AppError.Unknown("Unable to retrieve push registration token."))
                if (token.isEmpty()) {
                    return@withLock AppResult.Failure(AppError.Validation("Invalid push registration token."))
                }

                val env = deviceEnvironmentProvider.current()
                val notificationsEnabled = alarmPermissionChecker.areNotificationsEnabled()
                val exactAlarmAvailable = alarmPermissionChecker.canScheduleExactAlarms()

                val bindResult = registerWithTokenLocked(
                    userId = userId,
                    expectedEpoch = expectedEpoch,
                    expectedGeneration = expectedGeneration,
                    token = token,
                    env = env,
                    notificationsEnabled = notificationsEnabled,
                    exactAlarmAvailable = exactAlarmAvailable,
                    fallbackDeviceIdForRevoked = normalizedDeviceId,
                    resetBindingAttemptOnSuccess = false,
                )

                // Latch only on success or non-transient failure; transient errors remain retryable.
                val shouldLatch = when (bindResult) {
                    is AppResult.Success -> true
                    is AppResult.Failure -> !isTransientBindingError(bindResult.error)
                }
                if (shouldLatch) {
                    lastSessionBindingAttemptKey = attemptKey
                }
                bindResult
            }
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
            if (initialLastActive != null && !initialLastActive.equals(userId, ignoreCase = true)) {
                return@async AppResult.Failure(AppError.Unauthorized)
            }
            val normalizedDeviceId = revokedDeviceId.trim().lowercase()
            if (normalizedDeviceId.isEmpty()) {
                return@async AppResult.Failure(AppError.Validation("The device ID is invalid."))
            }
            val expectedEpoch = sessionEpoch.get()
            val expectedGeneration = accountTransitionBarrier.currentTransitionGeneration()

            registrationMutex.withLock {
                if (!isPreNetworkFenceValid(userId, expectedEpoch, expectedGeneration)) {
                    return@withLock AppResult.Failure(AppError.Unauthorized)
                }

                val targetToken = fetchTokenOrError(overrideFcmToken)
                    ?: return@withLock AppResult.Failure(AppError.Unknown("Unable to retrieve push registration token."))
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
                    if (sessionEpoch.get() != expectedEpoch ||
                        authRepository.currentUserIdOrNull()?.trim()?.equals(userId, ignoreCase = true) != true
                    ) {
                        return@withCleanAccountFence false
                    }
                    _deviceSessionStatus.value = DeviceSessionStatus.ReEnrollmentRequired(
                        ownerUserId = userId,
                        revokedDeviceId = dto.deviceId,
                    )
                    true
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
            if (initialLastActive != null && !initialLastActive.equals(userId, ignoreCase = true)) {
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
                if (!isPreNetworkFenceValid(userId, expectedEpoch, expectedGeneration)) {
                    return@withLock AppResult.Failure(AppError.Unauthorized)
                }

                val env = deviceEnvironmentProvider.current()
                val notificationsEnabled = alarmPermissionChecker.areNotificationsEnabled()
                val exactAlarmAvailable = alarmPermissionChecker.canScheduleExactAlarms()
                val token = fetchTokenOrError(overrideFcmToken)
                    ?: return@withLock AppResult.Failure(AppError.Unknown("Unable to retrieve push registration token."))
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

                persistIdentityUnderFence(
                    userId = userId,
                    expectedEpoch = expectedEpoch,
                    expectedGeneration = expectedGeneration,
                    identity = identity,
                    resetBindingAttempt = true,
                )
            }
        }.await()

    override suspend fun handleDeviceRevokedOrInvalid(
        ownerUserId: String,
        rejectedDeviceId: String,
    ) {
        val normalizedOwner = ownerUserId.trim()
        val normalizedDevice = rejectedDeviceId.trim()
        if (normalizedOwner.isEmpty() || normalizedDevice.isEmpty()) return
        if (accountTransitionBarrier.isCleanupPending()) return
        val expectedEpoch = sessionEpoch.get()
        val expectedGeneration = accountTransitionBarrier.currentTransitionGeneration()

        // Lock order strictly preserved: registrationMutex -> cleanupPersistenceLock.
        registrationMutex.withLock {
            accountTransitionBarrier.withCleanAccountFence(
                expectedUserId = normalizedOwner,
                expectedGeneration = expectedGeneration,
            ) {
                if (sessionEpoch.get() != expectedEpoch ||
                    authRepository.currentUserIdOrNull()?.trim()?.equals(normalizedOwner, ignoreCase = true) != true
                ) {
                    return@withCleanAccountFence null
                }
                val current = deviceIdentityStore.getForUser(normalizedOwner)
                val existingRevoked = deviceIdentityStore.getRevokedStateForUser(normalizedOwner)
                if (current != null && current.deviceId.equals(normalizedDevice, ignoreCase = true)) {
                    deviceIdentityStore.markRevoked(
                        ownerUserId = current.ownerUserId,
                        revokedDeviceId = current.deviceId,
                        revokedAtEpochMs = clock.millis(),
                    )
                    if (coldStartCompletedForUser?.equals(normalizedOwner, ignoreCase = true) == true) {
                        coldStartCompletedForUser = null
                    }
                    _deviceSessionStatus.value = DeviceSessionStatus.RevokedReauthRequired(
                        ownerUserId = current.ownerUserId,
                        revokedDeviceId = current.deviceId,
                    )
                } else if (existingRevoked != null &&
                    existingRevoked.revokedDeviceId.equals(normalizedDevice, ignoreCase = true)
                ) {
                    _deviceSessionStatus.value = DeviceSessionStatus.RevokedReauthRequired(
                        ownerUserId = existingRevoked.ownerUserId,
                        revokedDeviceId = existingRevoked.revokedDeviceId,
                    )
                }
                Unit
            }
        }
    }

    override fun currentDeviceIdentityForUser(ownerUserId: String): StoredDeviceIdentity? =
        deviceIdentityStore.getForUser(ownerUserId)

    override suspend fun revokeCurrentDeviceBestEffort() {
        sessionEpoch.incrementAndGet()
        coldStartCompletedForUser = null
        lastSessionBindingAttemptKey = null
        _deviceSessionStatus.value = DeviceSessionStatus.Unregistered

        // Never require an invalidated/absent session to perform a network revoke.
        val authUserId = authRepository.currentUserIdOrNull()?.trim()?.takeIf { it.isNotEmpty() }
            ?: return
        val storedDeviceId = deviceIdentityStore.getForUser(authUserId)?.deviceId
            ?: deviceIdentityStore.getRevokedStateForUser(authUserId)?.revokedDeviceId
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
            deviceRegistrationApi.logoutRevokeDevice(
                LogoutRevokeDeviceRequestDto(
                    action = "logout_revoke",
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
        if (initialLastActive != null && !initialLastActive.equals(userId, ignoreCase = true)) {
            return AppResult.Failure(AppError.Unauthorized)
        }
        val expectedEpoch = sessionEpoch.get()
        val expectedGeneration = accountTransitionBarrier.currentTransitionGeneration()

        return registrationMutex.withLock {
            if (!isPreNetworkFenceValid(userId, expectedEpoch, expectedGeneration)) {
                return@withLock AppResult.Failure(AppError.Unauthorized)
            }

            // P2-4: NO DeviceRegistrationReason (including POST_AUTH) may bypass revoked-device state.
            // Reactivating a revoked device requires requestDeviceReEnrollmentAuth + reEnrollRevokedDevice.
            val revokedState = deviceIdentityStore.getRevokedStateForUser(userId)
            if (revokedState != null) {
                updateSessionStatusUnderFence(
                    userId = userId,
                    expectedEpoch = expectedEpoch,
                    expectedGeneration = expectedGeneration,
                    status = DeviceSessionStatus.RevokedReauthRequired(
                        ownerUserId = userId,
                        revokedDeviceId = revokedState.revokedDeviceId,
                    ),
                )
                return@withLock AppResult.Failure(AppError.DeviceRevokedOrInvalid)
            }

            val env = deviceEnvironmentProvider.current()
            val notificationsEnabled = alarmPermissionChecker.areNotificationsEnabled()
            val exactAlarmAvailable = alarmPermissionChecker.canScheduleExactAlarms()
            val existing = deviceIdentityStore.getForUser(userId)

            if (existing != null &&
                deviceIdentityStore.hasPendingPushRotationForUser(userId) &&
                reason != DeviceRegistrationReason.SESSION_BINDING
            ) {
                val token = fetchTokenOrError(overrideFcmToken)
                    ?: return@withLock AppResult.Failure(AppError.Unknown("Unable to retrieve push registration token."))
                if (token.isEmpty()) {
                    return@withLock AppResult.Failure(AppError.Validation("Invalid push registration token."))
                }
                return@withLock rotateExistingDeviceTokenLocked(
                    userId = userId,
                    existing = existing,
                    expectedEpoch = expectedEpoch,
                    expectedGeneration = expectedGeneration,
                    token = token,
                    env = env,
                    notificationsEnabled = notificationsEnabled,
                    exactAlarmAvailable = exactAlarmAvailable,
                )
            }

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
                -> snapshotMatches && coldStartCompletedForUser?.equals(userId, ignoreCase = true) == true
                DeviceRegistrationReason.TOKEN_ROTATED,
                DeviceRegistrationReason.SESSION_BINDING,
                DeviceRegistrationReason.RECOVERY_AFTER_REVOKED,
                -> false
            }
            if (shouldSkip && existing != null) {
                val updated = updateSessionStatusUnderFence(
                    userId = userId,
                    expectedEpoch = expectedEpoch,
                    expectedGeneration = expectedGeneration,
                    status = DeviceSessionStatus.Active(
                        ownerUserId = userId,
                        deviceId = existing.deviceId,
                        isPrimaryAlarmDevice = existing.isPrimaryAlarmDevice,
                    ),
                )
                return@withLock if (updated) {
                    AppResult.Success(existing)
                } else {
                    AppResult.Failure(AppError.Unauthorized)
                }
            }

            val token = fetchTokenOrError(overrideFcmToken)
                ?: return@withLock AppResult.Failure(AppError.Unknown("Unable to retrieve push registration token."))
            if (token.isEmpty()) {
                return@withLock AppResult.Failure(AppError.Validation("Invalid push registration token."))
            }

            registerWithTokenLocked(
                userId = userId,
                expectedEpoch = expectedEpoch,
                expectedGeneration = expectedGeneration,
                token = token,
                env = env,
                notificationsEnabled = notificationsEnabled,
                exactAlarmAvailable = exactAlarmAvailable,
                fallbackDeviceIdForRevoked = existing?.deviceId,
                resetBindingAttemptOnSuccess = reason == DeviceRegistrationReason.POST_AUTH,
            )
        }
    }

    private suspend fun rotateOrRegisterInternal(
        overrideFcmToken: String?,
        expectedOwnerUserId: String?,
    ): AppResult<StoredDeviceIdentity> {
        if (!clientProvider.isConfigured) {
            return AppResult.Failure(AppError.NotConfigured)
        }
        if (accountTransitionBarrier.isCleanupPending()) {
            return AppResult.Failure(AppError.Unauthorized)
        }
        val userId = authRepository.currentUserIdOrNull()?.trim()?.takeIf { it.isNotEmpty() }
            ?: return AppResult.Failure(AppError.Unauthorized)
        if (expectedOwnerUserId != null && !userId.equals(expectedOwnerUserId, ignoreCase = true)) {
            return AppResult.Failure(AppError.Unauthorized)
        }
        val initialLastActive = accountTransitionBarrier.lastActiveUserId()?.trim()
        if (initialLastActive != null && !initialLastActive.equals(userId, ignoreCase = true)) {
            return AppResult.Failure(AppError.Unauthorized)
        }
        val expectedEpoch = sessionEpoch.get()
        val expectedGeneration = accountTransitionBarrier.currentTransitionGeneration()

        return registrationMutex.withLock {
            if (!isPreNetworkFenceValid(userId, expectedEpoch, expectedGeneration)) {
                return@withLock AppResult.Failure(AppError.Unauthorized)
            }
            if (expectedOwnerUserId != null &&
                authRepository.currentUserIdOrNull()?.trim()?.equals(expectedOwnerUserId, ignoreCase = true) != true
            ) {
                return@withLock AppResult.Failure(AppError.Unauthorized)
            }

            val revokedState = deviceIdentityStore.getRevokedStateForUser(userId)
            if (revokedState != null) {
                updateSessionStatusUnderFence(
                    userId = userId,
                    expectedEpoch = expectedEpoch,
                    expectedGeneration = expectedGeneration,
                    status = DeviceSessionStatus.RevokedReauthRequired(
                        ownerUserId = userId,
                        revokedDeviceId = revokedState.revokedDeviceId,
                    ),
                )
                return@withLock AppResult.Failure(AppError.DeviceRevokedOrInvalid)
            }

            val env = deviceEnvironmentProvider.current()
            val notificationsEnabled = alarmPermissionChecker.areNotificationsEnabled()
            val exactAlarmAvailable = alarmPermissionChecker.canScheduleExactAlarms()
            val existing = deviceIdentityStore.getForUser(userId)

            val token = fetchTokenOrError(overrideFcmToken)
                ?: return@withLock AppResult.Failure(AppError.Unknown("Unable to retrieve push registration token."))
            if (token.isEmpty()) {
                return@withLock AppResult.Failure(AppError.Validation("Invalid push registration token."))
            }

            if (existing != null) {
                rotateExistingDeviceTokenLocked(
                    userId = userId,
                    existing = existing,
                    expectedEpoch = expectedEpoch,
                    expectedGeneration = expectedGeneration,
                    token = token,
                    env = env,
                    notificationsEnabled = notificationsEnabled,
                    exactAlarmAvailable = exactAlarmAvailable,
                )
            } else {
                registerWithTokenLocked(
                    userId = userId,
                    expectedEpoch = expectedEpoch,
                    expectedGeneration = expectedGeneration,
                    token = token,
                    env = env,
                    notificationsEnabled = notificationsEnabled,
                    exactAlarmAvailable = exactAlarmAvailable,
                    fallbackDeviceIdForRevoked = null,
                    resetBindingAttemptOnSuccess = false,
                )
            }
        }
    }

    private suspend fun rotateExistingDeviceTokenLocked(
        userId: String,
        existing: StoredDeviceIdentity,
        expectedEpoch: Long,
        expectedGeneration: Long,
        token: String,
        env: DeviceEnvironment,
        notificationsEnabled: Boolean,
        exactAlarmAvailable: Boolean,
    ): AppResult<StoredDeviceIdentity> {
        val apiResult = deviceRegistrationApi.rotateDeviceToken(
            RotateDeviceTokenRequestDto(
                action = "rotate_token",
                deviceId = existing.deviceId,
                fcmToken = token,
                deviceName = env.deviceName.ifBlank { null },
                appVersion = env.appVersion.ifBlank { null },
                osVersion = env.osVersion.ifBlank { null },
                notificationsEnabled = notificationsEnabled,
                exactAlarmAvailable = exactAlarmAvailable,
            ),
        )

        val dto = when (apiResult) {
            is AppResult.Success -> apiResult.data
            is AppResult.Failure -> when (apiResult.error) {
                AppError.DeviceRevokedOrInvalid -> {
                    markRevokedUnderFence(
                        userId = userId,
                        deviceId = existing.deviceId,
                        expectedEpoch = expectedEpoch,
                        expectedGeneration = expectedGeneration,
                    )
                    return apiResult
                }
                AppError.DeviceSessionBindingRequired -> {
                    // P1-1: NEVER fall back to action = "register" with a rotated token when an
                    // existing deviceId is present; register_device_v2_tx matches by fcm_token and
                    // would insert a duplicate non-primary device row stranding the legacy primary.
                    updateSessionStatusUnderFence(
                        userId = userId,
                        expectedEpoch = expectedEpoch,
                        expectedGeneration = expectedGeneration,
                        status = DeviceSessionStatus.SessionBindingRequired(
                            ownerUserId = userId,
                            deviceId = existing.deviceId,
                        ),
                    )
                    return AppResult.Failure(AppError.DeviceSessionBindingRequired)
                }
                else -> return apiResult
            }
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

        return persistIdentityUnderFence(
            userId = userId,
            expectedEpoch = expectedEpoch,
            expectedGeneration = expectedGeneration,
            identity = identity,
            resetBindingAttempt = false,
        )
    }

    private suspend fun registerWithTokenLocked(
        userId: String,
        expectedEpoch: Long,
        expectedGeneration: Long,
        token: String,
        env: DeviceEnvironment,
        notificationsEnabled: Boolean,
        exactAlarmAvailable: Boolean,
        fallbackDeviceIdForRevoked: String?,
        resetBindingAttemptOnSuccess: Boolean,
    ): AppResult<StoredDeviceIdentity> {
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
            is AppResult.Failure -> {
                if (apiResult.error == AppError.DeviceRevokedOrInvalid && !fallbackDeviceIdForRevoked.isNullOrBlank()) {
                    markRevokedUnderFence(
                        userId = userId,
                        deviceId = fallbackDeviceIdForRevoked,
                        expectedEpoch = expectedEpoch,
                        expectedGeneration = expectedGeneration,
                    )
                }
                return apiResult
            }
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

        return persistIdentityUnderFence(
            userId = userId,
            expectedEpoch = expectedEpoch,
            expectedGeneration = expectedGeneration,
            identity = identity,
            resetBindingAttempt = resetBindingAttemptOnSuccess,
        )
    }

    private suspend fun persistIdentityUnderFence(
        userId: String,
        expectedEpoch: Long,
        expectedGeneration: Long,
        identity: StoredDeviceIdentity,
        resetBindingAttempt: Boolean,
    ): AppResult<StoredDeviceIdentity> {
        // Atomic post-network fence + persistence: serialized with AccountTransitionBarrier
        // cleanup stages (lock order: registrationMutex -> cleanupPersistenceLock).
        // Never writes stale account data after cleanup completes and never clears a newer account.
        val persisted = accountTransitionBarrier.withCleanAccountFence(
            expectedUserId = userId,
            expectedGeneration = expectedGeneration,
        ) {
            if (sessionEpoch.get() != expectedEpoch ||
                authRepository.currentUserIdOrNull()?.trim()?.equals(userId, ignoreCase = true) != true
            ) {
                return@withCleanAccountFence null
            }
            if (deviceIdentityStore.saveIdentity(identity)) {
                coldStartCompletedForUser = userId
                if (resetBindingAttempt) {
                    lastSessionBindingAttemptKey = null
                }
                _deviceSessionStatus.value = DeviceSessionStatus.Active(
                    ownerUserId = userId,
                    deviceId = identity.deviceId,
                    isPrimaryAlarmDevice = identity.isPrimaryAlarmDevice,
                )
                true
            } else {
                false
            }
        }

        return when (persisted) {
            null -> AppResult.Failure(AppError.Unauthorized)
            false -> AppResult.Failure(
                AppError.Unknown("Unable to save device registration state."),
            )
            true -> AppResult.Success(identity)
        }
    }

    private suspend fun markRevokedUnderFence(
        userId: String,
        deviceId: String,
        expectedEpoch: Long,
        expectedGeneration: Long,
    ) {
        accountTransitionBarrier.withCleanAccountFence(
            expectedUserId = userId,
            expectedGeneration = expectedGeneration,
        ) {
            if (sessionEpoch.get() != expectedEpoch ||
                authRepository.currentUserIdOrNull()?.trim()?.equals(userId, ignoreCase = true) != true
            ) {
                return@withCleanAccountFence null
            }
            deviceIdentityStore.markRevoked(
                ownerUserId = userId,
                revokedDeviceId = deviceId,
                revokedAtEpochMs = clock.millis(),
            )
            if (coldStartCompletedForUser?.equals(userId, ignoreCase = true) == true) {
                coldStartCompletedForUser = null
            }
            _deviceSessionStatus.value = DeviceSessionStatus.RevokedReauthRequired(
                ownerUserId = userId,
                revokedDeviceId = deviceId,
            )
            true
        }
    }

    private suspend fun updateSessionStatusUnderFence(
        userId: String,
        expectedEpoch: Long,
        expectedGeneration: Long,
        status: DeviceSessionStatus,
    ): Boolean = accountTransitionBarrier.withCleanAccountFence(
        expectedUserId = userId,
        expectedGeneration = expectedGeneration,
    ) {
        if (sessionEpoch.get() != expectedEpoch ||
            authRepository.currentUserIdOrNull()?.trim()?.equals(userId, ignoreCase = true) != true
        ) {
            return@withCleanAccountFence false
        }
        _deviceSessionStatus.value = status
        true
    } == true

    private fun isTransientBindingError(error: AppError): Boolean =
        error == AppError.NetworkUnavailable ||
            error == AppError.Timeout ||
            error == AppError.RateLimited ||
            error is AppError.Unknown

    private fun isPreNetworkFenceValid(
        userId: String,
        expectedEpoch: Long,
        expectedGeneration: Long,
    ): Boolean {
        if (accountTransitionBarrier.isCleanupPending()) return false
        val preLastActive = accountTransitionBarrier.lastActiveUserId()?.trim()
        return sessionEpoch.get() == expectedEpoch &&
            accountTransitionBarrier.currentTransitionGeneration() == expectedGeneration &&
            authRepository.currentUserIdOrNull()?.trim()?.equals(userId, ignoreCase = true) == true &&
            (preLastActive == null || preLastActive.equals(userId, ignoreCase = true))
    }

    private suspend fun fetchTokenOrError(overrideFcmToken: String?): String? =
        try {
            (overrideFcmToken ?: fcmTokenProvider.getToken()).trim()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }
}
