package com.uplift.app.domain.model

/**
 * Comparable `(generation_epoch, generation)` pair used for all durable sender-refresh
 * ordering, pending checks, and completion acknowledgements.
 */
data class SenderRefreshGeneration(
    val epoch: Long,
    val generation: Long,
) : Comparable<SenderRefreshGeneration> {
    override fun compareTo(other: SenderRefreshGeneration): Int {
        val epochCmp = epoch.compareTo(other.epoch)
        return if (epochCmp != 0) epochCmp else generation.compareTo(other.generation)
    }
}

/**
 * Domain view of `sender_refresh_state`.
 */
data class SenderRefreshLedgerState(
    val ownerUserId: String,
    val generationEpoch: Long,
    val requestedGeneration: Long,
    val completedGeneration: Long,
    val lastBaseXmin: String?,
    val lastP1EndXmax: String?,
    val lastWindowUpperXid: String?,
    val lastCompletedAtEpochMs: Long?,
    val updatedAtEpochMs: Long,
) {
    val requestedPair: SenderRefreshGeneration
        get() = SenderRefreshGeneration(generationEpoch, requestedGeneration)

    val completedPair: SenderRefreshGeneration
        get() = SenderRefreshGeneration(generationEpoch, completedGeneration)

    val isPending: Boolean
        get() = requestedPair > completedPair
}

/**
 * Sender-safe domain model of a remote alarm sent by the authenticated user.
 * Contains zero recipient-private or device-private fields.
 */
data class SentRemoteAlarm(
    val ownerUserId: String,
    val alarmId: String,
    val recipientUserId: String,
    val circleId: String?,
    val scheduledAtIso: String,
    val scheduledAtEpochMs: Long,
    val timezoneId: String,
    val label: String?,
    val confirmationMethod: String,
    val status: String,
    val stateVersion: Long,
    val requestExpiresAtIso: String?,
    val deviceScheduledAtIso: String?,
    val followUpEnabled: Boolean,
    val followUpDelayMinutes: Int?,
    val triggeredAtIso: String?,
    val stoppedAtIso: String?,
    val confirmedAtIso: String?,
    val cancellationRequestedAtIso: String?,
    val cancelledAtIso: String?,
    val createdAtIso: String,
    val createdAtEpochMs: Long,
    val updatedAtIso: String,
    val lastChangeXid: String,
    val syncedAtEpochMs: Long,
)
