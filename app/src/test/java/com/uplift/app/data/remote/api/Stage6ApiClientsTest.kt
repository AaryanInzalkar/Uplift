package com.uplift.app.data.remote.api

import com.uplift.app.core.network.ApiErrorMapper
import com.uplift.app.core.network.SupabaseClientProvider
import com.uplift.app.core.security.AccountCleanupStage
import com.uplift.app.core.security.AccountTransitionBarrier
import com.uplift.app.core.security.BarrierStateStore
import com.uplift.app.data.remote.dto.CreateRemoteAlarmRequestDto
import com.uplift.app.data.remote.dto.GrantOrUpdateAlarmPermissionRequestDto
import com.uplift.app.data.remote.dto.ListRemoteAlarmsRequestDto
import com.uplift.app.data.remote.dto.ListSenderAlarmsPageModeWire
import com.uplift.app.data.remote.dto.ListSenderAlarmsPageRequestDto
import com.uplift.app.data.remote.dto.ListSenderAlarmsPageResponseDto
import com.uplift.app.data.remote.dto.LogoutRevokeDeviceRequestDto
import com.uplift.app.data.remote.dto.RotateDeviceTokenRequestDto
import com.uplift.app.data.remote.dto.SenderAlarmPageCursorDto
import com.uplift.app.data.remote.dto.SenderRemoteAlarmPageItemDto
import com.uplift.app.data.remote.dto.RegisterDeviceRequestDto
import com.uplift.app.data.remote.dto.RemoteAlarmListRoleWire
import com.uplift.app.data.remote.dto.RemoteAlarmStatusWire
import com.uplift.app.data.remote.dto.RemoteConfirmationMethodWire
import com.uplift.app.data.remote.dto.RemoteLifecycleEventTypeWire
import com.uplift.app.data.remote.dto.ReportLifecycleRequestDto
import com.uplift.app.data.remote.dto.RevokeDeviceRequestDto
import com.uplift.app.data.remote.dto.SchedulingFailureReasonWire
import com.uplift.app.data.remote.dto.UnconfirmedReasonWire
import com.uplift.app.data.remote.dto.UpdateSleepShieldSettingsRequestDto
import com.uplift.app.data.remote.dto.UpsertQuietWindowRequestDto
import com.uplift.app.domain.model.AppError
import com.uplift.app.domain.model.AppResult
import com.uplift.app.domain.repository.AuthRepository
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalSerializationApi::class)
class Stage6ApiClientsTest {

    private val edgeJson = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    private val userId = "11111111-1111-4111-8111-111111111111"
    private val peerId = "22222222-2222-4222-8222-222222222222"
    private val deviceId = "33333333-3333-4333-8333-333333333333"
    private val otherDeviceId = "44444444-4444-4444-8444-444444444444"
    private val alarmId = "55555555-5555-4555-8555-555555555555"
    private val windowId = "66666666-6666-4666-8666-666666666666"
    private val permId = "77777777-7777-4777-8777-777777777777"
    private val eventId = "88888888-8888-4888-8888-888888888888"
    private val ts = "2026-12-26T07:00:00Z"

    private class FakeBarrierStore(
        override var isCleanupInProgress: Boolean = false,
        override var lastActiveUserId: String? = null,
        override var failedStageName: String? = null,
    ) : BarrierStateStore {
        override fun commitState(
            cleanupInProgress: Boolean,
            lastActiveUserId: String?,
            failedStageName: String?,
        ): Boolean {
            isCleanupInProgress = cleanupInProgress
            this.lastActiveUserId = lastActiveUserId
            this.failedStageName = failedStageName
            return true
        }
    }

    private fun barrier(cleanupPending: Boolean = false) = AccountTransitionBarrier(
        stateStore = FakeBarrierStore(isCleanupInProgress = cleanupPending),
        stageRunners = AccountCleanupStage.entries.associateWith { {} },
    )

    @Test
    fun transport_failsClosedWhenUnconfiguredCleanupPendingUnauthenticatedOrOversized() = runTest {
        val unconfiguredProvider = mockk<SupabaseClientProvider> { every { isConfigured } returns false }
        val configuredProvider = mockk<SupabaseClientProvider> { every { isConfigured } returns true }
        val authedRepo = mockk<AuthRepository> { every { currentUserIdOrNull() } returns userId }
        val anonRepo = mockk<AuthRepository> { every { currentUserIdOrNull() } returns null }

        val tUnconfigured = SupabaseEdgeFunctionTransport(unconfiguredProvider, authedRepo, barrier())
        assertEquals(
            AppResult.Failure(AppError.NotConfigured),
            tUnconfigured.postJson("remote-alarms", """{"action":"list"}"""),
        )

        val tCleanup = SupabaseEdgeFunctionTransport(configuredProvider, authedRepo, barrier(cleanupPending = true))
        assertEquals(
            AppResult.Failure(AppError.Unauthorized),
            tCleanup.postJson("remote-alarms", """{"action":"list"}"""),
        )

        val tAnon = SupabaseEdgeFunctionTransport(configuredProvider, anonRepo, barrier())
        assertEquals(
            AppResult.Failure(AppError.Unauthorized),
            tAnon.postJson("remote-alarms", """{"action":"list"}"""),
        )

        val tOversize = SupabaseEdgeFunctionTransport(configuredProvider, authedRepo, barrier())
        val hugePayload = """{"action":"create","label":"${"a".repeat(RemoteApiValidators.MAX_BODY_BYTES)}"}"""
        val oversizedResult = tOversize.postJson("remote-alarms", hugePayload)
        assertTrue(oversizedResult is AppResult.Failure && oversizedResult.error is AppError.Validation)
    }

    @Test
    fun deviceRegistrationApi_emitsDefaultsAndSetsAllowDuringCleanupOnlyOnRevoke() = runTest {
        val transport = FakeEdgeFunctionTransport { call ->
            if (call.jsonBody.contains("\"revoke\"")) {
                AppResult.Success(EdgeFunctionHttpResponse(200, """{"revoked":true,"revoked_count":1}"""))
            } else {
                AppResult.Success(
                    EdgeFunctionHttpResponse(
                        200,
                        """{"device_id":"$deviceId","is_primary_alarm_device":true,"updated_at":"$ts"}""",
                    ),
                )
            }
        }
        val api = DeviceRegistrationApiImpl(transport, edgeJson)

        val regRes = api.registerDevice(
            RegisterDeviceRequestDto(
                fcmToken = "tok_123",
                notificationsEnabled = true,
                exactAlarmAvailable = false,
            ),
        )
        assertTrue(regRes is AppResult.Success)
        val regCall = transport.lastCall()
        assertEquals("register-device", regCall.functionName)
        assertFalse(regCall.viaDeviceRevokeCleanupPath)
        val regJson = regCall.bodyAsJsonObject()
        assertEquals("register", regJson["action"]?.jsonPrimitive?.content)
        assertEquals("android", regJson["platform"]?.jsonPrimitive?.content)
        assertEquals(true, regJson["notifications_enabled"]?.jsonPrimitive?.boolean)
        assertEquals(false, regJson["exact_alarm_available"]?.jsonPrimitive?.boolean)

        val revRes = api.revokeDevice(RevokeDeviceRequestDto(deviceId = deviceId, fcmToken = "tok_123"))
        assertTrue(revRes is AppResult.Success && revRes.data.revokedCount == 1)
        assertTrue(transport.lastCall().viaDeviceRevokeCleanupPath)
    }

    @Test
    fun deviceRegistrationApi_rotateTokenSerializesExactAllowedKeysAndValidatesErrors() = runTest {
        var scripted: AppResult<EdgeFunctionHttpResponse> = AppResult.Success(
            EdgeFunctionHttpResponse(
                200,
                """{"device_id":"$deviceId","is_primary_alarm_device":false,"updated_at":"$ts"}""",
            ),
        )
        val transport = FakeEdgeFunctionTransport { scripted }
        val api = DeviceRegistrationApiImpl(transport, edgeJson)

        val ok = api.rotateDeviceToken(
            RotateDeviceTokenRequestDto(
                deviceId = deviceId.uppercase(),
                fcmToken = "  tok_rotated_123  ",
                deviceName = "Pixel 9",
                appVersion = "1.2.3",
                osVersion = "16",
                notificationsEnabled = true,
                exactAlarmAvailable = false,
            ),
        )
        assertTrue(ok is AppResult.Success && !ok.data.isPrimaryAlarmDevice)
        val call = transport.lastCall()
        assertEquals("register-device", call.functionName)
        assertFalse(call.viaDeviceRevokeCleanupPath)
        val json = call.bodyAsJsonObject()
        assertEquals("rotate_token", json["action"]?.jsonPrimitive?.content)
        assertEquals(deviceId, json["device_id"]?.jsonPrimitive?.content)
        assertEquals("tok_rotated_123", json["fcm_token"]?.jsonPrimitive?.content)
        assertEquals("Pixel 9", json["device_name"]?.jsonPrimitive?.content)
        assertEquals("1.2.3", json["app_version"]?.jsonPrimitive?.content)
        assertEquals("16", json["os_version"]?.jsonPrimitive?.content)
        assertEquals(true, json["notifications_enabled"]?.jsonPrimitive?.boolean)
        assertEquals(false, json["exact_alarm_available"]?.jsonPrimitive?.boolean)
        assertFalse("rotate_token must never send platform", json.containsKey("platform"))
        assertFalse("rotate_token must never send is_primary_alarm_device", json.containsKey("is_primary_alarm_device"))

        // Validation rejects bad action, UUID, or blank token without hitting transport.
        val beforeCalls = transport.calls.size
        assertTrue(api.rotateDeviceToken(RotateDeviceTokenRequestDto(action = "register", deviceId = deviceId, fcmToken = "tok")) is AppResult.Failure)
        assertTrue(api.rotateDeviceToken(RotateDeviceTokenRequestDto(deviceId = "bad-uuid", fcmToken = "tok")) is AppResult.Failure)
        assertTrue(api.rotateDeviceToken(RotateDeviceTokenRequestDto(deviceId = deviceId, fcmToken = "   ")) is AppResult.Failure)
        assertEquals(beforeCalls, transport.calls.size)

        // Error propagation for session binding, revoked, and token collision.
        scripted = AppResult.Failure(AppError.DeviceSessionBindingRequired)
        assertEquals(
            AppResult.Failure(AppError.DeviceSessionBindingRequired),
            api.rotateDeviceToken(RotateDeviceTokenRequestDto(deviceId = deviceId, fcmToken = "tok")),
        )
        scripted = AppResult.Failure(AppError.DeviceRevokedOrInvalid)
        assertEquals(
            AppResult.Failure(AppError.DeviceRevokedOrInvalid),
            api.rotateDeviceToken(RotateDeviceTokenRequestDto(deviceId = deviceId, fcmToken = "tok")),
        )
        scripted = AppResult.Failure(AppError.FcmTokenInUse)
        assertEquals(
            AppResult.Failure(AppError.FcmTokenInUse),
            api.rotateDeviceToken(RotateDeviceTokenRequestDto(deviceId = deviceId, fcmToken = "tok")),
        )
    }

    @Test
    fun deviceRegistrationApi_logoutRevokeUsesCleanupPathAndValidatesInputs() = runTest {
        val transport = FakeEdgeFunctionTransport {
            AppResult.Success(EdgeFunctionHttpResponse(200, """{"revoked":true,"revoked_count":1}"""))
        }
        val api = DeviceRegistrationApiImpl(transport, edgeJson)

        val res = api.logoutRevokeDevice(
            LogoutRevokeDeviceRequestDto(
                deviceId = deviceId.uppercase(),
                fcmToken = "  tok_logout  ",
            ),
        )
        assertTrue(res is AppResult.Success && res.data.revoked && res.data.revokedCount == 1)
        val call = transport.lastCall()
        assertEquals("register-device", call.functionName)
        assertTrue(call.viaDeviceRevokeCleanupPath)
        val json = call.bodyAsJsonObject()
        assertEquals(setOf("action", "device_id", "fcm_token"), json.keys)
        assertEquals("logout_revoke", json["action"]?.jsonPrimitive?.content)
        assertEquals(deviceId, json["device_id"]?.jsonPrimitive?.content)
        assertEquals("tok_logout", json["fcm_token"]?.jsonPrimitive?.content)

        val callsBefore = transport.calls.size
        assertTrue(api.logoutRevokeDevice(LogoutRevokeDeviceRequestDto(action = "revoke", deviceId = deviceId)) is AppResult.Failure)
        assertTrue(api.logoutRevokeDevice(LogoutRevokeDeviceRequestDto(deviceId = null, fcmToken = "   ")) is AppResult.Failure)
        assertTrue(api.logoutRevokeDevice(LogoutRevokeDeviceRequestDto(deviceId = "bad-id")) is AppResult.Failure)
        assertEquals(callsBefore, transport.calls.size)
    }

    @Test
    fun remoteAlarmApi_createOmitsRepeatRuleAndHandles201AndReplayAndTimeline() = runTest {
        val transport = FakeEdgeFunctionTransport { call ->
            val obj = call.bodyAsJsonObject()
            when (obj["action"]?.jsonPrimitive?.content) {
                "create" -> AppResult.Success(
                    EdgeFunctionHttpResponse(
                        201,
                        """{"alarm_id":"$alarmId","status":"pending_device","state_version":1,"scheduled_at":"$ts","request_expires_at":"$ts","created_at":"$ts","replayed":false}""",
                    ),
                )
                "cancel" -> AppResult.Success(
                    EdgeFunctionHttpResponse(
                        200,
                        """{"alarm_id":"$alarmId","status":"cancel_requested","state_version":2,"replayed":true}""",
                    ),
                )
                "list" -> AppResult.Success(
                    EdgeFunctionHttpResponse(
                        200,
                        """{"alarms":[{"alarm_id":"$alarmId","role":"sender","requested_by_user_id":"$userId","recipient_user_id":"$peerId","scheduled_at":"$ts","timezone_id":"UTC","confirmation_method":"maths","status":"scheduled","state_version":2,"follow_up_enabled":false,"created_at":"$ts","updated_at":"$ts"}]}""",
                    ),
                )
                "timeline" -> AppResult.Success(
                    EdgeFunctionHttpResponse(
                        200,
                        """{"alarm_id":"$alarmId","events":[{"id":"$eventId","event_type":"requested","occurrence_key":"alarm","actor_role":"sender","created_at":"$ts","display_reason":null}]}""",
                    ),
                )
                else -> AppResult.Failure(AppError.Unknown())
            }
        }
        val api = RemoteAlarmApiImpl(transport, edgeJson)

        val created = api.createRemoteAlarm(
            CreateRemoteAlarmRequestDto(
                recipientUserId = peerId,
                scheduledAt = ts,
                timezoneId = "UTC",
                label = "Wake up",
            ),
        )
        assertTrue(created is AppResult.Success && created.data.stateVersion == 1L)
        val createJson = transport.lastCall().bodyAsJsonObject()
        assertEquals("create", createJson["action"]?.jsonPrimitive?.content)
        assertFalse(createJson.containsKey("repeat_rule"))

        val cancelled = api.cancelRemoteAlarm(alarmId)
        assertTrue(cancelled is AppResult.Success && cancelled.data.replayed && cancelled.data.cancellationRequestedAt == null)

        val listed = api.listRemoteAlarms(
            ListRemoteAlarmsRequestDto(
                role = RemoteAlarmListRoleWire.SENT,
                status = RemoteAlarmStatusWire.SCHEDULED,
                limit = 10,
            ),
        )
        assertTrue(listed is AppResult.Success && listed.data.alarms.size == 1)
        val listJson = transport.lastCall().bodyAsJsonObject()
        assertEquals("list", listJson["action"]?.jsonPrimitive?.content)
        assertEquals("sent", listJson["role"]?.jsonPrimitive?.content)
        assertEquals("scheduled", listJson["status"]?.jsonPrimitive?.content)

        val timeline = api.getAlarmTimeline(alarmId)
        assertTrue(timeline is AppResult.Success && timeline.data.events.single().id == eventId)
    }

    @Test
    fun alarmDeviceSyncApi_validatesBoundariesAndRejectsMalformedResponses() = runTest {
        val transport = FakeEdgeFunctionTransport { call ->
            val obj = call.bodyAsJsonObject()
            when (obj["action"]?.jsonPrimitive?.content) {
                "reconcile_pending" -> AppResult.Success(
                    EdgeFunctionHttpResponse(
                        200,
                        """{"complete":true,"server_now":"$ts","device_id":"$otherDeviceId","is_primary_alarm_device":true,"active_alarms":[],"known_alarm_resolutions":[]}""",
                    ),
                )
                "confirm_scheduled" -> AppResult.Success(
                    EdgeFunctionHttpResponse(
                        200,
                        """{"outcome":"cancel_requested","status":"cancel_requested","state_version":3,"must_cancel_local":true,"reason":"cancelled"}""",
                    ),
                )
                "report_lifecycle" -> AppResult.Success(
                    EdgeFunctionHttpResponse(
                        200,
                        """{"alarm_id":"$alarmId","status":"completed","state_version":4,"confirmed_at":"$ts"}""",
                    ),
                )
                "force_revoke_device_and_migrate" -> AppResult.Success(
                    EdgeFunctionHttpResponse(
                        200,
                        """{"revoked_device_id":"$deviceId","migrated_to_device_id":"$otherDeviceId","migrated_alarms_count":2,"residual_offline_ring_warning":true}""",
                    ),
                )
                else -> AppResult.Failure(AppError.Unknown())
            }
        }
        val api = AlarmDeviceSyncApiImpl(transport, edgeJson)

        // > 200 IDs rejected locally
        val tooManyIds = List(RemoteApiValidators.MAX_KNOWN_LOCAL_ALARM_IDS + 1) { alarmId }
        val overLimit = api.reconcilePending(deviceId, tooManyIds)
        assertTrue(overLimit is AppResult.Failure && overLimit.error is AppError.Validation)

        // Mismatched device_id in reconcile_pending response fails closed
        val mismatched = api.reconcilePending(deviceId, listOf(alarmId))
        assertTrue(mismatched is AppResult.Failure && mismatched.error is AppError.Unknown)

        // confirm_scheduled emits default precision="exact" and action
        val confirmRes = api.confirmScheduled(alarmId, deviceId)
        assertTrue(confirmRes is AppResult.Success && confirmRes.data.mustCancelLocal)
        assertEquals("exact", transport.lastCall().bodyAsJsonObject()["precision"]?.jsonPrimitive?.content)

        // state_version upper bound matches JS Number.MAX_SAFE_INTEGER
        var confirmVersionBody = """{"outcome":"scheduled","status":"scheduled","state_version":${RemoteApiValidators.MAX_SAFE_STATE_VERSION},"must_cancel_local":false}"""
        val versionApi = AlarmDeviceSyncApiImpl(
            FakeEdgeFunctionTransport { AppResult.Success(EdgeFunctionHttpResponse(200, confirmVersionBody)) },
            edgeJson,
        )
        val maxOk = versionApi.confirmScheduled(alarmId, deviceId)
        assertTrue(maxOk is AppResult.Success && maxOk.data.stateVersion == RemoteApiValidators.MAX_SAFE_STATE_VERSION)
        confirmVersionBody = """{"outcome":"scheduled","status":"scheduled","state_version":${RemoteApiValidators.MAX_SAFE_STATE_VERSION + 1L},"must_cancel_local":false}"""
        assertTrue(versionApi.confirmScheduled(alarmId, deviceId) is AppResult.Failure)

        // confirm_wakeup requires confirmed_at and rejects wasAutoSilenced=true
        val missingConfirm = api.reportLifecycle(
            ReportLifecycleRequestDto(
                alarmId = alarmId,
                deviceId = deviceId,
                eventType = RemoteLifecycleEventTypeWire.CONFIRM_WAKEUP,
                confirmedAt = null,
            ),
        )
        assertTrue(missingConfirm is AppResult.Failure && missingConfirm.error is AppError.Validation)

        val autoSilencedConfirm = api.reportLifecycle(
            ReportLifecycleRequestDto(
                alarmId = alarmId,
                deviceId = deviceId,
                eventType = RemoteLifecycleEventTypeWire.CONFIRM_WAKEUP,
                confirmedAt = ts,
                wasAutoSilenced = true,
            ),
        )
        assertEquals(AppResult.Failure(AppError.ConfirmationRejected), autoSilencedConfirm)

        // unconfirmed requires unconfirmedReason
        val missingUnconfirmedReason = api.reportLifecycle(
            ReportLifecycleRequestDto(
                alarmId = alarmId,
                deviceId = deviceId,
                eventType = RemoteLifecycleEventTypeWire.UNCONFIRMED,
                unconfirmedReason = null,
            ),
        )
        assertTrue(missingUnconfirmedReason is AppResult.Failure && missingUnconfirmedReason.error is AppError.Validation)

        // valid confirm_wakeup succeeds
        val validWakeup = api.reportLifecycle(
            ReportLifecycleRequestDto(
                alarmId = alarmId,
                deviceId = deviceId,
                eventType = RemoteLifecycleEventTypeWire.CONFIRM_WAKEUP,
                confirmedAt = ts,
            ),
        )
        assertTrue(validWakeup is AppResult.Success)
        val wakeupJson = transport.lastCall().bodyAsJsonObject()
        assertEquals("confirm_wakeup", wakeupJson["event_type"]?.jsonPrimitive?.content)
        assertEquals(false, wakeupJson["was_auto_silenced"]?.jsonPrimitive?.boolean)

        // Distinct force_revoke_device_and_migrate response shape
        val forceRevoke = api.forceRevokeDeviceAndMigrate(deviceId)
        assertTrue(forceRevoke is AppResult.Success)
        val fr = (forceRevoke as AppResult.Success).data
        assertEquals(2, fr.migratedAlarmsCount)
        assertTrue(fr.residualOfflineRingWarning)

        // Enum serialization checks for report_scheduling_failed / unconfirmed
        val failRes = api.reportSchedulingFailed(alarmId, deviceId, SchedulingFailureReasonWire.EXACT_ALARM_DENIED)
        assertTrue(failRes is AppResult.Failure) // handler returns Unknown, still verifies request JSON
        assertEquals("exact_alarm_denied", transport.lastCall().bodyAsJsonObject()["failure_reason"]?.jsonPrimitive?.content)

        api.reportLifecycle(
            ReportLifecycleRequestDto(
                alarmId = alarmId,
                deviceId = deviceId,
                eventType = RemoteLifecycleEventTypeWire.UNCONFIRMED,
                unconfirmedReason = UnconfirmedReasonWire.AUTO_SILENCED,
            ),
        )
        assertEquals("auto_silenced", transport.lastCall().bodyAsJsonObject()["unconfirmed_reason"]?.jsonPrimitive?.content)
    }

    @Test
    fun sleepShieldPermissionsAndUserSafetyApis_preserveDistinctContractsAndErrors() = runTest {
        val transport = FakeEdgeFunctionTransport { call ->
            when (call.functionName) {
                "sleep-shield" -> when (call.bodyAsJsonObject()["action"]?.jsonPrimitive?.content) {
                    "get" -> AppResult.Success(
                        EdgeFunctionHttpResponse(200, """{"settings":null,"quiet_windows":[],"devices":[]}"""),
                    )
                    "revoke_device" -> AppResult.Success(
                        EdgeFunctionHttpResponse(
                            200,
                            """{"revoked_device_id":"$deviceId","migrated_to_device_id":null,"force_migrated_count":3,"residual_offline_ring_risk":true}""",
                        ),
                    )
                    else -> AppResult.Failure(ApiErrorMapper.mapEdgeErrorBody(409, """{"error":{"code":"QUIET_WINDOW_LIMIT_REACHED"}}"""))
                }
                "alarm-permissions" -> when (call.bodyAsJsonObject()["action"]?.jsonPrimitive?.content) {
                    "list_trusted_contacts" -> AppResult.Success(
                        EdgeFunctionHttpResponse(
                            200,
                            """{"contacts":[{"id":"$permId","sender_user_id":"$peerId","enabled":true,"allow_recurring":false,"updated_at":"$ts","sender":null}]}""",
                        ),
                    )
                    else -> AppResult.Failure(ApiErrorMapper.mapEdgeErrorBody(403, """{"error":{"code":"CIRCLE_RELATIONSHIP_REQUIRED"}}"""))
                }
                "user-safety" -> AppResult.Success(
                    EdgeFunctionHttpResponse(
                        200,
                        when (call.bodyAsJsonObject()["action"]?.jsonPrimitive?.content) {
                            "get_state" -> """{"target_user_id":"$peerId","is_blocked":false,"is_muted":true}"""
                            "block" -> """{"blocked":true,"target_user_id":"$peerId"}"""
                            "unblock" -> """{"blocked":false,"target_user_id":"$peerId"}"""
                            "mute" -> """{"muted":true,"target_user_id":"$peerId"}"""
                            else -> """{"muted":false,"target_user_id":"$peerId"}"""
                        },
                    ),
                )
                else -> AppResult.Failure(AppError.Unknown())
            }
        }

        val sleepApi = SleepShieldApiImpl(transport, edgeJson)
        val got = sleepApi.getSleepShield()
        assertTrue(got is AppResult.Success && got.data.settings == null)

        val ssRevoke = sleepApi.revokeDevice(deviceId)
        assertTrue(ssRevoke is AppResult.Success)
        val ssData = (ssRevoke as AppResult.Success).data
        assertEquals(3, ssData.forceMigratedCount)
        assertTrue(ssData.residualOfflineRingRisk)
        assertNull(ssData.migratedToDeviceId)

        val badWindow = sleepApi.upsertQuietWindow(
            UpsertQuietWindowRequestDto(startTime = "22:00", endTime = "22:00:00", daysOfWeek = listOf(1)),
        )
        assertTrue(badWindow is AppResult.Failure && badWindow.error is AppError.Validation)

        val recurringSettings = sleepApi.updateSettings(
            UpdateSleepShieldSettingsRequestDto(
                remoteAlarmsEnabled = true,
                dailyLimit = 3,
                minimumIntervalMinutes = 30,
                maxDaysAhead = 7,
                allowRecurring = true,
                followUpEnabled = false,
                confirmationMethod = RemoteConfirmationMethodWire.MATHS,
            ),
        )
        assertEquals(AppResult.Failure(AppError.RecurringNotSupported), recurringSettings)

        val permsApi = AlarmPermissionsApiImpl(transport, edgeJson)
        val contacts = permsApi.listTrustedContacts()
        assertTrue(contacts is AppResult.Success && contacts.data.contacts.single().sender == null)

        val recurringPerm = permsApi.grantOrUpdatePermission(
            GrantOrUpdateAlarmPermissionRequestDto(senderUserId = peerId, enabled = true, allowRecurring = true),
        )
        assertEquals(AppResult.Failure(AppError.RecurringNotSupported), recurringPerm)

        val safetyApi = UserSafetyApiImpl(transport, edgeJson)
        val state = safetyApi.getState(peerId)
        assertTrue(state is AppResult.Success && !state.data.isBlocked && state.data.isMuted)
        val block = safetyApi.block(peerId)
        assertTrue(block is AppResult.Success && block.data.blocked)
        val invalidSafety = safetyApi.block("not-a-uuid")
        assertTrue(invalidSafety is AppResult.Failure && invalidSafety.error is AppError.Validation)

        // Confirm broken JSON fails closed
        val brokenTransport = FakeEdgeFunctionTransport {
            AppResult.Success(EdgeFunctionHttpResponse(200, "{not-valid-json"))
        }
        val brokenApi = SleepShieldApiImpl(brokenTransport, edgeJson)
        assertTrue(brokenApi.getSleepShield() is AppResult.Failure)

        // Confirm valid window UUID validation passes through to transport
        val validWindowRes = sleepApi.upsertQuietWindow(
            UpsertQuietWindowRequestDto(
                windowId = windowId,
                startTime = "22:00",
                endTime = "07:00",
                daysOfWeek = listOf(1, 2, 3, 4, 5),
            ),
        )
        assertEquals(AppResult.Failure(AppError.QuietWindowLimitReached), validWindowRes)
    }

    @Test
    fun transport_enforcesExactUtf8ByteBoundaryAndRestrictsCleanupBypassToDeviceRevoke() = runTest {
        class ClientReachedSentinel : RuntimeException("client_reached")

        var clientReachedCount = 0
        var unconfiguredClientReachedCount = 0

        val sentinelProvider = mockk<SupabaseClientProvider> {
            every { isConfigured } returns true
            every { requireClient() } answers {
                clientReachedCount++
                throw ClientReachedSentinel()
            }
        }
        val unconfiguredProvider = mockk<SupabaseClientProvider> {
            every { isConfigured } returns false
            every { requireClient() } answers {
                unconfiguredClientReachedCount++
                throw ClientReachedSentinel()
            }
        }
        val authedRepo = mockk<AuthRepository> { every { currentUserIdOrNull() } returns userId }
        val anonRepo = mockk<AuthRepository> { every { currentUserIdOrNull() } returns null }

        fun makePayloadWithExactUtf8Bytes(targetBytes: Int, useMultibyte: Boolean): String {
            val prefix = """{"action":"create","label":""""
            val suffix = """"}"""
            val fixedBytes = (prefix + suffix).toByteArray(Charsets.UTF_8).size
            val needed = targetBytes - fixedBytes
            val fill = if (useMultibyte) {
                // "é" is 2 UTF-8 bytes; pad with 1 ASCII byte if odd.
                "é".repeat(needed / 2) + "a".repeat(needed % 2)
            } else {
                "a".repeat(needed)
            }
            val payload = prefix + fill + suffix
            assertEquals(targetBytes, payload.toByteArray(Charsets.UTF_8).size)
            if (useMultibyte) {
                assertTrue("Multibyte string length must be <= 16384 chars", payload.length < RemoteApiValidators.MAX_BODY_BYTES)
            }
            return payload
        }

        val transport = SupabaseEdgeFunctionTransport(sentinelProvider, authedRepo, barrier(cleanupPending = false))

        // Exact 16,384 ASCII bytes passes size check and reaches requireClient() exactly once.
        val ascii16384 = makePayloadWithExactUtf8Bytes(RemoteApiValidators.MAX_BODY_BYTES, useMultibyte = false)
        val ascii16384Res = transport.postJson("remote-alarms", ascii16384) as AppResult.Failure
        assertTrue("Expected non-Validation (passed size check), got ${ascii16384Res.error}", ascii16384Res.error is AppError.Unknown)
        assertEquals(1, clientReachedCount)

        // Exact 16,385 ASCII bytes fails locally with Validation without reaching requireClient().
        val ascii16385 = makePayloadWithExactUtf8Bytes(RemoteApiValidators.MAX_BODY_BYTES + 1, useMultibyte = false)
        val ascii16385Res = transport.postJson("remote-alarms", ascii16385) as AppResult.Failure
        assertTrue(ascii16385Res.error is AppError.Validation)
        assertEquals(1, clientReachedCount)

        // Exact 16,384 multibyte UTF-8 bytes (< 16,384 chars) passes size check and reaches requireClient().
        val mb16384 = makePayloadWithExactUtf8Bytes(RemoteApiValidators.MAX_BODY_BYTES, useMultibyte = true)
        val mb16384Res = transport.postJson("remote-alarms", mb16384) as AppResult.Failure
        assertTrue("Expected non-Validation for exact 16,384 UTF-8 bytes", mb16384Res.error is AppError.Unknown)
        assertEquals(2, clientReachedCount)

        // Exact 16,385 multibyte UTF-8 bytes (< 16,384 chars) is rejected by byte length without reaching requireClient().
        val mb16385 = makePayloadWithExactUtf8Bytes(RemoteApiValidators.MAX_BODY_BYTES + 1, useMultibyte = true)
        val mb16385Res = transport.postJson("remote-alarms", mb16385) as AppResult.Failure
        assertTrue(mb16385Res.error is AppError.Validation)
        assertEquals(2, clientReachedCount)

        // Cleanup bypass tests on postDeviceRevokeDuringCleanup:
        val cleanupTransport = SupabaseEdgeFunctionTransport(sentinelProvider, authedRepo, barrier(cleanupPending = true))
        val validRevoke = """{"action":"revoke","device_id":"$deviceId"}"""

        // Unrelated endpoints cannot bypass cleanup via postJson and must not reach requireClient().
        assertEquals(
            AppResult.Failure(AppError.Unauthorized),
            cleanupTransport.postJson("remote-alarms", """{"action":"list"}"""),
        )
        assertEquals(2, clientReachedCount)
        assertEquals(
            AppResult.Failure(AppError.Unauthorized),
            cleanupTransport.postJson("register-device", """{"action":"register","platform":"android","fcm_token":"t"}"""),
        )
        assertEquals(2, clientReachedCount)

        // postDeviceRevokeDuringCleanup rejects non-revoke actions & malformed JSON without reaching requireClient().
        assertTrue((cleanupTransport.postDeviceRevokeDuringCleanup("""{"action":"register"}""") as AppResult.Failure).error is AppError.Validation)
        assertTrue((cleanupTransport.postDeviceRevokeDuringCleanup("""{"action":"rotate_token","device_id":"$deviceId","fcm_token":"t"}""") as AppResult.Failure).error is AppError.Validation)
        assertTrue((cleanupTransport.postDeviceRevokeDuringCleanup("""{"action":"re_enroll","device_id":"$deviceId"}""") as AppResult.Failure).error is AppError.Validation)
        assertEquals(2, clientReachedCount)
        assertTrue((cleanupTransport.postDeviceRevokeDuringCleanup("""{bad-json""") as AppResult.Failure).error is AppError.Validation)
        assertEquals(2, clientReachedCount)

        // Valid logout_revoke and revoke both pass cleanup gate and reach client invocation.
        val logoutRevokeReachedClient = cleanupTransport.postDeviceRevokeDuringCleanup(
            """{"action":"logout_revoke","device_id":"$deviceId"}""",
        ) as AppResult.Failure
        assertTrue("Valid logout_revoke should pass cleanup check and reach client", logoutRevokeReachedClient.error is AppError.Unknown)
        assertEquals(3, clientReachedCount)

        val revokeReachedClient = cleanupTransport.postDeviceRevokeDuringCleanup(validRevoke) as AppResult.Failure
        assertTrue("Valid revoke should pass cleanup check and reach client", revokeReachedClient.error is AppError.Unknown)
        assertEquals(4, clientReachedCount)

        // Still enforces configured, authenticated, and 16,384-byte limit during cleanup without reaching requireClient().
        val unconfiguredCleanup = SupabaseEdgeFunctionTransport(unconfiguredProvider, authedRepo, barrier(cleanupPending = true))
        assertEquals(
            AppResult.Failure(AppError.NotConfigured),
            unconfiguredCleanup.postDeviceRevokeDuringCleanup(validRevoke),
        )
        assertEquals(0, unconfiguredClientReachedCount)
        val anonCleanup = SupabaseEdgeFunctionTransport(sentinelProvider, anonRepo, barrier(cleanupPending = true))
        assertEquals(
            AppResult.Failure(AppError.Unauthorized),
            anonCleanup.postDeviceRevokeDuringCleanup(validRevoke),
        )
        assertEquals(4, clientReachedCount)
        val hugeRevoke = """{"action":"revoke","fcm_token":"${"x".repeat(RemoteApiValidators.MAX_BODY_BYTES)}"}"""
        val hugeRevokeRes = cleanupTransport.postDeviceRevokeDuringCleanup(hugeRevoke) as AppResult.Failure
        assertTrue(hugeRevokeRes.error is AppError.Validation)
        assertEquals(4, clientReachedCount)
    }

    @Test
    fun reconcilePending_enforcesCompleteAndExactOneToOneResolutionsIncludingNotFound() = runTest {
        var scriptedBody = ""
        val transport = FakeEdgeFunctionTransport {
            AppResult.Success(EdgeFunctionHttpResponse(200, scriptedBody))
        }
        val api = AlarmDeviceSyncApiImpl(transport, edgeJson)

        // Valid empty input -> empty resolutions.
        scriptedBody = """{"complete":true,"server_now":"$ts","device_id":"$deviceId","is_primary_alarm_device":true,"active_alarms":[],"known_alarm_resolutions":[]}"""
        assertTrue(api.reconcilePending(deviceId, emptyList()) is AppResult.Success)

        // Rejects non-empty resolutions when empty input was sent.
        scriptedBody = """{"complete":true,"server_now":"$ts","device_id":"$deviceId","is_primary_alarm_device":true,"active_alarms":[],"known_alarm_resolutions":[{"alarm_id":"$alarmId","resolution":"not_found","state_version":0,"assigned_to_this_device":false}]}"""
        assertTrue(api.reconcilePending(deviceId, emptyList()) is AppResult.Failure)

        // Valid non-empty input with duplicate requested ID -> 1:1 distinct resolutions incl. not_found.
        scriptedBody = """{"complete":true,"server_now":"$ts","device_id":"$deviceId","is_primary_alarm_device":true,"active_alarms":[{"alarm_id":"$alarmId","state_version":2,"status":"scheduled","migration_state":"none","assigned_to_this_device":true,"scheduled_at":"$ts","timezone_id":"UTC","requested_by_user_id":"$peerId","confirmation_method":"maths","follow_up_enabled":false}],"known_alarm_resolutions":[{"alarm_id":"$alarmId","resolution":"active","state_version":2,"status":"scheduled","migration_state":"none","assigned_to_this_device":true},{"alarm_id":"$windowId","resolution":"not_found","state_version":0,"status":null,"expiry_outcome":null,"cancel_reason":null,"assigned_to_this_device":false}]}"""
        val validNonEmpty = api.reconcilePending(deviceId, listOf(alarmId, alarmId, windowId))
        assertTrue(validNonEmpty is AppResult.Success)
        assertEquals(2, (validNonEmpty as AppResult.Success).data.knownAlarmResolutions.size)

        // Rejects complete=false.
        scriptedBody = """{"complete":false,"server_now":"$ts","device_id":"$deviceId","is_primary_alarm_device":true,"active_alarms":[],"known_alarm_resolutions":[{"alarm_id":"$alarmId","resolution":"active","state_version":1,"status":"scheduled","assigned_to_this_device":true}]}"""
        assertTrue(api.reconcilePending(deviceId, listOf(alarmId)) is AppResult.Failure)

        // Rejects missing requested ID.
        scriptedBody = """{"complete":true,"server_now":"$ts","device_id":"$deviceId","is_primary_alarm_device":true,"active_alarms":[],"known_alarm_resolutions":[{"alarm_id":"$alarmId","resolution":"active","state_version":1,"status":"scheduled","assigned_to_this_device":true}]}"""
        assertTrue(api.reconcilePending(deviceId, listOf(alarmId, windowId)) is AppResult.Failure)

        // Rejects duplicate alarm ID in resolutions.
        scriptedBody = """{"complete":true,"server_now":"$ts","device_id":"$deviceId","is_primary_alarm_device":true,"active_alarms":[],"known_alarm_resolutions":[{"alarm_id":"$alarmId","resolution":"active","state_version":1,"status":"scheduled","assigned_to_this_device":true},{"alarm_id":"$alarmId","resolution":"terminal","state_version":2,"status":"cancelled","assigned_to_this_device":false}]}"""
        assertTrue(api.reconcilePending(deviceId, listOf(alarmId)) is AppResult.Failure)

        // Rejects unexpected extra alarm ID in resolutions.
        scriptedBody = """{"complete":true,"server_now":"$ts","device_id":"$deviceId","is_primary_alarm_device":true,"active_alarms":[],"known_alarm_resolutions":[{"alarm_id":"$alarmId","resolution":"active","state_version":1,"status":"scheduled","assigned_to_this_device":true},{"alarm_id":"$permId","resolution":"not_found","state_version":0,"status":null,"assigned_to_this_device":false}]}"""
        assertTrue(api.reconcilePending(deviceId, listOf(alarmId)) is AppResult.Failure)
    }

    @Test
    fun reconcilePending_rejectsMissingRequiredListsAndInvalidFieldsWhileAllowingValidNullables() = runTest {
        var scriptedBody = ""
        val transport = FakeEdgeFunctionTransport {
            AppResult.Success(EdgeFunctionHttpResponse(200, scriptedBody))
        }
        val api = AlarmDeviceSyncApiImpl(transport, edgeJson)

        fun validActiveAlarmJson(
            id: String = alarmId,
            status: String = "scheduled",
            migrationState: String = "none",
            confirmationMethod: String = "maths",
            requestExpiresAt: String = """"$ts"""",
            circleId: String = "null",
            cancelReason: String = "null",
            label: String = "null",
            senderDisplayName: String = "null",
            followUpDelayMinutes: String = "null",
        ): String =
            """{"alarm_id":"$id","state_version":2,"status":"$status","cancel_reason":$cancelReason,"migration_state":"$migrationState","assigned_to_this_device":true,"scheduled_at":"$ts","request_expires_at":$requestExpiresAt,"timezone_id":"UTC","circle_id":$circleId,"label":$label,"sender_display_name":$senderDisplayName,"requested_by_user_id":"$peerId","confirmation_method":"$confirmationMethod","follow_up_enabled":false,"follow_up_delay_minutes":$followUpDelayMinutes}"""

        fun wrap(
            activeAlarms: String = "[]",
            resolutions: String = "[]",
        ): String =
            """{"complete":true,"server_now":"$ts","device_id":"$deviceId","is_primary_alarm_device":true,"active_alarms":$activeAlarms,"known_alarm_resolutions":$resolutions}"""

        // Missing active_alarms must fail decoding.
        scriptedBody = """{"complete":true,"server_now":"$ts","device_id":"$deviceId","is_primary_alarm_device":true,"known_alarm_resolutions":[]}"""
        assertTrue(api.reconcilePending(deviceId, emptyList()) is AppResult.Failure)

        // Missing known_alarm_resolutions must fail decoding.
        scriptedBody = """{"complete":true,"server_now":"$ts","device_id":"$deviceId","is_primary_alarm_device":true,"active_alarms":[]}"""
        assertTrue(api.reconcilePending(deviceId, emptyList()) is AppResult.Failure)

        // Duplicate active alarm IDs (case-insensitive) must fail.
        scriptedBody = wrap(
            activeAlarms = "[${validActiveAlarmJson(id = alarmId.lowercase())},${validActiveAlarmJson(id = alarmId.uppercase())}]",
        )
        assertTrue(api.reconcilePending(deviceId, emptyList()) is AppResult.Failure)

        // Unknown active alarm status must fail.
        scriptedBody = wrap(activeAlarms = "[${validActiveAlarmJson(status = "cancelled")}]")
        assertTrue(api.reconcilePending(deviceId, emptyList()) is AppResult.Failure)
        scriptedBody = wrap(activeAlarms = "[${validActiveAlarmJson(status = "unknown_status")}]")
        assertTrue(api.reconcilePending(deviceId, emptyList()) is AppResult.Failure)

        // Unknown migration state must fail.
        scriptedBody = wrap(activeAlarms = "[${validActiveAlarmJson(migrationState = "migrating")}]")
        assertTrue(api.reconcilePending(deviceId, emptyList()) is AppResult.Failure)

        // Invalid confirmation method must fail.
        scriptedBody = wrap(activeAlarms = "[${validActiveAlarmJson(confirmationMethod = "tap")}]")
        assertTrue(api.reconcilePending(deviceId, emptyList()) is AppResult.Failure)

        // Invalid request_expires_at timestamp must fail.
        scriptedBody = wrap(activeAlarms = "[${validActiveAlarmJson(requestExpiresAt = "\"not-a-timestamp\"")}]")
        assertTrue(api.reconcilePending(deviceId, emptyList()) is AppResult.Failure)

        // Invalid circle_id UUID must fail.
        scriptedBody = wrap(activeAlarms = "[${validActiveAlarmJson(circleId = "\"not-a-uuid\"")}]")
        assertTrue(api.reconcilePending(deviceId, emptyList()) is AppResult.Failure)

        // Valid nullable fields + valid migration states + one_tap confirmation method succeed.
        scriptedBody = wrap(
            activeAlarms = "[${
                validActiveAlarmJson(
                    id = alarmId,
                    status = "pending_device",
                    migrationState = "awaiting_new_schedule",
                    confirmationMethod = "one_tap",
                    requestExpiresAt = "null",
                    circleId = "null",
                    cancelReason = "null",
                    label = "null",
                    senderDisplayName = "null",
                    followUpDelayMinutes = "null",
                )
            },${
                validActiveAlarmJson(
                    id = windowId,
                    status = "cancel_requested",
                    migrationState = "awaiting_old_cancel",
                    confirmationMethod = "maths",
                    requestExpiresAt = "\"$ts\"",
                    circleId = "\"$permId\"",
                )
            }]",
        )
        assertTrue(api.reconcilePending(deviceId, emptyList()) is AppResult.Success)

        // Valid not_found, reassigned_to_other_device, and terminal statuses succeed.
        scriptedBody = wrap(
            resolutions = """[
                {"alarm_id":"$alarmId","resolution":"not_found","state_version":0,"status":null,"expiry_outcome":null,"cancel_reason":null,"assigned_to_this_device":false},
                {"alarm_id":"$windowId","resolution":"reassigned_to_other_device","state_version":3,"status":"pending_device","migration_state":"awaiting_new_schedule","assigned_to_this_device":false},
                {"alarm_id":"$permId","resolution":"terminal","state_version":4,"status":"triggered","migration_state":"none","assigned_to_this_device":false},
                {"alarm_id":"$eventId","resolution":"terminal","state_version":5,"status":"completed","migration_state":"none","assigned_to_this_device":false},
                {"alarm_id":"$otherDeviceId","resolution":"terminal","state_version":6,"status":"expired","migration_state":"none","assigned_to_this_device":false}
            ]""",
        )
        assertTrue(
            api.reconcilePending(deviceId, listOf(alarmId, windowId, permId, eventId, otherDeviceId)) is AppResult.Success,
        )

        // Invalid not_found combinations must fail.
        scriptedBody = wrap(
            resolutions = """[{"alarm_id":"$alarmId","resolution":"not_found","state_version":1,"status":null,"assigned_to_this_device":false}]""",
        )
        assertTrue(api.reconcilePending(deviceId, listOf(alarmId)) is AppResult.Failure)

        scriptedBody = wrap(
            resolutions = """[{"alarm_id":"$alarmId","resolution":"not_found","state_version":0,"status":"cancelled","assigned_to_this_device":false}]""",
        )
        assertTrue(api.reconcilePending(deviceId, listOf(alarmId)) is AppResult.Failure)

        scriptedBody = wrap(
            resolutions = """[{"alarm_id":"$alarmId","resolution":"not_found","state_version":0,"status":null,"migration_state":"none","assigned_to_this_device":false}]""",
        )
        assertTrue(api.reconcilePending(deviceId, listOf(alarmId)) is AppResult.Failure)

        // Invalid non-not_found state versions and statuses must fail.
        scriptedBody = wrap(
            resolutions = """[{"alarm_id":"$alarmId","resolution":"active","state_version":0,"status":"scheduled","assigned_to_this_device":true}]""",
        )
        assertTrue(api.reconcilePending(deviceId, listOf(alarmId)) is AppResult.Failure)

        scriptedBody = wrap(
            resolutions = """[{"alarm_id":"$alarmId","resolution":"active","state_version":2,"status":null,"assigned_to_this_device":true}]""",
        )
        assertTrue(api.reconcilePending(deviceId, listOf(alarmId)) is AppResult.Failure)

        scriptedBody = wrap(
            resolutions = """[{"alarm_id":"$alarmId","resolution":"active","state_version":2,"status":"cancelled","assigned_to_this_device":true}]""",
        )
        assertTrue(api.reconcilePending(deviceId, listOf(alarmId)) is AppResult.Failure)

        scriptedBody = wrap(
            resolutions = """[{"alarm_id":"$alarmId","resolution":"terminal","state_version":2,"status":"scheduled","assigned_to_this_device":false}]""",
        )
        assertTrue(api.reconcilePending(deviceId, listOf(alarmId)) is AppResult.Failure)

        scriptedBody = wrap(
            resolutions = """[{"alarm_id":"$alarmId","resolution":"terminal","state_version":2,"status":"unknown_state","assigned_to_this_device":false}]""",
        )
        assertTrue(api.reconcilePending(deviceId, listOf(alarmId)) is AppResult.Failure)

        scriptedBody = wrap(
            resolutions = """[{"alarm_id":"$alarmId","resolution":"terminal","state_version":2,"status":"   ","assigned_to_this_device":false}]""",
        )
        assertTrue(api.reconcilePending(deviceId, listOf(alarmId)) is AppResult.Failure)

        scriptedBody = wrap(
            resolutions = """[{"alarm_id":"$alarmId","resolution":"terminal","state_version":0,"status":"cancelled","assigned_to_this_device":false}]""",
        )
        assertTrue(api.reconcilePending(deviceId, listOf(alarmId)) is AppResult.Failure)

        // Unknown resolution type must fail.
        scriptedBody = wrap(
            resolutions = """[{"alarm_id":"$alarmId","resolution":"stale","state_version":1,"status":"cancelled","assigned_to_this_device":false}]""",
        )
        assertTrue(api.reconcilePending(deviceId, listOf(alarmId)) is AppResult.Failure)
    }

    @Test
    fun remainingApiMethods_serializeActionsAndParseResponses() = runTest {
        val transport = FakeEdgeFunctionTransport { call ->
            val action = call.bodyAsJsonObject()["action"]?.jsonPrimitive?.content
            val body = when ("${call.functionName}:$action") {
                "remote-alarms:retry_failed" -> """{"alarm_id":"$alarmId","status":"pending_device","state_version":3,"request_expires_at":"$ts","scheduled_at":"$ts"}"""
                "remote-alarms:get" -> """{"alarm":{"alarm_id":"$alarmId","role":"recipient","requested_by_user_id":"$peerId","recipient_user_id":"$userId","scheduled_at":"$ts","timezone_id":"UTC","confirmation_method":"maths","status":"scheduled","state_version":2,"follow_up_enabled":false,"created_at":"$ts","updated_at":"$ts"}}"""
                "alarm-device-sync:confirm_cancelled" -> """{"alarm_id":"$alarmId","status":"cancelled","state_version":4,"cancelled_at":"$ts"}"""
                "alarm-device-sync:report_missed" -> """{"alarm_id":"$alarmId","status":"expired","expiry_outcome":"missed_reported_by_device","state_version":5}"""
                "alarm-device-sync:set_primary_device", "sleep-shield:set_primary_device" -> """{"primary_device_id":"$deviceId","migrating_alarms_count":1}"""
                "alarm-device-sync:confirm_migration_release" -> """{"alarm_id":"$alarmId","status":"pending_device","state_version":6,"migration_state":"awaiting_new_schedule","request_expires_at":"$ts"}"""
                "sleep-shield:list_devices" -> """{"devices":[{"id":"$deviceId","platform":"android","is_primary_alarm_device":true,"notifications_enabled":true,"exact_alarm_available":true,"updated_at":"$ts"}]}"""
                "sleep-shield:update_settings" -> """{"settings":{"remote_alarms_enabled":true,"daily_limit":3,"minimum_interval_minutes":30,"max_days_ahead":7,"allow_recurring":false,"follow_up_enabled":true,"follow_up_delay_minutes":10,"confirmation_method":"maths","updated_at":"$ts"}}"""
                "sleep-shield:delete_quiet_window" -> """{"deleted":true,"window_id":"$windowId"}"""
                "alarm-permissions:grant_or_update" -> """{"permission":{"id":"$permId","sender_user_id":"$peerId","enabled":true,"allow_recurring":false,"updated_at":"$ts"},"affected_alarms_count":0}"""
                "alarm-permissions:revoke" -> """{"revoked":true,"affected_alarms_count":1}"""
                "alarm-permissions:check_eligibility" -> """{"can_request":true,"allow_recurring":false,"max_days_ahead":7}"""
                "user-safety:unblock" -> """{"blocked":false,"target_user_id":"$peerId"}"""
                "user-safety:mute" -> """{"muted":true,"target_user_id":"$peerId"}"""
                "user-safety:unmute" -> """{"muted":false,"target_user_id":"$peerId"}"""
                else -> error("Unhandled route ${call.functionName}:$action")
            }
            AppResult.Success(EdgeFunctionHttpResponse(200, body))
        }

        val remoteApi = RemoteAlarmApiImpl(transport, edgeJson)
        assertTrue(remoteApi.retryFailedRemoteAlarm(alarmId, deviceId) is AppResult.Success)
        assertTrue(remoteApi.getRemoteAlarm(alarmId) is AppResult.Success)

        val syncApi = AlarmDeviceSyncApiImpl(transport, edgeJson)
        assertTrue(syncApi.confirmCancelled(alarmId, deviceId) is AppResult.Success)
        assertTrue(syncApi.reportMissed(alarmId, deviceId, ts) is AppResult.Success)
        assertTrue(syncApi.setPrimaryDevice(deviceId) is AppResult.Success)
        assertTrue(syncApi.confirmMigrationRelease(alarmId, deviceId) is AppResult.Success)

        val sleepApi = SleepShieldApiImpl(transport, edgeJson)
        assertTrue(sleepApi.listDevices() is AppResult.Success)
        assertTrue(
            sleepApi.updateSettings(
                UpdateSleepShieldSettingsRequestDto(
                    remoteAlarmsEnabled = true,
                    dailyLimit = 3,
                    minimumIntervalMinutes = 30,
                    maxDaysAhead = 7,
                    followUpEnabled = true,
                    followUpDelayMinutes = 10,
                    confirmationMethod = RemoteConfirmationMethodWire.MATHS,
                ),
            ) is AppResult.Success,
        )
        assertTrue(sleepApi.deleteQuietWindow(windowId) is AppResult.Success)
        assertTrue(sleepApi.setPrimaryDevice(deviceId) is AppResult.Success)

        val permsApi = AlarmPermissionsApiImpl(transport, edgeJson)
        assertTrue(
            permsApi.grantOrUpdatePermission(
                GrantOrUpdateAlarmPermissionRequestDto(senderUserId = peerId, enabled = true),
            ) is AppResult.Success,
        )
        assertTrue(permsApi.revokePermission(peerId) is AppResult.Success)
        assertTrue(permsApi.checkEligibility(peerId) is AppResult.Success)

        val safetyApi = UserSafetyApiImpl(transport, edgeJson)
        assertTrue(safetyApi.unblock(peerId) is AppResult.Success)
        assertTrue(safetyApi.mute(peerId) is AppResult.Success)
        assertTrue(safetyApi.unmute(peerId) is AppResult.Success)
    }

    // ------------------------------------------------------------------
    // Stage 6 Subphase 3.E-Pre: listSenderAlarmsPage & Full-Refresh Fetcher
    // ------------------------------------------------------------------

    private fun senderPageItem(
        alarmId: String,
        senderId: String = "11111111-1111-4111-8111-111111111111",
        recipientId: String = "22222222-2222-4222-8222-222222222222",
        circleId: String? = "33333333-3333-4333-8333-333333333333",
        createdAt: String = "2026-12-27T01:00:00Z",
        updatedAt: String = createdAt,
        status: String = "scheduled",
        stateVersion: Long = 1L,
        lastChangeXid: String = "100",
        label: String? = "Alarm",
    ) = SenderRemoteAlarmPageItemDto(
        alarmId = alarmId,
        role = "sent",
        requestedByUserId = senderId,
        recipientUserId = recipientId,
        circleId = circleId,
        scheduledAt = "2026-12-28T07:00:00Z",
        timezoneId = "UTC",
        label = label,
        confirmationMethod = "slide",
        status = status,
        stateVersion = stateVersion,
        requestExpiresAt = "2026-12-28T06:55:00Z",
        deviceScheduledAt = "2026-12-27T01:00:01Z",
        followUpEnabled = false,
        followUpDelayMinutes = null,
        triggeredAt = null,
        stoppedAt = null,
        confirmedAt = null,
        cancellationRequestedAt = null,
        cancelledAt = null,
        createdAt = createdAt,
        updatedAt = updatedAt,
        lastChangeXid = lastChangeXid,
    )

    private class ScriptedSenderPageApi(
        private val responder: (Int, ListSenderAlarmsPageRequestDto) -> AppResult<ListSenderAlarmsPageResponseDto>,
    ) : RemoteAlarmApi {
        val requests = mutableListOf<ListSenderAlarmsPageRequestDto>()
        override suspend fun listSenderAlarmsPage(
            request: ListSenderAlarmsPageRequestDto,
        ): AppResult<ListSenderAlarmsPageResponseDto> {
            val idx = requests.size
            requests += request
            return responder(idx, request)
        }

        override suspend fun createRemoteAlarm(request: CreateRemoteAlarmRequestDto) = error("unused")
        override suspend fun cancelRemoteAlarm(alarmId: String) = error("unused")
        override suspend fun retryFailedRemoteAlarm(alarmId: String, deviceId: String) = error("unused")
        override suspend fun listRemoteAlarms(request: ListRemoteAlarmsRequestDto) = error("unused")
        override suspend fun getRemoteAlarm(alarmId: String) = error("unused")
        override suspend fun getAlarmTimeline(alarmId: String) = error("unused")
    }

    @Test
    fun remoteAlarmApi_listSenderAlarmsPage_validatesRequestsAndDecodesResponse() = runTest {
        val senderId = "11111111-1111-4111-8111-111111111111"
        val recipientId = "22222222-2222-4222-8222-222222222222"
        val alarmId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
        val transport = FakeEdgeFunctionTransport { _ ->
            val body = """
                {
                  "mode": "base",
                  "alarms": [{
                    "alarm_id": "$alarmId",
                    "role": "sent",
                    "requested_by_user_id": "$senderId",
                    "recipient_user_id": "$recipientId",
                    "circle_id": null,
                    "scheduled_at": "2026-12-28T07:00:00Z",
                    "timezone_id": "UTC",
                    "label": "Wake",
                    "confirmation_method": "slide",
                    "status": "scheduled",
                    "state_version": 2,
                    "follow_up_enabled": false,
                    "created_at": "2026-12-27T01:00:00Z",
                    "updated_at": "2026-12-27T01:00:01Z",
                    "last_change_xid": "105"
                  }],
                  "has_more": true,
                  "next_cursor": { "created_at": "2026-12-27T01:00:00Z", "id": "$alarmId" },
                  "base_xmin": "100",
                  "p1_end_xmax": null,
                  "window_low_xid": null,
                  "window_upper_xid": null,
                  "current_snapshot_xmin": "100"
                }
            """.trimIndent()
            AppResult.Success(EdgeFunctionHttpResponse(200, body))
        }
        val api = RemoteAlarmApiImpl(transport, edgeJson)

        // Pre-flight rejections never hit transport
        val badRequests = listOf(
            ListSenderAlarmsPageRequestDto(mode = ListSenderAlarmsPageModeWire.BASE, limit = 0),
            ListSenderAlarmsPageRequestDto(mode = ListSenderAlarmsPageModeWire.BASE, limit = 101),
            ListSenderAlarmsPageRequestDto(mode = ListSenderAlarmsPageModeWire.BASE, windowLowXid = "1"),
            ListSenderAlarmsPageRequestDto(mode = ListSenderAlarmsPageModeWire.BASE, cursorCreatedAt = "2026-12-27T01:00:00Z"),
            ListSenderAlarmsPageRequestDto(mode = ListSenderAlarmsPageModeWire.WINDOW, cursorCreatedAt = "2026-12-27T01:00:00Z", windowLowXid = "1"),
            ListSenderAlarmsPageRequestDto(mode = ListSenderAlarmsPageModeWire.WINDOW, windowLowXid = "-1"),
            ListSenderAlarmsPageRequestDto(mode = ListSenderAlarmsPageModeWire.WINDOW, windowLowXid = "18446744073709551616"),
            ListSenderAlarmsPageRequestDto(mode = ListSenderAlarmsPageModeWire.WINDOW, windowLowXid = "200", windowUpperXid = "100"),
            ListSenderAlarmsPageRequestDto(mode = ListSenderAlarmsPageModeWire.WINDOW, windowLowXid = "100", cursorXid = "100", cursorId = alarmId),
        )
        for (bad in badRequests) {
            assertTrue("Expected Validation failure for $bad", api.listSenderAlarmsPage(bad) is AppResult.Failure)
        }
        assertEquals(0, transport.calls.size)

        val ok = api.listSenderAlarmsPage(
            ListSenderAlarmsPageRequestDto(mode = ListSenderAlarmsPageModeWire.BASE, limit = 1),
        )
        assertTrue(ok is AppResult.Success)
        val resp = (ok as AppResult.Success).data
        assertEquals("base", resp.mode)
        assertEquals("100", resp.baseXmin)
        assertTrue(resp.hasMore)
        assertEquals(1, resp.alarms.size)
        assertEquals("105", resp.alarms[0].lastChangeXid)
        assertEquals("sent", resp.alarms[0].role)
        assertEquals("list_sender_page", transport.calls[0].bodyAsJsonObject()["action"]?.jsonPrimitive?.content)
    }

    @Test
    fun senderFetcher_emptyResultAndMultiPageMergeWithConcurrentUpdates() = runTest {
        val senderId = "11111111-1111-4111-8111-111111111111"
        // Empty result
        val emptyApi = ScriptedSenderPageApi { _, req ->
            when (req.mode) {
                ListSenderAlarmsPageModeWire.BASE -> AppResult.Success(
                    ListSenderAlarmsPageResponseDto(
                        mode = "base",
                        alarms = emptyList(),
                        hasMore = false,
                        baseXmin = "500",
                        p1EndXmax = "505",
                    ),
                )
                ListSenderAlarmsPageModeWire.WINDOW -> AppResult.Success(
                    ListSenderAlarmsPageResponseDto(
                        mode = "window",
                        alarms = emptyList(),
                        hasMore = false,
                        windowLowXid = "500",
                        windowUpperXid = "510",
                    ),
                )
            }
        }
        val emptyRes = SenderAlarmFullRefreshFetcher(emptyApi).fetchCompleteAuthoritativeSnapshot(senderId)
        assertTrue(emptyRes is AppResult.Success)
        val emptySnap = (emptyRes as AppResult.Success).data
        assertTrue(emptySnap.alarms.isEmpty())
        assertEquals(1, emptySnap.basePagesFetched)
        assertEquals(1, emptySnap.windowPagesFetched)

        // Multi-page base + multi-page frozen window with concurrent insert, higher state_version
        // with lower XID (circle_id -> null), and lower state_version with higher XID retained.
        val id1 = "aaaaaaaa-aaaa-4aaa-8aaa-000000000001"
        val id2 = "aaaaaaaa-aaaa-4aaa-8aaa-000000000002"
        val id3 = "aaaaaaaa-aaaa-4aaa-8aaa-000000000003"
        val idNew = "aaaaaaaa-aaaa-4aaa-8aaa-000000000004"
        val row1Base = senderPageItem(id1, createdAt = "2026-12-27T03:00:00Z", status = "scheduled", stateVersion = 1, lastChangeXid = "502")
        val row2Base = senderPageItem(id2, createdAt = "2026-12-27T02:00:00Z", status = "scheduled", stateVersion = 2, lastChangeXid = "505")
        val row3Base = senderPageItem(id3, createdAt = "2026-12-27T01:00:00Z", status = "scheduled", stateVersion = 2, lastChangeXid = "503")
        val row2CircleNull = row2Base.copy(circleId = null, stateVersion = 3, lastChangeXid = "501") // higher version, lower XID
        val row1Updated = row1Base.copy(status = "cancel_requested", stateVersion = 2, lastChangeXid = "506")
        val row3StaleHigherXid = row3Base.copy(status = "pending_device", stateVersion = 1, lastChangeXid = "507") // lower version, higher XID
        val rowNew = senderPageItem(idNew, createdAt = "2026-12-27T04:00:00Z", status = "pending_device", stateVersion = 1, lastChangeXid = "508")

        val multiApi = ScriptedSenderPageApi { idx, _ ->
            when (idx) {
                0 -> AppResult.Success(
                    ListSenderAlarmsPageResponseDto(
                        mode = "base",
                        alarms = listOf(row1Base, row2Base),
                        hasMore = true,
                        nextCursor = SenderAlarmPageCursorDto(createdAt = row2Base.createdAt, id = id2),
                        baseXmin = "500",
                    ),
                )
                1 -> AppResult.Success(
                    ListSenderAlarmsPageResponseDto(
                        mode = "base",
                        alarms = listOf(row3Base),
                        hasMore = false,
                        p1EndXmax = "509",
                    ),
                )
                2 -> AppResult.Success(
                    ListSenderAlarmsPageResponseDto(
                        mode = "window",
                        alarms = listOf(row2CircleNull, row1Updated),
                        hasMore = true,
                        nextCursor = SenderAlarmPageCursorDto(xid = "506", id = id1),
                        windowLowXid = "500",
                        windowUpperXid = "510",
                    ),
                )
                3 -> AppResult.Success(
                    ListSenderAlarmsPageResponseDto(
                        mode = "window",
                        alarms = listOf(row3StaleHigherXid, rowNew),
                        hasMore = false,
                        windowLowXid = "500",
                        windowUpperXid = "510",
                    ),
                )
                else -> error("Unexpected call $idx")
            }
        }

        val multiRes = SenderAlarmFullRefreshFetcher(multiApi).fetchCompleteAuthoritativeSnapshot(senderId, pageSize = 2)
        assertTrue(multiRes is AppResult.Success)
        val snap = (multiRes as AppResult.Success).data
        assertEquals(4, snap.alarms.size)
        val byId = snap.alarms.associateBy { it.alarmId }
        assertEquals("cancel_requested", byId[id1]?.status)
        assertEquals(2L, byId[id1]?.stateVersion)
        assertNull(byId[id2]?.circleId)
        assertEquals(3L, byId[id2]?.stateVersion)
        assertEquals("501", byId[id2]?.lastChangeXid)
        assertEquals("scheduled", byId[id3]?.status)
        assertEquals(2L, byId[id3]?.stateVersion)
        assertEquals("503", byId[id3]?.lastChangeXid)
        assertEquals("pending_device", byId[idNew]?.status)
        // Confirm pinned window bounds passed on Phase 2 page 2
        assertEquals("500", multiApi.requests[3].windowLowXid)
        assertEquals("510", multiApi.requests[3].windowUpperXid)
    }

    @Test
    fun senderFetcher_b1CanonicalRevisionAndOptionalTimestampContract() = runTest {
        val senderId = "11111111-1111-4111-8111-111111111111"
        val id1 = "aaaaaaaa-aaaa-4aaa-8aaa-000000000001"
        val baseRow = senderPageItem(
            alarmId = id1,
            createdAt = "2026-12-27T02:00:00Z",
            updatedAt = "2026-12-27T02:00:00Z",
            status = "scheduled",
            stateVersion = 2L,
            lastChangeXid = "505",
        )

        // 1. Higher state_version with lower XID replaces.
        val higherVerLowerXid = ScriptedSenderPageApi { idx, _ ->
            when (idx) {
                0 -> AppResult.Success(ListSenderAlarmsPageResponseDto("base", listOf(baseRow), false, baseXmin = "500", p1EndXmax = "510"))
                else -> AppResult.Success(
                    ListSenderAlarmsPageResponseDto(
                        "window",
                        listOf(baseRow.copy(status = "cancel_requested", circleId = null, stateVersion = 3L, lastChangeXid = "501")),
                        false,
                        windowLowXid = "500",
                        windowUpperXid = "510",
                    ),
                )
            }
        }
        val replaced = (SenderAlarmFullRefreshFetcher(higherVerLowerXid).fetchCompleteAuthoritativeSnapshot(senderId) as AppResult.Success).data
        assertEquals(3L, replaced.alarms.single().stateVersion)
        assertEquals("501", replaced.alarms.single().lastChangeXid)
        assertNull(replaced.alarms.single().circleId)

        // 2. Lower state_version with higher XID retains existing row.
        val lowerVerHigherXid = ScriptedSenderPageApi { idx, _ ->
            when (idx) {
                0 -> AppResult.Success(ListSenderAlarmsPageResponseDto("base", listOf(baseRow), false, baseXmin = "500", p1EndXmax = "510"))
                else -> AppResult.Success(
                    ListSenderAlarmsPageResponseDto(
                        "window",
                        listOf(baseRow.copy(status = "pending_device", stateVersion = 1L, lastChangeXid = "508")),
                        false,
                        windowLowXid = "500",
                        windowUpperXid = "510",
                    ),
                )
            }
        }
        val retained = (SenderAlarmFullRefreshFetcher(lowerVerHigherXid).fetchCompleteAuthoritativeSnapshot(senderId) as AppResult.Success).data
        assertEquals(2L, retained.alarms.single().stateVersion)
        assertEquals("scheduled", retained.alarms.single().status)
        assertEquals("505", retained.alarms.single().lastChangeXid)

        // 3. Equal state_version with equivalent offsets (+00:00 vs Z) and trimmed fields deduplicates.
        val equivalentVariant = baseRow.copy(
            timezoneId = " UTC ",
            confirmationMethod = " slide ",
            circleId = baseRow.circleId?.uppercase(),
            scheduledAt = "2026-12-28T07:00:00+00:00",
            createdAt = "2026-12-27T02:00:00+00:00",
            updatedAt = "2026-12-27T02:00:00+00:00",
            requestExpiresAt = "2026-12-28T06:55:00+00:00",
            deviceScheduledAt = "2026-12-27T01:00:01+00:00",
        )
        val eqDedup = ScriptedSenderPageApi { idx, _ ->
            when (idx) {
                0 -> AppResult.Success(ListSenderAlarmsPageResponseDto("base", listOf(baseRow), false, baseXmin = "500", p1EndXmax = "510"))
                else -> AppResult.Success(ListSenderAlarmsPageResponseDto("window", listOf(equivalentVariant), false, windowLowXid = "500", windowUpperXid = "510"))
            }
        }
        assertTrue(SenderAlarmFullRefreshFetcher(eqDedup).fetchCompleteAuthoritativeSnapshot(senderId) is AppResult.Success)

        // 4. Equal state_version with ANY sender-safe field mismatch fails closed (including circleId, status, label, optional timestamp, updatedAt, lastChangeXid).
        val mismatches = listOf(
            baseRow.copy(circleId = null),
            baseRow.copy(status = "cancelled"),
            baseRow.copy(label = "DIFF"),
            baseRow.copy(triggeredAt = "2026-12-28T07:00:01Z"),
            baseRow.copy(updatedAt = "2026-12-27T02:00:05Z"),
            baseRow.copy(lastChangeXid = "506"),
        )
        for (mismatch in mismatches) {
            val api = ScriptedSenderPageApi { idx, _ ->
                when (idx) {
                    0 -> AppResult.Success(ListSenderAlarmsPageResponseDto("base", listOf(baseRow), false, baseXmin = "500", p1EndXmax = "510"))
                    else -> AppResult.Success(ListSenderAlarmsPageResponseDto("window", listOf(mismatch), false, windowLowXid = "500", windowUpperXid = "510"))
                }
            }
            assertTrue(
                "Expected failure for equal-version mismatch $mismatch",
                SenderAlarmFullRefreshFetcher(api).fetchCompleteAuthoritativeSnapshot(senderId) is AppResult.Failure,
            )
        }

        // 5. All 7 optional timestamps reject blank and malformed non-null values.
        val badOptionalRows = listOf(
            baseRow.copy(requestExpiresAt = ""),
            baseRow.copy(requestExpiresAt = "bad-ts"),
            baseRow.copy(deviceScheduledAt = "   "),
            baseRow.copy(deviceScheduledAt = "2026-13-40"),
            baseRow.copy(triggeredAt = ""),
            baseRow.copy(triggeredAt = "not-iso"),
            baseRow.copy(stoppedAt = " "),
            baseRow.copy(stoppedAt = "yesterday"),
            baseRow.copy(confirmedAt = ""),
            baseRow.copy(confirmedAt = "12345"),
            baseRow.copy(cancellationRequestedAt = "   "),
            baseRow.copy(cancellationRequestedAt = "invalid"),
            baseRow.copy(cancelledAt = ""),
            baseRow.copy(cancelledAt = "nope"),
        )
        for (badRow in badOptionalRows) {
            val api = ScriptedSenderPageApi { _, _ ->
                AppResult.Success(ListSenderAlarmsPageResponseDto("base", listOf(badRow), false, baseXmin = "500", p1EndXmax = "510"))
            }
            assertTrue(
                "Expected failure for invalid optional timestamp in $badRow",
                SenderAlarmFullRefreshFetcher(api).fetchCompleteAuthoritativeSnapshot(senderId) is AppResult.Failure,
            )
        }

        // 6. Distinct invalid non-null timestamps never compare equal.
        assertTrue(SenderAlarmRevisionContract.sameOptionalInstant(null, null))
        assertTrue(SenderAlarmRevisionContract.sameOptionalInstant("2026-12-28T07:00:00Z", "2026-12-28T07:00:00+00:00"))
        assertFalse(SenderAlarmRevisionContract.sameOptionalInstant("bad-a", "bad-b"))
        assertFalse(SenderAlarmRevisionContract.sameOptionalInstant("bad-a", "bad-a"))
        assertFalse(SenderAlarmRevisionContract.sameOptionalInstant("", "   "))
        assertFalse(SenderAlarmRevisionContract.sameOptionalInstant(null, "2026-12-28T07:00:00Z"))
    }

    @Test
    fun senderFetcher_rejectsContradictoryDuplicatesDriftErrorsAndRestartsCleanlyOnRetry() = runTest {
        val senderId = "11111111-1111-4111-8111-111111111111"
        val otherSender = "99999999-9999-4999-8999-999999999999"
        val id1 = "aaaaaaaa-aaaa-4aaa-8aaa-000000000001"
        val id2 = "aaaaaaaa-aaaa-4aaa-8aaa-000000000002"
        val row1 = senderPageItem(id1, createdAt = "2026-12-27T02:00:00Z", status = "scheduled", stateVersion = 1, lastChangeXid = "501")
        val row2 = senderPageItem(id2, createdAt = "2026-12-27T01:00:00Z", status = "scheduled", stateVersion = 1, lastChangeXid = "502")

        // 1. Contradictory equal (state_version, last_change_xid)
        val clashSameXid = ScriptedSenderPageApi { idx, _ ->
            when (idx) {
                0 -> AppResult.Success(ListSenderAlarmsPageResponseDto("base", listOf(row1), false, baseXmin = "500", p1EndXmax = "510"))
                else -> AppResult.Success(ListSenderAlarmsPageResponseDto("window", listOf(row1.copy(label = "TAMPERED")), false, windowLowXid = "500", windowUpperXid = "510"))
            }
        }
        assertTrue(SenderAlarmFullRefreshFetcher(clashSameXid).fetchCompleteAuthoritativeSnapshot(senderId) is AppResult.Failure)

        // 2. Contradictory status for equal state_version with higher XID
        val clashStatus = ScriptedSenderPageApi { idx, _ ->
            when (idx) {
                0 -> AppResult.Success(ListSenderAlarmsPageResponseDto("base", listOf(row1), false, baseXmin = "500", p1EndXmax = "510"))
                else -> AppResult.Success(ListSenderAlarmsPageResponseDto("window", listOf(row1.copy(status = "cancelled", lastChangeXid = "505")), false, windowLowXid = "500", windowUpperXid = "510"))
            }
        }
        assertTrue(SenderAlarmFullRefreshFetcher(clashStatus).fetchCompleteAuthoritativeSnapshot(senderId) is AppResult.Failure)

        // 3. Snapshot drift (window_upper_xid changes on page 2)
        val driftApi = ScriptedSenderPageApi { idx, _ ->
            when (idx) {
                0 -> AppResult.Success(ListSenderAlarmsPageResponseDto("base", listOf(row1), false, baseXmin = "500", p1EndXmax = "510"))
                1 -> AppResult.Success(ListSenderAlarmsPageResponseDto("window", listOf(row1), true, SenderAlarmPageCursorDto(xid = "501", id = id1), windowLowXid = "500", windowUpperXid = "510"))
                else -> AppResult.Success(ListSenderAlarmsPageResponseDto("window", listOf(row2), false, windowLowXid = "500", windowUpperXid = "511"))
            }
        }
        assertTrue(SenderAlarmFullRefreshFetcher(driftApi).fetchCompleteAuthoritativeSnapshot(senderId) is AppResult.Failure)

        // 4. Repeated / non-progressing cursor & out-of-window XID & cross-sender row
        val badCursorApi = ScriptedSenderPageApi { idx, _ ->
            when (idx) {
                0 -> AppResult.Success(ListSenderAlarmsPageResponseDto("base", listOf(row1), true, SenderAlarmPageCursorDto(createdAt = row1.createdAt, id = id1), baseXmin = "500"))
                else -> AppResult.Success(ListSenderAlarmsPageResponseDto("base", listOf(row1), true, SenderAlarmPageCursorDto(createdAt = row1.createdAt, id = id1)))
            }
        }
        assertTrue(SenderAlarmFullRefreshFetcher(badCursorApi).fetchCompleteAuthoritativeSnapshot(senderId) is AppResult.Failure)

        val outOfWindowApi = ScriptedSenderPageApi { idx, _ ->
            when (idx) {
                0 -> AppResult.Success(ListSenderAlarmsPageResponseDto("base", listOf(row1), false, baseXmin = "500", p1EndXmax = "510"))
                else -> AppResult.Success(ListSenderAlarmsPageResponseDto("window", listOf(row1.copy(lastChangeXid = "510")), false, windowLowXid = "500", windowUpperXid = "510"))
            }
        }
        assertTrue(SenderAlarmFullRefreshFetcher(outOfWindowApi).fetchCompleteAuthoritativeSnapshot(senderId) is AppResult.Failure)

        val crossSenderApi = ScriptedSenderPageApi { _, _ ->
            AppResult.Success(ListSenderAlarmsPageResponseDto("base", listOf(row1.copy(requestedByUserId = otherSender)), false, baseXmin = "500", p1EndXmax = "510"))
        }
        assertTrue(SenderAlarmFullRefreshFetcher(crossSenderApi).fetchCompleteAuthoritativeSnapshot(senderId) is AppResult.Failure)

        // 5. Auth / network failure mid-phase discards partial data; retry restarts from base page 1
        var attempt = 0
        val failThenRetryApi = ScriptedSenderPageApi { _, req ->
            attempt++
            when (attempt) {
                1 -> AppResult.Success(ListSenderAlarmsPageResponseDto("base", listOf(row1), false, baseXmin = "500", p1EndXmax = "510"))
                2 -> AppResult.Failure(AppError.Unauthorized)
                3 -> {
                    assertEquals(ListSenderAlarmsPageModeWire.BASE, req.mode)
                    assertNull(req.cursorCreatedAt)
                    AppResult.Success(ListSenderAlarmsPageResponseDto("base", listOf(row1), false, baseXmin = "520", p1EndXmax = "525"))
                }
                else -> AppResult.Success(ListSenderAlarmsPageResponseDto("window", emptyList(), false, windowLowXid = "520", windowUpperXid = "530"))
            }
        }
        val fetcher = SenderAlarmFullRefreshFetcher(failThenRetryApi)
        assertEquals(AppResult.Failure(AppError.Unauthorized), fetcher.fetchCompleteAuthoritativeSnapshot(senderId))
        val retryRes = fetcher.fetchCompleteAuthoritativeSnapshot(senderId)
        assertTrue(retryRes is AppResult.Success)
        assertEquals("520", (retryRes as AppResult.Success).data.baseXmin)
        assertEquals(1, (retryRes).data.alarms.size)

        // 6. Max page cap enforced
        val infiniteBaseApi = ScriptedSenderPageApi { idx, _ ->
            val ts = "2026-12-27T0${9 - idx}:00:00Z"
            val id = "aaaaaaaa-aaaa-4aaa-8aaa-00000000000$idx"
            AppResult.Success(
                ListSenderAlarmsPageResponseDto(
                    mode = "base",
                    alarms = listOf(senderPageItem(id, createdAt = ts, lastChangeXid = "500")),
                    hasMore = true,
                    nextCursor = SenderAlarmPageCursorDto(createdAt = ts, id = id),
                    baseXmin = if (idx == 0) "500" else null,
                ),
            )
        }
        assertTrue(
            SenderAlarmFullRefreshFetcher(infiniteBaseApi)
                .fetchCompleteAuthoritativeSnapshot(senderId, maxPagesPerPhase = 2) is AppResult.Failure,
        )
    }

    @Test
    fun senderFetcher_preservesMicrosecondBaseCursorsAndUuidTieBreaking() = runTest {
        val senderId = "11111111-1111-4111-8111-111111111111"
        val recipientId = "22222222-2222-4222-8222-222222222222"
        val rows = listOf(
            "dddddddd-0000-4000-8000-000000000001" to "2026-12-27T01:00:00.123456+00:00",
            "dddddddd-0000-4000-8000-000000000002" to "2026-12-27T01:00:00.123450+00:00",
            "dddddddd-0000-4000-8000-00000000000f" to "2026-12-27T01:00:00.123100+00:00",
            "dddddddd-0000-4000-8000-00000000000a" to "2026-12-27T01:00:00.123100+00:00",
        )
        var callIndex = 0
        val transport = FakeEdgeFunctionTransport { _ ->
            val idx = callIndex++
            val body = if (idx < rows.size) {
                val (id, createdAt) = rows[idx]
                val hasMore = idx < rows.lastIndex
                val cursorJson = if (hasMore) {
                    """{"created_at":"$createdAt","id":"$id"}"""
                } else {
                    "null"
                }
                val baseXmin = if (idx == 0) "\"500\"" else "null"
                val p1EndXmax = if (hasMore) "null" else "\"505\""
                """
                {
                  "mode": "base",
                  "alarms": [{
                    "alarm_id": "$id",
                    "role": "sent",
                    "requested_by_user_id": "$senderId",
                    "recipient_user_id": "$recipientId",
                    "circle_id": null,
                    "scheduled_at": "2026-12-28T07:00:00Z",
                    "timezone_id": "UTC",
                    "label": "Micro",
                    "confirmation_method": "maths",
                    "status": "pending_device",
                    "state_version": 1,
                    "follow_up_enabled": false,
                    "created_at": "$createdAt",
                    "updated_at": "$createdAt",
                    "last_change_xid": "500"
                  }],
                  "has_more": $hasMore,
                  "next_cursor": $cursorJson,
                  "base_xmin": $baseXmin,
                  "p1_end_xmax": $p1EndXmax,
                  "window_low_xid": null,
                  "window_upper_xid": null,
                  "current_snapshot_xmin": "500"
                }
                """.trimIndent()
            } else {
                """
                {
                  "mode": "window",
                  "alarms": [],
                  "has_more": false,
                  "next_cursor": null,
                  "base_xmin": null,
                  "p1_end_xmax": null,
                  "window_low_xid": "500",
                  "window_upper_xid": "506",
                  "current_snapshot_xmin": "506"
                }
                """.trimIndent()
            }
            AppResult.Success(EdgeFunctionHttpResponse(200, body))
        }

        val api = RemoteAlarmApiImpl(transport, edgeJson)
        val result = SenderAlarmFullRefreshFetcher(api)
            .fetchCompleteAuthoritativeSnapshot(senderId, pageSize = 1)
        assertTrue(result is AppResult.Success)
        val snapshot = (result as AppResult.Success).data
        assertEquals(rows.map { it.first }, snapshot.alarms.map { it.alarmId })
        assertEquals(4, snapshot.basePagesFetched)
        assertEquals(1, snapshot.windowPagesFetched)

        // Confirm microsecond precision preserved verbatim on wire for every subsequent base page
        assertEquals(
            "2026-12-27T01:00:00.123456+00:00",
            transport.calls[1].bodyAsJsonObject()["cursor_created_at"]?.jsonPrimitive?.content,
        )
        assertEquals(
            "2026-12-27T01:00:00.123450+00:00",
            transport.calls[2].bodyAsJsonObject()["cursor_created_at"]?.jsonPrimitive?.content,
        )
        assertEquals(
            "2026-12-27T01:00:00.123100+00:00",
            transport.calls[3].bodyAsJsonObject()["cursor_created_at"]?.jsonPrimitive?.content,
        )
        assertEquals(
            "dddddddd-0000-4000-8000-00000000000f",
            transport.calls[3].bodyAsJsonObject()["cursor_id"]?.jsonPrimitive?.content,
        )
    }

    @Test
    fun senderFetcher_rejectsIncompleteSnapshotCoverageAndRestartsOnRetry() = runTest {
        val senderId = "11111111-1111-4111-8111-111111111111"
        val row1 = senderPageItem(
            alarmId = "aaaaaaaa-aaaa-4aaa-8aaa-000000000001",
            createdAt = "2026-12-27T02:00:00Z",
            lastChangeXid = "99",
        )
        val rowMissed = senderPageItem(
            alarmId = "aaaaaaaa-aaaa-4aaa-8aaa-000000000002",
            createdAt = "2026-12-27T03:00:00Z",
            lastChangeXid = "105",
        )

        // Long-running tx holds pg_snapshot_xmin = 100 across Phase 1 (p1_end_xmax = 106) and Phase 2 page 1
        for (lowUpper in listOf("100", "105")) {
            val incompleteApi = ScriptedSenderPageApi { idx, _ ->
                when (idx) {
                    0 -> AppResult.Success(
                        ListSenderAlarmsPageResponseDto(
                            mode = "base",
                            alarms = listOf(row1),
                            hasMore = false,
                            baseXmin = "100",
                            p1EndXmax = "106",
                        ),
                    )
                    else -> AppResult.Success(
                        ListSenderAlarmsPageResponseDto(
                            mode = "window",
                            alarms = emptyList(),
                            hasMore = false,
                            windowLowXid = "100",
                            windowUpperXid = lowUpper,
                        ),
                    )
                }
            }
            val failed = SenderAlarmFullRefreshFetcher(incompleteApi)
                .fetchCompleteAuthoritativeSnapshot(senderId)
            assertTrue("Expected failure when window_upper_xid=$lowUpper < p1_end_xmax=106", failed is AppResult.Failure)
        }

        // Retry restarts from base page 1 and succeeds once window_upper_xid >= p1_end_xmax
        var attempt = 0
        val retryApi = ScriptedSenderPageApi { _, req ->
            attempt++
            when (attempt) {
                1 -> AppResult.Success(
                    ListSenderAlarmsPageResponseDto(
                        mode = "base",
                        alarms = listOf(row1),
                        hasMore = false,
                        baseXmin = "100",
                        p1EndXmax = "106",
                    ),
                )
                2 -> AppResult.Success(
                    ListSenderAlarmsPageResponseDto(
                        mode = "window",
                        alarms = emptyList(),
                        hasMore = false,
                        windowLowXid = "100",
                        windowUpperXid = "100",
                    ),
                )
                3 -> {
                    assertEquals(ListSenderAlarmsPageModeWire.BASE, req.mode)
                    assertNull(req.cursorCreatedAt)
                    assertNull(req.cursorId)
                    AppResult.Success(
                        ListSenderAlarmsPageResponseDto(
                            mode = "base",
                            alarms = listOf(row1),
                            hasMore = false,
                            baseXmin = "100",
                            p1EndXmax = "106",
                        ),
                    )
                }
                else -> AppResult.Success(
                    ListSenderAlarmsPageResponseDto(
                        mode = "window",
                        alarms = listOf(rowMissed),
                        hasMore = false,
                        windowLowXid = "100",
                        windowUpperXid = "106",
                    ),
                )
            }
        }
        val fetcher = SenderAlarmFullRefreshFetcher(retryApi)
        assertTrue(fetcher.fetchCompleteAuthoritativeSnapshot(senderId) is AppResult.Failure)
        val ok = fetcher.fetchCompleteAuthoritativeSnapshot(senderId)
        assertTrue(ok is AppResult.Success)
        assertEquals(2, (ok as AppResult.Success).data.alarms.size)
        assertEquals("106", ok.data.windowUpperXid)
    }

    @Test
    fun senderFetcher_rejectsMismatchedNextCursorInBaseAndWindowModes() = runTest {
        val senderId = "11111111-1111-4111-8111-111111111111"
        val id1 = "aaaaaaaa-aaaa-4aaa-8aaa-000000000002"
        val idOther = "aaaaaaaa-aaaa-4aaa-8aaa-000000000001"
        val row1 = senderPageItem(id1, createdAt = "2026-12-27T02:00:00Z", lastChangeXid = "501")

        val baseShiftedTs = ScriptedSenderPageApi { _, _ ->
            AppResult.Success(
                ListSenderAlarmsPageResponseDto(
                    mode = "base",
                    alarms = listOf(row1),
                    hasMore = true,
                    nextCursor = SenderAlarmPageCursorDto(createdAt = "2026-12-27T01:59:59Z", id = id1),
                    baseXmin = "500",
                ),
            )
        }
        assertTrue(SenderAlarmFullRefreshFetcher(baseShiftedTs).fetchCompleteAuthoritativeSnapshot(senderId) is AppResult.Failure)

        val baseShiftedId = ScriptedSenderPageApi { _, _ ->
            AppResult.Success(
                ListSenderAlarmsPageResponseDto(
                    mode = "base",
                    alarms = listOf(row1),
                    hasMore = true,
                    nextCursor = SenderAlarmPageCursorDto(createdAt = row1.createdAt, id = idOther),
                    baseXmin = "500",
                ),
            )
        }
        assertTrue(SenderAlarmFullRefreshFetcher(baseShiftedId).fetchCompleteAuthoritativeSnapshot(senderId) is AppResult.Failure)

        val windowShiftedXid = ScriptedSenderPageApi { idx, _ ->
            when (idx) {
                0 -> AppResult.Success(ListSenderAlarmsPageResponseDto("base", listOf(row1), false, baseXmin = "500", p1EndXmax = "510"))
                else -> AppResult.Success(
                    ListSenderAlarmsPageResponseDto(
                        mode = "window",
                        alarms = listOf(row1),
                        hasMore = true,
                        nextCursor = SenderAlarmPageCursorDto(xid = "502", id = id1),
                        windowLowXid = "500",
                        windowUpperXid = "510",
                    ),
                )
            }
        }
        assertTrue(SenderAlarmFullRefreshFetcher(windowShiftedXid).fetchCompleteAuthoritativeSnapshot(senderId) is AppResult.Failure)

        val windowShiftedId = ScriptedSenderPageApi { idx, _ ->
            when (idx) {
                0 -> AppResult.Success(ListSenderAlarmsPageResponseDto("base", listOf(row1), false, baseXmin = "500", p1EndXmax = "510"))
                else -> AppResult.Success(
                    ListSenderAlarmsPageResponseDto(
                        mode = "window",
                        alarms = listOf(row1),
                        hasMore = true,
                        nextCursor = SenderAlarmPageCursorDto(xid = "501", id = idOther),
                        windowLowXid = "500",
                        windowUpperXid = "510",
                    ),
                )
            }
        }
        assertTrue(SenderAlarmFullRefreshFetcher(windowShiftedId).fetchCompleteAuthoritativeSnapshot(senderId) is AppResult.Failure)
    }

    @Test
    fun senderFetcher_enforcesStrictResponseValidationRules() = runTest {
        val senderId = "11111111-1111-4111-8111-111111111111"
        val id1 = "aaaaaaaa-aaaa-4aaa-8aaa-000000000002"
        val id2 = "aaaaaaaa-aaaa-4aaa-8aaa-000000000001"
        val row1 = senderPageItem(id1, createdAt = "2026-12-27T02:00:00Z", lastChangeXid = "501")
        val row2 = senderPageItem(id2, createdAt = "2026-12-27T01:00:00Z", lastChangeXid = "502")

        val badBasePages = listOf(
            "unknown status" to ListSenderAlarmsPageResponseDto("base", listOf(row1.copy(status = "unknown_status")), false, baseXmin = "500", p1EndXmax = "510"),
            "blank timezone" to ListSenderAlarmsPageResponseDto("base", listOf(row1.copy(timezoneId = "  ")), false, baseXmin = "500", p1EndXmax = "510"),
            "blank confirmation" to ListSenderAlarmsPageResponseDto("base", listOf(row1.copy(confirmationMethod = "")), false, baseXmin = "500", p1EndXmax = "510"),
            "exceeds page size" to ListSenderAlarmsPageResponseDto("base", listOf(row1, row2), false, baseXmin = "500", p1EndXmax = "510"),
            "xid in base cursor" to ListSenderAlarmsPageResponseDto("base", listOf(row1), true, SenderAlarmPageCursorDto(createdAt = row1.createdAt, xid = "501", id = id1), baseXmin = "500"),
            "p1_end_xmax on non-final" to ListSenderAlarmsPageResponseDto("base", listOf(row1), true, SenderAlarmPageCursorDto(createdAt = row1.createdAt, id = id1), baseXmin = "500", p1EndXmax = "510"),
            "window bounds in base" to ListSenderAlarmsPageResponseDto("base", listOf(row1), false, baseXmin = "500", p1EndXmax = "510", windowLowXid = "500"),
            "bad current_snapshot_xmin" to ListSenderAlarmsPageResponseDto("base", listOf(row1), false, baseXmin = "500", p1EndXmax = "510", currentSnapshotXmin = "bad"),
            "empty non-final base page" to ListSenderAlarmsPageResponseDto("base", emptyList(), true, SenderAlarmPageCursorDto(createdAt = row1.createdAt, id = id1), baseXmin = "500"),
        )
        for ((label, badPage) in badBasePages) {
            val api = ScriptedSenderPageApi { _, _ -> AppResult.Success(badPage) }
            assertTrue(
                "Expected failure for base case: $label",
                SenderAlarmFullRefreshFetcher(api).fetchCompleteAuthoritativeSnapshot(senderId, pageSize = 1) is AppResult.Failure,
            )
        }

        // base_xmin present on base page 2
        val baseXminPage2 = ScriptedSenderPageApi { idx, _ ->
            when (idx) {
                0 -> AppResult.Success(ListSenderAlarmsPageResponseDto("base", listOf(row1), true, SenderAlarmPageCursorDto(createdAt = row1.createdAt, id = id1), baseXmin = "500"))
                else -> AppResult.Success(ListSenderAlarmsPageResponseDto("base", listOf(row2), false, baseXmin = "500", p1EndXmax = "510"))
            }
        }
        assertTrue(SenderAlarmFullRefreshFetcher(baseXminPage2).fetchCompleteAuthoritativeSnapshot(senderId, pageSize = 1) is AppResult.Failure)

        val badWindowPages = listOf(
            "base_xmin in window" to ListSenderAlarmsPageResponseDto("window", listOf(row1), false, baseXmin = "500", windowLowXid = "500", windowUpperXid = "510"),
            "p1_end_xmax in window" to ListSenderAlarmsPageResponseDto("window", listOf(row1), false, p1EndXmax = "510", windowLowXid = "500", windowUpperXid = "510"),
            "created_at in window cursor" to ListSenderAlarmsPageResponseDto("window", listOf(row1), true, SenderAlarmPageCursorDto(createdAt = row1.createdAt, xid = "501", id = id1), windowLowXid = "500", windowUpperXid = "510"),
            "empty non-final window page" to ListSenderAlarmsPageResponseDto("window", emptyList(), true, SenderAlarmPageCursorDto(xid = "501", id = id1), windowLowXid = "500", windowUpperXid = "510"),
            "exceeds page size" to ListSenderAlarmsPageResponseDto("window", listOf(row1, row2), false, windowLowXid = "500", windowUpperXid = "510"),
        )
        for ((label, badWindow) in badWindowPages) {
            val api = ScriptedSenderPageApi { idx, _ ->
                when (idx) {
                    0 -> AppResult.Success(ListSenderAlarmsPageResponseDto("base", listOf(row1), false, baseXmin = "500", p1EndXmax = "510"))
                    else -> AppResult.Success(badWindow)
                }
            }
            assertTrue(
                "Expected failure for window case: $label",
                SenderAlarmFullRefreshFetcher(api).fetchCompleteAuthoritativeSnapshot(senderId, pageSize = 1) is AppResult.Failure,
            )
        }

        // ULong.MAX_VALUE boundary accepted cleanly
        val maxU64 = "18446744073709551615"
        val maxBoundaryApi = ScriptedSenderPageApi { idx, _ ->
            when (idx) {
                0 -> AppResult.Success(ListSenderAlarmsPageResponseDto("base", emptyList(), false, baseXmin = maxU64, p1EndXmax = maxU64))
                else -> AppResult.Success(ListSenderAlarmsPageResponseDto("window", emptyList(), false, windowLowXid = maxU64, windowUpperXid = maxU64))
            }
        }
        val maxRes = SenderAlarmFullRefreshFetcher(maxBoundaryApi).fetchCompleteAuthoritativeSnapshot(senderId)
        assertTrue(maxRes is AppResult.Success)
        assertEquals(maxU64, (maxRes as AppResult.Success).data.windowUpperXid)

        // RemoteAlarmApiImpl negative decode checks via FakeEdgeFunctionTransport
        val negativePayloads = listOf(
            "{not-json",
            """{"mode":"base","alarms":[{"alarm_id":"$id1","role":"received","requested_by_user_id":"$senderId","recipient_user_id":"22222222-2222-4222-8222-222222222222","scheduled_at":"2026-12-28T07:00:00Z","timezone_id":"UTC","confirmation_method":"maths","status":"scheduled","state_version":1,"follow_up_enabled":false,"created_at":"2026-12-27T01:00:00Z","updated_at":"2026-12-27T01:00:00Z","last_change_xid":"500"}],"has_more":false}""",
            """{"mode":"window","alarms":[],"has_more":false,"window_low_xid":"200","window_upper_xid":"100"}""",
        )
        for (idx in negativePayloads.indices) {
            val payload = negativePayloads[idx]
            val api = RemoteAlarmApiImpl(
                FakeEdgeFunctionTransport { AppResult.Success(EdgeFunctionHttpResponse(200, payload)) },
                edgeJson,
            )
            val req = if (idx == 2) {
                ListSenderAlarmsPageRequestDto(mode = ListSenderAlarmsPageModeWire.WINDOW, windowLowXid = "100")
            } else {
                ListSenderAlarmsPageRequestDto(mode = ListSenderAlarmsPageModeWire.BASE)
            }
            assertTrue("Expected decode failure for payload #$idx", api.listSenderAlarmsPage(req) is AppResult.Failure)
        }
    }
}
