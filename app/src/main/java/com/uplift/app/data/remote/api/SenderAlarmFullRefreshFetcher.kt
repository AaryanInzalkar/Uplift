package com.uplift.app.data.remote.api

import com.uplift.app.data.local.db.entity.CachedSentRemoteAlarmEntity
import com.uplift.app.data.remote.dto.ListSenderAlarmsPageModeWire
import com.uplift.app.data.remote.dto.ListSenderAlarmsPageRequestDto
import com.uplift.app.data.remote.dto.SenderRemoteAlarmPageItemDto
import com.uplift.app.domain.model.AppError
import com.uplift.app.domain.model.AppResult
import java.time.Instant
import java.time.OffsetDateTime
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Normalized canonical representation of all 22 sender-safe fields of a remote alarm.
 *
 * Used identically by [SenderAlarmFullRefreshFetcher] and `SenderAlarmRepositoryImpl`
 * so both layers enforce the exact same revision ordering and equal-revision equality contract.
 */
internal data class CanonicalSenderAlarmRow(
    val ownerUserId: String,
    val alarmId: String,
    val recipientUserId: String,
    val circleId: String?,
    val scheduledAt: Instant,
    val timezoneId: String,
    val label: String?,
    val confirmationMethod: String,
    val status: String,
    val stateVersion: Long,
    val requestExpiresAt: Instant?,
    val deviceScheduledAt: Instant?,
    val followUpEnabled: Boolean,
    val followUpDelayMinutes: Int?,
    val triggeredAt: Instant?,
    val stoppedAt: Instant?,
    val confirmedAt: Instant?,
    val cancellationRequestedAt: Instant?,
    val cancelledAt: Instant?,
    val createdAt: Instant,
    val updatedAt: Instant,
    val lastChangeXid: ULong,
)

internal sealed interface CanonicalParseResult {
    data class Ok(val row: CanonicalSenderAlarmRow) : CanonicalParseResult
    data class Invalid(val reason: String) : CanonicalParseResult
}

internal sealed interface RevisionMergeDecision {
    data object KeepExisting : RevisionMergeDecision
    data object ReplaceWithIncoming : RevisionMergeDecision
    data class Contradiction(val reason: String) : RevisionMergeDecision
}

/**
 * Single canonical validation, normalization, and revision reconciliation contract
 * for sender-owned remote alarms (Stage 6 Subphase 3.D.2 B1-B).
 *
 * Ordering invariant (backed by Migration 008 trigger-enforced monotonic `state_version`):
 * - `stateVersion` is the sole row-revision ordering key.
 * - `lastChangeXid` NEVER determines whether a row is newer or older; it remains part of
 *   equal-revision semantic equality and MVCC Phase 2 window validation.
 * - Equal `stateVersion` requires exact canonical equality across all 22 sender-safe fields;
 *   any disagreement fails closed with [RevisionMergeDecision.Contradiction].
 */
internal object SenderAlarmRevisionContract {

    val KNOWN_REMOTE_ALARM_STATUSES: Set<String> = setOf(
        "pending_device",
        "scheduled",
        "scheduling_failed",
        "cancel_requested",
        "cancelled",
        "triggered",
        "completed",
        "unconfirmed",
        "expired",
        "rejected",
    )

    fun parseIsoInstant(raw: String?): Instant? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        return runCatching { OffsetDateTime.parse(trimmed).toInstant() }.getOrNull()
            ?: runCatching { Instant.parse(trimmed) }.getOrNull()
    }

    /**
     * Parses an optional ISO timestamp:
     * - actual `null` -> valid absent timestamp (`true to null`)
     * - non-null blank or malformed string -> invalid (`false to null`)
     * - non-null valid ISO string -> `true to parsedInstant`
     */
    fun parseOptionalInstant(raw: String?): Pair<Boolean, Instant?> {
        if (raw == null) return true to null
        val parsed = parseIsoInstant(raw) ?: return false to null
        return true to parsed
    }

    /**
     * Null-safe instant equality: two distinct non-null invalid strings never compare equal.
     */
    fun sameOptionalInstant(a: String?, b: String?): Boolean {
        if (a == null && b == null) return true
        if (a == null || b == null) return false
        val ia = parseIsoInstant(a) ?: return false
        val ib = parseIsoInstant(b) ?: return false
        return ia == ib
    }

    fun fromDto(
        item: SenderRemoteAlarmPageItemDto,
        expectedOwnerUserId: String,
    ): CanonicalParseResult {
        if (!RemoteApiValidators.isValidUuid(item.alarmId)) {
            return CanonicalParseResult.Invalid("Invalid alarm_id in sender alarm payload.")
        }
        if (item.role != "sent" ||
            !RemoteApiValidators.isValidUuid(item.requestedByUserId) ||
            !item.requestedByUserId.trim().equals(expectedOwnerUserId.trim(), ignoreCase = true)
        ) {
            return CanonicalParseResult.Invalid("Received alarm not owned by expected sender.")
        }
        if (!RemoteApiValidators.isValidUuid(item.recipientUserId)) {
            return CanonicalParseResult.Invalid("Invalid recipient_user_id in sender alarm payload.")
        }
        if (item.circleId != null && !RemoteApiValidators.isValidUuid(item.circleId)) {
            return CanonicalParseResult.Invalid("Invalid circle_id in sender alarm payload.")
        }
        if (item.status !in KNOWN_REMOTE_ALARM_STATUSES) {
            return CanonicalParseResult.Invalid("Unknown remote alarm status: ${item.status}")
        }
        val timezoneId = item.timezoneId.trim()
        if (timezoneId.isEmpty()) {
            return CanonicalParseResult.Invalid("Blank timezone_id in sender alarm payload.")
        }
        val confirmationMethod = item.confirmationMethod.trim()
        if (confirmationMethod.isEmpty()) {
            return CanonicalParseResult.Invalid("Blank confirmation_method in sender alarm payload.")
        }
        if (item.stateVersion < 1L) {
            return CanonicalParseResult.Invalid("Invalid state_version in sender alarm payload.")
        }

        val scheduledAt = parseIsoInstant(item.scheduledAt)
            ?: return CanonicalParseResult.Invalid("Invalid scheduled_at timestamp.")
        val createdAt = parseIsoInstant(item.createdAt)
            ?: return CanonicalParseResult.Invalid("Invalid created_at timestamp.")
        val updatedAt = parseIsoInstant(item.updatedAt)
            ?: return CanonicalParseResult.Invalid("Invalid updated_at timestamp.")

        val (reqExpOk, requestExpiresAt) = parseOptionalInstant(item.requestExpiresAt)
        if (!reqExpOk) return CanonicalParseResult.Invalid("Invalid optional request_expires_at timestamp.")
        val (devSchedOk, deviceScheduledAt) = parseOptionalInstant(item.deviceScheduledAt)
        if (!devSchedOk) return CanonicalParseResult.Invalid("Invalid optional device_scheduled_at timestamp.")
        val (trigOk, triggeredAt) = parseOptionalInstant(item.triggeredAt)
        if (!trigOk) return CanonicalParseResult.Invalid("Invalid optional triggered_at timestamp.")
        val (stopOk, stoppedAt) = parseOptionalInstant(item.stoppedAt)
        if (!stopOk) return CanonicalParseResult.Invalid("Invalid optional stopped_at timestamp.")
        val (confOk, confirmedAt) = parseOptionalInstant(item.confirmedAt)
        if (!confOk) return CanonicalParseResult.Invalid("Invalid optional confirmed_at timestamp.")
        val (cancelReqOk, cancellationRequestedAt) = parseOptionalInstant(item.cancellationRequestedAt)
        if (!cancelReqOk) return CanonicalParseResult.Invalid("Invalid optional cancellation_requested_at timestamp.")
        val (cancelledOk, cancelledAt) = parseOptionalInstant(item.cancelledAt)
        if (!cancelledOk) return CanonicalParseResult.Invalid("Invalid optional cancelled_at timestamp.")

        val lastChangeXid = RemoteAlarmApiImpl.parseUnsigned64(item.lastChangeXid)
            ?: return CanonicalParseResult.Invalid("Invalid unsigned 64-bit last_change_xid.")

        return CanonicalParseResult.Ok(
            CanonicalSenderAlarmRow(
                ownerUserId = item.requestedByUserId.trim().lowercase(),
                alarmId = item.alarmId.trim().lowercase(),
                recipientUserId = item.recipientUserId.trim().lowercase(),
                circleId = item.circleId?.trim()?.lowercase(),
                scheduledAt = scheduledAt,
                timezoneId = timezoneId,
                label = item.label,
                confirmationMethod = confirmationMethod,
                status = item.status,
                stateVersion = item.stateVersion,
                requestExpiresAt = requestExpiresAt,
                deviceScheduledAt = deviceScheduledAt,
                followUpEnabled = item.followUpEnabled,
                followUpDelayMinutes = item.followUpDelayMinutes,
                triggeredAt = triggeredAt,
                stoppedAt = stoppedAt,
                confirmedAt = confirmedAt,
                cancellationRequestedAt = cancellationRequestedAt,
                cancelledAt = cancelledAt,
                createdAt = createdAt,
                updatedAt = updatedAt,
                lastChangeXid = lastChangeXid,
            ),
        )
    }

    fun fromCachedEntity(entity: CachedSentRemoteAlarmEntity): CanonicalParseResult {
        if (!RemoteApiValidators.isValidUuid(entity.ownerUserId) ||
            !RemoteApiValidators.isValidUuid(entity.alarmId) ||
            !RemoteApiValidators.isValidUuid(entity.recipientUserId) ||
            (entity.circleId != null && !RemoteApiValidators.isValidUuid(entity.circleId))
        ) {
            return CanonicalParseResult.Invalid("Corrupt cached UUID for alarm ${entity.alarmId}.")
        }
        if (entity.status !in KNOWN_REMOTE_ALARM_STATUSES) {
            return CanonicalParseResult.Invalid("Corrupt cached status for alarm ${entity.alarmId}.")
        }
        val timezoneId = entity.timezoneId.trim()
        if (timezoneId.isEmpty()) {
            return CanonicalParseResult.Invalid("Corrupt cached blank timezone_id for alarm ${entity.alarmId}.")
        }
        val confirmationMethod = entity.confirmationMethod.trim()
        if (confirmationMethod.isEmpty()) {
            return CanonicalParseResult.Invalid("Corrupt cached blank confirmation_method for alarm ${entity.alarmId}.")
        }
        if (entity.stateVersion < 1L) {
            return CanonicalParseResult.Invalid("Corrupt cached state_version for alarm ${entity.alarmId}.")
        }

        val scheduledAt = parseIsoInstant(entity.scheduledAtIso)
            ?: return CanonicalParseResult.Invalid("Corrupt cached scheduled_at for alarm ${entity.alarmId}.")
        val createdAt = parseIsoInstant(entity.createdAtIso)
            ?: return CanonicalParseResult.Invalid("Corrupt cached created_at for alarm ${entity.alarmId}.")
        val updatedAt = parseIsoInstant(entity.updatedAtIso)
            ?: return CanonicalParseResult.Invalid("Corrupt cached updated_at for alarm ${entity.alarmId}.")

        val (reqExpOk, requestExpiresAt) = parseOptionalInstant(entity.requestExpiresAtIso)
        if (!reqExpOk) return CanonicalParseResult.Invalid("Corrupt cached request_expires_at for alarm ${entity.alarmId}.")
        val (devSchedOk, deviceScheduledAt) = parseOptionalInstant(entity.deviceScheduledAtIso)
        if (!devSchedOk) return CanonicalParseResult.Invalid("Corrupt cached device_scheduled_at for alarm ${entity.alarmId}.")
        val (trigOk, triggeredAt) = parseOptionalInstant(entity.triggeredAtIso)
        if (!trigOk) return CanonicalParseResult.Invalid("Corrupt cached triggered_at for alarm ${entity.alarmId}.")
        val (stopOk, stoppedAt) = parseOptionalInstant(entity.stoppedAtIso)
        if (!stopOk) return CanonicalParseResult.Invalid("Corrupt cached stopped_at for alarm ${entity.alarmId}.")
        val (confOk, confirmedAt) = parseOptionalInstant(entity.confirmedAtIso)
        if (!confOk) return CanonicalParseResult.Invalid("Corrupt cached confirmed_at for alarm ${entity.alarmId}.")
        val (cancelReqOk, cancellationRequestedAt) = parseOptionalInstant(entity.cancellationRequestedAtIso)
        if (!cancelReqOk) return CanonicalParseResult.Invalid("Corrupt cached cancellation_requested_at for alarm ${entity.alarmId}.")
        val (cancelledOk, cancelledAt) = parseOptionalInstant(entity.cancelledAtIso)
        if (!cancelledOk) return CanonicalParseResult.Invalid("Corrupt cached cancelled_at for alarm ${entity.alarmId}.")

        val lastChangeXid = RemoteAlarmApiImpl.parseUnsigned64(entity.lastChangeXid)
            ?: return CanonicalParseResult.Invalid("Corrupt cached last_change_xid for alarm ${entity.alarmId}.")

        return CanonicalParseResult.Ok(
            CanonicalSenderAlarmRow(
                ownerUserId = entity.ownerUserId.trim().lowercase(),
                alarmId = entity.alarmId.trim().lowercase(),
                recipientUserId = entity.recipientUserId.trim().lowercase(),
                circleId = entity.circleId?.trim()?.lowercase(),
                scheduledAt = scheduledAt,
                timezoneId = timezoneId,
                label = entity.label,
                confirmationMethod = confirmationMethod,
                status = entity.status,
                stateVersion = entity.stateVersion,
                requestExpiresAt = requestExpiresAt,
                deviceScheduledAt = deviceScheduledAt,
                followUpEnabled = entity.followUpEnabled,
                followUpDelayMinutes = entity.followUpDelayMinutes,
                triggeredAt = triggeredAt,
                stoppedAt = stoppedAt,
                confirmedAt = confirmedAt,
                cancellationRequestedAt = cancellationRequestedAt,
                cancelledAt = cancelledAt,
                createdAt = createdAt,
                updatedAt = updatedAt,
                lastChangeXid = lastChangeXid,
            ),
        )
    }

    fun decide(
        existing: CanonicalSenderAlarmRow,
        incoming: CanonicalSenderAlarmRow,
    ): RevisionMergeDecision {
        if (existing.alarmId != incoming.alarmId) {
            return RevisionMergeDecision.Contradiction(
                "Alarm ID mismatch during reconciliation: existing=${existing.alarmId}, incoming=${incoming.alarmId}.",
            )
        }
        if (existing.ownerUserId != incoming.ownerUserId ||
            existing.recipientUserId != incoming.recipientUserId ||
            existing.createdAt != incoming.createdAt
        ) {
            return RevisionMergeDecision.Contradiction(
                "Contradictory immutable fields for alarm ${incoming.alarmId}.",
            )
        }
        return when {
            incoming.stateVersion > existing.stateVersion -> RevisionMergeDecision.ReplaceWithIncoming
            incoming.stateVersion < existing.stateVersion -> RevisionMergeDecision.KeepExisting
            existing == incoming -> RevisionMergeDecision.KeepExisting
            else -> RevisionMergeDecision.Contradiction(
                "Contradictory fields for equal state_version ${incoming.stateVersion} on alarm ${incoming.alarmId}.",
            )
        }
    }
}

/**
 * Complete, consistent sender-alarm snapshot produced only when BOTH Phase 1 (`base`)
 * and Phase 2 (frozen `window`) terminate cleanly with `has_more = false`.
 */
data class CompleteSenderAlarmSnapshot(
    val senderUserId: String,
    val baseXmin: String,
    val p1EndXmax: String,
    val windowUpperXid: String,
    val alarms: List<SenderRemoteAlarmPageItemDto>,
    val basePagesFetched: Int,
    val windowPagesFetched: Int,
)

/**
 * Two-phase authoritative sender pagination orchestrator backed by
 * [RemoteAlarmApi.listSenderAlarmsPage] and Migration 007's `list_sender_remote_alarms_page_tx`.
 *
 * Guarantees:
 * - Always starts cleanly from Phase 1 (`base`) page 1 (stateless, idempotent retries).
 * - Pins `base_xmin` from Phase 1 page 1 and `window_upper_xid` from Phase 2 page 1,
 *   rejecting any snapshot drift on subsequent pages.
 * - Enforces strict descending `(created_at, id)` order in `base` mode, strict ascending
 *   `(last_change_xid, id)` order in `window` mode (64-bit unsigned `ULong`), duplicate
 *   cursor detection, sender-ownership checks, and bounded `maxPagesPerPhase`.
 * - Merges duplicates deterministically via [SenderAlarmRevisionContract] (strictly by
 *   monotonic `state_version`, independent of `last_change_xid`) and fails closed on
 *   contradictory immutable fields or equal-version disagreement.
 * - Returns [AppResult.Success] ONLY after both phases finish completely; any failure
 *   discards all partial results so callers never falsely acknowledge a full refresh.
 */
@Singleton
class SenderAlarmFullRefreshFetcher @Inject constructor(
    private val remoteAlarmApi: RemoteAlarmApi,
) {

    suspend fun fetchCompleteAuthoritativeSnapshot(
        expectedSenderUserId: String,
        pageSize: Int = DEFAULT_PAGE_SIZE,
        maxPagesPerPhase: Int = DEFAULT_MAX_PAGES_PER_PHASE,
    ): AppResult<CompleteSenderAlarmSnapshot> {
        if (!RemoteApiValidators.isValidUuid(expectedSenderUserId)) {
            return AppResult.Failure(AppError.Validation("A valid sender user ID is required."))
        }
        if (pageSize !in 1..RemoteApiValidators.MAX_LIST_LIMIT) {
            return AppResult.Failure(AppError.Validation("Page size must be between 1 and 100."))
        }
        if (maxPagesPerPhase < 1) {
            return AppResult.Failure(AppError.Validation("maxPagesPerPhase must be >= 1."))
        }

        val senderId = expectedSenderUserId.trim().lowercase()
        val alarmsById = LinkedHashMap<String, Pair<SenderRemoteAlarmPageItemDto, CanonicalSenderAlarmRow>>()

        // ------------------------------------------------------------------
        // Phase 1: Base snapshot scan (`created_at DESC, id DESC`)
        // ------------------------------------------------------------------
        var baseCursorCreatedAt: String? = null
        var baseCursorId: String? = null
        var prevBaseKey: BaseCursorKey? = null
        val seenBaseCursors = HashSet<BaseCursorKey>()
        var baseXmin: ULong? = null
        var p1EndXmax: ULong? = null
        var basePages = 0

        while (true) {
            if (basePages >= maxPagesPerPhase) {
                return malformed("Base pagination exceeded maximum page cap.")
            }
            val res = remoteAlarmApi.listSenderAlarmsPage(
                ListSenderAlarmsPageRequestDto(
                    mode = ListSenderAlarmsPageModeWire.BASE,
                    limit = pageSize,
                    cursorCreatedAt = baseCursorCreatedAt,
                    cursorId = baseCursorId,
                ),
            )
            val page = when (res) {
                is AppResult.Failure -> return res
                is AppResult.Success -> res.data
            }
            basePages++

            if (page.mode != ListSenderAlarmsPageModeWire.BASE.wireValue) {
                return malformed("Unexpected pagination mode returned during base phase.")
            }
            if (page.alarms.size > pageSize) {
                return malformed("Base page exceeded requested page size.")
            }
            if (page.currentSnapshotXmin != null && RemoteAlarmApiImpl.parseUnsigned64(page.currentSnapshotXmin) == null) {
                return malformed("Invalid current_snapshot_xmin on base page.")
            }
            if (page.windowLowXid != null || page.windowUpperXid != null) {
                return malformed("Window bounds must not be present on base page.")
            }

            if (basePages == 1) {
                baseXmin = RemoteAlarmApiImpl.parseUnsigned64(page.baseXmin)
                    ?: return malformed("Missing or invalid base_xmin on first base page.")
            } else if (page.baseXmin != null) {
                return malformed("base_xmin must only be present on first base page.")
            }
            if (page.hasMore && page.p1EndXmax != null) {
                return malformed("p1_end_xmax must only be present on final base page.")
            }

            var lastRowKey: BaseCursorKey? = prevBaseKey
            for (item in page.alarms) {
                val canonical = when (val parsed = SenderAlarmRevisionContract.fromDto(item, senderId)) {
                    is CanonicalParseResult.Invalid -> return malformed(parsed.reason)
                    is CanonicalParseResult.Ok -> parsed.row
                }
                val itemKey = BaseCursorKey(canonical.createdAt, canonical.alarmId)
                if (lastRowKey != null && compareBaseKeys(itemKey, lastRowKey) >= 0) {
                    return malformed("Base page ordering is not strictly descending.")
                }
                lastRowKey = itemKey

                val mergeError = mergeItem(alarmsById, item, canonical)
                if (mergeError != null) return mergeError
            }

            if (!page.hasMore) {
                if (page.nextCursor != null) {
                    return malformed("Final base page must not include next_cursor.")
                }
                val endXmax = RemoteAlarmApiImpl.parseUnsigned64(page.p1EndXmax)
                    ?: return malformed("Missing or invalid p1_end_xmax on final base page.")
                if (endXmax < baseXmin!!) {
                    return malformed("p1_end_xmax is less than base_xmin.")
                }
                p1EndXmax = endXmax
                break
            }

            val next = page.nextCursor
                ?: return malformed("Base page indicated has_more=true without next_cursor.")
            if (page.alarms.isEmpty()) {
                return malformed("Base page indicated has_more=true with empty alarms list.")
            }
            if (next.xid != null) {
                return malformed("Window cursor xid must not be present in base mode.")
            }
            if (!RemoteApiValidators.isValidUuid(next.id)) {
                return malformed("Invalid next_cursor.id in base phase.")
            }
            val nextCreatedInstant = SenderAlarmRevisionContract.parseIsoInstant(next.createdAt)
                ?: return malformed("Invalid next_cursor.created_at in base phase.")
            val nextId = next.id.trim().lowercase()
            val nextKey = BaseCursorKey(nextCreatedInstant, nextId)
            if (nextKey != lastRowKey) {
                return malformed("Base next_cursor does not match final row on page.")
            }
            if (prevBaseKey != null && compareBaseKeys(nextKey, prevBaseKey) >= 0) {
                return malformed("Base cursor did not progress strictly downward.")
            }
            if (!seenBaseCursors.add(nextKey)) {
                return malformed("Repeated base cursor detected.")
            }
            prevBaseKey = nextKey
            baseCursorCreatedAt = next.createdAt!!.trim()
            baseCursorId = nextId
        }

        val pinnedBaseXmin = baseXmin ?: return malformed("Missing base_xmin.")
        val pinnedP1EndXmax = p1EndXmax ?: return malformed("Missing p1_end_xmax.")

        // ------------------------------------------------------------------
        // Phase 2: Frozen half-open window scan `[base_xmin, window_upper_xid)`
        // ------------------------------------------------------------------
        var frozenUpperXid: ULong? = null
        var windowCursorXid: String? = null
        var windowCursorId: String? = null
        var prevWindowKey: WindowCursorKey? = null
        val seenWindowCursors = HashSet<WindowCursorKey>()
        var windowPages = 0

        while (true) {
            if (windowPages >= maxPagesPerPhase) {
                return malformed("Window pagination exceeded maximum page cap.")
            }
            val res = remoteAlarmApi.listSenderAlarmsPage(
                ListSenderAlarmsPageRequestDto(
                    mode = ListSenderAlarmsPageModeWire.WINDOW,
                    limit = pageSize,
                    windowLowXid = pinnedBaseXmin.toString(),
                    windowUpperXid = frozenUpperXid?.toString(),
                    cursorXid = windowCursorXid,
                    cursorId = windowCursorId,
                ),
            )
            val page = when (res) {
                is AppResult.Failure -> return res
                is AppResult.Success -> res.data
            }
            windowPages++

            if (page.mode != ListSenderAlarmsPageModeWire.WINDOW.wireValue) {
                return malformed("Unexpected pagination mode returned during window phase.")
            }
            if (page.alarms.size > pageSize) {
                return malformed("Window page exceeded requested page size.")
            }
            if (page.currentSnapshotXmin != null && RemoteAlarmApiImpl.parseUnsigned64(page.currentSnapshotXmin) == null) {
                return malformed("Invalid current_snapshot_xmin on window page.")
            }
            if (page.baseXmin != null || page.p1EndXmax != null) {
                return malformed("Base snapshot bounds must not be present on window page.")
            }

            val respLow = RemoteAlarmApiImpl.parseUnsigned64(page.windowLowXid)
                ?: return malformed("Missing or invalid window_low_xid.")
            val respUpper = RemoteAlarmApiImpl.parseUnsigned64(page.windowUpperXid)
                ?: return malformed("Missing or invalid window_upper_xid.")
            if (respLow != pinnedBaseXmin) {
                return malformed("Snapshot drift: window_low_xid does not match base_xmin.")
            }
            if (frozenUpperXid == null) {
                if (respUpper < pinnedBaseXmin) {
                    return malformed("Invalid window bounds: window_upper_xid < window_low_xid.")
                }
                if (respUpper < pinnedP1EndXmax) {
                    return malformed("Incomplete snapshot coverage: window_upper_xid is less than p1_end_xmax.")
                }
                frozenUpperXid = respUpper
            } else if (respUpper != frozenUpperXid) {
                return malformed("Snapshot drift: window_upper_xid changed mid-pagination.")
            }

            var lastRowKey: WindowCursorKey? = prevWindowKey
            for (item in page.alarms) {
                val canonical = when (val parsed = SenderAlarmRevisionContract.fromDto(item, senderId)) {
                    is CanonicalParseResult.Invalid -> return malformed(parsed.reason)
                    is CanonicalParseResult.Ok -> parsed.row
                }
                val itemXid = canonical.lastChangeXid
                if (itemXid < pinnedBaseXmin || itemXid >= frozenUpperXid) {
                    return malformed("Alarm last_change_xid is outside the frozen window.")
                }
                val itemKey = WindowCursorKey(itemXid, canonical.alarmId)
                if (lastRowKey != null && compareWindowKeys(itemKey, lastRowKey) <= 0) {
                    return malformed("Window page ordering is not strictly ascending.")
                }
                lastRowKey = itemKey

                val mergeError = mergeItem(alarmsById, item, canonical)
                if (mergeError != null) return mergeError
            }

            if (!page.hasMore) {
                if (page.nextCursor != null) {
                    return malformed("Final window page must not include next_cursor.")
                }
                break
            }

            val next = page.nextCursor
                ?: return malformed("Window page indicated has_more=true without next_cursor.")
            if (page.alarms.isEmpty()) {
                return malformed("Window page indicated has_more=true with empty alarms list.")
            }
            if (next.createdAt != null) {
                return malformed("Base cursor created_at must not be present in window mode.")
            }
            if (!RemoteApiValidators.isValidUuid(next.id)) {
                return malformed("Invalid next_cursor.id in window phase.")
            }
            val nextXid = RemoteAlarmApiImpl.parseUnsigned64(next.xid)
                ?: return malformed("Invalid next_cursor.xid in window phase.")
            if (nextXid < pinnedBaseXmin || nextXid >= frozenUpperXid) {
                return malformed("Window cursor XID is outside the frozen window.")
            }
            val nextId = next.id.trim().lowercase()
            val nextKey = WindowCursorKey(nextXid, nextId)
            if (nextKey != lastRowKey) {
                return malformed("Window next_cursor does not match final row on page.")
            }
            if (prevWindowKey != null && compareWindowKeys(nextKey, prevWindowKey) <= 0) {
                return malformed("Window cursor did not progress strictly upward.")
            }
            if (!seenWindowCursors.add(nextKey)) {
                return malformed("Repeated window cursor detected.")
            }
            prevWindowKey = nextKey
            windowCursorXid = nextXid.toString()
            windowCursorId = nextId
        }

        val finalUpperXid = frozenUpperXid ?: return malformed("Missing frozen window_upper_xid.")
        return AppResult.Success(
            CompleteSenderAlarmSnapshot(
                senderUserId = senderId,
                baseXmin = pinnedBaseXmin.toString(),
                p1EndXmax = pinnedP1EndXmax.toString(),
                windowUpperXid = finalUpperXid.toString(),
                alarms = alarmsById.values.map { it.first },
                basePagesFetched = basePages,
                windowPagesFetched = windowPages,
            ),
        )
    }

    /**
     * Delegates duplicate merging across pages to [SenderAlarmRevisionContract] so
     * fetcher and repository enforce identical revision ordering and equal-revision checks.
     */
    private fun mergeItem(
        alarmsById: LinkedHashMap<String, Pair<SenderRemoteAlarmPageItemDto, CanonicalSenderAlarmRow>>,
        incomingDto: SenderRemoteAlarmPageItemDto,
        incomingCanonical: CanonicalSenderAlarmRow,
    ): AppResult.Failure? {
        val key = incomingCanonical.alarmId
        val existing = alarmsById[key]
        if (existing == null) {
            alarmsById[key] = incomingDto to incomingCanonical
            return null
        }

        return when (val decision = SenderAlarmRevisionContract.decide(existing.second, incomingCanonical)) {
            RevisionMergeDecision.ReplaceWithIncoming -> {
                alarmsById[key] = incomingDto to incomingCanonical
                null
            }
            RevisionMergeDecision.KeepExisting -> null
            is RevisionMergeDecision.Contradiction -> malformed(decision.reason)
        }
    }

    private fun compareBaseKeys(a: BaseCursorKey, b: BaseCursorKey): Int {
        val cmp = a.createdAt.compareTo(b.createdAt)
        return if (cmp != 0) cmp else a.alarmId.compareTo(b.alarmId)
    }

    private fun compareWindowKeys(a: WindowCursorKey, b: WindowCursorKey): Int {
        val cmp = a.xid.compareTo(b.xid)
        return if (cmp != 0) cmp else a.alarmId.compareTo(b.alarmId)
    }

    private fun malformed(message: String): AppResult.Failure =
        AppResult.Failure(AppError.Unknown(message))

    private data class BaseCursorKey(val createdAt: Instant, val alarmId: String)
    private data class WindowCursorKey(val xid: ULong, val alarmId: String)

    companion object {
        const val DEFAULT_PAGE_SIZE = 50
        const val DEFAULT_MAX_PAGES_PER_PHASE = 200
    }
}
