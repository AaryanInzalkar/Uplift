package com.uplift.app.core.notifications

import com.uplift.app.core.security.AccountTransitionBarrier
import com.uplift.app.data.remote.api.RemoteApiValidators
import com.uplift.app.domain.model.AppResult
import com.uplift.app.domain.repository.AuthRepository
import com.uplift.app.platform.alarm.remote.SenderAlarmRefreshCoordinator
import com.uplift.app.platform.alarm.remote.SenderAlarmRefreshScheduler
import kotlinx.coroutines.CancellationException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Production Stage 6 Subphase 3.D.2 [FcmDataIngressPort] implementation handling
 * `ALARM_STATUS_UPDATED` sender refresh hints ONLY.
 *
 * Contract & security invariants:
 * - On `ALARM_STATUS_UPDATED`, `payload.recipientUserId` identifies the target FCM
 *   device owner (the sender user UUID per `supabase/functions/_shared/fcm.ts`), NOT
 *   the alarm's recipient.
 * - Strictly local-only: performs NO direct HTTP, Supabase, AlarmManager, or snapshot
 *   fetching calls inside the bounded 2-second Firebase callback.
 * - Enforces strict sequence: validate active account & barrier ->
 *   `senderAlarmRefreshCoordinator.requestRefresh(owner)` ->
 *   `senderAlarmRefreshScheduler.enqueuePendingRefresh(owner)`.
 * - Never enqueues work unless `requestRefresh(owner)` durably succeeds. If enqueue
 *   fails after the Room generation commits, the pending generation remains preserved
 *   for subsequent recovery (e.g., Gate 3 foreground resume); background delivery is
 *   NOT guaranteed when enqueue fails.
 * - Propagates [CancellationException] unswallowed; captures ordinary [Exception]s so
 *   the Firebase callback service never crashes.
 * - Recipient-side message types (`ALARM_SCHEDULE_REQUESTED`, `ALARM_CANCEL_REQUESTED`,
 *   `ALARM_MIGRATION_RELEASE`) remain explicit no-ops until Subphase 3.D.3.
 */
@Singleton
class Stage6FcmDataIngressPort @Inject constructor(
    private val senderAlarmRefreshCoordinator: SenderAlarmRefreshCoordinator,
    private val senderAlarmRefreshScheduler: SenderAlarmRefreshScheduler,
    private val accountTransitionBarrier: AccountTransitionBarrier,
    private val authRepository: AuthRepository,
) : FcmDataIngressPort {

    override suspend fun onValidAlarmPayload(payload: FcmAlarmPayload) {
        when (payload) {
            is FcmAlarmPayload.StatusUpdated -> handleStatusUpdated(payload)
            is FcmAlarmPayload.ScheduleRequested,
            is FcmAlarmPayload.CancelRequested,
            is FcmAlarmPayload.MigrationRelease,
            -> Unit
        }
    }

    private suspend fun handleStatusUpdated(payload: FcmAlarmPayload.StatusUpdated) {
        if (!RemoteApiValidators.isValidUuid(payload.recipientUserId)) return
        val owner = payload.recipientUserId.trim().lowercase()
        if (!isActiveOwnerFenceIntact(owner)) return

        val refreshResult = try {
            senderAlarmRefreshCoordinator.requestRefresh(owner)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            return
        }
        if (refreshResult !is AppResult.Success) return

        // Re-check cleanup barrier before scheduling so a concurrent logout/switch does not enqueue.
        if (accountTransitionBarrier.isCleanupPending()) return

        try {
            senderAlarmRefreshScheduler.enqueuePendingRefresh(owner)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            // Preserve the committed Room pending generation for future recovery; do not crash FCM service.
        }
    }

    private fun isActiveOwnerFenceIntact(normalizedOwner: String): Boolean {
        if (accountTransitionBarrier.isCleanupPending()) return false
        val authUser = authRepository.currentUserIdOrNull()?.trim() ?: return false
        if (!authUser.equals(normalizedOwner, ignoreCase = true)) return false
        val activeUser = accountTransitionBarrier.lastActiveUserId()?.trim() ?: return false
        return activeUser.equals(normalizedOwner, ignoreCase = true)
    }
}
