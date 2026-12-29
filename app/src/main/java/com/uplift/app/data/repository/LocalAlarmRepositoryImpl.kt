package com.uplift.app.data.repository

import com.uplift.app.core.config.AppConfig
import com.uplift.app.data.local.db.dao.LocalAlarmDao
import com.uplift.app.data.local.db.entity.LocalAlarmEntity
import com.uplift.app.data.local.preferences.AlarmPreferencesStore
import com.uplift.app.domain.alarm.AlarmStateMachine
import com.uplift.app.domain.alarm.AlarmTriggerCalculator
import com.uplift.app.domain.alarm.AlarmValidationResult
import com.uplift.app.domain.alarm.AlarmValidators
import com.uplift.app.domain.model.AlarmCapabilityStatus
import com.uplift.app.domain.model.AlarmInstanceKind
import com.uplift.app.domain.model.AlarmOccurrenceInstance
import com.uplift.app.domain.model.AlarmPreferences
import com.uplift.app.domain.model.AlarmRepeatMask
import com.uplift.app.domain.model.AlarmStatus
import com.uplift.app.domain.model.AlarmType
import com.uplift.app.domain.model.AppError
import com.uplift.app.domain.model.AppResult
import com.uplift.app.domain.model.LocalAlarm
import com.uplift.app.domain.model.SaveLocalAlarmDraft
import com.uplift.app.domain.model.SchedulingPrecision
import com.uplift.app.domain.repository.AuthRepository
import com.uplift.app.domain.repository.LocalAlarmRepository
import com.uplift.app.platform.alarm.AlarmPermissionChecker
import com.uplift.app.platform.alarm.AlarmScheduler
import com.uplift.app.platform.alarm.AlarmTriggerCoordinator
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import java.time.Clock
import java.time.ZoneId
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class LocalAlarmRepositoryImpl @Inject constructor(
    private val dao: LocalAlarmDao,
    private val authRepository: AuthRepository,
    private val scheduler: AlarmScheduler,
    private val permissionChecker: AlarmPermissionChecker,
    private val preferencesStore: AlarmPreferencesStore,
    private val coordinator: AlarmTriggerCoordinator,
    private val clock: Clock,
    private val appConfig: AppConfig,
) : LocalAlarmRepository {

    override fun observeAlarms(ownerUserId: String): Flow<List<LocalAlarm>> =
        dao.observeAlarms(ownerUserId).map { list -> list.map(LocalAlarmEntity::toDomain) }

    override fun observeNextUpcomingAlarm(ownerUserId: String): Flow<LocalAlarm?> =
        dao.observeNextUpcomingAlarm(ownerUserId).map { it?.toDomain() }

    override fun observeAlarm(alarmId: String): Flow<LocalAlarm?> =
        dao.observeAlarm(alarmId).map { it?.toDomain() }

    override fun observeLatestInstance(alarmId: String): Flow<AlarmOccurrenceInstance?> =
        dao.observeLatestInstance(alarmId).map { it?.toDomain() }

    override fun observeInstances(alarmId: String): Flow<List<AlarmOccurrenceInstance>> =
        dao.observeInstances(alarmId).map { list -> list.map { it.toDomain() } }

    override fun observeActiveRingingInstance(ownerUserId: String): Flow<AlarmOccurrenceInstance?> =
        dao.observeActiveRingingInstance(ownerUserId).map { it?.toDomain() }

    override fun observeOpenConfirmationInstance(ownerUserId: String): Flow<AlarmOccurrenceInstance?> =
        dao.observeOpenConfirmationInstance(ownerUserId, clock.instant().toEpochMilli())
            .map { it?.toDomain() }

    override fun observePreferences(): Flow<AlarmPreferences> = preferencesStore.preferences

    override suspend fun getAlarm(alarmId: String): LocalAlarm? =
        dao.getAlarm(alarmId)?.toDomain()

    override suspend fun getInstance(instanceId: String): AlarmOccurrenceInstance? =
        dao.getInstance(instanceId)?.toDomain()

    override suspend fun saveAlarm(draft: SaveLocalAlarmDraft): AppResult<LocalAlarm> {
        val userId = authRepository.currentUserIdOrNull()
            ?: return AppResult.Failure(AppError.Unauthorized)
        val nowInstant = clock.instant()
        val nowMs = nowInstant.toEpochMilli()
        val zoneId = draft.timezoneId?.let { runCatching { ZoneId.of(it) }.getOrNull() }
            ?: ZoneId.systemDefault()

        val existingEntity = draft.id?.let { dao.getAlarm(it) }
        if (draft.id != null && (existingEntity == null || existingEntity.ownerUserId != userId)) {
            return AppResult.Failure(AppError.AlarmNotFound)
        }
        if (existingEntity?.alarmType == AlarmType.REMOTE.name) {
            return AppResult.Failure(AppError.InvalidStateTransition)
        }

        val count = dao.countAlarmsForUser(userId)
        val validation = AlarmValidators.validateDraft(
            draft = draft,
            existingAlarmCount = count,
            zoneId = zoneId,
            now = nowInstant,
            config = appConfig,
        )
        if (validation is AlarmValidationResult.Invalid) {
            return AppResult.Failure(AppError.Validation(validation.message))
        }

        val effectiveDateIso = if (AlarmRepeatMask.isRecurring(draft.repeatDaysMask)) {
            null
        } else {
            draft.scheduledDateIso ?: AlarmTriggerCalculator.inferDefaultOneShotDateIso(
                hour = draft.hour,
                minute = draft.minute,
                zoneId = zoneId,
                now = nowInstant,
            )
        }

        val nextTriggerMs = AlarmTriggerCalculator.calculateNextTriggerEpochMs(
            hour = draft.hour,
            minute = draft.minute,
            scheduledDateIso = effectiveDateIso,
            repeatDaysMask = draft.repeatDaysMask,
            zoneId = zoneId,
            now = nowInstant,
        ) ?: return AppResult.Failure(AppError.Validation("Choose a time in the future."))

        val exactAllowed = permissionChecker.canScheduleExactAlarms()
        if (!exactAllowed && !draft.allowApproximateFallback) {
            return AppResult.Failure(AppError.ExactAlarmPermissionRequired)
        }

        val alarmId = existingEntity?.id ?: UUID.randomUUID().toString()
        val requestCode = existingEntity?.alarmRequestCode ?: dao.nextRequestCode()

        // Cancel prior primary schedule before replacing if editing.
        if (existingEntity != null) {
            scheduler.cancelPrimary(requestCode)
        }

        val precision = scheduler.scheduleAlarmTrigger(
            alarmId = alarmId,
            alarmRequestCode = requestCode,
            kind = AlarmInstanceKind.PRIMARY,
            triggerAtEpochMs = nextTriggerMs,
            allowApproximateFallback = draft.allowApproximateFallback,
        )
        if (precision == SchedulingPrecision.UNSCHEDULED) {
            return AppResult.Failure(AppError.AlarmSchedulingFailed)
        }

        val saved = LocalAlarm(
            id = alarmId,
            ownerUserId = userId,
            alarmRequestCode = requestCode,
            label = draft.label?.trim()?.takeIf { it.isNotEmpty() },
            hour = draft.hour,
            minute = draft.minute,
            scheduledDateIso = effectiveDateIso,
            repeatDaysMask = draft.repeatDaysMask,
            timezoneId = zoneId.id,
            nextTriggerAtEpochMs = nextTriggerMs,
            enabled = true,
            confirmationMethod = draft.confirmationMethod,
            snoozeEnabled = draft.snoozeEnabled,
            snoozeDurationMinutes = draft.snoozeDurationMinutes,
            maxSnoozeCount = draft.maxSnoozeCount,
            followUpEnabled = draft.followUpEnabled,
            followUpDelayMinutes = if (draft.followUpEnabled) {
                draft.followUpDelayMinutes ?: appConfig.defaultFollowUpDelayMinutes
            } else {
                null
            },
            vibrateEnabled = draft.vibrateEnabled,
            schedulingPrecision = precision,
            status = AlarmStatus.SCHEDULED,
            createdAtEpochMs = existingEntity?.createdAtEpochMs ?: nowMs,
            updatedAtEpochMs = nowMs,
        )
        dao.upsertAlarm(LocalAlarmEntity.fromDomain(saved))
        return AppResult.Success(saved)
    }

    override suspend fun setAlarmEnabled(
        alarmId: String,
        enabled: Boolean,
        allowApproximateFallback: Boolean,
    ): AppResult<LocalAlarm> {
        val userId = authRepository.currentUserIdOrNull()
            ?: return AppResult.Failure(AppError.Unauthorized)
        val existing = dao.getAlarm(alarmId)?.toDomain()
            ?: return AppResult.Failure(AppError.AlarmNotFound)
        if (existing.ownerUserId != userId) {
            return AppResult.Failure(AppError.AlarmNotFound)
        }
        if (existing.alarmType == AlarmType.REMOTE) {
            return AppResult.Failure(AppError.InvalidStateTransition)
        }
        val nowInstant = clock.instant()
        val nowMs = nowInstant.toEpochMilli()

        if (!enabled) {
            scheduler.cancelAllForAlarm(existing.alarmRequestCode)
            val updated = existing.copy(
                enabled = false,
                nextTriggerAtEpochMs = null,
                schedulingPrecision = SchedulingPrecision.UNSCHEDULED,
                status = AlarmStatus.DISABLED,
                updatedAtEpochMs = nowMs,
            )
            dao.upsertAlarm(LocalAlarmEntity.fromDomain(updated))
            return AppResult.Success(updated)
        }

        val zoneId = ZoneId.systemDefault()
        val effectiveDateIso = if (existing.isRecurring) {
            null
        } else {
            val existingDateMs = AlarmTriggerCalculator.calculateNextTriggerEpochMs(
                hour = existing.hour,
                minute = existing.minute,
                scheduledDateIso = existing.scheduledDateIso,
                repeatDaysMask = AlarmRepeatMask.NONE,
                zoneId = zoneId,
                now = nowInstant,
            )
            if (existingDateMs != null) {
                existing.scheduledDateIso
            } else {
                AlarmTriggerCalculator.inferDefaultOneShotDateIso(
                    hour = existing.hour,
                    minute = existing.minute,
                    zoneId = zoneId,
                    now = nowInstant,
                )
            }
        }
        val nextTriggerMs = AlarmTriggerCalculator.calculateNextTriggerEpochMs(
            hour = existing.hour,
            minute = existing.minute,
            scheduledDateIso = effectiveDateIso,
            repeatDaysMask = existing.repeatDaysMask,
            zoneId = zoneId,
            now = nowInstant,
        ) ?: return AppResult.Failure(AppError.Validation("Choose a time in the future."))

        val exactAllowed = permissionChecker.canScheduleExactAlarms()
        if (!exactAllowed && !allowApproximateFallback) {
            return AppResult.Failure(AppError.ExactAlarmPermissionRequired)
        }

        val precision = scheduler.scheduleAlarmTrigger(
            alarmId = existing.id,
            alarmRequestCode = existing.alarmRequestCode,
            kind = AlarmInstanceKind.PRIMARY,
            triggerAtEpochMs = nextTriggerMs,
            allowApproximateFallback = allowApproximateFallback,
        )
        if (precision == SchedulingPrecision.UNSCHEDULED) {
            return AppResult.Failure(AppError.AlarmSchedulingFailed)
        }

        val updated = existing.copy(
            enabled = true,
            scheduledDateIso = effectiveDateIso,
            timezoneId = zoneId.id,
            nextTriggerAtEpochMs = nextTriggerMs,
            schedulingPrecision = precision,
            status = AlarmStatus.SCHEDULED,
            updatedAtEpochMs = nowMs,
        )
        dao.upsertAlarm(LocalAlarmEntity.fromDomain(updated))
        return AppResult.Success(updated)
    }

    override suspend fun deleteAlarm(alarmId: String): AppResult<Unit> {
        val userId = authRepository.currentUserIdOrNull()
            ?: return AppResult.Failure(AppError.Unauthorized)
        val existing = dao.getAlarm(alarmId)?.toDomain()
            ?: return AppResult.Failure(AppError.AlarmNotFound)
        if (existing.ownerUserId != userId) {
            return AppResult.Failure(AppError.AlarmNotFound)
        }
        if (existing.alarmType == AlarmType.REMOTE) {
            return AppResult.Failure(AppError.InvalidStateTransition)
        }
        scheduler.cancelAllForAlarm(existing.alarmRequestCode)
        dao.deleteAlarmById(alarmId)
        return AppResult.Success(Unit)
    }

    override suspend fun confirmWakeUp(instanceId: String): AppResult<AlarmOccurrenceInstance> {
        return when (val res = coordinator.handleConfirmWakeUp(instanceId)) {
            is AlarmStateMachine.TransitionResult.Updated -> AppResult.Success(res.instance)
            is AlarmStateMachine.TransitionResult.Rejected ->
                AppResult.Failure(AppError.ConfirmationWindowClosed)
        }
    }

    override suspend fun dismissRingingAlarm(instanceId: String): AppResult<AlarmOccurrenceInstance> {
        val instance = dao.getInstance(instanceId)?.toDomain()
            ?: return AppResult.Failure(AppError.AlarmNotFound)
        val updated = coordinator.handleUserStop(instance.alarmId, instanceId)
            ?: return AppResult.Failure(AppError.AlarmNotFound)
        return AppResult.Success(updated)
    }

    override suspend fun snoozeRingingAlarm(instanceId: String): AppResult<AlarmOccurrenceInstance> {
        val instance = dao.getInstance(instanceId)?.toDomain()
            ?: return AppResult.Failure(AppError.AlarmNotFound)
        val updated = coordinator.handleSnooze(instance.alarmId, instanceId)
            ?: return AppResult.Failure(AppError.Validation("Snooze isn't available for this alarm."))
        return AppResult.Success(updated)
    }

    override suspend fun updatePreferences(preferences: AlarmPreferences) {
        preferencesStore.save(preferences)
    }

    override fun currentCapabilityStatus(): AlarmCapabilityStatus =
        permissionChecker.getCapabilityStatus()

    override suspend fun reconcileAlarms() {
        coordinator.reconcileAllEnabledAlarms()
    }
}
