package com.uplift.app.core.notifications

import com.uplift.app.core.security.AccountTransitionBarrier
import com.uplift.app.core.security.DeviceIdentityStore
import com.uplift.app.data.remote.api.RemoteApiValidators
import com.uplift.app.domain.repository.AuthRepository
import java.time.Clock
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Production [FcmTokenRotationPort] connecting Firebase `onNewToken` callbacks to durable,
 * bounded WorkManager rotation work without performing network I/O inside the callback
 * and without ever persisting raw FCM tokens or token hashes.
 */
@Singleton
class Stage6FcmTokenRotationPort @Inject constructor(
    private val accountTransitionBarrier: AccountTransitionBarrier,
    private val authRepository: AuthRepository,
    private val deviceIdentityStore: DeviceIdentityStore,
    private val scheduler: DeviceTokenRotationScheduler,
    private val clock: Clock,
) : FcmTokenRotationPort {

    override suspend fun onNewFcmToken(newToken: String) {
        if (newToken.trim().isEmpty()) {
            return
        }
        if (accountTransitionBarrier.isCleanupPending()) {
            return
        }
        val authUser = authRepository.currentUserIdOrNull()?.trim()?.takeIf { it.isNotEmpty() }
            ?: return
        if (!RemoteApiValidators.isValidUuid(authUser)) {
            return
        }
        val owner = authUser.lowercase()
        val lastActive = accountTransitionBarrier.lastActiveUserId()?.trim()
        if (lastActive == null || !lastActive.equals(owner, ignoreCase = true)) {
            return
        }
        val expectedGeneration = accountTransitionBarrier.currentTransitionGeneration()

        val marked = accountTransitionBarrier.withCleanAccountFence(
            expectedUserId = owner,
            expectedGeneration = expectedGeneration,
        ) {
            val recheckedUser = authRepository.currentUserIdOrNull()?.trim()
            if (recheckedUser == null || !recheckedUser.equals(owner, ignoreCase = true)) {
                return@withCleanAccountFence false
            }
            if (deviceIdentityStore.getRevokedStateForUser(owner) != null) {
                return@withCleanAccountFence false
            }
            deviceIdentityStore.markPendingPushRotation(owner, clock.millis())
        } ?: false

        if (!marked) {
            return
        }
        if (accountTransitionBarrier.isCleanupPending() ||
            accountTransitionBarrier.currentTransitionGeneration() != expectedGeneration
        ) {
            return
        }
        scheduler.enqueuePendingRotation(owner)
    }
}
